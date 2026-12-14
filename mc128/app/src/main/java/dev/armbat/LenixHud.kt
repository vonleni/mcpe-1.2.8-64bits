package dev.armbat

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * O HUD como uma lista de elementos independentes.
 *
 * Antes era um `TextView` só: mover o FPS movia a vida, mudar a escala do texto
 * mudava tudo, e o gráfico era uma view à parte. Aqui cada leitor tem posição
 * (fração da tela), escala e visibilidade próprias -- e o desenho é um passe de
 * `Canvas`, sem uma view por número.
 *
 * As posições são salvas em `hudLayout`; quando o formato não existe (build
 * antiga), [LenixHudSpec.load] monta o layout a partir dos campos antigos, para
 * quem já tinha arrastado o HUD não perder o lugar.
 */
data class HudElement(
    val id: String,
    var x: Float,
    var y: Float,
    var scale: Float = 1f,
    var visible: Boolean = true,
    /** Cor própria; 0 usa a cor global do HUD. */
    var color: Int = 0,
    var outline: Boolean = false,
    /** 1 = opacidade cheia; multiplica a opacidade global. */
    var opacity: Float = 1f,
    var rainbow: Boolean = false,
    /** 1 = cor cheia; abaixo disso escurece o tom. */
    var brightness: Float = 1f,
    /** Caixa atrás do componente (quando o HUD tem fundo ligado). */
    var background: Boolean = true,
    /** Estilo do fundo, na lista de [HudStyle] (o mesmo repertório do Glide). */
    var style: Int = 0,
    /** Ajuste específico do componente (formato do texto, modo do gráfico, teclas). */
    var variant: Int = 0,
    /** Segundo ajuste: altura do gráfico, densidade, etc. */
    var detail: Int = 1,
    /** Vão e canto próprios (teclado); o resto usa o padrão global. */
    var gap: Float = 4f,
    var radius: Float = 5f,
    /** Cor da tecla apertada e da tecla solta (0 = accent/padrão). */
    var activeColor: Int = 0,
    var idleColor: Int = 0,
)

/**
 * Os estilos de fundo do HUD, portados do `HUDMod.drawBackground` do Glide.
 *
 * Lá são treze combinações de preenchimento, gradiente, contorno e sombra;
 * aqui cada componente escolhe o seu, então dá para ter um widget "Outline" e
 * outro "Glow" na mesma tela -- o Glide só tinha o estilo global.
 */
enum class HudStyle(val label: String) {
    Normal("Normal"),
    Glow("Glow"),
    Vanilla("Vanilla"),
    Outline("Outline"),
    Shadow("Sombra"),
    Dark("Escuro"),
    Light("Claro"),
    Rect("Reto"),
    Modern("Moderno"),
    Gradient("Gradiente"),
    Text("Texto"),
    ;

    companion object {
        fun of(index: Int): HudStyle = entries.getOrElse(index) { Normal }
    }
}

/** Os leitores que existem, o rótulo de cada um e o formato salvo. */
object LenixHudSpec {

    /** Os componentes do HUD, na ordem em que o editor lista. */
    val IDS = arrayOf("fps", "sprint", "latency", "keystrokes")

    fun label(id: String): String = when (id) {
        "fps" -> "FPS"
        "sprint" -> "Sprint"
        "latency" -> "Latência"
        "keystrokes" -> "Keystroke"
        else -> "Extras"
    }

    /**
     * Lê o layout salvo e garante os quatro leitores desta build.
     *
     * A visibilidade vem dos mods: um elemento que ficou no layout antigo não
     * pode continuar desenhando depois de o mod ser desligado, e um elemento
     * novo precisa entrar sem apagar a posição de quem já arrastou o HUD.
     */
    fun load(config: Lenix.Config): List<HudElement> {
        val saved = parse(config.hudLayout)
        val base: MutableList<HudElement> =
            if (saved.isEmpty()) defaults(config).toMutableList() else saved.toMutableList()
        listOf(fps(config), sprint(config), latency(config), keystroke(config)).forEach { fresh ->
            val index = base.indexOfFirst { it.id == fresh.id }
            if (index < 0) {
                base.add(fresh)
            } else {
                base[index].visible = fresh.visible
            }
        }
        return base
    }

