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
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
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

    init {
        LenixTheme.applyTheme(config)
    }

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

    /** O HUD inteiro: um passe de desenho, um elemento por leitor. */
    private val hud = LenixHudView(context)
    private val button = TextView(context)
    private val panel = LinearLayout(context)

    /** O topo fixo da folha: marca, estado e abas. */
    private val chrome = LinearLayout(context)

    /** A parte que rola: os cartões da aba atual. */
    private val panelScroll = ScrollView(context)

    /** Confirmação em dois toques do "Restaurar", sem diálogo. */
    private var resetArmed = false

    /** Véu atrás da janela; é ele que dá contraste ao texto. */
    private val scrim = View(context)

    /** A rail de categorias (a navegação, como no client de referência). */
    private val railView = LinearLayout(context)

    /** Texto da busca. */
    private var searchQuery = ""

    /** Seção aberta como página; nulo mostra a grade. */
    private var openSection: String? = null

    /** Coletor usado para montar as seções sem desenhá-las. */
    private var collectingSections: MutableList<Pair<String, List<View>>>? = null
    private val content = LinearLayout(context)
    private val keysView = KeystrokeView(context)
    private val crossView = CrosshairView(context)

    /** O modo de mover: HUD e teclas recebem o toque em vez de o jogo. */
    private var hudEdit = false

    private val keyListener: (Int, Boolean) -> Unit = { code, down -> onGuestKey(code, down) }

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
        buildKeys()
        buildCrosshair()
        buildButton()
        buildPanel()
        refreshHud()
    }

    // ---- lifecycle ---------------------------------------------------------

    /** Puts the overlay above the activity, anchored to its own window. */
    fun show(anchor: View) {
        // É aqui, e não no start(): quem monta a sobreposição chama show(), e a
        // imagem do jogo já está carregada neste ponto -- o mapa de símbolos só
        // resolve endereço depois disso.
        LenixHooks.install(context)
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
        // O jogo já carregou a imagem quando a sobreposição entra: é aqui que o
        // mapa de símbolos consegue resolver endereço para as funções do jogo.
        LenixHooks.install(context)
        LenixKeys.listener = keyListener
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    fun stop() {
        if (LenixKeys.listener === keyListener) {
            LenixKeys.listener = null
        }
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
            applyPanelSize()
            refreshChrome()
            buildContent()
            scrim.visibility = VISIBLE
            panel.visibility = VISIBLE
            // A busca é um EditText de verdade: para o teclado abrir, o popup
            // precisa aceitar foco. Fechado, ele volta a ser um véu passivo.
            runCatching {
                popup.isFocusable = true
                popup.update()
            }
            LenixMotion.sheetIn(panel, sideShift())
        } else {
            scrim.visibility = GONE
            runCatching {
                popup.isFocusable = false
                popup.update()
            }
            LenixMotion.sheetOut(panel, sideShift()) { panel.visibility = GONE }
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
        hud.isFocusable = false
        hud.visibility = GONE
        hud.onMoved = { elements ->
            update(config.copy(hudLayout = LenixHudSpec.format(elements)), rebuild = false)
        }
        addView(hud, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        applyHudStyle()
    }

    private fun applyHudStyle() {
        hud.color = hudColor()
        hud.accent = accent()
        hud.showBackground = config.hudBackground
        hud.opacity = config.hudOpacity
        hud.scale = config.hudScale.coerceIn(0.75f, 1.5f)
        hud.compact = config.hudCompact
        hud.elements = LenixHudSpec.load(config)
        hud.visibility = if (config.hud) VISIBLE else GONE
        hud.alpha = if (hudEdit) 0.78f else 1f
        hud.isClickable = hudEdit
        hud.invalidate()
    }

    /** A cor dos números do HUD, escolhida na aba HUD. */
    private fun hudColor(): Int = LenixTheme.hudText(config, accent())

    private fun buildKeys() {
        keysView.visibility = GONE
        keysView.setOnTouchListener(MoveListener(keysView) { x, y ->
            update(config.copy(keysX = x, keysY = y), rebuild = false)
        })
        addView(
            keysView,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ),
        )
        applyKeysStyle()
    }

    private fun applyKeysStyle() {
        keysView.setStyle(hudColor(), config.keysOpacity, config.keysScale, accent())
        keysView.isClickable = hudEdit
        keysView.visibility = if (config.keys) VISIBLE else GONE
        positionKeys()
    }

    private fun positionKeys() {
        val params = keysView.layoutParams as? LayoutParams ?: return
        keysView.translationX = 0f
        keysView.translationY = 0f
        if (config.keysX >= 0f && config.keysY >= 0f) {
            if (width == 0 || keysView.width == 0) {
                if (keysView.visibility == VISIBLE) post { positionKeys() }
                return
            }
            params.gravity = Gravity.TOP or Gravity.START
            val left = (config.keysX * width - keysView.width / 2f).toInt()
                .coerceIn(0, (width - keysView.width).coerceAtLeast(0))
            val top = (config.keysY * height - keysView.height / 2f).toInt()
                .coerceIn(0, (height - keysView.height).coerceAtLeast(0))
            params.setMargins(left, top, 0, 0)
        } else {
            params.gravity = Gravity.BOTTOM or Gravity.START
            params.setMargins(dp(12f), dp(8f), dp(12f), dp(14f))
        }
        keysView.layoutParams = params
    }

    /** O modo de mover: os dois readouts acendem e passam a receber o dedo. */
    private fun applyHudEdit() {
        hud.isClickable = hudEdit
        keysView.isClickable = hudEdit
        hud.alpha = if (hudEdit) 0.78f else 1f
        keysView.alpha = if (hudEdit) 0.78f else 1f
    }

    private fun onGuestKey(code: Int, down: Boolean) {
        val index = LenixKeys.CODES.indexOf(code)
        if (index < 0 || !config.keys) {
            return
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            keysView.setKey(index, down)
        } else {
            post { keysView.setKey(index, down) }
        }
    }

    // ---- mira ---------------------------------------------------------------

    private fun buildCrosshair() {
        crossView.visibility = GONE
        addView(
            crossView,
            FrameLayout.LayoutParams(
                dp(CROSSHAIR_BOX.toFloat()),
                dp(CROSSHAIR_BOX.toFloat()),
                Gravity.CENTER,
            ),
        )
        applyCrosshairStyle()
    }

    private fun applyCrosshairStyle() {
        // O interruptor é o do catálogo: o campo do config sobrou da primeira
        // versão e não tem controle no painel, então exigir os dois deixava a
        // mira permanentemente apagada.
        val on = LenixMods.enabled(context, "crosshair")
        crossView.setStyle(
            accent(),
            CROSS_COLORS[config.crossColor.coerceIn(0, CROSS_COLORS.size - 1)],
            config.crossGap.coerceIn(0, 12),
            config.crossLength.coerceIn(2, 18),
            config.crossThickness.coerceIn(1, 6),
            config.crossDot,
            config.crossOutline,
        )
        crossView.visibility = if (on) VISIBLE else GONE
    }

    private fun buildButton() {
        button.text = "LENIX"
        button.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        button.setTextColor(LenixUi.textOnAccent)
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        button.letterSpacing = 0.12f
        button.gravity = Gravity.CENTER
        button.setPadding(dp(13f), dp(8f), dp(13f), dp(8f))
        button.elevation = dp(6f).toFloat()
        button.background = rounded(accent(), 18f, 1.5f, LenixUi.onAccentBorder)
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
        positionKeys()
        super.onSizeChanged(w, h, oldw, oldh)
        post {
            applyButtonPosition()
            applyHudStyle()
            applyPanelSize()
        }
    }

    /**
     * A janela do menu: compacta, centrada no lado, com véu atrás.
     *
     * Medidas da referência (makoclient `mod_menu.rs`): header 44, aba 28,
     * cartão 98x110, busca 24, linha 26, raio 10 da janela e 6 do cartão,
     * respiro 10. No celular a rail de 36 vira 104 (precisa de texto legível) e
     * a grade mostra duas colunas em vez de quatro.
     */
    private fun buildPanel() {
        scrim.setBackgroundColor(LenixUi.withAlpha(LenixUi.scrim, 140))
        scrim.visibility = GONE
        scrim.isClickable = false
        addView(scrim, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        panel.orientation = LinearLayout.VERTICAL
        panel.background = sheetSkin()
        panel.elevation = dp(18f).toFloat()
        panel.visibility = GONE

        chrome.orientation = LinearLayout.VERTICAL
        chrome.setPadding(dp(14f), dp(2f), dp(14f), 0)

        railView.orientation = LinearLayout.VERTICAL
        railView.setPadding(dp(4f), dp(6f), dp(4f), dp(6f))
        val railScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            addView(railView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }

        panelScroll.isFillViewport = false
        panelScroll.isHorizontalScrollBarEnabled = false
        panelScroll.isVerticalScrollBarEnabled = false
        panelScroll.isFocusable = false
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(8f), dp(2f), dp(10f), dp(10f))
        panelScroll.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val body = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        body.addView(railScroll, LinearLayout.LayoutParams(dp(108f), ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(panelScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        panel.addView(handle())
        panel.addView(chrome)
        panel.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        panel.addView(
            footer(),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        addView(panel, LayoutParams(0, 0, Gravity.END or Gravity.CENTER_VERTICAL))
        applyPanelSize()
    }

    /** Abreviação da rail: 104 dp não cabem "Desempenho" em caixa alta. */
    private fun shortTab(name: String): String = when (name) {
        "Desempenho" -> "Perf"
        "Entrada" -> "Input"
        "Aparência" -> "Visual"
        else -> name
    }

    /** O puxador da folha: o sinal de que isto é uma folha, não uma janela. */
    private fun handle(): View = View(context).apply {
        background = rounded(LenixUi.withAlpha(LenixUi.textMuted, 120), LenixUi.Radius.pill)
        layoutParams = LinearLayout.LayoutParams(dp(36f), dp(4f)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8f)
        }
    }

    /** A pele da folha, num lugar só. */
    private fun sheetSkin(): android.graphics.drawable.GradientDrawable =
        rounded(panelColor(), LenixUi.Radius.sheet, 1f, LenixUi.cardLine)

    /** O rodapé fixo: abrir o editor do HUD e restaurar o padrão. */
    private fun footer(): View {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(6f), dp(14f), dp(10f))
        }
        fun action(label: String): TextView = TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textMuted)
            letterSpacing = 0.10f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
            background = rounded(LenixUi.fillGhost, 9f, 1f, cardLine)
            isClickable = true
        }
        val edit = action("EDITOR DE HUD")
        edit.setOnClickListener {
            setPanel(false)
            hudEdit = true
            applyHudEdit()
        }
        val reset = action("RESTAURAR")
        reset.setOnClickListener {
            if (resetArmed) {
                resetArmed = false
                reset.text = "RESTAURAR"
                update(Lenix.Config())
            } else {
                resetArmed = true
                reset.text = "TOCAR DE NOVO"
                reset.postDelayed({
                    resetArmed = false
                    reset.text = "RESTAURAR"
                }, 3000)
            }
        }
        bar.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6f) })
        bar.addView(reset, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return bar
    }

    /** O lado de onde a folha entra, conforme a aba Aparência. */
    private fun sideShift(): Float = (if (config.panelSide == 1) -1f else 1f) * dp(28f)

    private fun applyPanelSize() {
        if (width == 0 || height == 0) {
            return
        }
        // Proporção da referência (66% x 64% de tela), mais alta no celular
        // porque aqui o conteúdo é a grade.
        val sheetWidth = (width * 0.94f).toInt().coerceAtMost(dp(400f))
        val sheetHeight = (height * 0.88f).toInt().coerceAtMost(dp(560f))
        val params = LayoutParams(
            sheetWidth,
            sheetHeight,
            (if (config.panelSide == 1) Gravity.START else Gravity.END) or Gravity.CENTER_VERTICAL,
        )
        params.setMargins(dp(8f), dp(8f), dp(8f), dp(8f))
        panel.layoutParams = params
        panel.background = sheetSkin()
    }

    /** A cor do painel, com a opacidade que a aba Aparência escolhe. */
    private fun panelColor(): Int = LenixTheme.panelColor(config)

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
        if (hudEdit && (hits(hud, ev) || hits(keysView, ev))) {
            return super.dispatchTouchEvent(ev)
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

    /**
     * Arrasta um readout quando o modo de mover está ligado, e só então: fora
     * dele o toque pertence ao jogo e a sobreposição o encaminha.
     */
    private inner class MoveListener(
        private val target: View,
        private val commit: (Float, Float) -> Unit,
    ) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0f
        private var startY = 0f
        private var dragging = false

        override fun onTouch(view: View, ev: MotionEvent): Boolean {
            if (!hudEdit) {
                return false
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = target.x
                    startY = target.y
                    dragging = false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!dragging && abs(dx) + abs(dy) > dp(6f)) {
                        dragging = true
                    }
                    if (dragging) {
                        target.x = (startX + dx)
                            .coerceIn(0f, (width - target.width).toFloat().coerceAtLeast(0f))
                        target.y = (startY + dy)
                            .coerceIn(0f, (height - target.height).toFloat().coerceAtLeast(0f))
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val centerX = ((target.x + target.width / 2f) / width).coerceIn(0f, 1f)
                        val centerY = ((target.y + target.height / 2f) / height).coerceIn(0f, 1f)
                        commit(centerX, centerY)
                    }
                }
            }
            return true
        }
    }

    // ---- HUD ---------------------------------------------------------------

    private fun refreshHud() {
        if (!config.hud) {
            hud.visibility = GONE
            return
        }
        stats.sample(context)
        if (config.hudGraph) {
            hud.pushFrame(stats.frameMs)
        }
        val extras = ArrayList<String>(6)
        if (config.hudCpu) extras += "CPU ${stats.cpuPercent.roundToInt()}%"
        if (config.hudRam) extras += "${stats.ramMb} MB"
        if (config.hudTemp) extras += String.format("%.0f°C", stats.batteryTempC)
        if (config.hudBattery) extras += "${batteryPercent()}%"
        if (config.hudInfo) extras += panelInfo()
        if (LenixMods.enabled(context, "cps")) extras += "CPS ${LenixClicks.perSecond()}"
        if (LenixMods.enabled(context, "stopwatch")) {
            val seconds = LenixClicks.sessionSeconds()
            extras += String.format("%d:%02d", seconds / 60, seconds % 60)
        }
        hud.visibility = VISIBLE
        // Vida e armadura sao dado do jogo, nao estimativa: NaN/-1 significam
        // "a sonda ainda nao viu o jogador" e o elemento nao desenha nada.
        hud.setValues(
            fps = if (config.hudFps) stats.fps.roundToInt() else null,
            frameMs = if (config.hudFrame) stats.frameMs else null,
            extras = extras,
            health = LenixHooks.health(),
            armor = LenixHooks.armor(),
        )
    }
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
        LenixTheme.applyTheme(new)
        Lenix.save(context, new)
        applyHudStyle()
        applyKeysStyle()
        applyCrosshairStyle()
        button.background = rounded(accent(), 18f, 1.5f, LenixUi.onAccentBorder)
        button.visibility = if (new.overlay) VISIBLE else GONE
        panel.background = sheetSkin()
        applyPanelSize()
        applyButtonPosition()
        refreshHud()
        if (rebuild && isPanelOpen) {
            // O topo fixo também lê tokens: trocar de tema com a folha aberta
            // precisa repintar cabeçalho, chips e abas, não só os cartões.
            refreshChrome()
            buildContent()
        }
        onAccentChanged?.invoke()
    }

    // ---- painel ------------------------------------------------------------

    /** A tipografia e o respiro do painel num lugar só. */
    private val compactRows: Boolean get() = config.panelCompact
    private fun titleSp(): Float = if (compactRows) 12.5f else 14f
    private fun bodySp(): Float = if (compactRows) 9.5f else 10.5f
    private fun rowTop(): Float = if (compactRows) 4f else 7f
    private fun rowBottom(): Float = if (compactRows) 4f else 7f

    // ---- tokens -----------------------------------------------------------
    // Uma paleta só: tudo que o painel desenha sai daqui. Antes cada seção
    // escolhia o próprio cinza e o resultado era uma colagem.
    private val panelBg = LenixUi.panel
    private val cardBg = LenixUi.card
    private val cardLine = LenixUi.cardLine
    private val textMain = LenixUi.textMain
    private val textMuted = LenixUi.textMuted

    private fun buildContent() {
        val section = openSection
        if (section != null) {
            buildPage(section)
            return
        }
        val query = searchQuery.trim().lowercase()
        val found = sectionsFor(tab).filter {
            query.isEmpty() || it.first.lowercase().contains(query)
        }
        content.removeAllViews()
        if (found.isEmpty()) {
            content.addView(TextView(context).apply {
                text = "Nada encontrado."
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(6f), dp(12f), 0, 0)
            })
            return
        }
        var row: LinearLayout? = null
        found.forEachIndexed { index, pair ->
            if (index % 2 == 0) {
                row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                content.addView(
                    row,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8f) },
                )
            }
            row?.addView(
                sectionCard(pair.first, pair.second),
                LinearLayout.LayoutParams(0, dp(92f), 1f).apply {
                    if (index % 2 == 0) rightMargin = dp(8f)
                },
            )
        }
    }

    /**
     * As seções de uma aba, coletadas sem desenhar.
     *
     * As funções de aba continuam sendo a fonte de verdade das opções: elas
     * chamam `group(título, linhas)` e `group` registra no coletor. A grade, a
     * busca e a página falam do mesmo conteúdo, sem duplicar opção.
     */
    private fun sectionsFor(tab: Int): List<Pair<String, List<View>>> {
        val collected = mutableListOf<Pair<String, List<View>>>()
        collectingSections = collected
        when (tab) {
            0 -> hudTab()
            1 -> performanceTab()
            2 -> screenTab()
            3 -> inputTab()
            4 -> appearanceTab()
            5 -> modsTab()
            else -> aboutTab()
        }
        collectingSections = null
        content.removeAllViews()
        return collected
    }

    /** Cartão da grade: título, contagem e seta, como o cartão de mod. */
    private fun sectionCard(title: String, rows: List<View>): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(LenixUi.card, 6f, 1f, LenixUi.cardLine)
            setPadding(dp(11f), dp(9f), dp(9f), dp(9f))
            isClickable = true
            setOnClickListener {
                openSection = title
                buildContent()
            }
        }
        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        top.addView(TextView(context).apply {
            text = title
            setTextColor(LenixUi.textMain)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 2
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(TextView(context).apply {
            text = ">"
            setTextColor(accent())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.END
        }, LinearLayout.LayoutParams(dp(16f), ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(top, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        card.addView(TextView(context).apply {
            text = "${rows.size} opções"
            setTextColor(LenixUi.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(4f), 0, 0)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        card.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        return card
    }

    /** Página de uma seção: voltar, título e as linhas de verdade. */
    private fun buildPage(title: String) {
        val rows = sectionsFor(tab).firstOrNull { it.first == title }?.second ?: return
        content.removeAllViews()
        content.addView(TextView(context).apply {
            text = "<  $title"
            setTextColor(LenixUi.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(4f), dp(8f), 0, dp(8f))
            isClickable = true
            setOnClickListener {
                openSection = null
                buildContent()
            }
        })
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(LenixUi.card, 8f, 1f, LenixUi.cardLine)
            setPadding(dp(12f), 0, dp(12f), 0)
        }
        rows.forEachIndexed { index, row ->
            if (index > 0) {
                box.addView(View(context).apply { setBackgroundColor(LenixUi.cardLine) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)))
            }
            box.addView(row)
        }
        content.addView(box)
    }

    /** Remonta o topo fixo: marca, estado real do client e abas. */
    /** Remonta o topo (marca + busca) e a rail, que é a navegação. */
    private fun refreshChrome() {
        chrome.removeAllViews()
        chrome.addView(headerView())
        chrome.addView(searchBar())
        railView.removeAllViews()
        TABS.forEachIndexed { index, name ->
            val item = railItem(shortTab(name), index == tab) {
                if (tab != index) {
                    tab = index
                    openSection = null
                    refreshChrome()
                    buildContent()
                }
            }
            railView.addView(
                item,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30f)),
            )
        }
    }

    /** A marca, o estado real do client e o fechar. */
    /** Marca no topo-esquerda e fechar no topo-direita, como na referência. */
    private fun headerView(): View {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(6f))
        }
        header.addView(TextView(context).apply {
            text = "LENIX"
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(textMain)
            letterSpacing = 0.16f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44f)))
        header.addView(TextView(context).apply {
            text = "MCPE 1.2.8"
            setTextColor(accent())
            letterSpacing = 0.10f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            setPadding(dp(8f), dp(4f), 0, 0)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, dp(44f), 1f))
        header.addView(TextView(context).apply {
            text = "X"
            gravity = Gravity.CENTER
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = rounded(LenixUi.fillGhost, 7f)
            isClickable = true
            setOnClickListener { setPanel(false) }
        }, LinearLayout.LayoutParams(dp(28f), dp(28f)))
        return header
    }

    /** Busca permanente, como a do menu de mods de referência. */
    private fun searchBar(): View {
        val field = EditText(context).apply {
            hint = "Buscar"
            setSingleLine(true)
            setText(searchQuery)
            setSelection(text.length)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(textMain)
            setHintTextColor(textMuted)
            setPadding(dp(10f), 0, dp(10f), 0)
            background = rounded(LenixUi.well, 5f, 1f, LenixTheme.accentEdge(accent()))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val text = s?.toString().orEmpty()
                    if (text != searchQuery) {
                        searchQuery = text
                        openSection = null
                        buildContent()
                    }
                }
            })
        }
        field.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36f)).apply { bottomMargin = dp(8f) }
        return field
    }

    /** Um item da rail: barra de accent quando ativo. */
    private fun railItem(label: String, active: Boolean, tap: () -> Unit): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (active) setBackgroundColor(LenixUi.selected)
            isClickable = true
            setOnClickListener { tap() }
        }
        row.addView(View(context).apply {
            setBackgroundColor(accent())
            visibility = if (active) VISIBLE else INVISIBLE
        }, LinearLayout.LayoutParams(dp(2f), ViewGroup.LayoutParams.MATCH_PARENT))
        row.addView(TextView(context).apply {
            text = label.uppercase()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            letterSpacing = 0.10f
            typeface = Typeface.create(Typeface.DEFAULT, if (active) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (active) LenixUi.textMain else LenixUi.textMuted)
            setPadding(dp(9f), 0, 0, 0)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f))
        return row
    }

    /**
     * O que o client sabe do jogo agora: mapa de símbolos, sonda e quadro.
     * Sem isto o painel mentia -- um mod podia estar "ligado" e o mapa nem
     * carregado, e nada na tela dizia isso.
     */
    /**
     * Uma faixa de abas, rolável na horizontal: cabe o nome inteiro, a aba
     * ativa é óbvia e não gasta metade do painel com uma grade.
     */
    /**
     * Um bloco do painel: título de seção e um cartão com as linhas dentro.
     *
     * Os assuntos ficam separados por cartão em vez de uma lista contínua: a
     * leitura vira "onde está o assunto" e não "quantas linhas até achar".
     */
    private fun group(title: String, rows: List<View>): View {
        collectingSections?.add(title to rows)
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(sectionLabel(title))
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(
                LenixUi.cardFill,
                LenixUi.Radius.card,
                1f,
                LenixUi.cardLine,
            )
            setPadding(dp(12f), dp(1f), dp(12f), dp(1f))
        }
        rows.forEachIndexed { index, row ->
            if (index > 0) {
                box.addView(View(context).apply {
                    setBackgroundColor(LenixTheme.divider(accent()))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(1f),
                    )
                })
            }
            box.addView(row)
        }
        column.addView(box, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10f) })
        return column
    }

    private fun hudTab() {
        content.addView(group("Medidores", listOf(
            switchRow("HUD ligado", "Os medidores sobre o jogo", config.hud) {
                update(config.copy(hud = it))
            },
            switchRow("FPS", "Quadros apresentados por segundo", config.hudFps) {
                update(config.copy(hudFps = it))
            },
            switchRow("Tempo de quadro", "Milissegundos por quadro", config.hudFrame) {
                update(config.copy(hudFrame = it))
            },
            switchRow("CPU do processo", "Tempo de CPU gasto pelo jogo", config.hudCpu) {
                update(config.copy(hudCpu = it))
            },
            switchRow("Memória", "Memória residente do processo", config.hudRam) {
                update(config.copy(hudRam = it))
            },
            switchRow("Bateria", "Carga restante", config.hudBattery) {
                update(config.copy(hudBattery = it))
            },
            switchRow("Temperatura", "Temperatura da bateria", config.hudTemp) {
                update(config.copy(hudTemp = it))
            },
            switchRow("Resolução e taxa", "Tamanho do painel e Hz", config.hudInfo) {
                update(config.copy(hudInfo = it))
            },
        )))

        content.addView(group("Leitura", listOf(
            colorRow("Cor dos números", HUD_COLORS, config.hudColor) {
                update(config.copy(hudColor = it))
            },
            switchRow("Fundo", "Caixa atrás dos números", config.hudBackground) {
                update(config.copy(hudBackground = it))
            },
            switchRow("Linha única", "Tudo em uma linha só", config.hudCompact) {
                update(config.copy(hudCompact = it))
            },
            switchRow("Gráfico de frame time", "Histórico dos últimos quadros", config.hudGraph) {
                update(config.copy(hudGraph = it))
            },
            sliderRow("Opacidade", 10, 100, (config.hudOpacity * 100).roundToInt(), "%") {
                update(config.copy(hudOpacity = it / 100f), rebuild = false)
            },
            sliderRow("Tamanho", 70, 180, (config.hudScale * 100).roundToInt(), "%") {
                update(config.copy(hudScale = it / 100f), rebuild = false)
            },
            choiceRow(
                "Atualização",
                arrayOf("250 ms", "500 ms", "1 s"),
                HUD_INTERVALS.indexOf(config.hudInterval).coerceAtLeast(0),
            ) { index -> update(config.copy(hudInterval = HUD_INTERVALS[index])) },
        )))

        content.addView(group("Posição", listOf(
            switchRow("Mover HUD", "Arraste o HUD e as teclas com o dedo", hudEdit) { on ->
                hudEdit = on
                applyHudEdit()
                note(if (on) "arraste os readouts; volte aqui para sair do modo" else "posição salva")
                update(config, rebuild = true)
            },
            switchRow(
                "Posição livre",
                "Usa o lugar arrastado em vez do canto",
                config.hudX >= 0f && config.hudY >= 0f,
            ) { on ->
                if (!on) {
                    update(config.copy(hudX = -1f, hudY = -1f))
                }
                note(if (on) "ligue \"Mover HUD\" para arrastar" else "volta ao canto escolhido")
            },
            choiceRow("Canto", arrayOf("↖", "↗", "↙", "↘"), config.hudCorner) {
                update(config.copy(hudCorner = it))
            },
        )))

        content.addView(group("Teclas na tela", listOf(
            switchRow(
                "Ligar",
                "W A S D, Shift e Espaço enquanto a tecla estiver apertada",
                config.keys,
            ) { update(config.copy(keys = it)) },
            sliderRow("Tamanho", 60, 200, (config.keysScale * 100).roundToInt(), "%") {
                update(config.copy(keysScale = it / 100f), rebuild = false)
            },
            sliderRow("Opacidade", 10, 100, (config.keysOpacity * 100).roundToInt(), "%") {
                update(config.copy(keysOpacity = it / 100f), rebuild = false)
            },
        )))
    }

    private fun performanceTab() {
        content.addView(group("Quadro", listOf(
            choiceRow(
                "Limite de FPS",
                arrayOf("Livre", "30", "45", "60", "90", "120", "144"),
                Lenix.LIMITS.indexOf(config.fpsLimit).coerceAtLeast(0),
            ) { index -> update(config.copy(fpsLimit = Lenix.LIMITS[index])) },
            switchRow("VSync", "Sincroniza com o painel: menos rasgos, mais atraso", config.vsync) {
                update(config.copy(vsync = it))
                note("vale a partir do próximo quadro do jogo")
            },
            switchRow(
                "Menu a 30 fps",
                "Menu e telas paradas a 30 fps; o mundo não é afetado",
                config.menuFps > 0,
            ) { on ->
                update(config.copy(menuFps = if (on) 30 else 0))
                note(if (on) "aplica no próximo quadro" else "menu volta a rodar livre")
            },
        )))

        content.addView(group("Processo", listOf(
            sliderRow("Prioridade", -10, 0, config.priority + 10, "") {
                update(config.copy(priority = it - 10), rebuild = false)
            },
            switchRow(
                "Núcleos rápidos",
                "Mantém o thread que desenha no cluster mais rápido",
                config.fastCores,
            ) {
                update(config.copy(fastCores = it))
                note(if (it) "aplica no próximo quadro" else "volta a usar todos os núcleos")
            },
        )))
        content.addView(subtitle("Prioridade menor = mais urgente. -4 é o padrão; -10 é agressiva."))
    }

    private fun screenTab() {
        content.addView(group("Janela", listOf(
            switchRow("Preencher a tela", "Estica o jogo até as bordas, sem barras", config.fill) {
                update(config.copy(fill = it))
                note("aplica ao reabrir o jogo")
            },
            choiceRow("Resolução", Lenix.RESOLUTIONS, config.resolution.coerceIn(0, 3)) {
                update(config.copy(resolution = it))
                note("aplica ao reabrir o jogo")
            },
        )))

        content.addView(group("Renderização", listOf(
            choiceRow(
                "Escala",
                SCALES.map { "$it%" }.toTypedArray(),
                SCALES.indexOf(config.scale).coerceAtLeast(0),
            ) { index ->
                update(config.copy(scale = SCALES[index]))
                note("aplica ao reabrir o jogo")
            },
            switchRow(
                "Upscale Catmull-Rom",
                "Amplia no container em vez de deixar o sistema esticar",
                GuestImage.upscale(context),
            ) { on ->
                GuestImage.setUpscale(context, on)
                note(if (on) "aplica ao reabrir o jogo" else "volta ao esticamento do sistema")
            },
        )))
        content.addView(subtitle("Menos pixels por quadro é o que mais reduz o tempo de quadro."))
        content.addView(subtitle(
            "Com o upscale ligado, a escala acima é aplicada dentro do container: o layout continua o do " +
                "painel e o quadro chega ampliado por Catmull-Rom. Substitui o efeito de imagem.",
        ))
    }

    private fun inputTab() {
        content.addView(group("Toque", listOf(
            switchRow(
                "Toque sem buffer",
                "Entrega cada movimento na hora, sem juntar amostras",
                config.unbufferedTouch,
            ) { update(config.copy(unbufferedTouch = it)) },
        )))

        content.addView(group("Ponteiro", listOf(
            switchRow("Mouse", "Movimento e botões do mouse", config.mouse) {
                update(config.copy(mouse = it))
            },
            sliderRow(
                "Sensibilidade",
                1,
                10,
                config.mouseSensitivity.coerceIn(1, 10),
                "x",
            ) { update(config.copy(mouseSensitivity = it), rebuild = false) },
            switchRow("Inverter Y", "Inverte o eixo vertical da câmera", config.mouseInvertY) {
                update(config.copy(mouseInvertY = it))
            },
            switchRow(
                "Cursor lock",
                "Cursor no centro enquanto o jogo tem o ponteiro",
                config.cursorLock,
            ) { update(config.copy(cursorLock = it)) },
        )))
        content.addView(subtitle("O jogo lê os eixos relativos do mouse; o botão esquerdo vira ataque."))

        content.addView(group("Teclado e controle", listOf(
            switchRow("Teclado", "Teclas vão para o jogo", config.keyboard) {
                update(config.copy(keyboard = it))
            },
            switchRow("Controle", "Analógico e botões do gamepad", config.gamepad) {
                update(config.copy(gamepad = it))
            },
        )))
        content.addView(subtitle("O readout de teclas da aba HUD mostra o que o jogo está recebendo."))
    }

    /** As quatro paletas, em duas linhas de dois. */
    private fun themeRow(): View {
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        listOf(0, 2).forEach { start ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6f), 0, dp(2f))
            }
            for (index in start..start + 1) {
                val on = index == config.theme
                row.addView(TextView(context).apply {
                    text = LenixUi.themeName(index)
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(if (on) LenixUi.textOnAccent else textMain)
                    typeface = Typeface.create(
                        Typeface.DEFAULT,
                        if (on) Typeface.BOLD else Typeface.NORMAL,
                    )
                    setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
                    background = rounded(
                        if (on) accent() else LenixUi.fillGhost,
                        9f,
                        1f,
                        if (on) accent() else LenixUi.cardLine,
                    )
                    isClickable = true
                    setOnClickListener {
                        if (config.theme != index) {
                            update(config.copy(theme = index))
                        }
                    }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(6f)
                })
            }
            column.addView(row)
        }
        return column
    }

    private fun appearanceTab() {
        content.addView(group("Tema", listOf(themeRow())))

        content.addView(group("Marca", listOf(
            accentRow(),
            choiceRow("Lado do painel", arrayOf("Direita", "Esquerda"), config.panelSide) {
                update(config.copy(panelSide = it))
            },
            switchRow("Linhas compactas", "Cabe mais assunto na mesma tela", config.panelCompact) {
                update(config.copy(panelCompact = it))
            },
            sliderRow("Opacidade do painel", 70, 100, (config.panelOpacity * 100).roundToInt(), "%") {
                update(config.copy(panelOpacity = it / 100f), rebuild = false)
            },
        )))

        content.addView(group("Overlay", listOf(
            switchRow("Botão do Lenix", "Mostra o botão flutuante no jogo", config.overlay) {
                update(config.copy(overlay = it))
            },
        )))
        content.addView(subtitle("O botão é a única entrada do menu: o HUD não recebe toque fora do modo de mover."))
    }

    /**
     * O catálogo, como página própria.
     *
     * Cada linha diz o que o mod faz e de onde ele tira o número: os que só usam
     * a sobreposição acendem agora; os que esperam endereço no mapa do Ghidra
     * aparecem apagados e com a razão à vista, para ninguém achar que estão
     * quebrados.
     */
    private fun modsTab() {
        content.addView(subtitle(LenixMods.summary()))
        LenixMods.ALL.groupBy { it.group }.forEach { (group, mods) ->
            content.addView(group(group, mods.map { mod ->
                if (mod.ready) {
                    switchRow(mod.name, mod.description, LenixMods.enabled(context, mod.id)) { on ->
                        LenixMods.setEnabled(context, mod.id, on)
                        refreshHud()
                    }
                } else {
                    switchRow(mod.name, "${mod.description} · espera o mapa de símbolos", false) {
                        note("este depende de um endereço no jogo, ainda não mapeado")
                    }
                }
            }))
        }

        content.addView(group("Mira · editor", listOf(
            sliderRow("Vão", 0, 12, config.crossGap, " px") {
                update(config.copy(crossGap = it), rebuild = false)
            },
            sliderRow("Comprimento", 2, 18, config.crossLength, " px") {
                update(config.copy(crossLength = it), rebuild = false)
            },
            sliderRow("Espessura", 1, 6, config.crossThickness, " px") {
                update(config.copy(crossThickness = it), rebuild = false)
            },
            switchRow("Ponto central", "Um pixel no meio da mira", config.crossDot) {
                update(config.copy(crossDot = it))
            },
            switchRow("Contorno preto", "Mantém a mira legível em fundo claro", config.crossOutline) {
                update(config.copy(crossOutline = it))
            },
            colorRow("Cor", CROSS_COLORS, config.crossColor) {
                update(config.copy(crossColor = it))
            },
        )))
    }

    private fun aboutTab() {
        content.addView(group("Cliente", listOf(
            subtitle("Lenix Client ${Lenix.VERSION}"),
            subtitle("Container de Minecraft PE 1.2.8 · 64 bits"),
        )))

        content.addView(group("Comunidade", listOf(
            linkRow(
                "Discord · Leni Multiplayer",
                "O app da Play Store: avisos, mundos e partidas",
                LINK_LENI_DISCORD,
            ),
            linkRow(
                "Discord · Desenvolvimento",
                "Projetos em andamento, este container incluído",
                LINK_DEV_DISCORD,
            ),
            linkRow(
                "GitHub · vonleni/mcpe-1.2.8-64bits",
                "Código, issues e o changelog do port de 64 bits",
                LINK_GITHUB,
            ),
        )))

        content.addView(group("O que dá para ajustar", listOf(
            subtitle("HUD: medidores, cor, fundo, gráfico e posição livre."),
            subtitle("Desempenho: limite de FPS, vsync, prioridade e núcleos rápidos."),
            subtitle("Tela: preencher, resolução e escala de renderização."),
            subtitle("Entrada: toque, mouse, teclado, controle e keystrokes."),
            subtitle("Aparência: cor, lado e opacidade do painel."),
        )))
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
        setBackgroundColor(LenixTheme.heroFill(accent()))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f))
            .apply { topMargin = dp(8f); bottomMargin = dp(8f) }
    }

    private fun subtitle(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(LenixUi.heroTextDim)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp())
        setPadding(0, dp(4f), 0, dp(4f))
    }

    /** O título de uma seção: maiúsculas, espaçadas, no tom do destaque. */
    private fun sectionLabel(text: String): TextView = TextView(context).apply {
        this.text = text.uppercase()
        setTextColor(LenixUi.heroText)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
        letterSpacing = 0.18f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(2f), dp(10f), 0, dp(6f))
    }

    /** Uma linha de rótulo com o valor à direita, para sliders e escolhas. */
    private fun rowTitle(title: String): TextView = TextView(context).apply {
        text = title
        setTextColor(LenixUi.heroTitle)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSp())
    }

    private fun rowDescription(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(LenixUi.heroHint)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp())
        setPadding(0, dp(1f), 0, 0)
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
            setPadding(0, dp(rowTop()), dp(2f), dp(rowBottom()))
            isClickable = true
            setOnClickListener { onChange(!checked) }
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(rowTitle(title))
        if (description.isNotEmpty()) {
            labels.addView(rowDescription(description))
        }
        val toggle = LenixSwitch(context).apply {
            accent = this@LenixOverlay.accent()
            isOn = checked
            this.onChange = { value -> onChange(value) }
        }
        row.minimumHeight = dp(48f)
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(toggle, LinearLayout.LayoutParams(dp(40f), dp(22f)).apply { leftMargin = dp(12f) })
        return row
    }

    private fun choiceRow(
        title: String,
        options: Array<String>,
        selected: Int,
        onPick: (Int) -> Unit,
    ): View {
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(rowTitle(title), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(rowTop()); bottomMargin = dp(6f) })
        val chips = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(rowBottom()) }
        }
        val track = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        options.forEachIndexed { index, label ->
            val on = index == selected
            track.addView(TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(
                    Typeface.DEFAULT,
                    if (on) Typeface.BOLD else Typeface.NORMAL,
                )
                setTextColor(if (on) LenixUi.textOnAccent else LenixUi.textSoft)
                background = rounded(
                    if (on) accent() else LenixUi.fillLive,
                    10f,
                    if (on) 1f else 0f,
                    accent(),
                )
                isClickable = true
                setOnClickListener { onPick(index) }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6f) })
        }
        chips.addView(track)
        column.addView(chips)
        return column
    }

    /** A cor do destaque como amostras: ver a cor vale mais que ler o nome. */
    private fun accentRow(): View {
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(rowTitle("Cor do destaque"), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(rowTop()); bottomMargin = dp(6f) })
        val swatches = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(rowBottom()))
        }
        Lenix.ACCENTS.forEachIndexed { index, color ->
            val selected = index == config.accent
            swatches.addView(View(context).apply {
                setBackgroundColor(Color.TRANSPARENT)
                background = rounded(color, 16f, if (selected) 3f else 1f, if (selected) LenixUi.textPrimary else LenixUi.swatchLine)
                layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f)).apply { rightMargin = dp(8f) }
                isClickable = true
                setOnClickListener { update(config.copy(accent = index)) }
            })
        }
        swatches.addView(TextView(context).apply {
            text = Lenix.ACCENT_NAMES[config.accent.coerceIn(0, Lenix.ACCENT_NAMES.size - 1)]
            setTextColor(LenixUi.textSoft)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp())
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(32f),
        ).apply { leftMargin = dp(2f) })
        column.addView(swatches)
        return column
    }

    /** A linha de cor do HUD: mesma ideia das amostras, quatro tons de leitura. */
    private fun colorRow(
        title: String,
        colors: IntArray,
        selected: Int,
        onPick: (Int) -> Unit,
    ): View {
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(rowTitle(title), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(rowTop()); bottomMargin = dp(6f) })
        val swatches = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(rowBottom()))
        }
        colors.forEachIndexed { index, color ->
            val on = index == selected
            swatches.addView(View(context).apply {
                background = rounded(color, 16f, if (on) 3f else 1f, if (on) accent() else LenixUi.swatchLineOn)
                layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { rightMargin = dp(8f) }
                isClickable = true
                setOnClickListener { onPick(index) }
            })
        }
        column.addView(swatches)
        return column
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
            setPadding(0, dp(rowTop()), 0, dp(rowBottom()))
            isClickable = true
            isFocusable = true
            setOnClickListener { openLink(url) }
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(rowTitle(title))
        labels.addView(rowDescription(description))
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = "abrir ›"
            setTextColor(accent())
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp())
            setPadding(dp(8f), 0, dp(2f), 0)
        })
        return row
    }

    private fun openLink(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            // Nenhum aplicativo atende o endereço: o link não faz nada e o
            // painel continua funcionando.
            note("nenhum aplicativo atende esse endereço")
        }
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
            setPadding(0, dp(rowTop()), 0, 0)
        }
        header.addView(rowTitle(title), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(context).apply {
            text = "$value$suffix"
            setTextColor(accent())
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        val span = (max - min).coerceAtLeast(1)
        val bar = LenixSlider(context).apply {
            accent = this@LenixOverlay.accent()
            fraction = ((value - min).toFloat() / span).coerceIn(0f, 1f)
            this.onChange = { f ->
                readout(header, (min + f * span).roundToInt(), suffix)
            }
            this.onCommit = { f ->
                onChange((min + f * span).roundToInt())
            }
        }
        column.addView(header)
        column.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(rowBottom()) })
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
        private val TABS = arrayOf(
            "HUD", "Desempenho", "Tela", "Entrada", "Aparência", "Mods", "Sobre",
        )

        /** Os endereços da aba Sobre. */
        private const val LINK_LENI_DISCORD = "https://dsc.gg/leni"
        private const val LINK_DEV_DISCORD = "https://discord.gg/Xg6X4vbtyk"
        private const val LINK_GITHUB = "https://github.com/vonleni/mcpe-1.2.8-64bits"

        /** Render scales offered, in percent of the filled canvas. */
        private val SCALES = intArrayOf(100, 90, 80, 70, 60)

        /** Cores da mira: branco, preto, verde e o destaque do tema. */
        private val CROSS_COLORS = intArrayOf(
            LenixUi.hudTextPrimary,
            LenixUi.crossDark,
            LenixUi.okText,
            LenixUi.accentDefault,
        )

        /** Caixa da mira: o maior vão e comprimento que os sliders permitem. */
        private const val CROSSHAIR_BOX = 80

        /** Cores de leitura do HUD: branco, destaque, verde e âmbar. */
        private val HUD_COLORS = intArrayOf(
            LenixUi.hudTextPrimary,
            LenixUi.accentDefault,
            LenixUi.okText,
            LenixUi.warnText,
        )
    }
}

