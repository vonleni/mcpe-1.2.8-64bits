package dev.armbat

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent

/**
 * Lenix Client: the settings the in-game overlay owns.
 *
 * Everything here belongs to the player, not to the archive, and lives in one
 * preference file so a change is in force the next time the game is opened. The
 * values the frame path reads -- the limiter, vsync and the process priority --
 * are pushed to native as atomics (see GuestNatives.lenix), so changing them in
 * the overlay costs nothing on the next frame.
 */
object Lenix {
    const val VERSION = "1.0.0"

    private const val PREFS = "lenix.client"

    /** The colours the panel offers; the first one is the default purple. */
    val ACCENTS = LenixUi.ACCENTS

    val ACCENT_NAMES = LenixUi.ACCENT_NAMES

    /** Frame rates the limiter offers; zero is "livre". */
    val LIMITS = intArrayOf(0, 30, 45, 60, 90, 120, 144)

    /** Resolution choices: 0 keeps the archive's own, 1 is the panel itself. */
    val RESOLUTIONS = arrayOf("Auto", "Nativa", "1080p", "720p")

    data class Config(
        // Overlay
        val overlay: Boolean = true,
        val accent: Int = 0,
        // Matiz do destaque (0..360), como o slider de cor do client.
        val hue: Int = 268,
        /** Índice num gradiente do Glide; -1 usa o matiz livre. */
        val accentPreset: Int = -1,
        /** Índice num tema de interface do Glide (fundo e cores de texto). */
        val uiTheme: Int = 0,
        /** Fonte do HUD: 0 mono, 1 sans, 2 serif. */
        val hudFont: Int = 0,
        // Janela: posição e tamanho em fração da tela; -1/0 = padrão.
        val panelX: Float = -1f,
        val panelY: Float = -1f,
        val panelW: Float = 0f,
        val panelH: Float = 0f,
        // 0 retos, 1 médios, 2 suaves.
        val panelRadius: Int = 1,
        // 0 Obsidiana, 1 Grafite, 2 Papel, 3 Neon.
        val theme: Int = 0,
        val buttonX: Float = 0.94f,
        val buttonY: Float = 0.18f,
        // HUD
        val hud: Boolean = true,
        val hudFps: Boolean = false,
        val hudFrame: Boolean = false,
        val hudRam: Boolean = false,
        val hudBattery: Boolean = false,
        val hudCorner: Int = 0,
        val hudOpacity: Float = 0.50f,
        val hudScale: Float = 1.0f,
        // MangoHud-style extras.
        val hudGraph: Boolean = false,
        val hudCpu: Boolean = false,
        val hudTemp: Boolean = false,
        val hudInfo: Boolean = false,
        val hudBackground: Boolean = true,
        val hudColor: Int = 0,
        val hudInterval: Int = 500,
        val hudCompact: Boolean = false,
        // Free position of the readout, as fractions of the window centre. -1
        // keeps the corner choice; once the HUD is dragged it owns its place.
        val hudX: Float = -1f,
        val hudY: Float = -1f,
        // Layout dos elementos do HUD; vazio = montar a partir dos campos acima.
        val hudLayout: String = "",
        // Keystrokes: the keys the keyboard is holding, drawn over the game.
        val keys: Boolean = true,
        val keysX: Float = -1f,
        val keysY: Float = -1f,
        val keysScale: Float = 1f,
        val keysOpacity: Float = 0.55f,
        /** Mostra a tecla de espaço, como o `spaceSetting` do Glide. */
        val keysSpace: Boolean = true,
        /** Esconde os rótulos, como o `unmarkedSetting` do Glide. */
        val keysUnmarked: Boolean = false,
        val keysGap: Float = 4f,
        val keysRadius: Float = 5f,
        /** Cor da tecla pressionada; 0 usa o accent. */
        val keysActive: Int = 0,
        /** Cor da tecla solta; 0 usa o padrão do tema. */
        val keysIdle: Int = 0,
        /** Texto "SPRINT" no HUD, como os clientes Java. */
        val sprintText: Boolean = false,
        /** Mostra o rótulo fixo "Latência (on)". */
        val latency: Boolean = false,
        // Botões de toque dos mods (zoom, sprint...): diâmetro em dp e opacidade
        // do fundo. O botão em si é por mod, em LenixBinds.
        val touchSize: Float = 52f,
        val touchOpacity: Float = 0.85f,
        // Panel interface: side of the screen, how opaque it is and whether the
        // rows keep the roomy spacing or the compact one.
        val panelSide: Int = 0,
        val panelOpacity: Float = 0.94f,
        val panelCompact: Boolean = false,
        // Mira desenhada por nós (porta do mod "crosshair" do makoclient): o
        // jogo continua com a dele por baixo, então a nossa some quando o jogo
        // esconde a dele -- menu, inventário, F3.
        val crosshair: Boolean = false,
        val crossGap: Int = 4,
        val crossLength: Int = 7,
        val crossThickness: Int = 2,
        val crossDot: Boolean = true,
        val crossOutline: Boolean = true,
        val crossColor: Int = 2,
        // Performance
        val fpsLimit: Int = 0,
        val vsync: Boolean = true,
        val priority: Int = -4,
        // O thread que apresenta é o que o quadro inteiro depende; num SoC
        // big.LITTLE ele pode acabar num núcleo pequeno com um grande ocioso.
        // Fixar esse thread no cluster mais rápido vale mais que qualquer
        // micro-otimização, e não mexe em qualidade de imagem.
        val fastCores: Boolean = true,
        // Menu screens are static and the guest renders them as fast as the panel
        // allows: the same swaps of heat as a living world, for a picture that
        // does not change. Zero leaves them uncapped; the world is never paced by
        // this, only by the limiter above.
        val menuFps: Int = 30,
        // Screen
        val fill: Boolean = true,
        val resolution: Int = 0,
        // Percentage of the canvas the guest renders into; the frame is scaled
        // up to the panel by the compositor. The GPU cost of a frame follows
        // these pixels, so this is the one lever that moves frame time.
        val scale: Int = 100,
        // Touch and input
        val unbufferedTouch: Boolean = true,
        val keyboard: Boolean = true,
        val mouse: Boolean = true,
        val gamepad: Boolean = true,
        // Mouse: the archive of this era has its own keyboard-and-mouse mode
        // (`keyboard_and_mouse_supported`), and it reads the relative axes the
        // platform reports for a mouse. These are the container's own knobs.
        val mouseSensitivity: Int = 5,
        val mouseInvertY: Boolean = false,
        // Cursor lock: com o ponteiro preso, o cursor que o jogo desenha fica no
        // centro da tela em vez de parar onde o mouse parou. O ponteiro continua
        // girando a câmera; só a posição que vai no Mouse::feed é o centro.
        val cursorLock: Boolean = true,
        // O port Android de 1.2.8 só lê toque: o binário importa
        // AMotionEvent_getAxisValue/getX/getY e nunca getButtonState, então
        // mouse nativo não existe. O mouse é convertido em toque (ver
        // docs/INPUT-MOUSE.md): o movimento vira arrasto de câmera e o clique
        // vira um toque no ponto do cursor.
    )