    /** FPS dos swaps que o container já conta; nenhum /proc é lido. */
    fun fps(config: Lenix.Config): HudElement = HudElement(
        id = "fps",
        x = 0.02f,
        y = 0.03f,
        visible = config.hudFps,
    )

    /** Texto fixo, no estilo do HUD de sprint dos clientes Java. */
    fun sprint(config: Lenix.Config): HudElement = HudElement(
        id = "sprint",
        x = 0.02f,
        y = 0.11f,
        visible = config.sprintText,
        background = false,
    )

    /** Rótulo fixo pedido: o cliente não tem um ping real para medir. */
    fun latency(config: Lenix.Config): HudElement = HudElement(
        id = "latency",
        x = 0.02f,
        y = 0.19f,
        visible = config.latency,
        background = false,
    )

    /** O teclado como elemento de HUD, na posição antiga (centro) ou no canto. */
    fun keystroke(config: Lenix.Config): HudElement {
        val placed = config.keysX >= 0f && config.keysY >= 0f
        return HudElement(
            id = "keystrokes",
            x = if (placed) (config.keysX - 0.09f).coerceIn(0f, 0.9f) else 0.02f,
            y = if (placed) (config.keysY - 0.16f).coerceIn(0f, 0.85f) else 0.66f,
            visible = config.keys,
            background = false,
            variant = (if (config.keysUnmarked) 1 else 0) or (if (!config.keysSpace) 2 else 0),
            gap = config.keysGap,
            radius = config.keysRadius,
            activeColor = config.keysActive,
            idleColor = config.keysIdle,
        )
    }

    fun format(elements: List<HudElement>): String =
        elements.joinToString(";") { element ->
            listOf(
                element.id,
                element.x,
                element.y,
                element.scale,
                if (element.visible) 1 else 0,
                element.color,
                if (element.outline) 1 else 0,
                element.opacity,
                if (element.rainbow) 1 else 0,
                element.brightness,
                if (element.background) 1 else 0,
                element.style,
                element.variant,
                element.detail,
                element.gap,
                element.radius,
                element.activeColor,
                element.idleColor,
            ).joinToString(":")
        }

    private fun parse(raw: String): List<HudElement> {
        if (raw.isEmpty()) {
            return emptyList()
        }
        val parsed = raw.split(";").mapNotNull { line ->
            val part = line.split(":")
            if (part.size < 5 || part.size > 18) {
                return@mapNotNull null
            }
            val x = part[1].toFloatOrNull() ?: return@mapNotNull null
            val y = part[2].toFloatOrNull() ?: return@mapNotNull null
            HudElement(
                id = part[0],
                x = x,
                y = y,
                scale = part[3].toFloatOrNull() ?: 1f,
                visible = part[4] == "1",
                color = part.getOrNull(5)?.toIntOrNull() ?: 0,
                outline = part.getOrNull(6) == "1",
                opacity = part.getOrNull(7)?.toFloatOrNull() ?: 1f,
                rainbow = part.getOrNull(8) == "1",
                brightness = part.getOrNull(9)?.toFloatOrNull() ?: 1f,
                background = part.getOrNull(10)?.let { it == "1" } ?: true,
                style = part.getOrNull(11)?.toIntOrNull() ?: 0,
                variant = part.getOrNull(12)?.toIntOrNull() ?: 0,
                detail = part.getOrNull(13)?.toIntOrNull() ?: 1,
                gap = part.getOrNull(14)?.toFloatOrNull() ?: 4f,
                radius = part.getOrNull(15)?.toFloatOrNull() ?: 5f,
                activeColor = part.getOrNull(16)?.toIntOrNull() ?: 0,
                idleColor = part.getOrNull(17)?.toIntOrNull() ?: 0,
            )
        }
        // Um id que não existe mais (ou um elemento novo) não pode quebrar o
        // layout: os conhecidos ficam, o resto é descartado.
        return parsed.filter { it.id in IDS }
    }

