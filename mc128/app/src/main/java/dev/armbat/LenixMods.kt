package dev.armbat

import android.content.Context
import android.os.SystemClock
import kotlin.math.max

/**
 * O catálogo de mods do cliente.
 *
 * Um mod é uma linha de configuração com identidade: id estável (o mesmo nome
 * para sempre, porque é ele que fica salvo), grupo de assunto, e o estado que o
 * painel liga e desliga. O motor de cada um é a própria sobreposição (HUD,
 * keystrokes) ou, quando o mapa de símbolos do jogo existir, um hook no
 * `libminecraftpe.so` -- o catálogo não sabe a diferença, ele só descreve.
 *
 * A lista é a mesma do makoclient, na ordem em que foi portada: os que só
 * precisam da sobreposição estão aqui desde já; os que dependem de estado do
 * jogo ficam com [needsHooks] marcado e não aparecem como prontos.
 */
object LenixMods {

    private const val PREFS = "lenix.mods"

    /** O que um mod precisa para funcionar. */
    enum class Source {
        /** Só a sobreposição: HUD, teclas, relógio, contadores. */
        OVERLAY,

        /** Um evento que o container já gera (swap, tecla, toque). */
        EVENTS,

        /** Estado do jogo: exige endereço no mapa do Ghidra. */
        HOOKS,
    }

    data class Mod(
        val id: String,
        val name: String,
        val description: String,
        val group: String,
        val source: Source,
        val default: Boolean = false,
    ) {
        // Estes já têm hook ou leitura própria nesta build. O `source` continua
        // dizendo de onde vem o dado; `ready` é o que libera o interruptor.
        val ready: Boolean get() = source != Source.HOOKS || id in IMPLEMENTED
    }

    private val IMPLEMENTED = setOf(
        "sprint", "zoom", "freelook", "thirdfront", "fps", "keys", "latency",
    )

    /** O catálogo, na ordem em que o painel mostra. */
    val ALL: List<Mod> = listOf(
        Mod("fps", "FPS", "Contador de quadros", "Leitura", Source.EVENTS),
        Mod("keys", "Keystrokes", "W A S D, Shift e Espaço", "Leitura", Source.EVENTS),
        Mod("latency", "Latência", "Mostra Latência (on)", "Leitura", Source.EVENTS),
        Mod("sprint", "Sprint", "Mantém o sprint ligado", "PvP", Source.HOOKS),
        Mod("zoom", "Zoom", "Aproximação da câmera", "PvP", Source.HOOKS),
        Mod("freelook", "Freelook", "Terceira pessoa com a câmera livre no botão", "PvP", Source.HOOKS),
        Mod(
            "thirdfront",
            "Terceira pessoa (frente)",
            "Segure para ver o corpo de frente, sem girar a câmera",
            "PvP",
            Source.HOOKS,
        ),
    )

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Se um mod está ligado hoje. */
    fun enabled(context: Context, id: String): Boolean {
        val mod = ALL.firstOrNull { it.id == id } ?: return false
        return prefs(context).getBoolean(id, mod.default)
    }

    fun setEnabled(context: Context, id: String, on: Boolean) {
        prefs(context).edit().putBoolean(id, on).apply()
    }

    // Ajustes dos mods que já rodam. Ficam no mesmo arquivo do catálogo, com
    // chave por mod, para a tela e o runtime lerem exatamente o mesmo valor.
    fun bool(context: Context, key: String, fallback: Boolean = false): Boolean =
        prefs(context).getBoolean("set.$key", fallback)

    fun setBool(context: Context, key: String, value: Boolean) {
        prefs(context).edit().putBoolean("set.$key", value).apply()
    }

    fun int(context: Context, key: String, fallback: Int): Int =
        prefs(context).getInt("set.$key", fallback)

    fun setInt(context: Context, key: String, value: Int) {
        prefs(context).edit().putInt("set.$key", value).apply()
    }

    /** Quantos mods já rodam de verdade e quantos esperam o mapa de símbolos. */
    fun summary(): String {
        val ready = ALL.count { it.ready }
        return "${ALL.size} mods no catálogo · $ready ativos/sem hook · ${ALL.size - ready} esperam o mapa"
    }
}

/**
 * Estado de execução dos mods que dependem do jogo.
 *
 * Roda num ticker curto (50 ms), não no ticker lento do HUD: sprint e sneak
 * precisam ser reaplicados enquanto o mod está ligado, e o combo tem de contar
 * cada ataque sem esperar o próximo desenho do painel. Nada aqui bloqueia: as
 * escritas usam `modPlayerAction`, que descarta o pedido quando o tick anterior
 * ainda não foi consumido.
 */
