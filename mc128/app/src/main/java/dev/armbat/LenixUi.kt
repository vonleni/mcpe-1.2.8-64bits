package dev.armbat

import android.graphics.Color

/**
 * Os tokens visuais do Lenix: cor, espaço, raio e tipo num lugar só.
 *
 * Nenhum arquivo de interface escreve literal de cor. A regra é verificada por
 * `ColorTokensTest`, que falha a build quando um `0xFF…`, `Color.rgb`,
 * `Color.argb` ou `Color.WHITE` aparece fora daqui (arte do launcher à parte).
 *
 * Os valores abaixo são exatamente os que a interface já usava: esta etapa troca
 * a origem, não o desenho. O redesenho em si é `docs/PLAN-LENIX-UI.md`.
 */
object LenixUi {

    // ---- destaque ---------------------------------------------------------

    /** Cores de destaque oferecidas em Aparência. */
    val ACCENTS = intArrayOf(
        0xFFA855F7.toInt(), // roxo
        0xFF7C3AED.toInt(), // violeta
        0xFFEC4899.toInt(), // rosa
        0xFF3B82F6.toInt(), // azul
        0xFF22C55E.toInt(), // verde
        0xFFF59E0B.toInt(), // âmbar
    )

    val ACCENT_NAMES = arrayOf("Roxo", "Violeta", "Rosa", "Azul", "Verde", "Âmbar")

    /** Destaque padrão; é o valor que a mira e o HUD comparam. */
    val accentDefault: Int = ACCENTS[0]

    // ---- neutros ----------------------------------------------------------

    /** Fundo da folha do painel. */
    val panel: Int = 0xFF0B0910.toInt()

    /** Fundo profundo, base do painel com a opacidade escolhida. */
    val panelDeep: Int = 0xFF120A26.toInt()

    /** Fundo de cartão e campo. */
    val card: Int = 0xFF16121E.toInt()

    /** Fundo do HUD e das teclas sobre o jogo. */
    val hudBackdrop: Int = 0xFF06040E.toInt()

    /** Fundo de tecla solta (um tom acima do HUD). */
    val keyIdle: Int = 0xFF0C0A16.toInt()

    /** Sombra suave do contorno da mira. */
    val shadow: Int = Color.argb(200, 0, 0, 0)

    /** Preto de sombra e de contorno do texto. */
    val shadowSolid: Int = Color.BLACK

    /** Véu preto atrás do jogo (barra de sistema, tela de erro). */
    val backdrop: Int = Color.BLACK

    // ---- texto ------------------------------------------------------------

    /** Texto principal do painel. */
    val textMain: Int = 0xFFF0ECFA.toInt()

    /** Texto de apoio, descrição de linha. */
    val textMuted: Int = Color.argb(150, 205, 195, 225)

    /** Texto de apoio mais claro (rodapés, amostras). */
    val textSoft: Int = Color.argb(170, 232, 221, 255)

    /** Texto sobre o destaque. */
    val textOnAccent: Int = Color.WHITE

    /** Texto branco puro, onde o HUD precisa do maior contraste. */
    val textPrimary: Int = Color.WHITE

    /** Dourado do carregamento do container. */
    val gold: Int = 0xFFD8A657.toInt()

    // ---- traços e preenchimentos -----------------------------------------

    /** Borda de cartão sobre o painel. */
    val cardLine: Int = Color.argb(28, 255, 255, 255)

    /** Preenchimento do cartão de grupo. */
    val cardFill: Int = Color.argb(16, 255, 255, 255)

    /** Preenchimento de chip e de aba inativa. */
    val fillGhost: Int = Color.argb(14, 255, 255, 255)

    /** Preenchimento de chip ligado. */
    val fillLive: Int = Color.argb(26, 255, 255, 255)

    /** Preenchimento de botão neutro (fechar, seção). */
    val fillFaint: Int = Color.argb(18, 255, 255, 255)

    /** Linha de referência do gráfico e borda de tecla. */
    val hudLine: Int = Color.argb(70, 255, 255, 255)

    /** Borda de amostra de cor em repouso. */
    val swatchLine: Int = Color.argb(60, 255, 255, 255)

    /** Borda de amostra de cor selecionável. */
    val swatchLineOn: Int = Color.argb(70, 255, 255, 255)

    /** Borda clara sobre o destaque. */
    val onAccentBorder: Int = Color.argb(200, 255, 255, 255)

    // ---- destaque aplicado ------------------------------------------------

    /** Borda de cartão tingida pelo destaque. */
    val accentEdge: Int = Color.argb(26, 168, 85, 247)

    /** Divisor entre linhas do cartão. */
    val divider: Int = Color.argb(28, 168, 85, 247)

    /** Fundo do cartão de apresentação (o "hero" do painel). */
    val heroFill: Int = Color.argb(40, 168, 85, 247)

    /** Título dentro do cartão de apresentação. */
    val heroTitle: Int = 0xFFF5F3FF.toInt()

    /** Texto de destaque dentro do cartão de apresentação. */
    val heroText: Int = Color.argb(215, 216, 180, 254)

    /** Texto de apoio dentro do cartão de apresentação. */
    val heroTextDim: Int = Color.argb(155, 196, 181, 253)

    /** Dica do rodapé do cartão de apresentação. */
    val heroHint: Int = Color.argb(145, 196, 181, 253)

    // ---- estado -----------------------------------------------------------

    /** Verde de valor lido com sucesso. */
    val okText: Int = 0xFF4ADE80.toInt()

    /** Verde de status ao vivo (chips, sonda armada). */
    val okSoft: Int = 0xFF86EFAC.toInt()

    /** Borda de chip ao vivo. */
    val okLine: Int = Color.argb(70, 134, 239, 172)

    /** Âmbar de atenção. */
    val warnText: Int = 0xFFFBBF24.toInt()

    /** Vermelho de erro. */
    val dangerText: Int = 0xFFF87171.toInt()

    /** Azul de dica e link. */
    val infoText: Int = 0xFF60A5FA.toInt()

    /** Preto da mira alternativa. */
    val crossDark: Int = 0xFF111111.toInt()

    // ---- medidas ----------------------------------------------------------

    /** Escala de espaço, em dp. */
    object Space {
        const val xs = 2f
        const val sm = 4f
        const val md = 8f
        const val lg = 12f
        const val xl = 16f
        const val xxl = 24f
        const val xxxl = 32f
    }

    /** Raios, em dp. */
    object Radius {
        const val bar = 4f
        const val chip = 6f
        const val card = 10f
        const val sheet = 14f
        const val pill = 999f
    }

    /** Alvo de toque mínimo, em dp. */
    const val touchTarget = 44

    // ---- utilidades -------------------------------------------------------

    /** O mesmo tom com outra transparência; substitui `Color.argb` no uso. */
    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
}