    @Volatile
    private var cached: Config? = null

    /** The current settings; the process keeps one copy so the touch path is free. */
    fun cached(context: Context): Config {
        cached?.let { return it }
        val loaded = load(context)
        cached = loaded
        push(loaded)
        return loaded
    }

    fun load(context: Context): Config {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val defaults = Config()
        return Config(
            overlay = prefs.getBoolean("overlay", defaults.overlay),
            accent = prefs.getInt("accent", defaults.accent),
            hue = prefs.getInt("hue", defaults.hue),
            accentPreset = prefs.getInt("accent_preset", defaults.accentPreset),
            uiTheme = prefs.getInt("ui_theme", defaults.uiTheme),
            hudFont = prefs.getInt("hud_font", defaults.hudFont),
            panelX = prefs.getFloat("panel_x", defaults.panelX),
            panelY = prefs.getFloat("panel_y", defaults.panelY),
            panelW = prefs.getFloat("panel_w", defaults.panelW),
            panelH = prefs.getFloat("panel_h", defaults.panelH),
            panelRadius = prefs.getInt("panel_radius", defaults.panelRadius),
            theme = prefs.getInt("theme", defaults.theme),
            buttonX = prefs.getFloat("button_x", defaults.buttonX),
            buttonY = prefs.getFloat("button_y", defaults.buttonY),
            hud = prefs.getBoolean("hud", defaults.hud),
            hudFps = prefs.getBoolean("hud_fps", defaults.hudFps),
            hudFrame = prefs.getBoolean("hud_frame", defaults.hudFrame),
            hudRam = prefs.getBoolean("hud_ram", defaults.hudRam),
            hudBattery = prefs.getBoolean("hud_battery", defaults.hudBattery),
            hudCorner = prefs.getInt("hud_corner", defaults.hudCorner),
            hudOpacity = prefs.getFloat("hud_opacity", defaults.hudOpacity),
            hudScale = prefs.getFloat("hud_scale", defaults.hudScale),
            hudGraph = prefs.getBoolean("hud_graph", defaults.hudGraph),
            hudCpu = prefs.getBoolean("hud_cpu", defaults.hudCpu),
            hudTemp = prefs.getBoolean("hud_temp", defaults.hudTemp),
            hudInfo = prefs.getBoolean("hud_info", defaults.hudInfo),
            hudBackground = prefs.getBoolean("hud_background", defaults.hudBackground),
            hudColor = prefs.getInt("hud_color", defaults.hudColor),
            hudInterval = prefs.getInt("hud_interval", defaults.hudInterval),
            hudCompact = prefs.getBoolean("hud_compact", defaults.hudCompact),
            hudX = prefs.getFloat("hud_x", defaults.hudX),
            hudY = prefs.getFloat("hud_y", defaults.hudY),
            hudLayout = prefs.getString("hud_layout", defaults.hudLayout) ?: "",
            keys = prefs.getBoolean("keys", defaults.keys),
            keysX = prefs.getFloat("keys_x", defaults.keysX),
            keysY = prefs.getFloat("keys_y", defaults.keysY),
            keysScale = prefs.getFloat("keys_scale", defaults.keysScale),
            keysOpacity = prefs.getFloat("keys_opacity", defaults.keysOpacity),
            keysSpace = prefs.getBoolean("keys_space", defaults.keysSpace),
            keysUnmarked = prefs.getBoolean("keys_unmarked", defaults.keysUnmarked),
            keysGap = prefs.getFloat("keys_gap", defaults.keysGap),
            keysRadius = prefs.getFloat("keys_radius", defaults.keysRadius),
            keysActive = prefs.getInt("keys_active", defaults.keysActive),
            keysIdle = prefs.getInt("keys_idle", defaults.keysIdle),
            sprintText = prefs.getBoolean("sprint_text", defaults.sprintText),
            latency = prefs.getBoolean("latency", defaults.latency),
            touchSize = prefs.getFloat("touch_size", defaults.touchSize),
            touchOpacity = prefs.getFloat("touch_opacity", defaults.touchOpacity),
            panelSide = prefs.getInt("panel_side", defaults.panelSide),
            panelOpacity = prefs.getFloat("panel_opacity", defaults.panelOpacity),
            panelCompact = prefs.getBoolean("panel_compact", defaults.panelCompact),
            crosshair = prefs.getBoolean("crosshair", defaults.crosshair),
            crossGap = prefs.getInt("cross_gap", defaults.crossGap),
            crossLength = prefs.getInt("cross_length", defaults.crossLength),
            crossThickness = prefs.getInt("cross_thickness", defaults.crossThickness),
            crossDot = prefs.getBoolean("cross_dot", defaults.crossDot),
            crossOutline = prefs.getBoolean("cross_outline", defaults.crossOutline),
            crossColor = prefs.getInt("cross_color", defaults.crossColor),
            fpsLimit = prefs.getInt("fps_limit", defaults.fpsLimit),
            menuFps = prefs.getInt("menu_fps", defaults.menuFps),
            vsync = prefs.getBoolean("vsync", defaults.vsync),
            priority = prefs.getInt("priority", defaults.priority),
            fastCores = prefs.getBoolean("fast_cores", defaults.fastCores),
            fill = prefs.getBoolean("fill", defaults.fill),
            resolution = prefs.getInt("resolution", defaults.resolution),
            scale = prefs.getInt("scale", defaults.scale),
            unbufferedTouch = prefs.getBoolean("unbuffered_touch", defaults.unbufferedTouch),
            keyboard = prefs.getBoolean("keyboard", defaults.keyboard),
            mouse = prefs.getBoolean("mouse", defaults.mouse),
            gamepad = prefs.getBoolean("gamepad", defaults.gamepad),
            mouseSensitivity = prefs.getInt("mouse_sensitivity", defaults.mouseSensitivity),
            mouseInvertY = prefs.getBoolean("mouse_invert_y", defaults.mouseInvertY),
            cursorLock = prefs.getBoolean("cursor_lock", defaults.cursorLock),
        )
    }