object LenixModRuntime {

    private var lastAttack = 0L
    private var lastAttackMs = 0L
    private var combo = 0
    private var maxCombo = 0
    private var sprintOn = false
    private var sneakOn = false
    private var zoomOn = false

    /**
     * O FOV que o jogo está usando por nosso pedido; 1 é o padrão.
     *
     * Começa em 1, e não em NaN: desligar um mod que nunca foi ligado não
     * pode virar um pedido de reset pendente que nunca termina.
     */
    private var appliedZoom = 1f

    /** O botão de freelook está pressionado agora (modo segurar). */
    private var freelookHeld = false

    /** O botão de terceira pessoa (frente) está pressionado. */
    private var thirdFrontHeld = false

    /** O jogo aceitou a perspectiva de frente; usado para voltar ao soltar. */
    private var thirdFrontApplied = false

    /** Rotação de antes do botão, para voltar exatamente ao normal ao soltar. */
    private var freelookSaved: FloatArray? = null
    private var freelookYaw = 0f
    private var freelookPitch = 0f

    /**
     * A rotação de partida foi lida do jogador.
     *
     * Sem isto, apertar o botão antes de o `LocalPlayer` ser capturado (menu,
     * carregando) começava em yaw 0 e o primeiro arrasto jogava a câmera para o
     * norte -- o "freelook bugado" de quem aperta o botão cedo.
     */
    private var freelookReady = false

    /**
     * A câmera livre (stub em `setupCamera`) está instalada e ligada.
     *
     * Quando está, a rotação do jogador NÃO é escrita: o stub troca a rotação
     * só durante o cálculo da câmera, então o corpo fica parado e andar segue a
     * cabeça. Sem o stub, o caminho antigo (escrever yaw/pitch) continua.
     */
    private var freelookCamera = false

    /** Só um botão ou atalho pode armar a câmera livre. */
    private var freelookRequested = false

    /** O jogo já está na terceira pessoa por nosso pedido. */
    private var perspectiveOn = false

    private var effects = -1
    private var lastSprintPost = 0L
    private var lastSneakPost = 0L
    private var lastEffectsAt = 0L
    private var trackingAttacks = false
    private var supportAt = 0L
    private var supportReady = false

    private val TICKED = arrayOf("combo", "cooldown", "armour", "sprint", "sneak", "zoom", "freelook")

    fun anyEnabled(context: Context): Boolean =
        freelookHeld || freelookRequested || thirdFrontHeld ||
            TICKED.any { LenixMods.enabled(context, it) }

    /** O botão FRENTE está segurando a terceira pessoa agora. */
    fun thirdFrontHeld(): Boolean = thirdFrontHeld

    /**
     * O botão de freelook é de segurar: enquanto o dedo está nele, arrastar
     * gira a câmera; ao soltar, a rotação exata de antes volta.
     *
     * A rotação é lida do próprio jogador (`modPlayerLook`) para o retorno ser
     * fiel, e escrita no mesmo campo que o `Entity::setRot` do jogo grava --
     * yaw em +0xb8, pitch em +0xbc. É o campo que a câmera lê, então girar aqui
     * gira a câmera sem passar pelo toque do jogo.
     *
     * A perspectiva é trocada uma vez no toque inicial. Repetir a troca a
     * cada arrasto fazia a câmera piscar entre primeira e terceira pessoa.
     */
    fun toggleFreelook() {
        setFreelookHeld(!freelookHeld, "shortcut")
    }

    /** Sai do freelook em qualquer borda (painel, pausa, perda de toque). */
    fun releaseFreelook() {
        if (freelookHeld) {
            setFreelookHeld(false, "release")
        } else {
            freelookRequested = false
            runCatching { GuestNatives.modFreelookCamera(false, 0f, 0f) }
            freelookSaved?.let { saved ->
                runCatching { GuestNatives.modSetLook(saved[0], saved[1]) }
            }
            freelookCamera = false
            freelookSaved = null
        }
    }

    fun setThirdFrontHeld(on: Boolean, source: String) {
        if (on && source != "touch" && source != "shortcut" && source != "panel") {
            return
        }
        if (on == thirdFrontHeld) {
            return
        }
        thirdFrontHeld = on
        if (on) {
            // Só troca a perspectiva: não lê nem escreve yaw/pitch, então a
            // câmera não se move. 2 é a terceira pessoa de frente no 1.2.8.
            thirdFrontApplied = runCatching { GuestNatives.modSetPerspective(2) }
                .getOrDefault(0) == 1
        } else {
            if (thirdFrontApplied) {
                runCatching { GuestNatives.modSetPerspective(0) }
            }
            thirdFrontApplied = false
        }
    }

