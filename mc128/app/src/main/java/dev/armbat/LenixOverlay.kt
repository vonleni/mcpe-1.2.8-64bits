package dev.armbat

import android.app.Activity
import android.content.Context
import dev.armbat.mods.LenixScripts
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
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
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
        // O painel tem um EditText de busca: sem pedir o IME, o teclado do
        // sistema nunca abre dentro de um popup (Samsung e Xiaomi inclusive).
        inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
        setBackgroundDrawable(null)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            // O hook pode precisar de mais de uma tentativa (a imagem do jogo
            // carrega depois da sobreposição). install() tem backoff próprio e
            // volta na hora quando já está armado.
            LenixHooks.retryIfNeeded(context)
            LenixHooks.watchdog()
            refreshHud()
            handler.postDelayed(this, config.hudInterval.coerceIn(200, 2000).toLong())
        }
    }

    /**
     * Tick curto dos mods de estado: sprint/sneak precisam ser reaplicados e o
     * combo conta ataques sem depender do intervalo do HUD.
     */
    private val modTicker = object : Runnable {
        override fun run() {
            // 10 Hz basta para sprint/sneak/cooldown; 20 Hz mantinha a thread
            // principal acordada sem ganho visível.
            if (LenixModRuntime.tick(context)) {
                handler.postDelayed(this, 100L)
            }
        }
    }

    /** Só existe ticker enquanto algum mod de estado está ligado. */
    private fun restartModTicker() {
        handler.removeCallbacks(modTicker)
        // Um último tick aplica o desligamento (FOV de volta ao padrão, sprint
        // e sneak soltos) antes de o ticker parar. Sem ele, desligar um mod
        // deixava o jogo no estado anterior até outro mod acordar o ticker.
        if (LenixModRuntime.tick(context)) {
            handler.postDelayed(modTicker, 100L)
        }
    }

    /** O HUD inteiro: um passe de desenho, um elemento por leitor. */
    private val hud = LenixHudView(context)

    /** Botões de toque dos mods (zoom, sprint...): alternam sem abrir o menu. */
    private val touchKeys = LenixTouchKeys(context)
    private val button = LenixFab(context)
    private val panel = LinearLayout(context)

    /** O topo fixo da folha: marca, estado e abas. */
    private val chrome = LinearLayout(context)

    /** A parte que rola: os cartões da aba atual. */
    private val panelScroll = ScrollView(context)

    /** Confirmação em dois toques do "Restaurar", sem diálogo. */
    private var resetArmed = false

    /** Véu atrás da janela; é ele que dá contraste ao texto. */
    private val scrim = View(context)

    /** Puxador de redimensionamento no canto da janela. */
    private val resize = FrameLayout(context)

    /** A rail de categorias (a navegação, como no client de referência). */
    private val railView = LinearLayout(context)

    /** Texto da busca. */
    private var searchQuery = ""

    /** Módulo aberto na tela de configuração. */
    private var openMod: String? = null

    /** Categoria escolhida na grade de módulos. */
    private var modCategory = "Todos"

    /** Coletor usado para montar as seções sem desenhá-las. */
    private var collectingSections: MutableList<Pair<String, List<View>>>? = null
    private val content = LinearLayout(context)
    private val crossView = CrosshairView(context)

    /** O modo de mover: o HUD recebe o toque em vez de o jogo. */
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
        buildTouchKeys()
        buildCrosshair()
        buildButton()
        buildPanel()
        refreshHud()
        restartModTicker()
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
        LenixScripts.start(context)
        LenixKeys.listener = keyListener
        // A tecla capturada na tela de ajuste volta para a mesma página.
        LenixBinds.onCapture = { id ->
            if (openMod == id && isPanelOpen) {
                buildContent()
            }
        }
        applyTouchKeys()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        restartModTicker()
    }

    fun stop() {
        LenixModRuntime.releaseFreelook()
        LenixModRuntime.releaseThirdFront()
        if (LenixKeys.listener === keyListener) {
            LenixKeys.listener = null
        }
        LenixBinds.onCapture = null
        LenixBinds.cancelCapture()
        // Sem isso, fechar o painel deixava o ticker de 100 ms dos mods
        // acordando a thread principal com o jogo em segundo plano.
        handler.removeCallbacks(modTicker)
        handler.removeCallbacks(ticker)
        LenixScripts.stop()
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
        if (open) {
            // O painel é uma saída de emergência: nenhum toque pode continuar
            // segurando a câmera livre por trás dele.
            LenixModRuntime.releaseFreelook()
            LenixModRuntime.releaseThirdFront()
        }
        isPanelOpen = open
        ArmbatLog.i("Armbat", "lenix: panel ${if (open) "open" else "closed"}")
        if (open) {
            applyPanelSize()
            refreshChrome()
            buildContent()
            scrim.visibility = VISIBLE
            panel.visibility = VISIBLE
            resize.visibility = VISIBLE
            applyTouchKeys()
            // A busca é um EditText de verdade: para o teclado abrir, o popup
            // precisa aceitar foco. Fechado, ele volta a ser um véu passivo.
            runCatching {
                popup.isFocusable = true
                // Encolhe a janela quando o teclado abre, para o campo de busca
                // e o conteúdo não ficarem atrás dele.
                popup.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
                popup.update()
            }
            LenixMotion.sheetIn(panel, sideShift())
            panel.postDelayed({
                ArmbatLog.i(
                    "Armbat",
                    "lenix: panel ${panel.width}x${panel.height} at ${panel.left},${panel.top} " +
                        "vis=${panel.visibility} alpha=${panel.alpha} ty=${panel.translationY} " +
                        "popup=${popup.width}x${popup.height}",
                )
            }, 400)
        } else {
            scrim.visibility = GONE
            applyTouchKeys()
            runCatching {
                context.getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(windowToken, 0)
            }
            runCatching {
                popup.isFocusable = false
                popup.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
                popup.update()
            }
            resize.visibility = GONE
            LenixMotion.sheetOut(panel, sideShift()) { panel.visibility = GONE }
        }
        onPanelVisibility?.invoke(open)
    }

    // ---- drawing -----------------------------------------------------------

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun accent(): Int = LenixTheme.accent(config)

    /** O segundo tom do gradiente (matiz + 35), como o `--ac2` do mockup. */
    private fun accent2(): Int = LenixTheme.accent2(config)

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
        hud.accent2 = accent2()
        hud.showBackground = config.hudBackground
        hud.opacity = config.hudOpacity
        hud.scale = config.hudScale.coerceIn(0.9f, 1.5f)
        hud.compact = config.hudCompact
        hud.fontMode = config.hudFont
        hud.keysScale = config.keysScale
        hud.keysActive = config.keysActive
        hud.keysIdle = config.keysIdle
        hud.keysOpacity = config.keysOpacity
        hud.elements = LenixHudSpec.load(config)
        hud.visibility = if (config.hud) VISIBLE else GONE
        hud.alpha = if (hudEdit) 0.78f else 1f
        hud.isClickable = hudEdit
        hud.invalidate()
    }

    /**
     * Os botões de toque ficam abaixo do painel e acima do HUD: o menu os cobre
     * quando abre, e eles cobrem os números sem depender da ordem de criação.
     */
    private fun buildTouchKeys() {
        touchKeys.visibility = GONE
        touchKeys.onToggle = { id -> toggleMod(id) }
        touchKeys.isOn = { id -> modEnabled(id) }
        touchKeys.onMoved = { id, x, y -> LenixBinds.setPosition(context, id, x, y) }
        // Freelook é de segurar: o dedo vira a câmera em terceira pessoa.
        // FRENTE também é de segurar, mas só troca a perspectiva.
        touchKeys.onHold = { id, down ->
            when (id) {
                "freelook" -> {
                    LenixModRuntime.setFreelookHeld(down, "touch")
                    restartModTicker()
                }
                "thirdfront" -> {
                    LenixModRuntime.setThirdFrontHeld(down, "touch")
                    restartModTicker()
                }
            }
        }
        touchKeys.onHoldDrag = { id, dx, dy ->
            if (id == "freelook") {
                LenixModRuntime.freelookDrag(context, dx, dy)
            }
        }
        addView(touchKeys, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        applyTouchKeys()
    }

    private fun applyTouchKeys() {
        touchKeys.accent = accent()
        touchKeys.size = config.touchSize
        touchKeys.opacity = config.touchOpacity
        touchKeys.holdIds = buildSet {
            add("thirdfront")
            if (LenixMods.bool(context, "freelook.hold", true)) {
                add("freelook")
            }
        }
        touchKeys.refresh()
        val any = LenixMods.ALL.any { it.ready && LenixBinds.button(context, it.id) }
        // No editor os botões ficam visíveis e arrastáveis: é lá que a posição
        // deles é escolhida, e um botão escondido não pode ser movido.
        val editing = editorRoot != null
        val visible = any && (!isPanelOpen || editing)
        touchKeys.visibility = if (visible) VISIBLE else GONE
        touchKeys.interactive = visible
        touchKeys.editing = editing
    }

    /** Alterna um mod pelo atalho de teclado ou pelo botão de toque. */
    fun toggleMod(id: String) {
        if (id == "freelook") {
            // Atalho: liga/desliga a câmera livre explicitamente. O botão de
            // toque usa o modo segurar e não passa por aqui.
            LenixModRuntime.toggleFreelook()
            refreshHud()
            touchKeys.syncState()
            return
        }
        setMod(id, !modEnabled(id))
    }

    /** A cor dos números do HUD, escolhida na aba HUD. */
    private fun hudColor(): Int = LenixTheme.hudText(config, accent())

    /** O modo de mover: o HUD acende e passa a receber o dedo. */
    private fun applyHudEdit() {
        hud.isClickable = hudEdit
        hud.alpha = if (hudEdit) 0.78f else 1f
        applyTouchKeys()
    }

    /** O jogo avisou que uma tecla mudou: repinta o elemento do HUD. */
    private fun onGuestKey(code: Int, down: Boolean) {
        val index = LenixKeys.CODES.indexOf(code)
        if (index < 0 || !config.keys) {
            return
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hud.setKeyPressed(index, down)
            editorPreview?.setKeyPressed(index, down)
        } else {
            post {
                hud.setKeyPressed(index, down)
                editorPreview?.setKeyPressed(index, down)
            }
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
        button.setAccent(accent(), accent2(), panelColor())
        button.visibility = if (config.overlay) VISIBLE else GONE
        addView(button, LayoutParams(dp(76f), dp(30f), Gravity.TOP or Gravity.START))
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
        // A pílula pequena no canto, não o disco grande de antes.
        val buttonWidth = dp(76f)
        val buttonHeight = dp(30f)
        val marginX = dp(4f)
        val marginY = dp(4f)
        val maxX = (width - buttonWidth - marginX).coerceAtLeast(marginX)
        val maxY = (height - buttonHeight - marginY).coerceAtLeast(marginY)
        val x = (config.buttonX.coerceIn(0f, 1f) * width - buttonWidth / 2f)
            .toInt().coerceIn(marginX, maxX)
        val y = (config.buttonY.coerceIn(0f, 1f) * height - buttonHeight / 2f)
            .toInt().coerceIn(marginY, maxY)
        val params = LayoutParams(buttonWidth, buttonHeight, Gravity.TOP or Gravity.START)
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

    /**
     * A janela do menu: compacta, centrada no lado, com véu atrás.
     *
     * Medidas da referência (makoclient `mod_menu.rs`): header 44, aba 28,
     * cartão 98x110, busca 24, linha 26, raio 10 da janela e 6 do cartão,
     * respiro 10. No celular a rail de 36 vira 104 (precisa de texto legível) e
     * a grade mostra duas colunas em vez de quatro.
     */
    private fun buildPanel() {
        scrim.setBackgroundColor(LenixUi.withAlpha(LenixUi.scrim, 110))
        scrim.visibility = GONE
        scrim.isClickable = false
        addView(scrim, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        panel.orientation = LinearLayout.VERTICAL
        panel.background = sheetSkin()
        panel.elevation = 0f
        panel.visibility = GONE
        panel.clipToOutline = true

        chrome.orientation = LinearLayout.VERTICAL
        railView.orientation = LinearLayout.VERTICAL
        railView.setPadding(dp(6f), dp(10f), dp(6f), dp(10f))
        railView.setBackgroundColor(LenixUi.withAlpha(LenixUi.panelDeep, 90))

        panelScroll.isFillViewport = false
        panelScroll.isHorizontalScrollBarEnabled = false
        panelScroll.isVerticalScrollBarEnabled = false
        panelScroll.isFocusable = false
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(12f), dp(8f), dp(12f), dp(12f))
        panelScroll.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        val landscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        railView.orientation = LinearLayout.VERTICAL
        railView.setPadding(dp(4f), dp(6f), dp(4f), dp(6f))
        railView.setBackgroundColor(LenixUi.withAlpha(LenixUi.panelDeep, 80))

        val body = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        body.addView(railView, LinearLayout.LayoutParams(dp(82f), ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(panelScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        panel.addView(topStrip())
        panel.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        addView(panel, LayoutParams(0, 0, Gravity.TOP or Gravity.START))
        val grip = LenixGripView(context)
        grip.ink = accent2()
        resize.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        resize.addView(grip, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        resize.setOnTouchListener(ResizeListener())
        addView(resize, LayoutParams(dp(26f), dp(26f), Gravity.TOP or Gravity.START))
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
        rounded(panelColor(), LenixTheme.radius(config), 1f, LenixUi.withAlpha(accent(), 140))

    /** O lado de onde a folha entra, conforme a aba Aparência. */
    private fun sideShift(): Float = (if (config.panelSide == 1) -1f else 1f) * dp(28f)

    private fun applyPanelSize() {
        if (width == 0 || height == 0) {
            return
        }
        val defaultW = (width * 0.995f).toInt().coerceAtMost(dp(520f))
        val defaultH = (height * 0.97f).toInt().coerceAtMost(dp(660f))
        val sheetWidth = if (config.panelW > 0f) {
            (width * config.panelW).toInt()
        } else {
            defaultW
        }.coerceIn(dp(280f), width - dp(8f))
        val sheetHeight = if (config.panelH > 0f) {
            (height * config.panelH).toInt()
        } else {
            defaultH
        }.coerceIn(dp(240f), height - dp(8f))
        val maxX = (width - sheetWidth).coerceAtLeast(0)
        val maxY = (height - sheetHeight).coerceAtLeast(0)
        val x = (if (config.panelX >= 0f) config.panelX * maxX else maxX / 2f).toInt().coerceIn(0, maxX)
        val y = (if (config.panelY >= 0f) config.panelY * maxY else maxY / 3f).toInt().coerceIn(0, maxY)
        val params = LayoutParams(sheetWidth, sheetHeight, Gravity.TOP or Gravity.START)
        params.leftMargin = x
        params.topMargin = y
        panel.layoutParams = params
        panel.background = sheetSkin()
        val handle = resize.layoutParams as LayoutParams
        handle.leftMargin = x + sheetWidth - dp(22f)
        handle.topMargin = y + sheetHeight - dp(22f)
        resize.layoutParams = handle
        resize.visibility = if (panel.visibility == VISIBLE) VISIBLE else GONE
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
        // O editor é um filho do overlay e precisa receber o toque: sem isto o
        // evento ia para o jogo e a tela do editor ficava morta.
        if (editorRoot != null) {
            cancelStreams(ev)
            super.dispatchTouchEvent(ev)
            return true
        }
        if (isPanelOpen) {
            // O painel captura o gesto; um dedo que já estava no jogo precisa
            // receber CANCEL, senão o movimento continua sem ninguém.
            cancelStreams(ev)
            // Tapping outside the panel closes it -- and the tap goes no further,
            // so closing the menu never presses a button in the game.
            if (!hits(panel, ev.x, ev.y)) {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    setPanel(false)
                }
                return true
            }
            super.dispatchTouchEvent(ev)
            return true
        }

        // ---- divisão do gesto por ponteiro ---------------------------------
        //
        // O popup é a janela de cima e recebe o gesto inteiro: o primeiro dedo
        // desce aqui e, se não acertou nada nosso, é encaminhado ao jogo. Até
        // agora a decisão olhava sempre o dedo 0 (`ev.x/ev.y`), então um segundo
        // dedo num botão era testado na posição do primeiro, ia para o jogo, e o
        // jogador precisava soltar tudo para o botão responder. Aqui cada dedo
        // tem o seu destino: os ids marcados como nossos vão para os botões, o
        // resto continua no fluxo do jogo.
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = ev.actionIndex
                val id = ev.getPointerId(index)
                if (ownPointer < 0 && owns(ev.getX(index), ev.getY(index))) {
                    ownPointer = id
                    ownDownTime = ev.eventTime
                    passthrough = false
                    sendSelf(ev, id, MotionEvent.ACTION_DOWN)
                } else {
                    val first = gamePointers.isEmpty()
                    gamePointers.add(id)
                    if (first) {
                        gameDownTime = ev.eventTime
                        // Um gesto que não tocou em nada nosso não precisa ser
                        // recriado: entregar o original preserva ponteiros,
                        // tempos e o histórico que o arrasto rápido usa.
                        passthrough = ownPointer < 0
                        if (passthrough) {
                            forwardOriginal(ev)
                        } else {
                            sendGame(ev, listOf(id), MotionEvent.ACTION_DOWN, 0)
                        }
                    } else if (passthrough) {
                        forwardOriginal(ev)
                    } else {
                        // O evento do segundo dedo leva TODOS os ponteiros do
                        // jogo: `ACTION_POINTER_DOWN` com índice 1 num evento de
                        // um ponteiro só faz o `ViewGroup` do jogo chamar
                        // `getPointerId(1)` e estourar IllegalArgumentException.
                        sendGame(
                            ev, gamePointers, MotionEvent.ACTION_POINTER_DOWN,
                            gamePointers.size - 1,
                        )
                    }
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (ownPointer >= 0) sendSelf(ev, ownPointer, MotionEvent.ACTION_MOVE)
                if (passthrough) {
                    forwardOriginal(ev)
                } else if (gamePointers.isNotEmpty()) {
                    sendGame(ev, gamePointers, MotionEvent.ACTION_MOVE, 0)
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val id = ev.getPointerId(ev.actionIndex)
                if (id == ownPointer) {
                    sendSelf(ev, id, MotionEvent.ACTION_UP)
                    ownPointer = -1
                } else if (id in gamePointers) {
                    val at = gamePointers.indexOf(id)
                    val last = gamePointers.size == 1
                    if (passthrough) {
                        forwardOriginal(ev)
                    } else {
                        sendGame(
                            ev, gamePointers,
                            if (last) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP,
                            if (last) 0 else at,
                        )
                    }
                    gamePointers.removeAt(at)
                    if (gamePointers.isEmpty()) passthrough = false
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (passthrough) {
                    forwardOriginal(ev)
                } else {
                    cancelStreams(ev)
                }
                passthrough = false
                gamePointers.clear()
                return true
            }
        }
        return true
    }

    /** Ponteiro (um dedo) que a sobreposição está usando agora. */
    private var ownPointer = -1

    /** O gesto é só do jogo: entrega o evento original, sem recriar. */
    private var passthrough = false

    /** Ponteiros (dedos) no fluxo do jogo, na ordem em que desceram. */
    private val gamePointers = ArrayList<Int>()
    private var ownDownTime = 0L
    private var gameDownTime = 0L

    /** O dedo caiu sobre algo nosso: botão do menu, HUD em edição ou botão de mod. */
    private fun owns(x: Float, y: Float): Boolean {
        if (hits(button, x, y)) {
            return true
        }
        if (hudEdit && hits(hud, x, y)) {
            return true
        }
        return touchKeys.interactive && touchKeys.visibility == VISIBLE &&
            touchKeys.claims(x, y)
    }

    /**
     * Uma cópia do evento com só os ponteiros pedidos.
     *
     * `obtain` com propriedades e coordenadas próprias é o que permite os dois
     * fluxos existirem ao mesmo tempo: o jogo recebe um gesto coerente com os
     * ids dele, e os botões recebem um gesto de um dedo só.
     */
    private fun copyFor(
        ev: MotionEvent,
        ids: List<Int>,
        action: Int,
        index: Int,
        downTime: Long,
    ): MotionEvent? {
        if (ids.isEmpty()) {
            return null
        }
        // Um POINTER_DOWN/UP com índice fora da lista é evento inválido e o
        // framework derruba o processo ao ler o ponteiro.
        if ((action == MotionEvent.ACTION_POINTER_DOWN ||
                action == MotionEvent.ACTION_POINTER_UP) && index !in ids.indices
        ) {
            return null
        }
        val properties = Array(ids.size) { MotionEvent.PointerProperties() }
        val coords = Array(ids.size) { MotionEvent.PointerCoords() }
        val fromIndices = IntArray(ids.size)
        for (at in ids.indices) {
            val from = ev.findPointerIndex(ids[at])
            if (from < 0) {
                return null
            }
            fromIndices[at] = from
            ev.getPointerProperties(from, properties[at])
            ev.getPointerCoords(from, coords[at])
        }
        val shifted = if (action == MotionEvent.ACTION_POINTER_DOWN ||
            action == MotionEvent.ACTION_POINTER_UP
        ) {
            action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        } else {
            action
        }
        val event = MotionEvent.obtain(
            downTime, ev.eventTime, shifted, ids.size, properties, coords,
            ev.metaState, ev.buttonState, ev.xPrecision, ev.yPrecision,
            ev.deviceId, ev.edgeFlags, ev.source, ev.flags,
        )
        // O Android junta vários movimentos num único MotionEvent e guarda os
        // anteriores em `history`. Recriar o evento sem eles fazia um arrasto
        // rápido chegar ao jogo como um salto só -- o jogo descartava/limitava
        // esse salto e a câmera parecia travar.
        if (shifted == MotionEvent.ACTION_MOVE && ev.historySize > 0) {
            val history = Array(ids.size) { MotionEvent.PointerCoords() }
            for (position in 0 until ev.historySize) {
                for (at in ids.indices) {
                    ev.getHistoricalPointerCoords(fromIndices[at], position, history[at])
                }
                event.addBatch(ev.getHistoricalEventTime(position), history, ev.metaState)
            }
        }
        return event
    }

    private fun sendSelf(ev: MotionEvent, id: Int, action: Int) {
        val copy = copyFor(ev, listOf(id), action, 0, ownDownTime) ?: return
        try {
            super.dispatchTouchEvent(copy)
        } finally {
            copy.recycle()
        }
    }

    /** Gesto sem botão do Lenix: o jogo recebe o evento como o Android o fez. */
    private fun forwardOriginal(ev: MotionEvent) {
        val activity = host
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            return
        }
        runCatching { activity.dispatchTouchEvent(ev) }
    }

    private fun sendGame(ev: MotionEvent, ids: List<Int>, action: Int, index: Int) {
        val copy = copyFor(ev, ids, action, index, gameDownTime) ?: return
        try {
            val activity = host
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                activity.dispatchTouchEvent(copy)
            }
        } finally {
            copy.recycle()
        }
    }

    /**
     * Solta os dois fluxos quando o menu abre por cima do dedo que estava no
     * jogo: sem o CANCEL o personagem continuaria andando, e um botão de segurar
     * (freelook) ficaria preso sem receber o UP.
     */
    private fun cancelStreams(ev: MotionEvent) {
        if (ownPointer >= 0) {
            sendSelf(ev, ownPointer, MotionEvent.ACTION_CANCEL)
            ownPointer = -1
        }
        if (gamePointers.isNotEmpty()) {
            val present = gamePointers.filter { ev.findPointerIndex(it) >= 0 }
            if (present.isNotEmpty()) {
                sendGame(ev, present, MotionEvent.ACTION_CANCEL, 0)
            }
            gamePointers.clear()
        }
    }

    private fun hits(view: View, ev: MotionEvent): Boolean = hits(view, ev.x, ev.y)

    private fun hits(view: View, x: Float, y: Float): Boolean {
        if (view.visibility != VISIBLE) {
            return false
        }
        val localX = x - view.left - view.translationX
        val localY = y - view.top - view.translationY
        return localX >= 0 && localY >= 0 && localX < view.width && localY < view.height
    }

    /** Drags the button around and opens the panel when it is tapped. */
    /** Arrasta a janela pela barra de título e guarda a posição. */
    private inner class WindowDrag : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false

        override fun onTouch(view: View, ev: MotionEvent): Boolean {
            val params = panel.layoutParams as LayoutParams
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.leftMargin
                    startY = params.topMargin
                    moved = false
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (abs(dx) + abs(dy) > dp(4f)) moved = true
                    if (moved) {
                        val maxX = (width - panel.width).coerceAtLeast(0)
                        val maxY = (height - panel.height).coerceAtLeast(0)
                        params.leftMargin = (startX + dx).toInt().coerceIn(0, maxX)
                        params.topMargin = (startY + dy).toInt().coerceIn(0, maxY)
                        panel.layoutParams = params
                        val handle = resize.layoutParams as LayoutParams
                        handle.leftMargin = params.leftMargin + panel.width - dp(22f)
                        handle.topMargin = params.topMargin + panel.height - dp(22f)
                        resize.layoutParams = handle
                    }
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        val maxX = (width - panel.width).coerceAtLeast(1)
                        val maxY = (height - panel.height).coerceAtLeast(1)
                        update(
                            config.copy(
                                panelX = params.leftMargin.toFloat() / maxX,
                                panelY = params.topMargin.toFloat() / maxY,
                            ),
                            rebuild = false,
                        )
                    }
                    return true
                }
            }
            return true
        }
    }

    /** Redimensiona pela alça do canto, como o `resize` da simulação. */
    private inner class ResizeListener : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startW = 0
        private var startH = 0

        override fun onTouch(view: View, ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startW = panel.width
                    startH = panel.height
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val maxW = width - panel.width.coerceAtLeast(0)
                    val w = (startW + ev.rawX - downX).toInt()
                        .coerceIn(dp(280f), width - dp(4f))
                    val h = (startH + ev.rawY - downY).toInt()
                        .coerceIn(dp(240f), height - dp(4f))
                    val params = panel.layoutParams as LayoutParams
                    params.width = w
                    params.height = h
                    panel.layoutParams = params
                    val handle = resize.layoutParams as LayoutParams
                    handle.leftMargin = params.leftMargin + w - dp(22f)
                    handle.topMargin = params.topMargin + h - dp(22f)
                    resize.layoutParams = handle
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    update(
                        config.copy(
                            panelW = panel.width.toFloat() / width,
                            panelH = panel.height.toFloat() / height,
                        ),
                        rebuild = false,
                    )
                    return true
                }
            }
            return true
        }
    }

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

    private var fpsValue = 0
    private var lastSwaps = -1L
    private var lastSwapAt = 0L

    private fun refreshHud() {
        hud.elements = LenixHudSpec.load(config)
        hud.visibility = if (config.overlay) VISIBLE else GONE
        hud.showElements = config.hud
        if (!config.hud || !config.hudFps) {
            // Sem o widget de FPS não há motivo para tocar no contador de
            // swaps; CPU, RAM e temperatura não existem mais no HUD.
            lastSwaps = -1L
            lastSwapAt = 0L
            hud.setValues(fps = null)
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val swaps = runCatching { GuestNatives.swaps() }.getOrDefault(0L)
        if (lastSwaps >= 0 && now > lastSwapAt) {
            val frames = (swaps - lastSwaps).coerceAtLeast(0L)
            fpsValue = (frames * 1000f / (now - lastSwapAt)).toInt().coerceAtLeast(0)
        }
        lastSwaps = swaps
        lastSwapAt = now
        hud.setValues(fps = fpsValue)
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

    private var batteryPct = -1
    private var batteryPctAt = 0L

    private fun batteryPercent(): Int {
        val now = SystemClock.elapsedRealtime()
        if (batteryPct < 0 || now - batteryPctAt >= 30_000L) {
            batteryPct = runCatching {
                val manager = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
                manager.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            }.getOrDefault(0)
            batteryPctAt = now
        }
        return batteryPct
    }

    // ---- panel -------------------------------------------------------------

    private fun update(new: Lenix.Config, rebuild: Boolean = true) {
        config = new
        LenixTheme.applyTheme(new)
        Lenix.save(context, new)
        applyHudStyle()
        applyCrosshairStyle()
        button.setAccent(accent(), accent2(), panelColor())
        button.visibility = if (new.overlay) VISIBLE else GONE
        panel.background = sheetSkin()
        applyPanelSize()
        applyButtonPosition()
        applyTouchKeys()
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
    private fun titleSp(): Float = if (compactRows) 11.5f else 12.5f
    private fun bodySp(): Float = if (compactRows) 9f else 10f
    private fun rowTop(): Float = if (compactRows) 3f else 5f
    private fun rowBottom(): Float = if (compactRows) 3f else 5f

    // ---- tokens -----------------------------------------------------------
    // Uma paleta só: tudo que o painel desenha sai daqui. Antes cada seção
    // escolhia o próprio cinza e o resultado era uma colagem.
    private val panelBg = LenixUi.panel
    private val cardBg = LenixUi.card
    private val cardLine = LenixUi.cardLine
    private val textMain: Int get() = LenixTheme.textPrimary(config)
    private val textMuted: Int get() = LenixTheme.textMuted(config)

    private fun buildContent() {
        // Reconstruir não pode herdar o scroll da tela anterior.
        panelScroll.scrollTo(0, 0)
        val mod = openMod
        if (mod != null) {
            buildModPage(mod)
            return
        }
        if (tab == 0) {
            buildModGrid()
            return
        }
        if (tab == 1) {
            content.removeAllViews()
            content.addView(editorEntry())
            hudTab()
            return
        }
        // As abas de ajuste são uma página só, como o HUD: cada bloco fica
        // aberto ali mesmo, sem cartão que abre outra tela. A busca filtra os
        // blocos em vez de esconder o conteúdo atrás de um toque.
        val query = searchQuery.trim().lowercase()
        val found = sectionsFor(tab).filter {
            query.isEmpty() || it.first.lowercase().contains(query)
        }
        // Um controle com foco preso faz o `removeAllViews` estourar NPE no
        // próprio Android (unFocus com host nulo). Limpar o foco antes evita
        // o crash ao trocar de aba com o dedo ainda sobre um switch.
        (content.findFocus() as? View)?.clearFocus()
        content.removeAllViews()
        tabSummary(tab)?.let { content.addView(summaryStrip(it)) }
        if (found.isEmpty()) {
            content.addView(TextView(context).apply {
                text = "Nenhum ajuste com esse nome. Limpe a busca."
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4f), dp(16f), 0, 0)
            })
            return
        }
        found.forEach { (title, rows) -> content.addView(block(title, rows)) }
    }

    /** O resumo que abre cada aba de ajuste: o estado atual em uma frase. */
    private fun tabSummary(tab: Int): String? = when (tab) {
        2 -> perfSummary()
        3 -> screenSummary()
        4 -> inputSummary()
        5 -> appearanceSummary()
        else -> null
    }

    /** Categorias da grade, como as abas do menu de mods. */
    private fun modCategories(): List<String> =
        listOf("Todos", "Ativos") + LenixMods.ALL.map { it.group }.distinct()

    /** A grade de funções, com a categoria numa sidebar à esquerda. */
    private fun buildModGrid() {
        content.removeAllViews()
        val chips = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6f))
        }
        modCategories().forEach { name ->
            val on = name == modCategory
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4f), dp(4f), dp(4f))
                isClickable = true
                setOnClickListener {
                    modCategory = name
                    buildContent()
                }
            }
            item.setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            item.background = rounded(
                if (on) accent() else LenixUi.withAlpha(LenixUi.textMain, 10),
                8f,
            )
            item.addView(TextView(context).apply {
                text = name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                setTextColor(if (on) LenixUi.textOnAccent else LenixUi.withAlpha(LenixUi.textMain, 170))
                typeface = Typeface.create(Typeface.DEFAULT, if (on) Typeface.BOLD else Typeface.NORMAL)
                maxLines = 1
            })
            chips.addView(item, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(4f) })
        }
        content.addView(chips)

        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val query = searchQuery.trim().lowercase()
        val mods = LenixMods.ALL.filter { mod ->
            val category = when (modCategory) {
                "Todos" -> true
                "Ativos" -> modEnabled(mod.id)
                else -> mod.group == modCategory
            }
            category && (query.isEmpty() || mod.name.lowercase().contains(query))
        }
        if (mods.isEmpty()) {
            grid.addView(TextView(context).apply {
                text = "Nenhum módulo encontrado."
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4f), dp(16f), 0, 0)
            })
        } else {
            mods.chunked(2).forEach { pair ->
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEachIndexed { index, mod ->
                    row.addView(modCard(mod), LinearLayout.LayoutParams(0, dp(58f), 1f).apply {
                        if (index == 0) rightMargin = dp(6f)
                    })
                }
                if (pair.size == 1) {
                    row.addView(View(context), LinearLayout.LayoutParams(0, dp(1f), 1f))
                }
                grid.addView(row, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6f) })
            }
        }
        content.addView(grid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
    }

    /** Um cartão de função: switch à direita, toque no corpo abre a configuração. */
    /**
     * O estado da função em texto, como o botão "On/Off" do makoclient.
     *
     * Saiu o switch de iOS do cartão: aqui o próprio cartão muda de cor quando
     * está ligado, e a pílula diz o estado sem esconder o toque.
     */
    private fun modStatePill(id: String, on: Boolean, locked: Boolean): TextView = TextView(context).apply {
        text = when {
            locked -> "—"
            on -> "On"
            else -> "Off"
        }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(if (on) LenixUi.textOnAccent else LenixUi.withAlpha(LenixUi.textMain, 190))
        gravity = Gravity.CENTER
        background = rounded(
            if (on) accent() else LenixUi.withAlpha(LenixUi.textMain, 18),
            6f,
        )
        setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
        isEnabled = !locked
        isClickable = true
        setOnClickListener { if (!locked) setMod(id, !on) }
    }

    private fun modCard(mod: LenixMods.Mod): View {
        val on = modEnabled(mod.id)
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(
                if (on) LenixUi.withAlpha(accent(), 38) else LenixUi.withAlpha(LenixUi.textMain, 10),
                8f,
            )
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            isClickable = true
            setOnClickListener {
                if (mod.ready) setMod(mod.id, !on) else {
                    openMod = mod.id
                    buildContent()
                }
            }
        }
        card.addView(LenixGlyphView(context, "mod:${mod.id}").apply {
            ink = if (on) LenixUi.textPrimary else LenixUi.withAlpha(LenixUi.textMain, 160)
            ink2 = accent()
        }, LinearLayout.LayoutParams(dp(22f), dp(22f)))
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), 0, dp(4f), 0)
        }
        texts.addView(TextView(context).apply {
            text = mod.name
            setTextColor(if (mod.ready) textMain else textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(context).apply {
            text = mod.description
            setTextColor(LenixUi.withAlpha(LenixUi.textMain, 130))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(1f), 0, 0)
        })
        card.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(FrameLayout(context).apply {
            isClickable = true
            setOnClickListener {
                openMod = mod.id
                buildContent()
            }
            addView(LenixGlyphView(context, "gear").apply {
                ink = LenixUi.withAlpha(LenixUi.textMain, 150)
            }, FrameLayout.LayoutParams(dp(15f), dp(15f), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { leftMargin = dp(2f) })
        card.layoutParams = LinearLayout.LayoutParams(0, dp(58f), 1f)
        return card
    }

    /** Estado do módulo: HUD e companhia leem a configuração, o resto os prefs. */
    private fun modEnabled(id: String): Boolean = when (id) {
        "hud" -> config.hud
        "fps" -> config.hudFps
        "frame" -> config.hudFrame
        "cpu" -> config.hudCpu
        "ram" -> config.hudRam
        "temp" -> config.hudTemp
        "graph" -> config.hudGraph
        "keys" -> config.keys
        "latency" -> config.latency
        "crosshair" -> config.crosshair
        "thirdfront" -> LenixModRuntime.thirdFrontHeld()
        "theme" -> true
        else -> LenixMods.enabled(context, id)
    }

    /** Liga/desliga; os que têm campo na configuração mudam de verdade o HUD. */
    private fun setMod(id: String, on: Boolean) {
        if (id == "thirdfront") {
            LenixModRuntime.setThirdFrontHeld(on, "panel")
            refreshHud()
            touchKeys.syncState()
            return
        }
        val mapped = when (id) {
            "hud" -> config.copy(hud = on)
            "fps" -> config.copy(hudFps = on)
            "frame" -> config.copy(hudFrame = on)
            "cpu" -> config.copy(hudCpu = on)
            "ram" -> config.copy(hudRam = on)
            "temp" -> config.copy(hudTemp = on)
            "graph" -> config.copy(hudGraph = on)
            "keys" -> {
                // O interruptor do módulo é o "Visível" do elemento no layout.
                val list = LenixHudSpec.load(config)
                list.firstOrNull { it.id == "keystrokes" }?.visible = on
                config.copy(keys = on, hudLayout = LenixHudSpec.format(list))
            }
            "latency" -> config.copy(latency = on)
            "crosshair" -> config.copy(crosshair = on)
            else -> null
        }
        if (mapped != null) {
            update(mapped)
        } else {
            LenixMods.setEnabled(context, id, on)
            restartModTicker()
            refreshHud()
            touchKeys.syncState()
            // O painel pode estar fechado quando a troca vem de um atalho ou de
            // um botão de toque: reconstruir a lista escondida seria trabalho
            // jogado fora a cada aperto de tecla.
            if (isPanelOpen) {
                buildContent()
            }
        }
    }

    /** Tela de configuração de uma função, com o interruptor no topo. */
    /** Linha de voltar das subpáginas: chevron e o nome do lugar de onde veio. */
    private fun backRow(label: String, tap: () -> Unit): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { tap() }
            setPadding(dp(2f), dp(2f), dp(2f), dp(8f))
            addView(LenixGlyphView(context, "chevron").apply {
                ink = LenixUi.textMuted
            }, LinearLayout.LayoutParams(dp(13f), dp(13f)))
            addView(TextView(context).apply {
                text = label
                setTextColor(LenixUi.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setPadding(dp(4f), 0, 0, 0)
            })
        }

    /**
     * Ajustes que valem para qualquer widget do HUD.
     *
     * Todos escrevem nos mesmos campos que o desenho do HUD lê, então mexer
     * aqui muda o widget na hora -- é a mesma configuração da aba HUD.
     */
    private fun hudLookRows(): List<View> = listOf(
        colorRow("Cor dos números", HUD_COLORS, config.hudColor) {
            update(config.copy(hudColor = it))
        },
        switchRow("Fundo", "Uma caixa atrás dos números", config.hudBackground) {
            update(config.copy(hudBackground = it))
        },
        switchRow("Linha única", "Tudo numa linha só", config.hudCompact) {
            update(config.copy(hudCompact = it))
        },
        sliderRow("Tamanho", 70, 180, (config.hudScale * 100).roundToInt(), "%") {
            update(config.copy(hudScale = it / 100f), rebuild = false)
        },
        sliderRow("Opacidade", 10, 100, (config.hudOpacity * 100).roundToInt(), "%") {
            update(config.copy(hudOpacity = it / 100f), rebuild = false)
        },
        choiceRow("Canto", arrayOf("↖", "↗", "↙", "↘"), config.hudCorner) {
            update(config.copy(hudCorner = it))
        },
    )

    /** As linhas reais de cada função. Função sem ajuste próprio devolve vazio. */
    private fun modSettings(id: String): List<Pair<String, List<View>>> = when (id) {
        "hud" -> listOf(
            "Widgets" to listOf(
                switchRow("FPS", "Quadros por segundo", config.hudFps) {
                    update(config.copy(hudFps = it))
                },
                switchRow("Tempo de quadro", "Milissegundos por quadro", config.hudFrame) {
                    update(config.copy(hudFrame = it))
                },
                switchRow("CPU do processo", "Tempo de CPU do jogo", config.hudCpu) {
                    update(config.copy(hudCpu = it))
                },
                switchRow("Memória", "Memória residente", config.hudRam) {
                    update(config.copy(hudRam = it))
                },
                switchRow("Bateria", "Carga restante", config.hudBattery) {
                    update(config.copy(hudBattery = it))
                },
                switchRow("Temperatura", "Temperatura da bateria", config.hudTemp) {
                    update(config.copy(hudTemp = it))
                },
                switchRow("Resolução e taxa", "Painel e Hz", config.hudInfo) {
                    update(config.copy(hudInfo = it))
                },
                switchRow("Gráfico de frame time", "Histórico dos últimos quadros", config.hudGraph) {
                    update(config.copy(hudGraph = it))
                },
            ),
            "Leitura" to hudLookRows(),
        )

        "fps", "frame", "cpu", "ram", "temp", "graph" -> listOf("Widget" to hudLookRows())

        "keys" -> listOf(
            "Teclas na tela" to listOf(
                switchRow("Espaço", "Mostra a tecla de espaço na fileira de baixo", config.keysSpace) {
                    update(config.copy(keysSpace = it))
                },
                switchRow("Sem rótulos", "Só as caixas, sem W A S D", config.keysUnmarked) {
                    update(config.copy(keysUnmarked = it))
                },
                sliderRow("Tamanho", 40, 250, (config.keysScale * 100).roundToInt(), "%") {
                    update(config.copy(keysScale = it / 100f), rebuild = false)
                },
                sliderRow("Opacidade", 10, 100, (config.keysOpacity * 100).roundToInt(), "%") {
                    update(config.copy(keysOpacity = it / 100f), rebuild = false)
                },
                sliderRow("Vão", 0, 12, config.keysGap.roundToInt(), " px") {
                    update(config.copy(keysGap = it.toFloat()), rebuild = false)
                },
                sliderRow("Cantos", 0, 14, config.keysRadius.roundToInt(), " px") {
                    update(config.copy(keysRadius = it.toFloat()), rebuild = false)
                },
                colorRow("Tecla solta", HUD_COLORS, config.keysIdle) {
                    update(config.copy(keysIdle = it))
                },
                colorRow("Tecla ativa", HUD_COLORS, config.keysActive) {
                    update(config.copy(keysActive = it))
                },
            ),
        )

        "crosshair" -> listOf(
            "Mira" to listOf(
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
            ),
        )

        "theme" -> listOf(
            "Tema" to listOf(themeRow(), accentRow()),
        )

        "armour" -> listOf(
            "Leitura" to listOf(
                switchRow(
                    "Contar poções",
                    "Mostra ao lado da armadura quantos efeitos estão ativos",
                    LenixMods.bool(context, "armour.effects", true),
                ) { on ->
                    LenixMods.setBool(context, "armour.effects", on)
                    refreshHud()
                },
            ),
        )

        "cooldown" -> listOf(
            "Ajustes" to listOf(
                sliderRow(
                    "Duração", 200, 1500,
                    LenixMods.int(context, "cooldown.ms", 600), " ms",
                ) { value ->
                    LenixMods.setInt(context, "cooldown.ms", value)
                    refreshHud()
                },
                switchRow(
                    "Barra",
                    "Mostra uma barra em vez do número",
                    LenixMods.bool(context, "cooldown.bar", false),
                ) { on ->
                    LenixMods.setBool(context, "cooldown.bar", on)
                    refreshHud()
                },
            ),
        )

        "combo" -> listOf(
            "Contador" to listOf(
                sliderRow(
                    "Janela", 1000, 5000,
                    LenixMods.int(context, "combo.window", 2000), " ms",
                ) { value ->
                    LenixMods.setInt(context, "combo.window", value)
                },
                switchRow(
                    "Mostrar máximo",
                    "Guarda o maior combo da sessão ao lado do atual",
                    LenixMods.bool(context, "combo.max", true),
                ) { on ->
                    LenixMods.setBool(context, "combo.max", on)
                    refreshHud()
                },
            ),
        )

        "hitbox" -> listOf(
            "Mira" to listOf(
                sliderRow(
                    "Tamanho", 24, 160,
                    LenixMods.int(context, "hitbox.size", 58), " dp",
                ) { value ->
                    LenixMods.setInt(context, "hitbox.size", value)
                    refreshHud()
                },
            ),
        )

        "sprint" -> listOf(
            "Movimento" to listOf(
                switchRow(
                    "Aplicar no jogo",
                    "Mantém o sprint ligado enquanto o mod estiver ativo",
                    LenixMods.bool(context, "sprint.apply", true),
                ) { on -> LenixMods.setBool(context, "sprint.apply", on) },
            ),
        )

        "sneak" -> listOf(
            "Movimento" to listOf(
                switchRow(
                    "Aplicar no jogo",
                    "Mantém o agachamento ligado enquanto o mod estiver ativo",
                    LenixMods.bool(context, "sneak.apply", true),
                ) { on -> LenixMods.setBool(context, "sneak.apply", on) },
            ),
        )

        "zoom" -> listOf(
            "Câmera" to listOf(
                sliderRow(
                    "Zoom", 20, 90,
                    LenixMods.int(context, "zoom.percent", 50), "%",
                ) { value ->
                    LenixMods.setInt(context, "zoom.percent", value)
                },
            ),
        )

        "freelook" -> listOf(
            "Câmera" to listOf(
                sliderRow(
                    "Sensibilidade", 5, 60,
                    LenixMods.int(context, "freelook.sensitivity", 18), "%",
                ) { value ->
                    LenixMods.setInt(context, "freelook.sensitivity", value)
                },
                switchRow(
                    "Segurar para olhar",
                    "O botão na tela gira a câmera só enquanto o dedo está nele",
                    LenixMods.bool(context, "freelook.hold", true),
                ) { on ->
                    LenixMods.setBool(context, "freelook.hold", on)
                    applyTouchKeys()
                },
                subtitle("Segure o botão e arraste para girar a câmera; soltar " +
                    "devolve a rotação exata de antes. Para a câmera em volta do " +
                    "corpo, ligue a terceira pessoa em Configurações > Vídeo do " +
                    "próprio jogo."),
            ),
        )

        else -> emptyList()
    }

    /** A subtela de uma função: cabeçalho com ícone e switch, depois os ajustes. */
    private fun buildModPage(id: String) {
        val mod = LenixMods.ALL.firstOrNull { it.id == id } ?: return
        content.removeAllViews()
        content.addView(backRow("Mods") {
            openMod = null
            buildContent()
        })

        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(0f), dp(2f), dp(0f), dp(10f))
        }
        head.addView(LenixGlyphView(context, "mod:$id").apply {
            ink = accent()
            ink2 = accent()
        }, LinearLayout.LayoutParams(dp(26f), dp(26f)))
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9f), 0, dp(6f), 0)
        }
        texts.addView(TextView(context).apply {
            text = mod.name
            setTextColor(textMain)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        texts.addView(TextView(context).apply {
            text = mod.description
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            maxLines = 2
            setPadding(0, dp(1f), 0, 0)
        })
        head.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(TextView(context).apply {
            val on = modEnabled(id)
            text = if (on) "Ativo" else "Inativo"
            setTextColor(if (on) LenixUi.textOnAccent else LenixUi.withAlpha(LenixUi.textMain, 190))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = rounded(if (on) accent() else LenixUi.withAlpha(LenixUi.textMain, 18), 6f)
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            isClickable = true
            isEnabled = mod.ready
            setOnClickListener { setMod(id, !on) }
        })
        content.addView(head, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(2f) })
        content.addView(View(context).apply {
            setBackgroundColor(LenixUi.withAlpha(LenixUi.textMain, 20))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply {
            bottomMargin = dp(12f)
        })

        val settings = modSettings(id)
        settings.forEach { (title, rows) -> content.addView(group(title, rows)) }
        if (mod.ready) {
            content.addView(group("Atalhos", listOf(
                bindRow(id),
                switchRow(
                    "Botão na tela",
                    "Um círculo sobre o jogo alterna o mod; arraste para mover",
                    LenixBinds.button(context, id),
                ) { on ->
                    LenixBinds.setButton(context, id, on)
                    applyTouchKeys()
                },
            )))
        }
        if (settings.isEmpty()) {
            content.addView(group("Sobre", listOf(subtitle(
                if (mod.ready) {
                    "Esta função liga e desliga pelo interruptor acima. Sem ajustes próprios por enquanto."
                } else {
                    "Esta função espera um endereço no mapa de símbolos da 1.2.8: o interruptor fica travado."
                },
            ))))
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
            1 -> hudTab()
            2 -> performanceTab()
            3 -> screenTab()
            4 -> inputTab()
            5 -> appearanceTab()
            else -> aboutTab()
        }
        collectingSections = null
        content.removeAllViews()
        return collected
    }

    /**
     * Um bloco da página: título curto e o conteúdo dentro de um cartão.
     *
     * As abas de ajuste são uma página só, como o HUD: o bloco é a unidade de
     * leitura, não uma porta para outra tela. O cartão separa os assuntos sem
     * gastar a altura de um cabeçalho grande.
     */
    private fun block(title: String, rows: List<View>): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(
                LenixUi.withAlpha(LenixUi.textMain, 7),
                12f,
                1f,
                LenixUi.withAlpha(LenixUi.textMain, 16),
            )
            setPadding(dp(10f), dp(8f), dp(10f), dp(9f))
        }
        card.addView(TextView(context).apply {
            text = title.uppercase()
            setTextColor(LenixUi.withAlpha(accent(), 235))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            letterSpacing = 0.16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2f), 0, 0, dp(4f))
        })
        rows.forEach { row ->
            card.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        card.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8f) }
        return card
    }

    /** A linha de resumo no topo da aba: o estado atual em uma frase. */
    private fun summaryStrip(text: String): View = TextView(context).apply {
        this.text = text
        setTextColor(LenixUi.withAlpha(LenixUi.textMain, 225))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
        background = rounded(LenixUi.withAlpha(accent(), 26), 9f)
        setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8f) }
    }

    /** Um interruptor compacto: o cartão inteiro é o alvo do toque. */
    private class Tile(val title: String, val on: Boolean, val onChange: (Boolean) -> Unit)

    /**
     * Interruptores em duas colunas.
     *
     * Uma linha por interruptor gastava a largura toda do painel para dizer
     * "ligado" e uma descrição que ninguém lê duas vezes. Em pares, o mesmo
     * assunto cabe na metade da altura e o estado fica visível na cor.
     */
    private fun tileGrid(tiles: List<Tile>): View {
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        tiles.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { index, tile ->
                row.addView(tileView(tile), LinearLayout.LayoutParams(0, dp(42f), 1f).apply {
                    if (index == 0) rightMargin = dp(6f)
                })
            }
            if (pair.size == 1) {
                row.addView(View(context), LinearLayout.LayoutParams(0, dp(1f), 1f))
            }
            column.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6f) })
        }
        return column
    }

    private fun tileView(tile: Tile): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(
            if (tile.on) LenixUi.withAlpha(accent(), 40) else LenixUi.withAlpha(LenixUi.textMain, 8),
            10f,
            1f,
            if (tile.on) LenixUi.withAlpha(accent(), 190) else LenixUi.withAlpha(LenixUi.textMain, 16),
        )
        setPadding(dp(10f), 0, dp(8f), 0)
        isClickable = true
        setOnClickListener { tile.onChange(!tile.on) }
        addView(TextView(context).apply {
            text = tile.title
            setTextColor(if (tile.on) textMain else LenixUi.withAlpha(LenixUi.textMain, 200))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.DEFAULT, if (tile.on) Typeface.BOLD else Typeface.NORMAL)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(context).apply {
            text = if (tile.on) "ON" else "OFF"
            setTextColor(if (tile.on) LenixUi.textOnAccent else LenixUi.withAlpha(LenixUi.textMain, 140))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f)
            letterSpacing = 0.08f
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(
                if (tile.on) accent() else LenixUi.withAlpha(LenixUi.textMain, 14),
                6f,
            )
            setPadding(dp(6f), dp(3f), dp(6f), dp(3f))
        })
    }

    /** Remonta o topo (marca + busca) e a rail, que é a navegação. */
    private fun refreshChrome() {
        railView.removeAllViews()
        val icons = arrayOf("grid", "hud", "gauge", "sliders", "keyboard", "palette", "info")
        TABS.forEachIndexed { index, name ->
            val item = railItem(icons[index], shortTab(name), index == tab) {
                if (tab != index) {
                    tab = index
                    // Trocar de aba fecha a página de um mod: senão o conteúdo
                    // antigo continuava na tela com a aba nova acesa.
                    openMod = null
                    refreshChrome()
                    buildContent()
                }
            }
            railView.addView(item, item.layoutParams)
        }
    }

    /**
     * Faixa fina no topo: só o arrasto e o fechar.
     *
     * O cabeçalho alto com marca saiu: numa janela de celular ele custava 48 dp
     * de conteúdo e repetia o que o botão já diz. Ficou o essencial.
     */
    private fun topStrip(): View {
        val strip = FrameLayout(context).apply {
            setPadding(dp(8f), dp(2f), dp(6f), 0)
        }
        val drag = View(context).apply { isClickable = true }
        strip.addView(drag, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(16f),
        ))
        drag.setOnTouchListener(WindowDrag())
        strip.addView(searchBox(), FrameLayout.LayoutParams(
            dp(112f),
            dp(26f),
            Gravity.END or Gravity.TOP,
        ).apply { rightMargin = dp(30f) })
        strip.addView(glyphButton("close") { setPanel(false) }, FrameLayout.LayoutParams(
            dp(26f),
            dp(26f),
            Gravity.END or Gravity.TOP,
        ))
        strip.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(26f),
        )
        return strip
    }

    /** Cabeçalho arrastável, como a barra da janela da simulação. */
    private fun headerView(): View {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(6f), dp(6f), dp(6f))
            background = headerSkin()
        }
        header.addView(LenixGlyphView(context, "logo").apply {
            ink = accent()
            ink2 = accent2()
        }, LinearLayout.LayoutParams(dp(24f), dp(24f)))
        val brand = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), 0, 0, 0)
        }
        brand.addView(TextView(context).apply {
            text = "LENIX"
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.10f
            setTextColor(textMain)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        brand.addView(TextView(context).apply {
            text = " CLIENT"
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.10f
            setTextColor(accent2())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        header.addView(brand, LinearLayout.LayoutParams(0, dp(38f), 1f))
        header.addView(glyphButton("minus") { setPanel(false) }, LinearLayout.LayoutParams(dp(28f), dp(28f)))
        header.addView(glyphButton("close") { setPanel(false) }, LinearLayout.LayoutParams(dp(28f), dp(28f)).apply {
            leftMargin = dp(5f)
        })
        header.setOnTouchListener(WindowDrag())
        return header
    }

    /** Botão do cabeçalho com ícone desenhado (sem depender de fonte). */
    private fun glyphButton(kind: String, tap: () -> Unit): FrameLayout =
        FrameLayout(context).apply {
            isClickable = true
            setOnClickListener { tap() }
            addView(LenixGlyphView(context, kind).apply {
                ink = LenixUi.withAlpha(LenixUi.textMain, 190)
                ink2 = accent2()
            }, FrameLayout.LayoutParams(dp(15f), dp(15f), Gravity.CENTER))
        }

    /** Botão quadrado do cabeçalho. */
    private fun iconButton(label: String, size: Int, tap: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = rounded(LenixUi.fillGhost, 9f, 1f, LenixUi.cardLine)
            isClickable = true
            setOnClickListener { tap() }
            layoutParams = LinearLayout.LayoutParams(size, size)
        }

    /** Gradiente de accent no topo, como o `.wh` da simulação. */
    private fun headerSkin(): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(LenixUi.withAlpha(accent(), 70), LenixUi.withAlpha(panelColor(), 0)),
        ).apply {
            cornerRadius = dp(LenixTheme.radius(config)).toFloat()
        }

    /** Busca permanente, como o campo da simulação. */
    /** Lupa e campo num bloco só: ocupa o canto direito da faixa fina. */
    private fun searchBox(): View {
        val box = FrameLayout(context).apply {
            background = rounded(LenixUi.withAlpha(LenixUi.textMain, 12), 8f)
        }
        box.addView(LenixGlyphView(context, "search").apply {
            ink = LenixUi.withAlpha(LenixUi.textMain, 150)
        }, FrameLayout.LayoutParams(dp(13f), dp(13f), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(8f)
        })
        val field = searchBar()
        field.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        field.setPadding(dp(26f), 0, dp(6f), 0)
        field.gravity = Gravity.CENTER_VERTICAL
        field.includeFontPadding = false
        box.addView(field, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        return box
    }

    private fun searchBar(): EditText {
        val field = EditText(context).apply {
            hint = "Buscar"
            setSingleLine(true)
            setText(searchQuery)
            setSelection(text.length)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(textMain)
            setHintTextColor(LenixUi.withAlpha(textMain, 130))
            setPadding(0, 0, 0, 0)
            // O toque já foca o campo; o pedido explícito cobre os aparelhos
            // que não abrem o IME sozinhos dentro de um popup.
            setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) {
                    view.postDelayed({
                        runCatching {
                            context.getSystemService(InputMethodManager::class.java)
                                ?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }, 60L)
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val text = s?.toString().orEmpty()
                    if (text != searchQuery) {
                        searchQuery = text
                        buildContent()
                    }
                }
            })
        }
        return field
    }

    /** Uma aba da lateral: ícone e rótulo na mesma linha, estado ativo em accent. */
    private fun railItem(kind: String, label: String, active: Boolean, tap: () -> Unit): View {
        val icon = LenixGlyphView(context, kind).apply {
            ink = if (active) LenixUi.textPrimary else LenixUi.withAlpha(LenixUi.textMain, 150)
            ink2 = accent2()
        }
        val holder = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9f), 0, dp(6f), 0)
            if (active) background = rounded(LenixUi.withAlpha(accent(), 30), 7f)
            isClickable = true
            setOnClickListener { tap() }
            addView(icon, LinearLayout.LayoutParams(dp(15f), dp(15f)))
            addView(TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                letterSpacing = 0.02f
                setTextColor(if (active) LenixUi.textPrimary else LenixUi.withAlpha(LenixUi.textMain, 165))
                maxLines = 1
                setPadding(dp(7f), 0, 0, 0)
            })
        }
        holder.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(36f),
        )
        return holder
    }

