#include <jni.h>

#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <android/native_activity.h>
#include <android/native_window_jni.h>

#include <limits>

#include "armbat/a32_machine.h"
#include "armbat/game_capture.h"
#include "armbat/game_hooks.h"
#include "armbat/render_bridge.h"
#include "armbat/guest_arena.h"
#include "armbat/guest_heap.h"

#include "armbat/log.h"

#include <dirent.h>
#include <dlfcn.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>
#include <utility>
#include <vector>

#include "armbat/guest_android.h"
#include "armbat/guest_arena.h"
#include "armbat/guest_container.h"
#include "armbat/dynamic_loader.h"
#include "armbat/guest_input.h"
#include "armbat/guest_stdio.h"
#include "armbat/handles.h"
#include "armbat/hle.h"
#include "armbat/image_enhance.h"
#include "armbat/jni_bridge.h"
#include "armbat/lenix.h"
#include "armbat/trace.h"

namespace {

std::mutex g_mutex;
std::unique_ptr<armbat::GuestContainer> g_container;

// Whether the archive's native world is up. A touch can only arrive once its
// window exists, and the flag keeps the UI thread out of the container's mutex:
// a lifecycle callback may be running guest code on another thread, and the
// finger must not wait for it.
std::atomic<bool> g_input_live{false};

// Rewrites the engine's default input mode and hooks its pointer requests;
// called with g_mutex held, right before the archive's activity starts (see the
// mouse input section below).
void ApplyMouseInputMode();
void ApplyMousePointerHooks();

// The first touch of a launch: a report then says whether the window received
// one at all and in which pixels the archive sees it, which is the first thing
// to check when a title ignores the screen.
std::atomic<bool> g_first_touch{true};

// A zygote child's standard streams go to /dev/null, so guest printf output is
// only visible in logcat if we copy it there ourselves. The sink is installed
// here rather than in the launch path because every guest write goes through it.
void InstallLogSink() {
    static std::once_flag installed;
    std::call_once(installed, [] {
        armbat::SetStdioSink([](int fd, std::string_view text) {
            armbat::LogText(fd == 2 ? armbat::LogLevel::Error : armbat::LogLevel::Info, "Guest",
                            text);
        });
    });
}
std::string g_archive;
std::string g_cache;
std::string g_loaded;
std::string g_last_report;

// The class loader the libraries' natives are bound to. A different one means a
// new launch: a fresh DexClassLoader defines the archive's classes again, and
// the libraries have to bind their natives to those classes.
jobject g_bound_loader = nullptr;

// logcat splits on newlines anyway; doing it here keeps one guest line per
// record instead of one giant blob.
void LogLines(const std::string& text) {
    ARMBAT_LOG_TEXT(armbat::LogLevel::Info, "Armbat", text);
}

std::string StringOf(JNIEnv* env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string text(chars);
    env->ReleaseStringUTFChars(value, chars);
    return text;
}

// Maps every ARMv7 library of the archive once. A second visit would map a
// second copy and run its initializers again.
std::string EnsureLoaded(const std::string& apk, const std::string& cache,
                         std::uint32_t target_sdk, const std::string& data_root,
                         const std::string& obb_root, const std::string& package_name,
                         const std::string& shared_root) {
    if (g_container && apk == g_loaded) {
        return g_last_report;
    }
    if (!g_container) {
        g_container = std::make_unique<armbat::GuestContainer>();
    }
    // Before Start: the kernel's path mapper and the native activity's paths are
    // built from these, and neither is rebuilt once the guest is up.
    g_container->SetGuestStorage(data_root, obb_root, package_name, shared_root);
    std::string error;
    std::string text;
    try {
        if (!g_container->Start(&error)) {
            text = "error: " + error + "\n";
        } else {
            text = g_container->LoadApk(apk, cache, target_sdk, &error);
            g_loaded = error.empty() ? apk : std::string();
        }
    } catch (const std::exception& failure) {
        text = std::string("error: ") + failure.what() + "\n";
    }
    g_last_report = text;
    LogLines(text);
    return text;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_loadArchive(JNIEnv* env, jobject /*self*/, jstring apk_path,
                                         jstring cache_dir, jint target_sdk, jstring data_root,
                                         jstring obb_root, jstring package_name,
                                         jstring shared_root) {
    const std::string apk = StringOf(env, apk_path);
    const std::string cache = StringOf(env, cache_dir);
    if (apk.empty()) {
        return env->NewStringUTF("error: missing APK path\n");
    }

    InstallLogSink();
    // Before the libraries are mapped: an initializer may find the VM through
    // JNI_GetCreatedJavaVMs and make env calls while its library is loaded.
    armbat::UseHostVm(env);

    const std::lock_guard lock(g_mutex);
    g_archive = apk;
    g_cache = cache;
    const std::string text = EnsureLoaded(
        apk, cache, static_cast<std::uint32_t>(target_sdk < 0 ? 0 : target_sdk),
        StringOf(env, data_root), StringOf(env, obb_root), StringOf(env, package_name),
        StringOf(env, shared_root));
    // Mapping the libraries runs their initializers, which are guest code: a
    // throwable they left pending would abort CheckJNI on the call below.
    if (g_container) {
        g_container->Jni().DropGuestException("before the native entry point returned");
    }
    return env->NewStringUTF(text.c_str());
}

// Services an archive asks the container not to run: one library name (a
// substring of the image's path, e.g. "libguard") per line. See
// JniBridge::SilenceLibraries for why a container would take such a request.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_silence(JNIEnv* env, jobject /*self*/, jstring libraries) {
    if (g_container == nullptr) {
        return env->NewStringUTF("silence: nothing loaded\n");
    }
    std::vector<std::string> names;
    const std::string text = StringOf(env, libraries);
    std::size_t start = 0;
    while (start < text.size()) {
        std::size_t end = text.find('\n', start);
        if (end == std::string::npos) {
            end = text.size();
        }
        std::size_t first = text.find_first_not_of(" \t\r", start);
        if (first != std::string::npos && first < end) {
            const std::size_t last = text.find_last_not_of(" \t\r", end - 1);
            names.push_back(text.substr(first, last - first + 1));
        }
        start = end + 1;
    }
    const std::string report = g_container->Jni().SilenceLibraries(names);
    g_container->Jni().DropGuestException("before the native entry point returned");
    return env->NewStringUTF(report.c_str());
}

// Binds the archive's Java_* entry points to its classes. The guest loader is
// the one that defines them, so it is the oracle for class lookup as well.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_registerNatives(JNIEnv* env, jobject /*self*/, jobject loader) {
    const std::lock_guard lock(g_mutex);
    if (!g_container) {
        return env->NewStringUTF("natives: nothing loaded\n");
    }
    std::string text;
    try {
        // A relaunch in this process defines the archive's classes again with a
        // new class loader, while the libraries are the same mapped images. Their
        // JNI_OnLoad entries were consumed by the previous launch, so they are
        // put back before the new classes are bound: the entry registers the
        // natives of the class it finds through the loader in use.
        if (g_bound_loader != nullptr && !env->IsSameObject(g_bound_loader, loader)) {
            g_container->RearmOnLoad();
        }
        const auto started = std::chrono::steady_clock::now();
        text = g_container->Jni().RegisterExports(env, loader);
        const auto registered = std::chrono::steady_clock::now();
        ARMBAT_LOG_INFO("Armbat", "startup: natives registered at %lld ms",
            static_cast<long long>(
                std::chrono::duration_cast<std::chrono::milliseconds>(registered - started).count()));
        if (g_bound_loader != nullptr) {
            env->DeleteGlobalRef(g_bound_loader);
        }
        g_bound_loader = env->NewGlobalRef(loader);
    } catch (const std::exception& failure) {
        text = std::string("natives: error: ") + failure.what() + "\n";
    }
    // The archive's own JNI_OnLoad runs when its Java side loads the library,
    // through libraryLoaded below: the platform calls it at that point too.
    if (g_container) {
        g_container->Jni().DropGuestException("before the native entry point returned");
    }
    LogLines(text);
    return env->NewStringUTF(text.c_str());
}

// The archive's Java side has just called System.loadLibrary, which is where
// the platform runs the library's JNI_OnLoad: the entry reads Java state that
// the caller has set up by then (Unity's proxy asks UnityPlayer.currentActivity
// for the archive's own path). The images are already mapped by the container,
// so only the entry is left to run.
//
// This method is reached from inside a guest Java call that may already hold
// g_mutex (an Activity constructor runs under the lifecycle entry), so it must
// not take that mutex. A guest entry may load another library from the same
// thread, hence the recursive one: re-entry is the platform's own behaviour.
// Answers the version the archive returned, or -1 when the library has no
// pending entry (no JNI_OnLoad, or it already ran).
extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_libraryLoaded(JNIEnv* env, jobject /*self*/, jstring library) {
    armbat::GuestContainer* container = g_container.get();
    if (container == nullptr) {
        return -1;
    }
    static ARMBAT_LOCKABLE(std::recursive_mutex, mutex);
    const std::lock_guard lock(mutex);
    const std::string name = StringOf(env, library);
    std::uint32_t version = 0;
    if (!container->CallOnLoad(name, &version)) {
        return -1;
    }
    ARMBAT_LOG_INFO("Armbat", "JNI_OnLoad: %s=0x%08x", name.c_str(), version);
    if (version == 0) {
        // The platform fails System.loadLibrary when the entry refuses, and the
        // archive's own catch decides what to do with that.
        jclass error = env->FindClass("java/lang/UnsatisfiedLinkError");
        if (error != nullptr) {
            const std::string message = "JNI_OnLoad failed in " + name;
            env->ThrowNew(error, message.c_str());
            env->DeleteLocalRef(error);
        }
        return 0;
    }
    return static_cast<jint>(version);
}

// System.load for guest code. A protector unpacks its stub into the
// application's data directory and loads it by absolute path; this process's
// linker cannot map an ARMv7 image, so the guest's own linker maps it here and
// the platform's System.load never sees it. Reached from a guest Java call that
// may already hold g_mutex (an Activity constructor runs under the lifecycle
// entry), so it must not take that mutex, exactly like libraryLoaded.
//
// Answers null when the guest's linker took the file, an empty string when the
// file is not an ARMv7 image and the platform should answer instead, and the
// linker's reason otherwise.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_loadFromPath(JNIEnv* env, jobject /*self*/, jstring path) {
    armbat::GuestContainer* container = g_container.get();
    if (container == nullptr) {
        return env->NewStringUTF("no guest world");
    }
    static ARMBAT_LOCKABLE(std::recursive_mutex, mutex);
    const std::lock_guard lock(mutex);
    const std::string file = StringOf(env, path);
    std::string reason;
    const armbat::GuestContainer::LoadResult result = container->LoadGuestLibrary(file, &reason);
    if (result == armbat::GuestContainer::LoadResult::NotGuestImage) {
        // The Java side lets the platform's System.load speak: it names the
        // file's own problem (a 64-bit image, a missing file) better than the
        // container can.
        return env->NewStringUTF("");
    }
    if (result == armbat::GuestContainer::LoadResult::Failed) {
        return env->NewStringUTF(reason.c_str());
    }
    // The platform runs JNI_OnLoad as part of System.load; the entry binds the
    // library's natives to the classes of the loader in use.
    std::uint32_t version = 0;
    if (container->CallOnLoad(file, &version)) {
        ARMBAT_LOG_INFO("Armbat", "JNI_OnLoad: %s=0x%08x", file.c_str(), version);
        if (version == 0) {
            jclass error = env->FindClass("java/lang/UnsatisfiedLinkError");
            if (error != nullptr) {
                const std::string message = "JNI_OnLoad failed in " + file;
                env->ThrowNew(error, message.c_str());
                env->DeleteLocalRef(error);
            }
            return nullptr;
        }
    }
    // The image's Java_* entry points are in the container's list now; bind
    // them, and everything the classes of this loader already answered for, the
    // same way the launch binds an archive library.
    if (g_bound_loader != nullptr) {
        const std::string text = container->Jni().RegisterExports(env, g_bound_loader);
        LogLines(text);
    }
    container->Jni().DropGuestException("after a library the archive loaded at run time");
    return nullptr;
}

