package dev.armbat

import android.content.Context
import android.os.SystemClock
import java.io.File

/**
 * Instala o mapa de símbolos do jogo no container e arma a captura/vida/armadura.
 *
 * O mapa vem como asset (`lenix/minecraft-1.2.8.json`, gerado por
 * `tools/symbols/export_from_elf.py` a partir do `libminecraftpe.so`) e é copiado
 * para o cache porque o lado nativo lê um caminho, não um stream de assets.
 *
 * A instalação é uma máquina de estados, não um booleano: a imagem do jogo pode
 * ainda não estar carregada na primeira chamada, e um `installed = true` cedo
 * demais deixava o hook desligado até reiniciar o processo. Cada passo
 * (mapa -> captura -> sondas) avança quando consegue e tenta de novo, com
 * backoff, até `sonda_ok`.
 *
 * A versão comparada é a do APK que está rodando, não a constante do mapa: um
 * mapa de outro build aplica deslocamentos que caem no meio de instruções.
 */
object LenixHooks {

    /** Versão do `libminecraftpe.so` de onde o mapa foi extraído. */
    const val GAME_VERSION = "1.2.8.0"

    private const val ASSET = "lenix/minecraft-1.2.8.json"
    private const val PREFS = "lenix.client"

    /** Nome do ponteiro capturado: `this` de todo tick do jogador local. */
    const val LOCAL_PLAYER = "LocalPlayer"

    private const val NORMAL_TICK = "_ZN11LocalPlayer10normalTickEv"
    private const val GET_HEALTH = "_ZNK3Mob9getHealthEv"

    /** Nome da sonda de vida; o HUD lê por aqui. */
    const val HEALTH = "vida"

    private const val GET_ARMOR = "_ZN3Mob13getArmorValueEv"

    /** Nome da sonda de armadura. */
    const val ARMOR = "armadura"

    // Estados observáveis. "sem_tick" não é falha: o hook está armado e o jogo
    // simplesmente não chamou o alvo (pausado, menu, mundo não carregado).
    private const val NO_MAP = "sem_mapa"
    private const val MAP_OK = "mapa_ok"
    private const val CAPTURE_OK = "captura_ok"
    private const val PROBES_OK = "sonda_ok"
    private const val NO_TICK = "sem_tick"
    private const val DISARMED = "desarmado"

    private const val RETRY_MIN_MS = 250L
    private const val RETRY_MAX_MS = 30_000L
    private const val NO_TICK_MS = 5_000L

    /** O que o diagnóstico consegue afirmar, sem inventar valor. */
    data class HookStatus(
        val state: String = NO_MAP,
        val mapVersion: String = "",
        val symbols: Int = 0,
        val target: Int = 0,
        val captures: Int = 0,
        val probes: Int = 0,
        val reads: Long = 0,
        val sinceLastTickMs: Long = 0,
        val lastError: String = "",
    ) {
        val armed: Boolean get() = state == PROBES_OK || state == CAPTURE_OK || state == NO_TICK
    }

    /**
     * Versão do APK que está rodando, lida pelo launcher com
     * `getPackageArchiveInfo`. Vazia desliga o hook: sem saber a versão não há
     * como aceitar os offsets.
     */
    @Volatile
    var gameVersion: String = ""

    @Volatile
    private var current = HookStatus()

    @Volatile
    private var mapLoaded = false

    @Volatile
    private var capturesArmed = false

    @Volatile
    private var probesArmed = false

    /** `hooks.probe=false`: a captura fica armada, mas não há sonda para armar. */
    @Volatile
    private var probesOff = false

    private var mapSymbols = 0
    private var captureTarget = 0
    private var attempts = 0
    private var lastAttemptMs = 0L
    private var retryDelayMs = RETRY_MIN_MS
    private var lastWatchdogMs = 0L
    private var lastLog = ""

    /** Símbolos do mapa carregado; 0 quando não há mapa. */
    fun symbols(): Int = mapSymbols

