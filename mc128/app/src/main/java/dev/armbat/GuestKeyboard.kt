package dev.armbat

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.annotation.Keep
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * A caixa de texto que o IME do Android serve, com o contrato do jogo.
 *
 * `MainActivity.setupKeyboardViews` (1.2.8) faz exatamente isto:
 *
 * - cada mudança de texto chama `nativeSetTextboxText`;
 * - a ação 5 chama `nativeReturnKeyPressed` e **insere `\n`** no texto, que o
 *   watcher entrega ao nativo. O newline é o que fecha o envio no chat;
 * - a ação 7 chama `nativeBackPressed`;
 * - Back e Backspace no widget chamam `nativeBackPressed` e
 *   `nativeBackSpacePressed`.
 *
 * O widget original não pode ser usado aqui: o app não tem a classe do guest
 * no classpath, e o `setupKeyboardViews` original troca a raiz da atividade
 * com `setContentView`, o que destruiria o `GuestFrame`. Esta ponte repete o
 * mesmo contrato num `EditText` do host, preso na `decorView`.
 */
@Keep
object GuestKeyboard {
    private const val TAG = "keyboard"

    private val editors = WeakHashMap<Any, Editor>()
    private val imeHeights = WeakHashMap<Any, Int>()

    /** Altura real do IME informada pelos insets da janela do host. */
    @JvmStatic
    fun setImeHeight(activity: Any, height: Int) {
        synchronized(imeHeights) {
            imeHeights[activity] = height
            // O guest MainActivity e a atividade do host são objetos
            // diferentes; a altura fica presa também à decor, que os dois
            // alcançam pela janela.
            (activity as? Activity)?.window?.decorView?.let { imeHeights[it] = height }
        }
    }

    @JvmStatic
    fun imeHeight(activity: Any): Int = synchronized(imeHeights) {
        imeHeights[activity]
            ?: (activity as? Activity)?.window?.decorView?.let { imeHeights[it] }
            ?: 0
    }

    @Keep
    @JvmStatic
    fun show(activity: Any, text: String?, maxLength: Int, limitInput: Boolean, numbersOnly: Boolean) {
        val guest = activity as? Activity ?: return
        guest.runOnUiThread {
            val editor = editors.getOrPut(guest) { Editor(WeakReference(guest)) }
            editor.show(text.orEmpty(), maxLength, limitInput, numbersOnly)
        }
    }

    @JvmStatic
    fun active(): Boolean = synchronized(editors) { editors.values.any { it.isActive() } }

    /** O IME está aberto, mesmo que o campo já tenha perdido o foco. */
    @JvmStatic
    fun imeVisible(): Boolean = synchronized(editors) { editors.values.any { it.visible } }

    /** Chamado quando os insets dizem que o IME fechou por fora do app. */
    @JvmStatic
    fun onImeHidden(activity: Any) {
        val guest = activity as? Activity ?: return
        guest.runOnUiThread {
            editors[guest]?.onImeHidden()
        }
    }

    /** Fecha pelo mesmo caminho do botão da esquerda do chat. */
    @JvmStatic
    fun dismiss(activity: Any): Boolean {
        val guest = activity as? Activity ?: return false
        return synchronized(editors) {
            val editor = editors[guest] ?: return false
            if (editor.visible) {
                guest.runOnUiThread { editor.hideFromUser() }
                true
            } else {
                false
            }
        }
    }

    @Keep
    @JvmStatic
    fun update(activity: Any, text: String?) {
        val guest = activity as? Activity ?: return
        guest.runOnUiThread {
            editors[guest]?.replace(text.orEmpty())
        }
    }

    @Keep
    @JvmStatic
    fun hide(activity: Any) {
        val guest = activity as? Activity ?: return
        guest.runOnUiThread {
            editors.remove(guest)?.hide()
        }
    }

    private class Field(context: Context) : EditText(context) {
        var back: (() -> Unit)? = null

