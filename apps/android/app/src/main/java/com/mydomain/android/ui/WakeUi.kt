package com.mydomain.android.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.AppScope
import com.mydomain.android.core.Core
import com.mydomain.android.core.Core.str
import com.mydomain.android.core.LinkState
import com.mydomain.android.core.Presences
import com.mydomain.android.core.isLive
import com.mydomain.android.core.linkStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How long a wake waits for the device to come online. */
private const val WAKE_WAIT_MS = 60_000L

/** How often it tries again meanwhile. */
private const val WAKE_RETRY_MS = 10_000L

/**
 * Wake: the one way to reach a device that's asleep or offline, from any
 * screen (mirrors the desktop's lib/wake.ts). It connects, which pushes the
 * device awake (the core's connect sends the push), and, for a computer
 * that may be woken over the network, sends the Wake-on-LAN packet too. A
 * toast says what's happening ("Waking I2405 via push…") and when it's
 * connected; `then` runs once it is ("Wake it and view screen"). It runs on
 * the app's scope, so leaving the screen doesn't stop it.
 */
object Waker {
    /** Nodes being woken now. */
    private val waking = mutableStateMapOf<String, Boolean>()

    fun isWaking(node: String): Boolean = waking[node] == true

    fun wake(node: String, toast: (String) -> Unit, then: (() -> Unit)? = null) {
        if (isLive(linkStateOf(node))) {
            then?.invoke()
            return
        }
        if (isWaking(node)) return
        waking[node] = true
        val name = Core.peerName(node)
        toast(str(R.string.wake_via_push, name))
        AppScope.scope.launch {
            // A computer that said it may be woken over the network: the packet too.
            if (Core.canWake(node)) runCatching { Core.wake(node) }
            runCatching { Core.connect(node) }
            val until = System.currentTimeMillis() + WAKE_WAIT_MS
            var lastTry = System.currentTimeMillis()
            var ok = false
            while (System.currentTimeMillis() < until) {
                delay(250)
                val s = withContext(Dispatchers.Main) { linkStateOf(node) }
                if (isLive(s)) {
                    ok = true
                    break
                }
                if (System.currentTimeMillis() - lastTry > WAKE_RETRY_MS && s != LinkState.Connecting && s != LinkState.Waking) {
                    lastTry = System.currentTimeMillis()
                    runCatching { Core.connect(node) }
                }
            }
            withContext(Dispatchers.Main) {
                waking.remove(node)
                if (ok) {
                    toast(str(R.string.wake_connected, name))
                    then?.invoke()
                } else {
                    val asleep = Presences.map[node]?.state == "asleep"
                    toast(str(if (asleep) R.string.wake_still_asleep else R.string.wake_no_answer_push, name))
                }
            }
        }
    }
}

/**
 * Wake on a device's page while it isn't online: one full-width button,
 * "Waking…" with a spinner while it runs.
 */
@Composable
fun WakeIt(node: String, modifier: Modifier = Modifier.fillMaxWidth()) {
    val toast = LocalToast.current
    val s = linkStateOf(node)
    if (isLive(s) && !Waker.isWaking(node)) return
    if (Waker.isWaking(node)) {
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(16.dp), color = T.accent, strokeWidth = 2.dp)
            Muted(str(R.string.wake_via_push, Core.peerName(node)), Modifier.announce())
        }
    } else {
        PrimaryButton(str(R.string.wake_button), { Waker.wake(node, toast) }, modifier, icon = R.drawable.ic_lucide_link_2)
    }
}

/** Wake as a small button (device rows). */
@Composable
fun WakeSmall(node: String) {
    val toast = LocalToast.current
    if (Waker.isWaking(node)) {
        CircularProgressIndicator(Modifier.size(18.dp), color = T.accent, strokeWidth = 2.dp)
    } else {
        GhostButton(str(R.string.wake_button), { Waker.wake(node, toast) }, small = true, icon = R.drawable.ic_lucide_link_2)
    }
}
