package dev.armbat

import android.app.Activity
import android.content.Intent
import android.content.res.AssetManager
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface

import java.lang.ref.PhantomReference
import java.lang.ref.ReferenceQueue
import java.nio.ByteBuffer

/**
 * The container's native world: the JIT, the guest heap and the archive's ARMv7
 * libraries.
 *
 * The Java part of a guest keeps running on the framework, but everything the
 * archive compiled for armeabi-v7a runs here. Both sides meet at the JNI bridge,
 * which is why the entry points live in one object.
 */
internal object GuestNatives {
    init {
        System.loadLibrary("armbat_jni")
    }

    /**
     * Maps every ARMv7 library of the archive and returns the loader's report.
     * Called before the guest's classes are instantiated: their static
     * initializers expect the libraries to be there. The target SDK the archive
     * was built for goes with it: bionic's linker keeps its legacy behaviour
     * (text relocations, DT_NEEDED repair) for applications targeting API 22 or
     * older, and nothing else tells it which application it is loading for.
     *
     * dataRoot and obbRoot are the guest's folders on the shared storage, the
     * stand-ins for /data/data/<package> and /sdcard/Android/obb/<package>;
     * packageName is the name the archive was built with, and sharedRoot is the
     * folder the guest's own /sdcard names.
     */
    external fun loadArchive(
        apkPath: String,
        cacheDir: String,
        targetSdk: Int,
        dataRoot: String,
        obbRoot: String,
        packageName: String,
        sharedRoot: String,
    ): String

    /**
     * Binds the archive's Java_* entry points in its ARMv7 libraries to the
     * classes of its Java part. The class loader that defines those classes is
     * the only one that can resolve their names, so it is passed along.
     */
    external fun registerNatives(loader: ClassLoader): String

    /**
     * Answers, instead of running, the native methods of the libraries whose
     * image path, or whose method name, contains one of the given names: one
     * substring per line.
     *
     * For an archive that carries a protection SDK which ends the process from
     * its own code when it does not like the device it runs on. The SDK's Java
     * half cannot tell a check that ran and found nothing from one that never
     * ran, so answering its native methods with zero leaves the archive working
     * and the SDK's engine out of the process. Explicit and per archive: with an
     * empty string nothing changes.
     */
    external fun silence(libraries: String): String

    /**
     * Runs the archive's JNI_OnLoad for the library its Java side is loading
     * through System.loadLibrary, the point where the platform calls it: the
     * entry reads Java state the caller has set up by then (Unity's proxy asks
     * UnityPlayer.currentActivity for the archive's path).
     *
     * Answers the version the archive returned, or -1 when the library has no
     * pending entry. Throws [UnsatisfiedLinkError] when the entry refuses, the
     * way a failed load fails on the platform.
     */
    external fun libraryLoaded(name: String): Int

    /**
     * System.load for the archive's own code.
     *
     * A protector unpacks its stub into the application's data directory and
     * loads it by absolute path. The platform's System.load would hand an ARMv7
     * image to this process's AArch64 linker and fail; the file goes to the
     * guest's linker instead, its JNI_OnLoad runs and its Java_* entry points
     * are bound to the classes of the loader in use.
     *
     * [GuestDex] redirects the guest's System.load calls here.
     */
    @JvmStatic
    fun load(path: String) {
        when (val answer = loadFromPath(path)) {
            // Taken by the guest's linker.
            null -> Unit
            // Not an ARMv7 image: the platform names that problem precisely.
            "" -> System.load(path)
            else -> throw UnsatisfiedLinkError(answer)
        }
    }

    /**
     * Maps a library the archive wrote after it started. Null when the guest's
     * linker took it; an empty string when the file is not an ARMv7 image and
     * the platform's System.load should answer instead; otherwise the reason
     * the guest's linker refused it.
     */
    private external fun loadFromPath(path: String): String?