namespace {

// A 64-bit archive: the platform's own core runs its image, and the container
// only supplies what the framework would have handed it. Its pointers are this
// process's, eight bytes wide, so unlike the guest's ANativeActivity they are
// host memory and every field can be read directly.
struct HostImage {
    std::string library;
    std::string internal_path;
    std::string external_path;
    std::string obb_path;
    int sdk = 24;
    jobject assets = nullptr;
    jobject clazz = nullptr;
    ANativeActivity* activity = nullptr;
    ANativeActivityCallbacks* callbacks = nullptr;
    ANativeWindow* window = nullptr;
};

HostImage g_host;

// The vendor library's platform half is initialised on a thread the archive
// starts (see StartHostImage), so the handles and the answer it produces are
// shared between that thread and this file's entry points. Written once, before
// any archive code runs.
std::vector<void*> g_nvsi_handles;
std::atomic<int> g_nvsi_status{-1};

// Opens the archive's other 64-bit images before the entry point's own.
//
// libwitness lists libnvsi as DT_NEEDED, and the linker resolves that name
// against the libraries already mapped and the application's own library
// directory: the folder the file was opened from is never searched. The class
// loader put the archive's images next to each other, so they are opened here,
// by path, and their sonames become reachable for the entry point that follows.
// Dependencies are not ordered on disk, so the pass repeats while it makes
// progress; what is still left cannot be opened at all.
std::vector<void*> PreloadHostLibraries(const std::string& library) {
    const std::size_t slash = library.find_last_of('/');
    const std::string directory = slash == std::string::npos ? "." : library.substr(0, slash);
    DIR* dir = ::opendir(directory.c_str());
    if (dir == nullptr) {
        return {};
    }
    std::vector<std::string> pending;
    while (const dirent* entry = ::readdir(dir)) {
        const std::string name = entry->d_name;
        if (name.size() <= 3 || name.compare(name.size() - 3, 3, ".so") != 0) {
            continue;
        }
        const std::string path = directory + "/" + name;
        if (path != library) {
            pending.push_back(path);
        }
    }
    ::closedir(dir);
    std::vector<std::pair<std::string, std::string>> missing;
    std::vector<void*> opened;
    for (bool progress = true; progress && !pending.empty();) {
        progress = false;
        missing.clear();
        for (std::size_t i = 0; i < pending.size();) {
            if (void* handle = ::dlopen(pending[i].c_str(), RTLD_NOW | RTLD_GLOBAL)) {
                ARMBAT_LOG_INFO("Armbat", "host image: preloaded %s", pending[i].c_str());
                opened.push_back(handle);
                pending.erase(pending.begin() + static_cast<std::ptrdiff_t>(i));
                progress = true;
            } else {
                const char* error = ::dlerror();
                missing.emplace_back(pending[i], error != nullptr ? error : "cannot open");
                ++i;
            }
        }
    }
    // Reporting the reason is the point: a leftover is a dependency the archive
    // needs and this device cannot provide.
    for (const auto& [path, reason] : missing) {
        ARMBAT_LOG_INFO("Armbat", "host image: %s: %s", path.c_str(), reason.c_str());
    }
    return opened;
}

std::string StartHostImage(JNIEnv* env) {
    g_host.activity = new (std::nothrow) ANativeActivity();
    g_host.callbacks = new (std::nothrow) ANativeActivityCallbacks();
    if (g_host.activity == nullptr || g_host.callbacks == nullptr) {
        return "host image: out of memory";
    }
    std::memset(g_host.activity, 0, sizeof(ANativeActivity));
    std::memset(g_host.callbacks, 0, sizeof(ANativeActivityCallbacks));
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        return "host image: no Java VM";
    }
    g_host.activity->callbacks = g_host.callbacks;
    g_host.activity->vm = vm;
    g_host.activity->env = env;
    g_host.activity->clazz = g_host.clazz;
    g_host.activity->internalDataPath = g_host.internal_path.c_str();
    g_host.activity->externalDataPath = g_host.external_path.c_str();
    g_host.activity->sdkVersion = g_host.sdk;
    g_host.activity->instance = nullptr;
    g_host.activity->assetManager =
        g_host.assets != nullptr ? AAssetManager_fromJava(env, g_host.assets) : nullptr;
    g_host.activity->obbPath = g_host.obb_path.c_str();