    fun save(context: Context, config: Config) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putBoolean("overlay", config.overlay)
            putInt("accent", config.accent)
            putInt("hue", config.hue)
            putInt("accent_preset", config.accentPreset)
            putInt("ui_theme", config.uiTheme)
            putInt("hud_font", config.hudFont)
            putFloat("panel_x", config.panelX)
            putFloat("panel_y", config.panelY)
            putFloat("panel_w", config.panelW)
            putFloat("panel_h", config.panelH)
            putInt("panel_radius", config.panelRadius)
            putInt("theme", config.theme)
            putFloat("button_x", config.buttonX)
            putFloat("button_y", config.buttonY)
            putBoolean("hud", config.hud)
            putBoolean("hud_fps", config.hudFps)
            putBoolean("hud_frame", config.hudFrame)
            putBoolean("hud_ram", config.hudRam)
            putBoolean("hud_battery", config.hudBattery)
            putInt("hud_corner", config.hudCorner)
            putFloat("hud_opacity", config.hudOpacity)
            putFloat("hud_scale", config.hudScale)
            putBoolean("hud_graph", config.hudGraph)
            putBoolean("hud_cpu", config.hudCpu)
            putBoolean("hud_temp", config.hudTemp)
            putBoolean("hud_info", config.hudInfo)
            putBoolean("hud_background", config.hudBackground)
            putInt("hud_color", config.hudColor)
            putInt("hud_interval", config.hudInterval)
            putBoolean("hud_compact", config.hudCompact)
            putFloat("hud_x", config.hudX)
            putFloat("hud_y", config.hudY)
            putString("hud_layout", config.hudLayout)
            putBoolean("keys", config.keys)
            putFloat("keys_x", config.keysX)
            putFloat("keys_y", config.keysY)
            putFloat("keys_scale", config.keysScale)
            putFloat("keys_opacity", config.keysOpacity)
            putBoolean("keys_space", config.keysSpace)
            putBoolean("keys_unmarked", config.keysUnmarked)
            putFloat("keys_gap", config.keysGap)
            putFloat("keys_radius", config.keysRadius)
            putInt("keys_active", config.keysActive)
            putInt("keys_idle", config.keysIdle)
            putBoolean("sprint_text", config.sprintText)
            putBoolean("latency", config.latency)
            putFloat("touch_size", config.touchSize)
            putFloat("touch_opacity", config.touchOpacity)
            putInt("panel_side", config.panelSide)
            putFloat("panel_opacity", config.panelOpacity)
            putBoolean("panel_compact", config.panelCompact)
            putBoolean("crosshair", config.crosshair)
            putInt("cross_gap", config.crossGap)
            putInt("cross_length", config.crossLength)
            putInt("cross_thickness", config.crossThickness)
            putBoolean("cross_dot", config.crossDot)
            putBoolean("cross_outline", config.crossOutline)
            putInt("cross_color", config.crossColor)
            putInt("fps_limit", config.fpsLimit)
            putInt("menu_fps", config.menuFps)
            putBoolean("vsync", config.vsync)
            putInt("priority", config.priority)
            putBoolean("fast_cores", config.fastCores)
            putBoolean("fill", config.fill)
            putInt("resolution", config.resolution)
            putInt("scale", config.scale)
            putBoolean("unbuffered_touch", config.unbufferedTouch)
            putBoolean("keyboard", config.keyboard)
            putBoolean("mouse", config.mouse)
            putBoolean("gamepad", config.gamepad)
            putInt("mouse_sensitivity", config.mouseSensitivity)
            putBoolean("mouse_invert_y", config.mouseInvertY)
            putBoolean("cursor_lock", config.cursorLock)
            apply()
        }
        cached = config
        push(config)
    }

    /** Hands the frame-path settings to native. */
    fun push(config: Config) {
        runCatching {
            GuestNatives.lenix(
                config.fpsLimit,
                config.vsync,
                config.priority,
                config.fastCores,
                config.menuFps,
            )
        }
    }

    /**
     * A resolução que o guest recebe: a escolha do painel do Lenix vence a do
     * launcher, e "automática" (0) deixa o launcher decidir.
     */
    fun resolutionFor(config: Config, guest: GuestScreen.Resolution): GuestScreen.Resolution =
        when (config.resolution) {
            1 -> GuestScreen.Resolution.NATIVE
            2 -> GuestScreen.Resolution.P1080
            3 -> GuestScreen.Resolution.P720
            else -> guest
        }
}