    /**
     * The archive's AssetManager, handed to the native side before it starts.
     *
     * A native activity reads `ANativeActivity.assetManager` and never converts
     * the Java object itself, so the platform does the conversion before
     * onCreate and stores the pointer in the struct. The stand-in activity calls
     * this at that same point; without it every AAsset* call the archive makes
     * answers null and no resource is ever opened.
     */
    external fun assets(manager: AssetManager)

    /**
     * Starts the archive's native activity. Mirrors what android.app.NativeActivity
     * does once it has loaded the library: the archive's ANativeActivity_onCreate
     * runs with the container's activity as its Java side.
     */
    external fun create(surface: Surface?)

    /**
     * Prepares the archive's own 64-bit activity, the one the platform would run
     * on a device of this architecture. The library is a real image of this
     * process, not a guest one: [create] maps it, builds the ANativeActivity the
     * platform would have built and calls the entry the archive exports. The
     * asset manager has to carry the archive's APK path, because the activity
     * reads its assets itself; the three roots are the real directories the
     * archive opens its data, save files and expansion files from.
     */
    external fun hostImage(
        library: String,
        assets: AssetManager,
        internalPath: String,
        externalPath: String,
        obbPath: String,
        sdk: Int,
    ): String

    /** The surface exists: the archive's ANativeActivity gets its window. */
    external fun windowCreated(surface: Surface?)

    /** The surface is gone; the archive gets onNativeWindowDestroyed. */
    external fun windowDestroyed()

    /**
     * The surface changed size: the archive gets onNativeWindowResized and then
     * onNativeWindowRedrawNeeded, the pair the platform sends for a surface of
     * a new shape.
     */
    external fun windowResized()

    /**
     * The window is active: the archive gets onInputQueueCreated, the way the
     * platform hands a native activity the queue it reads its touches from.
     * The window carries the queue with it; this is for an archive whose window
     * never reaches the container because it installs its own surface.
     */
    external fun inputQueue()

    /**
     * One touch in the archive's own window pixels. A native activity reads
     * input through AInputQueue, not through the view it drew on, so the event
     * is queued there for the archive's own loop to pick up.
     *
     * Answers true when the archive is reading that queue: from then on the
     * touch belongs to it, exactly as on a device, and the Java view tree must
     * not also receive it.
     */
    external fun touch(event: MotionEvent): Boolean

    /**
     * One key in the archive's own window. A native activity reads its keys
     * through AInputQueue, never through the Java activity: the platform's
     * NativeActivity takes its window's input queue, so the view tree and the
     * activity's own dispatchKeyEvent never see a key that the archive's
     * native loop is waiting for.
     *
     * Answers true when the archive is reading that queue, exactly as [touch]
     * does. An archive without a native input loop is an ordinary Java window,
     * and the caller dispatches the key to the activity itself.
     */
    /**
     * Carrega o mapa de símbolos do jogo (offset por nome, gerado no Ghidra) e
     * devolve quantos nomes entraram. Versão diferente da instalada não carrega
     * nada: deslocamento de outro build cai no meio de instrução qualquer.
     */
    external fun loadHooks(path: String, version: String): Int

    external fun key(event: KeyEvent): Boolean

    /**
     * One generic motion event: a joystick or a gamepad. The platform splits a
     * controller in two -- sticks and triggers are axes of a motion event,
     * buttons are keys -- and the archive reads the axes through
     * AMotionEvent_getAxisValue, which is what makes a controller work at all.
     *
     * Answers true when the archive is reading its queue, exactly as [touch].
     */
    external fun motion(event: MotionEvent): Boolean

    /**
     * O `Mouse::feed` do próprio motor: botão, estado, cursor e delta.
     *
     * É a única entrada que o olhar do 1.2.8 consome, a mesma que o
     * mcpelauncher chama no Linux: botão 0 com delta é movimento, 1..3 são os
     * botões e 4 é a roda, com o número de dentes no estado. Não passa por
     * evento Android nenhum.
     */
    external fun feedMouse(
        button: Int,
        state: Int,
        x: Int,
        y: Int,
        dx: Int,
        dy: Int,
    ): Boolean