    // The archive's other images are opened first, so the entry point's own
    // DT_NEEDED names resolve; see PreloadHostLibraries. The NVIDIA software
    // then has to be told which Java VM it lives in: the game calls into it from
    // its own threads, and without that initialisation they dereference null.
    //
    // That call cannot be made from here. The library finds its Java half by
    // name through the class loader of the Java frame that called it, and this
    // thread's frame belongs to the container, which does not carry the class
    // the archive ships. The platform activity of the archive does belong to the
    // archive's loader, so it starts a thread of its own for the call; the
    // native world waits here for the answer, because the game's threads begin
    // using the library immediately after this point.
    g_nvsi_handles = PreloadHostLibraries(g_host.library);
    g_nvsi_status.store(-1, std::memory_order_relaxed);
    if (!g_nvsi_handles.empty()) {
        // FindClass resolves against the native method's own declaring class,
        // which is the container's: the answer would be the framework's
        // NativeActivity, not the archive's platform one. The loader the
        // archive's classes live in is the one to ask.
        jclass platform = nullptr;
        if (g_bound_loader != nullptr) {
            jclass loader_type = env->GetObjectClass(g_bound_loader);
            const jmethodID load =
                env->GetMethodID(loader_type, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
            jstring name = env->NewStringUTF("android.app.NativeActivity");
            platform = static_cast<jclass>(env->CallObjectMethod(g_bound_loader, load, name));
            env->DeleteLocalRef(name);
            env->DeleteLocalRef(loader_type);
        }
        if (platform == nullptr) {
            ARMBAT_LOG_INFO("Armbat", "host image: no platform activity class");
        } else {
            const jmethodID start = env->GetStaticMethodID(platform, "nvsiInitThread", "()V");
            if (start == nullptr) {
                ARMBAT_LOG_INFO("Armbat", "host image: the platform activity has no nvsiInitThread");
            } else {
                env->CallStaticVoidMethod(platform, start);
                ARMBAT_LOG_INFO("Armbat", "host image: started the vendor init thread");
            }
            env->DeleteLocalRef(platform);
        }
        if (env->ExceptionCheck()) {
            ARMBAT_LOG_INFO("Armbat", "host image: the vendor init thread could not start");
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
        for (int waited = 0; waited < 3000 && g_nvsi_status.load() < 0; waited += 10) {
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        }
        if (g_nvsi_status.load() < 0) {
            ARMBAT_LOG_INFO("Armbat", "host image: the vendor library is not ready yet");
        }
    }
    void* image = ::dlopen(g_host.library.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (image == nullptr) {
        const char* error = ::dlerror();
        return "host image: " + std::string(error != nullptr ? error : "cannot open the library");
    }
    // The platform makes this call when it maps a library the Java side loaded;
    // this image is mapped here, so the call is the container's.
    using OnLoad = jint (*)(JavaVM*, void*);
    if (const auto on_load = reinterpret_cast<OnLoad>(::dlsym(image, "JNI_OnLoad"));
        on_load != nullptr) {
        const jint version = on_load(vm, nullptr);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        ARMBAT_LOG_INFO("Armbat", "host image: JNI_OnLoad returned 0x%x",
                        static_cast<int>(version));
    }

    using OnCreate = void (*)(ANativeActivity*, void*, size_t);
    const auto entry = reinterpret_cast<OnCreate>(::dlsym(image, "ANativeActivity_onCreate"));
    if (entry == nullptr) {
        return "host image: the archive exports no ANativeActivity_onCreate";
    }
    entry(g_host.activity, nullptr, 0);
    char text[160];
    std::snprintf(text, sizeof(text), "host image started: sdk=%d assets=%d", g_host.sdk,
                  g_host.activity->assetManager != nullptr ? 1 : 0);
    return text;
}

// The activity lifecycle the stand-in delivers, in the callback order the
// platform uses. The stand-in numbers its events the way the container did for
// a guest, which is not that order, so the mapping stays here.
void HostLifecycle(jint event) {
    ANativeActivityCallbacks* callbacks = g_host.callbacks;
    ANativeActivity* activity = g_host.activity;
    if (callbacks == nullptr || activity == nullptr) {
        return;
    }
    switch (event) {
        case 0:
            if (callbacks->onStart != nullptr) {
                callbacks->onStart(activity);
            }
            break;
        case 1:
            if (callbacks->onResume != nullptr) {
                callbacks->onResume(activity);
            }
            break;
        case 3:
            if (callbacks->onPause != nullptr) {
                callbacks->onPause(activity);
            }
            break;
        case 4:
            if (callbacks->onStop != nullptr) {
                callbacks->onStop(activity);
            }
            break;
        case 5:
            if (callbacks->onDestroy != nullptr) {
                callbacks->onDestroy(activity);
            }
            break;
        case 6:
            if (callbacks->onWindowFocusChanged != nullptr) {
                callbacks->onWindowFocusChanged(activity, 1);
            }
            break;
        default:
            break;
    }
}

}  // namespace

// The archive's Java activity, handed over before onCreate. ANativeActivity.clazz
// is a global reference the platform makes before it calls the native entry
// point, and an archive that forwards its input to the Java side reads it on
// every touch: Unity's forwardMotionEventToDalvik looks mUnityPlayer up through
// it and drops the event when the field cannot be reached.
// The vendor library's own initialisation entry, called from a thread of the
// archive's class loader (the platform activity starts it, see StartHostImage).
// It is deliberately not serialised on the container's mutex: the caller of
// create holds that mutex until the native world is running, and this call has
// to happen inside that window.
extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_nvsiInit(JNIEnv* env, jobject /*self*/) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        return -1;
    }
    ARMBAT_LOG_INFO("Armbat", "host image: nvsiInit entered with %zu libraries",
                    g_nvsi_handles.size());
    // Whether the archive's class is reachable from this thread decides the
    // whole call: the library looks it up itself and gives up when the lookup
    // fails, so the answer is logged before the vendor code runs. Doing the
    // lookup here also shows whether it is the lookup or the vendor code that
    // never returns.
    if (jclass probe = env->FindClass("com/nvidia/nvsi/NvSecureInterfaceUtil")) {
        ARMBAT_LOG_INFO("Armbat", "host image: vendor class found");
        env->DeleteLocalRef(probe);
    } else {
        ARMBAT_LOG_INFO("Armbat", "host image: vendor class missing");
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    using NvsiInit = int (*)(JavaVM*);
    int status = 0;
    for (void* handle : g_nvsi_handles) {
        const auto init = reinterpret_cast<NvsiInit>(::dlsym(handle, "nvsiInitJNI"));
        if (init == nullptr) {
            continue;
        }
        ARMBAT_LOG_INFO("Armbat", "host image: calling nvsiInitJNI at %p",
                        reinterpret_cast<void*>(init));
        status = init(vm);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        ARMBAT_LOG_INFO("Armbat", "host image: nvsiInitJNI returned %d", status);
    }
    g_nvsi_status.store(status, std::memory_order_relaxed);
    return status;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_activity(JNIEnv* env, jobject /*self*/, jobject activity) {
    const std::lock_guard lock(g_mutex);
    if (activity == nullptr) {
        return;
    }
    // A 64-bit archive gets the activity the platform would have given it. The
    // reference outlives the call, so it is a global one, replaced when a new
    // activity arrives.
    if (!g_host.library.empty()) {
        if (g_host.clazz != nullptr) {
            env->DeleteGlobalRef(g_host.clazz);
        }
        g_host.clazz = env->NewGlobalRef(activity);
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    g_container->SetActivityObject(g_container->Jni().KeepObject(env, activity));
}

// The archive's AssetManager, handed over by the stand-in activity before
// onCreate. A native activity never converts the Java object itself: the
// platform does it with AAssetManager_fromJava and puts the pointer in
// ANativeActivity.assetManager, which is where the archive reads it from. Doing
// it here is the same step at the same point in the launch.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_assets(JNIEnv* env, jobject /*self*/, jobject manager) {
    const std::lock_guard lock(g_mutex);
    if (g_container == nullptr || !g_container->Started()) {
        ARMBAT_LOG_WARN("Armbat", "native activity: asset manager before the container started");
        return;
    }
    const std::uint32_t handle = armbat::RegisterAssetManager(env, manager);
    g_container->SetGuestAssetManager(handle);
    ARMBAT_LOG_INFO("Armbat", "native activity: asset manager handle 0x%08x", handle);
}

// Called by the container's stand-in for android.app.NativeActivity once the
// guest's Java part has reached onCreate. This is where the archive's own
// ANativeActivity_onCreate will run, under the JIT, with the surface and the
// asset manager the container hands it.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_create(JNIEnv* env, jobject /*self*/, jobject /*surface*/) {
    const std::lock_guard lock(g_mutex);
    ARMBAT_LOG_INFO("Armbat", "guest native activity requested");
    if (!g_host.library.empty()) {
        LogLines(StartHostImage(env));
        g_input_live.store(true, std::memory_order_relaxed);
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        ARMBAT_LOG_ERROR("Armbat", "native activity: no container");
        return;
    }
    ApplyMouseInputMode();
    ApplyMousePointerHooks();
    const std::string report = g_container->StartNativeActivity(std::string());
    LogLines(report);
    g_input_live.store(true, std::memory_order_relaxed);
}

// The archive's 64-bit activity image, the asset manager that carries its APK
// and the roots the platform would have handed it. Kotlin arms this before the
// stand-in NativeActivity reaches onCreate; the entry point runs from create().
extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_hostImage(JNIEnv* env, jobject /*self*/, jstring library,
                                       jobject assets, jstring internal_path,
                                       jstring external_path, jstring obb_path, jint sdk) {
    const std::lock_guard lock(g_mutex);
    g_host.library = StringOf(env, library);
    g_host.internal_path = StringOf(env, internal_path);
    g_host.external_path = StringOf(env, external_path);
    g_host.obb_path = StringOf(env, obb_path);
    g_host.sdk = sdk;
    if (g_host.assets != nullptr) {
        env->DeleteGlobalRef(g_host.assets);
    }
    g_host.assets = assets != nullptr ? env->NewGlobalRef(assets) : nullptr;
    return env->NewStringUTF(("host image: " + g_host.library).c_str());
}

// The host window behind the guest's surface. ANativeWindow_fromSurface is the
// platform's own way in, and it keeps the surface's lifetime in the framework's
// hands instead of the container's. A handle holds one reference to its window:
// the one taken when the window was registered, given back when the surface is
// gone, so a pause/resume cycle does not leave a buffer queue behind.
namespace {

using WindowFromSurface = void* (*)(JNIEnv*, jobject);

WindowFromSurface WindowFromSurfaceEntry() {
    static const auto entry = [] {
        void* library = ::dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        return library != nullptr
                   ? reinterpret_cast<WindowFromSurface>(::dlsym(library, "ANativeWindow_fromSurface"))
                   : nullptr;
    }();
    return entry;
}

void ReleaseWindow(void* window) {
    using Release = void (*)(void*);
    static const auto release = [] {
        void* library = ::dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        return library != nullptr
                   ? reinterpret_cast<Release>(::dlsym(library, "ANativeWindow_release"))
                   : nullptr;
    }();
    if (window != nullptr && release != nullptr) {
        release(window);
    }
}

// The framework reports the activity's content rectangle as the window is laid
// out; app_glue turns it into APP_CMD_CONTENT_RECT_CHANGED, and an engine that
// sizes its drawable from app->contentRect never learns the size without it.
void DeliverContentRect(ANativeActivityCallbacks* callbacks, ANativeActivity* activity,
                        ANativeWindow* window) {
    if (callbacks == nullptr || activity == nullptr || window == nullptr ||
        callbacks->onContentRectChanged == nullptr) {
        return;
    }
    ARect rect{0, 0, ANativeWindow_getWidth(window), ANativeWindow_getHeight(window)};
    callbacks->onContentRectChanged(activity, &rect);
}

// The window the current surface produced and whether its reference is the
// container's to give back. A window the archive asked for itself is already in
// the handle table with the archive's reference, and the container must not
// release that one.
void* g_window = nullptr;
bool g_window_owned = false;

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_windowCreated(JNIEnv* env, jobject /*self*/, jobject surface) {
    const WindowFromSurface from_surface = WindowFromSurfaceEntry();

    const std::lock_guard lock(g_mutex);
    if (!g_host.library.empty()) {
        void* window =
            (surface != nullptr && from_surface != nullptr) ? from_surface(env, surface) : nullptr;
        ANativeWindow* host_window = static_cast<ANativeWindow*>(window);
        g_host.window = host_window;
        // Phase 3 of the render plan, off by default. The bridge takes its own
        // reference, so the ownership below is unchanged: it only gives a swap
        // somewhere to ask whether the surface is still alive.
        armbat::RenderBridge::Instance().Attach(
            host_window, host_window != nullptr ? ANativeWindow_getWidth(host_window) : 0,
            host_window != nullptr ? ANativeWindow_getHeight(host_window) : 0);
        if (host_window != nullptr) {
            // A SurfaceView's buffer queue starts in RGB_565. An engine asks the
            // platform for another format through a work fd the container has no
            // counterpart for, so its request is lost; the window is put into the
            // 8888 mode every GL renderer expects before it is handed over.
            ANativeWindow_setBuffersGeometry(host_window, 0, 0, WINDOW_FORMAT_RGBA_8888);
        }
        ARMBAT_LOG_INFO("Armbat", "host window: %p %dx%d format=%d", window,
                        host_window != nullptr ? ANativeWindow_getWidth(host_window) : 0,
                        host_window != nullptr ? ANativeWindow_getHeight(host_window) : 0,
                        host_window != nullptr ? ANativeWindow_getFormat(host_window) : 0);
        if (host_window != nullptr && g_host.callbacks != nullptr) {
            if (g_host.callbacks->onNativeWindowCreated != nullptr) {
                g_host.callbacks->onNativeWindowCreated(g_host.activity, host_window);
            }
            DeliverContentRect(g_host.callbacks, g_host.activity, host_window);
            if (g_host.callbacks->onNativeWindowRedrawNeeded != nullptr) {
                g_host.callbacks->onNativeWindowRedrawNeeded(g_host.activity, host_window);
            }
        }
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    void* window = (surface != nullptr && from_surface != nullptr)
                       ? from_surface(env, surface)
                       : nullptr;
    ARMBAT_LOG_INFO("Armbat", "guest window: %p", window);
    // A SurfaceView's buffer queue starts in RGB_565, and the archive asks for
    // another format through a work fd the container has no counterpart for, so
    // its request is lost. Every GL renderer here expects 8888, and a window
    // left in 565 is what an engine draws into and presents black. The host
    // window is put in the same mode before it is handed over.
    if (window != nullptr) {
        ANativeWindow_setBuffersGeometry(static_cast<ANativeWindow*>(window), 0, 0,
                                         WINDOW_FORMAT_RGBA_8888);
        ARMBAT_LOG_INFO("Armbat", "guest window geometry: %dx%d format=%d",
                        ANativeWindow_getWidth(static_cast<ANativeWindow*>(window)),
                        ANativeWindow_getHeight(static_cast<ANativeWindow*>(window)),
                        ANativeWindow_getFormat(static_cast<ANativeWindow*>(window)));
    }
    armbat::RenderBridge::Instance().Attach(
        static_cast<ANativeWindow*>(window),
        window != nullptr ? ANativeWindow_getWidth(static_cast<ANativeWindow*>(window)) : 0,
        window != nullptr ? ANativeWindow_getHeight(static_cast<ANativeWindow*>(window)) : 0);
    g_window_owned = window != nullptr && armbat::FindHostHandle(window) == 0;
    if (!g_window_owned) {
        ReleaseWindow(window);
    }
    g_window = window;
    LogLines(g_container->SetNativeWindow(window));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_windowDestroyed(JNIEnv*, jobject /*self*/) {
    // The surface is about to go: a swap that arrives after this must not reach
    // the driver holding a window the framework is tearing down.
    armbat::RenderBridge::Instance().Detach();
    const std::lock_guard lock(g_mutex);
    if (!g_host.library.empty()) {
        if (g_host.activity != nullptr && g_host.callbacks != nullptr &&
            g_host.callbacks->onNativeWindowDestroyed != nullptr) {
            g_host.callbacks->onNativeWindowDestroyed(g_host.activity, g_host.window);
        }
        if (g_host.window != nullptr) {
            ReleaseWindow(g_host.window);
        }
        g_host.window = nullptr;
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    // The archive is told first: onNativeWindowDestroyed is the last call that
    // may still name the window.
    LogLines(g_container->SetNativeWindow(nullptr));
    if (g_window_owned) {
        ReleaseWindow(g_window);
    }
    g_window_owned = false;
    g_window = nullptr;
}

// The window the archive draws into was re-laid out: its surface has a new
// size. The platform tells the activity that its window was resized and that it
// needs a redraw, and an engine that lays out from the callback -- rather than
// asking EGL for the surface size every frame -- only learns about a rotation
// this way.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_windowResized(JNIEnv*, jobject /*self*/) {
    const std::lock_guard lock(g_mutex);
    if (!g_host.library.empty()) {
        if (g_host.activity != nullptr && g_host.callbacks != nullptr) {
            if (g_host.callbacks->onNativeWindowResized != nullptr) {
                g_host.callbacks->onNativeWindowResized(g_host.activity, g_host.window);
            }
            if (g_host.callbacks->onNativeWindowRedrawNeeded != nullptr) {
                g_host.callbacks->onNativeWindowRedrawNeeded(g_host.activity, g_host.window);
            }
            DeliverContentRect(g_host.callbacks, g_host.activity, g_host.window);
        }
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    LogLines(g_container->ResizeNativeWindow());
}

// A native activity reads its touches from the window's input queue, and the
// platform hands that queue over when the window becomes active -- whatever
// view the archive chose to put in it. The stand-in for android.app.NativeActivity
// delivers it with the surface it hands over; this entry is for an archive that
// installs its own surface and never names one to the container.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_inputQueue(JNIEnv*, jobject /*self*/) {
    const std::lock_guard lock(g_mutex);
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    LogLines(g_container->SetNativeInputQueue());
}

namespace {

// MotionEvent's accessors, looked up once. Touches arrive up to 120 times a
// second and each one crosses JNI a dozen times, so the lookups cannot repeat.
struct MotionAccessors {
    jmethodID action = nullptr;
    jmethodID pointer_count = nullptr;
    jmethodID pointer_id = nullptr;
    jmethodID x = nullptr;
    jmethodID y = nullptr;
    jmethodID raw_x = nullptr;
    jmethodID raw_y = nullptr;
    jmethodID pressure = nullptr;
    jmethodID size = nullptr;
    jmethodID tool_type = nullptr;
    jmethodID source = nullptr;
    jmethodID device_id = nullptr;
    jmethodID meta_state = nullptr;
    jmethodID flags = nullptr;
    jmethodID edge_flags = nullptr;
    jmethodID down_time = nullptr;
    jmethodID event_time = nullptr;
    // Pontos intermediários que o Android juntou no mesmo MOVE. Sem eles um
    // arrasto rápido chega ao jogo como um salto só e o giro é limitado.
    jmethodID history_size = nullptr;
    jmethodID historical_x = nullptr;
    jmethodID historical_y = nullptr;
    jmethodID historical_event_time = nullptr;
    // A joystick or a mouse answers its state through this one; a touch never
    // asks for it.
    jmethodID axis_value = nullptr;
};

const MotionAccessors& Accessors(JNIEnv* env, jobject event) {
    static MotionAccessors accessors;
    if (accessors.pointer_count != nullptr) {
        return accessors;
    }
    jclass type = env->GetObjectClass(event);
    if (type == nullptr) {
        return accessors;
    }
    accessors.action = env->GetMethodID(type, "getAction", "()I");
    accessors.pointer_count = env->GetMethodID(type, "getPointerCount", "()I");
    accessors.pointer_id = env->GetMethodID(type, "getPointerId", "(I)I");
    accessors.x = env->GetMethodID(type, "getX", "(I)F");
    accessors.y = env->GetMethodID(type, "getY", "(I)F");
    accessors.raw_x = env->GetMethodID(type, "getRawX", "(I)F");
    accessors.raw_y = env->GetMethodID(type, "getRawY", "(I)F");
    accessors.pressure = env->GetMethodID(type, "getPressure", "(I)F");
    accessors.size = env->GetMethodID(type, "getSize", "(I)F");
    accessors.tool_type = env->GetMethodID(type, "getToolType", "(I)I");
    accessors.source = env->GetMethodID(type, "getSource", "()I");
    accessors.device_id = env->GetMethodID(type, "getDeviceId", "()I");
    accessors.meta_state = env->GetMethodID(type, "getMetaState", "()I");
    accessors.flags = env->GetMethodID(type, "getFlags", "()I");
    accessors.edge_flags = env->GetMethodID(type, "getEdgeFlags", "()I");
    accessors.down_time = env->GetMethodID(type, "getDownTime", "()J");
    accessors.event_time = env->GetMethodID(type, "getEventTime", "()J");
    accessors.history_size = env->GetMethodID(type, "getHistorySize", "()I");
    accessors.historical_x = env->GetMethodID(type, "getHistoricalX", "(II)F");
    accessors.historical_y = env->GetMethodID(type, "getHistoricalY", "(II)F");
    accessors.historical_event_time = env->GetMethodID(type, "getHistoricalEventTime", "(I)J");
    accessors.axis_value = env->GetMethodID(type, "getAxisValue", "(I)F");
    env->DeleteLocalRef(type);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    return accessors;
}

// KeyEvent's accessors, looked up once: the ids stay valid for the life of the
// process and a back press must not repeat ten JNI lookups.
struct KeyAccessors {
    jmethodID action = nullptr;
    jmethodID key_code = nullptr;
    jmethodID meta_state = nullptr;
    jmethodID repeat_count = nullptr;
    jmethodID source = nullptr;
    jmethodID device_id = nullptr;
    jmethodID flags = nullptr;
    jmethodID scan_code = nullptr;
    jmethodID down_time = nullptr;
    jmethodID event_time = nullptr;
};

const KeyAccessors& AccessorsForKey(JNIEnv* env, jobject event) {
    static KeyAccessors accessors;
    if (accessors.key_code != nullptr) {
        return accessors;
    }
    jclass type = env->GetObjectClass(event);
    if (type == nullptr) {
        return accessors;
    }
    accessors.action = env->GetMethodID(type, "getAction", "()I");
    accessors.key_code = env->GetMethodID(type, "getKeyCode", "()I");
    accessors.meta_state = env->GetMethodID(type, "getMetaState", "()I");
    accessors.repeat_count = env->GetMethodID(type, "getRepeatCount", "()I");
    accessors.source = env->GetMethodID(type, "getSource", "()I");
    accessors.device_id = env->GetMethodID(type, "getDeviceId", "()I");
    accessors.flags = env->GetMethodID(type, "getFlags", "()I");
    accessors.scan_code = env->GetMethodID(type, "getScanCode", "()I");
    accessors.down_time = env->GetMethodID(type, "getDownTime", "()J");
    accessors.event_time = env->GetMethodID(type, "getEventTime", "()J");
    env->DeleteLocalRef(type);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    return accessors;
}

}  // namespace

// Every touch the guest's window receives, already translated into the
// archive's own pixels by the guest frame. A native activity reads its input
// through AInputQueue, never through the view it drew on, so the event is
// queued there and the archive's own loop picks it up -- the same path the
// platform gives a native activity on a device.
//
// Answers true when the event went to the queue. An archive that has not taken
// the queue is an ordinary Java window: the frame then offers the event to its
// activity, which dispatches it to the views.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_armbat_GuestNatives_touch(JNIEnv* env, jobject /*self*/, jobject event) {
    if (event == nullptr || !g_input_live.load(std::memory_order_relaxed)) {
        return JNI_FALSE;
    }
    if (armbat::GuestInputQueue::Instance().ReadFd() < 0) {
        return JNI_FALSE;
    }
    const MotionAccessors& methods = Accessors(env, event);
    if (methods.action == nullptr || methods.x == nullptr || methods.raw_x == nullptr ||
        methods.pointer_count == nullptr) {
        return JNI_FALSE;
    }
    armbat::InputEvent input;
    input.type = 2;  // AINPUT_EVENT_TYPE_MOTION
    input.action = env->CallIntMethod(event, methods.action);
    input.source = env->CallIntMethod(event, methods.source);
    input.device_id = env->CallIntMethod(event, methods.device_id);
    input.meta_state = env->CallIntMethod(event, methods.meta_state);
    input.flags = env->CallIntMethod(event, methods.flags);
    input.edge_flags = env->CallIntMethod(event, methods.edge_flags);
    input.down_time = env->CallLongMethod(event, methods.down_time);
    input.event_time = env->CallLongMethod(event, methods.event_time);
    const jint count = env->CallIntMethod(event, methods.pointer_count);
    for (jint index = 0; index < count && index < 10; ++index) {
        armbat::InputPointer pointer;
        pointer.id = env->CallIntMethod(event, methods.pointer_id, index);
        pointer.x = env->CallFloatMethod(event, methods.x, index);
        pointer.y = env->CallFloatMethod(event, methods.y, index);
        // A native activity whose window covers the display sees raw and local
        // coordinates in the same space; the guest's window is the whole virtual
        // screen, so they agree here as well. The event's own raw coordinates
        // describe the phone and are of no use to the guest: forwarding them
        // made every position outside the letterbox land somewhere else.
        pointer.raw_x = pointer.x;
        pointer.raw_y = pointer.y;
        pointer.pressure = env->CallFloatMethod(event, methods.pressure, index);
        pointer.size = env->CallFloatMethod(event, methods.size, index);
        if (methods.tool_type != nullptr) {
            pointer.tool_type = env->CallIntMethod(event, methods.tool_type, index);
        }
        input.pointers.push_back(pointer);
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    if (input.pointers.empty()) {
        return JNI_FALSE;
    }
    // O Android entrega um MOVE com os pontos intermediários no histórico.
    // O guest lê um evento por vez e não tem histórico próprio: enfileirar os
    // pontos aqui é o que faz a câmera acompanhar um deslize rápido.
    if ((input.action & 0xFF) == 2 && methods.history_size != nullptr &&
        methods.historical_x != nullptr && methods.historical_y != nullptr &&
        methods.historical_event_time != nullptr) {
        const jint history = env->CallIntMethod(event, methods.history_size);
        const jint samples = history > 64 ? 64 : history;
        for (jint position = 0; position < samples; ++position) {
            armbat::InputEvent sample = input;
            sample.event_time = env->CallLongMethod(event, methods.historical_event_time, position);
            for (jint index = 0; index < count &&
                 static_cast<std::size_t>(index) < sample.pointers.size(); ++index) {
                const jfloat x = env->CallFloatMethod(event, methods.historical_x, index, position);
                const jfloat y = env->CallFloatMethod(event, methods.historical_y, index, position);
                auto& pointer = sample.pointers[static_cast<std::size_t>(index)];
                pointer.x = x;
                pointer.y = y;
                pointer.raw_x = x;
                pointer.raw_y = y;
            }
            armbat::GuestInputQueue::Instance().Push(std::move(sample));
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return JNI_FALSE;
        }
    }
    if (g_first_touch.exchange(false, std::memory_order_relaxed)) {
        ARMBAT_LOG_INFO("Armbat", "input: first touch action=%d pointers=%d x=%.1f y=%.1f",
                        static_cast<int>(input.action),
                        static_cast<int>(input.pointers.size()), input.pointers[0].x,
                        input.pointers[0].y);
    }
    // The archive took the queue and reads it on its own thread; the event is
    // now the queue's, and the Java view tree is not offered it again. The
    // archive reaches Java with the copy it dispatches itself, which is what
    // the platform does for a window that took its input queue.
    return armbat::GuestInputQueue::Instance().Push(std::move(input)) ? JNI_TRUE : JNI_FALSE;
}

// One key the guest's window received. A native activity reads every key
// through AInputQueue: the platform's NativeActivity takes its window's input
// queue, so neither the view tree nor the activity's own dispatchKeyEvent sees
// a key the archive's native loop is waiting for. The event is queued as
// AINPUT_EVENT_TYPE_KEY and reaches the archive through the AKeyEvent family,
// in the shape a device gives it.
//
// Answers true when the event went to the queue. An archive without a native
// input loop is an ordinary Java window, and the caller delivers the key to its
// activity instead.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_armbat_GuestNatives_key(JNIEnv* env, jobject /*self*/, jobject event) {
    if (event == nullptr || !g_input_live.load(std::memory_order_relaxed)) {
        return JNI_FALSE;
    }
    if (armbat::GuestInputQueue::Instance().ReadFd() < 0) {
        return JNI_FALSE;
    }
    const KeyAccessors& methods = AccessorsForKey(env, event);
    if (methods.action == nullptr || methods.key_code == nullptr ||
        methods.event_time == nullptr) {
        return JNI_FALSE;
    }
    armbat::InputEvent input;
    input.type = 1;  // AINPUT_EVENT_TYPE_KEY
    input.action = env->CallIntMethod(event, methods.action);
    input.key_code = env->CallIntMethod(event, methods.key_code);
    input.meta_state = env->CallIntMethod(event, methods.meta_state);
    input.repeat_count = env->CallIntMethod(event, methods.repeat_count);
    input.source = env->CallIntMethod(event, methods.source);
    input.device_id = env->CallIntMethod(event, methods.device_id);
    input.flags = env->CallIntMethod(event, methods.flags);
    input.scan_code = env->CallIntMethod(event, methods.scan_code);
    input.down_time = env->CallLongMethod(event, methods.down_time);
    input.event_time = env->CallLongMethod(event, methods.event_time);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
        return armbat::GuestInputQueue::Instance().Push(std::move(input)) ? JNI_TRUE : JNI_FALSE;
}

// One generic motion event: a joystick or a gamepad. The platform splits a
// controller between two event types -- its sticks and triggers are axes of a
// motion event, its buttons are key events -- and the archive reads the axes
// through AMotionEvent_getAxisValue, so they travel with the event instead of
// pointers. A touch never comes here, and neither does a mouse: a mouse goes to
// the engine's own Mouse::feed, which is the only queue its look reads (see
// feedMouse).
extern "C" JNIEXPORT jboolean JNICALL
PushGenericMotion(JNIEnv* env, jobject event) {
    if (event == nullptr || !g_input_live.load(std::memory_order_relaxed)) {
        return JNI_FALSE;
    }
    if (armbat::GuestInputQueue::Instance().ReadFd() < 0) {
        return JNI_FALSE;
    }
    const MotionAccessors& methods = Accessors(env, event);
    if (methods.axis_value == nullptr || methods.action == nullptr) {
        return JNI_FALSE;
    }
    armbat::InputEvent input;
    input.type = 2;  // AINPUT_EVENT_TYPE_MOTION
    input.has_axes = true;
    input.action = env->CallIntMethod(event, methods.action);
    input.source = env->CallIntMethod(event, methods.source);
    input.device_id = env->CallIntMethod(event, methods.device_id);
    input.meta_state = env->CallIntMethod(event, methods.meta_state);
    input.flags = env->CallIntMethod(event, methods.flags);
    input.edge_flags = env->CallIntMethod(event, methods.edge_flags);
    input.down_time = env->CallLongMethod(event, methods.down_time);
    input.event_time = env->CallLongMethod(event, methods.event_time);
    // The whole axis space: the platform keeps every axis an input device
    // reports, and which ones matter is the archive's decision.
    for (int axis = 0; axis < 64; ++axis) {
        input.axes[axis] = env->CallFloatMethod(event, methods.axis_value, axis);
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    // A generic motion event still names one pointer on the platform, at the
    // origin of the axis space; the archive reads the axes, not the pointer.
    armbat::InputPointer pointer;
    pointer.x = env->CallFloatMethod(event, methods.x, 0);
    pointer.y = env->CallFloatMethod(event, methods.y, 0);
    pointer.raw_x = pointer.x;
    pointer.raw_y = pointer.y;
    pointer.tool_type = env->CallIntMethod(event, methods.tool_type, 0);
    input.pointers.push_back(pointer);
    const int motion_action = input.action;
    const int motion_source = input.source;
    // Device 0: o guest não conhece os ids de dispositivo do host, e o
    // caminho do Android procura o dispositivo pelo id.
    input.device_id = 0;
    const bool pushed = armbat::GuestInputQueue::Instance().Push(std::move(input));
    // A click, not every move: a real mouse reports hundreds of moves a second
    // and the log would be the slowest part of the input path. Moves are
    // throttled on the Java side.
    static int motion_logs = 0;
    static auto last_motion_log = std::chrono::steady_clock::now();
    const auto motion_now = std::chrono::steady_clock::now();
    if (motion_now - last_motion_log > std::chrono::seconds(1)) {
        last_motion_log = motion_now;
        ++motion_logs;
        ARMBAT_LOG_INFO("Armbat", "input: motion action=%d source=0x%x x=%.1f y=%.1f pushed=%d",
                        motion_action, motion_source, pointer.x, pointer.y, pushed ? 1 : 0);
    }
    return pushed ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_armbat_GuestNatives_motion(JNIEnv* env, jobject /*self*/, jobject event) {
    return PushGenericMotion(env, event);
}

// ---- mouse nativo ---------------------------------------------------------
//
// O 1.2.8 exporta Mouse::feed, o mesmo ponto que o mcpelauncher chama no
// Linux: (botão, estado, x, y, dx, dy). O modo teclado-e-mouse do motor lê
// essa fila; não há evento Android no caminho, e um mouse de verdade entra no
// jogo como no desktop. O símbolo é procurado nos módulos já mapeados e o
// endereço fica guardado.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_armbat_GuestNatives_feedMouse(JNIEnv*, jobject /*self*/, jint button, jint state,
                                       jint x, jint y, jint dx, jint dy) {
    if (!g_container) {
        return JNI_FALSE;
    }
    static std::uint32_t feed = 0;
    if (feed == 0) {
        // O libminecraftpe.so é mapeado pelo próprio container, não por
        // dlopen: o símbolo é procurado na tabela de exports das imagens
        // carregadas, não no DynamicLoader.
        feed = g_container->Export("_ZN5Mouse4feedEccssss");
        if (feed == 0) {
            feed = g_container->Export("_ZN5Mouse4feedEccss");
        }
        ARMBAT_LOG_INFO("Armbat", "input: Mouse::feed at 0x%08x", static_cast<unsigned>(feed));
    }
    if (feed == 0) {
        return JNI_FALSE;
    }
    // A ABI é (char, char, short, short, short, short): cada argumento vai
    // alargado para 32 bits, como o EABI exige.
    const std::uint32_t wide_button = static_cast<std::uint8_t>(button);
    const std::uint32_t wide_state = static_cast<std::uint8_t>(state);
    const std::uint32_t wide_x = static_cast<std::uint16_t>(x);
    const std::uint32_t wide_y = static_cast<std::uint16_t>(y);
    const std::uint32_t wide_dx = static_cast<std::uint16_t>(dx);
    const std::uint32_t wide_dy = static_cast<std::uint16_t>(dy);
    std::uint32_t result = 0;
    std::uint32_t high = 0;
    // O motor roda na thread dele: a chamada recebe um contexto de guest
    // nesta thread (a do toque), como qualquer entrada vinda da plataforma.
    if (!g_container->RunOnGuestThread(feed,
                                       {wide_button, wide_state, wide_x, wide_y, wide_dx, wide_dy},
                                       &result, &high)) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// ---- modo de entrada do motor ---------------------------------------------
//
// O esquema de controle é escolhido uma vez, no início, e vem da plataforma:
// `AppPlatform::getDefaultInputMode()` traduz o tipo de plataforma em
// `InputMode`, e o Android se declara celular -- tipo 1, que cai em toque
// (Mouse = 1, Touch = 2, Gamepad = 3, MotionController = 4). O mcpelauncher não
// precisa disso porque no Linux a plataforma se declara desktop.
//
// Em toque o `MouseMapper` continua rodando e enfileirando as direções do
// mouse como `InputMode::Mouse`, mas o mapeamento em vigor é o de toque e elas
// são descartadas: o cursor dos menus anda (a posição do ponteiro não depende do
// modo) e o mundo não gira. É o que este container mostrava.
//
// O override do Android é um salto de duas instruções; a entrada passa a
// devolver Mouse. A escrita é feita antes da atividade começar, quando nenhum
// bloco de código foi traduzido ainda.
namespace {

std::atomic<bool> g_mouse_input{false};

void ApplyMouseInputMode() {
    if (!g_mouse_input.load(std::memory_order_relaxed) || g_container == nullptr) {
        return;
    }
    armbat::GuestArena& arena = g_container->Arena();
    // As duas entradas: a da plataforma, que é a que está na vtable, e a base,
    // que é onde a da plataforma cai. A da plataforma é um veneer que salta
    // para o PLT da base, então as duas devolvem Mouse e nenhum caminho fica
    // de fora.
    const char* const names[] = {
        "_ZNK17AppPlatform_android19getDefaultInputModeEv",
        "_ZNK11AppPlatform19getDefaultInputModeEv",
    };
    // "movs r0, #1 ; bx lr" (Mouse = 1).
    const std::uint16_t patch[4] = {0x2001, 0x4770, 0xbf00, 0xbf00};
    for (const char* name : names) {
        const std::uint32_t exported = g_container->Export(name);
        if (exported == 0) {
            ARMBAT_LOG_WARN("Armbat", "input: %s not exported", name);
            continue;
        }
        const std::uint32_t address = exported & ~1u;
        const std::uint32_t before =
            *reinterpret_cast<const std::uint32_t*>(arena.Ptr(address));
        // A página é executável para o guest e somente leitura no host: a
        // escrita precisa da permissão que a arena dá ao mprotect do guest.
        if (!arena.Protect(address, sizeof(patch), 0x6)) {
            ARMBAT_LOG_ERROR("Armbat", "input: cannot open 0x%08x for the input mode patch",
                             static_cast<unsigned>(address));
            continue;
        }
        std::memcpy(arena.Ptr(address), patch, sizeof(patch));
        arena.Protect(address, sizeof(patch), 0x5);
        ARMBAT_LOG_INFO("Armbat",
                        "input: default input mode forced to mouse at 0x%08x (was 0x%08x)",
                        static_cast<unsigned>(address), static_cast<unsigned>(before));
    }
}

// ---- ponteiro preso -------------------------------------------------------
//
// `AppPlatform::hideMousePointer()` e `showMousePointer()` são os pedidos de
// ponteiro do motor: esconder é "o jogador está no mundo, quero o mouse preso e
// invisível", e devolver é menu, pausa ou saída da partida. No desktop o
// mcpelauncher as implementa na própria plataforma, pondo o GLFW em
// GLFW_CURSOR_DISABLED. Aqui a plataforma é a do Android, que as deixou vazias
// (`bx lr`, dois bytes cada) e não tem cursor para esconder: o pedido não saía
// do guest.
//
// Elas não são chamadas por nome -- nem PLT nem salto direto existe no binário;
// quem as chama é o `ClientInstance`, pela vtable. Por isso o gancho é a própria
// vtable: os três slots que apontam para cada uma passam a apontar para um stub
// de doze bytes que anota o pedido num byte da arena e volta, e o cliente lê
// esse byte e prende o ponteiro (View.requestPointerCapture), que no Android é
// o que esconde o cursor do sistema e entrega o movimento como delta.
//
// Os slots são endereços de arquivo deste binário, então cada um entra na base
// com que o módulo foi mapeado no guest (tirada do próprio símbolo que foi
// exportado) e é conferido antes da escrita: se o archive não for este 1.2.8,
// nada é tocado e o jogo segue sem o gancho.
// Guest address of the pointer flag byte, 0 until the hooks are in place.
std::atomic<std::uint32_t> g_mouse_flag{0};

// Address of hideMousePointer in the file: the load base is the exported symbol
// minus this.
constexpr std::uint32_t kHideMousePointer = 0x0177b31au;

struct PointerSlot {
    std::uint32_t address;
    bool hidden;
};

constexpr PointerSlot kPointerSlots[] = {
    {0x02aaa8e4, true},  {0x02aaaf08, true},  {0x02ac1678, true},
    {0x02aaa8e8, false}, {0x02aaaf0c, false}, {0x02ac167c, false},
};

void ApplyMousePointerHooks() {
    if (!g_mouse_input.load(std::memory_order_relaxed) || g_container == nullptr) {
        return;
    }
    const std::uint32_t hide = g_container->Export("_ZN11AppPlatform16hideMousePointerEv");
    const std::uint32_t show = g_container->Export("_ZN11AppPlatform16showMousePointerEv");
    if (hide == 0 || show == 0) {
        ARMBAT_LOG_WARN("Armbat", "input: the pointer functions are not exported");
        return;
    }
    armbat::GuestArena& arena = g_container->Arena();
    // 32 bytes of readable memory: two stubs of twelve bytes (four instructions
    // and the literal they load) and neither the flag nor the stubs need to be
    // host-executable, since the guest's instructions are fetched through the
    // arena and never run by the host.
    const std::uint32_t code = g_container->Heap().Allocate(32);
    const std::uint32_t flag = g_container->Heap().Allocate(16);
    if (code == 0 || flag == 0) {
        ARMBAT_LOG_ERROR("Armbat", "input: no memory for the pointer hooks");
        return;
    }
    // "ldr r1, [pc, #4] ; movs r0, #N ; strb r0, [r1] ; bx lr ; .word flag":
    // the literal sits two words after the load, which is the offset the
    // PC-relative load of the first instruction points at.
    const auto write_stub = [&arena, flag](std::uint32_t address, std::uint16_t value) {
        const std::uint16_t words[6] = {0x4901, value, 0x7008, 0x4770,
                                        static_cast<std::uint16_t>(flag & 0xffffu),
                                        static_cast<std::uint16_t>(flag >> 16)};
        std::memcpy(arena.Ptr(address), words, sizeof(words));
    };
    write_stub(code, 0x2001);       // hideMousePointer: o ponteiro é preso
    write_stub(code + 12, 0x2000);  // showMousePointer: o ponteiro volta
    *reinterpret_cast<std::uint8_t*>(arena.Ptr(flag)) = 0;
    g_mouse_flag.store(flag, std::memory_order_release);

    // O slot é um endereço de arquivo, e o módulo está numa base do guest: o
    // mesmo slot existe em cada módulo mapeado, e o certo é o que já aponta para
    // a função esperada. Comparar o conteúdo dispensa saber a base.
    // A biblioteca é mapeada pelo linker do guest, não pelo nosso: a base sai
    // do próprio símbolo exportado, que é essa base mais o endereço de arquivo
    // de hideMousePointer. Cada slot é conferido contra o esperado antes da
    // escrita, então uma base errada não escreve nada.
    const std::uint32_t base = (hide & ~1u) - kHideMousePointer;
    int patched = 0;
    for (const PointerSlot& slot : kPointerSlots) {
        const std::uint32_t address = base + slot.address;
        // Bit 0 diz "Thumb" num ponteiro de função: o slot e o exportado podem
        // discordar nele sem discordar da função.
        const std::uint32_t expected = (slot.hidden ? hide : show) | 1u;
        const std::uint32_t target = slot.hidden ? (code | 1u) : ((code + 12) | 1u);
        if (!arena.IsMapped(address, 4) ||
            (*reinterpret_cast<const std::uint32_t*>(arena.Ptr(address)) | 1u) != expected) {
            ARMBAT_LOG_WARN("Armbat", "input: pointer slot 0x%08x is not the expected function",
                            static_cast<unsigned>(address));
            continue;
        }
        if (!arena.Protect(address, 4, 0x6)) {
            ARMBAT_LOG_ERROR("Armbat", "input: cannot open pointer slot 0x%08x",
                             static_cast<unsigned>(address));
            continue;
        }
        *reinterpret_cast<std::uint32_t*>(arena.Ptr(address)) = target;
        arena.Protect(address, 4, 0x5);
        ++patched;
    }
    ARMBAT_LOG_INFO("Armbat",
                    "input: pointer hooks at 0x%08x (flag 0x%08x, base 0x%08x), %d of %d vtable slots",
                    static_cast<unsigned>(code), static_cast<unsigned>(flag),
                    static_cast<unsigned>(base), patched,
                    static_cast<int>(sizeof(kPointerSlots) / sizeof(kPointerSlots[0])));
}

}  // namespace

// O pedido de ponteiro em vigor, lido pelo cliente a cada centésimo de segundo
// (ver GuestLauncher.syncMouseGrab) e antes de cada evento de mouse: 1 quando o
// motor quer o ponteiro preso e escondido, 0 quando quer o cursor de volta, e -1
// quando o gancho não existe (o Kotlin mantém o ponteiro como está).
extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_mousePointer(JNIEnv*, jobject /*self*/) {
    const std::uint32_t flag = g_mouse_flag.load(std::memory_order_acquire);
    if (flag == 0 || g_container == nullptr) {
        return -1;
    }
    return *reinterpret_cast<const volatile std::uint8_t*>(g_container->Arena().Ptr(flag)) != 0 ? 1
                                                                                               : 0;
}

// A opção do cliente chega aqui bem antes de a atividade do archive começar: o
// Kotlin a manda logo depois de carregar o archive (ver loadArchive). Só vale
// para o início do jogo; trocar a opção no meio da partida pede reiniciar.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_mouseInput(JNIEnv*, jobject /*self*/, jboolean enabled) {
    g_mouse_input.store(enabled == JNI_TRUE, std::memory_order_relaxed);
    ARMBAT_LOG_INFO("Armbat", "input: mouse input mode %s", enabled == JNI_TRUE ? "on" : "off");
}

// ---- Lenix client ---------------------------------------------------------
//
// The in-game overlay's knobs. The swap path reads them as atomics, so this
// only stores the values; a change is in force from the next presented frame.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_lenix(JNIEnv*, jobject /*self*/, jint fps_limit, jboolean vsync,
                                   jint priority, jboolean fast_cores, jint menu_fps) {
    armbat::lenix::SetFpsLimit(static_cast<int>(fps_limit));
    armbat::lenix::SetVsync(vsync == JNI_TRUE);
    armbat::lenix::SetPriority(static_cast<int>(priority));
    armbat::lenix::SetFastCores(fast_cores == JNI_TRUE);
    armbat::lenix::SetMenuFpsLimit(static_cast<int>(menu_fps));
}

// Presented frames, which is what the HUD turns into FPS: it keeps the previous
// count and the elapsed time and answers the difference.
extern "C" JNIEXPORT jlong JNICALL
Java_dev_armbat_GuestNatives_swaps(JNIEnv*, jobject /*self*/) {
    return static_cast<jlong>(armbat::lenix::Swaps());
}

// Android's activity lifecycle, forwarded to the archive's callbacks in the
// order the platform sends them.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_lifecycle(JNIEnv* env, jobject /*self*/, jint event) {
    const std::lock_guard lock(g_mutex);
    if (g_host.activity != nullptr) {
        HostLifecycle(event);
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    if (event == 6) {
        // onWindowFocusChanged takes a boolean.
        LogLines(g_container->NotifyNative(6, 1, true));
    } else if (event >= 0 && event <= 5) {
        LogLines(g_container->NotifyNative(event, 0, false));
    } else {
        ARMBAT_LOG_INFO("Armbat", "lifecycle: unknown event %d",
                            static_cast<int>(event));
    }
    (void)env;
}

namespace {

// Writes a reference field the platform would normally have set on an Activity.
//
// The platform denies reflection on these fields to a caller that targets a
// current SDK (max-target-o). The write is therefore made from a thread
// attached to the VM: ART builds a JNI access context from the first Java frame
// on the stack and treats a thread without one as trusted, which the non-SDK
// policy lets through. Called from a class of this application the same lookup
// and write are denied.
bool WriteTrustedField(JNIEnv* env, jobject target, const char* name, const char* signature,
                       jobject value) {
    if (target == nullptr || value == nullptr) {
        return false;
    }
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        return false;
    }
    jclass target_class = env->GetObjectClass(target);
    if (target_class == nullptr) {
        return false;
    }
    auto target_class_ref = static_cast<jclass>(env->NewGlobalRef(target_class));
    jobject target_ref = env->NewGlobalRef(target);
    jobject value_ref = env->NewGlobalRef(value);
    env->DeleteLocalRef(target_class);
    std::atomic<bool> written{false};
    std::thread worker([&] {
        JNIEnv* worker_env = nullptr;
        if (vm->AttachCurrentThreadAsDaemon(&worker_env, nullptr) != JNI_OK) {
            return;
        }
        jfieldID field = worker_env->GetFieldID(target_class_ref, name, signature);
        if (field != nullptr) {
            worker_env->SetObjectField(target_ref, field, value_ref);
            written = worker_env->ExceptionCheck() == JNI_FALSE;
        }
        if (worker_env->ExceptionCheck()) {
            worker_env->ExceptionDescribe();
            worker_env->ExceptionClear();
        }
        vm->DetachCurrentThread();
    });
    worker.join();
    env->DeleteGlobalRef(value_ref);
    env->DeleteGlobalRef(target_ref);
    env->DeleteGlobalRef(target_class_ref);
    return written;
}

// Resolves a method the non-SDK policy denies to this application.
//
// The lookup is made on a thread attached without a Java frame: ART builds the
// access context from the first frame on the stack and treats the absence of
// one as trusted, the same way WriteTrustedField reaches its field. The id is
// then used from the caller's thread, where the policy is no longer consulted.
jmethodID FindTrustedMethod(JNIEnv* env, jclass target, const char* name,
                            const char* signature) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        return nullptr;
    }
    auto target_ref = static_cast<jclass>(env->NewGlobalRef(target));
    if (target_ref == nullptr) {
        return nullptr;
    }
    std::atomic<jmethodID> found{nullptr};
    std::thread worker([&] {
        JNIEnv* worker_env = nullptr;
        if (vm->AttachCurrentThreadAsDaemon(&worker_env, nullptr) != JNI_OK) {
            return;
        }
        jmethodID method = worker_env->GetMethodID(target_ref, name, signature);
        if (worker_env->ExceptionCheck()) {
            worker_env->ExceptionDescribe();
            worker_env->ExceptionClear();
        }
        found = method;
        vm->DetachCurrentThread();
    });
    worker.join();
    env->DeleteGlobalRef(target_ref);
    return found;
}

// Reads the range the kernel reports as this process's argv strings. Fields 48
// and 49 of /proc/self/stat are arg_start and arg_end; both follow the comm in
// parentheses and are counted from field 3, the state.
bool ReadArgumentRange(uintptr_t* start, uintptr_t* end) {
    std::FILE* stat = std::fopen("/proc/self/stat", "re");
    if (stat == nullptr) {
        return false;
    }
    char line[1024];
    const char* text = std::fgets(line, sizeof(line), stat);
    std::fclose(stat);
    if (text == nullptr) {
        return false;
    }
    // The comm may itself contain spaces and parentheses, so only the last ')'
    // separates it from the numeric fields.
    const char* cursor = std::strrchr(text, ')');
    if (cursor == nullptr) {
        return false;
    }
    ++cursor;
    uintptr_t found[2] = {};
    int field = 3;
    while (field <= 49 && *cursor != '\0' && *cursor != '\n') {
        while (*cursor == ' ') {
            ++cursor;
        }
        const char* token = cursor;
        while (*cursor != '\0' && *cursor != ' ' && *cursor != '\n') {
            ++cursor;
        }
        if (field == 48 || field == 49) {
            uintptr_t value = 0;
            for (const char* digit = token; digit < cursor; ++digit) {
                if (*digit < '0' || *digit > '9') {
                    return false;
                }
                value = value * 10 + static_cast<uintptr_t>(*digit - '0');
            }
            found[field - 48] = value;
        }
        ++field;
    }
    if (found[0] == 0 || found[1] <= found[0]) {
        return false;
    }
    *start = found[0];
    *end = found[1];
    return true;
}

// Writes the name over the argv strings and pads the rest with zeroes, which is
// how Android itself renames a process: /proc/self/cmdline answers with that
// range up to the first zero. Guest code that reads the file to learn which of
// its processes it runs in then sees the name the archive's manifest declares,
// although the container hosts every component in one process.
bool WriteProcessName(const char* name) {
    uintptr_t start = 0;
    uintptr_t end = 0;
    if (!ReadArgumentRange(&start, &end)) {
        return false;
    }
    const size_t room = static_cast<size_t>(end - start);
    const size_t length = std::strlen(name);
    if (length == 0 || length >= room) {
        return false;
    }
    char* argv = reinterpret_cast<char*>(start);
    std::memset(argv, 0, room);
    std::memcpy(argv, name, length);
    return true;
}

}  // namespace

