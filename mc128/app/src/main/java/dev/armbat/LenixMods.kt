package dev.armbat

import android.content.Context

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
        val ready: Boolean get() = source != Source.HOOKS
    }

    /** O catálogo, na ordem em que o painel mostra. */
    val ALL: List<Mod> = listOf(
        // --- PvP HUD e leitura -------------------------------------------------
        Mod("hud", "HUD", "Medidores sobre o jogo", "Leitura", Source.OVERLAY, true),
        Mod("fps", "FPS", "Quadros por segundo", "Leitura", Source.EVENTS, true),
        Mod("frame", "Tempo de quadro", "Milissegundos por quadro", "Leitura", Source.EVENTS, true),
        Mod("cpu", "CPU do processo", "Tempo de CPU do jogo", "Leitura", Source.EVENTS),
        Mod("ram", "Memória", "Memória residente", "Leitura", Source.EVENTS),
        Mod("temp", "Temperatura", "Temperatura da bateria", "Leitura", Source.EVENTS),
        Mod("graph", "Gráfico de frame time", "Histórico recente", "Leitura", Source.EVENTS),
        Mod("keys", "Keystrokes", "W A S D, Shift e Espaço", "Leitura", Source.EVENTS),
        Mod("cps", "CPS", "Cliques por segundo", "Leitura", Source.EVENTS),
        Mod("stopwatch", "Cronômetro", "Tempo desde o início da sessão", "Leitura", Source.EVENTS),

        // --- Visual ------------------------------------------------------------
        Mod("crosshair", "Mira", "Editor de mira: tamanho, vão, espessura e cor", "Visual", Source.OVERLAY),
        Mod("theme", "Tema", "Cores e estilo do cliente", "Visual", Source.OVERLAY, true),
        Mod("motion_blur", "Motion blur", "Rastro entre quadros", "Visual", Source.HOOKS),
        Mod("menu_blur", "Menu blur", "Desfoque atrás dos menus", "Visual", Source.HOOKS),

        // --- PvP com estado do jogo --------------------------------------------
        Mod("armour", "Armadura e poções", "Durabilidade e efeitos", "PvP", Source.HOOKS),
        Mod("cooldown", "Cooldown", "Recarga do ataque", "PvP", Source.HOOKS),
        Mod("combo", "Combo", "Contador de acertos", "PvP", Source.HOOKS),
        Mod("hitbox", "Caixa de acerto", "Contorno do alvo", "PvP", Source.HOOKS),
        Mod("hit_particles", "Partículas de acerto", "Efeito no golpe", "PvP", Source.HOOKS),
        Mod("kill_sounds", "Sons de abate", "Aviso sonoro", "PvP", Source.HOOKS),
        Mod("sprint", "Sprint", "Correr com uma tecla", "PvP", Source.HOOKS),
        Mod("sneak", "Sneak", "Agachar com uma tecla", "PvP", Source.HOOKS),
        Mod("zoom", "Zoom", "Aproximação da câmera", "PvP", Source.HOOKS),
        Mod("freelook", "Freelook", "Olhar sem virar o corpo", "PvP", Source.HOOKS),

        // --- Mundo -------------------------------------------------------------
        Mod("waypoints", "Waypoints", "Marcadores no mundo", "Mundo", Source.HOOKS),
        Mod("nick", "Nick", "Nome nas mensagens", "Mundo", Source.HOOKS),
        Mod("stopwatch_world", "Cronômetro de mundo", "Tempo de sessão no mundo", "Mundo", Source.EVENTS),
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

    /** Quantos mods já rodam de verdade e quantos esperam o mapa de símbolos. */
    fun summary(): String {
        val ready = ALL.count { it.ready }
        return "${ALL.size} mods no catálogo · $ready sem hook · ${ALL.size - ready} esperam o mapa"
    }
}
