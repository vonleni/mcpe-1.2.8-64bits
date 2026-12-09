package dev.armbat

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File

/**
 * An activity that carries one archive and nothing else.
 *
 * The launcher hosts a guest inside its own window (see [GuestLauncher]): the
 * library stays underneath, and the guest never owns the task it lives in. This
 * activity is the other arrangement. The guest is the root of its own task, so
 * the platform treats it as the running application: it sits in recents as an
 * entry of its own, the home screen brings it back, and the library shows up
 * only when the player asks for it.
 *
 * Everything below the activity is the same session the embedded mode uses --
 * one launcher class drives the archive's lifecycle, its virtual screen, its
 * input and its orientation. The launcher only ever needs an activity to put
 * the guest's frame into (see GuestLauncher.settle), which is why this class is
 * a host and not a second implementation.
 */
class GuestActivity : ComponentActivity() {

    private lateinit var guest: GuestLauncher

    /** The stage the boot screen shows while the archive is prepared. */
    private var stage by mutableStateOf(LaunchStage.PREPARE)

    /** Where the archive is, taken from the intent that started this activity. */
    private var archive: String? = null

    /** The archive's name and icon, so the boot screen shows the app, not us. */
    private var label by mutableStateOf<String?>(null)
    private var iconPath by mutableStateOf<String?>(null)