// Writes Activity.mUiThread.
//
// Activity.runOnUiThread compares against it: with the field null every
// runOnUiThread only posts. Work an archive queues from onCreate then lands
// after onResume, and an archive that resumes with what that work was supposed
// to publish dies there -- Jetpack Joyride's Facebook client dereferences the
// singleton its posted runnable creates.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_armbat_GuestNatives_setActivityUiThread(JNIEnv* env, jclass /*self*/, jobject activity,
                                                 jobject thread) {
    return WriteTrustedField(env, activity, "mUiThread", "Ljava/lang/Thread;", thread)
               ? JNI_TRUE
               : JNI_FALSE;
}

// Writes Activity.mParent, which is what makes an archive's activity a child of
// the container's one.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_armbat_GuestNatives_setActivityParent(JNIEnv* env, jclass /*self*/, jobject activity,
                                               jobject parent) {
    return WriteTrustedField(env, activity, "mParent", "Landroid/app/Activity;", parent)
               ? JNI_TRUE
               : JNI_FALSE;
}

// Delivers a result the framework would have dispatched itself.
//
// A guest activity is attached by hand and has no ActivityClientRecord, so
// ActivityThread never sends it the result of an activity it started. A
// permission request is answered by the container (the grants an archive asks
// for are already held), and its result enters the framework through the
// activity's own dispatcher: that is what finds the requesting fragment by
// who-id and calls its onRequestPermissionsResult. The dispatcher is hidden
// from this application, hence the trusted lookup.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_armbat_GuestNatives_dispatchActivityResult(JNIEnv* env, jclass /*self*/,
                                                    jobject activity, jstring who,
                                                    jint request_code, jint result_code,
                                                    jobject data) {
    if (activity == nullptr || who == nullptr) {
        return JNI_FALSE;
    }
    jclass activity_class = env->GetObjectClass(activity);
    if (activity_class == nullptr) {
        return JNI_FALSE;
    }
    jmethodID method = FindTrustedMethod(
        env, activity_class, "dispatchActivityResult",
        "(Ljava/lang/String;IILandroid/content/Intent;Ljava/lang/String;)V");
    env->DeleteLocalRef(activity_class);
    if (method == nullptr) {
        return JNI_FALSE;
    }
    env->CallVoidMethod(activity, method, who, request_code, result_code, data,
                        static_cast<jstring>(nullptr));
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Gives this process the name the archive declared for the component the
// container hosts. Answers false when the kernel's argv area is missing or too
// small for the name, and the process keeps the container's own name.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_armbat_GuestNatives_setProcessName(JNIEnv* env, jclass /*self*/, jstring name) {
    if (name == nullptr) {
        return JNI_FALSE;
    }
    const char* text = env->GetStringUTFChars(name, nullptr);
    if (text == nullptr) {
        return JNI_FALSE;
    }
    const bool written = WriteProcessName(text);
    env->ReleaseStringUTFChars(name, text);
    return written ? JNI_TRUE : JNI_FALSE;
}

