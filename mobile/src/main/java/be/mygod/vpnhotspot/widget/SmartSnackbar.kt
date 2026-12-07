package be.mygod.vpnhotspot.widget

import android.annotation.SuppressLint
import android.os.Looper
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import be.mygod.vpnhotspot.App.Companion.app
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.util.NoRootNotice
import be.mygod.vpnhotspot.util.Services
import be.mygod.vpnhotspot.util.readableMessage

class SmartSnackbar private constructor(
    private val text: CharSequence,
) {
    internal class Request(
        val text: CharSequence,
        val actionText: CharSequence?,
        val action: (() -> Unit)?,
    )

    companion object {
        private var composeHandler: ((Request) -> Boolean)? = null

        fun make(@StringRes text: Int): SmartSnackbar = make(app.getText(text))
        fun make(text: CharSequence = "") = SmartSnackbar(text)

        /** No root is normal: its note goes through [NoRootNotice] (one toast, once ever). */
        fun make(e: Throwable): SmartSnackbar {
            if (e.stackTraceToString().let { "NoShellException" in it || "Root shell is not available" in it }) {
                return make(R.string.error_no_root)
            }
            return make(e.readableMessage)
        }

        @MainThread
        internal fun registerComposeHandler(
            handler: (Request) -> Boolean,
        ): AutoCloseable {
            composeHandler = handler
            return AutoCloseable { if (composeHandler === handler) composeHandler = null }
        }
    }

    private var actionText: CharSequence? = null
    private var action: (() -> Unit)? = null
    private var toastDuration = Toast.LENGTH_LONG

    fun show() {
        if (Looper.myLooper() == Looper.getMainLooper()) showOnMain() else Services.mainHandler.post(::showOnMain)
    }

    @MainThread
    private fun showOnMain() {
        if (text.isEmpty()) return
        if (NoRootNotice.matches(text)) {
            // Never a snackbar: one toast on first run only.
            NoRootNotice.once()?.let { Toast.makeText(app, it, Toast.LENGTH_LONG).show() }
            return
        }
        if (composeHandler?.invoke(Request(text, actionText, action)) != true) {
            @SuppressLint("ShowToast")
            Toast.makeText(app, text, toastDuration).show()
        }
    }

    fun action(@StringRes id: Int, listener: () -> Unit) {
        actionText = app.getText(id)
        action = listener
    }

    fun shortToast() = apply {
        toastDuration = Toast.LENGTH_SHORT
    }
}