    /**
     * O esquema de controle com que o motor começa.
     *
     * O jogo escolhe uma vez, no início, e o Android se declara plataforma de
     * toque: sem isto o mundo roda com o mapeamento de toque e descarta as
     * direções que o mouse enfileira. Precisa ser chamado antes de [create], e
     * só vale para o mouse: com o toque, o mapeamento de toque é o certo.
     */
    external fun mouseInput(enabled: Boolean)

    /**
     * O pedido de ponteiro do motor: 1 prender e esconder o cursor (jogador no
     * mundo), 0 devolvê-lo (menu, pausa, fim da partida), -1 quando o gancho não
     * existe neste archive.
     *
     * `AppPlatform::hideMousePointer()` e `showMousePointer()` do 1.2.8 são
     * vazios e ninguém os chama pelo nome -- quem os chama é a vtable --, então o
     * container os intercepta na própria vtable e anota o pedido num byte da
     * arena; é o que esta chamada lê.
     */
    external fun mousePointer(): Int

    /**
     * Lenix Client's frame-path settings: the rate the container paces to (zero
     * for "livre"), whether the swap follows vsync, the process priority, and
     * whether the presenting thread is pinned to the fastest cluster, and the rate
     * a menu frame is paced to (zero for "sem limite de menu"; the world keeps the
     * rate above). Read as atomics on the swap path, so a change applies from the
     * next frame.
     */
    external fun lenix(
        fpsLimit: Int,
        vsync: Boolean,
        priority: Int,
        fastCores: Boolean,
        menuFps: Int,
    )

    /** Frames the container has presented since the process started. */
    external fun swaps(): Long

    /**
     * The archive's own activity object, handed over before onCreate so the
     * native side reaches it through ANativeActivity.clazz, the way the
     * platform does it.
     */
    external fun activity(activity: Any)

    /** Forwards one android.app.Activity lifecycle step to the archive. */
    external fun lifecycle(event: Int)