// The archive's own network switch. The guest's sockets are answered by this
// process, so one application can be kept offline without touching the device:
// the platform's resolver and every public peer fail as if the interface had no
// route, while loopback keeps working.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_network(JNIEnv* /*env*/, jclass /*self*/, jboolean enabled) {
    armbat::SetGuestNetworkEnabled(enabled == JNI_TRUE);
}

// The picture the guest draws passes through a sharpening pass on its way to
// the panel. Read here, before the guest's library is mapped and its context
// exists, so nothing has to change under a half-drawn frame. The path is where
// this run writes down which GL API the guest asked EGL for; the archive's page
// shows it, so turning the setting on is not a guess.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_imageEnhance(JNIEnv* env, jclass /*self*/, jint mode,
                                          jint upscale, jstring probe_path) {
    armbat::image::Configure(mode);
    // A porcentagem do quadro que o jogo rasteriza. Zero mantém o que sempre
    // foi: o quadro cobre a janela inteira e o compositor não estica nada.
    armbat::image::ConfigureUpscale(static_cast<int>(upscale));
    armbat::image::ProbeFile(StringOf(env, probe_path).c_str());
}

// Called from GuestPresent, which the archive's own EGL code reaches through a
// call injected into its dex. An application that presents from Java has no
// window this process ever saw, so the finished frame is sharpened here, on the
// presenting thread, with its context current and one swap away from the panel.
extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestPresent_nativePresent(JNIEnv* /*env*/, jobject /*self*/) {
    armbat::image::PresentNow();
}