    /** Sai do modo frente em qualquer borda (painel, pausa, perda de toque). */
    fun releaseThirdFront() {
        if (thirdFrontHeld) {
            setThirdFrontHeld(false, "release")
        }
    }

    fun setFreelookHeld(on: Boolean, source: String) {
        if (on && source != "touch" && source != "shortcut") {
            return
        }
        if (on == freelookHeld) {
            return
        }
        freelookHeld = on
        freelookRequested = on
        if (on) {
            val look = runCatching { GuestNatives.modPlayerLook() }.getOrNull()
            freelookSaved = look
            freelookReady = look != null
            freelookYaw = look?.getOrNull(0) ?: 0f
            freelookPitch = (look?.getOrNull(1) ?: 0f).coerceIn(-89f, 89f)
            perspectiveOn = runCatching { GuestNatives.modSetPerspective(1) }
                .getOrDefault(0) == 1
            freelookCamera = runCatching {
                GuestNatives.modFreelookCamera(true, freelookYaw, freelookPitch)
            }.getOrDefault(0) == 1
        } else {
            if (freelookCamera) {
                runCatching { GuestNatives.modFreelookCamera(false, 0f, 0f) }
            }
            // Sempre devolve o olhar salvo, inclusive quando o stub nativo
            // estava ativo: a câmera não pode ficar presa em um ângulo.
            freelookSaved?.let { saved ->
                runCatching { GuestNatives.modSetLook(saved[0], saved[1]) }
            }
            if (perspectiveOn) {
                runCatching { GuestNatives.modSetPerspective(0) }
            }
            freelookCamera = false
            perspectiveOn = false
            freelookSaved = null
        }
    }

    /**
     * Arrasto do botão de freelook, como um analógico: cada pixel do dedo vira
     * um tanto fixo de graus (a sensibilidade), então o mesmo gesto gira o
     * mesmo tanto em qualquer tela.
     *
     * O yaw é o do jogador, então na primeira pessoa o corpo gira junto -- é a
     * mesma coisa que arrastar na tela do jogo. Na terceira pessoa ligada pelo
     * menu do próprio jogo, a câmera orbita o modelo.
     */
    fun freelookDrag(context: Context, dx: Float, dy: Float) {
        if (!freelookHeld || !freelookRequested) {
            return
        }
        // A perspectiva é tentada só no toque inicial. Repetir a chamada a
        // cada pixel do arrasto reabria a troca de câmera e fazia o visor
        // piscar entre primeira e terceira pessoa.
        if (!freelookReady) {
            // A captura pode ter chegado depois do toque: tenta de novo antes de
            // escrever, em vez de girar a partir de zero.
            val look = runCatching { GuestNatives.modPlayerLook() }.getOrNull() ?: return
            freelookSaved = look
            freelookYaw = look.getOrNull(0) ?: return
            freelookPitch = (look.getOrNull(1) ?: 0f).coerceIn(-89f, 89f)
            freelookReady = true
        }
        val sensitivity = LenixMods.int(context, "freelook.sensitivity", 18) / 100f
        // O eixo do dedo é o oposto do eixo da câmera nesta build: arrastar
        // para a direita precisa somar yaw, e para baixo precisa diminuir o
        // pitch. Os dois sinais eram invertidos em relação ao deslize.
        var yaw = freelookYaw + dx * sensitivity
        // Normaliza em -180..180 para o valor não crescer sem limite num gesto
        // longo, o que o dump do jogo mostraria como yaw absurdo.
        yaw %= 360f
        if (yaw > 180f) yaw -= 360f
        if (yaw < -180f) yaw += 360f
        freelookYaw = yaw
        // O eixo vertical do arrasto é oposto ao pitch da câmera nesta build:
        // arrastar para baixo precisa aumentar o pitch para o visor descer.
        freelookPitch = (freelookPitch + dy * sensitivity).coerceIn(-89f, 89f)
        if (freelookCamera) {
            runCatching { GuestNatives.modFreelookCamera(true, freelookYaw, freelookPitch) }
        } else {
            runCatching { GuestNatives.modSetLook(freelookYaw, freelookPitch) }
        }
    }

