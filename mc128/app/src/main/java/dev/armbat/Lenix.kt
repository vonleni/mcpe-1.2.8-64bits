package dev.armbat

import android.content.Context
import android.os.SystemClock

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
    val ACCENTS = intArrayOf(
        0xFFA855F7.toInt(), // roxo
        0xFF7C3AED.toInt(), // violeta
        0xFFEC4899.toInt(), // rosa
        0xFF3B82F6.toInt(), // azul
        0xFF22C55E.toInt(), // verde
        0xFFF59E0B.toInt(), // âmbar
    )

    val ACCENT_NAMES = arrayOf("Roxo", "Violeta", "Rosa", "Azul", "Verde", "Âmbar")

    /** Frame rates the limiter offers; zero is "livre". */
    val LIMITS = intArrayOf(0, 30, 45, 60, 90, 120, 144)

    /** Resolution choices: 0 keeps the archive's own, 1 is the panel itself. */
    val RESOLUTIONS = arrayOf("Auto", "Nativa", "1080p", "720p")

    data class Config(
        // Overlay
        val overlay: Boolean = true,
        val accent: Int = 0,
        val buttonX: Float = 0.94f,
        val buttonY: Float = 0.18f,
        // HUD
        val hud: Boolean = true,
        val hudFps: Boolean = true,
        val hudFrame: Boolean = true,
        val hudRam: Boolean = false,
        val hudBattery: Boolean = false,
        val hudCorner: Int = 0,
        val hudOpacity: Float = 0.85f,
        val hudScale: Float = 1.0f,
        // Performance
        val fpsLimit: Int = 0,
        val vsync: Boolean = true,
        val priority: Int = -4,
        // Screen
        val fill: Boolean = true,
        val resolution: Int = 0,
        // Touch and input
        val unbufferedTouch: Boolean = true,
        val keyboard: Boolean = true,
        val mouse: Boolean = true,
        val gamepad: Boolean = true,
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
            fpsLimit = prefs.getInt("fps_limit", defaults.fpsLimit),
            vsync = prefs.getBoolean("vsync", defaults.vsync),
            priority = prefs.getInt("priority", defaults.priority),
            fill = prefs.getBoolean("fill", defaults.fill),
            resolution = prefs.getInt("resolution", defaults.resolution),
            unbufferedTouch = prefs.getBoolean("unbuffered_touch", defaults.unbufferedTouch),
            keyboard = prefs.getBoolean("keyboard", defaults.keyboard),
            mouse = prefs.getBoolean("mouse", defaults.mouse),
            gamepad = prefs.getBoolean("gamepad", defaults.gamepad),
        )
    }

    fun save(context: Context, config: Config) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putBoolean("overlay", config.overlay)
            putInt("accent", config.accent)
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
            putInt("fps_limit", config.fpsLimit)
            putBoolean("vsync", config.vsync)
            putInt("priority", config.priority)
            putBoolean("fill", config.fill)
            putInt("resolution", config.resolution)
            putBoolean("unbuffered_touch", config.unbufferedTouch)
            putBoolean("keyboard", config.keyboard)
            putBoolean("mouse", config.mouse)
            putBoolean("gamepad", config.gamepad)
            apply()
        }
        cached = config
        push(config)
    }

    /** Hands the frame-path settings to native. */
    fun push(config: Config) {
        runCatching { GuestNatives.lenix(config.fpsLimit, config.vsync, config.priority) }
    }

    /** The guest screen a launch should get, from the client's own choice. */
    fun resolutionHint(config: Config, panel: Pair<Int, Int>): Pair<Int, Int>? = when (config.resolution) {
        1 -> panel
        2 -> 1080 to 1920
        3 -> 720 to 1280
        else -> null
    }
}

/**
 * The numbers behind the HUD.
 *
 * Frames are counted by the container (one relaxed increment per swap); the
 * panel keeps the previous count and the elapsed time, so the rate is the
 * difference between two ticks and never a value the emulator made up.
 */
class LenixStats {
    private var lastSwaps = -1L
    private var lastAt = 0L

    var fps = 0f
        private set
    var frameMs = 0f
        private set
    var ramMb = 0
        private set

    fun sample() {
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
        ramMb = residentMegabytes()
    }

    /** The process's resident set, from the kernel rather than the Java heap. */
    private fun residentMegabytes(): Int = runCatching {
        val pages = java.io.File("/proc/self/statm").readText().trim().split(' ')[1].toLong()
        (pages * android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) / (1024 * 1024)).toInt()
    }.getOrDefault(0)
}
