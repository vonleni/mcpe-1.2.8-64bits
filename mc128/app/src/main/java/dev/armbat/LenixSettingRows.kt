package dev.armbat

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * Fase 2: uma linha de módulo gerada pelo tipo do setting.
 *
 * O Glide monta o ClickGUI assim -- boolean vira switch, número vira slider,
 * modo vira combo, cor vira amostra. Aqui a mesma regra, com os widgets do
 * Lenix, para as telas de módulo deixarem de ser artesanais.
 */
object LenixSettingRows {

    fun view(
        context: Context,
        setting: LenixSetting,
        accent: Int,
        onChanged: () -> Unit = {},
    ): View = when (setting) {
        is LenixBoolSetting -> row(context, setting.label, setting.description) {
            toggle(context, setting.value, accent) { on ->
                setting.value = on
                onChanged()
            }
        }

        is LenixNumberSetting -> numberRow(context, setting, accent, onChanged)
        is LenixModeSetting -> modeRow(context, setting, accent, onChanged)
        is LenixColorSetting -> colorRow(context, setting, accent, onChanged)
        else -> row(context, setting.label, setting.summary())
    }

    /**
     * A tela inteira de um módulo: título, linhas tipadas, divisores e reset.
     *
     * É o que substitui as telas artesanais: o módulo só declara o grupo.
     */
    fun screen(
        context: Context,
        group: LenixSettingGroup,
        accent: Int,
        onChanged: () -> Unit = {},
    ): View {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14f), dp(context, 10f), dp(context, 14f), dp(context, 14f))
        }
        column.addView(TextView(context).apply {
            text = group.moduleId.uppercase()
            setTextColor(LenixUi.withAlpha(accent, 220))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            letterSpacing = 0.16f
            setPadding(0, 0, 0, dp(context, 4f))
        })
        group.items.forEachIndexed { index, setting ->
            if (index > 0) {
                column.addView(View(context).apply {
                    setBackgroundColor(LenixUi.withAlpha(LenixUi.textMain, 14))
                }, LinearLayout.LayoutParams(-1, dp(context, 1f)))
            }
            column.addView(view(context, setting, accent, onChanged))
        }
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 12f), 0, 0)
        }
        footer.addView(TextView(context).apply {
            text = "Padrão"
            setTextColor(LenixUi.withAlpha(LenixUi.textMain, 180))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 6f).toFloat()
                setColor(LenixUi.withAlpha(LenixUi.textMain, 12))
            }
            setPadding(dp(context, 9f), dp(context, 5f), dp(context, 9f), dp(context, 5f))
            isClickable = true
            setOnClickListener {
                group.reset()
                onChanged()
            }
        })
        footer.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        footer.addView(TextView(context).apply {
            text = if (group.isDefault()) "padrão" else "alterado"
            setTextColor(LenixUi.withAlpha(LenixUi.textMain, 120))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
        })
        column.addView(footer)
        return column
    }

    private fun numberRow(
        context: Context,
        setting: LenixNumberSetting,
        accent: Int,
        onChanged: () -> Unit,
    ): View {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 7f), 0, dp(context, 7f))
        }
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(label(context, setting.label), LinearLayout.LayoutParams(0, -2, 1f))
        val value = TextView(context).apply {
            text = setting.summary()
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        }
        head.addView(value)
        column.addView(head)
        val bar = SeekBar(context).apply {
            max = 100
            progress = (((setting.value - setting.min) / (setting.max - setting.min)) * 100f)
                .toInt().coerceIn(0, 100)
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val raw = setting.min + (setting.max - setting.min) * progress / 100f
                    setting.value = if (setting.step >= 1f) {
                        (Math.round(raw / setting.step) * setting.step).coerceIn(setting.min, setting.max)
                    } else {
                        raw.coerceIn(setting.min, setting.max)
                    }
                    value.text = setting.summary()
                    onChanged()
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        }
        column.addView(bar, LinearLayout.LayoutParams(-1, dp(context, 26f)))
        return column
    }

    private fun modeRow(
        context: Context,
        setting: LenixModeSetting,
        accent: Int,
        onChanged: () -> Unit,
    ): View {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 7f), 0, dp(context, 7f))
        }
        column.addView(label(context, setting.label))
        val track = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(context, 5f), 0, 0)
        }
        setting.modes.forEachIndexed { index, mode ->
            val on = setting.index == index
            track.addView(TextView(context).apply {
                text = mode
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                setTextColor(if (on) LenixUi.textOnAccent else LenixUi.withAlpha(LenixUi.textMain, 200))
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 6f).toFloat()
                    setColor(if (on) accent else LenixUi.withAlpha(LenixUi.textMain, 12))
                }
                setPadding(dp(context, 8f), dp(context, 4f), dp(context, 8f), dp(context, 4f))
                isClickable = true
                setOnClickListener {
                    setting.index = index
                    onChanged()
                }
            }, LinearLayout.LayoutParams(-2, -2).apply {
                rightMargin = dp(context, 5f)
            })
        }
        column.addView(track)
        return column
    }

    private fun colorRow(
        context: Context,
        setting: LenixColorSetting,
        accent: Int,
        onChanged: () -> Unit,
    ): View {
        val palette = listOf(0, accent) + LenixUi.GRADIENTS.flatMap { it.second.asList() }
        return row(context, setting.label, setting.summary()) {
            TextView(context).apply {
                text = setting.summary()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                setTextColor(LenixUi.withAlpha(LenixUi.textMain, 220))
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 6f).toFloat()
                    setColor(LenixUi.withAlpha(setting.value.takeIf { it != 0 } ?: accent, 200))
                }
                setPadding(dp(context, 9f), dp(context, 5f), dp(context, 9f), dp(context, 5f))
                isClickable = true
                setOnClickListener {
                    val next = (palette.indexOf(setting.value) + 1).mod(palette.size)
                    setting.value = palette[next]
                    onChanged()
                }
            }
        }
    }

    private fun row(
        context: Context,
        title: String,
        description: String,
        trailing: (Context.() -> View)? = null,
    ): View {
        val line = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 7f), 0, dp(context, 7f))
        }
        val text = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        text.addView(TextView(context).apply {
            this.text = title
            setTextColor(LenixUi.textMain)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        })
        if (description.isNotBlank()) {
            text.addView(TextView(context).apply {
                this.text = description
                setTextColor(LenixUi.withAlpha(LenixUi.textMain, 150))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            })
        }
        line.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        if (trailing != null) {
            line.addView(trailing.invoke(context))
        }
        return line
    }

    private fun label(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(LenixUi.textMain)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
    }

    private fun toggle(context: Context, initial: Boolean, accent: Int, onChange: (Boolean) -> Unit): View {
        var on = initial
        val pill = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            setPadding(dp(context, 10f), dp(context, 5f), dp(context, 10f), dp(context, 5f))
            isClickable = true
            fun paint() {
                text = if (on) "ON" else "OFF"
                setTextColor(if (on) LenixUi.textOnAccent else LenixUi.withAlpha(LenixUi.textMain, 200))
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 7f).toFloat()
                    setColor(if (on) accent else LenixUi.withAlpha(LenixUi.textMain, 14))
                }
            }
            paint()
            setOnClickListener {
                on = !on
                paint()
                onChange(on)
            }
        }
        return pill
    }

    private fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
