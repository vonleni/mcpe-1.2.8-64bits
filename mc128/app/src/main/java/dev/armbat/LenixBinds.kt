package dev.armbat

import android.content.Context
import android.view.KeyEvent

/**
 * Atalhos do cliente: uma tecla por módulo, mais o botão de toque na tela.
 *
 * O Glide sai do menu para jogar: o interruptor de um mod é uma tecla, e o
 * mesmo mod também pode morar num botão sobre o jogo para quem está no celular.
 * Aqui a tecla é qualquer código que o Android entregue -- teclado, botão de
 * gamepad, gatilho -- e a captura acontece no dispatch da atividade, antes de o
 * evento ir para o jogo.
 *
 * O estado do mod continua em [LenixMods]; este arquivo só guarda a tecla e o
 * lugar do botão, para que o catálogo não vire duas fontes de verdade.
 */
object LenixBinds {

    private const val PREFS = "lenix.binds"

    /** Mod cuja próxima tecla vira atalho, ou nulo quando ninguém está capturando. */
    @Volatile
    var capturing: String? = null
        private set

    /** Avisa a tela de ajuste que a captura terminou, para redesenhar a linha. */
    @Volatile
    var onCapture: ((String) -> Unit)? = null

    /** Tecla -> mod, montado uma vez e derrubado quando um atalho muda. */
    private var bound: Map<Int, String>? = null

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun key(context: Context, id: String): Int = prefs(context).getInt("key.$id", 0)

    fun setKey(context: Context, id: String, code: Int) {
        prefs(context).edit().putInt("key.$id", code).apply()
        bound = null
    }

    /** Começa a captura; a próxima tecla (ou botão de gamepad) é consumida. */
    fun beginCapture(id: String) {
        capturing = id
    }

    /** Desiste da captura (painel fechou, sobreposição saiu). */
    fun cancelCapture() {
        capturing = null
    }

    /**
     * Se há captura em andamento, guarda a tecla e devolve `true`.
     *
     * Voltar cancela em vez de virar atalho: seria a tecla que fecha o menu.
     */
    fun captureEvent(context: Context, event: KeyEvent): Boolean {
        val id = capturing ?: return false
        if (event.action != KeyEvent.ACTION_DOWN) {
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            capturing = null
            onCapture?.invoke(id)
            return true
        }
        setKey(context, id, event.keyCode)
        capturing = null
        onCapture?.invoke(id)
        return true
    }

    /**
     * Aplica um evento de teclado como atalho. Devolve `true` quando a tecla era
     * de um mod -- ela não deve chegar ao jogo nem ao chat.
     */
    fun handle(context: Context, event: KeyEvent, onToggle: (String) -> Unit): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
            return false
        }
        val id = bound(context)[event.keyCode] ?: return false
        onToggle(id)
        return true
    }

    private fun bound(context: Context): Map<Int, String> {
        bound?.let { return it }
        val map = HashMap<Int, String>()
        for (mod in LenixMods.ALL) {
            val code = prefs(context).getInt("key.${mod.id}", 0)
            if (code != 0) {
                map[code] = mod.id
            }
        }
        bound = map
        return map
    }

    // ---- botões na tela -----------------------------------------------------

    /**
     * O botão de toque de um mod. O zoom nasce ligado: é a função que o jogador
     * procura no meio da partida, e sem botão não há como acioná-la no celular.
     */
    fun button(context: Context, id: String): Boolean =
        prefs(context).getBoolean("button.$id", id == "zoom" || id == "thirdfront")

    fun setButton(context: Context, id: String, on: Boolean) {
        prefs(context).edit().putBoolean("button.$id", on).apply()
    }

    /** Posição do botão em fração da tela; `-1` deixa a coluna automática. */
    fun x(context: Context, id: String): Float = prefs(context).getFloat("posx.$id", -1f)

    fun y(context: Context, id: String): Float = prefs(context).getFloat("posy.$id", -1f)

    fun setPosition(context: Context, id: String, x: Float, y: Float) {
        prefs(context).edit().putFloat("posx.$id", x).putFloat("posy.$id", y).apply()
    }

    /** A tecla de um mod como texto para a interface. */
    fun label(code: Int): String = when {
        code == 0 -> "Sem atalho"
        code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ->
            ('A' + (code - KeyEvent.KEYCODE_A)).toString()
        code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
            ('0' + (code - KeyEvent.KEYCODE_0)).toString()
        code in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
            "F${code - KeyEvent.KEYCODE_F1 + 1}"
        else -> when (code) {
            KeyEvent.KEYCODE_SPACE -> "Espaço"
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> "Shift"
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> "Ctrl"
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> "Alt"
            KeyEvent.KEYCODE_TAB -> "Tab"
            KeyEvent.KEYCODE_ENTER -> "Enter"
            KeyEvent.KEYCODE_ESCAPE -> "Esc"
            KeyEvent.KEYCODE_BUTTON_A -> "Botão A"
            KeyEvent.KEYCODE_BUTTON_B -> "Botão B"
            KeyEvent.KEYCODE_BUTTON_X -> "Botão X"
            KeyEvent.KEYCODE_BUTTON_Y -> "Botão Y"
            KeyEvent.KEYCODE_BUTTON_L1 -> "L1"
            KeyEvent.KEYCODE_BUTTON_R1 -> "R1"
            KeyEvent.KEYCODE_BUTTON_L2 -> "L2"
            KeyEvent.KEYCODE_BUTTON_R2 -> "R2"
            KeyEvent.KEYCODE_BUTTON_THUMBL -> "Stick esq."
            KeyEvent.KEYCODE_BUTTON_THUMBR -> "Stick dir."
            KeyEvent.KEYCODE_BUTTON_START -> "Start"
            KeyEvent.KEYCODE_BUTTON_SELECT -> "Select"
            KeyEvent.KEYCODE_DPAD_UP -> "D-pad ↑"
            KeyEvent.KEYCODE_DPAD_DOWN -> "D-pad ↓"
            KeyEvent.KEYCODE_DPAD_LEFT -> "D-pad ←"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "D-pad →"
            else -> KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_").replace('_', ' ')
        }
    }
}
