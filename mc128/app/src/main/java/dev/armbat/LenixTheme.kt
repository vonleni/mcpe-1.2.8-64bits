package dev.armbat

import android.graphics.Color

/**
 * O tema aplicado: destaque resolvido e as variações que a interface usa.
 *
 * `LenixUi` guarda os tons crus; aqui eles viram o que a tela pede na hora --
 * destaque escolhido, texto do HUD e painel com a opacidade da configuração.
 * Quando os temas da fase UI-5 entrarem, é este objeto que muda de conteúdo, e
 * nenhuma tela precisa saber disso.
 */
object LenixTheme {

    /** Aplica a paleta do tema salvo. Chamado ao abrir e ao trocar tema. */
    fun applyTheme(config: Lenix.Config) {
        LenixUi.useTheme(config.theme)
    }

    /** Borda de cartão tingida pelo destaque. */
    fun accentEdge(accent: Int): Int = LenixUi.withAlpha(accent, 26)

    /** Divisor entre linhas do cartão, tingido pelo destaque. */
    fun divider(accent: Int): Int = LenixUi.withAlpha(accent, 28)

    /** Fundo do cartão de apresentação, tingido pelo destaque. */
    fun heroFill(accent: Int): Int = LenixUi.withAlpha(accent, 40)

    /** O tema de interface: fundo, fundo claro, texto principal e texto suave. */
    fun theme(config: Lenix.Config): IntArray =
        LenixUi.UI_THEMES.getOrNull(config.uiTheme)?.second
            ?: LenixUi.UI_THEMES[0].second

    fun textPrimary(config: Lenix.Config): Int = theme(config)[2]

    /** Fundo dos cartões e chips: o segundo tom do tema. */
    fun card(config: Lenix.Config): Int = LenixUi.withAlpha(theme(config)[1], 235)

    fun textMuted(config: Lenix.Config): Int = theme(config)[3]

    /** O gradiente escolhido; -1 significa "matiz livre". */
    private fun gradient(config: Lenix.Config): IntArray? =
        LenixUi.GRADIENTS.getOrNull(config.accentPreset)?.second

    /** O destaque escolhido em Aparência (gradiente do Glide ou matiz livre). */
    fun accent(config: Lenix.Config): Int =
        gradient(config)?.get(0) ?: LenixUi.hsl(config.hue.coerceIn(0, 360))

    /** O segundo tom do gradiente; matiz + 35 quando é matiz livre. */
    fun accent2(config: Lenix.Config): Int =
        gradient(config)?.get(1) ?: LenixUi.hsl((config.hue.coerceIn(0, 360) + 35) % 360)

    /** Raio da janela: 0 retos, 1 médios, 2 suaves. */
    fun radius(config: Lenix.Config): Float = when (config.panelRadius) {
        0 -> 7f
        2 -> 24f
        else -> 16f
    }

    /** O destaque escurecido, para o estado pressionado. */
    fun press(accent: Int): Int = darken(accent, 0.90f)

    /** O destaque a 16% de alfa, fundo de chip ativo. */
    fun soft(accent: Int): Int = LenixUi.withAlpha(accent, 0x29)

    /** O destaque a 24% de alfa, anel de foco. */
    fun glow(accent: Int): Int = LenixUi.withAlpha(accent, 0x3D)

    /**
     * A cor do texto do HUD.
     *
     * `hudColor` é um índice escolhido na aba HUD; o tom 0 é branco puro e o 1
     * segue o destaque, para que trocar o accent não deixe o HUD com a cor
     * antiga.
     */
    fun hudText(config: Lenix.Config, accent: Int): Int = when (config.hudColor) {
        1 -> accent
        2 -> LenixUi.okText
        3 -> LenixUi.warnText
        else -> LenixUi.hudTextPrimary
    }

    /** O painel com a opacidade que a aba Aparência escolhe. */
    fun panelColor(config: Lenix.Config): Int =
        LenixUi.withAlpha(
            theme(config)[0],
            (config.panelOpacity.coerceIn(0.55f, 1f) * 255).toInt(),
        )

    /** Escurece um tom por um fator, mantendo o alfa. */
    fun darken(color: Int, factor: Float): Int =
        LenixUi.withAlpha(
            color,
            (Color.alpha(color) * factor).toInt(),
        )
}
