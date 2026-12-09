package dev.armbat

import android.graphics.Color

/**
 * Os tokens visuais do Lenix: cor, espaço, raio e tipo num lugar só.
 *
 * Nenhum arquivo de interface escreve literal de cor. A regra é verificada por
 * `ColorTokensTest`, que falha a build quando um `0xFF…`, `Color.rgb`,
 * `Color.argb` ou `Color.WHITE` aparece fora daqui (arte do launcher à parte).
 *
 * As cores neutras vêm de uma [LenixPalette]; o que não muda de tema -- o HUD
 * que fica **sobre o jogo** -- é global e mora no fim do arquivo. O destaque é
 * escolhido pelo jogador e tinge bordas e cartões por `LenixTheme`.
 */
object LenixUi {

    // ---- destaque ---------------------------------------------------------

    /** Cores de destaque oferecidas em Aparência. */
    val ACCENTS = intArrayOf(
        0xFF27A9E1.toInt(), // Mako (padrão do client de referência)
        0xFF3B82F6.toInt(), // azul
        0xFF14B8A6.toInt(), // verde-água
        0xFF22C55E.toInt(), // verde
        0xFFF59E0B.toInt(), // âmbar
        0xFFEF4444.toInt(), // vermelho
        0xFFA78BFA.toInt(), // lavanda
        0xFFE5E7EB.toInt(), // cinza
    )

    val ACCENT_NAMES = arrayOf("Mako", "Azul", "Verde-água", "Verde", "Âmbar", "Vermelho", "Lavanda", "Cinza")

    /** Destaque padrão; é o valor que a mira e o HUD comparam. */
    val accentDefault: Int = ACCENTS[0]

    // ---- tema -------------------------------------------------------------

    val THEME_NAMES = arrayOf("Mako", "Grafite", "Papel", "Neon")

    /** Paletas disponíveis, na ordem de [THEME_NAMES]. */
    private val PALETTES = arrayOf(Obsidiana, Grafite, Papel, Neon)

    /** Paleta ativa; trocada por `LenixTheme.applyTheme`. */
    var palette: LenixPalette = Obsidiana
        private set

    /** Aplica a paleta pelo índice salvo na configuração. */
    fun useTheme(index: Int) {
        palette = PALETTES[index.coerceIn(0, PALETTES.size - 1)]
    }

    fun themeName(index: Int): String = THEME_NAMES[index.coerceIn(0, THEME_NAMES.size - 1)]

    // ---- neutros da paleta ------------------------------------------------

    /** Fundo da folha do painel. */
    val panel: Int get() = palette.panel

    /** Fundo profundo, base do painel com a opacidade escolhida. */
    val panelDeep: Int get() = palette.panelDeep

    /** Fundo de cartão e campo. */
    val card: Int get() = palette.card

    /** Borda de cartão sobre o painel. */
    val cardLine: Int get() = palette.cardLine

    /** Preenchimento do cartão de grupo. */
    val cardFill: Int get() = palette.cardFill

    /** Preenchimento de chip e de aba inativa. */
    val fillGhost: Int get() = palette.fillGhost

    /** Preenchimento de chip ligado. */
    val fillLive: Int get() = palette.fillLive

    /** Preenchimento de botão neutro (fechar, seção). */
    val fillFaint: Int get() = palette.fillFaint

    /** Borda de amostra de cor em repouso. */
    val swatchLine: Int get() = palette.swatchLine

    /** Borda de amostra de cor selecionável. */
    val swatchLineOn: Int get() = palette.swatchLineOn

    /** Texto principal do painel. */
    val textMain: Int get() = palette.textMain

    /** Texto de apoio, descrição de linha. */
    val textMuted: Int get() = palette.textMuted

    /** Texto de apoio mais claro (rodapés, amostras). */
    val textSoft: Int get() = palette.textSoft

    /** Texto de maior contraste dentro do painel. */
    val textPrimary: Int get() = palette.textPrimary

    /** Texto sobre o destaque. */
    val textOnAccent: Int get() = palette.textOnAccent

    /** Título dentro do cartão de apresentação. */
    val heroTitle: Int get() = palette.heroTitle

    /** Texto de destaque dentro do cartão de apresentação. */
    val heroText: Int get() = palette.heroText