/**
 * As teclas que o teclado está segurando, para o readout de keystrokes.
 *
 * A tecla já vai para o jogo por outro caminho; este é o mesmo evento, copiado
 * para um ouvinte que custa uma comparação de punhado de códigos quando ninguém
 * está olhando (ouvinte nulo quando a sobreposição não está na tela).
 */
object LenixKeys {
    /** Os códigos desenhados, na ordem das fileiras do readout. */
    val CODES = intArrayOf(
        KeyEvent.KEYCODE_W,
        KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D,
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SPACE,
    )

    val LABELS = arrayOf("W", "A", "S", "D", "SHIFT", "SPACE")

    @Volatile
    var listener: ((Int, Boolean) -> Unit)? = null

    /** Um evento do teclado; só os códigos desenhados chegam ao ouvinte. */
    fun onKey(event: KeyEvent) {
        val code = when (event.keyCode) {
            KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.KEYCODE_SHIFT_LEFT
            else -> event.keyCode
        }
        if (!CODES.contains(code)) {
            return
        }
        listener?.invoke(code, event.action == KeyEvent.ACTION_DOWN)
    }
}

/**
 * The numbers behind the HUD.
 *
 * Frames are counted by the container (one relaxed increment per swap); the
 * panel keeps the previous count and the elapsed time, so the rate is the
 * difference between two ticks and never a value the emulator made up.
 */