/** Gradiente da categoria ativa (`.rt.on`), com aro de accent. */
    private fun railSkin(): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
            intArrayOf(LenixUi.withAlpha(accent(), 130), LenixUi.withAlpha(accent(), 38)),
        ).apply {
            cornerRadius = dp(12f).toFloat()
            setStroke(dp(1f), accent())
        }

    /**
     * Um bloco do painel: título de seção e um cartão com as linhas dentro.
     *
     * Os assuntos ficam separados por cartão em vez de uma lista contínua: a
     * leitura vira "onde está o assunto" e não "quantas linhas até achar".
     */
    private fun group(title: String, rows: List<View>): View {
        collectingSections?.let { collector ->
            collector.add(title to rows)
            return View(context)
        }
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(sectionLabel(title))
        rows.forEachIndexed { index, row ->
            if (index > 0) {
                column.addView(View(context).apply {
                    setBackgroundColor(LenixUi.withAlpha(LenixUi.textMain, 18))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)))
            }
            column.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        column.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(14f) }
        return column
    }

    private fun hudTab() {
        content.addView(group("HUD", listOf(
            switchRow("HUD ligado", "Keystrokes sobre o jogo", config.hud) {
                update(config.copy(hud = it))
            },
            switchRow("Keystroke", "W A S D, Shift e Espaço", config.keys) { on ->
                val list = LenixHudSpec.load(config)
                list.firstOrNull { it.id == "keystrokes" }?.visible = on
                update(config.copy(keys = on, hudLayout = LenixHudSpec.format(list)))
            },
        )))

        content.addView(group("Leitura", listOf(
            choiceRow("Fonte", arrayOf("Mono", "Sans", "Serif", "Condensada", "Arredondada"), config.hudFont) {
                update(config.copy(hudFont = it))
            },
            colorRow("Cor dos números", HUD_COLORS, config.hudColor) {
                update(config.copy(hudColor = it))
            },
            switchRow("Fundo", "Caixa atrás dos números", config.hudBackground) {
                update(config.copy(hudBackground = it))
            },
            switchRow("Linha única", "Tudo em uma linha só", config.hudCompact) {
                update(config.copy(hudCompact = it))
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

    /** A porta do editor: uma linha grande no topo da aba HUD. */
    private fun editorEntry(): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(LenixUi.withAlpha(accent(), 34), 10f)
        setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        isClickable = true
        setOnClickListener { openHudEditor() }
        addView(LenixGlyphView(context, "sliders").apply { ink = LenixUi.textPrimary }, LinearLayout.LayoutParams(dp(20f), dp(20f)))
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10f), 0, 0, 0) }
        texts.addView(TextView(context).apply {
            text = "Editor do HUD"
            setTextColor(textMain)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        texts.addView(TextView(context).apply {
            text = "Mover, redimensionar e estilizar cada componente"
            setTextColor(LenixUi.withAlpha(LenixUi.textMain, 170))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setPadding(0, dp(1f), 0, 0)
        })
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(LenixGlyphView(context, "chevron").apply { ink = LenixUi.withAlpha(LenixUi.textMain, 160) },
            LinearLayout.LayoutParams(dp(14f), dp(14f)))
    }.also { it.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14f) } }

    private var editorRoot: FrameLayout? = null
    private var editorPreview: LenixHudView? = null
    private var editorPanel: LinearLayout? = null
    private var editorSheet: ScrollView? = null
    private var editorSheetLp: FrameLayout.LayoutParams? = null
    private var editorSelected: String? = null
    private var editorPanelFor: String? = null
    private val editorSaveHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val editorSaveRunnable = Runnable {
        update(config.copy(hudLayout = LenixHudSpec.format(hud.elements)), rebuild = false)
    }

    /** Abre o editor em tela cheia, com o HUD ao vivo sobre o jogo. */
    private fun openHudEditor() {
        if (editorRoot != null) {
            return
        }
        if (isPanelOpen) {
            setPanel(false)
        }
        // Sem foco o popup não recebe toque: o editor abria e a tela ficava morta.
        runCatching {
            popup.isFocusable = true
            popup.update()
        }
        val root = FrameLayout(context).apply {
            setBackgroundColor(LenixUi.withAlpha(LenixUi.hudBackdrop, 80))
            isClickable = true
            setOnClickListener {
                editorSelected = null
                editorPreview?.selected = null
                rebuildEditorPanel()
            }
        }
        val preview = LenixHudView(context).apply {
            elements = LenixHudSpec.load(config)
            editMode = true
            color = hudColor()
            accent = this@LenixOverlay.accent()
            accent2 = this@LenixOverlay.accent2()
            showBackground = true
            opacity = 1f
            scale = config.hudScale.coerceIn(0.9f, 1.5f)
            compact = config.hudCompact
            fontMode = config.hudFont
            keysScale = config.keysScale
            keysActive = config.keysActive
            keysIdle = config.keysIdle
            keysOpacity = config.keysOpacity
            setValues(
                fps = 144,
                frameMs = 6.9f,
                extras = listOf("CPU 3.2 MS", "RAM 412 MB", "BAT 87%", "TEMP 38 C"),
                health = 20f,
                armor = 8,
            )
            repeat(40) { index -> pushFrame(6f + (index % 7)) }
            onMoved = { list ->
                saveEditorLayout(list)
                rebuildEditorPanel()
            }
            onPick = { id ->
                editorSelected = id
                selected = id
                rebuildEditorPanel()
            }
        }
        root.addView(preview, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        val bar = FrameLayout(context).apply {
            background = rounded(LenixUi.withAlpha(LenixUi.textMain, 16), 10f)
            setPadding(dp(12f), 0, dp(6f), 0)
        }
        bar.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { closeHudEditor() }
            addView(LenixGlyphView(context, "chevron").apply { ink = LenixUi.textPrimary },
                LinearLayout.LayoutParams(dp(14f), dp(14f)))
            addView(TextView(context).apply {
                text = "Editor do HUD"
                setTextColor(textMain)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(6f), 0, 0, 0)
            })
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.START or Gravity.CENTER_VERTICAL,
        ))
        bar.addView(TextView(context).apply {
            text = "Concluir"
            setTextColor(LenixUi.textOnAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = rounded(accent(), 8f)
            setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
            isClickable = true
            setOnClickListener { closeHudEditor() }
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL,
        ))
        root.addView(bar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(38f),
            Gravity.BOTTOM,
        ).apply {
            leftMargin = dp(10f)
            rightMargin = dp(10f)
            bottomMargin = dp(10f)
        })

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(14f))
        }
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            background = rounded(LenixUi.panelDeep, 14f, 1f, LenixUi.cardLine)
            elevation = dp(14f).toFloat()
            addView(panel, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            visibility = GONE
        }
        // Widget flutuante: alto e estreito, encostado à direita, sobre o editor.
        val metrics = resources.displayMetrics
        val sheetHeight = (metrics.heightPixels * 0.74f).toInt()
        val sheetWidth = minOf(dp(330f), (metrics.widthPixels * 0.46f).toInt())
        val sheetLp = FrameLayout.LayoutParams(
            sheetWidth,
            sheetHeight,
            Gravity.TOP or Gravity.START,
        ).apply {
            leftMargin = dp(10f)
            topMargin = dp(10f)
        }
        editorSheetLp = sheetLp
        root.addView(scroll, sheetLp)

        // Layout herdado do espaçamento antigo vem sobreposto: reempilha na abertura.
        val stacked = preview.elements.filter { it.visible }.sortedBy { it.y }
            .zipWithNext().any { (a, b) -> b.y - a.y < 0.045f }
        if (stacked) {
            var y = 0.03f
            preview.elements.forEach { element ->
                element.x = 0.02f
                element.y = y
                y += stepFor(element.id)
            }
            saveEditorLayout(preview.elements)
        }
        editorRoot = root
        editorPreview = preview
        editorPanel = panel
        editorSheet = scroll
        editorSelected = null
        preview.selected = null
        // Abaixo dos botões: no editor eles continuam por cima, para serem
        // arrastados com o dedo em vez de o véu do editor engolir o toque.
        addView(
            root,
            indexOfChild(touchKeys).coerceAtLeast(0),
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        applyTouchKeys()
        rebuildEditorPanel()
    }

    private fun closeHudEditor() {
        val root = editorRoot ?: return
        editorSaveHandler.removeCallbacks(editorSaveRunnable)
        runCatching { editorSaveRunnable.run() }
        (root.parent as? ViewGroup)?.removeView(root)
        editorRoot = null
        editorPreview = null
        editorPanel = null
        editorSheet = null
        editorSheetLp = null
        editorSelected = null
        editorPanelFor = null
        runCatching {
            popup.isFocusable = false
            popup.update()
        }
        applyHudStyle()
        applyTouchKeys()
        hud.selected = null
        invalidate()
    }

    /**
     * Atualiza o HUD na hora e só grava as preferências quando o dedo para.
     * Gravar a cada pixel era o que travava os sliders.
     */
    private fun saveEditorLayout(elements: List<HudElement>) {
        hud.elements = elements
        hud.invalidate()
        editorSaveHandler.removeCallbacks(editorSaveRunnable)
        editorSaveHandler.postDelayed(editorSaveRunnable, 200L)
    }

    /** Encosta o widget no lado da tela oposto ao componente selecionado. */
    private fun placeEditorSheet() {
        val preview = editorPreview ?: return
        val lp = editorSheetLp ?: return
        val id = editorSelected ?: return
        val hostW = resources.displayMetrics.widthPixels
        val hostH = resources.displayMetrics.heightPixels
        val margin = dp(10f)
        val box = preview.elementBounds(id)
        val placeRight = (box?.centerX() ?: 0f) < hostW / 2f
        lp.leftMargin = if (placeRight) hostW - lp.width - margin else margin
        // Nunca por cima da barra do editor: "Concluir" precisa continuar acessível.
        val barGuard = dp(58f)
        lp.topMargin = ((box?.centerY() ?: (hostH / 2f)) - lp.height / 2f).toInt()
            .coerceIn(margin, maxOf(margin, hostH - lp.height - barGuard))
        editorSheet?.layoutParams = lp
    }

    /** A coluna da direita: lista dos componentes e os ajustes do selecionado. */
    private fun rebuildEditorPanel() {
        val panel = editorPanel ?: return
        val preview = editorPreview ?: return
        // Trocar uma opção do mesmo componente não pode jogar a folha para o topo.
        val keepScroll = if (editorPanelFor == editorSelected) editorSheet?.scrollY ?: 0 else 0
        panel.removeAllViews()
        val selected = preview.elements.firstOrNull { it.id == editorSelected }
        if (selected == null) {
            editorPanelFor = null
            editorSheet?.visibility = GONE
            return
        }
        editorSheet?.visibility = VISIBLE
        if (editorPanelFor != selected.id) {
            editorPanelFor = selected.id
            val sheet = editorSheet
            sheet?.post {
                sheet.scrollTo(0, 0)
                placeEditorSheet()
            }
        }
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4f))
        }
        head.addView(TextView(context).apply {
            text = LenixHudSpec.label(selected.id).uppercase()
            setTextColor(accent())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            letterSpacing = 0.12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        listOf("Organizar" to 1, "Padrão" to 2).forEach { (label, action) ->
            head.addView(TextView(context).apply {
                text = label
                setTextColor(LenixUi.withAlpha(LenixUi.textMain, 210))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                background = rounded(LenixUi.withAlpha(LenixUi.textMain, 14), 6f)
                setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
                isClickable = true
                setOnClickListener {
                    if (action == 1) organizeElements(preview) else resetElements(preview)
                }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(5f) })
        }
        head.addView(FrameLayout(context).apply {
            isClickable = true
            setOnClickListener {
                editorSelected = null
                preview.selected = null
                rebuildEditorPanel()
            }
            addView(LenixGlyphView(context, "close").apply {
                ink = LenixUi.withAlpha(LenixUi.textMain, 190)
            }, FrameLayout.LayoutParams(dp(12f), dp(12f), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(24f), dp(24f)))
        head.setOnTouchListener(object : View.OnTouchListener {
            private var grabDx = 0f
            private var grabDy = 0f

            override fun onTouch(view: View, event: MotionEvent): Boolean {
                val lp = editorSheetLp ?: return false
                val hostW = resources.displayMetrics.widthPixels
                val hostH = resources.displayMetrics.heightPixels
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        grabDx = event.rawX - lp.leftMargin
                        grabDy = event.rawY - lp.topMargin
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        lp.leftMargin = (event.rawX - grabDx).toInt()
                            .coerceIn(0, maxOf(0, hostW - lp.width))
                        lp.topMargin = (event.rawY - grabDy).toInt()
                            .coerceIn(0, maxOf(0, hostH - lp.height))
                        editorSheet?.layoutParams = lp
                        return true
                    }

                    else -> return true
                }
            }
        })
        panel.addView(head)
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, dp(8f))
        }
        val chips = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        preview.elements.forEach { element ->
            val on = element.id == editorSelected
            chips.addView(TextView(context).apply {
                text = LenixHudSpec.label(element.id)
                setTextColor(
                    if (on) LenixUi.textOnAccent
                    else LenixUi.withAlpha(LenixUi.textMain, if (element.visible) 215 else 110),
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                background = rounded(
                    if (on) accent() else LenixUi.withAlpha(LenixUi.textMain, 10),
                    7f,
                )
                setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
                isClickable = true
                setOnClickListener {
                    editorSelected = element.id
                    preview.selected = element.id
                    rebuildEditorPanel()
                }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(5f) })
        }
        chipScroll.addView(chips)
        panel.addView(chipScroll)
        val element = preview.elements.firstOrNull { it.id == editorSelected } ?: return

        panel.addView(View(context).apply {
            setBackgroundColor(LenixUi.withAlpha(LenixUi.textMain, 18))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply {
            topMargin = dp(8f)
            bottomMargin = dp(10f)
        })
        panel.addView(View(context).apply {
            setBackgroundColor(LenixUi.withAlpha(LenixUi.textMain, 16))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply {
            topMargin = dp(8f)
            bottomMargin = dp(10f)
        })
        panel.addView(editorSlider("Escala", 40, 400, (element.scale * 100).roundToInt(), "%") { value ->
            element.scale = value / 100f
            saveEditorLayout(preview.elements)
            preview.invalidate()
        })
        panel.addView(editorSlider("Opacidade", 20, 100, (element.opacity * 100).roundToInt(), "%") { value ->
            element.opacity = value / 100f
            saveEditorLayout(preview.elements)
            preview.invalidate()
        })
        panel.addView(editorSlider("Brilho", 30, 100, (element.brightness * 100).roundToInt(), "%") { value ->
            element.brightness = value / 100f
            saveEditorLayout(preview.elements)
            preview.invalidate()
        })

        // Ajustes que só existem naquele componente -- o que o Glide dava a cada mod.
        when (element.id) {
            "fps" -> optionRow(
                panel, "FORMATO", arrayOf("144 FPS", "FPS 144", "144", "FPS: 144"), element.variant,
            ) { index ->
                element.variant = index
                saveEditorLayout(preview.elements)
                preview.invalidate()
                rebuildEditorPanel()
            }

            "frame" -> {
                optionRow(panel, "FORMATO", arrayOf("6.9 MS", "6.9 ms", "6.9"), element.variant) { index ->
                    element.variant = index
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                    rebuildEditorPanel()
                }
                panel.addView(editorSlider("Casas decimais", 0, 2, element.detail.coerceIn(0, 2), "") { value ->
                    element.detail = value
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                })
            }

            "vida" -> optionRow(
                panel, "FORMATO", arrayOf("HP 20", "20", "20 / 20"), element.variant,
            ) { index ->
                element.variant = index
                saveEditorLayout(preview.elements)
                preview.invalidate()
                rebuildEditorPanel()
            }

            "armadura" -> optionRow(
                panel, "FORMATO", arrayOf("ARM 8", "8", "8 / 20"), element.variant,
            ) { index ->
                element.variant = index
                saveEditorLayout(preview.elements)
                preview.invalidate()
                rebuildEditorPanel()
            }

            "extras" -> optionRow(
                panel, "MODO", arrayOf("Coluna", "Linha única"), element.variant,
            ) { index ->
                element.variant = index
                saveEditorLayout(preview.elements)
                preview.invalidate()
                rebuildEditorPanel()
            }

            "graph" -> {
                optionRow(panel, "DESENHO", arrayOf("Barras", "Linha"), element.variant) { index ->
                    element.variant = index
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                    rebuildEditorPanel()
                }
                panel.addView(editorSlider("Altura", 1, 4, element.detail.coerceIn(1, 4), "") { value ->
                    element.detail = value
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                })
            }

            "keystrokes" -> {
                optionRow(
                    panel, "RÓTULOS", arrayOf("Com rótulos", "Sem rótulos"), element.variant and 1,
                ) { index ->
                    element.variant = (element.variant and 2) or index
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                    rebuildEditorPanel()
                }
                optionRow(
                    panel, "ESPAÇO", arrayOf("Mostrar", "Ocultar"), (element.variant shr 1) and 1,
                ) { index ->
                    element.variant = (element.variant and 1) or (index shl 1)
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                    rebuildEditorPanel()
                }
                panel.addView(editorSlider("Vão", 0, 12, element.gap.roundToInt(), " px") { value ->
                    element.gap = value.toFloat()
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                })
                panel.addView(editorSlider("Cantos", 0, 14, element.radius.roundToInt(), " px") { value ->
                    element.radius = value.toFloat()
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                })
                keyToneRow(panel, "TECLA APERTADA", element.activeColor) { tone ->
                    element.activeColor = tone
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                    rebuildEditorPanel()
                }
                keyToneRow(panel, "TECLA SOLTA", element.idleColor) { tone ->
                    element.idleColor = tone
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                    rebuildEditorPanel()
                }
            }
        }
        panel.addView(TextView(context).apply {
            text = "COR"
            setTextColor(LenixUi.withAlpha(LenixUi.textMain, 170))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            letterSpacing = 0.16f
            setPadding(0, dp(10f), 0, dp(6f))
        })
        val swatches = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        (intArrayOf(0, LenixUi.hudTextPrimary, LenixUi.okText, LenixUi.warnText, LenixUi.accentDefault)).forEach { tone ->
            swatches.addView(View(context).apply {
                background = rounded(
                    if (tone == 0) LenixUi.withAlpha(LenixUi.textMain, 30) else tone,
                    14f,
                    if (element.color == tone) 2.5f else 0f,
                    LenixUi.textPrimary,
                )
                isClickable = true
                setOnClickListener {
                    element.color = tone
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                    rebuildEditorPanel()
                }
            }, LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { rightMargin = dp(8f) })
        }
        panel.addView(swatches)
        val seed = FloatArray(3).also { hsv ->
            android.graphics.Color.colorToHSV(
                if (element.color != 0) element.color else accent(),
                hsv,
            )
        }
        fun setTone(h: Float = seed[0], s: Float = seed[1], v: Float = seed[2]) {
            element.color = android.graphics.Color.HSVToColor(floatArrayOf(h, s, v))
            saveEditorLayout(preview.elements)
            preview.invalidate()
        }
        panel.addView(editorSlider("Matiz", 0, 360, seed[0].toInt(), "°") { setTone(h = it.toFloat()) })
        panel.addView(editorSlider("Saturação", 0, 100, (seed[1] * 100).roundToInt(), "%") {
            setTone(s = it / 100f)
        })
        panel.addView(editorSlider("Valor", 30, 100, (seed[2] * 100).roundToInt(), "%") {
            setTone(v = it / 100f)
        })
        panel.addView(TextView(context).apply {
            text = "ESTILO"
            setTextColor(LenixUi.withAlpha(LenixUi.textMain, 170))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            letterSpacing = 0.16f
            setPadding(0, dp(8f), 0, dp(6f))
        })
        val styleScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, dp(4f))
        }
        val styleChips = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        HudStyle.entries.forEach { hudStyle ->
            val on = element.style == hudStyle.ordinal
            styleChips.addView(TextView(context).apply {
                text = hudStyle.label
                setTextColor(if (on) LenixUi.textOnAccent else LenixUi.withAlpha(LenixUi.textMain, 200))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                background = rounded(
                    if (on) accent() else LenixUi.withAlpha(LenixUi.textMain, 10),
                    7f,
                )
                setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
                isClickable = true
                setOnClickListener {
                    element.style = hudStyle.ordinal
                    saveEditorLayout(preview.elements)
                    preview.invalidate()
                    rebuildEditorPanel()
                }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(5f) })
        }
        styleScroll.addView(styleChips)
        panel.addView(styleScroll)
        panel.addView(switchRow("Contorno", "Um traço escuro em volta do texto", element.outline) { on ->
            element.outline = on
            saveEditorLayout(preview.elements)
            preview.invalidate()
        })
        panel.addView(switchRow("Rainbow", "A cor percorre o arco-íris", element.rainbow) { on ->
            element.rainbow = on
            saveEditorLayout(preview.elements)
            preview.invalidate()
        })
        panel.addView(switchRow("Fundo", "Caixa atrás do componente", element.background) { on ->
            element.background = on
            saveEditorLayout(preview.elements)
            preview.invalidate()
        })
        panel.addView(switchRow("Visível", "Aparece no HUD do jogo", element.visible) { on ->
            element.visible = on
            saveEditorLayout(preview.elements)
            preview.invalidate()
            rebuildEditorPanel()
        })
        if (keepScroll > 0) {
            editorSheet?.post { editorSheet?.scrollTo(0, keepScroll) }
        }
    }

    /** O espaço que cada componente ocupa ao reempilhar. */
    private fun stepFor(id: String): Float = when (id) {
        "graph" -> 0.13f
        "keystrokes" -> 0.24f
        else -> 0.075f
    }

    /** Reempilha os componentes numa coluna legível, sem perder estilo nem visibilidade. */
    private fun organizeElements(preview: LenixHudView) {
        var y = 0.03f
        preview.elements.forEach { element ->
            element.x = 0.02f
            element.y = y
            y += stepFor(element.id)
        }
        preview.invalidate()
        saveEditorLayout(preview.elements)
        rebuildEditorPanel()
    }

    /** Volta o layout para o padrão de fábrica (as posições e os estilos). */
    private fun resetElements(preview: LenixHudView) {
        update(config.copy(hudLayout = ""), rebuild = false)
        preview.elements = LenixHudSpec.load(config)
        editorSelected = preview.elements.firstOrNull()?.id
        preview.selected = editorSelected
        saveEditorLayout(preview.elements)
        rebuildEditorPanel()
    }

    /** Fileira de opções de um componente (formato do texto, modo do gráfico...). */
    private fun optionRow(
        panel: LinearLayout,
        title: String,
        options: Array<String>,
        current: Int,
        onPick: (Int) -> Unit,
    ) {
        panel.addView(TextView(context).apply {
            text = title
            setTextColor(LenixUi.withAlpha(LenixUi.textMain, 170))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            letterSpacing = 0.16f
            setPadding(0, dp(10f), 0, dp(6f))
        })
        val scroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        options.forEachIndexed { index, label ->
            val on = index == current
            row.addView(TextView(context).apply {
                text = label
                setTextColor(if (on) LenixUi.textOnAccent else LenixUi.withAlpha(LenixUi.textMain, 200))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                background = rounded(
                    if (on) accent() else LenixUi.withAlpha(LenixUi.textMain, 10),
                    7f,
                )
                setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
                isClickable = true
                setOnClickListener { onPick(index) }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(5f) })
        }
        scroll.addView(row)
        panel.addView(scroll)
    }

    /** Duas cores próprias do teclado (apertada e solta). */
    private fun keyToneRow(panel: LinearLayout, title: String, current: Int, onPick: (Int) -> Unit) {
        panel.addView(TextView(context).apply {
            text = title
            setTextColor(LenixUi.withAlpha(LenixUi.textMain, 170))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            letterSpacing = 0.16f
            setPadding(0, dp(10f), 0, dp(6f))
        })
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        intArrayOf(0, LenixUi.accentDefault, LenixUi.hudTextPrimary, LenixUi.okText, LenixUi.warnText).forEach { tone ->
            row.addView(View(context).apply {
                background = rounded(
                    if (tone == 0) LenixUi.withAlpha(LenixUi.textMain, 30) else tone,
                    14f,
                    if (current == tone) 2.5f else 0f,
                    LenixUi.textPrimary,
                )
                isClickable = true
                setOnClickListener { onPick(tone) }
            }, LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { rightMargin = dp(8f) })
        }
        panel.addView(row)
    }

    /** Um slider do editor, com o valor à vista. */
    private fun editorSlider(
        label: String,
        min: Int,
        max: Int,
        value: Int,
        suffix: String,
        onChange: (Int) -> Unit,
    ): View {
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6f), 0, dp(2f))
        }
        header.addView(TextView(context).apply {
            text = label
            setTextColor(textMain)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val readoutView = TextView(context).apply {
            text = "$value$suffix"
            setTextColor(LenixUi.withAlpha(LenixUi.textMain, 170))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
        }
        header.addView(readoutView)
        column.addView(header)
        val span = (max - min).coerceAtLeast(1)
        column.addView(LenixSlider(context).apply {
            accent = this@LenixOverlay.accent()
            fraction = ((value - min).toFloat() / span).coerceIn(0f, 1f)
            this.onChange = { f ->
                val v = (min + f * span).roundToInt()
                readoutView.text = "$v$suffix"
                onChange(v)
            }
            this.onCommit = { f -> onChange((min + f * span).roundToInt()) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24f)))
        return column
    }

    /**
     * Desempenho: o preset primeiro, o ajuste fino depois.
     *
     * A aba antiga era uma pilha de interruptores sem começo: quem abre quer
     * "mais fps" ou "menos calor", não saber o que é prioridade. O preset mexe
     * nos quatro campos de uma vez; os controles ficam embaixo para afinar, e o
     * rodapé diz o que está valendo agora.
     */
    private fun performanceTab() {
        content.addView(group("Preset", listOf(
            choiceRow("Modo", arrayOf("Padrão", "Fluido", "Máximo"), perfPreset()) { index ->
                applyPerfPreset(index)
            },
            subtitle(
                when (perfPreset()) {
                    1 -> "60 fps com vsync e prioridade alta: o modo que menos esquenta"
                    2 -> "Sem limite e sem vsync: o teto do aparelho, e o teto do calor"
                    else -> "O padrão do cliente: mundo livre, menu a 30 fps"
                },
            ),
        )))

        content.addView(group("Quadro", listOf(
            choiceRow(
                "Limite de FPS",
                arrayOf("Livre", "30", "45", "60", "90", "120", "144"),
                Lenix.LIMITS.indexOf(config.fpsLimit).coerceAtLeast(0),
            ) { index -> update(config.copy(fpsLimit = Lenix.LIMITS[index])) },
            tileGrid(listOf(
                Tile("VSync", config.vsync) { update(config.copy(vsync = it)) },
                Tile("Menu a 30 fps", config.menuFps > 0) { on ->
                    update(config.copy(menuFps = if (on) 30 else 0))
                },
            )),
            subtitle("VSync alinha o quadro ao painel; o menu a 30 poupa bateria nas telas paradas."),
        )))

        content.addView(group("Processo", listOf(
            sliderRow("Prioridade", -10, 0, config.priority + 10, "") {
                update(config.copy(priority = it - 10), rebuild = false)
            },
            tileGrid(listOf(
                Tile("Núcleos rápidos", config.fastCores) { update(config.copy(fastCores = it)) },
            )),
        )))
    }

    /** Qual preset a configuração atual corresponde, para o chip nascer marcado. */
    private fun perfPreset(): Int = when {
        config.fpsLimit == 60 && config.priority <= -8 -> 1
        config.fpsLimit == 0 && !config.vsync && config.priority <= -10 -> 2
        else -> 0
    }

    private fun applyPerfPreset(index: Int) {
        val next = when (index) {
            1 -> config.copy(fpsLimit = 60, vsync = true, fastCores = true, priority = -8, menuFps = 30)
            2 -> config.copy(fpsLimit = 0, vsync = false, fastCores = true, priority = -10, menuFps = 0)
            else -> config.copy(fpsLimit = 0, vsync = true, fastCores = true, priority = -4, menuFps = 30)
        }
        update(next)
        note("aplica no próximo quadro")
    }

    private fun perfSummary(): String {
        val limit = if (config.fpsLimit == 0) "livre" else "${config.fpsLimit} fps"
        val vsync = if (config.vsync) "vsync ligado" else "vsync desligado"
        val menu = if (config.menuFps > 0) "menu a ${config.menuFps}" else "menu livre"
        return "$limit · $vsync · prioridade ${config.priority} · $menu"
    }

    /** Tela: escala como preset, janela e renderização como ajuste. */
    private fun screenTab() {
        content.addView(group("Preset", listOf(
            choiceRow(
                "Escala de renderização",
                arrayOf("Nativo", "Equilibrado", "Desempenho"),
                when (config.scale) {
                    85 -> 1
                    70 -> 2
                    else -> 0
                },
            ) { index ->
                update(config.copy(scale = when (index) {
                    1 -> 85
                    2 -> 70
                    else -> 100
                }))
                note("aplica ao reabrir o jogo")
            },
            subtitle("Menos pixels por quadro é o que mais reduz o tempo de quadro."),
        )))

        content.addView(group("Janela", listOf(
            tileGrid(listOf(
                Tile("Preencher a tela", config.fill) {
                    update(config.copy(fill = it))
                    note("aplica ao reabrir o jogo")
                },
            )),
            choiceRow("Resolução", Lenix.RESOLUTIONS, config.resolution.coerceIn(0, 3)) {
                update(config.copy(resolution = it))
                note("aplica ao reabrir o jogo")
            },
            subtitle("Preencher estica o jogo até as bordas, inclusive atrás do notch."),
        )))

        content.addView(group("Renderização", listOf(
            choiceRow(
                "Escala fina",
                SCALES.map { "$it%" }.toTypedArray(),
                SCALES.indexOf(config.scale).coerceAtLeast(0),
            ) { index ->
                update(config.copy(scale = SCALES[index]))
                note("aplica ao reabrir o jogo")
            },
            tileGrid(listOf(
                Tile("Upscale Catmull-Rom", GuestImage.upscale(context)) { on ->
                    GuestImage.setUpscale(context, on)
                    note(if (on) "aplica ao reabrir o jogo" else "volta ao esticamento do sistema")
                },
            )),
        )))
    }

    private fun screenSummary(): String {
        val (short, long) = GuestScreen.panelSize(context)
        val mode = when (Lenix.resolutionFor(config, GuestScreen.resolution(context, null))) {
            GuestScreen.Resolution.NATIVE -> "nativa"
            GuestScreen.Resolution.P720 -> "720p"
            GuestScreen.Resolution.P1080 -> "1080p"
            GuestScreen.Resolution.P1440 -> "1440p"
            GuestScreen.Resolution.P2160 -> "2160p"
            else -> "automática"
        }
        val janela = if (config.fill) "tela cheia" else "16:9"
        val up = if (GuestImage.upscale(context)) " · upscale" else ""
        return "painel ${long}×${short} · $mode · ${config.scale}% · $janela$up"
    }

    private fun inputTab() {
        content.addView(group("Toque", listOf(
            tileGrid(listOf(
                Tile("Toque sem buffer", config.unbufferedTouch) {
                    update(config.copy(unbufferedTouch = it))
                },
            )),
            subtitle("Cada movimento vai para o jogo na hora, sem juntar amostras."),
        )))

        content.addView(group("Ponteiro", listOf(
            tileGrid(listOf(
                Tile("Mouse", config.mouse) { update(config.copy(mouse = it)) },
                Tile("Inverter Y", config.mouseInvertY) { update(config.copy(mouseInvertY = it)) },
                Tile("Cursor lock", config.cursorLock) { update(config.copy(cursorLock = it)) },
            )),
            sliderRow(
                "Sensibilidade",
                1,
                10,
                config.mouseSensitivity.coerceIn(1, 10),
                "x",
            ) { update(config.copy(mouseSensitivity = it), rebuild = false) },
            subtitle("O jogo lê os eixos relativos do mouse; o botão esquerdo vira ataque."),
        )))

        content.addView(group("Teclado e controle", listOf(
            tileGrid(listOf(
                Tile("Teclado", config.keyboard) { update(config.copy(keyboard = it)) },
                Tile("Controle", config.gamepad) { update(config.copy(gamepad = it)) },
            )),
        )))

        content.addView(group("Botões na tela", listOf(
            sliderRow("Tamanho", 36, 96, config.touchSize.roundToInt(), " dp") {
                update(config.copy(touchSize = it.toFloat()), rebuild = false)
                applyTouchKeys()
            },
            sliderRow("Opacidade", 30, 100, (config.touchOpacity * 100).roundToInt(), "%") {
                update(config.copy(touchOpacity = it / 100f), rebuild = false)
                applyTouchKeys()
            },
            subtitle("Cada mod tem o próprio botão na página dele. Arraste o botão no jogo para mover."),
        )))

        content.addView(group("Atalhos", LenixMods.ALL.filter { it.ready }.map { shortcutRow(it.id) }))
    }

    /** O estado da entrada em uma frase, para o topo da aba. */
    private fun inputSummary(): String {
        val toque = if (config.unbufferedTouch) "toque direto" else "toque com buffer"
        val mouse = if (config.mouse) "mouse ${config.mouseSensitivity}x" else "mouse desligado"
        val teclas = listOfNotNull(
            if (config.keyboard) "teclado" else null,
            if (config.gamepad) "controle" else null,
        ).ifEmpty { listOf("sem teclado") }.joinToString(" e ")
        val botoes = LenixMods.ALL.count { it.ready && LenixBinds.button(context, it.id) }
        return "$toque · $mouse · $teclas · $botoes botões na tela"
    }

    /** Uma linha da lista de atalhos: abre a página do mod que ele controla. */
    private fun shortcutRow(id: String): View {
        val mod = LenixMods.ALL.firstOrNull { it.id == id } ?: return View(context)
        val key = LenixBinds.key(context, id)
        val state = buildList {
            add(if (key == 0) "sem tecla" else LenixBinds.label(key))
            if (LenixBinds.button(context, id)) add("botão na tela")
            add(if (modEnabled(id)) "ligado" else "desligado")
        }.joinToString(" · ")
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            minimumHeight = dp(40f)
            setPadding(0, dp(rowTop()), 0, dp(rowBottom()))
            setOnClickListener {
                openMod = id
                buildContent()
            }
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(rowTitle(mod.name))
        labels.addView(rowDescription(state))
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(
            LenixGlyphView(context, "chevron").apply { ink = LenixUi.withAlpha(LenixUi.textMain, 150) },
            LinearLayout.LayoutParams(dp(14f), dp(14f)),
        )
        return row
    }

    /** Os temas de interface do Glide, numa tira de amostras com o fundo real. */
    private fun themePresetRow(): View {
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val track = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        LenixUi.UI_THEMES.forEachIndexed { index, theme ->
            val on = config.uiTheme == index
            track.addView(TextView(context).apply {
                text = theme.first
                setTextColor(theme.second[2])
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                gravity = Gravity.CENTER
                background = rounded(
                    theme.second[0],
                    8f,
                    if (on) 2.5f else 0f,
                    accent(),
                )
                setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
                isClickable = true
                setOnClickListener { update(config.copy(uiTheme = index)) }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(5f) })
        }
        scroll.addView(track)
        return scroll
    }

    /**
     * O seletor de gradientes do Glide: uma tira de amostras de dois tons.
     *
     * Tocar escolhe o par de cores do accent; "Matiz livre" volta para o
     * controle de matiz da aba Aparência.
     */
    private fun accentPresetRow(): View {
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        val track = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val free = config.accentPreset < 0
        track.addView(TextView(context).apply {
            text = "Livre"
            setTextColor(if (free) LenixUi.textOnAccent else LenixUi.withAlpha(LenixUi.textMain, 200))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            gravity = Gravity.CENTER
            background = rounded(if (free) accent() else LenixUi.withAlpha(LenixUi.textMain, 12), 8f)
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            isClickable = true
            setOnClickListener { update(config.copy(accentPreset = -1)) }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { rightMargin = dp(6f) })
        LenixUi.GRADIENTS.forEachIndexed { index, gradient ->
            val on = config.accentPreset == index
            track.addView(FrameLayout(context).apply {
                background = rounded(
                    LenixUi.withAlpha(LenixUi.textMain, 14),
                    15f,
                    if (on) 2.5f else 0f,
                    LenixUi.textPrimary,
                )
                addView(View(context).apply {
                    background = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                        intArrayOf(gradient.second[0], gradient.second[1]),
                    ).apply { cornerRadius = dp(13f).toFloat() }
                }, FrameLayout.LayoutParams(dp(26f), dp(26f), Gravity.CENTER))
                isClickable = true
                setOnClickListener { update(config.copy(accentPreset = index)) }
            }, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { rightMargin = dp(5f) })
        }
        scroll.addView(track)
        return scroll
    }

    /** As quatro paletas, em duas linhas de dois. */
    private fun themeRow(): View {
        val grid = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4f), 0, dp(10f))
        }
        LenixUi.THEME_NAMES.indices.forEach { index ->
            val on = index == config.theme
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(6f), 0, dp(6f))
                background = rounded(
                    if (on) LenixUi.withAlpha(accent(), 30) else LenixUi.withAlpha(LenixUi.textMain, 10),
                    8f,
                )
                isClickable = true
                setOnClickListener {
                    if (config.theme != index) {
                        update(config.copy(theme = index))
                    }
                }
            }
            column.addView(View(context).apply {
                background = rounded(LenixUi.themeSwatch(index), 9f, 1f, LenixUi.swatchLineOn)
            }, LinearLayout.LayoutParams(dp(18f), dp(18f)))
            column.addView(TextView(context).apply {
                text = LenixUi.themeName(index)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
                setTextColor(if (on) textMain else textMuted)
                gravity = Gravity.CENTER
                setPadding(0, dp(3f), 0, 0)
            })
            grid.addView(column, LinearLayout.LayoutParams(0, dp(56f), 1f).apply {
                if (index < LenixUi.THEME_NAMES.size - 1) rightMargin = dp(4f)
            })
        }
        return grid
    }

    /**
     * Aparência: escolher o tema, então a marca, então o painel.
     *
     * A ordem segue o que o jogador decide primeiro. Antes a marca vinha
     * espremida com lado e opacidade do painel no mesmo cartão, e o rodapé
     * repetia uma explicação que ninguém abre a aba para ler.
     */
    private fun appearanceTab() {
        content.addView(group("Tema", listOf(themeRow(), themePresetRow())))

        content.addView(group("Marca", listOf(
            accentPresetRow(),
            accentRow(),
        )))

        content.addView(group("Interface", listOf(
            choiceRow("Lado", arrayOf("Direita", "Esquerda"), config.panelSide) {
                update(config.copy(panelSide = it))
            },
            tileGrid(listOf(
                Tile("Linhas compactas", config.panelCompact) {
                    update(config.copy(panelCompact = it))
                },
                Tile("Botão do Lenix", config.overlay) { update(config.copy(overlay = it)) },
            )),
            sliderRow("Opacidade", 70, 100, (config.panelOpacity * 100).roundToInt(), "%") {
                update(config.copy(panelOpacity = it / 100f), rebuild = false)
            },
        )))
    }

    /** O estado da aparência em uma frase, para o topo da aba. */
    private fun appearanceSummary(): String {
        val lado = if (config.panelSide == 0) "direita" else "esquerda"
        val opacidade = (config.panelOpacity * 100).roundToInt()
        return "destaque ${config.hue}° · painel à $lado · $opacidade%"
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
                    switchRow(mod.name, mod.description, modEnabled(mod.id)) { on ->
                        setMod(mod.id, on)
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

        content.addView(group("Créditos", listOf(
            subtitle(
                "Fork de trabalho do Armbat (Apache-2.0): o motor de 1.2.8 é ARM 32 bits " +
                    "rodando sobre o Dynarmic, sem root e sem segundo Android.",
            ),
        )))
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

    /**
     * Linha do atalho de um mod: mostra a tecla atual e captura a próxima.
     *
     * Tocar começa a captura (a tecla vem do dispatch da atividade, então vale
     * teclado, botão de gamepad e gatilho); segurar limpa, para não deixar uma
     * tecla presa por engano.
     */
    private fun bindRow(id: String): View {
        val capturing = LenixBinds.capturing == id
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(rowTop()), dp(2f), dp(rowBottom()))
            isClickable = true
            minimumHeight = dp(40f)
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(rowTitle("Atalho"))
        labels.addView(rowDescription(
            if (capturing) "Pressione uma tecla ou um botão de gamepad…"
            else "Teclado ou gamepad · segure para limpar",
        ))
        val chip = TextView(context).apply {
            text = if (capturing) "…" else LenixBinds.label(LenixBinds.key(context, id))
            setTextColor(if (LenixBinds.key(context, id) != 0) LenixUi.textOnAccent
                else LenixUi.withAlpha(LenixUi.textMain, 190))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = rounded(
                if (LenixBinds.key(context, id) != 0) accent()
                else LenixUi.withAlpha(LenixUi.textMain, 16),
                7f,
            )
            setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            maxLines = 1
        }
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(chip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = dp(8f) })
        row.setOnClickListener {
            LenixBinds.beginCapture(id)
            chip.text = "…"
        }
        row.setOnLongClickListener {
            LenixBinds.setKey(context, id, 0)
            chip.text = LenixBinds.label(0)
            chip.setTextColor(LenixUi.withAlpha(LenixUi.textMain, 190))
            chip.background = rounded(LenixUi.withAlpha(LenixUi.textMain, 16), 7f)
            true
        }
        return row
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
        row.minimumHeight = dp(40f)
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(toggle, LinearLayout.LayoutParams(dp(36f), dp(20f)).apply { leftMargin = dp(8f) })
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
                    if (on) accent() else LenixUi.withAlpha(LenixUi.textMain, 12),
                    8f,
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
        column.addView(sliderRow("Cor de destaque", 0, 360, config.hue, "°") {
            update(config.copy(hue = it))
        })
        column.addView(View(context).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    LenixUi.hsl(0), LenixUi.hsl(60), LenixUi.hsl(120),
                    LenixUi.hsl(180), LenixUi.hsl(240), LenixUi.hsl(300), LenixUi.hsl(360),
                ),
            ).apply { cornerRadius = dp(4f).toFloat() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6f)))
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
                background = rounded(color, 16f, if (on) 2.5f else 0f, LenixUi.textPrimary)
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
            "Mods", "HUD", "Desempenho", "Tela", "Entrada", "Aparência", "Sobre",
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
                paint.strokeWidth = 1.4f * density
                paint.color = LenixUi.shadow
                canvas.drawCircle(cx, cy, t, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = color
            canvas.drawCircle(cx, cy, t / 2f, paint)
        }
    }
}

