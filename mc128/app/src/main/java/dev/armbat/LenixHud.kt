package dev.armbat

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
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
    val IDS = arrayOf("fps", "frame", "graph", "vida", "armadura", "extras")

    fun label(id: String): String = when (id) {
        "fps" -> "FPS"
        "frame" -> "Tempo de quadro"
        "graph" -> "Gráfico"
        "vida" -> "Vida"
        "armadura" -> "Armadura"
        else -> "Extras"
    }

    /** Lê o layout salvo ou monta um a partir da configuração antiga. */
    fun load(config: Lenix.Config): List<HudElement> {
        val saved = parse(config.hudLayout)
        return if (saved.isEmpty()) defaults(config) else saved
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
            ).joinToString(":")
        }

    private fun parse(raw: String): List<HudElement> {
        if (raw.isEmpty()) {
            return emptyList()
        }
        val parsed = raw.split(";").mapNotNull { line ->
            val part = line.split(":")
            if (part.size < 5 || part.size > 12) {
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
            )
        }
        // Um id que não existe mais (ou um elemento novo) não pode quebrar o
        // layout: os conhecidos ficam, o resto é descartado.
        return parsed.filter { it.id in IDS }
    }

    private fun defaults(config: Lenix.Config): List<HudElement> {
        val onRight = config.hudCorner == 1 || config.hudCorner == 3
        val onBottom = config.hudCorner == 2 || config.hudCorner == 3
        val baseX = if (config.hudX >= 0f) config.hudX else if (onRight) 0.72f else 0.02f
        val baseY = if (config.hudY >= 0f) config.hudY else if (onBottom) 0.68f else 0.03f
        val extrasOn = config.hudRam || config.hudCpu || config.hudTemp ||
            config.hudBattery || config.hudInfo || config.hudCompact
        var y = baseY
        fun next(step: Float): Float {
            val value = y
            y += step
            return value
        }
        return listOf(
            HudElement("fps", baseX, next(0.075f), visible = config.hudFps),
            HudElement("frame", baseX, next(0.075f), visible = config.hudFrame),
            HudElement("graph", baseX, next(0.13f), visible = config.hudGraph),
            HudElement("vida", baseX, next(0.075f)),
            HudElement("armadura", baseX, next(0.075f)),
            HudElement("extras", baseX, next(0.075f), visible = extrasOn),
        )
    }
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

    private var fps: Int? = null
    private var frameMs: Float? = null
    private var health = Float.NaN
    private var armor = -1
    private var extras: List<String> = emptyList()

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

    fun pushFrame(milliseconds: Float) {
        samples.addLast(milliseconds.coerceIn(0f, 120f))
        while (samples.size > MAX_SAMPLES) {
            samples.removeFirst()
        }
        invalidate()
    }

    private fun linesFor(id: String): List<String> = when (id) {
        "fps" -> listOfNotNull(fps?.let { "$it FPS" })
        "frame" -> listOfNotNull(frameMs?.let { String.format("%.1f MS", it) })
        "vida" -> if (health.isNaN()) emptyList() else listOf("HP ${String.format("%.0f", health)}")
        "armadura" -> if (armor < 0) emptyList() else listOf("ARM $armor")
        "extras" -> extras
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
        return android.graphics.Color.rgb(
            (android.graphics.Color.red(base) * v).toInt().coerceIn(0, 255),
            (android.graphics.Color.green(base) * v).toInt().coerceIn(0, 255),
            (android.graphics.Color.blue(base) * v).toInt().coerceIn(0, 255),
        )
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
                paint.shader = LinearGradient(
                    box.left, box.top, box.right, box.top,
                    LenixUi.withAlpha(tone, alpha), LenixUi.withAlpha(accent2, alpha),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRoundRect(box, radius, radius, paint)
                paint.shader = null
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
        if (elements.any { it.rainbow && it.visible }) {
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
        elements.forEach { element ->
            if (!element.visible) {
                return@forEach
            }
            if (element.id == "graph") {
                drawGraph(canvas, element)
            } else {
                drawReadout(canvas, element)
            }
        }
        if (editMode) {
            drawGuides(canvas)
        }
    }

    /** Um leitor: caixa (opcional) e as linhas de texto. */
    private fun drawReadout(canvas: Canvas, element: HudElement) {
        val lines = linesFor(element.id)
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

    /** O gráfico de tempo de quadro, amostras de 0 a 120 ms. */
    private fun drawGraph(canvas: Canvas, element: HudElement) {
        val box = RectF(
            element.x * width,
            element.y * height,
            element.x * width + 150f * density * scale * element.scale,
            element.y * height + 26f * density * scale * element.scale,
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

    /** No modo de mover, cada elemento ganha um contorno tracejado. */
    private fun drawGuides(canvas: Canvas) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * density
        paint.pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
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
