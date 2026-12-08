package be.mygod.vpnhotspot.util

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import be.mygod.vpnhotspot.App.Companion.app
import be.mygod.vpnhotspot.R

/**
 * Not having root is normal. The plain-words explanation is shown as an in-app card (never a toast), once ever:
 * the flag is saved when the user taps Ok. Every other place that would show the raw root error stays silent.
 */
object NoRootNotice {
    private const val KEY = "no_root_notice_shown"

    /** True while the card should be on screen. Read by the app's root composable. */
    var visible by mutableStateOf(false)
        private set

    fun matches(text: CharSequence?): Boolean {
        if (text == null) return false
        val s = text.toString()
        return "Root shell is not available" in s || "NoShellException" in s ||
                s == app.getString(R.string.error_no_root)
    }

    /** Ask for the card. Does nothing if the user already dismissed it on this install. */
    fun request() {
        if (app.pref.getBoolean(KEY, false)) return
        Services.mainHandler.post { visible = true }
    }

    /** The user tapped Ok. */
    fun dismiss() {
        app.pref.edit().putBoolean(KEY, true).commit()
        visible = false
    }

    /** Kept for call sites that used to toast: a no-root error becomes the card, anything else stays a toast. */
    fun toast(context: Context, text: CharSequence, duration: Int = Toast.LENGTH_LONG) {
        if (matches(text)) request() else Toast.makeText(context, text, duration).show()
    }
}