        override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                back?.invoke()
                return true
            }
            return super.onKeyPreIme(keyCode, event)
        }
    }

    private class Editor(private val activity: WeakReference<Activity>) {

        private val guest: Activity? get() = activity.get()

        private var injecting = false

        var visible = false
            private set

        private var field: Field? = null
        private var writing = false

        private val setTextMethod = nativeMethod("nativeSetTextboxText", String::class.java)
        private val returnKeyMethod = nativeMethod("nativeReturnKeyPressed")
        private val backMethod = nativeMethod("nativeBackPressed")
        private val backspaceMethod = nativeMethod("nativeBackSpacePressed")

        private val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!writing) {
                    call(setTextMethod, s?.toString().orEmpty())
                }
            }
        }

        private val actionListener = TextView.OnEditorActionListener { _, actionId, _ ->
            // Valores e ordem iguais a MainActivity.setupKeyboardViews.
            when (actionId) {
                EditorInfo.IME_ACTION_NEXT -> {
                    ArmbatLog.i(TAG, "action NEXT")
                    call(returnKeyMethod)
                    insertNewline()
                    true
                }
                EditorInfo.IME_ACTION_DONE -> {
                    ArmbatLog.i(TAG, "action DONE")
                    call(backMethod)
                    true
                }
                else -> {
                    ArmbatLog.i(TAG, "action $actionId")
                    false
                }
            }
        }

        fun show(text: String, maxLength: Int, limitInput: Boolean, numbersOnly: Boolean) {
            val guest = guest ?: return
            val field = field ?: create(guest, maxLength, limitInput, numbersOnly)
            if (field.parent == null) {
                guest.window?.decorView?.let { decor ->
                    (decor as? ViewGroup)?.addView(field, ViewGroup.LayoutParams(1, 1))
                }
            }
            replace(text)
            call(setTextMethod, text)
            field.requestFocus()
            field.setShowSoftInputOnFocus(true)
            val decor = guest.window?.decorView ?: field
            val imm = guest.getSystemService(InputMethodManager::class.java)
            imm?.restartInput(field)
            imm?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
            androidx.core.view.WindowCompat.getInsetsController(guest.window, field)
                .show(androidx.core.view.WindowInsetsCompat.Type.ime())
            // A janela do guest pode estar a receber o primeiro frame quando o
            // chat abre; um segundo pedido depois do layout evita perder o foco.
            decor.postDelayed({
                field.requestFocus()
                imm?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
            }, 250)
            visible = true
            ArmbatLog.i(TAG, "show: ${text.length} chars")
        }

        private fun create(
            guest: Activity,
            maxLength: Int,
            limitInput: Boolean,
            numbersOnly: Boolean,
        ): Field {
            val field = Field(guest)
            field.isFocusable = true
            field.isFocusableInTouchMode = true
            field.setSingleLine(false)
            field.inputType = 0xA0000
            field.imeOptions = 0x10000005
            if (numbersOnly) {
                field.inputType = InputType.TYPE_CLASS_NUMBER
            }
            field.filters = arrayOf<InputFilter>(InputFilter.LengthFilter(maxLength.coerceAtLeast(1)))
            field.setTextColor(Color.TRANSPARENT)
            field.setBackgroundColor(Color.TRANSPARENT)
            field.includeFontPadding = false
            field.setPadding(0, 0, 0, 0)
            field.isCursorVisible = false
            field.addTextChangedListener(watcher)
            field.setOnEditorActionListener(actionListener)
            field.back = {
                ArmbatLog.i(TAG, "widget back")
                hideFromUser()
            }
            this.field = field
            return field
        }

        /** O mesmo corpo de `updateTextboxText`, sem trocar a raiz. */
        fun replace(text: String) {
            val field = field ?: return
            writing = true
            field.setText(text)
            field.setSelection(field.text.length)
            writing = false
        }

        /**
         * Back e toque fora fecham o teclado sem sair do chat.
         *
         * O estado que esconde o botão de envio mora no
         * `MinecraftKeyboardManager` (`isKeyboardActive` = bit 0 de `[+5]`).
         * O gerenciador é capturado no primeiro `tryEnableKeyboard`; aqui o
         * byte é limpo como `disableKeyboard` faria, e o IME do host fecha.
         * O widget continua vivo, então o próximo toque no campo reabre o IME.
         *
         * Sem a captura (mapa antigo sem o símbolo), resta o botão da esquerda:
         * ele é a mesma chamada nativa, só que por toque.
         */
        fun hideFromUser() {
            // O botão da esquerda é a chamada nativa completa de
            // `_hideKeyboard`: limpa o estado, o foco e mostra o envio.
            if (visible) {
                tapToggle()
            }
            hideImeOnly()
        }

        /**
         * O Android fechou o IME sem passar pelo app (Back do sistema). Aqui
         * só o foco do host é solto: nada de ler memória do guest no thread
         * de UI, que travava a janela inteira.
         */
        fun onImeHidden() {
            if (!visible) return
            field?.clearFocus()
            visible = false
            ArmbatLog.i(TAG, "IME hidden by system")
        }

        /** Fecha o IME e mantém o campo para o próximo toque. */
        private fun hideImeOnly() {
            val guest = guest ?: return
            val field = field ?: return
            field.clearFocus()
            guest.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(field.windowToken, 0)
            visible = false
        }

        /**
         * Fallback: toca o botão da esquerda do chat (seta para baixo), que é
         * a chamada nativa de `_hideKeyboard`.
         */
        fun tapToggle() {
            val guest = guest ?: return
            if (injecting) {
                return
            }
            val decor = guest.window?.decorView ?: return
            val fromInsets = androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
            val ime = if (fromInsets > 0) fromInsets else imeHeight(guest)
            if (ime <= 0) {
                return
            }
            // O chat fica logo acima do IME; o botão da esquerda (a seta para
            // baixo) fica no canto dessa barra. A posição vertical sai do
            // insets real, não é um número fixo de tela: a barra termina em
            // `height - ime`. O x é o centro da seta, não o botão "/" ao lado.
            val x = 54f
            val y = (decor.height - ime - 45).toFloat()
            injecting = true
            try {
                val now = android.os.SystemClock.uptimeMillis()
                val down = android.view.MotionEvent.obtain(
                    now, now, android.view.MotionEvent.ACTION_DOWN, x, y, 0,
                )
                decor.dispatchTouchEvent(down)
                down.recycle()
                val up = android.view.MotionEvent.obtain(
                    now, now + 16, android.view.MotionEvent.ACTION_UP, x, y, 0,
                )
                decor.dispatchTouchEvent(up)
                up.recycle()
                ArmbatLog.i(TAG, "toggle tap at $x,$y ime=$ime")
            } finally {
                injecting = false
            }
        }

        /** O mesmo efeito de `hideKeyboard`: tira o foco e fecha o IME. */
        fun hide() {
            val guest = guest ?: return
            val field = field ?: return
            visible = false
            field.clearFocus()
            guest.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(field.windowToken, 0)
            if (field.parent is ViewGroup) {
                (field.parent as ViewGroup).removeView(field)
            }
            editors.remove(guest)
            this.field = null
        }

        /** O mesmo corpo do listener da ação 5 em `setupKeyboardViews`. */
        private fun insertNewline() {
            val field = field ?: return
            val text = field.text.toString()
            val at = field.selectionEnd.coerceIn(0, text.length)
            field.setText(text.substring(0, at) + "\n" + text.substring(at))
            field.setSelection((at + 1).coerceAtMost(field.text.length))
            ArmbatLog.i(TAG, "newline at $at")
        }

        fun isActive(): Boolean = field?.hasFocus() == true

        private fun nativeMethod(name: String, vararg types: Class<*>): Method? {
            var type: Class<*>? = guest?.javaClass
            while (type != null) {
                val method = runCatching {
                    type.getDeclaredMethod(name, *types).apply { isAccessible = true }
                }.getOrNull()
                if (method != null) {
                    return method
                }
                type = type.superclass
            }
            ArmbatLog.w(TAG, "missing native $name")
            return null
        }

        private fun call(method: Method?, vararg args: Any?) {
            val guest = guest ?: return
            if (method == null) {
                return
            }
            runCatching { method.invoke(guest, *args) }
                .onFailure { ArmbatLog.w(TAG, "native ${method.name}: $it") }
        }
    }
}
