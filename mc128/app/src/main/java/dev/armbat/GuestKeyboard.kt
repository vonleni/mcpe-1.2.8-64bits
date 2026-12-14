package dev.armbat

import android.app.Activity
import android.graphics.Color
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.Keep
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * The text box Minecraft opens for chat and for every other text field.
 *
 * The game builds a hidden `PopupWindow` (`MainActivity.setupKeyboardViews`)
 * and expects its `EditText` to become the input method's target. That only
 * holds while the activity is a real window of the platform. In the container
 * the guest's decor is transplanted into the host activity's view tree, so the
 * popup is added through the guest's window manager while the IME is attached
 * to the host window: on most devices the popup either never becomes the
 * served view (the keyboard stays closed) or is rejected as a bad token.
 *
 * [dev.armbat.GuestDex] points `showKeyboard` and `hideKeyboard` here instead.
 * The editor below is an ordinary view of the host's tree, so the host IME can
 * serve it. Every character still reaches the game through the same native
 * methods its own text box called, which keeps the chat, command completion and
 * the cursor contract unchanged.
 */
@Keep
object GuestKeyboard {
    private const val TAG = "keyboard"

    /** One editor per guest activity; a chat is one text box at a time. */
    private val editors = WeakHashMap<Any, Editor>()

    /** The guest's `showKeyboard(String, int, boolean, boolean)`. */
    @Keep
    @JvmStatic
    fun show(activity: Any, text: String?, maxLength: Int, limitInput: Boolean, numbersOnly: Boolean) {
        val guest = activity as? Activity ?: return
        guest.runOnUiThread {
            val editor = editors.getOrPut(guest) { Editor(WeakReference(guest)) }
            editor.show(text.orEmpty(), maxLength, limitInput, numbersOnly)
        }
    }

    /** Whether a guest text box is the current IME target. */
    @JvmStatic
    fun active(): Boolean = synchronized(editors) { editors.isNotEmpty() }

    /**
     * The guest's `updateTextboxText(String)`, used when the game itself
     * replaces the contents (command completion is the common case). It must
     * not reach the original method: with no popup, that method would call
     * `setupKeyboardViews` again and recreate the broken window.
     */
    @Keep
    @JvmStatic
    fun update(activity: Any, text: String?) {
        val guest = activity as? Activity ?: return
        guest.runOnUiThread {
            editors[guest]?.replace(text.orEmpty())
        }
    }

    /** The guest's `hideKeyboard()`. */
    @Keep
    @JvmStatic
    fun hide(activity: Any) {
        val guest = activity as? Activity ?: return
        guest.runOnUiThread {
            editors.remove(guest)?.hide()
        }
    }