/**
 * O gráfico de tempo de quadro do HUD, como o de um monitor de jogo.
 *
 * Cada amostra é uma barra; a altura é o tempo do quadro contra o maior da
 * janela, com uma linha de referência em 16,7 ms (60 Hz). Não guarda mais que
 * a largura do próprio gráfico: o histórico é do olho, não do processo.
 */
/**
 * As teclas que o teclado está segurando, como o readout de um cliente de jogo.
 *
 * Três fileiras: W; A S D; Shift e Espaço. Uma caixa arredondada por tecla,
 * desenhada a cada mudança de estado -- sem uma view por tecla, que mediria e
 * desenharia por conta própria um punhado de vezes por segundo à toa.
 */
private class KeystrokeView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressed = BooleanArray(LenixKeys.CODES.size)
    private val boxes = Array(LenixKeys.CODES.size) { RectF() }
    private var textColor = LenixUi.hudTextPrimary
    private var boxAlpha = 0.55f
    private var scale = 1f
    private var tint = LenixUi.hudTextPrimary

    private val unit: Float get() = 25f * density * scale
    private val gap: Float get() = 4f * density * scale

    fun setStyle(color: Int, opacity: Float, scale: Float, accent: Int) {
        textColor = color
        boxAlpha = opacity.coerceIn(0.1f, 1f)
        this.scale = scale.coerceIn(0.6f, 2f)
        tint = accent
        requestLayout()
        invalidate()
    }

    fun setKey(index: Int, down: Boolean) {
        if (index !in pressed.indices || pressed[index] == down) {
            return
        }
        pressed[index] = down
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = (unit * 3f + gap * 2f).roundToInt()
        setMeasuredDimension(side, side)
        layoutBoxes(side.toFloat(), side.toFloat())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        layoutBoxes(w.toFloat(), h.toFloat())
    }

    /** W sozinho; A S D na fileira do meio; Shift e Espaço repartem a de baixo. */
    private fun layoutBoxes(width: Float, height: Float) {
        val center = width / 2f
        boxes[0].set(center - unit / 2f, 0f, center + unit / 2f, unit)
        var x = 0f
        for (index in 1..3) {
            boxes[index].set(x, unit + gap, x + unit, unit * 2f + gap)
            x += unit + gap
        }
        val top = (unit + gap) * 2f
        val shift = unit * 1.2f
        boxes[4].set(0f, top, shift, top + unit)
        boxes[5].set(shift + gap, top, width, top + unit)
    }

    override fun onDraw(canvas: Canvas) {
        val radius = 5f * density * scale
        for (index in boxes.indices) {
            val box = boxes[index]
            val down = pressed[index]
            paint.style = Paint.Style.FILL
            paint.color = if (down) {
                LenixUi.withAlpha(tint, (boxAlpha * 255).toInt())
            } else {
                LenixUi.withAlpha(LenixUi.keyIdle, (boxAlpha * 170).toInt())
            }
            canvas.drawRoundRect(box, radius, radius, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = density
            paint.color = if (down) {
                LenixUi.textOnAccent
            } else {
                LenixUi.withAlpha(tint, 120)
            }
            canvas.drawRoundRect(box, radius, radius, paint)
            paint.style = Paint.Style.FILL
            paint.color = if (down) LenixUi.shadowSolid else textColor
            paint.textSize = (if (index == 4) 6.5f else 9f) * density * scale
            paint.textAlign = Paint.Align.CENTER
            val baseline = box.centerY() - (paint.descent() + paint.ascent()) / 2f
            canvas.drawText(LenixKeys.LABELS[index], box.centerX(), baseline, paint)
        }
    }
}