    /**
     * Devolve true quando ainda há trabalho de mods de jogo. O ticker da
     * sobreposição usa isso para parar de acordar a thread principal quando
     * nenhum mod de estado está ligado -- o caso comum.
     */
    fun tick(context: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        val comboOn = LenixMods.enabled(context, "combo")
        val cooldownOn = LenixMods.enabled(context, "cooldown")
        var active = comboOn || cooldownOn
        // O Options pode ser capturado depois do primeiro toque. Enquanto o
        // botão estiver pressionado, tenta de novo até a troca entrar.
        if (thirdFrontHeld) {
            if (!thirdFrontApplied) {
                thirdFrontApplied = runCatching { GuestNatives.modSetPerspective(2) }
                    .getOrDefault(0) == 1
            }
            active = true
        }
        // Nenhum estado automático pode deixar a câmera livre ligada. Se o
        // pedido explícito sumiu, o vigia desliga o desvio nativo.
        if (!freelookRequested && freelookCamera) {
            runCatching { GuestNatives.modFreelookCamera(false, 0f, 0f) }
            freelookSaved?.let { saved ->
                runCatching { GuestNatives.modSetLook(saved[0], saved[1]) }
            }
            freelookCamera = false
            freelookSaved = null
        }
        if (active) {
            if (!trackingAttacks) {
                // Ao ligar, o contador antigo não pode virar um combo falso;
                // começa do valor atual do evento.
                lastAttack = runCatching { GuestNatives.modEventCount("attack") }.getOrDefault(0L)
                lastAttackMs = 0L
                combo = 0
                maxCombo = 0
                trackingAttacks = true
            }
            countAttacks(context, now, comboOn)
        } else {
            trackingAttacks = false
            combo = 0
            maxCombo = 0
            lastAttackMs = 0L
        }
        if (applySprint(context, now)) active = true
        if (applySneak(context, now)) active = true
        if (applyZoom(context)) active = true
        if (LenixMods.enabled(context, "armour")) {
            active = true
            // O vetor de efeitos muda no máximo a cada tick do jogo; ler a
            // memória duas vezes por segundo já basta para o HUD. Com a
            // contagem desligada nem essa leitura acontece.
            if (LenixMods.bool(context, "armour.effects", true)) {
                if (now - lastEffectsAt >= 500L) {
                    effects = runCatching { GuestNatives.modPlayerAction(4, 0) }.getOrDefault(-1)
                    lastEffectsAt = now
                }
            } else {
                effects = 0
            }
        } else {
            effects = 0
        }
        // Armadura lê a memória direto e não precisa dos comandos de ação;
        // não vale instalar evento/comando só por causa dela.
        if (active && (comboOn || cooldownOn || sprintOn || sneakOn || zoomOn)) {
            ensureSupport()
        }
        return active
    }

    /**
     * Os eventos/comandos nativos só eram instalados pelo host ModPE, que sai
     * cedo quando não há script nenhum. Sem isso, combo e sprint ficavam mudos
     * justamente para quem usa só os mods do catálogo.
     */
    private fun ensureSupport() {
        if (supportReady) return
        val now = SystemClock.elapsedRealtime()
        if (now - supportAt < 2_000L) return
        supportAt = now
        val status = runCatching { LenixHooks.status() }.getOrNull() ?: return
        // `captures` conta stubs de sonda/câmera; com a sonda de armadura
        // desligada ele pode ser 0 mesmo com a captura do jogador ativa.
        if (status.target == 0) return
        val mask = runCatching { GuestNatives.installModSupport() }.getOrDefault(0)
        // 0x10 é o comando de ação (sprint/sneak/FOV); o evento de ataque é
        // 0x04. Sem o comando não há como aplicar o mod, então tenta de novo.
        supportReady = (mask and 0x10) != 0
    }

    private fun countAttacks(context: Context, now: Long, comboOn: Boolean) {
        val count = runCatching { GuestNatives.modEventCount("attack") }.getOrDefault(0L)
        val delta = count - lastAttack
        lastAttack = count
        if (delta > 0) {
            // O cooldown usa o mesmo instante do ataque, mesmo com o combo
            // desligado; por isso o carimbo vem antes do return abaixo.
            lastAttackMs = now
        }
        if (!comboOn) {
            // Acompanha o contador mesmo desligado, mas zera o placar para o
            // mod não abrir com ataques que aconteceram antes de ele ligar.
            combo = 0
            maxCombo = 0
            return
        }
        if (delta > 0) {
            combo += delta.toInt().coerceAtMost(8)
            maxCombo = max(maxCombo, combo)
        }
        val window = LenixMods.int(context, "combo.window", 2000).toLong()
        if (combo > 0 && now - lastAttackMs > window) {
            combo = 0
        }
    }

