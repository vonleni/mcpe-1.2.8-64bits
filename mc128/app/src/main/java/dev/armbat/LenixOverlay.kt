package dev.armbat

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.net.Uri
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Lenix Client, drawn above the game in a window of its own.
 *
 * The guest draws into a SurfaceView with ZOrderOnTop, and a surface is
 * composited above every view of the window it belongs to: a sibling view would
 * be invisible under the picture. A popup is a window of this same application
 * (no "draw over other apps" permission), placed above the activity, so the HUD
 * and the menu are actually on top of the game -- the way a game turbo floats
 * over the title it was attached to.
 *
 * Touches that miss the button and the closed panel are handed to the activity,
 * so the archive keeps every gesture it had before. With the panel open a touch
 * outside it closes the panel and goes no further.
 */
class LenixOverlay(context: Context) : FrameLayout(context) {

    private var config: Lenix.Config = Lenix.cached(context)

    private val host = context as? Activity

    private val popup = PopupWindow(
        this,
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
        false,
    ).apply {
        isTouchable = true
        isOutsideTouchable = false
        isClippingEnabled = false
        inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        setBackgroundDrawable(null)
    }

    private val stats = LenixStats()
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshHud()
            handler.postDelayed(this, config.hudInterval.coerceIn(200, 2000).toLong())
        }
    }

    private val hud = LinearLayout(context)
    private val hudText = TextView(context)
    private val hudGraph = FrameGraphView(context)
    private val button = TextView(context)
    private val panel = ScrollView(context)
    private val content = LinearLayout(context)

    /** The open tab; the menu is one page per subject, never one long list. */
    private var tab = 0

    var isPanelOpen = false
        private set

    var onPanelVisibility: ((Boolean) -> Unit)? = null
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

    /** Puts the overlay above the activity, anchored to its own window. */
    fun show(anchor: View) {
        if (host?.isFinishing == true || popup.isShowing) {
            return
        }
        runCatching {
            popup.showAtLocation(anchor, Gravity.TOP or Gravity.START, 0, 0)
        }.onFailure { ArmbatLog.w("Armbat", "lenix: overlay not shown: $it") }
        // The button is placed from the window size, which only exists after the
        // popup is laid out: before that its width is zero and it would land in
        // the corner of the screen.
        post { applyButtonPosition() }
        start()
    }

    fun dismiss() {
        stop()
        runCatching { popup.dismiss() }
    }

    fun start() {
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    fun stop() {
        handler.removeCallbacks(ticker)
    }

    fun closePanel(): Boolean {
        if (!isPanelOpen) {
            return false
        }
        setPanel(false)
        return true
    }

    fun togglePanel() {
        // A one-line trail of who asked for the menu: an open on its own during
        // start up is a bug that only a caller tells apart from a real tap.
        val trail = Throwable().stackTrace.take(6).joinToString("<") { it.methodName }
        ArmbatLog.i("Armbat", "lenix: toggle from $isPanelOpen by $trail")
        setPanel(!isPanelOpen)
    }

    private fun setPanel(open: Boolean) {
        if (isPanelOpen == open) {
            return
        }
        isPanelOpen = open
        ArmbatLog.i("Armbat", "lenix: panel ${if (open) "open" else "closed"}")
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
        hud.setPadding(dp(7f), dp(4f), dp(7f), dp(4f))
        hudText.typeface = Typeface.MONOSPACE
        hudText.setShadowLayer(2f, 0f, 1f, Color.BLACK)
        hud.addView(
            hudGraph,
            LinearLayout.LayoutParams(dp(150f), dp(24f)).apply { bottomMargin = dp(3f) },
        )
        hud.addView(hudText)
        // The HUD is a readout, never a control: a touch that lands on it
        // belongs to the game and is forwarded like any other (see
        // dispatchTouchEvent), so it can sit over a button of the archive
        // without stealing it.
        hud.isClickable = false
        hud.isFocusable = false
        // A FrameLayout gives a child MATCH_PARENT by default; that would stretch
        // the HUD's box over the whole picture (and swallow every touch as its
        // own). It is a compact corner readout, so it wraps its text.
        addView(
            hud,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ),
        )
        applyHudStyle()
    }

    private fun applyHudStyle() {
        hud.background = if (config.hudBackground) {
            rounded(
                Color.argb((config.hudOpacity.coerceIn(0.10f, 1f) * 255).toInt(), 6, 4, 14),
                8f,
                1f,
                Color.argb(90, Color.red(accent()), Color.green(accent()), Color.blue(accent())),
            )
        } else {
            null
        }
        hudText.setTextColor(hudColor())
        hudText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * config.hudScale.coerceIn(0.7f, 1.8f))
        hudGraph.setTint(hudColor())
        hudGraph.visibility = if (config.hudGraph) VISIBLE else GONE
        hud.visibility = if (config.hud) VISIBLE else GONE
        positionHud()
    }

    /** The colour choices of the readout, MangoHud style. */
    private fun hudColor(): Int = when (config.hudColor) {
        1 -> accent()
        2 -> Color.rgb(74, 222, 128)
        3 -> Color.rgb(251, 191, 36)
        else -> Color.WHITE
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

    /**
     * Places the button from the stored position, never outside the window.
     *
     * A drag that ran past an edge used to be saved as it was, and the button
     * then opened off screen with no way back: the position is clamped here on
     * every layout pass, which also repairs a value saved by an older build.
     */
    private fun applyButtonPosition() {
        button.visibility = if (config.overlay) VISIBLE else GONE
        if (width == 0 || height == 0) {
            return
        }
        if (config.overlay && button.width == 0) {
            post { applyButtonPosition() }
            return
        }
        val marginX = dp(4f)
        val marginY = dp(4f)
        val maxX = (width - button.width - marginX).coerceAtLeast(marginX)
        val maxY = (height - button.height - marginY).coerceAtLeast(marginY)
        val x = (config.buttonX.coerceIn(0f, 1f) * width - button.width / 2f)
            .toInt().coerceIn(marginX, maxX)
        val y = (config.buttonY.coerceIn(0f, 1f) * height - button.height / 2f)
            .toInt().coerceIn(marginY, maxY)
        val params = LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        )
        params.leftMargin = x
        params.topMargin = y
        // The drag moves the view with a translation; once the position is the
        // layout's, the translation must go or the button lands twice as far.
        button.translationX = 0f
        button.translationY = 0f
        button.layoutParams = params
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
        // A Switch inside the scroll view would take the focus and drag the
        // panel to itself, opening half way down; the panel is scrolled by the
        // player only.
        panel.isFocusable = false
        panel.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        panel.background = rounded(Color.argb(240, 18, 10, 38), 20f, 1.5f, accent())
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
            dp(400f).coerceAtMost(width - dp(24f)),
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.END or Gravity.CENTER_VERTICAL,
        )
        params.setMargins(0, dp(10f), dp(10f), dp(10f))
        panel.layoutParams = params
    }

    // ---- touch -------------------------------------------------------------

    /**
     * The game keeps every touch the overlay does not use.
     *
     * A view group on top of the guest frame would otherwise swallow the gesture
     * on its way down. Here the event is handled by this window only when it
     * lands on the button, on the HUD, or while the panel is open; anything else
     * goes to the activity's own window at the same point (both are full screen
     * with the same origin), and the guest frame scales it as before.
     */
    /**
     * O hover também é repassado à activity.
     *
     * O painel é um PopupWindow de tela cheia, sempre acima da janela do
     * jogo: o sistema entrega o mouse solto a ele, não à activity. Sem este
     * repasse o movimento sem botão nunca chega ao jogo -- só o clique, que
     * já era repassado em dispatchTouchEvent.
     */
    override fun dispatchHoverEvent(ev: MotionEvent): Boolean {
        if (isPanelOpen) {
            return true
        }
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) {
            val activity = host
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                return activity.dispatchGenericMotionEvent(ev)
            }
        }
        return super.dispatchHoverEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isPanelOpen) {
            // Tapping outside the panel closes it -- and the tap goes no further,
            // so closing the menu never presses a button in the game.
            if (!hits(panel, ev)) {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    setPanel(false)
                }
                return true
            }
            super.dispatchTouchEvent(ev)
            return true
        }
        if (hits(button, ev)) {
            return super.dispatchTouchEvent(ev)
        }
        val activity = host
        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            return activity.dispatchTouchEvent(ev)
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
                        val centerX = ((view.x + view.width / 2f) / width).coerceIn(0f, 1f)
                        val centerY = ((view.y + view.height / 2f) / height).coerceIn(0f, 1f)
                        update(
                            config.copy(buttonX = centerX, buttonY = centerY),
                            rebuild = false,
                        )
                        applyButtonPosition()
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
            stats.sample(context)
            if (config.hudGraph) {
                hudGraph.push(stats.frameMs)
            }
            val parts = ArrayList<String>(8)
            if (config.hudFps) parts += "${stats.fps.roundToInt()} FPS"
            if (config.hudFrame) parts += String.format("%.1f ms", stats.frameMs)
            if (config.hudCpu) parts += "CPU ${stats.cpuPercent.roundToInt()}%"
            if (config.hudRam) parts += "${stats.ramMb} MB"
            if (config.hudTemp) parts += String.format("%.0f°C", stats.batteryTempC)
            if (config.hudBattery) parts += "${batteryPercent()}%"
            if (config.hudInfo) parts += panelInfo()
            hudText.text = if (config.hudCompact) {
                parts.joinToString("  ·  ")
            } else {
                parts.joinToString("\n")
            }
            hud.visibility = VISIBLE
        } else {
            hud.visibility = GONE
        }
    }

    /** A resolução e a taxa que o painel entrega ao jogo agora. */
    private fun panelInfo(): String {
        val metrics = resources.displayMetrics
        val rate = runCatching {
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display
            } else {
                null
            }
            display?.refreshRate ?: 0f
        }.getOrDefault(0f)
        return if (rate > 0f) {
            "${metrics.widthPixels}x${metrics.heightPixels} ${rate.roundToInt()}Hz"
        } else {
            "${metrics.widthPixels}x${metrics.heightPixels}"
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
        panel.background = rounded(Color.argb(240, 18, 10, 38), 20f, 1.5f, accent())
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
        header.addView(TextView(context).apply {
            text = "LENIX"
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(accent())
            letterSpacing = 0.18f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        })
        header.addView(TextView(context).apply {
            text = "CLIENT ${Lenix.VERSION}"
            setTextColor(Color.argb(180, 196, 181, 253))
            letterSpacing = 0.16f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setPadding(dp(8f), dp(2f), 0, 0)
        })
        header.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(TextView(context).apply {
            text = "✕"
            setTextColor(Color.rgb(244, 63, 94))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(12f), dp(2f), dp(6f), dp(6f))
            setOnClickListener { setPanel(false) }
        })
        content.addView(header)

        // Tabs: one subject per page.
        val tabs = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(10f), 0, dp(4f))
        }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        TABS.forEachIndexed { index, name ->
            val selected = index == tab
            row.addView(TextView(context).apply {
                text = name
                gravity = Gravity.CENTER
                setPadding(dp(11f), dp(6f), dp(11f), dp(6f))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(
                    Typeface.DEFAULT,
                    if (selected) Typeface.BOLD else Typeface.NORMAL,
                )
                setTextColor(if (selected) Color.WHITE else Color.argb(170, 232, 221, 255))
                background = rounded(if (selected) accent() else Color.argb(28, 255, 255, 255), 10f)
                setOnClickListener {
                    tab = index
                    buildContent()
                }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6f) })
        }
        tabs.addView(row)
        content.addView(tabs)
        content.addView(divider())

        when (tab) {
            0 -> hudTab()
            1 -> performanceTab()
            2 -> screenTab()
            3 -> inputTab()
            4 -> appearanceTab()
            else -> aboutTab()
        }

        panel.post { panel.scrollTo(0, scroll) }
    }

    private fun hudTab() {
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
        content.addView(divider())
        content.addView(choiceRow("Posição", arrayOf("↖", "↗", "↙", "↘"), config.hudCorner) {
            update(config.copy(hudCorner = it))
        })
        content.addView(sliderRow("Opacidade", 10, 100, (config.hudOpacity * 100).roundToInt(), "%") {
            update(config.copy(hudOpacity = it / 100f), rebuild = false)
        })
        content.addView(sliderRow("Tamanho", 70, 180, (config.hudScale * 100).roundToInt(), "%") {
            update(config.copy(hudScale = it / 100f), rebuild = false)
        })
        content.addView(divider())
        content.addView(switchRow("Gráfico de frame time", "Histórico dos últimos quadros", config.hudGraph) {
            update(config.copy(hudGraph = it))
        })
        content.addView(switchRow("CPU do processo", "Tempo de CPU gasto pelo jogo", config.hudCpu) {
            update(config.copy(hudCpu = it))
        })
        content.addView(switchRow("Temperatura", "Temperatura da bateria", config.hudTemp) {
            update(config.copy(hudTemp = it))
        })
        content.addView(switchRow("Resolução e taxa", "Tamanho do painel e Hz", config.hudInfo) {
            update(config.copy(hudInfo = it))
        })
        content.addView(switchRow("Fundo", "Caixa atrás dos números", config.hudBackground) {
            update(config.copy(hudBackground = it))
        })
        content.addView(switchRow("Linha única", "Tudo em uma linha só", config.hudCompact) {
            update(config.copy(hudCompact = it))
        })
        content.addView(choiceRow("Cor", arrayOf("Branco", "Roxo", "Verde", "Âmbar"), config.hudColor) {
            update(config.copy(hudColor = it))
        })
        content.addView(choiceRow(
            "Atualização",
            arrayOf("250 ms", "500 ms", "1 s"),
            HUD_INTERVALS.indexOf(config.hudInterval).coerceAtLeast(0),
        ) { index -> update(config.copy(hudInterval = HUD_INTERVALS[index])) })
    }

    private fun performanceTab() {
        content.addView(choiceRow(
            "Limite de FPS",
            arrayOf("Livre", "30", "45", "60", "90", "120", "144"),
            Lenix.LIMITS.indexOf(config.fpsLimit).coerceAtLeast(0),
        ) { index -> update(config.copy(fpsLimit = Lenix.LIMITS[index])) })
        content.addView(switchRow(
            "Menu a 30 fps",
            "Menu e telas paradas a 30 fps; o mundo não é afetado",
            config.menuFps > 0,
        ) { on ->
            update(config.copy(menuFps = if (on) 30 else 0))
            note(if (on) "aplica no próximo quadro" else "menu volta a rodar livre")
        })
        content.addView(divider())
        content.addView(switchRow("VSync", "Sincroniza com o painel (menos rasgos, mais atraso)", config.vsync) {
            update(config.copy(vsync = it))
            note("vsync vale a partir do próximo quadro do jogo")
        })
        content.addView(sliderRow("Prioridade", -10, 0, config.priority + 10, "") {
            update(config.copy(priority = it - 10), rebuild = false)
        })
        content.addView(subtitle("Prioridade menor = mais urgente. -4 é o padrão; -10 é agressiva."))
        content.addView(divider())
        content.addView(switchRow(
            "Núcleos rápidos",
            "Mantém o thread que desenha no cluster mais rápido do aparelho",
            config.fastCores,
        ) {
            update(config.copy(fastCores = it))
            note(if (it) "aplica no próximo quadro" else "volta a usar todos os núcleos")
        })
    }

    private fun screenTab() {
        content.addView(switchRow("Preencher a tela", "Estica o jogo até as bordas, sem barras", config.fill) {
            update(config.copy(fill = it))
            note("aplica ao reabrir o jogo")
        })
        content.addView(divider())
        content.addView(choiceRow("Resolução", Lenix.RESOLUTIONS, config.resolution.coerceIn(0, 3)) {
            update(config.copy(resolution = it))
            note("aplica ao reabrir o jogo")
        })
        content.addView(divider())
        content.addView(choiceRow(
            "Escala de renderização",
            SCALES.map { "$it%" }.toTypedArray(),
            SCALES.indexOf(config.scale).coerceAtLeast(0),
        ) { index ->
            update(config.copy(scale = SCALES[index]))
            note("aplica ao reabrir o jogo")
        })
        content.addView(subtitle("Menos pixels por quadro é o que mais reduz o tempo de quadro."))
        content.addView(divider())
        content.addView(switchRow(
            "Upscale Catmull-Rom",
            "Amplia no container em vez de deixar o sistema esticar; a tela do jogo fica do tamanho do painel",
            GuestImage.upscale(context),
        ) { on ->
            GuestImage.setUpscale(context, on)
            note(if (on) "aplica ao reabrir o jogo" else "volta ao esticamento do sistema")
        })
        content.addView(subtitle(
            "Ligado, a escala acima é aplicada dentro do container: o layout continua o do painel e o " +
                "quadro chega ampliado por Catmull-Rom. Substitui o efeito de imagem (nitidez/SMAA).",
        ))
    }

    private fun inputTab() {
        content.addView(switchRow(
            "Toque sem buffer",
            "Entrega cada movimento na hora, sem juntar amostras",
            config.unbufferedTouch,
        ) { update(config.copy(unbufferedTouch = it)) })
        content.addView(divider())
        content.addView(switchRow("Teclado", "Teclas vão para o jogo", config.keyboard) {
            update(config.copy(keyboard = it))
        })
        content.addView(switchRow("Mouse", "Movimento e botões do mouse", config.mouse) {
            update(config.copy(mouse = it))
        })
        content.addView(sliderRow(
            "Sensibilidade do mouse",
            1,
            10,
            config.mouseSensitivity.coerceIn(1, 10),
            "x",
        ) { update(config.copy(mouseSensitivity = it), rebuild = false) })
        content.addView(switchRow("Inverter Y", "Inverte o eixo vertical da câmera", config.mouseInvertY) {
            update(config.copy(mouseInvertY = it))
        })
        content.addView(switchRow(
            "Cursor lock",
            "Cursor no centro enquanto o jogo tem o ponteiro",
            config.cursorLock,
        ) { update(config.copy(cursorLock = it)) })
        content.addView(subtitle("O jogo lê os eixos relativos do mouse; o botão esquerdo vira ataque e a roda chega como rolagem."))
        content.addView(divider())
        content.addView(switchRow("Controle", "Analógico e botões do gamepad", config.gamepad) {
            update(config.copy(gamepad = it))
        })
    }

    private fun appearanceTab() {
        content.addView(choiceRow("Cor", Lenix.ACCENT_NAMES, config.accent.coerceIn(0, 5)) {
            update(config.copy(accent = it))
        })
        content.addView(divider())
        content.addView(switchRow("Botão do Lenix", "Mostra o botão flutuante no jogo", config.overlay) {
            update(config.copy(overlay = it))
        })
        content.addView(subtitle("O botão é a única entrada do menu: o HUD não recebe toque."))
    }

    private fun aboutTab() {
        content.addView(subtitle("Lenix Client ${Lenix.VERSION}"))
        content.addView(subtitle("Container de Minecraft PE 1.2.8 · 64 bits"))
        content.addView(divider())

        content.addView(sectionLabel("Comunidade"))
        content.addView(linkRow(
            "Discord · Leni Multiplayer",
            "O app da Play Store: avisos, mundos e partidas",
            LINK_LENI_DISCORD,
        ))
        content.addView(linkRow(
            "Discord · Desenvolvimento",
            "Projetos em andamento, este container incluído",
            LINK_DEV_DISCORD,
        ))
        content.addView(linkRow(
            "GitHub · vonleni/mcpe-1.2.8-64bits",
            "Código, issues e o changelog do port de 64 bits",
            LINK_GITHUB,
        ))

        content.addView(divider())
        content.addView(sectionLabel("O que dá para ajustar"))
        content.addView(subtitle("HUD: FPS, tempo de quadro, RAM e bateria."))
        content.addView(subtitle("Desempenho: limite de FPS, vsync e prioridade."))
        content.addView(subtitle("Tela: preencher e resolução do canvas do jogo."))
        content.addView(subtitle("Entrada: toque sem buffer, teclado, mouse e controle."))

        content.addView(divider())
        content.addView(subtitle(
            "Fork de trabalho do Armbat (Apache-2.0): o motor de 1.2.8 é ARM 32 bits " +
                "rodando sobre o Dynarmic, sem root e sem segundo Android.",
        ))
        if (needsRestart) {
            content.addView(subtitle("Algumas opções só valem ao reabrir o jogo."))
        }
    }

    private fun note(text: String) {
        content.addView(subtitle(text))
    }

    // ---- widgets -----------------------------------------------------------

    private fun divider(): View = View(context).apply {
        setBackgroundColor(Color.argb(40, 168, 85, 247))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f))
            .apply { topMargin = dp(8f); bottomMargin = dp(8f) }
    }

    private fun subtitle(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(Color.argb(150, 196, 181, 253))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setPadding(0, dp(2f), 0, dp(6f))
    }

    /** O título de um bloco da aba Sobre, no tom de destaque do painel. */
    private fun sectionLabel(text: String): TextView = TextView(context).apply {
        this.text = text.uppercase()
        setTextColor(Color.argb(210, 216, 180, 254))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
        letterSpacing = 0.16f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(8f), 0, dp(2f))
    }

    /**
     * Uma linha que abre um endereço.
     *
     * O painel é uma janela desta mesma aplicação, então o link sai pelo
     * `ACTION_VIEW` comum: o sistema abre o Discord, o navegador ou a loja que
     * o jogador já usa, sem permissão nenhuma. Sem quem atenda, a linha fica
     * quieta -- um painel de configuração não pode cair por causa de um link.
     */
    private fun linkRow(title: String, description: String, url: String): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11f), dp(9f), dp(9f), dp(9f))
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(50, 168, 85, 247)),
                rounded(Color.argb(26, 168, 85, 247), 11f, 1f, Color.argb(60, 168, 85, 247)),
                null,
            )
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6f) }
            setOnClickListener { openLink(url) }
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(context).apply {
            text = title
            setTextColor(Color.rgb(245, 243, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        })
        labels.addView(TextView(context).apply {
            text = description
            setTextColor(Color.argb(140, 196, 181, 253))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setPadding(0, dp(1f), 0, 0)
        })
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = "abrir ›"
            setTextColor(Color.argb(220, 216, 180, 254))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setPadding(dp(8f), 0, 0, 0)
        })
        return row
    }

    private fun openLink(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            // Nenhum aplicativo atende o endereço: o link não faz nada e o
            // painel continua funcionando.
        }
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
            chips.addView(TextView(context).apply {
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
            }, LinearLayout.LayoutParams(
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
        header.addView(TextView(context).apply {
            text = title
            setTextColor(Color.rgb(245, 243, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(context).apply {
            text = "$value$suffix"
            setTextColor(accent())
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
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
                    readout(header, progress + min, suffix)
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

    /** Updates the value label of a slider without rebuilding the row. */
    private fun readout(header: LinearLayout, value: Int, suffix: String) {
        val label = header.getChildAt(1) as? TextView ?: return
        label.text = "$value$suffix"
    }

    companion object {
        private const val HUD_INTERVAL = 500L

        /** Ritmos de atualização do HUD, em milissegundos. */
        private val HUD_INTERVALS = intArrayOf(250, 500, 1000)
        private val TABS = arrayOf("HUD", "Desempenho", "Tela", "Entrada", "Aparência", "Sobre")

        /** Os endereços da aba Sobre. */
        private const val LINK_LENI_DISCORD = "https://dsc.gg/leni"
        private const val LINK_DEV_DISCORD = "https://discord.gg/Xg6X4vbtyk"
        private const val LINK_GITHUB = "https://github.com/vonleni/mcpe-1.2.8-64bits"

        /** Render scales offered, in percent of the filled canvas. */
        private val SCALES = intArrayOf(100, 90, 80, 70, 60)
    }
}

/**
 * O gráfico de tempo de quadro do HUD, como o de um monitor de jogo.
 *
 * Cada amostra é uma barra; a altura é o tempo do quadro contra o maior da
 * janela, com uma linha de referência em 16,7 ms (60 Hz). Não guarda mais que
 * a largura do próprio gráfico: o histórico é do olho, não do processo.
 */
private class FrameGraphView(context: Context) : View(context) {

    private val samples = ArrayDeque<Float>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var tint = Color.WHITE

    fun setTint(color: Int) {
        tint = color
        invalidate()
    }

    fun push(milliseconds: Float) {
        samples.addLast(milliseconds.coerceIn(0f, 120f))
        while (samples.size > MAX_SAMPLES) {
            samples.removeFirst()
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (samples.isEmpty()) {
            return
        }
        val width = width.toFloat()
        val height = height.toFloat()
        val peak = max(16.7f, samples.max())
        val reference = height - (16.7f / peak) * (height - 2f)
        paint.color = Color.argb(70, 255, 255, 255)
        paint.strokeWidth = 1f
        canvas.drawLine(0f, reference, width, reference, paint)
        val bar = width / MAX_SAMPLES
        paint.color = tint
        samples.forEachIndexed { index, value ->
            val top = height - (value / peak) * (height - 2f)
            canvas.drawRect(index * bar, top, index * bar + bar * 0.7f, height, paint)
        }
    }

    companion object {
        private const val MAX_SAMPLES = 96
    }
}