    /**
     * Ends the archive's activity from the thread the platform would use.
     *
     * ANativeActivity_finish is what an archive's own loop calls when it wants to
     * close, and the platform serves it by calling Activity.finish() from that
     * very thread, because the framework's activity bookkeeping tolerates it. The
     * container's does not: the stack of hosted activities and the queue that
     * drains it belong to the main looper, and the guest activity's finish()
     * comes back to the host as finishFromChild, which reads that stack. Posted
     * there, every lifecycle step the guest ends with runs on the thread the
     * platform runs it on.
     */
    @JvmStatic
    fun finishOnMainThread(activity: Activity) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            activity.finish()
            return
        }
        android.os.Handler(Looper.getMainLooper()).post { activity.finish() }
    }

    /**
     * Initialises the vendor library an archive carries, the way the platform
     * of its own device does before an application's threads start.
     *
     * It is called from a thread of the archive's class loader (see the
     * platform dex), because the library finds its Java half by name through
     * the calling class's loader, and returns the status the library reports:
     * zero when it is ready, anything else when it is not.
     */
    external fun nvsiInit(): Int

    /**
     * Sets the guest Activity's mUiThread, which Activity.attach() normally does.
     * The platform denies this application's classes the reflection that field
     * needs, so native code writes it from a thread without Java frames there.
     */
    external fun setActivityUiThread(activity: Activity, thread: Thread): Boolean

    /**
     * Sets the guest Activity's mParent to the container's activity, the same
     * way and for the same reason as [setActivityUiThread]. The platform hands
     * a child's finish() and startActivityForResult() to its parent, which is
     * how the container keeps both inside the guest.
     */
    external fun setActivityParent(activity: Activity, parent: Activity): Boolean

    /**
     * Delivers a result the platform would have sent to the guest activity.
     *
     * A guest activity is attached by hand and has no ActivityClientRecord, so
     * ActivityThread never routes a result back to it. A permission request is
     * one the container answers itself, and its result has to enter the
     * framework through the activity's own dispatcher, which is what finds the
     * requesting fragment by who-id and calls its onRequestPermissionsResult.
     * The dispatcher is hidden from this application by the non-SDK policy, so
     * native code resolves it without Java frames on the stack and invokes it
     * from the thread that calls this method, which must be the main one. `who`
     * is the framework's result target, prefix included, as the instrumentation
     * received it.
     */
    external fun dispatchActivityResult(
        activity: Activity,
        who: String,
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ): Boolean

    /**
     * Presents this process as the archive's own. The kernel answers
     * `/proc/self/cmdline` from the argv strings the process was started with,
     * and guest code reads that file to decide which of its own processes it
     * runs in: an archive whose provider is declared in another process refuses
     * its own callers otherwise. The name is the one the archive's manifest
     * declares, never the container's package.
     */
    external fun setProcessName(name: String): Boolean

    /**
     * Whether this archive may reach the network. The guest's sockets are
     * answered by the container, so a single application can be kept offline
     * while the device stays connected. Call before the guest starts: the
     * kernel reads the choice when it is built.
     */
    external fun network(enabled: Boolean)

    /**
     * How the finished frame reaches the panel: zero leaves it exactly as the
     * guest drew it, one sharpens it, two runs SMAA over it (see GuestImage).
     * Called before the guest starts, because the native side reads it when the
     * guest's context is created.
     *
     * `probePath` is where the run writes down the GL API the guest asked EGL
     * for (see GuestImage.record), so the archive's page can say whether the
     * pass can do anything for it.
     */
    external fun imageEnhance(mode: Int, upscale: Int, probePath: String)

    private val directReleases = ReferenceQueue<ByteBuffer>()
    private val directBlocks = HashMap<PhantomReference<ByteBuffer>, Long>()

    /**
     * A direct buffer that lives where the guest's own machine code can see it.
     *
     * A buffer from the Java heap is mirrored into the guest arena on first use,
     * and the mirror only travels back when the guest asks for the address
     * again. An archive that hands the buffer to native code once and keeps
     * writing through that address -- the way a video decoder fills its frame
     * buffer -- writes into the mirror while the framework reads the untouched
     * heap copy: the picture is black although every call succeeded. Allocating
     * inside the arena removes the mirror, so both sides own one block.
     *
     * The release is tied to the buffer's reachability, not to a call the guest
     * may never make: a phantom reference puts the address back once the Java
     * object is gone. Falling back to the framework's allocator keeps an archive
     * working when the arena is full.
     */
    @JvmStatic
    fun allocateDirect(size: Int): ByteBuffer {
        val buffer = nativeAllocateDirect(size) ?: return ByteBuffer.allocateDirect(size)
        val address = nativeAddress(buffer)
        if (address != 0L) {
            synchronized(directBlocks) {
                drainDirectReleases()
                directBlocks[PhantomReference(buffer, directReleases)] = address
            }
        }
        return buffer
    }

    /** Runs the pending releases; the caller holds [directBlocks]. */
    private fun drainDirectReleases() {
        while (true) {
            val reference = directReleases.poll() ?: return
            directBlocks.remove(reference)?.let { nativeReleaseDirect(it) }
        }
    }

    private external fun nativeAllocateDirect(size: Int): ByteBuffer?

    private external fun nativeAddress(buffer: ByteBuffer): Long

    private external fun nativeReleaseDirect(address: Long)

    /** Desvia o começo de [symbol] para guardar o `this`; devolve o endereço ou 0. */
    external fun captureThis(name: String, symbol: String): Int

    /** Último `this` visto pela função, ou 0 antes da primeira chamada. */
    external fun capturedThis(name: String): Int

    /** Arma uma sonda: chama [functionSymbol] com o `this` de [tickSymbol]. */
    external fun probeValue(
        name: String,
        tickSymbol: String,
        functionSymbol: String,
        floatResult: Boolean,
    ): Int

    /** Último float da sonda, ou NaN antes da primeira chamada do jogo. */
    external fun capturedFloat(name: String): Float

    /** Último int da sonda, ou -1 antes da primeira chamada do jogo. */
    external fun capturedInt(name: String): Int

    /** Versão que o mapa aceito declara; vazia quando nenhum mapa entrou. */
    external fun hookMapVersion(): String

    /** Por que o mapa foi recusado; vazio quando ele carregou. */
    external fun hookMapError(): String

    /** Por que o último patch/sonda foi recusado; vazio quando deu certo. */
    external fun hookCaptureError(): String

    /**
     * Fatos do hook, sem inventar estado: stubs, sondas, capturados, leituras e
     * milissegundos desde o último tick observado.
     */
    external fun hookCaptureCounts(): LongArray

    /** Uma linha com mapa, contadores e erros, para o log de arranque. */
    external fun hookReport(): String

    /** Restaura os prólogos e solta as páginas dos stubs. */
    external fun clearGameCaptures()

    /**
     * Instala eventos e comandos de bloco. Máscara: bit 0 selectItem, 1 useItem,
     * 2 attack, 3 chat, 4 get/setBlock. Idempotente.
     */
    external fun installModSupport(): Int

    /** Ticks reais do `normalTick`, sem misturar contadores de eventos. */
    external fun modTickCount(): Long

    /** Posição do jogador, ou null antes da primeira captura. */
    external fun modPlayerPosition(): FloatArray?

    /** Quantas vezes o evento disparou desde o arranque. */
    external fun modEventCount(name: String): Long

    /** Primeiro argumento cru do evento (Entity*, ItemInstance*, std::string*). */
    external fun modEventArg(name: String): Int

    /** Id numérico do ItemInstance do evento (0 quando a mão está vazia). */
    external fun modEventItemId(name: String): Int

    /** Metadado do ItemInstance; 0 quando não há item. */
    external fun modEventItemMeta(name: String): Int

    /** Texto do evento de chat. */
    external fun modEventText(name: String): String

    /** Bloco em x/y/z, ou -1 se o tick não respondeu em 250 ms. */
    external fun modGetBlock(x: Int, y: Int, z: Int): Int

    /** Troca o bloco; devolve 1 quando o jogo confirmou no tick. */
    external fun modSetBlock(x: Int, y: Int, z: Int, id: Int, meta: Int): Int

    /**
     * Ações do jogador no tick: 1 = sprint, 2 = sneak, 3 = modificador de FOV
     * (arg são os bits crus de um float), 4 = quantidade de efeitos ativos.
     * Devolve 1 quando o guest aceitou o pedido, 0 quando não há tick e -1
     * quando a leitura de efeitos ainda não tem jogador.
     */
    external fun modPlayerAction(action: Int, arg: Int): Int

    /** Yaw e pitch atuais do jogador, ou null antes da captura. */
    external fun modPlayerLook(): FloatArray?

    /** Escreve a rotação do jogador (graus). Devolve 1 quando o campo existe. */
    external fun modSetLook(yaw: Float, pitch: Float): Int

    /** 0 = primeira pessoa, 1 = terceira por trás, 2 = terceira de frente. */
    external fun modSetPerspective(perspective: Int): Int

    /**
     * Desvia `LevelRendererPlayer::setupCamera` para a câmera livre. Devolve 1
     * quando o desvio foi instalado; chamar de novo é barato.
     */
    external fun installFreelookCamera(): Int

    /** Liga/desliga a troca de rotação em volta do `setupCamera`. */
    external fun modFreelookCamera(active: Boolean, yaw: Float, pitch: Float): Int
}