    private fun applySprint(context: Context, now: Long): Boolean {
        val on = LenixMods.enabled(context, "sprint") &&
            LenixMods.bool(context, "sprint.apply", true)
        if (on) {
            if (now - lastSprintPost >= 200L || !sprintOn) {
                val posted = runCatching { GuestNatives.modPlayerAction(1, 1) == 1 }
                    .getOrDefault(false)
                if (posted) {
                    lastSprintPost = now
                    sprintOn = true
                }
            }
            return true
        }
        // Desligar solta o sprint no jogo. Se o comando ainda não entrou, o
        // ticker continua acordando até entrar -- senão o jogador ficava
        // correndo para sempre depois de desligar o mod.
        if (sprintOn) {
            val posted = runCatching { GuestNatives.modPlayerAction(1, 0) == 1 }
                .getOrDefault(false)
            if (posted) {
                sprintOn = false
            }
        }
        return sprintOn
    }

    private fun applySneak(context: Context, now: Long): Boolean {
        val on = LenixMods.enabled(context, "sneak") &&
            LenixMods.bool(context, "sneak.apply", true)
        if (on) {
            if (now - lastSneakPost >= 200L || !sneakOn) {
                val posted = runCatching { GuestNatives.modPlayerAction(2, 1) == 1 }
                    .getOrDefault(false)
                if (posted) {
                    lastSneakPost = now
                    sneakOn = true
                }
            }
            return true
        }
        if (sneakOn) {
            val posted = runCatching { GuestNatives.modPlayerAction(2, 0) == 1 }
                .getOrDefault(false)
            if (posted) {
                sneakOn = false
            }
        }
        return sneakOn
    }

    private fun applyZoom(context: Context): Boolean {
        val zoom = LenixMods.enabled(context, "zoom")
        val on = zoom
        val factor = if (zoom) {
            LenixMods.int(context, "zoom.percent", 50).coerceIn(20, 100) / 100f
        } else {
            1f
        }
        if (on != zoomOn || factor != appliedZoom) {
            // `setFieldOfViewModifier(float)` recebe os bits do float em r1
            // nesta build; por isso o argumento vai como Int. Só marca como
            // aplicado quando o pedido entrou; se o comando ainda não estava
            // instalado, o próximo tick tenta de novo -- inclusive no
            // desligamento, para o FOV voltar mesmo ao padrão.
            val posted = runCatching {
                GuestNatives.modPlayerAction(3, java.lang.Float.floatToRawIntBits(factor)) == 1
            }.getOrDefault(false)
            if (posted) {
                zoomOn = on
                appliedZoom = factor
            }
        }
        // Enquanto o FOV não voltou ao padrão, o ticker continua acordando.
        return on || appliedZoom != 1f
    }

    fun combo(context: Context): Int = if (LenixMods.enabled(context, "combo")) combo else 0

    fun maxCombo(context: Context): Int = if (LenixMods.enabled(context, "combo")) maxCombo else 0

    /** Segundos restantes do cooldown local (o jogo não expõe o timer do ataque). */
    fun cooldown(context: Context): Float {
        if (!LenixMods.enabled(context, "cooldown") || lastAttackMs == 0L) {
            return 0f
        }
        val total = LenixMods.int(context, "cooldown.ms", 600).coerceIn(200, 2000)
        val left = total - (SystemClock.elapsedRealtime() - lastAttackMs)
        return (left.coerceAtLeast(0L) / 1000f)
    }

    fun effects(): Int = effects.coerceAtLeast(0)

    fun resetCombo() {
        combo = 0
        maxCombo = 0
        lastAttackMs = 0L
        lastAttack = 0L
        trackingAttacks = false
    }

    /** O guest foi reiniciado: comandos e eventos precisam ser instalados de novo. */
    fun resetSupport() {
        supportReady = false
        supportAt = 0L
        resetCombo()
        sprintOn = false
        sneakOn = false
        zoomOn = false
        appliedZoom = 1f
        freelookHeld = false
        freelookReady = false
        freelookCamera = false
        freelookRequested = false
        perspectiveOn = false
        freelookSaved = null
        thirdFrontHeld = false
        thirdFrontApplied = false
        effects = 0
        lastSprintPost = 0L
        lastSneakPost = 0L
        lastEffectsAt = 0L
    }
}
