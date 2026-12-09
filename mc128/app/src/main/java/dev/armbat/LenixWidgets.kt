package dev.armbat

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Os widgets do painel, desenhados aqui e não pelo tema do sistema.
 *
 * `Switch` e `SeekBar` do Android trazem o visual de Configurações e ignoram
 * metade dos tokens (trilho, thumb, altura, canto). Estes três desenham com
 * `LenixUi` e têm a medida do plano: interruptor 40×22, slider 44 de altura com
 * trilho de 3, aba em pílula.
 *
 * A animação não mora aqui ainda: ela entra na fase UI-4, centralizada no
 * `HudAnimator`, para não espalhar `ValueAnimator` por widget.
 */

/** Caminho e bolinha do interruptor, 40×22 dp. */
class LenixSwitch(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Cor do trilho ligado. */
    var accent: Int = LenixUi.accentDefault
        set(value) {
            field = value
            invalidate()
        }

    var isOn: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                moveTo(if (value) 1f else 0f)
            }
        }

    /** Posição da bolinha: 0 à esquerda, 1 à direita. */
    private var position = 0f
    private var animator: ValueAnimator? = null

    /**
     * Move a bolinha. Sem layout ainda (a linha acabou de ser montada) ou com
     * movimento reduzido, ela já nasce no lugar certo.
     */
    private fun moveTo(target: Float) {
        animator?.cancel()
        if (!isLaidOut || !LenixMotion.enabled()) {
            position = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(position, target).apply {
            duration = LenixMotion.base
            interpolator = LenixMotion.standard
            addUpdateListener {
                position = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** Chamado quando o jogador toca no interruptor. */
    var onChange: ((Boolean) -> Unit)? = null

    init {
        isClickable = true
        contentDescription = "interruptor"
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((40f * density).roundToInt(), (22f * density).roundToInt())
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isPressed = true
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                isPressed = false
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                invalidate()
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        isOn = !isOn
        onChange?.invoke(isOn)
        return super.performClick()
    }

    override fun onDraw(canvas: Canvas) {
        val height = this.height.toFloat()
        val radius = height / 2f
        paint.color = when {
            isOn -> accent
            isPressed -> LenixUi.withAlpha(LenixUi.textMuted, 80)
            else -> LenixUi.withAlpha(LenixUi.textMuted, 56)
        }
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height, radius, radius, paint)

        val thumb = (18f * density).coerceAtMost(height - 2f * density)
        val centerX = radius + position * (width - 2f * radius)
        paint.color = if (isOn) LenixUi.textOnAccent else LenixUi.textSoft
        canvas.drawCircle(centerX, radius, thumb / 2f, paint)
    }
}

/** Trilho fino com bolinha, 44 dp de altura para o dedo. */
class LenixSlider(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    var accent: Int = LenixUi.accentDefault
        set(value) {
            field = value
            invalidate()
        }

    /** Posição de 0 a 1. */
    var fraction: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    /** Chamado a cada movimento do dedo. */
    var onChange: ((Float) -> Unit)? = null

    /** Chamado quando o dedo solta. */
    var onCommit: ((Float) -> Unit)? = null

    /** 0 solto, 1 pressionado: a bolinha respira sob o dedo. */
    private var press = 0f

    private fun animatePress(target: Float) {
        if (!LenixMotion.enabled()) {
            press = target
            invalidate()
            return
        }
        ValueAnimator.ofFloat(press, target).apply {
            duration = LenixMotion.tap
            addUpdateListener {
                press = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    init {
        isClickable = true
        contentDescription = "controle deslizante"
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            (44f * density).roundToInt(),
        )
    }

    private fun fractionAt(x: Float): Float =
        if (width <= 0) 0f else (x / width).coerceIn(0f, 1f)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // O slider anda na horizontal, a folha rola na vertical: o dedo
                // no trilho manda, e o ScrollView não rouba o gesto.
                parent?.requestDisallowInterceptTouchEvent(true)
                animatePress(1f)
                fraction = fractionAt(event.x)
                onChange?.invoke(fraction)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                fraction = fractionAt(event.x)
                onChange?.invoke(fraction)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                animatePress(0f)
                onCommit?.invoke(fraction)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val centerY = height / 2f
        val track = 3f * density
        val radius = track / 2f
        paint.color = LenixUi.withAlpha(LenixUi.textMuted, 60)
        canvas.drawRoundRect(0f, centerY - radius, width.toFloat(), centerY + radius, radius, radius, paint)

        val thumbRadius = 7f * density * (1f + 0.10f * press)
        val centerX = thumbRadius + fraction * (width - 2f * thumbRadius)
        paint.color = accent
        canvas.drawRoundRect(0f, centerY - radius, centerX, centerY + radius, radius, radius, paint)
        canvas.drawCircle(centerX, centerY, thumbRadius, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f * density
        paint.color = LenixUi.panel
        canvas.drawCircle(centerX, centerY, thumbRadius, paint)
        paint.style = Paint.Style.FILL
    }
}

/** Faixa de abas em pílula, rolável na horizontal. */
class LenixSegBar(context: Context) : HorizontalScrollView(context) {

    private val density = resources.displayMetrics.density
    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private var names: List<String> = emptyList()

    /** Índice da aba atual. */
    var selected: Int = 0
        private set

    /** Cor da pílula. */
    var accent: Int = LenixUi.accentDefault
        set(value) {
            field = value
            rebuild()
        }

    /** Chamado quando o jogador troca de aba. */
    var onSelect: ((Int) -> Unit)? = null

    init {
        isHorizontalScrollBarEnabled = false
        addView(row)
    }

    fun setItems(items: List<String>) {
        names = items
        rebuild()
    }

    /** Marca a aba sem disparar `onSelect` (usado ao remontar o topo). */
    fun setSelected(index: Int) {
        if (index == selected || index !in names.indices) {
            return
        }
        selected = index
        rebuild()
    }

    fun select(index: Int) {
        if (index == selected || index !in names.indices) {
            return
        }
        selected = index
        rebuild()
        onSelect?.invoke(index)
    }

    private fun rebuild() {
        row.removeAllViews()
        names.forEachIndexed { index, name ->
            val active = index == selected
            row.addView(
                TextView(context).apply {
                    text = name
                    gravity = Gravity.CENTER
                    setPadding(
                        (13f * density).roundToInt(),
                        (8f * density).roundToInt(),
                        (13f * density).roundToInt(),
                        (8f * density).roundToInt(),
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = android.graphics.Typeface.create(
                        android.graphics.Typeface.DEFAULT,
                        if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL,
                    )
                    setTextColor(if (active) LenixUi.textOnAccent else LenixUi.textMuted)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                        cornerRadius = 999f * density
                        setColor(if (active) accent else LenixUi.fillGhost)
                        setStroke((1f * density).roundToInt(), if (active) accent else LenixUi.cardLine)
                    }
                    isClickable = true
                    setOnClickListener { select(index) }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = (6f * density).roundToInt() },
            )
        }
    }
}
