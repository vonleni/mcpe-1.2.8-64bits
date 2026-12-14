package dev.armbat.mods

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.armbat.ArmbatLog
import dev.armbat.GuestNatives
import dev.armbat.GuestStorage
import dev.armbat.LenixHooks
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context as RhinoContext
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import java.io.File

/**
 * Host de mods no estilo ModPE. Ver docs/MODPE-PLAN.md.
 *
 * O guest nunca executa JavaScript: o hook só mantém contadores e células, e é
 * este objeto que lê o contador de `LocalPlayer::normalTick` na thread
 * principal e chama `modTick()` no ritmo real do jogo. Assim um script lento
 * atrasa o host, não a thread do guest, e nenhuma chamada ao jogo acontece fora
 * da thread dele.
 *
 * P0: `modTick`, `ModPE.log`, `print`, `Player.getHealth/getArmor`. Eventos e
 * classes das fases seguintes entram aqui, não em um segundo motor.
 */
object LenixScripts {

    private const val TICK_MS = 50L

    /** Teto por callback: um `while (true)` não pode congelar o app. */
    private const val BUDGET_NS = 250_000_000L

    /** Se o host ficou parado, não tenta "recuperar" centenas de ticks. */
    private const val MAX_TICKS_PER_POLL = 5L

    private val handler = Handler(Looper.getMainLooper())

    private class Mod(
        val name: String,
        val scope: ScriptableObject,
        val tick: Function?,
        var disabled: Boolean = false,
    )

    private val mods = ArrayList<Mod>()

    private var started = false
    private var loaded = false
    private var lastTicks = -1L
    private var supportInstalled = false
    private var supportMask = 0
    private var lastSupportTry = 0L
    private var lastStatusAt = 0L
    private var armed = false
    private var hookStatus: LenixHooks.HookStatus? = null
    private val lastEventCounts = HashMap<String, Long>()

    /** Eventos nativos e o nome da função exposta ao mod. */
    private val events = listOf(
        "selectItem" to "selectItem",
        "useItem" to "useItem",
        "attack" to "attack",
        "chat" to "chatHook",
    )

    /**
     * Contexto interpretado (contagem de instruções previsível), sem acesso a
     * classes Java: `initSafeStandardObjects` já tira `Packages`/`java`, e o
     * shutter nega qualquer nome que ainda tente passar por reflexão.
     */
    private val factory = object : ContextFactory() {
        @Volatile
        var deadlineNanos = 0L

        override fun makeContext(): RhinoContext {
            val cx = super.makeContext()
            cx.optimizationLevel = -1
            cx.instructionObserverThreshold = 10_000
            cx.setClassShutter(ClassShutter { false })
            return cx
        }

        override fun observeInstructionCount(cx: RhinoContext, instructionCount: Int) {
            val deadline = deadlineNanos
            if (deadline != 0L && System.nanoTime() > deadline) {
                throw RuntimeException("script passou de ${BUDGET_NS / 1_000_000} ms")
            }
        }
    }

