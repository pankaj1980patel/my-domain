package com.mydomain.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import com.mydomain.android.core.Core
import com.mydomain.android.ui.LocalToast
import com.mydomain.android.ui.MdTheme
import com.mydomain.android.ui.PREF_TOUCHPAD_SECURE
import com.mydomain.android.ui.PhoneScreenViewer

/**
 * Another phone's screen, full screen (its page's "View screen"): the
 * picture it shares, live, and, when its owner allows control and its
 * helper is on, taps, swipes and Back / Home / Recents played there. Its own
 * screen like the touchpad's, so it sits between the bars and turns with
 * the phone. The picture isn't kept, and screenshots are blocked while it
 * shows (the same "block screenshots" setting as the touchpad's).
 */
class PhoneScreenActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val node = intent.getStringExtra(EXTRA_NODE) ?: return finish()
        val secure = getSharedPreferences("md", Context.MODE_PRIVATE).getBoolean(PREF_TOUCHPAD_SECURE, true)
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val toast: (String) -> Unit = { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
        setContent {
            MdTheme {
                CompositionLocalProvider(LocalToast provides toast) {
                    PhoneScreenViewer(node, onClose = ::finish)
                }
            }
        }
    }

    // On screen counts as the app being visible (see Core.setVisible).
    override fun onStart() {
        super.onStart()
        Core.setVisible(true)
    }

    override fun onStop() {
        super.onStop()
        Core.setVisible(false)
    }

    companion object {
        private const val EXTRA_NODE = "node"

        fun open(ctx: Context, node: String) {
            ctx.startActivity(Intent(ctx, PhoneScreenActivity::class.java).putExtra(EXTRA_NODE, node))
        }
    }
}
