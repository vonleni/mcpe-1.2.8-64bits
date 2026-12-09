package dev.armbat

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Garante que a interface não volte a escrever cor literal espalhada.
 *
 * O plano `docs/PLAN-LENIX-UI.md` (UI-0) exige uma fonte única de cor:
 * `LenixUi`. Este teste percorre o código-fonte do app e falha quando encontra
 * `0xFF…`, `Color.rgb`, `Color.argb`, `Color.WHITE` ou `Color.BLACK` fora dos
 * arquivos permitidos.
 *
 * A lista de permitidos é curta e tem motivo:
 *
 * - `LenixUi.kt` — é a fonte dos tokens;
 * - `Launcher.kt`, `LauncherIcons.kt` e `LaunchScreen.kt` — arte do launcher em
 *   Compose: gradiente de céu, ícones 3D de bloco e splash. Aquilo é desenho de
 *   imagem, não cromo de interface; tokenizar cada tom de grama não ajuda
 *   ninguém.
 */
class ColorTokensTest {

    private val allowed = setOf(
        "LenixUi.kt",
        "Launcher.kt",
        "LauncherIcons.kt",
        "LaunchScreen.kt",
    )

    /**
     * Cor escrita à mão: ARGB com alfa `FF` ou um construtor de tom. Os
     * `0x00010000` de `GuestImage` são versões de GLES, não cor, e por isso o
     * padrão exige o alfa `FF` no começo.
     */
    private val literal = Regex(
        """0xF[Ff][0-9A-Fa-f]{6}\b|Color\.(rgb|argb|WHITE|BLACK)\b""",
    )

    @Test
    fun `nenhuma cor literal fora dos tokens`() {
        val source = sourceRoot()
        val offenders = mutableListOf<String>()
        source.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.name !in allowed }
            .forEach { file ->
                file.readLines().forEachIndexed { index, line ->
                    if (literal.containsMatchIn(line)) {
                        offenders += "${file.name}:${index + 1}: ${line.trim()}"
                    }
                }
            }
        assertTrue(
            "Cor literal fora de LenixUi.kt (use um token):\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    @Test
    fun `os tokens essenciais existem`() {
        val tokens = File(sourceRoot(), "dev/armbat/LenixUi.kt").readText()
        listOf(
            "val ACCENTS",
            "val textMain",
            "val textMuted",
            "val panel",
            "val card",
            "fun withAlpha",
        ).forEach { symbol ->
            assertTrue("LenixUi sem $symbol", tokens.contains(symbol))
        }
    }

    /** Acha `src/main/java` a partir do diretório de trabalho do teste. */
    private fun sourceRoot(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "src/main/java")
            if (File(candidate, "dev/armbat/LenixUi.kt").isFile) {
                return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("src/main/java não encontrado a partir de ${File(".").absolutePath}")
    }
}