/** O botão do client: uma pílula roxa pequena com "Lenix". */
class LenixFab(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }

    /** Some para 28% depois de dois segundos e meio sem toque. */
    private val fade = Runnable { animate().alpha(0.28f).setDuration(220L).start() }

    fun setAccent(accent: Int, accent2: Int, panel: Int) {
        // A cor pedida é o roxo do client; os tons do tema não mudam a pílula.
        invalidate()
    }

    private fun wake() {
        animate().cancel()
        alpha = 1f
        removeCallbacks(fade)
    }

    private fun rest() {
        removeCallbacks(fade)
        postDelayed(fade, 2500L)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        wake()
        rest()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(fade)
        super.onDetachedFromWindow()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> wake()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                wake()
                rest()
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val radius = height / 2f
        pill.color = LenixUi.withAlpha(LenixUi.accentDefault, 235)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, pill)
        border.color = LenixUi.withAlpha(LenixUi.accentDefault, 210)
        border.strokeWidth = density
        canvas.drawRoundRect(
            density / 2f,
            density / 2f,
            width - density / 2f,
            height - density / 2f,
            radius,
            radius,
            border,
        )
        label.textSize = height * 0.40f
        val baseline = height / 2f - (label.descent() + label.ascent()) / 2f
        canvas.drawText("Lenix", width / 2f, baseline, label)
    }
}