    /** Texto de apoio dentro do cartão de apresentação. */
    val heroTextDim: Int get() = palette.heroTextDim

    /** Dica do rodapé do cartão de apresentação. */
    val heroHint: Int get() = palette.heroHint

    /** Borda de chip ao vivo. */
    val okLine: Int get() = palette.okLine

    // ---- globais (não mudam de tema) --------------------------------------

    /**
     * O HUD fica **sobre o jogo**, não sobre o painel: o texto e o fundo dele
     * são os mesmos em qualquer tema, senão o Papel deixaria o HUD ilegível
     * num mundo escuro.
     */
    val hudTextPrimary: Int = Color.WHITE

    /** Fundo do HUD e das teclas sobre o jogo. */
    val hudBackdrop: Int = 0xFF06040E.toInt()

    /** Fundo de tecla solta (um tom acima do HUD). */
    val keyIdle: Int = 0xFF0C0A16.toInt()

    /** Linha de referência do gráfico e borda de tecla. */
    val hudLine: Int = Color.argb(70, 255, 255, 255)

    /** Borda clara sobre o destaque. */
    val onAccentBorder: Int = Color.argb(200, 255, 255, 255)

    /** Sombra suave do contorno da mira. */
    val shadow: Int = Color.argb(200, 0, 0, 0)

    /** Preto de sombra e de contorno do texto. */
    val shadowSolid: Int = Color.BLACK

    /** Vidro do menu de referência: `rgba(0x111317, 0.72)`. */
    val panelGlass: Int = 0xFF111317.toInt()

    /** Véu do menu: `rgba(0x08090C, 0.55)`. */
    val scrim: Int = 0xFF08090C.toInt()

    /** Item selecionado na rail: `0x2A2E35`. */
    val selected: Int = 0xFF2A2E35.toInt()

    /** Poço de campo (busca): preto a 28%. */
    val well: Int = Color.argb(72, 0, 0, 0)

    /** Texto de hover da referência. */
    val hoverText: Int = 0xFFFFA0.toInt()

    /** Véu preto atrás do jogo (barra de sistema, tela de erro). */
    val backdrop: Int = Color.BLACK

    /** Dourado do carregamento do container. */
    val gold: Int = 0xFFD8A657.toInt()

    /** Verde de valor lido com sucesso. */
    val okText: Int = 0xFF4ADE80.toInt()

