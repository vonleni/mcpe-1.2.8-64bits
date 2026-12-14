package dev.armbat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Os botões de toque dos mods, sobre o jogo.
 *
 * O celular não tem tecla: um mod que só liga pelo teclado fica inalcançável no
 * meio da partida. Cada botão é um círculo com o nome curto do mod, alterna o
 * estado ao toque e anda pela tela ao ser arrastado -- a posição fica salva por
 * mod, em fração da tela, para não depender da resolução.
 *
 * A view ocupa a tela inteira, mas devolve `false` quando o dedo não acertou um
 * botão: o toque segue para o jogo, e um botão não vira um bloqueio invisível.
 */
class LenixTouchKeys(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    /** Cor do destaque; os botões ligados usam ela no preenchimento. */
    var accent: Int = LenixUi.accentDefault
        set(value) {
            field = value
            invalidate()
        }

    /** Diâmetro em dp. */
    var size: Float = 52f
        set(value) {
            field = value.coerceIn(36f, 96f)
            layoutButtons()
        }

    /** Opacidade do fundo dos botões desligados. */
    var opacity: Float = 0.85f
        set(value) {
            field = value.coerceIn(0.3f, 1f)
            invalidate()
        }

    /** Quando falso (painel aberto), o toque nunca é consumido. */
    var interactive: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    /**
     * No editor o toque não alterna o mod: só arrasta o botão.
     *
     * O editor existe para escolher a posição; um toque que ligasse o mod no
     * meio da arrumação seria um efeito colateral invisível.
     */
    var editing: Boolean = false

    /** Mods cujo botão é de segurar: o estado vale enquanto o dedo está nele. */
    var holdIds: Set<String> = emptySet()

    var onToggle: ((String) -> Unit)? = null
    var isOn: ((String) -> Boolean)? = null
    var onMoved: ((String, Float, Float) -> Unit)? = null
    var onHold: ((String, Boolean) -> Unit)? = null

    /** Arrasto de um botão de segurar: (id, dx, dy) em pixels de tela. */
    var onHoldDrag: ((String, Float, Float) -> Unit)? = null

    private data class Key(
        val id: String,
        val label: String,
        var cx: Float = 0f,
        var cy: Float = 0f,
    )

    private val keys = mutableListOf<Key>()

    private var dragging: Key? = null
    private var holding: Key? = null

    /** O botão sob o dedo agora: dá o retorno visual do toque. */
    private var pressing: Key? = null
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var lastX = 0f
    private var lastY = 0f

    /** Nomes curtos: o círculo é pequeno e o nome completo não caberia. */
    private fun shortName(id: String): String = when (id) {
        "zoom" -> "ZOOM"
        "sprint" -> "SPRINT"
        "sneak" -> "SNEAK"
        "combo" -> "COMBO"
        "cooldown" -> "RECARGA"
        "hitbox" -> "HITBOX"
        "armour" -> "ARMAD."
        "freelook" -> "FREE"
        "thirdfront" -> "FRENTE"
        else -> id.uppercase()
    }

    private fun radius(): Float = size * density / 2f

    /** Relê quais mods têm botão e onde cada um mora. */
    fun refresh() {
        val before = keys.associateBy { it.id }
        keys.clear()
        for (mod in LenixMods.ALL) {
            if (!mod.ready || !LenixBinds.button(context, mod.id)) {
                continue
            }
            val key = Key(mod.id, shortName(mod.id))
            val saved = before[mod.id]
            if (saved != null) {
                key.cx = saved.cx
                key.cy = saved.cy
            }
            keys.add(key)
        }
        layoutButtons()
    }

    fun syncState() {
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutButtons()
    }

    /**
     * Onde cada botão fica. Posição salva vence; sem ela, a coluna desce pela
     * lateral esquerda, abaixo do meio, longe do polegar do movimento.
     */
    private fun layoutButtons() {
        if (width == 0 || height == 0) {
            return
        }
        val r = radius()
        val gap = 12f * density
        keys.forEachIndexed { index, key ->
            val savedX = LenixBinds.x(context, key.id)
            val savedY = LenixBinds.y(context, key.id)
            if (savedX >= 0f && savedY >= 0f) {
                key.cx = savedX * width
                key.cy = savedY * height
            } else {
                // Coluna à direita, abaixo do topo: longe do polegar do
                // movimento e do botão do menu. Três por coluna; a quarta
                // desce para a coluna da esquerda.
                val perColumn = 3
                val column = index / perColumn
                val row = index % perColumn
                if (key.id == "thirdfront") {
                    // O botão novo não pode nascer em cima dos que o jogador
                    // já arrastou para a direita; o canto superior esquerdo
                    // está livre e longe do polegar de movimento.
                    key.cx = r + 18f * density
                    key.cy = height * 0.30f
                } else {
                    key.cx = width - (r + 18f * density) - column * (2 * r + gap)
                    key.cy = height * 0.30f + row * (2 * r + gap)
                }
            }
            key.cx = key.cx.coerceIn(r, width - r)
            key.cy = key.cy.coerceIn(r, height - r)
        }
        invalidate()
    }

    private fun hit(x: Float, y: Float): Key? {
        val r = radius()
        return keys.firstOrNull { hypot(x - it.cx, y - it.cy) <= r * 1.25f }
    }

    /**
     * Se um toque neste ponto acerta um botão.
     *
     * A sobreposição usa isto para decidir, antes de encaminhar o evento, se o
     * dedo é dela ou do jogo -- e precisa ser exatamente a mesma conta do
     * [onTouchEvent], senão um dedo some entre os dois caminhos.
     */
    fun claims(x: Float, y: Float): Boolean = hit(x, y) != null

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive || keys.isEmpty()) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val key = hit(event.x, event.y) ?: return false
                dragging = key
                pressing = key
                downX = event.x
                downY = event.y
                moved = false
                invalidate()
                lastX = event.x
                lastY = event.y
                if (!editing && key.id in holdIds) {
                    holding = key
                    onHold?.invoke(key.id, true)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val key = dragging ?: return false
                // Botão de segurar funciona como analógico: o arrasto vira
                // olhar, não movimento do botão.
                if (key.id in holdIds && key === holding) {
                    onHoldDrag?.invoke(key.id, event.x - lastX, event.y - lastY)
                    lastX = event.x
                    lastY = event.y
                    moved = true
                    return true
                }
                if (!moved && hypot(event.x - downX, event.y - downY) > 6f * density) {
                    moved = true
                }
                // Botão de segurar não anda no jogo: o dedo está olhando, não
                // arrumando o botão. No editor ele anda como os outros.
                if (moved && (editing || key.id !in holdIds)) {
                    val r = radius()
                    key.cx = event.x.coerceIn(r, width - r)
                    key.cy = event.y.coerceIn(r, height - r)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val key = dragging ?: return false
                dragging = null
                pressing = null
                val held = holding
                holding = null
                if (held != null) {
                    onHold?.invoke(held.id, false)
                    invalidate()
                    return true
                }
                if (moved) {
                    onMoved?.invoke(key.id, key.cx / width, key.cy / height)
                } else if (!editing) {
                    onToggle?.invoke(key.id)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                pressing = null
                val held = holding
                holding = null
                if (held != null) {
                    onHold?.invoke(held.id, false)
                }
                dragging = null
                moved = false
                invalidate()
            }
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        if (keys.isEmpty()) {
            return
        }
        val r = radius()
        glyph.textSize = min(11f * density, r * 0.62f)
        val base = glyph.textSize
        for (key in keys) {
            // Nome comprido encolhe até caber no círculo, em vez de vazar.
            glyph.textSize = base
            while (glyph.measureText(key.label) > r * 1.7f && glyph.textSize > 7f * density) {
                glyph.textSize -= 0.5f * density
            }
            val on = isOn?.invoke(key.id) == true || holding === key
            val pressed = pressing === key || (dragging === key && moved) || holding === key
            // O anel engorda e o círculo encolhe um fio sob o dedo: o toque
            // responde na hora, mesmo antes de o mod alternar.
            ring.strokeWidth = if (pressed) 2.5f * density else 1.5f * density
            disc.color = if (on) {
                LenixUi.withAlpha(accent, (opacity * 255).roundToInt())
            } else {
                LenixUi.withAlpha(LenixUi.panelDeep, (opacity * 205).roundToInt())
            }
            if (pressed) {
                disc.color = LenixUi.withAlpha(accent, 120)
            }
            val radius = if (pressed && !on) r * 0.94f else r
            canvas.drawCircle(key.cx, key.cy, radius, disc)
            ring.color = if (on) accent else LenixUi.withAlpha(accent, 120)
            canvas.drawCircle(key.cx, key.cy, r - ring.strokeWidth / 2f, ring)
            glyph.color = if (on) LenixUi.textOnAccent else LenixUi.textMain
            val baseline = key.cy - (glyph.descent() + glyph.ascent()) / 2f
            canvas.drawText(key.label, key.cx, baseline, glyph)
        }
    }
}
