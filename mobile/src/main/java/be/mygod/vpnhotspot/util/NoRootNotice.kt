package be.mygod.vpnhotspot.util

import android.content.Context
import android.widget.Toast
import be.mygod.vpnhotspot.App.Companion.app
import be.mygod.vpnhotspot.R

/**
 * Not having root is normal. The plain-words note is shown as one toast, once ever (the flag is saved on disk),
 * and every other place that would show the raw root error (snackbars, repeated toasts) stays silent.
 */
object NoRootNotice {
    private const val KEY = "no_root_notice_shown"

    fun matches(text: CharSequence?): Boolean {
        if (text == null) return false
        val s = text.toString()
        return "Root shell is not available" in s || "NoShellException" in s ||
                s == app.getString(R.string.error_no_root)
    }

    /** The text to show once, or null if it was already shown on this install. */
    @Synchronized
    fun once(): CharSequence? {
        if (app.pref.getBoolean(KEY, false)) return null
        app.pref.edit().putBoolean(KEY, true).commit()
        return app.getText(R.string.error_no_root)
    }

    fun toast(context: Context, text: CharSequence, duration: Int = Toast.LENGTH_LONG) {
        val shown = if (matches(text)) once() ?: return else text
        Toast.makeText(context, shown, duration).show()
    }
}