    /** Verde de status ao vivo (chips, sonda armada). */
    val okSoft: Int = 0xFF86EFAC.toInt()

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

/** Um conjunto de tons neutros e de texto. O destaque fica fora: é do jogador. */
data class LenixPalette(
    val panel: Int,
    val panelDeep: Int,
    val card: Int,
    val cardLine: Int,
    val cardFill: Int,
    val fillGhost: Int,
    val fillLive: Int,
    val fillFaint: Int,
    val swatchLine: Int,
    val swatchLineOn: Int,
    val textMain: Int,
    val textMuted: Int,
    val textSoft: Int,
    val textPrimary: Int,
    val textOnAccent: Int,
    val heroTitle: Int,
    val heroText: Int,
    val heroTextDim: Int,
    val heroHint: Int,
    val okLine: Int,
)

/** Obsidiana: o escuro com veio roxo que o client já usava. É o padrão. */
private val Obsidiana = LenixPalette(
    panel = 0xFF111317.toInt(),
    panelDeep = 0xFF111317.toInt(),
    card = Color.argb(14, 255, 255, 255),
    cardLine = Color.argb(31, 255, 255, 255),
    cardFill = Color.argb(14, 255, 255, 255),
    fillGhost = Color.argb(25, 255, 255, 255),
    fillLive = Color.argb(56, 255, 255, 255),
    fillFaint = Color.argb(31, 255, 255, 255),
    swatchLine = Color.argb(48, 255, 255, 255),
    swatchLineOn = Color.argb(72, 255, 255, 255),
    textMain = 0xFFFFFFFF.toInt(),
    textMuted = Color.argb(199, 255, 255, 255),
    textSoft = Color.argb(230, 255, 255, 255),
    textPrimary = Color.WHITE,
    textOnAccent = Color.WHITE,
    heroTitle = 0xFFFFFFFF.toInt(),
    heroText = Color.argb(225, 255, 255, 255),
    heroTextDim = Color.argb(199, 255, 255, 255),
    heroHint = Color.argb(180, 255, 255, 255),
    okLine = Color.argb(90, 39, 169, 225),
)

/** Grafite: neutro frio, sem veio de cor. Para quem acha o roxo demais. */
private val Grafite = LenixPalette(
    panel = 0xFF101013.toInt(),
    panelDeep = 0xFF17171B.toInt(),
    card = 0xFF1C1C21.toInt(),
    cardLine = Color.argb(26, 255, 255, 255),
    cardFill = Color.argb(14, 255, 255, 255),
    fillGhost = Color.argb(12, 255, 255, 255),
    fillLive = Color.argb(24, 255, 255, 255),
    fillFaint = Color.argb(16, 255, 255, 255),
    swatchLine = Color.argb(56, 255, 255, 255),
    swatchLineOn = Color.argb(66, 255, 255, 255),
    textMain = 0xFFF2F2F5.toInt(),
    textMuted = Color.argb(150, 196, 196, 204),
    textSoft = Color.argb(170, 222, 222, 230),
    textPrimary = Color.WHITE,
    textOnAccent = Color.WHITE,
    heroTitle = 0xFFFAFAFC.toInt(),
    heroText = Color.argb(215, 214, 214, 226),
    heroTextDim = Color.argb(155, 190, 190, 202),
    heroHint = Color.argb(145, 186, 186, 198),
    okLine = Color.argb(70, 134, 239, 172),
)

/** Papel: claro, para jogar de dia com o painel aberto. O HUD continua escuro. */
private val Papel = LenixPalette(
    panel = 0xFFF5F3F8.toInt(),
    panelDeep = 0xFFFDFCFF.toInt(),
    card = 0xFFFFFFFF.toInt(),
    cardLine = Color.argb(26, 20, 16, 32),
    cardFill = Color.argb(14, 20, 16, 32),
    fillGhost = Color.argb(10, 20, 16, 32),
    fillLive = Color.argb(24, 20, 16, 32),
    fillFaint = Color.argb(16, 20, 16, 32),
    swatchLine = Color.argb(60, 20, 16, 32),
    swatchLineOn = Color.argb(80, 20, 16, 32),
    textMain = 0xFF1B1622.toInt(),
    textMuted = Color.argb(170, 84, 78, 102),
    textSoft = Color.argb(200, 64, 58, 82),
    textPrimary = 0xFF120F18.toInt(),
    textOnAccent = Color.WHITE,
    heroTitle = 0xFF1B1622.toInt(),
    heroText = Color.argb(220, 70, 62, 92),
    heroTextDim = Color.argb(190, 96, 88, 120),
    heroHint = Color.argb(170, 110, 102, 132),
    okLine = Color.argb(90, 34, 160, 90),
)

/** Neon: preto quase puro e bordas mais fortes, para ler rápido no escuro. */
private val Neon = LenixPalette(
    panel = 0xFF050508.toInt(),
    panelDeep = 0xFF0A0A12.toInt(),
    card = 0xFF0E0E16.toInt(),
    cardLine = Color.argb(34, 255, 255, 255),
    cardFill = Color.argb(20, 255, 255, 255),
    fillGhost = Color.argb(16, 255, 255, 255),
    fillLive = Color.argb(30, 255, 255, 255),
    fillFaint = Color.argb(22, 255, 255, 255),
    swatchLine = Color.argb(70, 255, 255, 255),
    swatchLineOn = Color.argb(90, 255, 255, 255),
    textMain = 0xFFFFFFFF.toInt(),
    textMuted = Color.argb(165, 206, 206, 220),
    textSoft = Color.argb(190, 236, 236, 246),
    textPrimary = Color.WHITE,
    textOnAccent = Color.WHITE,
    heroTitle = 0xFFFFFFFF.toInt(),
    heroText = Color.argb(230, 230, 230, 250),
    heroTextDim = Color.argb(180, 200, 200, 222),
    heroHint = Color.argb(170, 196, 196, 218),
    okLine = Color.argb(80, 134, 239, 172),
)