    private fun defaults(config: Lenix.Config): List<HudElement> =
        listOf(fps(config), sprint(config), latency(config), keystroke(config))
}

/** Desenha o HUD inteiro num passe e deixa arrastar elemento por elemento. */
class LenixHudView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        isSubpixelText = true
    }
    private val bounds = HashMap<String, RectF>()
    private val samples = ArrayDeque<Float>()
    private var dragged: String? = null
    private var grabX = 0f
    private var grabY = 0f
    private var moved = false

    var elements: List<HudElement> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    var editMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /** Desliga só os widgets do layout; combo/cooldown/mira continuam. */
    var showElements: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var accent: Int = LenixUi.accentDefault
        set(value) {
            field = value
            invalidate()
        }

    /** Segundo tom do gradiente do accent (o `--ac2` do painel). */
    var accent2: Int = LenixUi.accentDefault
        set(value) {
            field = value
            invalidate()
        }

    var color: Int = LenixUi.hudTextPrimary
        set(value) {
            field = value
            invalidate()
        }

    var showBackground: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var opacity: Float = 0.5f
        set(value) {
            field = value
            invalidate()
        }

    /** Ajustes do teclado (aba Mods e widgets): vão para o desenho do elemento. */
    var keysScale: Float = 1f
        set(value) {
            field = value.coerceIn(0.4f, 2.5f)
            invalidate()
        }

    var keysOpacity: Float = 0.55f
        set(value) {
            field = value.coerceIn(0.1f, 1f)
            invalidate()
        }

    var keysActive: Int = 0
        set(value) {
            field = value
            invalidate()
        }

    var keysIdle: Int = 0
        set(value) {
            field = value
            invalidate()
        }

    /** Escala global, multiplicada pela escala de cada elemento. */
    var scale: Float = 1f
        set(value) {
            field = value
            invalidate()
        }

    var compact: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /** Fonte do HUD: 0 mono, 1 sans, 2 serif (o seletor da aba HUD). */
    var fontMode: Int = 0
        set(value) {
            field = value
            text.typeface = when (value) {
                1 -> Typeface.SANS_SERIF
                2 -> Typeface.SERIF
                3 -> Typeface.create("sans-serif-condensed", Typeface.NORMAL)
                4 -> Typeface.create("sans-serif-rounded", Typeface.NORMAL)
                else -> Typeface.MONOSPACE
            }
            invalidate()
        }

    /** Chamado ao soltar um elemento arrastado. */
    var onMoved: ((List<HudElement>) -> Unit)? = null

    /** Chamado ao tocar num elemento sem arrastar (abre a configuração dele). */
    var onPick: ((String) -> Unit)? = null

    /** Qual elemento está selecionado no editor. */
    var selected: String? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Teclas pressionadas, alimentadas pelo jogo (mesmo estado do antigo teclado). */
    private val keyPressed = BooleanArray(LenixKeys.CODES.size)

    fun setKeyPressed(index: Int, down: Boolean) {
        if (index !in keyPressed.indices || keyPressed[index] == down) {
            return
        }
        keyPressed[index] = down
        invalidate()
    }

    private var fps: Int? = null
    private var frameMs: Float? = null
    private var health = Float.NaN
    private var armor = -1
    private var extras: List<String> = emptyList()
    private var potions = 0
    private var combo = 0
    private var comboMax = 0
    private var cooldown = 0f
    private var cooldownTotal = 0.6f
    private var cooldownBar = false
    private var hitbox = false
    private var hitboxSize = 58f

    fun setValues(
        fps: Int? = null,
        frameMs: Float? = null,
        extras: List<String> = emptyList(),
        health: Float = Float.NaN,
        armor: Int = -1,
    ) {
        this.fps = fps
        this.frameMs = frameMs
        this.extras = extras
        this.health = health
        this.armor = armor
        invalidate()
    }

    /** Estado dos mods que desenham fora do layout do HUD. */
    fun setMods(
        potions: Int = 0,
        combo: Int = 0,
        comboMax: Int = 0,
        cooldown: Float = 0f,
        cooldownTotal: Float = 0.6f,
        cooldownBar: Boolean = false,
        hitbox: Boolean = false,
        hitboxSize: Float = 58f,
    ) {
        this.potions = potions.coerceAtLeast(0)
        this.combo = combo.coerceAtLeast(0)
        this.comboMax = comboMax.coerceAtLeast(0)
        this.cooldown = cooldown.coerceAtLeast(0f)
        this.cooldownTotal = cooldownTotal.coerceAtLeast(0.05f)
        this.cooldownBar = cooldownBar
        this.hitbox = hitbox
        this.hitboxSize = hitboxSize.coerceIn(24f, 180f)
        invalidate()
    }

    fun pushFrame(milliseconds: Float) {
        samples.addLast(milliseconds.coerceIn(0f, 120f))
        while (samples.size > MAX_SAMPLES) {
            samples.removeFirst()
        }
        invalidate()
    }

    /** O texto de cada leitor, no formato escolhido para aquele componente. */
    private fun linesFor(element: HudElement): List<String> = when (element.id) {
        "sprint" -> listOf("SPRINT")

        "latency" -> listOf("Latência (on)")

        "fps" -> listOfNotNull(
            fps?.let {
                when (element.variant) {
                    1 -> "FPS $it"
                    2 -> "$it"
                    3 -> "FPS: $it"
                    else -> "$it FPS"
                }
            },
        )

        "frame" -> listOfNotNull(
            frameMs?.let {
                val decimals = element.detail.coerceIn(0, 2)
                when (element.variant) {
                    1 -> String.format("%.${decimals}f ms", it)
                    2 -> String.format("%.${decimals}f", it)
                    else -> String.format("%.${decimals}f MS", it)
                }
            },
        )

        "vida" -> if (health.isNaN()) {
            emptyList()
        } else {
            listOf(
                when (element.variant) {
                    1 -> String.format("%.0f", health)
                    2 -> String.format("%.0f / 20", health)
                    else -> String.format("HP %.0f", health)
                },
            )
        }

        "armadura" -> if (armor < 0) {
            emptyList()
        } else {
            val suffix = if (potions > 0) " · $potions" else ""
            listOf(
                when (element.variant) {
                    1 -> "$armor$suffix"
                    2 -> "$armor / 20$suffix"
                    else -> "ARM $armor$suffix"
                },
            )
        }

        "extras" -> if (element.variant == 1) {
            listOf(extras.joinToString("   "))
        } else {
            extras
        }

        else -> emptyList()
    }

    /** A cor do texto: própria, arco-íris animado ou a global. */
    private fun tintOf(element: HudElement): Int {
        if (element.rainbow) {
            val degrees = (System.currentTimeMillis() / 12L % 360L).toFloat()
            return android.graphics.Color.HSVToColor(floatArrayOf(degrees, 0.72f, 1f))
        }
        val base = when {
            element.color != 0 -> element.color
            HudStyle.of(element.style) == HudStyle.Light -> LenixUi.shadowSolid
            else -> color
        }
        val v = element.brightness.coerceIn(0.3f, 1f)
        return LenixUi.shade(base, v)
    }

    /**
     * O fundo do componente em qualquer dos estilos do Glide.
     *
     * Gradiente, glow, contorno, sombra, escuro, claro, reto e moderno saem
     * todos do mesmo Canvas: nada de view por widget.
     */
    private fun drawHudStyle(canvas: Canvas, element: HudElement, box: RectF) {
        // O slider global mexe no fundo, mas nunca deixa a caixa invisível.
        val alpha = (element.opacity.coerceIn(0.2f, 1f) * (0.55f + 0.45f * opacity.coerceIn(0.1f, 1f)) * 255).toInt()
        val radius = 6f * density
        val tone = tintOf(element)
        paint.style = Paint.Style.FILL
        paint.strokeWidth = 0f
        paint.shader = null
        when (HudStyle.of(element.style)) {
            HudStyle.Normal -> {
                paint.color = LenixUi.withAlpha(LenixUi.shadowSolid, (alpha * 0.66f).toInt())
                canvas.drawRoundRect(box, radius, radius, paint)
            }

            HudStyle.Glow -> {
                val halo = RectF(
                    box.left - 6f * density, box.top - 6f * density,
                    box.right + 6f * density, box.bottom + 6f * density,
                )
                paint.shader = RadialGradient(
                    box.centerX(), box.centerY(), halo.width() * 0.72f,
                    LenixUi.withAlpha(tone, (alpha * 0.6f).toInt()),
                    LenixUi.withAlpha(tone, 0),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRoundRect(halo, radius * 1.8f, radius * 1.8f, paint)
                paint.shader = null
                paint.color = LenixUi.withAlpha(LenixUi.shadowSolid, (alpha * 0.72f).toInt())
                canvas.drawRoundRect(box, radius, radius, paint)
            }

            HudStyle.Vanilla -> {
                paint.color = LenixUi.withAlpha(LenixUi.shadowSolid, (alpha * 0.62f).toInt())
                canvas.drawRoundRect(box, radius, radius, paint)
            }

            HudStyle.Outline -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.5f * density
                paint.shader = LinearGradient(
                    box.left, box.top, box.right, box.bottom,
                    LenixUi.withAlpha(tone, alpha), LenixUi.withAlpha(accent2, alpha),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRoundRect(box, radius, radius, paint)
                paint.shader = null
                paint.style = Paint.Style.FILL
            }

            HudStyle.Shadow -> {
                val drop = RectF(
                    box.left + 2f * density, box.top + 3f * density,
                    box.right + 2f * density, box.bottom + 3f * density,
                )
                paint.color = LenixUi.withAlpha(LenixUi.shadowSolid, (alpha * 0.55f).toInt())
                canvas.drawRoundRect(drop, radius, radius, paint)
                paint.color = LenixUi.withAlpha(LenixUi.hudBackdrop, alpha)
                canvas.drawRoundRect(box, radius, radius, paint)
            }

            HudStyle.Dark -> {
                paint.color = LenixUi.withAlpha(LenixUi.shadowSolid, alpha)
                canvas.drawRoundRect(box, radius, radius, paint)
            }

            HudStyle.Light -> {
                paint.color = LenixUi.withAlpha(LenixUi.hudTextPrimary, alpha)
                canvas.drawRoundRect(box, radius, radius, paint)
            }

            HudStyle.Rect -> {
                paint.color = LenixUi.withAlpha(LenixUi.shadowSolid, (alpha * 0.78f).toInt())
                canvas.drawRect(box, paint)
            }

            HudStyle.Modern -> {
                paint.color = LenixUi.withAlpha(LenixUi.shadowSolid, (alpha * 0.5f).toInt())
                canvas.drawRoundRect(box, radius, radius, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 0.8f * density
                paint.color = LenixUi.withAlpha(LenixUi.hudTextPrimary, (alpha * 0.5f).toInt())
                canvas.drawRoundRect(box, radius, radius, paint)
                paint.style = Paint.Style.FILL
            }

            HudStyle.Gradient -> {
                paint.shader = LinearGradient(
                    box.left, box.top, box.left, box.bottom,
                    LenixUi.withAlpha(tone, alpha), LenixUi.withAlpha(accent2, (alpha * 0.6f).toInt()),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRoundRect(box, radius, radius, paint)
                paint.shader = null
            }

            HudStyle.Text -> Unit
        }
    }

    /** Repinta sozinho enquanto houver arco-íris na tela. */
    private fun tickRainbow() {
        // Com o HUD escondido só o overlay de combo/hitbox desenha; não há
        // arco-íris para animar e o repaint a 25 Hz era desperdício.
        if (showElements && elements.any { it.rainbow && it.visible }) {
            postInvalidateDelayed(40L)
        }
    }

    private fun sizeFor(element: HudElement): Float =
        11.5f * density * scale * element.scale.coerceIn(0.4f, 4f)

    /** Caixa do componente na tela, para o editor se posicionar ao lado dele. */
    fun elementBounds(id: String): RectF? = bounds[id]

    override fun onDraw(canvas: Canvas) {
        bounds.clear()
        tickRainbow()
        if (showElements) {
            elements.forEach { element ->
                if (!element.visible) {
                    return@forEach
                }
                when (element.id) {
                    "graph" -> drawGraph(canvas, element)
                    "keystrokes" -> drawKeypad(canvas, element)
                    else -> drawReadout(canvas, element)
                }
            }
        }
        drawModOverlay(canvas)
        if (editMode) {
            drawGuides(canvas)
        }
    }

    /**
     * Combo, cooldown e mira ficam fora do layout: são estado de PvP, não
     * widgets que o usuário arrasta. O hitbox é um par de cantos no centro da
     * tela -- o jogo não expõe a caixa do alvo nesta build.
     */
    private fun drawModOverlay(canvas: Canvas) {
        val cx = width / 2f
        val size = 11.5f * density * scale
        val tint = if (color != 0) color else accent
        text.textAlign = Paint.Align.CENTER
        text.textSize = size
        text.color = LenixUi.withAlpha(tint, 240)
        text.setShadowLayer(2f, 0f, 1f, LenixUi.shadowSolid)
        var line = height * 0.14f
        if (combo > 0) {
            val suffix = if (comboMax > combo) "  MAX $comboMax" else ""
            canvas.drawText("COMBO $combo$suffix", cx, line, text)
            line += size * 1.3f
        }
        if (cooldown > 0.01f) {
            if (cooldownBar) {
                val barWidth = 120f * density * scale
                val barHeight = 5f * density * scale
                val left = cx - barWidth / 2f
                val top = line
                paint.style = Paint.Style.FILL
                paint.color = LenixUi.withAlpha(LenixUi.shadowSolid, 170)
                canvas.drawRoundRect(RectF(left, top, left + barWidth, top + barHeight), 3f, 3f, paint)
                paint.color = LenixUi.withAlpha(accent, 230)
                canvas.drawRoundRect(
                    RectF(left, top, left + barWidth * (cooldown / cooldownTotal).coerceIn(0f, 1f), top + barHeight),
                    3f, 3f, paint,
                )
            } else {
                canvas.drawText(String.format("CD %.1f", cooldown), cx, line + size, text)
            }
        }
        if (hitbox) {
            val half = hitboxSize * density * scale / 2f
            val arm = (half * 0.34f).coerceAtLeast(4f * density)
            val left = cx - half
            val right = cx + half
            val top = height / 2f - half
            val bottom = height / 2f + half
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f * density
            paint.color = LenixUi.withAlpha(tint, 220)
            canvas.drawLine(left, top, left + arm, top, paint)
            canvas.drawLine(left, top, left, top + arm, paint)
            canvas.drawLine(right, top, right - arm, top, paint)
            canvas.drawLine(right, top, right, top + arm, paint)
            canvas.drawLine(left, bottom, left + arm, bottom, paint)
            canvas.drawLine(left, bottom, left, bottom - arm, paint)
            canvas.drawLine(right, bottom, right - arm, bottom, paint)
            canvas.drawLine(right, bottom, right, bottom - arm, paint)
            paint.style = Paint.Style.FILL
        }
        text.textAlign = Paint.Align.LEFT
        text.clearShadowLayer()
    }

    /** Um leitor: caixa (opcional) e as linhas de texto. */
    private fun drawReadout(canvas: Canvas, element: HudElement) {
        val lines = linesFor(element)
        if (lines.isEmpty()) {
            return
        }
        text.textSize = sizeFor(element)
        val tint = tintOf(element)
        // Texto sempre cheio: a opacidade global escurece só o fundo, como no editor.
        val alpha = (element.opacity.coerceIn(0.2f, 1f) * 255).toInt()
        text.color = LenixUi.withAlpha(tint, alpha)
        text.setShadowLayer(2f, 0f, 1f, LenixUi.shadowSolid)
        val lineHeight = text.textSize * 1.25f
        val padding = 5f * density * scale
        var widest = 0f
        lines.forEach { widest = max(widest, text.measureText(it)) }
        val left = element.x * width
        val top = element.y * height
        val box = RectF(left, top, left + widest + padding * 2f, top + lines.size * lineHeight + padding)
        bounds[element.id] = box
        if (showBackground && element.background) {
            drawHudStyle(canvas, element, box)
        }
        val baseline = top + padding + text.textSize
        if (element.outline) {
            val strokePaint = Paint(text).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.2f * density
                color = LenixUi.shadowSolid
                clearShadowLayer()
            }
            lines.forEachIndexed { index, line ->
                canvas.drawText(line, left + padding, baseline + index * lineHeight, strokePaint)
            }
        }
        lines.forEachIndexed { index, line ->
            canvas.drawText(line, left + padding, baseline + index * lineHeight, text)
        }
    }

    /**
     * O teclado do HUD: as mesmas caixas de W A S D, Shift e Espaço, agora
     * dentro do desenho do HUD (posição, escala, estilo e cor do elemento).
     */
    private fun drawKeypad(canvas: Canvas, element: HudElement) {
        val factor = scale * element.scale.coerceIn(0.4f, 4f) * keysScale
        val unit = 25f * density * factor
        val gap = element.gap.coerceIn(0f, 12f) * density * factor
        val span = unit * 3f + gap * 2f
        val left = element.x * width
        val top = element.y * height
        val pad = RectF(left, top, left + span, top + span)
        bounds[element.id] = pad
        if (showBackground && element.background) {
            drawHudStyle(canvas, element, pad)
        }

        val boxes = Array(LenixKeys.CODES.size) { RectF() }
        boxes[0].set(left + (span - unit) / 2f, top, left + (span + unit) / 2f, top + unit)
        boxes[1].set(left, top + unit + gap, left + unit, top + unit * 2f + gap)
        boxes[2].set(left + unit + gap, top + unit + gap, left + unit * 2f + gap, top + unit * 2f + gap)
        boxes[3].set(left + (unit + gap) * 2f, top + unit + gap, left + (unit + gap) * 2f + unit, top + unit * 2f + gap)
        val bottom = top + (unit + gap) * 2f
        val shift = unit * 1.2f
        boxes[4].set(left, bottom, left + shift, bottom + unit)
        boxes[5].set(left + shift + gap, bottom, left + span, bottom + unit)

        // A opacidade do componente manda; o slider global só modula o piso.
        val alpha = (element.opacity.coerceIn(0.2f, 1f) * (0.55f + 0.45f * keysOpacity) * 255).toInt()
        val radius = element.radius.coerceIn(0f, 14f) * density * factor
        val tint = tintOf(element)
        val active = element.activeColor.takeIf { it != 0 }
            ?: keysActive.takeIf { it != 0 }
            ?: accent
        val idle = element.idleColor.takeIf { it != 0 }
            ?: keysIdle.takeIf { it != 0 }
            ?: LenixUi.keyIdle
        val showSpace = element.variant and 2 == 0
        val labels = element.variant and 1 == 0
        text.textAlign = Paint.Align.CENTER

        boxes.forEachIndexed { index, box ->
            if (index == 5 && !showSpace) {
                return@forEachIndexed
            }
            val down = keyPressed[index]
            paint.style = Paint.Style.FILL
            paint.shader = null
            paint.color = if (down) {
                LenixUi.withAlpha(active, alpha)
            } else {
                LenixUi.withAlpha(idle, (alpha * 0.72f).toInt())
            }
            canvas.drawRoundRect(box, radius, radius, paint)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (if (element.outline) 2f else 1f) * density
            paint.color = if (down) LenixUi.textOnAccent else LenixUi.withAlpha(tint, 120)
            if (element.outline) {
                paint.color = LenixUi.shadowSolid
            }
            canvas.drawRoundRect(box, radius, radius, paint)
            paint.style = Paint.Style.FILL

            if (labels) {
                text.textSize = (if (index == 4) 6.5f else 9f) * density * factor
                text.color = if (down) LenixUi.shadowSolid else tint
                text.setShadowLayer(2f, 0f, 1f, LenixUi.shadowSolid)
                val baseline = box.centerY() - (text.descent() + text.ascent()) / 2f
                canvas.drawText(LenixKeys.LABELS[index], box.centerX(), baseline, text)
            }
        }
        text.textAlign = Paint.Align.LEFT
    }

    /** O gráfico de tempo de quadro, amostras de 0 a 120 ms. */
    private fun drawGraph(canvas: Canvas, element: HudElement) {
        val boxHeight = (20f + element.detail.coerceIn(1, 4) * 10f) * density * scale * element.scale
        val box = RectF(
            element.x * width,
            element.y * height,
            element.x * width + 150f * density * scale * element.scale,
            element.y * height + boxHeight,
        )
        bounds[element.id] = box
        if (showBackground && element.background) {
            paint.color = LenixUi.withAlpha(
                LenixUi.hudBackdrop,
                (element.opacity.coerceIn(0.2f, 1f) * 255).toInt(),
            )
            canvas.drawRoundRect(box, 6f * density, 6f * density, paint)
        }
        if (samples.isEmpty()) {
            return
        }
        val peak = max(16.7f, samples.max())
        val reference = box.bottom - (16.7f / peak) * box.height()
        paint.color = LenixUi.hudLine
        paint.strokeWidth = 1f
        canvas.drawLine(box.left, reference, box.right, reference, paint)
        val bar = box.width() / MAX_SAMPLES
        paint.color = tintOf(element)
        if (element.variant == 1) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.4f * density
            var lastX = box.left
            var lastY = box.bottom - (samples.first() / peak) * box.height()
            samples.forEachIndexed { index, value ->
                val x = box.left + index * bar
                val y = box.bottom - (value / peak) * box.height()
                canvas.drawLine(lastX, lastY, x, y, paint)
                lastX = x
                lastY = y
            }
            paint.style = Paint.Style.FILL
        } else {
            samples.forEachIndexed { index, value ->
                val top = box.bottom - (value / peak) * box.height()
                canvas.drawRect(
                    box.left + index * bar,
                    top,
                    box.left + index * bar + bar * 0.7f,
                    box.bottom,
                    paint,
                )
            }
        }
    }

    /** No modo de mover, cada elemento ganha um contorno tracejado. */
    private fun drawGuides(canvas: Canvas) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * density
        paint.pathEffect = null
        bounds.forEach { (id, box) ->
            paint.color = if (id == selected) accent else LenixUi.withAlpha(accent, 200)
            paint.strokeWidth = if (id == selected) 2.5f * density else 1f * density
            canvas.drawRoundRect(box, 6f * density, 6f * density, paint)
        }
        paint.pathEffect = null
        paint.style = Paint.Style.FILL
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!editMode) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = bounds.entries.lastOrNull { it.value.contains(event.x, event.y) }
                    ?: return false
                dragged = hit.key
                grabX = event.x - hit.value.left
                grabY = event.y - hit.value.top
                moved = false
                selected = hit.key
                // Abre a folha já no toque: se o pai cancelar o UP, o editor ainda aparece.
                onPick?.invoke(hit.key)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val id = dragged ?: return false
                val element = elements.firstOrNull { it.id == id } ?: return false
                element.x = ((event.x - grabX) / width.coerceAtLeast(1)).coerceIn(0f, 0.98f)
                element.y = ((event.y - grabY) / height.coerceAtLeast(1)).coerceIn(0f, 0.98f)
                moved = true
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragged != null) {
                    val id = dragged
                    dragged = null
                    if (moved) onMoved?.invoke(elements)
                    invalidate()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private companion object {
        const val MAX_SAMPLES = 60
    }
}
