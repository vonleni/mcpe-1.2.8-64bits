package android.app;

import android.content.res.AssetManager;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;
import android.view.View;

/**
 * The container's android.app.NativeActivity.
 *
 * The platform class cannot host an armeabi-v7a archive: it looks for a 64-bit
 * library, dlopens it and hands the framework's native glue an activity whose
 * code would have to run as arm64 in this process. This class keeps the same
 * contract towards the archive (onCreate starts the native world, the window
 * arrives later, the lifecycle is forwarded) but the code behind it runs in the
 * guest world under the JIT.
 *
 * It has to carry this name: the runtime verifies that the loader resolves
 * android.app.NativeActivity to the class it is defining, and refuses anything
 * else. The container's guest class loader answers the name with this dex.
 */
public class NativeActivity extends Activity {
    private static final String TAG = "Armbat";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // The window the archive draws into belongs to the container, not to a
        // SurfaceView built here: this view tree is not a window of the
        // platform, and a SurfaceView inside it never gets a SurfaceControl the
        // compositor can show. The container adds its own SurfaceView to the
        // frame it hosts and hands that surface over (see
        // GuestLauncher.attachGuestSurface), so the content here only has to
        // carry the guest's layout.
        View view = new View(this);
        setContentView(view);

        // The native side starts before the window exists, exactly as in the
        // platform class: the engine sets itself up here and waits for the
        // surface before it draws anything. The activity object goes first:
        // ANativeActivity.clazz is part of the struct onCreate receives.
        call("activity", Object.class, this);
        // Then the manager: the platform converts it with
        // AAssetManager_fromJava and stores the pointer in
        // ANativeActivity.assetManager before the entry point runs, which is the
        // only AssetManager a native activity ever sees.
        call("assets", AssetManager.class, getAssets());
        call("create", Surface.class, null);
    }

    @Override
    protected void onStart() {
        super.onStart();
        send(0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        send(1);
    }

    @Override
    protected void onPause() {
        send(3);
        super.onPause();
    }

    @Override
    protected void onStop() {
        send(4);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        send(5);
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        send(6);
    }

    /**
     * Runs the platform-side initialisation of a vendor library the archive
     * links against. That library looks its Java half up by name through the
     * class loader of the calling class, and this class belongs to the
     * archive's loader, which is where that half lives. It gets a thread of its
     * own because the library waits for a report made from Java, while the
     * thread that starts the native world has to wait for the library.
     */
    public static void nvsiInitThread() {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                call("nvsiInit", null, null);
            }
        }, "nvsi-init");
        thread.start();
    }

    /**
     * Reaches the container without a compile-time dependency: this dex is
     * built on its own and only meets dev.armbat.GuestNatives at runtime.
     */
    private static Object nativeInstance;

    private static Object natives() throws Exception {
        Object instance = nativeInstance;
        if (instance == null) {
            Class<?> type = Class.forName("dev.armbat.GuestNatives");
            instance = type.getField("INSTANCE").get(null);
            nativeInstance = instance;
        }
        return instance;
    }

    private static void send(int event) {
        try {
            Object instance = natives();
            instance.getClass().getMethod("lifecycle", int.class).invoke(instance, event);
        } catch (Throwable error) {
            Log.e(TAG, "guest lifecycle " + event + " failed", error);
        }
    }

    private static void call(String name, Class<?> type, Object argument) {
        try {
            Object instance = natives();
            if (type == null) {
                instance.getClass().getMethod(name).invoke(instance);
            } else {
                instance.getClass().getMethod(name, type).invoke(instance, argument);
            }
        } catch (Throwable error) {
            Log.e(TAG, "guest " + name + " failed", error);
        }
    }
}
