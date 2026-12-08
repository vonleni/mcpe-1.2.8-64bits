package dev.armbat

import android.content.Context
import java.io.File

/**
 * Instala o mapa de símbolos do jogo no container.
 *
 * O mapa vem como asset (`lenix/minecraft-1.2.8.json`, gerado por
 * `tools/symbols/export_from_elf.py` a partir do `libminecraftpe.so`) e é copiado
 * para o cache porque o lado nativo lê um caminho, não um stream de assets. Uma
 * vez por processo: a lista não muda enquanto o jogo roda.
 *
 * A versão passada é a do arquivo que o mapa descreve. Se o jogo instalado não
 * for essa, o runtime recusa o mapa inteiro em vez de aplicar deslocamentos de
 * outro build -- um salto para o meio de uma instrução qualquer é pior que um
 * mod desligado.
 */
object LenixHooks {

    /** Versão do `libminecraftpe.so` de onde o mapa foi extraído. */
    const val GAME_VERSION = "1.2.8.0"

    private const val ASSET = "lenix/minecraft-1.2.8.json"

    /** Nome do ponteiro capturado: `this` de todo tick do jogador local. */
    const val LOCAL_PLAYER = "LocalPlayer"

    private const val NORMAL_TICK = "_ZN11LocalPlayer10normalTickEv"
    private const val GET_HEALTH = "_ZNK3Mob9getHealthEv"

    /** Nome da sonda de vida; o HUD lê por aqui. */
    const val HEALTH = "vida"

    @Volatile
    private var installed = false

    /** Vida atual lida do jogo; NaN enquanto o jogo não chamou a função. */
    fun health(): Float = if (installed) GuestNatives.capturedFloat(HEALTH) else Float.NaN

    fun install(context: Context): Int {
        if (installed) {
            return -1
        }
        installed = true
        return runCatching {
            val file = File(context.cacheDir, "minecraft-${GAME_VERSION}.json")
            context.assets.open(ASSET).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val count = GuestNatives.loadHooks(file.absolutePath, GAME_VERSION)
            ArmbatLog.i("Armbat", "lenix: mapa de símbolos $GAME_VERSION -> $count funções")
            if (count > 0) {
                val target = GuestNatives.captureThis(LOCAL_PLAYER, NORMAL_TICK)
                ArmbatLog.i(
                    "Armbat",
                    if (target != 0) {
                        "lenix: captura do jogador armada em 0x${Integer.toHexString(target)}"
                    } else {
                        "lenix: captura do jogador recusada (ver log do container)"
                    },
                )
            }
            if (count > 0) {
                val cell = GuestNatives.probeValue(HEALTH, NORMAL_TICK, GET_HEALTH)
                ArmbatLog.i(
                    "Armbat",
                    if (cell != 0) {
                        "lenix: sonda de vida armada (célula 0x${Integer.toHexString(cell)})"
                    } else {
                        "lenix: sonda de vida indisponível (ver log do container)"
                    },
                )
            }
            count
        }.getOrElse {
            ArmbatLog.w("Armbat", "lenix: mapa de símbolos não instalado: $it")
            -1
        }
    }
}
