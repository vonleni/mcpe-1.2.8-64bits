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

    /**
     * Os temas de interface do Glide (`Theme`): fundo, fundo claro e duas
     * cores de texto. O índice escolhido em Aparência pinta o painel inteiro.
     */
    val UI_THEMES: List<Pair<String, IntArray>> = listOf(
        "Escuro" to intArrayOf(0xFF131314.toInt(), 0xFF222327.toInt(), 0xFFFFFFFF.toInt(), 0xFFEBEBEB.toInt()),
        "Claro" to intArrayOf(0xFFFEFEFE.toInt(), 0xFFEEEEEE.toInt(), 0xFF363636.toInt(), 0xFF6B7581.toInt()),
        "Azul escuro" to intArrayOf(0xFF161C29.toInt(), 0xFF1B2434.toInt(), 0xFF9DAFD3.toInt(), 0xFF7483A4.toInt()),
        "Meia-noite" to intArrayOf(0xFF2F363D.toInt(), 0xFF24292E.toInt(), 0xFFFFFFFF.toInt(), 0xFFEBEBEB.toInt()),
        "Roxo escuro" to intArrayOf(0xFF2C0E48.toInt(), 0xFF35185A.toInt(), 0xFFEAE2FC.toInt(), 0xFFC2BAD4.toInt()),
        "Mar" to intArrayOf(0xFFCBE0FF.toInt(), 0xFFBED8EE.toInt(), 0xFF202020.toInt(), 0xFF6A6A6A.toInt()),
        "Sakura" to intArrayOf(0xFFFFBFB2.toInt(), 0xFFFFDFE2.toInt(), 0xFF232323.toInt(), 0xFF505050.toInt()),
        "Catppuccin Mocha" to intArrayOf(0xFF313244.toInt(), 0xFF1E1E2E.toInt(), 0xFFCDD6F4.toInt(), 0xFFF5C2E7.toInt()),
        "Catppuccin Latte" to intArrayOf(0xFFE6E9EF.toInt(), 0xFFEFF1F5.toInt(), 0xFF4C4F69.toInt(), 0xFF8C8FA1.toInt()),
        "Twoot twoot" to intArrayOf(0xFF192834.toInt(), 0xFF14202B.toInt(), 0xFFFFFFFF.toInt(), 0xFF8899AB.toInt()),
        "California" to intArrayOf(0xFF161619.toInt(), 0xFF000000.toInt(), 0xFFE6E6E6.toInt(), 0xFF828282.toInt()),
        "Lavender" to intArrayOf(0xFFE4E5F1.toInt(), 0xFFFAFAFA.toInt(), 0xFF484B69.toInt(), 0xFF9394A5.toInt()),
        "Camellia" to intArrayOf(0xFF1E1F24.toInt(), 0xFF17181C.toInt(), 0xFFE4E5E7.toInt(), 0xFFFA3867.toInt()),
        "Terminal" to intArrayOf(0xFF070707.toInt(), 0xFF0C0C0C.toInt(), 0xFF216007.toInt(), 0xFF364900.toInt()),
        "Nord" to intArrayOf(0xFF3B4252.toInt(), 0xFF2E3440.toInt(), 0xFFECEFF4.toInt(), 0xFFD8DEE9.toInt()),
        "Gruvbox" to intArrayOf(0xFF3C3836.toInt(), 0xFF282828.toInt(), 0xFFEBDBB2.toInt(), 0xFFA89984.toInt()),
    )

    /**
     * Os gradientes de accent do Glide (`ColorManager`), cada um com dois tons.
     *
     * São trinta e oito paletas com nome, como "Amin", "Reef" ou "Sublime
     * Vivid": o primeiro tom pinta o accent, o segundo o `accent2` e as
     * sombras/glows do HUD.
     */
    val GRADIENTS: List<Pair<String, IntArray>> = listOf(
        "Default" to intArrayOf(0xFFAAFFA9.toInt(), 0xFF11FFBD.toInt()),
        "Evening Sunshine" to intArrayOf(0xFFB92B27.toInt(), 0xFF1565C0.toInt()),
        "Light Orange" to intArrayOf(0xFFFFB75E.toInt(), 0xFFED8F03.toInt()),
        "Reef" to intArrayOf(0xFF00D2FF.toInt(), 0xFF3A7BD5.toInt()),
        "Amin" to intArrayOf(0xFF8E2DE2.toInt(), 0xFF4A00E0.toInt()),
        "Magic" to intArrayOf(0xFF59C173.toInt(), 0xFF5D26C1.toInt()),
        "Mango Pulp" to intArrayOf(0xFFF09819.toInt(), 0xFFEDDE5D.toInt()),
        "Moon Purple" to intArrayOf(0xFF4E54C8.toInt(), 0xFF8F94FB.toInt()),
        "Aqualicious" to intArrayOf(0xFF50C9C3.toInt(), 0xFF96DEDA.toInt()),
        "Stripe" to intArrayOf(0xFF1FA2FF.toInt(), 0xFFA6FFCB.toInt()),
        "Shifter" to intArrayOf(0xFFBC4E9C.toInt(), 0xFFF80759.toInt()),
        "Quepal" to intArrayOf(0xFF11998E.toInt(), 0xFF38EF7D.toInt()),
        "Orca" to intArrayOf(0xFF44A08D.toInt(), 0xFF093637.toInt()),
        "Sublime Vivid" to intArrayOf(0xFFFC466B.toInt(), 0xFF3F5EFB.toInt()),
        "Moon Asteroid" to intArrayOf(0xFF0F2027.toInt(), 0xFF2C5364.toInt()),
        "Summer Dog" to intArrayOf(0xFFA8FF78.toInt(), 0xFF78FFD6.toInt()),
        "Pink Flavour" to intArrayOf(0xFF800080.toInt(), 0xFFFFC0CB.toInt()),
        "Sin City Red" to intArrayOf(0xFFED213A.toInt(), 0xFF93291E.toInt()),
        "Timber" to intArrayOf(0xFFFC00FF.toInt(), 0xFF00DBDE.toInt()),
        "Pinot Noir" to intArrayOf(0xFF4B6CB7.toInt(), 0xFF182848.toInt()),
        "Dirty Fog" to intArrayOf(0xFFB993D6.toInt(), 0xFF8CA6DB.toInt()),
        "Piglet" to intArrayOf(0xFFEE9CA7.toInt(), 0xFFFFDDE1.toInt()),
        "Little Leaf" to intArrayOf(0xFF76B852.toInt(), 0xFF8DC26F.toInt()),
        "Nelson" to intArrayOf(0xFFF2709C.toInt(), 0xFFFF9472.toInt()),
        "Turquoise Flow" to intArrayOf(0xFF136A8A.toInt(), 0xFF267871.toInt()),
        "Purplin" to intArrayOf(0xFF6A3093.toInt(), 0xFFA044FF.toInt()),
        "Martini" to intArrayOf(0xFFFDFC47.toInt(), 0xFF24FE41.toInt()),
        "SoundCloud" to intArrayOf(0xFFFE8C00.toInt(), 0xFFF83600.toInt()),
        "Inbox" to intArrayOf(0xFF457FCA.toInt(), 0xFF5691C8.toInt()),
        "Amethyst" to intArrayOf(0xFF9D50BB.toInt(), 0xFF6E48AA.toInt()),
        "Blush" to intArrayOf(0xFFB24592.toInt(), 0xFFF15F79.toInt()),
        "Mocha Rose" to intArrayOf(0xFFF5C2E7.toInt(), 0xFFF38BA8.toInt()),
        "Muted Ocean" to intArrayOf(0xFF83A598.toInt(), 0xFF458588.toInt()),
        "Algae" to intArrayOf(0xFF8EC07C.toInt(), 0xFF689D6A.toInt()),
        "Greys" to intArrayOf(0xFF8C8C8C.toInt(), 0xFFBDBDBD.toInt()),
        "Pandas" to intArrayOf(0xFFB6B6B6.toInt(), 0xFF363636.toInt()),
        "Flame" to intArrayOf(0xFFE00707.toInt(), 0xFFE0AF0F.toInt()),
    )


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
    val accentDefault: Int = 0xFF8B5CF6.toInt()

    /**
     * Cor do destaque a partir do matiz, como o slider da simulação:
     * HSL(h, 90%, 64%) no escuro e HSL(h, 80%, 50%) no tema claro.
     */
    fun hsl(hue: Int, light: Boolean = this.light): Int {
        val s = if (light) 0.80f else 0.90f
        val l = if (light) 0.50f else 0.64f
        val h = ((hue % 360) + 360) % 360
        val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
        val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
        val (r, g, b) = when ((h / 60).toInt()) {
            0 -> Triple(c, x, 0f)
            1 -> Triple(x, c, 0f)
            2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c)
            4 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val m = l - c / 2f
        return Color.rgb(
            ((r + m) * 255).toInt().coerceIn(0, 255),
            ((g + m) * 255).toInt().coerceIn(0, 255),
            ((b + m) * 255).toInt().coerceIn(0, 255),
        )
    }

    // ---- tema -------------------------------------------------------------

    val THEME_NAMES = arrayOf("Violeta", "Ametista", "Neon", "Void", "Lavanda")

    /** Se o tema é claro (Lavanda): inverte texto e véus. */
    var light: Boolean = false
        private set

    /** Paletas disponíveis, na ordem de [THEME_NAMES]. */
    private val PALETTES = arrayOf(Violeta, Ametista, Neon, Void, Lavanda)

    /** Paleta ativa; trocada por `LenixTheme.applyTheme`. */
    var palette: LenixPalette = Violeta
        private set

    /** Aplica a paleta pelo índice salvo na configuração. */
    fun useTheme(index: Int) {
        val safe = index.coerceIn(0, PALETTES.size - 1)
        palette = PALETTES[safe]
        light = safe == 4
    }

    /** Cor da bolinha do seletor de tema, por índice. */
    fun themeSwatch(index: Int): Int = when (index) {
        1 -> 0xFF3D1D5E.toInt()
        2 -> 0xFF2A1255.toInt()
        3 -> 0xFF23233A.toInt()
        4 -> 0xFFD9CCF5.toInt()
        else -> 0xFF2B1A4F.toInt()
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

    /** O mesmo tom multiplicado por [factor], preservando o alfa. */
    fun shade(color: Int, factor: Float): Int = Color.argb(
        Color.alpha(color),
        (Color.red(color) * factor).toInt().coerceIn(0, 255),
        (Color.green(color) * factor).toInt().coerceIn(0, 255),
        (Color.blue(color) * factor).toInt().coerceIn(0, 255),
    )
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
private val Violeta = LenixPalette(
    panel = 0xFF150D24.toInt(),
    panelDeep = 0xFF0C0714.toInt(),
    card = 0xFF1B1130.toInt(),
    cardLine = 0xFF2E1F4D.toInt(),
    cardFill = 0xFF1B1130.toInt(),
    fillGhost = 0x14F3ECFF,
    fillLive = 0x3D8B5CF6,
    fillFaint = 0x0FF3ECFF,
    swatchLine = 0x33A695C9,
    swatchLineOn = 0x66FFFFFF,
    textMain = 0xFFF3ECFF.toInt(),
    textMuted = 0xFFA695C9.toInt(),
    textSoft = 0xFFF3ECFF.toInt(),
    textPrimary = 0xFFFFFFFF.toInt(),
    textOnAccent = 0xFFFFFFFF.toInt(),
    heroTitle = 0xFFF3ECFF.toInt(),
    heroText = 0xFFF3ECFF.toInt(),
    heroTextDim = 0xFFA695C9.toInt(),
    heroHint = 0xFFA695C9.toInt(),
    okLine = 0x3D8B5CF6,
)

private val Ametista = Violeta.copy(
    panel = 0xFF1C0B2C.toInt(),
    panelDeep = 0xFF12061C.toInt(),
    card = 0xFF26113C.toInt(),
    cardLine = 0xFF3D1D5E.toInt(),
    cardFill = 0xFF26113C.toInt(),
)

private val Neon = Violeta.copy(
    panel = 0xFF0D0518.toInt(),
    panelDeep = 0xFF06020C.toInt(),
    card = 0xFF130826.toInt(),
    cardLine = 0xFF2A1255.toInt(),
    cardFill = 0xFF130826.toInt(),
)

private val Void = Violeta.copy(
    panel = 0xFF0B0B12.toInt(),
    panelDeep = 0xFF050508.toInt(),
    card = 0xFF111119.toInt(),
    cardLine = 0xFF23233A.toInt(),
    cardFill = 0xFF111119.toInt(),
)

private val Lavanda = LenixPalette(
    panel = 0xFFEBE3FF.toInt(),
    panelDeep = 0xFFF4EFFF.toInt(),
    card = 0xFFFBF8FF.toInt(),
    cardLine = 0xFFD9CCF5.toInt(),
    cardFill = 0xFFFBF8FF.toInt(),
    fillGhost = 0x14241640,
    fillLive = 0x3D8B5CF6,
    fillFaint = 0x0F241640,
    swatchLine = 0x33241640,
    swatchLineOn = 0x66241640,
    textMain = 0xFF241640.toInt(),
    textMuted = 0xFF6C5A96.toInt(),
    textSoft = 0xFF241640.toInt(),
    textPrimary = 0xFF241640.toInt(),
    textOnAccent = 0xFFFFFFFF.toInt(),
    heroTitle = 0xFF241640.toInt(),
    heroText = 0xFF241640.toInt(),
    heroTextDim = 0xFF6C5A96.toInt(),
    heroHint = 0xFF6C5A96.toInt(),
    okLine = 0x3D8B5CF6,
)