    private var launching = false
    private var asking = false
    private var askedPermissions = false
    private var askedStorage = false
    private var backKeyDelivered = false

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        asking = false
        // The guest starts whether or not every answer was "allow": the
        // platform's answer is the truth the archive reads through its own
        // checks, and refusing to start turned one denied optional permission
        // into an application that never runs.
        val denied = granted.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            ArmbatLog.i(TAG, "permissions denied: $denied")
        }
        begin()
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        guest = GuestLauncher(this)
        // The archive has no activity left, so the task is over. A world that
        // was built never gets here: destroying it ends the process (see
        // GuestLauncher.destroy).
        guest.onFinished = { finish() }
        guest.onStage = { value -> stage = value }
        // Back belongs to the archive while it runs, exactly as in the
        // launcher: the gesture arrives as a back invocation, not as a key.
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (guest.pressBack()) {
                        return
                    }
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            },
        )
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(LenixUi.backdrop),
            navigationBarStyle = SystemBarStyle.dark(LenixUi.backdrop),
        )
        hideSystemBars()
        // The archive draws its own frames and asks for a screen that stays on
        // through its own window, which the platform never sees: the flag is
        // held by the activity the window really belongs to.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The archive loads on this thread, and until it has a first frame this
        // window has nothing to answer input with. A window that holds the focus
        // is asked to handle the focus event within five seconds; the guest's
        // own start up is longer than that, and the platform reads the silence
        // as an unresponsive application and ends it. It takes the focus when
        // the frame is on screen (see GuestLauncher.settle).
        // Neither focus nor touches: a gesture that arrives while the archive is
        // still loading queues an input event the main thread cannot retire in
        // five seconds, and the platform reads the queue as an unresponsive
        // application. Both flags are cleared when the frame is on screen (see
        // GuestLauncher.settle).
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        )
        // A close request that reaches this activity is delivered to the host
        // of the running world (see GuestService): closing from the shade is
        // closing the application, and the library is what the next start shows.
        if (intent?.action == MainActivity.ACTION_CLOSE) {
            launching = true
            ArmbatLog.i(TAG, "host closed from the notification")
            ArmbatLog.flush()
            finish()
            return
        }
        // The activity is recreated with its own intent, so the archive is read
        // from the intent every time: the session itself never survives.
        archive = intent?.getStringExtra(EXTRA_ARCHIVE)
        label = intent?.getStringExtra(EXTRA_LABEL)
        iconPath = intent?.getStringExtra(EXTRA_ICON)
        if (archive == null) {
            // O componente do Minecraft é público (ver o manifesto): um link
            // `minecraft://` ou o "abrir o jogo" de outro aplicativo chega
            // aqui sem archive nenhum. Este host nunca carrega um jogo
            // sozinho, então entrega o pedido a quem sabe escolhê-lo, em vez
            // de ficar mostrando a tela de boot para sempre.
            ArmbatLog.i(TAG, "standalone host opened without an archive: handing over")
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            finish()
            return
        }
        describeArchive()
        applyIdentity()
        setContent { Boot() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == MainActivity.ACTION_CLOSE) {
            ArmbatLog.i(TAG, "host closed from the notification")
            ArmbatLog.flush()
            guest.destroy()
            finish()
            return
        }
        // One task, one world: a second start of another archive while one runs
        // only brings this task forward. The guard in GuestLauncher answers the
        // same way for a launch from the library.
        if (guest.isRunning() || launching) {
            return
        }
        archive = intent.getStringExtra(EXTRA_ARCHIVE) ?: return
        label = intent.getStringExtra(EXTRA_LABEL)
        iconPath = intent.getStringExtra(EXTRA_ICON)
        describeArchive()
        begin()
    }

    @Composable
    private fun Boot() {
        LaunchScreen(
            label = label,
            iconPath = iconPath,
            stage = stage,
            modifier = Modifier.fillMaxSize(),
        )
    }

    /**
     * Reads the archive's own name and icon when the intent did not carry them.
     *
     * The library sends both, so this is the fallback for an intent that lost
     * its extras (a task restored after a process death, a start from an old
     * caller). The archive is read directly: the guest process must not scan
     * the whole library to name one window.
     */
    private fun describeArchive() {
        val path = archive ?: return
        val icon = iconPath
        if (label != null && icon != null && File(icon).isFile) {
            return
        }
        Thread({
            val info = runCatching { Library(applicationContext).describe(path) }
                .getOrNull() ?: return@Thread
            runOnUiThread {
                if (archive != path) {
                    return@runOnUiThread
                }
                if (label == null) {
                    label = info.label
                }
                val described = info.iconPath
                if (described != null && File(described).isFile) {
                    iconPath = described
                }
                applyIdentity()
            }
        }, "armbat-describe").apply { isDaemon = true }.start()
    }

    /**
     * Starts the archive once the activity can show a dialog and the shared
     * tree is readable. Called on every resume: the storage grant and the
     * permission answers both live on system screens outside this activity.
     */
    private fun begin() {
        if (launching || asking || guest.isRunning()) {
            return
        }
        val path = archive ?: return
        // The shared tree is the only place a guest can work in, so nothing is
        // started until the platform grants access to it. The request is made
        // once; coming back from that screen simply retries.
        if (!GuestStorage.isAvailable()) {
            if (askedStorage) {
                showError(getString(R.string.storage_access_detail))
                return
            }
            askedStorage = true
            GuestStorage.request(this)
            return
        }
        if (!askedPermissions) {
            val missing = GuestPermissions.missing(this, guest, path)
            if (missing.isNotEmpty()) {
                askedPermissions = true
                asking = true
                permissions.launch(missing)
                return
            }
        }
        launching = true
        ArmbatLog.i(TAG, "standalone launch: $path")
        guest.launch(path) { error ->
            launching = false
            if (error != null) {
                showError(error)
            }
        }
    }

    /**
     * Apresenta o jogo como o próprio Minecraft.
     *
     * A atividade é um alias com o componente que o archive declara (ver o
     * manifesto), e o título, o ícone e a descrição da tarefa vêm do archive:
     * recents, troca de apps e o gerenciador de atividades veem o mesmo nome e
     * o mesmo ícone de um Minecraft PE 1.2.8 instalado.
     */
    private fun applyIdentity() {
        val name = label ?: "Minecraft"
        runCatching { title = name }
        val icon = iconPath?.let { path ->
            runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
        }
        runCatching {
            setTaskDescription(
                if (icon != null) {
                    ActivityManager.TaskDescription(name, icon)
                } else {
                    ActivityManager.TaskDescription(name)
                },
            )
        }
    }

    /**
     * Replaces whatever is on screen with the reason the archive did not start.
     *
     * The boot screen is a Compose view, and a failed start may already have put
     * the guest's frame into the window: a plain view is the one thing that
     * always reaches the user, whatever the session left behind.
     */
    private fun showError(message: String) {
        ArmbatLog.e(TAG, "standalone launch failed: $message")
        val inset = (24 * resources.displayMetrics.density).toInt()
        val view = TextView(this).apply {
            setBackgroundColor(LenixUi.backdrop)
            setTextColor(LenixUi.gold)
            typeface = Typeface.MONOSPACE
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(inset, inset, inset, inset)
            text = "$message\n\n${getString(R.string.tap_to_close)}"
            setOnClickListener { finish() }
        }
        setContentView(view)
    }

    override fun onResume() {
        super.onResume()
        ArmbatLog.i(TAG, "host resume")
        guest.resume()
        hideSystemBars()
        updatePointerIcon()
        begin()
    }

    /**
     * A seta do sistema é o cursor dos menus.
     *
     * Este port não desenha cursor nenhum por conta própria: nos menus o
     * ponteiro visível é o do Android, e no mundo quem o tira da tela é a
     * captura de ponteiro que o motor pede (ver docs/INPUT-MOUSE.md). Por isso
     * o ícone fica sempre no padrão — esconder aqui só deixaria o menu sem
     * seta para mirar.
     */
    internal fun updatePointerIcon() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return
        }
        runCatching {
            window.decorView.pointerIcon = android.view.PointerIcon.getSystemIcon(
                this,
                android.view.PointerIcon.TYPE_DEFAULT,
            )
        }
    }

    override fun onPause() {
        ArmbatLog.i(TAG, "host pause")
        guest.pause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        ArmbatLog.i(TAG, "host focus: $hasFocus")
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        guest.onConfigurationChanged(newConfig)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                // The client's panel owns the back key while it is open.
                if (guest.lenix()?.closePanel() == true) {
                    backKeyDelivered = false
                    return true
                }
                backKeyDelivered = guest.pressBack()
                if (backKeyDelivered) {
                    return true
                }
            } else if (backKeyDelivered) {
                backKeyDelivered = false
                return true
            }
        }
        // A keyboard or a gamepad button: the archive reads its keys through
        // its own input queue, exactly as the platform hands them to a native
        // activity, so the event goes there before the view tree sees it.
        if (guest.isRunning()) {
            val config = Lenix.cached(this)
            if (config.keyboard || config.gamepad) {
                if (guest.forwardKey(event)) {
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * A joystick or a gamepad. The platform reports a controller as generic
     * motion events -- its sticks and triggers are axes, its buttons are keys --
     * and the archive reads them from its input queue, which is the half of the
     * controller support this container was missing. The mouse does not come
     * here: it is taken above the view tree, in dispatchGenericMotionEvent.
     */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (guest.isRunning()) {
            val joystick = event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
                event.isFromSource(InputDevice.SOURCE_GAMEPAD)
            if (joystick && Lenix.cached(this).gamepad && guest.forwardMotion(event)) {
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    /** Que evento o Android entrega de fato, sem interpretar. */
    private var motionLogAt = 0L
    private fun logRawMotion(where: String, event: MotionEvent) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - motionLogAt < 800) {
            return
        }
        motionLogAt = now
        ArmbatLog.i(
            TAG,
            "input: $where action=${event.actionMasked} source=0x${event.source.toString(16)} buttons=${event.buttonState} x=${event.x.toInt()} y=${event.y.toInt()}",
        )
    }

    /**
     * O mouse antes da árvore de views.
     *
     * Movimento sem botão chega como hover e um clique chega como toque, ambos
     * com a fonte do mouse: o SurfaceView do guest fica no topo da janela e
     * engole o evento antes de onGenericMotionEvent, então interceptar no topo é
     * o que garante que todo evento de mouse -- hover, clique e roda -- tenha um
     * dono só (ver GuestLauncher.mouseEvent).
     */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            logRawMotion("generic", event)
        }
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) && guest.isRunning() &&
            Lenix.cached(this).mouse
        ) {
            if (guest.mouseEvent(event)) {
                return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            logRawMotion("touch", event)
        }
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) && guest.isRunning() &&
            Lenix.cached(this).mouse
        ) {
            if (guest.mouseEvent(event)) {
                return true
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onDestroy() {
        ArmbatLog.i(TAG, "host destroy")
        guest.destroy()
        super.onDestroy()
    }

    /**
     * An archive activity is a child of this activity (see GuestLauncher), so
     * the platform hands its finish() and its startActivityForResult() here;
     * both belong to the guest.
     */
    @Suppress("DEPRECATION")
    override fun finishFromChild(child: Activity) {
        if (guest.finishGuestActivity(child)) {
            return
        }
        super.finishFromChild(child)
    }

    @Suppress("DEPRECATION")
    override fun startActivityFromChild(child: Activity, intent: Intent, requestCode: Int) {
        if (guest.startGuestActivity(intent, requestCode)) {
            return
        }
        super.startActivityFromChild(child, intent, requestCode)
    }

    @Suppress("DEPRECATION")
    override fun startActivityFromChild(
        child: Activity,
        intent: Intent,
        requestCode: Int,
        options: Bundle?,
    ) {
        if (guest.startGuestActivity(intent, requestCode)) {
            return
        }
        super.startActivityFromChild(child, intent, requestCode, options)
    }

    /** The archive draws into the whole window; the bars slide in on a swipe. */
    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        private const val TAG = "Armbat"
        /** O componente que o próprio Minecraft PE 1.2.8 declara. */
        private const val GUEST_COMPONENT = "com.mojang.minecraftpe.MainActivity"
        private const val EXTRA_ARCHIVE = "archive"
        private const val EXTRA_LABEL = "label"
        private const val EXTRA_ICON = "icon"

        /**
         * Opens the archive in an activity of its own.
         *
         * A separate task is the whole point: the guest has to survive leaving
         * the library and has to be reachable from recents and from the home
         * screen. The task does not keep the library in it, so the back key
         * leaves the game rather than returning to a library that is not there.
         */
        fun start(context: Context, apkPath: String, label: String?, iconPath: String?) {
            // O componente do alias, não a classe: é o nome que a tarefa mostra.
            val intent = Intent()
                .setComponent(ComponentName(context.packageName, GUEST_COMPONENT))
                .putExtra(EXTRA_ARCHIVE, apkPath)
                .putExtra(EXTRA_LABEL, label)
                .putExtra(EXTRA_ICON, iconPath)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