    /**
     * Uma linha a cada cinco segundos com os contadores, enquanto as sondas
     * estiverem armadas. É a prova de vida no log: sem ela, um stub que nunca
     * é chamado e um stub que lê zero produzem o mesmo silêncio.
     */
    fun watchdog() {
        if (!probesArmed) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastWatchdogMs < 5000) return
        lastWatchdogMs = now
        status()
        log()
    }

    /** Fatos atuais do hook, para o diagnóstico e para o log. */
    fun status(): HookStatus {
        val counts = runCatching { GuestNatives.hookCaptureCounts() }.getOrNull()
        val reads = counts?.getOrNull(3) ?: 0
        val since = counts?.getOrNull(4) ?: 0
        val state = when {
            !mapLoaded -> NO_MAP
            probesArmed && since > NO_TICK_MS -> NO_TICK
            probesArmed -> PROBES_OK
            capturesArmed -> CAPTURE_OK
            else -> MAP_OK
        }
        current = HookStatus(
            state = state,
            mapVersion = runCatching { GuestNatives.hookMapVersion() }.getOrDefault(""),
            symbols = mapSymbols,
            target = captureTarget,
            captures = counts?.getOrNull(0)?.toInt() ?: 0,
            probes = counts?.getOrNull(1)?.toInt() ?: 0,
            reads = reads,
            sinceLastTickMs = since,
            lastError = current.lastError,
        )
        return current
    }

    /** Vida atual lida do jogo; NaN enquanto a sonda não estiver armada. */
    fun health(): Float =
        if (probesArmed) {
            // Mob::getHealth (1.2.8) devolve int em r0, não float em s0.
            runCatching { GuestNatives.capturedInt(HEALTH).toFloat() }.getOrDefault(Float.NaN)
        } else {
            Float.NaN
        }

    /** Pontos de armadura; -1 enquanto a sonda não estiver armada. */
    fun armor(): Int =
        if (probesArmed) {
            runCatching { GuestNatives.capturedInt(ARMOR) }.getOrDefault(-1)
        } else {
            -1
        }

    /**
     * Avança a instalação o quanto der. Idempotente: chamar de novo só tenta o
     * passo que falta, e respeita o backoff quando a tentativa anterior falhou.
     */
    @Synchronized
    fun install(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("hooks.arm", true)) {
            // Kill switch: desarma de verdade, devolvendo os prólogos originais.
            if (mapLoaded || capturesArmed || probesArmed) {
                runCatching { GuestNatives.clearGameCaptures() }
                mapLoaded = false
                capturesArmed = false
                probesArmed = false
                probesOff = false
                captureTarget = 0
                current = HookStatus(state = DISARMED, lastError = "hooks.arm=false")
                log()
            }
            return mapSymbols
        }

        if (probesArmed || probesOff) {
            return mapSymbols
        }

        val now = SystemClock.elapsedRealtime()
        if (attempts > 0 && now - lastAttemptMs < retryDelayMs) {
            return mapSymbols
        }
        lastAttemptMs = now
        attempts += 1
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(RETRY_MAX_MS)

        val version = normalizeVersion(gameVersion)
        if (version.isEmpty()) {
            fail(NO_MAP, "versão do jogo desconhecida; o mapa não foi aplicado")
            return mapSymbols
        }

        if (!mapLoaded) {
            val count = loadMap(context, version)
            if (count <= 0) {
                return mapSymbols
            }
            mapLoaded = true
            mapSymbols = count
            current = current.copy(state = MAP_OK, symbols = count, lastError = "")
        }

        if (!capturesArmed) {
            val target = runCatching { GuestNatives.captureThis(LOCAL_PLAYER, NORMAL_TICK) }
                .getOrDefault(0)
            if (target == 0) {
                fail(MAP_OK, captureError("captura do jogador recusada"))
                return mapSymbols
            }
            capturesArmed = true
            captureTarget = target
            // A câmera livre depende da célula do jogador, que só existe depois
            // da captura acima. Instalar aqui (e não no arranque) é o que faz o
            // stub ler um ponteiro válido a cada quadro.
            runCatching { GuestNatives.installFreelookCamera() }
            current = current.copy(target = target, state = CAPTURE_OK, lastError = "")
        }

        armProbes(prefs)
        log()
        return mapSymbols
    }

    /** Chamado pelo ticker do HUD: tenta os passos que faltam sem bloquear. */
    fun retryIfNeeded(context: Context) {
        if (!probesArmed && !probesOff) {
            install(context)
        }
    }

    /** Restaura os prólogos e solta as páginas; o próximo jogo arma do zero. */
    @Synchronized
    fun release() {
        runCatching { GuestNatives.clearGameCaptures() }
        LenixModRuntime.resetSupport()
        mapLoaded = false
        capturesArmed = false
        probesArmed = false
        mapSymbols = 0
        captureTarget = 0
        attempts = 0
        lastAttemptMs = 0L
        retryDelayMs = RETRY_MIN_MS
        current = HookStatus()
        lastLog = ""
    }

    private fun loadMap(context: Context, version: String): Int {
        val file = File(context.cacheDir, "minecraft-$GAME_VERSION.json")
        runCatching {
            context.assets.open(ASSET).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
        }.onFailure {
            fail(NO_MAP, "asset do mapa ilegível: $it")
            return 0
        }
        val count = runCatching { GuestNatives.loadHooks(file.absolutePath, version) }
            .getOrDefault(0)
        if (count <= 0) {
            fail(NO_MAP, captureError("mapa de símbolos não aceito"))
            return 0
        }
        return count
    }

    private fun armProbes(prefs: android.content.SharedPreferences) {
        // Sonda é o comportamento normal; as flags existem para desligar um
        // sinal quebrado sem desinstalar o client, não para esconder o padrão.
        val probes = prefs.getBoolean("hooks.probe", true)
        if (!probes) {
            probesOff = true
            probesArmed = false
            attempts = 0
            retryDelayMs = RETRY_MIN_MS
            current = current.copy(state = CAPTURE_OK, lastError = "sondas desligadas (hooks.probe=false)")
            return
        }
        val floatProbe = prefs.getBoolean("hooks.float", true)
        val armorCell = runCatching {
            GuestNatives.probeValue(ARMOR, NORMAL_TICK, GET_ARMOR, false)
        }.getOrDefault(0)
        val healthCell = if (floatProbe) {
            runCatching {
                GuestNatives.probeValue(HEALTH, NORMAL_TICK, GET_HEALTH, false)
            }.getOrDefault(0)
        } else {
            0
        }
        val armorOk = armorCell != 0
        val healthOk = !floatProbe || healthCell != 0
        if (!armorOk || !healthOk) {
            val which = when {
                !armorOk && !healthOk -> "vida e armadura"
                !armorOk -> "armadura"
                else -> "vida"
            }
            fail(CAPTURE_OK, captureError("sonda de $which recusada"))
            return
        }
        probesArmed = true
        attempts = 0
        retryDelayMs = RETRY_MIN_MS
        current = current.copy(state = PROBES_OK, lastError = "")
    }

    private fun captureError(fallback: String): String {
        val capture = runCatching { GuestNatives.hookCaptureError() }.getOrDefault("")
        if (capture.isNotBlank()) {
            return "$fallback: $capture"
        }
        val map = runCatching { GuestNatives.hookMapError() }.getOrDefault("")
        return if (map.isNotBlank()) "$fallback: $map" else fallback
    }

    private fun fail(state: String, reason: String) {
        current = current.copy(state = state, lastError = reason)
        log()
    }

    private fun log() {
        val line = captureError(current.lastError)
        val text = "${current.state} mapa=${current.mapVersion} símbolos=${current.symbols} " +
            "stubs=${current.captures} sondas=${current.probes} leituras=${current.reads} " +
            "erro=${line.ifBlank { "-" }}"
        if (text != lastLog) {
            lastLog = text
            ArmbatLog.i("Armbat", "lenix: hook $text")
        }
    }

    /**
     * "1.2.8" e "1.2.8.0" são a mesma versão; "1.2.8.1" não é. Normalizar só o
     * formato, nunca descartar o último componente: o mapa vale para um build.
     */
    private fun normalizeVersion(version: String): String {
        val parts = version.trim()
            .substringBefore('-')
            .substringBefore('+')
            .substringBefore(' ')
            .split('.')
        if (parts.isEmpty()) {
            return ""
        }
        val numbers = parts.map { it.toIntOrNull() ?: return "" }
        val padded = numbers.take(4) + List((4 - numbers.size).coerceAtLeast(0)) { 0 }
        return padded.joinToString(".")
    }
}