/** Ícones da rail e o hexágono do cabeçalho, desenhados em canvas. */
class LenixGlyphView(context: Context, private val kind: String) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.15f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    var ink: Int = LenixUi.textMuted
    var ink2: Int = LenixUi.accentDefault

    private fun poly(canvas: Canvas, points: List<Pair<Float, Float>>) {
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            line(canvas, a.first, a.second, b.first, b.second)
        }
    }

    /**
     * Os ícones de módulo do makoclient, com a mesma geometria.
     *
     * Cada desenho é o traço do `mod_icon` em `mod_menu.rs`, em coordenadas
     * -1..1 com raio 8,6 no centro 12 -- só os ids do Lenix são remapeados para
     * os nomes de lá. Mantém a leitura do makoclient sem trazer o Rust junto.
     */
    private fun drawMod(canvas: Canvas, id: String) {
        when (id) {
            "keys" -> {
                for ((x, y) in listOf(Pair(0f, -0.36f), Pair(-0.62f, 0.3f), Pair(0f, 0.3f), Pair(0.62f, 0.3f))) {
                    box(canvas, x - 0.28f, y - 0.28f, x + 0.28f, y + 0.28f, 0.12f)
                }
            }

            "cps" -> {
                box(canvas, -0.5f, -0.85f, 0.5f, 0.85f, 0.5f)
                line(canvas, 0f, -0.85f, 0f, -0.25f)
                line(canvas, -0.5f, -0.25f, 0.5f, -0.25f)
            }

            "fps" -> {
                ring(canvas, 0f, 0.25f, 0.88f, 180f, 360f)
                for (a in listOf(216f, 270f, 324f)) {
                    val rad = Math.toRadians(a.toDouble())
                    val c = Math.cos(rad).toFloat()
                    val sn = Math.sin(rad).toFloat()
                    line(canvas, 0.62f * c, 0.25f + 0.62f * sn, 0.78f * c, 0.25f + 0.78f * sn)
                }
                line(canvas, 0f, 0.25f, 0.42f, -0.3f)
                dot(canvas, 0f, 0.25f, 0.13f)
            }

            "armour" -> {
                poly(canvas, listOf(
                    Pair(0f, -0.88f), Pair(0.72f, -0.6f), Pair(0.6f, 0.25f),
                    Pair(0f, 0.9f), Pair(-0.6f, 0.25f), Pair(-0.72f, -0.6f),
                ))
            }

            "crosshair" -> {
                ring(canvas, 0f, 0f, 0.55f)
                line(canvas, 0f, -0.3f, 0f, -0.95f)
                line(canvas, 0.3f, 0f, 0.95f, 0f)
                line(canvas, 0f, 0.3f, 0f, 0.95f)
                line(canvas, -0.3f, 0f, -0.95f, 0f)
            }

            "zoom" -> {
                ring(canvas, -0.15f, -0.15f, 0.58f)
                line(canvas, 0.28f, 0.28f, 0.86f, 0.86f)
                line(canvas, -0.42f, -0.15f, 0.12f, -0.15f)
                line(canvas, -0.15f, -0.42f, -0.15f, 0.12f)
            }

            "stopwatch", "stopwatch_world" -> {
                ring(canvas, 0f, 0.1f, 0.74f)
                line(canvas, 0f, 0.1f, 0f, -0.36f)
                line(canvas, 0f, -0.64f, 0f, -0.9f)
                line(canvas, -0.24f, -0.9f, 0.24f, -0.9f)
            }

            "combo" -> {
                line(canvas, -0.8f, 0.5f, 0f, -0.1f)
                line(canvas, 0f, -0.1f, 0.8f, 0.5f)
                line(canvas, -0.8f, -0.2f, 0f, -0.8f)
                line(canvas, 0f, -0.8f, 0.8f, -0.2f)
            }

            "hitbox" -> {
                box(canvas, -0.42f, -0.86f, 0.42f, 0.86f, 0.08f)
                line(canvas, -0.42f, -0.2f, 0.42f, -0.2f)
            }

            "cooldown" -> {
                line(canvas, -0.6f, -0.8f, 0.6f, -0.8f)
                line(canvas, -0.6f, 0.8f, 0.6f, 0.8f)
                line(canvas, -0.5f, -0.8f, 0f, 0f)
                line(canvas, 0.5f, -0.8f, 0f, 0f)
                line(canvas, -0.5f, 0.8f, 0f, 0f)
                line(canvas, 0.5f, 0.8f, 0f, 0f)
            }

            "graph" -> {
                line(canvas, -0.9f, 0.8f, 0.9f, 0.8f)
                line(canvas, -0.55f, 0.5f, -0.55f, -0.1f)
                line(canvas, -0.1f, 0.5f, -0.1f, -0.55f)
                line(canvas, 0.35f, 0.5f, 0.35f, -0.85f)
                line(canvas, 0.8f, 0.5f, 0.8f, -0.3f)
            }

            "cpu" -> {
                box(canvas, -0.6f, -0.6f, 0.6f, 0.6f, 0.12f)
                box(canvas, -0.28f, -0.28f, 0.28f, 0.28f, 0.06f)
                for (t in listOf(-0.3f, 0f, 0.3f)) {
                    line(canvas, t, -0.6f, t, -0.9f)
                    line(canvas, t, 0.6f, t, 0.9f)
                    line(canvas, -0.6f, t, -0.9f, t)
                    line(canvas, 0.6f, t, 0.9f, t)
                }
            }

            "ram" -> {
                box(canvas, -0.7f, -0.55f, 0.7f, 0.55f, 0.1f)
                for (t in listOf(-0.42f, -0.14f, 0.14f, 0.42f)) {
                    line(canvas, t, -0.55f, t, -0.85f)
                    line(canvas, t, 0.55f, t, 0.85f)
                }
                line(canvas, -0.7f, 0f, 0.7f, 0f)
            }

            "temp" -> {
                box(canvas, -0.2f, -0.85f, 0.2f, 0.28f, 0.2f)
                ring(canvas, 0f, 0.55f, 0.34f)
                dot(canvas, 0f, 0.55f, 0.16f)
                line(canvas, -0.02f, 0.15f, -0.02f, 0.35f)
            }

            "sprint" -> {
                ring(canvas, 0f, 0.2f, 0.8f, 190f, 350f)
                line(canvas, 0f, 0.2f, 0.42f, -0.3f)
                dot(canvas, 0f, 0.2f, 0.1f)
            }

            "sneak" -> {
                ring(canvas, 0f, -0.58f, 0.26f)
                line(canvas, 0f, -0.3f, 0f, 0.26f)
                line(canvas, -0.46f, -0.1f, 0.46f, -0.1f)
                line(canvas, 0f, 0.26f, -0.3f, 0.84f)
                line(canvas, 0f, 0.26f, 0.3f, 0.84f)
            }

            "waypoints", "freelook" -> {
                if (id == "freelook") {
                    ring(canvas, 0f, 0.72f, 1.2f, 180f, 360f)
                    ring(canvas, 0f, -0.72f, 1.2f, 0f, 180f)
                    dot(canvas, 0f, 0f, 0.26f)
                } else {
                    ring(canvas, 0f, 0f, 0.86f)
                    poly(canvas, listOf(
                        Pair(0.4f, -0.4f), Pair(0.12f, 0.12f), Pair(-0.4f, 0.4f), Pair(-0.12f, -0.12f),
                    ))
                    line(canvas, -0.12f, -0.12f, 0.4f, -0.4f)
                }
            }

            "nick" -> {
                line(canvas, -0.6f, -0.66f, 0.6f, -0.66f)
                line(canvas, 0f, -0.66f, 0f, 0.34f)
                line(canvas, -0.5f, 0.74f, 0.5f, 0.74f)
            }

            "hit_particles" -> {
                line(canvas, -0.55f, 0f, 0.55f, 0f)
                line(canvas, 0f, -0.55f, 0f, 0.55f)
                line(canvas, -0.4f, -0.4f, -0.12f, -0.12f)
                line(canvas, 0.4f, 0.4f, 0.12f, 0.12f)
                line(canvas, 0.4f, -0.4f, 0.12f, -0.12f)
                line(canvas, -0.4f, 0.4f, -0.12f, 0.12f)
                dot(canvas, 0.62f, -0.62f, 0.1f)
                dot(canvas, -0.62f, 0.62f, 0.1f)
            }

            "kill_sounds" -> {
                poly(canvas, listOf(Pair(-0.85f, -0.3f), Pair(-0.4f, -0.3f), Pair(0.1f, -0.8f),
                    Pair(0.1f, 0.8f), Pair(-0.4f, 0.3f), Pair(-0.85f, 0.3f)))
                ring(canvas, 0.1f, 0f, 0.62f, 300f, 60f)
                ring(canvas, 0.1f, 0f, 0.85f, 315f, 45f)
            }

            "motion_blur" -> {
                ring(canvas, 0f, 0f, 0.55f)
                ring(canvas, 0f, 0f, 0.82f, 130f, 230f)
                line(canvas, 0.32f, -0.95f, 0.62f, -0.62f)
                line(canvas, 0.95f, -0.3f, 0.62f, -0.05f)
            }

            "menu_blur" -> {
                box(canvas, -0.85f, -0.8f, 0.45f, 0.2f, 0.2f)
                box(canvas, -0.45f, -0.2f, 0.85f, 0.8f, 0.2f)
            }

            "hud" -> {
                box(canvas, -0.95f, -0.72f, 0.95f, 0.44f, 0.24f)
                line(canvas, -0.72f, -0.3f, -0.16f, -0.3f)
                line(canvas, 0.2f, 0.16f, 0.66f, 0.16f)
            }

            "theme" -> {
                ring(canvas, 0f, 0f, 0.9f, 63f, 369f)
                ring(canvas, 0.72f, 0.55f, 0.4f, 135f, 300f)
                dot(canvas, -0.45f, -0.35f, 0.15f)
                dot(canvas, 0.05f, -0.55f, 0.15f)
                dot(canvas, -0.5f, 0.25f, 0.15f)
            }

            "frame" -> {
                ring(canvas, 0f, 0f, 0.86f)
                line(canvas, 0f, 0f, 0f, -0.56f)
                line(canvas, 0f, 0f, 0.4f, 0.2f)
            }

            "cps_extra" -> Unit

            else -> {
                for ((x, y) in listOf(Pair(-0.42f, -0.42f), Pair(0.42f, -0.42f), Pair(-0.42f, 0.42f), Pair(0.42f, 0.42f))) {
                    box(canvas, x - 0.26f, y - 0.26f, x + 0.26f, y + 0.26f, 0.1f)
                }
            }
        }
    }

    private fun unit(canvas: Canvas, x: Float, y: Float) = Pair(
        12f + x * 8.6f,
        12f + y * 8.6f,
    )

    private fun line(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        val a = unit(canvas, x1, y1)
        val b = unit(canvas, x2, y2)
        canvas.drawLine(a.first, a.second, b.first, b.second, paint)
    }

    private fun ring(canvas: Canvas, cx: Float, cy: Float, r: Float, from: Float = 0f, to: Float = 360f) {
        val c = unit(canvas, cx, cy)
        canvas.drawArc(c.first - r * 8.6f, c.second - r * 8.6f, c.first + r * 8.6f, c.second + r * 8.6f,
            from, to - from, false, paint)
    }

    private fun dot(canvas: Canvas, cx: Float, cy: Float, r: Float = 0.12f) {
        val c = unit(canvas, cx, cy)
        canvas.drawCircle(c.first, c.second, r * 8.6f, solid)
    }

    private fun box(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, r: Float = 0.30f) {
        val a = unit(canvas, x1, y1)
        val b = unit(canvas, x2, y2)
        canvas.drawRoundRect(a.first, a.second, b.first, b.second, r * 8.6f, r * 8.6f, paint)
    }

    override fun onDraw(canvas: Canvas) {
        val side = minOf(width, height).toFloat()
        canvas.save()
        canvas.translate((width - side) / 2f, (height - side) / 2f)
        canvas.scale(side / 24f, side / 24f)
        paint.color = ink
        paint.strokeWidth = 1.25f
        solid.color = ink
        if (kind.startsWith("mod:")) {
            drawMod(canvas, kind.removePrefix("mod:"))
            canvas.restore()
            return
        }
        when (kind) {
            // grade: três tiles e um anel, como o ícone de mods do makoclient
            "grid" -> {
                box(canvas, -0.78f, -0.78f, 0.16f, 0.16f)
                box(canvas, -0.78f, 0.44f, 0.16f, 1.0f)
                box(canvas, 0.44f, 0.44f, 1.0f, 1.0f)
                ring(canvas, 0.58f, -0.31f, 0.39f)
            }

            "hud" -> {
                box(canvas, -0.95f, -0.72f, 0.95f, 0.44f, 0.24f)
                line(canvas, -0.72f, -0.30f, -0.16f, -0.30f)
                line(canvas, 0.20f, 0.16f, 0.66f, 0.16f)
            }

            "gauge" -> {
                ring(canvas, 0f, 0.15f, 0.9f, 144f, 396f)
                line(canvas, 0f, 0.15f, 0.5f, -0.5f)
                dot(canvas, 0f, 0.15f, 0.13f)
            }

            "sliders" -> {
                for (y in listOf(-0.62f, 0f, 0.62f)) {
                    line(canvas, -0.95f, y, 0.95f, y)
                }
                dot(canvas, 0.32f, -0.62f, 0.2f)
                dot(canvas, -0.4f, 0f, 0.2f)
                dot(canvas, 0.12f, 0.62f, 0.2f)
            }

            "keyboard" -> {
                for ((x, y) in listOf(Triple(0f, -0.36f, 1), Triple(-0.62f, 0.32f, 1),
                        Triple(0f, 0.32f, 1), Triple(0.62f, 0.32f, 1))) {
                    box(canvas, x - 0.28f, y - 0.28f, x + 0.28f, y + 0.28f, 0.10f)
                }
            }

            "palette" -> {
                ring(canvas, 0f, 0f, 0.9f, 63f, 369f)
                ring(canvas, 0.72f, 0.55f, 0.4f, 135f, 300f)
                dot(canvas, -0.45f, -0.35f, 0.15f)
                dot(canvas, 0.05f, -0.55f, 0.15f)
                dot(canvas, -0.5f, 0.25f, 0.15f)
            }

            "info" -> {
                ring(canvas, 0f, 0f, 0.9f)
                dot(canvas, 0f, -0.5f, 0.12f)
                line(canvas, 0f, -0.12f, 0f, 0.55f)
            }

            "gear" -> {
                ring(canvas, 0f, 0f, 0.52f)
                ring(canvas, 0f, 0f, 0.18f)
                for (i in 0 until 8) {
                    val a = Math.toRadians((i * 45.0 + 22.5))
                    val c = Math.cos(a).toFloat()
                    val sn = Math.sin(a).toFloat()
                    line(canvas, c * 0.58f, sn * 0.58f, c * 0.84f, sn * 0.84f)
                }
            }

            "eye" -> {
                ring(canvas, 0f, 0.72f, 1.2f, 180f, 360f)
                ring(canvas, 0f, -0.72f, 1.2f, 0f, 180f)
                dot(canvas, 0f, 0f, 0.26f)
            }

            "heart" -> {
                ring(canvas, -0.46f, -0.32f, 0.46f, 160f, 360f)
                ring(canvas, 0.46f, -0.32f, 0.46f, 180f, 380f)
                line(canvas, -0.88f, -0.1f, 0f, 0.85f)
                line(canvas, 0.88f, -0.1f, 0f, 0.85f)
            }

            "crosshair" -> {
                ring(canvas, 0f, 0f, 0.55f)
                line(canvas, 0f, -1f, 0f, -0.3f)
                line(canvas, 0f, 0.3f, 0f, 1f)
                line(canvas, -1f, 0f, -0.3f, 0f)
                line(canvas, 0.3f, 0f, 1f, 0f)
            }

            "clock" -> {
                ring(canvas, 0f, 0f, 0.9f)
                line(canvas, 0f, 0f, 0f, -0.55f)
                line(canvas, 0f, 0f, 0.4f, 0.2f)
            }

            "search" -> {
                ring(canvas, -0.12f, -0.12f, 0.62f)
                line(canvas, 0.32f, 0.32f, 0.88f, 0.88f)
            }

            "minus" -> line(canvas, -0.7f, 0f, 0.7f, 0f)

            "close" -> {
                line(canvas, -0.62f, -0.62f, 0.62f, 0.62f)
                line(canvas, 0.62f, -0.62f, -0.62f, 0.62f)
            }

            "chevron" -> {
                line(canvas, 0.35f, -0.6f, -0.35f, 0f)
                line(canvas, -0.35f, 0f, 0.35f, 0.6f)
            }

            "logo" -> {
                paint.strokeWidth = 1.5f
                val hex = android.graphics.Path()
                for (i in 0 until 6) {
                    val a = Math.toRadians(60.0 * i - 30.0)
                    val x = 12f + (9.3 * Math.cos(a)).toFloat()
                    val y = 12f + (9.3 * Math.sin(a)).toFloat()
                    if (i == 0) hex.moveTo(x, y) else hex.lineTo(x, y)
                }
                hex.close()
                canvas.drawPath(hex, paint)
                solid.color = ink2
                canvas.drawRect(9.4f, 7.6f, 11.2f, 16.4f, solid)
                canvas.drawRect(11.2f, 14.6f, 15.4f, 16.4f, solid)
            }
        }
        canvas.restore()
    }
}

/** Três diagonais no canto: o puxador de tamanho da janela. */
class LenixGripView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }
    var ink: Int = LenixUi.textMuted

    override fun onDraw(canvas: Canvas) {
        paint.color = ink
        val w = width.toFloat()
        val h = height.toFloat()
        val step = w / 5f
        for (i in 1..3) {
            val d = step * i
            canvas.drawLine(w - d, h - 2f, w - 2f, h - d, paint)
        }
    }
}
