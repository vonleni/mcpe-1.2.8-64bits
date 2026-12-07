#pragma once

#include <jni.h>

#include <cstdint>

namespace armbat {

// Converts the archive's Android AssetManager and remembers it as the manager
// a guest handle names, exactly what AAssetManager_fromJava does for a library
// of the framework. An ANativeActivity receives this pointer in its
// `assetManager` field before onCreate, and the archive hands it back to every
// AAsset* call; it never converts the Java object itself.
//
// Answers the guest handle naming the manager, or 0 when the conversion failed.
std::uint32_t RegisterAssetManager(JNIEnv* env, jobject manager);

// The handle of the first manager the archive registered through
// AAssetManager_fromJava, or 0 when it registered none. A native activity that
// never named a manager still reads `assetManager` from its struct, and this is
// what such an archive's own conversions would have named.
std::uint32_t DefaultAssetManagerHandle();

}  // namespace armbat
