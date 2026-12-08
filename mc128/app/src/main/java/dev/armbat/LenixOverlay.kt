package dev.armbat

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lenix Client, drawn inside the game's own window.
 *
 * The overlay is a child of the activity that hosts the archive, never a window
 * of its own: nothing here needs the "draw over other apps" permission, and the
 * game keeps the task it runs in. Touches that miss the button and the open
 * panel are not consumed, so the archive receives them exactly as before.
 *
 * The HUD reads the frame counter the container increments on every swap, which
 * is why it reports what the guest really presents and not what the panel
 * guessed from a timer.
 */
class LenixOverlay(context: Context) : FrameLayout(context) {

    private var config: Lenix.Config = Lenix.cached(context)

    private val stats = LenixStats()
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshHud()
            handler.postDelayed(this, HUD_INTERVAL)
        }
    }

    private val hud = LinearLayout(context)
    private val hudText = TextView(context)
    private val button = TextView(context)
    private val panel = ScrollView(context)
    private val content = LinearLayout(context)

    /** Whether the settings panel is on screen; the game is modal behind it. */
    var isPanelOpen = false
        private set

    /** Called whenever the panel opens or closes, so the host can stop forwarding input. */
    var onPanelVisibility: ((Boolean) -> Unit)? = null

    /** Called when the player asks for the panel to close with the back key. */
    var onAccentChanged: (() -> Unit)? = null

    private var needsRestart = false

    init {
        isClickable = false
        isFocusable = false
        setBackgroundColor(Color.TRANSPARENT)
        buildHud()
        buildButton()
        buildPanel()
        refreshHud()
    }

    // ---- lifecycle ---------------------------------------------------------

    fun start() {
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    fun stop() {
        handler.removeCallbacks(ticker)
    }

    /** Closes the panel when it is open; answers whether it had anything to close. */
    fun closePanel(): Boolean {
        if (!isPanelOpen) {
            return false
        }
        setPanel(false)
        return true
    }

    fun togglePanel() = setPanel(!isPanelOpen)

    private fun setPanel(open: Boolean) {
        if (isPanelOpen == open) {
            return
        }
        isPanelOpen = open
        if (open) {
            buildContent()
            panel.visibility = VISIBLE
            panel.alpha = 0f
            panel.animate().alpha(1f).setDuration(140).start()
        } else {
            panel.animate().alpha(0f).setDuration(110).withEndAction { panel.visibility = GONE }.start()
        }
        onPanelVisibility?.invoke(open)
    }

    // ---- drawing -----------------------------------------------------------

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun accent(): Int = Lenix.ACCENTS[config.accent.coerceIn(0, Lenix.ACCENTS.size - 1)]

    private fun rounded(color: Int, radiusDp: Float, borderDp: Float = 0f, borderColor: Int = color): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (borderDp > 0f) {
                setStroke(dp(borderDp), borderColor)
            }
        }

    private fun buildHud() {
        hud.orientation = LinearLayout.VERTICAL
        hud.setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
        hudText.typeface = Typeface.MONOSPACE
        hudText.setTextColor(Color.WHITE)
        hudText.setShadowLayer(2f, 0f, 1f, Color.BLACK)
        hud.addView(hudText)
        // With the floating button hidden the HUD is the way back into the
        // panel, so it answers a tap as well.
        hud.isClickable = true
        hud.isFocusable = false
        hud.setOnClickListener { togglePanel() }
        addView(hud)
        applyHudStyle()
    }

    private fun applyHudStyle() {
        hud.background = rounded(
            Color.argb((config.hudOpacity.coerceIn(0.15f, 1f) * 255).toInt(), 10, 6, 22),
            12f,
            1f,
            Color.argb(160, Color.red(accent()), Color.green(accent()), Color.blue(accent())),
        )
        hudText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * config.hudScale.coerceIn(0.7f, 1.8f))
        hud.visibility = if (config.hud) VISIBLE else GONE
        positionHud()
    }

    private fun positionHud() {
        val params = hud.layoutParams as? LayoutParams ?: LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        params.gravity = when (config.hudCorner) {
            1 -> Gravity.TOP or Gravity.END
            2 -> Gravity.BOTTOM or Gravity.START
            3 -> Gravity.BOTTOM or Gravity.END
            else -> Gravity.TOP or Gravity.START
        }
        params.setMargins(dp(10f), dp(8f), dp(10f), dp(10f))
        hud.layoutParams = params
    }

    private fun buildButton() {
        button.text = "LENIX"
        button.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        button.setTextColor(Color.WHITE)
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        button.letterSpacing = 0.12f
        button.gravity = Gravity.CENTER
        button.setPadding(dp(13f), dp(8f), dp(13f), dp(8f))
        button.elevation = dp(6f).toFloat()
        button.background = rounded(accent(), 18f, 1.5f, Color.argb(200, 255, 255, 255))
        button.isClickable = true
        addView(button)
        applyButtonPosition()
        button.setOnTouchListener(DragListener())
    }

    private fun applyButtonPosition() {
        if (width == 0 || height == 0) {
            return
        }
        val params = LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        )
        val x = (config.buttonX.coerceIn(0f, 1f) * width - button.width / 2f).toInt()
        val y = (config.buttonY.coerceIn(0f, 1f) * height - button.height / 2f).toInt()
        params.leftMargin = x.coerceIn(0, (width - button.width).coerceAtLeast(0))
        params.topMargin = y.coerceIn(0, (height - button.height).coerceAtLeast(0))
        button.layoutParams = params
        button.visibility = if (config.overlay) VISIBLE else GONE
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post {
            applyButtonPosition()
            applyHudStyle()
            applyPanelSize()
        }
    }

    private fun buildPanel() {
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(16f), dp(14f), dp(16f), dp(16f))
        panel.addView(content)
        panel.visibility = GONE
        panel.background = rounded(Color.argb(238, 18, 10, 38), 20f, 1.5f, accent())
        panel.elevation = dp(12f).toFloat()
        panel.isFillViewport = true
        addView(panel)
        applyPanelSize()
    }

    private fun applyPanelSize() {
        if (width == 0 || height == 0) {
            return
        }
        val params = LayoutParams(
            dp(360f).coerceAtMost(width - dp(24f)),
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.END or Gravity.CENTER_VERTICAL,
        )
        params.setMargins(0, dp(10f), dp(10f), dp(10f))
        panel.layoutParams = params
    }

    // ---- touch -------------------------------------------------------------

    /**
     * The game must keep every touch the overlay does not use.
     *
     * A view group on top of the guest frame would otherwise swallow the gesture
     * on its way down; here the event is handed to this group only when it lands
     * on the button or when the panel is open, and answered "not mine"
     * everywhere else so the frame under it receives the touch untouched.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isPanelOpen) {
            super.dispatchTouchEvent(ev)
            return true
        }
        if (hits(button, ev) || hits(hud, ev)) {
            return super.dispatchTouchEvent(ev)
        }
        return false
    }

    private fun hits(view: View, ev: MotionEvent): Boolean {
        if (view.visibility != VISIBLE) {
            return false
        }
        val x = ev.x - view.left - view.translationX
        val y = ev.y - view.top - view.translationY
        return x >= 0 && y >= 0 && x < view.width && y < view.height
    }

    /** Drags the button around and opens the panel when it is tapped. */
    private inner class DragListener : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0f
        private var startY = 0f
        private var dragging = false

        override fun onTouch(view: View, ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = view.x
                    startY = view.y
                    dragging = false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!dragging && abs(dx) + abs(dy) > dp(6f)) {
                        dragging = true
                    }
                    if (dragging) {
                        view.x = (startX + dx).coerceIn(0f, (width - view.width).toFloat())
                        view.y = (startY + dy).coerceIn(0f, (height - view.height).toFloat())
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        update(
                            config.copy(
                                buttonX = (view.x + view.width / 2f) / width,
                                buttonY = (view.y + view.height / 2f) / height,
                            ),
                            rebuild = false,
                        )
                    } else if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        togglePanel()
                    }
                }
            }
            return true
        }
    }

    // ---- HUD ---------------------------------------------------------------

    private fun refreshHud() {
        if (config.hud) {
            stats.sample()
            val lines = ArrayList<String>(4)
            if (config.hudFps) {
                lines += "${stats.fps.roundToInt()} FPS"
            }
            if (config.hudFrame) {
                lines += String.format("%.1f ms", stats.frameMs)
            }
            if (config.hudRam) {
                lines += "${stats.ramMb} MB"
            }
            if (config.hudBattery) {
                lines += "${batteryPercent()}%"
            }
            if (config.fpsLimit > 0) {
                lines += "limite ${config.fpsLimit}"
            }
            hudText.text = lines.joinToString("\n")
            hud.visibility = VISIBLE
        } else {
            hud.visibility = GONE
        }
    }

    private fun batteryPercent(): Int = runCatching {
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        manager.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(0)

    // ---- panel -------------------------------------------------------------

    private fun update(new: Lenix.Config, rebuild: Boolean = true) {
        config = new
        Lenix.save(context, new)
        applyHudStyle()
        button.background = rounded(accent(), 18f, 1.5f, Color.argb(200, 255, 255, 255))
        button.visibility = if (new.overlay) VISIBLE else GONE
        panel.background = rounded(Color.argb(238, 18, 10, 38), 20f, 1.5f, accent())
        applyButtonPosition()
        refreshHud()
        if (rebuild && isPanelOpen) {
            buildContent()
        }
        onAccentChanged?.invoke()
    }

    private fun buildContent() {
        val scroll = panel.scrollY
        content.removeAllViews()

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "LENIX"
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(accent())
            letterSpacing = 0.18f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        }
        val version = TextView(context).apply {
            text = "CLIENT ${Lenix.VERSION}"
            setTextColor(Color.argb(180, 196, 181, 253))
            letterSpacing = 0.16f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setPadding(dp(8f), dp(2f), 0, 0)
        }
        val spacer = View(context)
        val close = TextView(context).apply {
            text = "✕"
            setTextColor(Color.rgb(244, 63, 94))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(12f), dp(2f), dp(6f), dp(6f))
            setOnClickListener { setPanel(false) }
        }
        header.addView(title)
        header.addView(version)
        header.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(close)
        content.addView(header)
        content.addView(subtitle("Menu no jogo · sem permissão de sobreposição"))

        // HUD
        content.addView(section("HUD"))
        content.addView(switchRow("HUD ligado", "Mostra os medidores sobre o jogo", config.hud) {
            update(config.copy(hud = it))
        })
        content.addView(switchRow("FPS", "Taxa de quadros apresentados", config.hudFps) {
            update(config.copy(hudFps = it))
        })
        content.addView(switchRow("Tempo de quadro", "Milissegundos por quadro", config.hudFrame) {
            update(config.copy(hudFrame = it))
        })
        content.addView(switchRow("Memória", "Memória residente do processo", config.hudRam) {
            update(config.copy(hudRam = it))
        })
        content.addView(switchRow("Bateria", "Carga restante", config.hudBattery) {
            update(config.copy(hudBattery = it))
        })
        content.addView(choiceRow("Posição", arrayOf("↖", "↗", "↙", "↘"), config.hudCorner) {
            update(config.copy(hudCorner = it))
        })
        content.addView(sliderRow("Opacidade", 15, 100, (config.hudOpacity * 100).roundToInt(), "%") {
            update(config.copy(hudOpacity = it / 100f), rebuild = false)
        })
        content.addView(sliderRow("Tamanho", 70, 180, (config.hudScale * 100).roundToInt(), "%") {
            update(config.copy(hudScale = it / 100f), rebuild = false)
        })

        // Performance
        content.addView(section("Desempenho"))
        content.addView(
            choiceRow(
                "Limite de FPS",
                arrayOf("Livre", "30", "45", "60", "90", "120", "144"),
                Lenix.LIMITS.indexOf(config.fpsLimit).coerceAtLeast(0),
            ) { index -> update(config.copy(fpsLimit = Lenix.LIMITS[index])) },
        )
        content.addView(switchRow("VSync", "Sincroniza com o painel (menos rasgos, mais atraso)", config.vsync) {
            needsRestart = true
            update(config.copy(vsync = it))
            note("vsync vale a partir do próximo quadro do jogo")
        })
        content.addView(sliderRow("Prioridade", -10, 0, config.priority + 10, "") {
            update(config.copy(priority = it - 10), rebuild = false)
        })
        content.addView(subtitle("Prioridade menor = mais urgente (-10 é agressiva; -4 é o padrão)."))

        // Screen
        content.addView(section("Tela"))
        content.addView(switchRow("Preencher a tela", "Estica o jogo até as bordas, sem barras", config.fill) {
            update(config.copy(fill = it))
            note("aplica ao reabrir o jogo")
        })
        content.addView(
            choiceRow("Resolução", Lenix.RESOLUTIONS, config.resolution.coerceIn(0, 3)) {
                update(config.copy(resolution = it))
                note("aplica ao reabrir o jogo")
            },
        )

        // Touch
        content.addView(section("Toque"))
        content.addView(
            switchRow(
                "Toque sem buffer",
                "Entrega cada movimento na hora, sem juntar amostras",
                config.unbufferedTouch,
            ) { update(config.copy(unbufferedTouch = it)) },
        )

        // Input
        content.addView(section("Controles"))
        content.addView(switchRow("Teclado", "Teclas vão para o jogo", config.keyboard) {
            update(config.copy(keyboard = it))
        })
        content.addView(switchRow("Mouse", "Movimento e botões do mouse", config.mouse) {
            update(config.copy(mouse = it))
        })
        content.addView(switchRow("Controle", "Analógico e botões do gamepad", config.gamepad) {
            update(config.copy(gamepad = it))
        })

        // Appearance
        content.addView(section("Aparência"))
        content.addView(choiceRow("Cor", Lenix.ACCENT_NAMES, config.accent.coerceIn(0, 5)) {
            update(config.copy(accent = it))
        })
        content.addView(switchRow("Botão do Lenix", "Mostra o botão flutuante no jogo", config.overlay) {
            update(config.copy(overlay = it))
        })

        // About
        content.addView(section("Sobre"))
        content.addView(subtitle("Lenix Client ${Lenix.VERSION} · Minecraft PE 1.2.8 · 64 bits"))
        if (needsRestart) {
            content.addView(subtitle("Algumas opções só valem ao reabrir o jogo."))
        }

        panel.post { panel.scrollTo(0, scroll) }
    }

    private fun note(text: String) {
        content.addView(subtitle(text))
    }

    // ---- widgets -----------------------------------------------------------

    private fun subtitle(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(Color.argb(150, 196, 181, 253))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setPadding(0, dp(2f), 0, dp(6f))
    }

    private fun section(text: String): TextView = TextView(context).apply {
        this.text = text.uppercase()
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(accent())
        letterSpacing = 0.18f
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        setPadding(0, dp(14f), 0, dp(4f))
    }

    private fun switchRow(
        title: String,
        description: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, dp(6f))
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(context).apply {
            text = title
            setTextColor(Color.rgb(245, 243, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        if (description.isNotEmpty()) {
            labels.addView(TextView(context).apply {
                text = description
                setTextColor(Color.argb(140, 196, 181, 253))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            })
        }
        val toggle = Switch(context).apply {
            isChecked = checked
            setPadding(0, 0, 0, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                thumbTintList = android.content.res.ColorStateList.valueOf(accent())
                trackTintList = android.content.res.ColorStateList.valueOf(
                    Color.argb(90, Color.red(accent()), Color.green(accent()), Color.blue(accent())),
                )
            }
            setOnCheckedChangeListener { _, value -> onChange(value) }
        }
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(toggle)
        return row
    }

    private fun choiceRow(
        title: String,
        options: Array<String>,
        selected: Int,
        onPick: (Int) -> Unit,
    ): View {
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(TextView(context).apply {
            text = title
            setTextColor(Color.rgb(245, 243, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8f), 0, dp(4f))
        })
        val chips = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }
        options.forEachIndexed { index, label ->
            val chip = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(if (index == selected) Color.WHITE else Color.argb(190, 232, 221, 255))
                background = rounded(
                    if (index == selected) accent() else Color.argb(40, 255, 255, 255),
                    9f,
                )
                setOnClickListener { onPick(index) }
            }
            chips.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6f) })
        }
        column.addView(chips)
        return column
    }

    private fun sliderRow(
        title: String,
        min: Int,
        max: Int,
        value: Int,
        suffix: String,
        onChange: (Int) -> Unit,
    ): View {
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8f), 0, 0)
        }
        val label = TextView(context).apply {
            text = title
            setTextColor(Color.rgb(245, 243, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val readout = TextView(context).apply {
            text = "$value$suffix"
            setTextColor(accent())
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        header.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(readout)
        val bar = SeekBar(context).apply {
            this.max = max - min
            progress = (value - min).coerceIn(0, max - min)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                progressTintList = android.content.res.ColorStateList.valueOf(accent())
                thumbTintList = android.content.res.ColorStateList.valueOf(accent())
            }
            setPadding(0, dp(4f), 0, dp(4f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    readout.text = "${progress + min}$suffix"
                    if (fromUser) {
                        onChange(progress + min)
                    }
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        }
        column.addView(header)
        column.addView(bar)
        return column
    }

    companion object {
        private const val HUD_INTERVAL = 500L
    }
}