/**
 * A mira, porta do mod "crosshair" do makoclient.
 *
 * Quatro traços e um ponto, com contorno preto opcional: é a mira que o jogador
 * vê quando o jogo esconde a dele. Desenho puro, sem toque -- o alvo continua
 * do jogo.
 */
private class CrosshairView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var accentColor = LenixUi.hudTextPrimary
    private var color = LenixUi.hudTextPrimary
    private var gap = 4
    private var length = 7
    private var thickness = 2
    private var dot = true
    private var outline = true

    fun setStyle(
        accent: Int,
        color: Int,
        gap: Int,
        length: Int,
        thickness: Int,
        dot: Boolean,
        outline: Boolean,
    ) {
        accentColor = accent
        this.color = if (color == LenixUi.accentDefault) accent else color
        this.gap = gap
        this.length = length
        this.thickness = thickness
        this.dot = dot
        this.outline = outline
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val t = thickness * density
        val g = gap * density
        val l = length * density

        fun arm(left: Float, top: Float, right: Float, bottom: Float) {
            if (outline) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = t + 2f * density
                paint.color = LenixUi.shadow
                canvas.drawRect(left, top, right, bottom, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = color
            canvas.drawRect(left, top, right, bottom, paint)
        }

        // topo, baixo, esquerda, direita
        arm(cx - t / 2f, cy - g - l, cx + t / 2f, cy - g)
        arm(cx - t / 2f, cy + g, cx + t / 2f, cy + g + l)
        arm(cx - g - l, cy - t / 2f, cx - g, cy + t / 2f)
        arm(cx + g, cy - t / 2f, cx + g + l, cy + t / 2f)

        if (dot) {
            if (outline) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2f * density
                paint.color = LenixUi.shadow
                canvas.drawCircle(cx, cy, t, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = color
            canvas.drawCircle(cx, cy, t / 2f, paint)
        }
    }
}
