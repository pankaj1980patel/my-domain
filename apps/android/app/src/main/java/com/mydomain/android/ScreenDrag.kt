package com.mydomain.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * A computer dragging on its picture of this screen (`point` and `button`
 * input events): one finger that goes down, moves and comes up here.
 * With the helper (Android 8+) it's a continued gesture, else Shizuku's
 * `input motionevent` (Android 11+), else one swipe when it comes up.
 *
 * The finger comes up by itself when the computer goes quiet (it repeats
 * its spot every second while holding), so nothing stays pressed.
 * Everything here runs on the main thread.
 */
object ScreenDrag {
    private const val TAG = "mydomain_screen"
    private const val QUIET_MS = 4_000L

    private val main = Handler(Looper.getMainLooper())
    private var finger: Finger? = null
    private var owner = ""
    /** The newest spot from [owner], in screen pixels. */
    private var x = 0f
    private var y = 0f
    private val quiet = Runnable { lift() }

    /** [from]'s pointer is at ([px], [py]): where a finger goes down next,
     *  or moves to now. */
    fun point(from: String, px: Float, py: Float) = main.post {
        if (finger != null && from != owner) return@post
        owner = from
        x = px
        y = py
        finger?.let {
            it.move(px, py)
            arm()
        }
    }

    /** [from] pressed or let go, at its last [point]. */
    fun button(from: String, down: Boolean) = main.post {
        if (from != owner) return@post
        if (!down) {
            lift()
        } else if (finger == null) {
            finger = newFinger().also { it.down(x, y) }
            arm()
        }
    }

    /** Control or the share ended (all of it, or [from]'s). */
    fun cancel(from: String? = null) = main.post { if (from == null || from == owner) lift() }

    private fun arm() {
        main.removeCallbacks(quiet)
        main.postDelayed(quiet, QUIET_MS)
    }

    private fun lift() {
        main.removeCallbacks(quiet)
        finger?.up(x, y)
        finger = null
    }

    private fun newFinger(): Finger {
        val helper = PhoneHelper.instance
        return when {
            helper != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> StrokeFinger(helper)
            helper == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Privileged.ready() -> ShellFinger()
            else -> SwipeFinger(helper)
        }
    }

    private interface Finger {
        fun down(x: Float, y: Float)
        fun move(x: Float, y: Float)
        fun up(x: Float, y: Float)
    }

    /** The helper's gesture, continued piece by piece: the next piece goes
     *  once the last has played (sent sooner, it would cancel it), straight
     *  to the newest spot. */
    @RequiresApi(Build.VERSION_CODES.O)
    private class StrokeFinger(private val helper: PhoneHelper) : Finger {
        private var stroke: GestureDescription.StrokeDescription? = null
        /** Where the last piece ended, and where the finger should be. */
        private var atX = 0f
        private var atY = 0f
        private var toX = 0f
        private var toY = 0f
        private var playing = false
        private var moved = false
        private var lifting = false
        private var gone = false

        override fun down(x: Float, y: Float) {
            helper.markUse()
            atX = x
            atY = y
            move(x, y)
        }

        override fun move(x: Float, y: Float) {
            moved = moved || stroke == null || x != toX || y != toY
            toX = x
            toY = y
            next()
        }

        override fun up(x: Float, y: Float) {
            lifting = true
            move(x, y)
        }

        private fun next() {
            if (playing || gone || (!moved && !lifting)) return
            // A piece that stays put still needs some length (as the
            // lock-screen pattern's rests do).
            val endX = if (toX == atX && toY == atY) toX + 1f else toX
            val path = Path().apply {
                moveTo(atX, atY)
                lineTo(endX, toY)
            }
            val more = !lifting
            val piece = runCatching {
                stroke?.continueStroke(path, 0, PIECE_MS, more)
                    ?: GestureDescription.StrokeDescription(path, 0, PIECE_MS, more)
            }.getOrNull()
            val sent = piece != null && runCatching {
                helper.dispatchGesture(GestureDescription.Builder().addStroke(piece).build(), done, main)
            }.getOrDefault(false)
            if (!sent) {
                gone = true
                Log.w(TAG, "drag not played")
                return
            }
            stroke = piece
            atX = endX
            atY = toY
            moved = false
            playing = true
            if (!more) gone = true
        }

        private val done = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                playing = false
                next()
            }

            // Another gesture or a real touch took over: this finger is up.
            override fun onCancelled(g: GestureDescription?) {
                playing = false
                gone = true
            }
        }

        private companion object {
            const val PIECE_MS = 16L
        }
    }

    /** Shizuku's `input motionevent`: one process per step, so moves that
     *  pile up behind a slow one become the newest. */
    private class ShellFinger : Finger {
        @Volatile private var to: Pair<Float, Float>? = null

        override fun down(x: Float, y: Float) = send("DOWN", x, y)

        override fun move(x: Float, y: Float) {
            val queued = to != null
            to = x to y
            if (queued) return
            ScreenShare.touchShell.execute {
                val (px, py) = to ?: return@execute
                to = null
                run("MOVE", px, py)
            }
        }

        override fun up(x: Float, y: Float) {
            to = null
            send("UP", x, y)
        }

        private fun send(action: String, x: Float, y: Float) =
            ScreenShare.touchShell.execute { run(action, x, y) }

        private fun run(action: String, x: Float, y: Float) {
            Privileged.run("input", "motionevent", action, "$x", "$y")
        }
    }

    /** No way to hold a finger down: the whole drag as one swipe (a hold as
     *  a long press) when it comes up. */
    private class SwipeFinger(private val helper: PhoneHelper?) : Finger {
        private var fromX = 0f
        private var fromY = 0f
        private var at = 0L

        override fun down(x: Float, y: Float) {
            fromX = x
            fromY = y
            at = SystemClock.uptimeMillis()
        }

        override fun move(x: Float, y: Float) = Unit

        override fun up(x: Float, y: Float) {
            val ms = (SystemClock.uptimeMillis() - at).coerceIn(1, 3_000)
            ScreenShare.touchShell.execute {
                val ok = helper?.touch(fromX, fromY, x, y, ms)
                    ?: Privileged.run("input", "swipe", "$fromX", "$fromY", "$x", "$y", "$ms")
                if (!ok) Log.w(TAG, "drag not played")
            }
        }
    }
}