// Guest dex that asks for a direct buffer gets its bytes from the guest arena.
// The bridge mirrors a host buffer into the arena, and a mirror only travels
// back when the guest asks for the address again; an archive that hands the
// buffer to native code once and keeps writing through that address (a video
// decoder filling its frame) writes where the framework does not read, and the
// picture stays black. Memory allocated here has no mirror: the guest writes
// and the framework reads the same block.
extern "C" JNIEXPORT jobject JNICALL
Java_dev_armbat_GuestNatives_nativeAllocateDirect(JNIEnv* env, jclass /*self*/, jint size) {
    if (g_container == nullptr || !g_container->Started() || size <= 0) {
        return nullptr;
    }
    const std::uint32_t address =
        g_container->Imports().AllocateData(static_cast<std::uint32_t>(size));
    if (address == 0) {
        return nullptr;
    }
    return env->NewDirectByteBuffer(static_cast<void*>(g_container->Arena().Ptr(address)), size);
}

// The address a guest buffer was handed out with, so its release can name it
// after the Java object is gone. Zero means "not one of ours", which leaves the
// framework's allocator untouched.
extern "C" JNIEXPORT jlong JNICALL
Java_dev_armbat_GuestNatives_nativeAddress(JNIEnv* env, jclass /*self*/, jobject buffer) {
    if (buffer == nullptr) {
        return 0;
    }
    return reinterpret_cast<jlong>(env->GetDirectBufferAddress(buffer));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_nativeReleaseDirect(JNIEnv* /*env*/, jclass /*self*/,
                                                 jlong address) {
    if (g_container == nullptr || !g_container->Started() || address == 0) {
        return;
    }
    g_container->Imports().ReleaseData(static_cast<std::uint32_t>(address));
}

// Captura do `this` de um método do jogo. O alvo vem do mapa de símbolos e a
// memória dos stubs sai da própria arena: o endereço de guest é o deslocamento
// dentro dela, então a imagem inteira é alcançável por Base().
extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_captureThis(JNIEnv* env, jclass, jstring name, jstring symbol) {
    if (env == nullptr || name == nullptr || symbol == nullptr || g_container == nullptr) {
        return 0;
    }
    const char* name_chars = env->GetStringUTFChars(name, nullptr);
    const char* symbol_chars = env->GetStringUTFChars(symbol, nullptr);
    std::string capture_name = name_chars == nullptr ? std::string() : name_chars;
    std::string symbol_name = symbol_chars == nullptr ? std::string() : symbol_chars;
    if (name_chars != nullptr) { env->ReleaseStringUTFChars(name, name_chars); }
    if (symbol_chars != nullptr) { env->ReleaseStringUTFChars(symbol, symbol_chars); }
    if (capture_name.empty() || symbol_name.empty()) {
        return 0;
    }

    armbat::GuestArena& arena = g_container->Arena();
    // O patch invalida o bloco traduzido na máquina do guest: sem a máquina, o
    // Dynarmic pode continuar rodando o prólogo antigo que já estava em cache.
    armbat::SetGameCaptureMachine(&g_container->Machine());
    const std::uint32_t target = armbat::GameHookAddress(symbol_name);
    if (target == 0) {
        ARMBAT_LOG_INFO("Armbat", "capture: %s não está no mapa", symbol_name.c_str());
        return 0;
    }
    const armbat::GameCaptureResult result =
        armbat::InstallGameCapture(arena, arena.Base(), target, capture_name);
    if (!result.ok) {
        ARMBAT_LOG_INFO("Armbat", "capture: %s recusado: %s", capture_name.c_str(), result.reason);
        return 0;
    }
    // Nada de SampleNow() aqui: ele é diagnóstico e derruba a execução no meio
    // do tick de outra thread -- era o que fazia o jogo cair logo depois do
    // patch (SEGV_ACCERR em endereço constante).
    ARMBAT_LOG_INFO("Armbat", "capture: %s -> alvo 0x%08x stub 0x%08x (%s)",
                    capture_name.c_str(), target, result.stub, result.reason);
    return static_cast<jint>(target);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_capturedThis(JNIEnv* env, jclass, jstring name) {
    if (env == nullptr || name == nullptr) {
        return 0;
    }
    const char* chars = env->GetStringUTFChars(name, nullptr);
    std::string capture_name = chars == nullptr ? std::string() : chars;
    if (chars != nullptr) { env->ReleaseStringUTFChars(name, chars); }
    return static_cast<jint>(armbat::CapturedThis(capture_name));
}

// Sonda: chama uma função do jogo com o `this` de um tick e guarda o float.
extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_probeValue(JNIEnv* env, jclass, jstring name, jstring tick_symbol,
                                        jstring function_symbol, jboolean float_result) {
    if (env == nullptr || g_container == nullptr || name == nullptr || tick_symbol == nullptr ||
        function_symbol == nullptr) {
        return 0;
    }
    auto take = [env](jstring text) {
        const char* chars = text == nullptr ? nullptr : env->GetStringUTFChars(text, nullptr);
        std::string out = chars == nullptr ? std::string() : chars;
        if (chars != nullptr) { env->ReleaseStringUTFChars(text, chars); }
        return out;
    };
    const std::string probe_name = take(name);
    const std::uint32_t tick = armbat::GameHookAddress(take(tick_symbol));
    const std::uint32_t function = armbat::GameHookAddress(take(function_symbol));
    if (probe_name.empty() || tick == 0 || function == 0) {
        ARMBAT_LOG_INFO("Armbat", "probe: %s fora do mapa (tick 0x%08x fn 0x%08x)",
                        probe_name.c_str(), tick, function);
        return 0;
    }
    armbat::GuestArena& arena = g_container->Arena();
    armbat::SetGameCaptureMachine(&g_container->Machine());
    const armbat::GameProbeResult result =
        armbat::InstallValueProbe(arena, arena.Base(), tick, function, probe_name,
                                  float_result == JNI_TRUE);
    if (!result.ok) {
        ARMBAT_LOG_INFO("Armbat", "probe: %s recusado: %s", probe_name.c_str(), result.reason);
        return 0;
    }
    ARMBAT_LOG_INFO("Armbat", "probe: %s armado (stub 0x%08x, célula 0x%08x, %s)",
                    probe_name.c_str(), result.stub, result.value_cell, result.reason);
    return static_cast<jint>(result.value_cell);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_capturedInt(JNIEnv* env, jclass, jstring name) {
    if (env == nullptr || name == nullptr) {
        return -1;
    }
    const char* chars = env->GetStringUTFChars(name, nullptr);
    std::string probe_name = chars == nullptr ? std::string() : chars;
    if (chars != nullptr) { env->ReleaseStringUTFChars(name, chars); }
    return static_cast<jint>(armbat::CapturedInt(probe_name));
}

extern "C" JNIEXPORT jfloat JNICALL
Java_dev_armbat_GuestNatives_capturedFloat(JNIEnv* env, jclass, jstring name) {
    if (env == nullptr || name == nullptr) {
        return std::numeric_limits<float>::quiet_NaN();
    }
    const char* chars = env->GetStringUTFChars(name, nullptr);
    std::string probe_name = chars == nullptr ? std::string() : chars;
    if (chars != nullptr) { env->ReleaseStringUTFChars(name, chars); }
    return static_cast<jfloat>(armbat::CapturedFloat(probe_name));
}

// --- Status do hook ---------------------------------------------------------
//
// O Kotlin monta o estado a partir destes fatos, não de um "int" mascarado:
// sem o motivo da recusa, um hook que não armou é indistinguível de um que
// armou e ainda não recebeu tick.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_hookMapVersion(JNIEnv* env, jclass) {
    const std::string version = armbat::GameHooksMapVersion();
    return env->NewStringUTF(version.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_hookMapError(JNIEnv* env, jclass) {
    const std::string error = armbat::GameHooksLastError();
    return env->NewStringUTF(error.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_hookCaptureError(JNIEnv* env, jclass) {
    const std::string error = armbat::QueryGameCaptureStatus().last_error;
    return env->NewStringUTF(error.c_str());
}

// stubs, sondas, capturados, leituras e milissegundos desde o último tick.
extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_armbat_GuestNatives_hookCaptureCounts(JNIEnv* env, jclass) {
    const armbat::GameCaptureStatus status = armbat::QueryGameCaptureStatus();
    const jlong values[5] = {
        static_cast<jlong>(status.stubs), static_cast<jlong>(status.probes),
        static_cast<jlong>(status.captured), static_cast<jlong>(status.reads),
        static_cast<jlong>(status.since_last_tick_ms),
    };
    jlongArray array = env->NewLongArray(5);
    if (array != nullptr) {
        env->SetLongArrayRegion(array, 0, 5, values);
    }
    return array;
}

// Uma linha só para o log de arranque: o arquivo responde "por que não armou"
// sem precisar de ADB nem de uma tela de diagnóstico.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_hookReport(JNIEnv* env, jclass) {
    const armbat::GameCaptureStatus status = armbat::QueryGameCaptureStatus();
    char buffer[512];
    std::snprintf(buffer, sizeof buffer,
                  "mapa=%s;stubs=%zu;sondas=%zu;capturados=%zu;leituras=%llu;"
                  "sem_tick_ms=%llu;erro_mapa=%s;erro_captura=%s",
                  armbat::GameHooksMapVersion().c_str(), status.stubs, status.probes,
                  status.captured, static_cast<unsigned long long>(status.reads),
                  static_cast<unsigned long long>(status.since_last_tick_ms),
                  armbat::GameHooksLastError().c_str(), status.last_error.c_str());
    return env->NewStringUTF(buffer);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_armbat_GuestNatives_clearGameCaptures(JNIEnv*, jclass) {
    armbat::ClearGameCaptures();
}

// --- P1: eventos, posição e comandos de bloco --------------------------------

namespace {

std::string TakeString(JNIEnv* env, jstring text) {
    if (text == nullptr) {
        return {};
    }
    const char* chars = env->GetStringUTFChars(text, nullptr);
    std::string out = chars == nullptr ? std::string() : chars;
    if (chars != nullptr) {
        env->ReleaseStringUTFChars(text, chars);
    }
    return out;
}

std::uint32_t ReadGuest32(armbat::GuestArena& arena, std::uint32_t address) {
    if (!arena.IsMapped(address, sizeof(std::uint32_t))) {
        return 0;
    }
    std::uint32_t value = 0;
    std::memcpy(&value, arena.Base() + address, sizeof value);
    return value;
}

std::uint8_t ReadGuest8(armbat::GuestArena& arena, std::uint32_t address) {
    if (!arena.IsMapped(address, 1)) {
        return 0;
    }
    return *reinterpret_cast<const std::uint8_t*>(arena.Base() + address);
}

bool Printable(const char* data, std::size_t size) {
    for (std::size_t index = 0; index < size; ++index) {
        const auto byte = static_cast<unsigned char>(data[index]);
        if (byte == 0) {
            return index != 0;
        }
        if (byte < 0x20 && byte != '\t') {
            return false;
        }
        if (byte > 0x7E && byte < 0xC0) {
            return false;
        }
    }
    return true;
}

std::string GuestCString(armbat::GuestArena& arena, std::uint32_t address, std::size_t max) {
    if (address == 0 || !arena.IsMapped(address, 1)) {
        return {};
    }
    const auto* data = reinterpret_cast<const char*>(arena.Base() + address);
    std::size_t size = 0;
    while (size < max && arena.IsMapped(address + static_cast<std::uint32_t>(size), 1) &&
           data[size] != 0) {
        ++size;
    }
    if (size == max || !Printable(data, size)) {
        return {};
    }
    return std::string(data, size);
}

// O guest é C++ da NDK antiga (libstdc++ COW) ou libc++ com SSO; o chat entrega
// `const std::string&` e o layout não está no mapa de símbolos. Tenta o ponteiro
// COW, o layout longo do libc++ e a string curta inline, nessa ordem.
std::string ReadGuestString(armbat::GuestArena& arena, std::uint32_t ref) {
    if (ref == 0 || !arena.IsMapped(ref, 24)) {
        return {};
    }
    const std::uint32_t first = ReadGuest32(arena, ref);
    if (const std::string text = GuestCString(arena, first, 512); !text.empty()) {
        return text;
    }
    const std::uint32_t size = ReadGuest32(arena, ref + 8);
    if ((first & 1u) != 0 && size < 512 && size != 0) {
        const std::uint32_t data = ReadGuest32(arena, ref + 16);
        if (const std::string text = GuestCString(arena, data, size); text.size() == size) {
            return text;
        }
    }
    const std::uint8_t short_size = ReadGuest8(arena, ref);
    if (short_size > 0 && short_size < 24 && arena.IsMapped(ref + 1, short_size)) {
        const auto* data = reinterpret_cast<const char*>(arena.Base() + ref + 1);
        if (Printable(data, short_size)) {
            return std::string(data, short_size);
        }
    }
    // Último recurso: alguns builds guardam o ponteiro em +8.
    return GuestCString(arena, ReadGuest32(arena, ref + 8), 512);
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_installModSupport(JNIEnv*, jclass) {
    if (g_container == nullptr || !g_container->Started()) {
        return 0;
    }
    armbat::GuestArena& arena = g_container->Arena();
    armbat::SetGameCaptureMachine(&g_container->Machine());
    // Alguns símbolos não servem no começo: `setSelectedItem` é um thunk para
    // PLT, `useItem` monta um literal PC-relativo no prólogo e `attack` começa
    // com `vpush` que cruza o patch de 8 bytes. Os alvos abaixo são o ponto em
    // que o argumento já está estável e o prólogo é copiável.
    struct EventSpec {
        const char* name;
        const char* symbol;
        std::uint32_t offset;
        unsigned arg_register;
    };
    const EventSpec events[] = {
        {"selectItem", "_ZN3Mob11setItemSlotE13EquipmentSlotRK12ItemInstance", 0, 1},
        {"useItem", "_ZNK6Player7useItemER12ItemInstance", 0x14, 4},
        {"attack", "_ZN6Player6attackER6Entity", 0xC, 1},
        {"chat", "_ZN11LocalPlayer20displayClientMessageERKSs", 0, 1},
    };
    // O Options* não entra na máscara: o bit 4 já é dos comandos de bloco. Ele é
    // capturado à parte, para o freelook trocar a perspectiva.
    // Sem gancho em `Options`: a captura em `getGamma` travava a geração do
    // mundo (o getter é chamado no meio da carga, e o stub desviava o fluxo
    // dessa thread). A troca de perspectiva fica desligada até existir um
    // caminho que não mexa no código do jogo durante a carga.
    int mask = 0;
    for (std::size_t index = 0; index < sizeof(events) / sizeof(events[0]); ++index) {
        const std::uint32_t symbol = armbat::GameHookAddress(events[index].symbol);
        if (symbol == 0) {
            ARMBAT_LOG_INFO("Armbat", "evento %s: símbolo fora do mapa", events[index].name);
            continue;
        }
        const std::uint32_t target = (symbol & ~1u) + events[index].offset;
        const armbat::GameEventResult result =
            armbat::InstallGameEvent(arena, arena.Base(), target, events[index].name,
                                     events[index].arg_register);
        if (result.ok) {
            mask |= 1 << index;
        } else {
            ARMBAT_LOG_INFO("Armbat", "evento %s recusado: %s", events[index].name,
                            result.reason);
        }
    }
    const std::uint32_t get_block =
        armbat::GameHookAddress("_ZNK11BlockSource10getBlockIDERK8BlockPos");
    const std::uint32_t get_data =
        armbat::GameHookAddress("_ZNK11BlockSource7getDataERK8BlockPos");
    const std::uint32_t set_block =
        armbat::GameHookAddress("_ZN11BlockSource15setBlockAndDataERK8BlockPos9FullBlockiP6Entity");
    if (get_block != 0 && get_data != 0 && set_block != 0 &&
        armbat::InstallModCommands(arena, arena.Base(), get_block, get_data, set_block)) {
        mask |= 0x10;
    } else {
        ARMBAT_LOG_INFO("Armbat", "comandos de bloco não instalados (get=%08x data=%08x set=%08x)",
                        get_block, get_data, set_block);
    }
    ARMBAT_LOG_INFO("Armbat", "suporte ModPE: máscara 0x%02x", mask);
    return mask;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_armbat_GuestNatives_modTickCount(JNIEnv*, jclass) {
    return static_cast<jlong>(armbat::GameCaptureTicks());
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_dev_armbat_GuestNatives_modPlayerPosition(JNIEnv* env, jclass) {
    float position[3] = {};
    if (!armbat::PlayerPosition(position)) {
        return nullptr;
    }
    jfloatArray array = env->NewFloatArray(3);
    if (array != nullptr) {
        env->SetFloatArrayRegion(array, 0, 3, position);
    }
    return array;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_armbat_GuestNatives_modEventCount(JNIEnv* env, jclass, jstring name) {
    if (g_container == nullptr) {
        return 0;
    }
    std::uint64_t count = 0;
    if (!armbat::ReadGameEvent(TakeString(env, name), nullptr, nullptr, &count)) {
        return 0;
    }
    return static_cast<jlong>(count);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_modEventArg(JNIEnv* env, jclass, jstring name) {
    if (g_container == nullptr) {
        return 0;
    }
    std::uint32_t arg = 0;
    if (!armbat::ReadGameEvent(TakeString(env, name), nullptr, &arg, nullptr)) {
        return 0;
    }
    return static_cast<jint>(arg);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_modEventItemId(JNIEnv* env, jclass, jstring name) {
    if (g_container == nullptr) {
        return 0;
    }
    const std::string event = TakeString(env, name);
    std::uint32_t arg = 0;
    std::uint32_t arg2 = 0;
    if (!armbat::ReadGameEvent(event, nullptr, &arg, nullptr, &arg2)) {
        return 0;
    }
    // selectItem é `Mob::setItemSlot(slot, item)`: o ItemInstance está em r2.
    if (event == "selectItem") {
        arg = arg2;
    }
    if (arg == 0) {
        return 0;
    }
    auto& arena = g_container->Arena();
    if (!arena.IsMapped(arg, 24)) {
        return 0;
    }
    const std::uint32_t item = ReadGuest32(arena, arg);
    if (item == 0 || !arena.IsMapped(item + 0x12, 2)) {
        return 0;
    }
    std::int16_t id = 0;
    std::memcpy(&id, arena.Base() + item + 0x12, sizeof id);
    return static_cast<jint>(id);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_modEventItemMeta(JNIEnv* env, jclass, jstring name) {
    if (g_container == nullptr) {
        return 0;
    }
    const std::string event = TakeString(env, name);
    std::uint32_t arg = 0;
    std::uint32_t arg2 = 0;
    if (!armbat::ReadGameEvent(event, nullptr, &arg, nullptr, &arg2)) {
        return 0;
    }
    if (event == "selectItem") {
        arg = arg2;
    }
    if (arg == 0) {
        return 0;
    }
    auto& arena = g_container->Arena();
    return static_cast<jint>(ReadGuest8(arena, arg + 0xC));
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_armbat_GuestNatives_modEventText(JNIEnv* env, jclass, jstring name) {
    if (g_container == nullptr) {
        return env->NewStringUTF("");
    }
    std::uint32_t arg = 0;
    if (!armbat::ReadGameEvent(TakeString(env, name), nullptr, &arg, nullptr) || arg == 0) {
        return env->NewStringUTF("");
    }
    const std::string text = ReadGuestString(g_container->Arena(), arg);
    return env->NewStringUTF(text.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_modGetBlock(JNIEnv*, jclass, jint x, jint y, jint z) {
    int value = -1;
    if (!armbat::ModGetBlock(x, y, z, &value)) {
        return -1;
    }
    return value;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_modSetBlock(JNIEnv*, jclass, jint x, jint y, jint z, jint id,
                                         jint meta) {
    return armbat::ModSetBlock(x, y, z, id, meta) ? 1 : 0;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_dev_armbat_GuestNatives_modPlayerLook(JNIEnv* env, jclass) {
    float look[2] = {};
    if (!armbat::PlayerLook(&look[0], &look[1])) {
        return nullptr;
    }
    jfloatArray array = env->NewFloatArray(2);
    if (array != nullptr) {
        env->SetFloatArrayRegion(array, 0, 2, look);
    }
    return array;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_modSetLook(JNIEnv*, jclass, jfloat yaw, jfloat pitch) {
    return armbat::ModSetPlayerLook(yaw, pitch) ? 1 : 0;
}

// Câmera livre: desvia `LevelRendererPlayer::setupCamera` depois que a captura
// do jogador existe (a célula dele é o que o stub lê a cada quadro).
extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_installFreelookCamera(JNIEnv*, jclass) {
    if (g_container == nullptr || !g_container->Started()) {
        return 0;
    }
    const std::uint32_t setup_camera =
        armbat::GameHookAddress("_ZN19LevelRendererPlayer11setupCameraERN3mce6CameraEf");
    const std::uint32_t player_cell = armbat::CapturedCell("LocalPlayer");
    if (setup_camera == 0 || player_cell == 0) {
        return 0;
    }
    armbat::SetGameCaptureMachine(&g_container->Machine());
    return armbat::InstallFreelookCamera(g_container->Arena(), g_container->Arena().Base(),
                                         setup_camera, player_cell)
               ? 1
               : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_modFreelookCamera(JNIEnv*, jclass, jboolean active, jfloat yaw,
                                               jfloat pitch) {
    return armbat::SetFreelookCamera(active == JNI_TRUE, yaw, pitch) ? 1 : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_modSetPerspective(JNIEnv*, jclass, jint perspective) {
    return armbat::ModSetPerspective(perspective) ? 1 : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_armbat_GuestNatives_modPlayerAction(JNIEnv*, jclass, jint action, jint argument) {
    if (g_container == nullptr) {
        return 0;
    }
    if (action == 4) {
        // Contagem de efeitos: leitura direta do vetor, sem entrar no guest.
        int count = 0;
        return armbat::PlayerEffectCount(&count) ? count : -1;
    }
    const char* symbol = nullptr;
    switch (action) {
        case 1:
            symbol = "_ZN11LocalPlayer12setSprintingEb";
            break;
        case 2:
            symbol = "_ZN11LocalPlayer11setSneakingEb";
            break;
        case 3:
            // `setFieldOfViewModifier(float)` recebe o float em r1 neste build
            // (o prólogo faz `str r1, [r0, #0x12f8]`).
            symbol = "_ZN6Player22setFieldOfViewModifierEf";
            break;
        default:
            return 0;
    }
    const std::uint32_t function = armbat::GameHookAddress(symbol);
    if (function == 0) {
        return 0;
    }
    return armbat::ModPostPlayerAction(function | 1u, argument) ? 1 : 0;
}