    init {
        runCatching { ContextFactory.initGlobal(factory) }
            .onFailure { log("sem fábrica de contexto isolada: ${it.message}") }
    }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, TICK_MS)
        }
    }

    /** Carrega os mods (uma vez por processo) e começa a chamar `modTick`. */
    fun start(@Suppress("UNUSED_PARAMETER") context: Context) {
        if (!loaded) {
            load()
        }
        if (started) {
            return
        }
        started = true
        lastTicks = -1
        // Sem script não há modTick para chamar; manter um ticker de 50 ms
        // acordando a thread principal só gastava bateria.
        if (mods.isNotEmpty()) {
            handler.post(ticker)
        }
    }

    /** Para o ticker; os mods continuam carregados para o próximo mundo. */
    fun stop() {
        handler.removeCallbacks(ticker)
        started = false
        lastTicks = -1
        // O próximo guest nasce com contadores e stubs novos; guardar o estado
        // antigo faria os eventos parecerem atrasados ou já instalados.
        supportInstalled = false
        supportMask = 0
        lastSupportTry = 0L
        armed = false
        lastStatusAt = 0L
        hookStatus = null
        lastEventCounts.clear()
    }

    /** Recarrega do disco, descartando o estado dos mods atuais. */
    fun reload() {
        mods.clear()
        loaded = false
        load()
        lastTicks = -1
        handler.removeCallbacks(ticker)
        if (started && mods.isNotEmpty()) {
            handler.post(ticker)
        }
    }

    private fun load() {
        loaded = true
        val dir = File(GuestStorage.root(), "mods")
        if (!GuestStorage.isAvailable()) {
            log("sem acesso a ${dir.path}; mods desligados")
            return
        }
        if (!dir.isDirectory && !dir.mkdirs()) {
            log("não criou ${dir.path}")
            return
        }
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".js", true) }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()
        if (files.isEmpty()) {
            log("nenhum mod em ${dir.path}")
            return
        }
        for (file in files) {
            loadOne(file)
        }
        log("${mods.size} mod(s) de ${dir.path}")
    }

    private fun loadOne(file: File) {
        val name = file.nameWithoutExtension
        val cx = RhinoContext.enter()
        try {
            factory.deadlineNanos = System.nanoTime() + BUDGET_NS
            val scope = cx.initSafeStandardObjects(null, false)
            installHostFunctions(scope)
            cx.evaluateString(scope, PRELUDE, "lenix:prelude", 1, null)
            cx.evaluateString(scope, file.readText(), file.name, 1, null)
            val tick = ScriptableObject.getProperty(scope, "modTick") as? Function
            mods += Mod(name, scope, tick)
            log("mod carregado: $name${if (tick == null) " (sem modTick)" else ""}")
        } catch (t: Throwable) {
            log("mod $name recusado: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            factory.deadlineNanos = 0
            RhinoContext.exit()
        }
    }

    private fun installHostFunctions(scope: ScriptableObject) {
        fun put(name: String, body: (Array<Any?>) -> Any?) {
            ScriptableObject.putProperty(scope, name, HostFunction(name, body))
        }
        put("__log") { args ->
            log(args.joinToString(" ") { RhinoContext.toString(it) })
            RhinoContext.getUndefinedValue()
        }
        put("__health") { LenixHooks.health().toDouble() }
        put("__armor") { LenixHooks.armor().toDouble() }
        put("__px") { position(0) }
        put("__py") { position(1) }
        put("__pz") { position(2) }
        put("__getBlock") { args ->
            val x = intArg(args, 0)
            val y = intArg(args, 1)
            val z = intArg(args, 2)
            runCatching { GuestNatives.modGetBlock(x, y, z) }.getOrDefault(-1)
        }
        put("__setBlock") { args ->
            val x = intArg(args, 0)
            val y = intArg(args, 1)
            val z = intArg(args, 2)
            val id = intArg(args, 3)
            val meta = intArg(args, 4)
            runCatching { GuestNatives.modSetBlock(x, y, z, id, meta) == 1 }.getOrDefault(false)
        }
    }

    private fun position(axis: Int): Double {
        val values = runCatching { GuestNatives.modPlayerPosition() }.getOrNull() ?: return 0.0
        return values.getOrElse(axis) { 0f }.toDouble()
    }

    private fun intArg(args: Array<Any?>, index: Int): Int {
        val value = args.getOrNull(index) ?: return 0
        return (value as? Number)?.toInt() ?: 0
    }

    private fun tick() {
        if (mods.isEmpty()) {
            return
        }
        // O estado do hook muda devagar; consultar os contadores a 20 Hz era
        // desperdício. 1 Hz basta para esperar a captura armar.
        val now = android.os.SystemClock.elapsedRealtime()
        if (!armed || now - lastStatusAt >= 1_000L) {
            val status = LenixHooks.status()
            hookStatus = status
            armed = status.armed && status.captures > 0
            lastStatusAt = now
        }
        if (!armed) {
            return
        }
        val status = hookStatus ?: return
        installSupport(status)
        pollEvents()
        // Contador só do `normalTick`: eventos e comandos têm stubs próprios e
        // não podem adiantar `modTick`.
        val ticks = GuestNatives.modTickCount()
        if (lastTicks < 0) {
            lastTicks = ticks
            return
        }
        if (ticks <= lastTicks) {
            return
        }
        val delta = (ticks - lastTicks).coerceAtMost(MAX_TICKS_PER_POLL)
        lastTicks = ticks
        repeat(delta.toInt()) { dispatchTick() }
    }

    /**
     * Instala eventos/comandos uma vez, depois que o hook armou. Se o guest
     * ainda não estava no mundo, tenta de novo a cada 2 s; a instalação nativa
     * é idempotente.
     */
    private fun installSupport(status: LenixHooks.HookStatus) {
        if (supportInstalled || !status.armed) {
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastSupportTry < 2_000L) {
            return
        }
        lastSupportTry = now
        val mask = runCatching { GuestNatives.installModSupport() }.getOrDefault(0)
        if (mask != supportMask) {
            supportMask = mask
            log("suporte ModPE 0x%02x".format(mask))
        }
        // 0x1f = quatro eventos + comandos de bloco.
        supportInstalled = mask == 0x1F
    }

    /** Lê os contadores dos eventos e entrega as ocorrências novas aos mods. */
    private fun pollEvents() {
        for ((nativeName, _) in events) {
            val count = runCatching { GuestNatives.modEventCount(nativeName) }.getOrDefault(0L)
            val previous = lastEventCounts[nativeName]
            if (previous == null) {
                lastEventCounts[nativeName] = count
                continue
            }
            if (count == previous) {
                continue
            }
            val delta = (count - previous).coerceAtMost(8L)
            lastEventCounts[nativeName] = count
            repeat(delta.toInt()) { dispatchEvent(nativeName) }
        }
    }

    private fun dispatchEvent(nativeName: String) {
        val args: Array<Any?> = when (nativeName) {
            "selectItem" -> arrayOf(
                GuestNatives.modEventItemId(nativeName),
                GuestNatives.modEventItemMeta(nativeName),
                GuestNatives.modEventArg(nativeName),
            )
            "useItem" -> arrayOf(
                position(0).toInt(),
                position(1).toInt(),
                position(2).toInt(),
                GuestNatives.modEventItemId(nativeName),
                GuestNatives.modEventItemMeta(nativeName),
            )
            "attack" -> arrayOf(GuestNatives.modEventArg(nativeName))
            "chat" -> arrayOf(GuestNatives.modEventText(nativeName))
            else -> return
        }
        val jsName = events.first { it.first == nativeName }.second
        for (mod in mods) {
            if (mod.disabled) {
                continue
            }
            val handler = ScriptableObject.getProperty(mod.scope, jsName) as? Function ?: continue
            val cx = RhinoContext.enter()
            try {
                factory.deadlineNanos = System.nanoTime() + BUDGET_NS
                handler.call(cx, mod.scope, mod.scope, args)
            } catch (t: Throwable) {
                mod.disabled = true
                log("mod ${mod.name} desarmado: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                factory.deadlineNanos = 0
                RhinoContext.exit()
            }
        }
    }

    private fun dispatchTick() {
        for (mod in mods) {
            val tick = mod.tick ?: continue
            if (mod.disabled) {
                continue
            }
            val cx = RhinoContext.enter()
            try {
                factory.deadlineNanos = System.nanoTime() + BUDGET_NS
                tick.call(cx, mod.scope, mod.scope, arrayOf())
            } catch (t: Throwable) {
                // Um mod quebrado não pode encher o log nem derrubar os outros.
                mod.disabled = true
                log("mod ${mod.name} desarmado: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                factory.deadlineNanos = 0
                RhinoContext.exit()
            }
        }
    }

    private fun log(message: String) {
        // A script that calls ModPE.log every tick used to write a line per call
        // at info level. The message is still available when the log is set to
        // debug; it no longer costs file I/O in a normal session.
        ArmbatLog.d("Armbat", "mods: $message")
    }

    private class HostFunction(
        private val name: String,
        private val body: (Array<Any?>) -> Any?,
    ) : BaseFunction() {
        override fun getFunctionName(): String = name

        override fun call(
            cx: RhinoContext,
            scope: Scriptable,
            thisObj: Scriptable?,
            args: Array<Any?>,
        ): Any? = body(args)
    }

    /**
     * API mínima compartilhada por todos os mods. As funções `__` são a ponte
     * com o host e ficam no escopo do mod (não há objeto Java exposto).
     */
    private const val PRELUDE = """
        var ModPE = {
            log: function (value) { __log(String(value)); }
        };
        var Player = {
            getHealth: function () { return __health(); },
            getArmor: function () { return __armor(); },
            getX: function () { return __px(); },
            getY: function () { return __py(); },
            getZ: function () { return __pz(); }
        };
        var Level = {
            getBlock: function (x, y, z) { return __getBlock(x, y, z); },
            setBlock: function (x, y, z, id, meta) { return __setBlock(x, y, z, id, meta); }
        };
        var print = function (value) { ModPE.log(value); };
    """
}