/**
 * Cliques e tempo de sessão, para os mods CPS e cronômetro.
 *
 * O clique entra pelo mesmo caminho do toque que o jogo recebe: quem encaminha
 * avisa aqui, e o HUD lê. Nada de amostrar o passado.
 */
object LenixClicks {
    private val times = ArrayDeque<Long>()
    val sessionStart = SystemClock.elapsedRealtime()

    fun click() {
        val now = SystemClock.elapsedRealtime()
        times.addLast(now)
        while (times.isNotEmpty() && now - times.first() > 1000) {
            times.removeFirst()
        }
    }

    /** Cliques no último segundo. */
    fun perSecond(): Int = times.size

    fun sessionSeconds(): Long = (SystemClock.elapsedRealtime() - sessionStart) / 1000
}

class LenixStats {
    private var lastSwaps = -1L
    private var lastAt = 0L

    var fps = 0f
        private set
    var frameMs = 0f
        private set
    var ramMb = 0
        private set
    var cpuPercent = 0f
        private set
    var batteryTempC = 0f
        private set

    private var lastCpuTicks = 0L
    private var lastCpuAt = 0L
    private var lastTempAt = 0L
    private var lastTempC = 0f

    /**
     * `cpu`, `ram` e `temp` evitam ler `/proc` e registrar o receptor de
     * bateria quando o widget correspondente está desligado. O FPS continua
     * sempre, porque é só a diferença de um contador que o container já tem.
     */
    fun sample(
        context: Context? = null,
        cpu: Boolean = true,
        ram: Boolean = true,
        temp: Boolean = true,
    ) {
        val swaps = runCatching { GuestNatives.swaps() }.getOrDefault(0L)
        val now = SystemClock.elapsedRealtime()
        if (lastSwaps >= 0 && now > lastAt) {
            val frames = (swaps - lastSwaps).coerceAtLeast(0)
            val seconds = (now - lastAt) / 1000f
            fps = if (seconds > 0f) frames / seconds else 0f
            frameMs = if (frames > 0) seconds * 1000f / frames else 0f
        }
        lastSwaps = swaps
        lastAt = now
        if (ram) {
            ramMb = residentMegabytes()
        }
        if (cpu) {
            cpuPercent = processCpuPercent(now)
        }
        if (temp && context != null) {
            // Registrar ACTION_BATTERY_CHANGED a cada 500 ms era caro; a
            // temperatura não muda de forma útil nessa escala.
            if (lastTempAt == 0L || now - lastTempAt >= 30_000L) {
                lastTempC = batteryTemperature(context)
                lastTempAt = now
            }
            batteryTempC = lastTempC
        }
    }

    /** O percentual de CPU do processo, do tempo de CPU que o kernel conta. */
    private fun processCpuPercent(now: Long): Float {
        val ticks = runCatching {
            val fields = java.io.File("/proc/self/stat").readText().split(' ')
            fields[13].toLong() + fields[14].toLong()
        }.getOrNull() ?: return 0f
        val hertz = runCatching {
            android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK)
        }.getOrDefault(100L)
        val result = if (lastCpuTicks > 0 && now > lastCpuAt) {
            val delta = (ticks - lastCpuTicks).coerceAtLeast(0)
            val elapsed = (now - lastCpuAt).toFloat()
            delta * 1000f / hertz / elapsed * 100f
        } else {
            0f
        }
        lastCpuTicks = ticks
        lastCpuAt = now
        return result
    }

    private fun batteryTemperature(context: Context): Float = runCatching {
        val battery = context.registerReceiver(
            null,
            android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED),
        ) ?: return 0f
        battery.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
    }.getOrDefault(0f)

    /** The process's resident set, from the kernel rather than the Java heap. */
    private fun residentMegabytes(): Int = runCatching {
        val pages = java.io.File("/proc/self/statm").readText().trim().split(' ')[1].toLong()
        (pages * android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) / (1024 * 1024)).toInt()
    }.getOrDefault(0)
}