    /**
     * The host-side text box.
     *
     * It is attached to the guest's decor, which is already inside the host
     * window. A one-pixel transparent view is enough: Android asks the served
     * view for an input connection, not for its size, and the game's own box was
     * hidden the same way. Being in the host tree is what lets the host IME
     * connect to it.
     */
    private class Editor(private val activity: WeakReference<Activity>) :
        EditText(activity.get()) {

        private val guest: Activity? get() = activity.get()

        /** Guards the initial text and programmatic selection from the watcher. */
        private var writing = false

        /** The native callbacks are looked up once; a hidden activity is gone. */
        private val setTextMethod = nativeMethod("nativeSetTextboxText", String::class.java)
        private val returnKeyMethod = nativeMethod("nativeReturnKeyPressed")
        private val backMethod = nativeMethod("nativeBackPressed")

        private val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!writing) {
                    call(setTextMethod, s?.toString().orEmpty())
                }
            }
        }

        init {
            isSingleLine = true
            isCursorVisible = false
            setTextColor(Color.TRANSPARENT)
            setBackgroundColor(Color.TRANSPARENT)
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            addTextChangedListener(watcher)
            setOnEditorActionListener { _, actionId, event ->
                val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                    event.action == KeyEvent.ACTION_DOWN
                if (isSendAction(actionId) || enter) {
                    send()
                    true
                } else {
                    false
                }
            }
        }

        /**
         * Some keyboards do not deliver the action to the editor listener:
         * Gboard can send Enter as a key event, and a few IMEs call
         * `performEditorAction` directly on the connection. Catch both here so
         * the button at the right of the keyboard always reaches the game.
         */
        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val base = super.onCreateInputConnection(outAttrs) ?: return null
            return object : InputConnectionWrapper(base, true) {
                override fun performEditorAction(actionCode: Int): Boolean {
                    if (isSendAction(actionCode)) {
                        send()
                        return true
                    }
                    return super.performEditorAction(actionCode)
                }

                override fun sendKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_ENTER) {
                        if (event.action == KeyEvent.ACTION_DOWN) send()
                        return true
                    }
                    return super.sendKeyEvent(event)
                }
            }
        }

        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                send()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        private fun isSendAction(action: Int): Boolean =
            action == EditorInfo.IME_ACTION_SEND ||
                action == EditorInfo.IME_ACTION_DONE ||
                action == EditorInfo.IME_ACTION_GO

        /**
         * The game's own return-key path. Do not hide the keyboard here: the
         * native side closes the chat and calls hideKeyboard itself. Hiding
         * first drops the focus the callback is using.
         */
        private fun send() {
            call(setTextMethod, text.toString())
            call(returnKeyMethod)
        }

        fun show(text: String, maxLength: Int, limitInput: Boolean, numbersOnly: Boolean) {
            val guest = guest ?: return
            // A repeated showKeyboard (onResume does one) must not overwrite what
            // the player has already typed while the same box is open.
            if (parent == null) {
                filters = if (maxLength > 0) {
                    arrayOf(InputFilter.LengthFilter(maxLength))
                } else {
                    emptyArray()
                }
                inputType = if (numbersOnly) {
                    InputType.TYPE_CLASS_NUMBER
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                writing = true
                setText(text)
                setSelection(this.text.length)
                writing = false
                val decor = guest.window?.decorView as? ViewGroup ?: return
                decor.addView(
                    this,
                    FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START),
                )
            } else if (!hasFocus()) {
                writing = true
                setText(text)
                setSelection(this.text.length)
                writing = false
            }
            // The original setup sets the text and lets its watcher tell native
            // about it. The host editor suppresses that watcher for the initial
            // value, so it has to send the same initial text explicitly.
            call(setTextMethod, this.text.toString())
            post {
                requestFocus()
                guest.getSystemService(InputMethodManager::class.java)
                    ?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        /** Replaces the box contents without echoing them back to native. */
        fun replace(text: String) {
            writing = true
            setText(text)
            setSelection(this.text.length)
            writing = false
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            guest?.let { editors.remove(it) }
        }

        fun hide() {
            val guest = guest ?: return
            val manager = guest.getSystemService(InputMethodManager::class.java)
            manager?.hideSoftInputFromWindow(windowToken, 0)
            clearFocus()
            (parent as? ViewGroup)?.removeView(this)
            editors.remove(guest)
        }

        override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                call(backMethod)
                hide()
            }
            return super.onKeyPreIme(keyCode, event)
        }

        private fun nativeMethod(name: String, vararg types: Class<*>): java.lang.reflect.Method? =
            runCatching {
                val method = (guest ?: return null).javaClass.getDeclaredMethod(name, *types)
                method.isAccessible = true
                method
            }.onFailure { ArmbatLog.w(TAG, "native $name: $it") }.getOrNull()

        private fun call(method: java.lang.reflect.Method?, vararg args: Any?) {
            val guest = guest ?: return
            if (method == null) {
                ArmbatLog.w(TAG, "missing native method")
                return
            }
            runCatching { method.invoke(guest, *args) }
                .onFailure { ArmbatLog.w(TAG, "native ${method.name}: $it") }
        }
    }
}
