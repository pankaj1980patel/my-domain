package com.mydomain.android

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.mydomain.android.core.SecureModePlan

/**
 * my-domain's Accessibility service: what lets your computers do on this
 * phone what you'd otherwise tap yourself, on any stock phone (no
 * Developer options, no root). You turn it on once in Settings →
 * Accessibility.
 *
 *  - Radios ([switchRadio]): open the switch's settings panel, find the
 *    switch, tap it, check the radio really changed, close the panel. If
 *    the switch can't be found (each maker's Settings looks different) the
 *    panel stays open for you, as without the service.
 *  - Keys ([press]): Back, Home, recent apps, notifications, Quick
 *    Settings, lock the screen.
 *  - Taps and swipes ([touch]): from a computer you share this screen
 *    with, only while you allow control in the sharing notification.
 *
 * It reads screens only while doing one of these, and only Settings'.
 *
 * Secure mode ([SecureMode]) switches it off ([switchOff]) so banking apps
 * work; it can do that by itself after some minutes with no remote control
 * or when a remote-control session ends ([scheduleIdle]), if you asked.
 */
class PhoneHelper : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())

    /** Its last remote use (a tap, key or switch), or when it came on. */
    @Volatile
    private var lastUse = System.currentTimeMillis()
    private val idleCheck = Runnable { checkIdle() }

    override fun onServiceConnected() {
        instance = this
        // Screen elements' names (to find the lock screen's pattern, PIN
        // pad and password field), including ones apps mark unimportant.
        runCatching {
            serviceInfo = serviceInfo.apply {
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
        }
        Log.i(TAG, "on")
        // Secure mode asked for while it was starting: off again.
        if (SecureMode.onHelperConnected(this)) {
            switchOff()
            return
        }
        SecureMode.noteHelperOn(this)
        markUse()
    }

    override fun onDestroy() {
        main.removeCallbacks(idleCheck)
        if (instance === this) instance = null
        SecureMode.noteHelperOff(this)
        SecureMode.changed(this)
        super.onDestroy()
    }

    /** Secure mode: switch itself off (Android takes it out of the list of
     *  enabled services; only you, or adb-granted settings access, can put
     *  it back). */
    fun switchOff() {
        main.removeCallbacks(idleCheck)
        Log.i(TAG, "off (Secure mode)")
        runCatching { disableSelf() }.onFailure { Log.w(TAG, "disableSelf: $it") }
    }

    /** A computer used it just now: the idle timer starts again. */
    fun markUse() {
        lastUse = System.currentTimeMillis()
        scheduleIdle()
    }

    /** (Re)arm "Secure mode after N minutes without remote control". */
    fun scheduleIdle() {
        main.removeCallbacks(idleCheck)
        val next = SecureModePlan.nextCheckMs(SecureMode.idleMinutes(this), lastUse, System.currentTimeMillis(), controlling())
            ?: return
        main.postDelayed(idleCheck, next)
    }

    private fun controlling() = ScreenShareService.current?.controlAllowed == true

    private fun checkIdle() {
        if (SecureModePlan.idleDue(SecureMode.idleMinutes(this), lastUse, System.currentTimeMillis(), controlling())) {
            Log.i(TAG, "idle: Secure mode on")
            SecureMode.turnOn(this)
        } else {
            scheduleIdle()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Open [panel], tap the switch for radio [what] so it's [on], check,
     *  close. [done] gets whether it worked (on the main thread). */
    /**
     * Connect or disconnect paired device [name] in Bluetooth settings
     * ([settings]): a tap on its row, and on the "Disconnect" / OK that some
     * phones ask first; then back once [connected] says it changed. Only
     * ever taps in Settings, and only that device's row or that question.
     */
    fun tapBtDevice(name: String, on: Boolean, settings: Intent, connected: () -> Boolean, done: (Boolean) -> Unit) {
        markUse()
        main.post {
            if (runCatching { startActivity(settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure) {
                done(false)
                return@post
            }
            val start = System.currentTimeMillis()
            var tapped = false
            var confirmed = false
            val step = object : Runnable {
                override fun run() {
                    if (connected() == on) {
                        main.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, CLOSE_DELAY_MS)
                        done(true)
                        return
                    }
                    if (System.currentTimeMillis() - start > BT_TIMEOUT_MS) {
                        Log.w(TAG, "bluetooth $name: row not found or no change; left open")
                        done(false)
                        return
                    }
                    val root = rootInActiveWindow?.takeIf { isSettings(it.packageName) }
                    if (root != null) {
                        if (!tapped) {
                            val row = findText(root, name)
                            if (row != null) {
                                tapped = clickable(row)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                                Log.i(TAG, "bluetooth $name: row tapped=$tapped")
                            }
                        } else if (!on && !confirmed) {
                            // "Disconnect <name>?" — its button.
                            val yes = findButton(root, DISCONNECT_WORDS)
                            if (yes != null) {
                                confirmed = clickable(yes)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                                Log.i(TAG, "bluetooth $name: confirmed=$confirmed (\"${yes.text ?: ""}\")")
                            }
                        }
                    }
                    main.postDelayed(this, STEP_MS)
                }
            }
            main.postDelayed(step, FIRST_LOOK_MS)
        }
    }

    fun switchRadio(what: String, on: Boolean, panel: Intent, done: (Boolean) -> Unit) {
        markUse()
        main.post {
            if (runCatching { startActivity(panel.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure) {
                done(false)
                return@post
            }
            val start = System.currentTimeMillis()
            var tapped = false
            val step = object : Runnable {
                override fun run() {
                    val now = Radios.isOn(this@PhoneHelper, what)
                    if (now == on) {
                        // Changed (or already was): close the panel.
                        main.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, CLOSE_DELAY_MS)
                        done(true)
                        return
                    }
                    if (System.currentTimeMillis() - start > TIMEOUT_MS) {
                        Log.w(TAG, "$what: switch not found or didn't change; left open")
                        done(false)
                        return
                    }
                    // Only ever in Settings: never tap anything in another app
                    // (before the panel opens, another window is in front).
                    val root = rootInActiveWindow?.takeIf { isSettings(it.packageName) }
                    if (!tapped && root != null) {
                        val sw = findSwitch(root, what)
                        if (sw != null && sw.isChecked != on) {
                            tapped = clickable(sw)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                            Log.i(TAG, "$what: tapped=$tapped (${sw.className}, \"${sw.text ?: sw.contentDescription ?: ""}\")")
                        }
                    }
                    main.postDelayed(this, STEP_MS)
                }
            }
            main.postDelayed(step, FIRST_LOOK_MS)
        }
    }

    /**
     * Answer Android's "share your screen" prompt that this app just opened
     * for a computer allowed to see this screen. Seen on Android 14+ (vivo,
     * Android 17): 1. "Record or share your screen": the scope set to
     * "Share entire screen" (not one app), then Continue; 2. vivo only,
     * "Screen sharing protection": its switches and "Don't remind me
     * again" left as you set them, then Start. Older Android: one "Start
     * now". Only in System UI's own prompt, for [CAPTURE_MS]; anything it
     * doesn't recognise is left for you to tap.
     */
    fun acceptCapture() {
        markUse()
        val start = System.currentTimeMillis()
        // Each tap waits for the screen to change (a list opening, the
        // scope's new value, the next screen) before the next look.
        var waitUntil = 0L
        var listOpen = false
        val step = object : Runnable {
            override fun run() {
                val now = System.currentTimeMillis()
                if (ScreenShareService.current != null) return Unit.also { Log.i(TAG, "capture prompt: sharing") }
                if (now - start > CAPTURE_MS) return Unit.also { Log.w(TAG, "capture prompt: not answered; left for you") }
                if (now >= waitUntil) {
                    val roots = runCatching { windows.mapNotNull { it.root } }.getOrDefault(emptyList())
                        .filter { it.packageName == SYSTEM_UI }
                    val tapped = if (listOpen) pickWholeScreen(roots) else nextTap(roots)
                    if (tapped != null) waitUntil = now + tapped
                }
                main.postDelayed(this, STEP_MS / 2)
            }

            /** The scope list is open: "Share entire screen". */
            private fun pickWholeScreen(roots: List<AccessibilityNodeInfo>): Long? {
                for (r in roots) {
                    val option = findText(r, ENTIRE_SCREEN)?.takeIf { it.viewIdResourceName != SCOPE_VALUE } ?: continue
                    listOpen = false
                    Log.i(TAG, "capture prompt: whole screen picked=${press(option)}")
                    return SETTLE_MS
                }
                // The list didn't open (or closed): look at the prompt again.
                listOpen = false
                return null
            }

            /** The prompt's next step: the scope, Continue, or Start. */
            private fun nextTap(roots: List<AccessibilityNodeInfo>): Long? {
                for (r in roots) {
                    // vivo's second screen: Start.
                    val yes = r.findAccessibilityNodeInfosByViewId(VIVO_START).firstOrNull()
                    if (yes != null && r.findAccessibilityNodeInfosByViewId(VIVO_REMIND).isNotEmpty()) {
                        Log.i(TAG, "capture prompt: protection screen, started=${press(yes)}")
                        return SETTLE_MS
                    }
                    val dialog = r.findAccessibilityNodeInfosByViewId(DIALOG_ID).firstOrNull()
                    val button = r.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull() ?: continue
                    val scope = r.findAccessibilityNodeInfosByViewId(SCOPE_VALUE).firstOrNull()
                        ?: r.findAccessibilityNodeInfosByViewId(SCOPE_SPINNER).firstOrNull()
                    if (scope != null && !ENTIRE_SCREEN.any { it in ownText(scope) }) {
                        val ok = press(scope)
                        Log.i(TAG, "capture prompt: scope list opened=$ok")
                        listOpen = ok
                        return SETTLE_MS
                    }
                    // Only the prompt's own button (older Android: no scope).
                    if (dialog != null || START_WORDS.any { it in ownText(button) || it in rowText(button) }) {
                        Log.i(TAG, "capture prompt: continue=${press(button)}")
                        return SETTLE_MS
                    }
                }
                return null
            }
        }
        main.postDelayed(step, FIRST_LOOK_MS / 2)
    }

    /**
     * Enter [secret] on the lock screen (PhoneUnlock): taps a PIN's digits,
     * fills the password field, or draws the pattern through [dots] (1-9,
     * row by row) on System UI's pattern view. Once; [done] says whether
     * the phone is unlocked a moment later. Never logs the secret.
     */
    fun enterUnlock(kind: String, secret: String, dots: List<Int>, done: (Boolean) -> Unit) {
        markUse()
        val km = getSystemService(android.app.KeyguardManager::class.java)
        val pm = getSystemService(android.os.PowerManager::class.java)
        val start = System.currentTimeMillis()
        fun ms() = System.currentTimeMillis() - start
        var onAt = -1L       // when the screen came on (not the always-on display)
        var swipedAt = -1L   // the last swipe up
        var swiped = 0
        var lastSeen = ""
        var lastBounds: android.graphics.Rect? = null
        val step = object : Runnable {
            override fun run() {
                if (km?.isKeyguardLocked != true) return done(true)
                if (ms() > UNLOCK_MS) {
                    unlockNote("unlock: the $kind screen didn't come up (${ms()} ms, swipes $swiped)")
                    return done(false)
                }
                val all = runCatching { windows }.getOrDefault(emptyList())
                val roots = all.mapNotNull { it.root }.filter { it.packageName == SYSTEM_UI }
                val entered = roots.firstNotNullOfOrNull { r ->
                    when (kind) {
                        "probe" -> null
                        "pattern" -> patternView(r)?.let { v ->
                            // Only once it has stopped moving (it slides in):
                            // dots drawn mid-slide land in the wrong place.
                            val b = android.graphics.Rect().also { v.getBoundsInScreen(it) }
                            if (b != lastBounds) { lastBounds = b; null } else drawPattern(v, dots)
                        }
                        "pin" -> pinPad(r)?.let { tapPin(it, secret) }
                        else -> passwordField(r)?.let { typePassword(it, secret) }
                    }
                }
                if (entered != null) {
                    unlockNote("unlock: $kind entered=$entered at ${ms()} ms (screen on ${onAt} ms, swipes $swiped)")
                    watchUnlocked(km, System.currentTimeMillis(), done)
                    return
                }
                // An unlock screen is up (maybe not the kind asked for): never
                // swipe over it (a swipe across a pattern draws on it).
                val bouncer = roots.any { r ->
                    patternView(r) != null || pinPad(r) != null || passwordField(r) != null ||
                        BOUNCER_IDS.any { id -> r.findAccessibilityNodeInfosByViewId(id).any { it.isVisibleToUser } }
                }
                if (kind == "probe") {
                    val seen = "interactive=${pm?.isInteractive} sysui=${roots.size} bouncer=$bouncer " +
                        BOUNCER_IDS.filter { id -> roots.any { r -> r.findAccessibilityNodeInfosByViewId(id).isNotEmpty() } } +
                        " pattern(any)=${roots.any { r -> PATTERN_IDS.any { r.findAccessibilityNodeInfosByViewId(it).isNotEmpty() } }}"
                    if (seen != lastSeen) { lastSeen = seen; unlockNote("probe: ${ms()} ms $seen") }
                }
                val entry = roots.any { r -> patternView(r) != null || pinPad(r) != null || passwordField(r) != null }
                if (entry && kind == "probe") return done(false).also {
                    val hits = roots.flatMap { r ->
                        listOfNotNull(
                            "pattern".takeIf { patternView(r) != null },
                            "pin".takeIf { pinPad(r) != null },
                            "password".takeIf { passwordField(r) != null },
                        ) + BOUNCER_IDS.filter { id -> r.findAccessibilityNodeInfosByViewId(id).any { it.isVisibleToUser } }
                    }
                    unlockNote("probe: unlock screen up at ${ms()} ms (screen on $onAt ms, swipes $swiped): $hits")
                }
                if (!bouncer) {
                    // Still the lock screen itself: once the screen is really
                    // on (a swipe on the always-on display does nothing), flick
                    // up to its unlock screen; again if it hasn't come up.
                    if (onAt < 0 && pm?.isInteractive == true && roots.isNotEmpty()) onAt = ms()
                    val ready = onAt >= 0 && ms() - onAt >= SWIPE_AFTER_ON_MS
                    val again = swipedAt < 0 || ms() - swipedAt >= SWIPE_AGAIN_MS
                    if (ready && again && swiped < 3) {
                        swiped++
                        swipedAt = ms()
                        if (kind == "probe") unlockNote("probe: ${ms()} ms swipe $swiped")
                        // From the middle (the wallpaper; the bottom has the
                        // notifications on some phones), on the real screen size.
                        val (w, h) = ScreenShare.realSize(this@PhoneHelper)
                        touch(w / 2f, h * 0.6f, w / 2f, h * 0.25f, SWIPE_MS)
                    }
                }
                main.postDelayed(this, UNLOCK_STEP_MS)
            }
        }
        main.post(step)
    }

    /** After entering: say so the moment the phone unlocks (or, after a
     *  while, that it didn't). */
    private fun watchUnlocked(km: android.app.KeyguardManager?, from: Long, done: (Boolean) -> Unit) {
        val check = object : Runnable {
            override fun run() {
                val waited = System.currentTimeMillis() - from
                if (km?.isKeyguardLocked != true) {
                    unlockNote("unlock: unlocked ${waited} ms after entering")
                    return done(true)
                }
                if (waited > UNLOCK_CHECK_MS) return done(false)
                main.postDelayed(this, UNLOCK_STEP_MS)
            }
        }
        main.postDelayed(check, UNLOCK_STEP_MS)
    }

    /** System UI's pattern view: the 3×3 dots' square. */
    private fun patternView(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        PATTERN_IDS.firstNotNullOfOrNull { id ->
            root.findAccessibilityNodeInfosByViewId(id).firstOrNull { it.isVisibleToUser }
        }

    /** Draw through [dots] (1-9, row by row) as one finger that never
     *  lifts, built dot by dot: each piece ends exactly on a dot, and the
     *  end of a piece is always sent as a touch point, so the lock screen
     *  sees a touch on every dot even at speed (one long quick stroke is
     *  only sampled once a frame and can jump past a dot). */
    private fun drawPattern(view: AccessibilityNodeInfo, dots: List<Int>): Boolean {
        val r = android.graphics.Rect().also { view.getBoundsInScreen(it) }
        if (r.isEmpty || dots.isEmpty()) return false
        // The dots sit in a square, centred in the view.
        val side = minOf(r.width(), r.height()).toFloat()
        val left = r.left + (r.width() - side) / 2f
        val top = r.top + (r.height() - side) / 2f
        val points = dots.map { d ->
            val col = (d - 1) % 3
            val row = (d - 1) / 3
            android.graphics.PointF(left + side * (2 * col + 1) / 6f, top + side * (2 * row + 1) / 6f)
        }
        val first = points[0]
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // No continued strokes before Android 8: one slow stroke.
            val path = android.graphics.Path().apply {
                moveTo(first.x, first.y); points.drop(1).forEach { lineTo(it.x, it.y) }
            }
            val ms = (dots.size * 200L).coerceIn(500L, 2_500L)
            val g = runCatching {
                android.accessibilityservice.GestureDescription.Builder()
                    .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, ms)).build()
            }.getOrNull() ?: return false
            return runCatching { dispatchGesture(g, null, null) }.getOrDefault(false)
        }
        // Piece 0: finger down, resting on the first dot.
        val pieces = ArrayList<Pair<android.graphics.Path, Long>>()
        pieces += android.graphics.Path().apply { moveTo(first.x, first.y); lineTo(first.x + 1f, first.y) } to PATTERN_HOLD_MS
        var at = android.graphics.PointF(first.x + 1f, first.y)
        for (p in points.drop(1)) {
            pieces += android.graphics.Path().apply { moveTo(at.x, at.y); lineTo(p.x, p.y) } to PATTERN_DOT_MS
            at = p
        }
        // Rest on the last dot before lifting.
        pieces += android.graphics.Path().apply { moveTo(at.x, at.y); lineTo(at.x + 1f, at.y) } to PATTERN_HOLD_MS
        drawStart = android.os.SystemClock.uptimeMillis()
        return drawPiece(pieces, 0, null)
    }

    /** An unlock line in logcat and the debug lab file (vivo mutes a
     *  chatty app's logcat). Never the secret. */
    private fun unlockNote(line: String) { Log.i(TAG, line); com.mydomain.android.core.Core.labLog(line) }

    @Volatile private var drawStart = 0L

    /** Send piece [i] as the continuation of [prev], then the next one. */
    @android.annotation.TargetApi(Build.VERSION_CODES.O)
    private fun drawPiece(
        pieces: List<Pair<android.graphics.Path, Long>>,
        i: Int,
        prev: android.accessibilityservice.GestureDescription.StrokeDescription?,
    ): Boolean {
        val (path, ms) = pieces[i]
        val more = i < pieces.size - 1
        val stroke = runCatching {
            prev?.continueStroke(path, 0, ms, more)
                ?: android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, ms, more)
        }.getOrNull() ?: return false
        val gesture = android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build()
        val cb = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: android.accessibilityservice.GestureDescription?) {
                if (!more) unlockNote("unlock: pattern drawn in ${android.os.SystemClock.uptimeMillis() - drawStart} ms")
                else if (!drawPiece(pieces, i + 1, stroke)) unlockNote("unlock: pattern piece ${i + 1} not sent")
            }
            override fun onCancelled(g: android.accessibilityservice.GestureDescription?) {
                unlockNote("unlock: pattern cancelled at piece $i")
            }
        }
        return runCatching { dispatchGesture(gesture, cb, main) }.getOrDefault(false)
    }

    /** The PIN pad: its 0-9 keys (by id, else by their digit). */
    private fun pinPad(root: AccessibilityNodeInfo): Map<Char, AccessibilityNodeInfo>? {
        val keys = HashMap<Char, AccessibilityNodeInfo>()
        for (d in '0'..'9') {
            val byId = root.findAccessibilityNodeInfosByViewId("$SYSTEM_UI:id/key$d").firstOrNull()
            val node = byId ?: findNode(root) { n ->
                n.isVisibleToUser && (n.text?.toString()?.trim() == d.toString()) && n.className?.contains("EditText") != true
            }
            node?.let { keys[d] = it }
        }
        return keys.takeIf { it.size == 10 }
    }

    private fun tapPin(keys: Map<Char, AccessibilityNodeInfo>, pin: String): Boolean {
        if (pin.any { it !in keys }) return false
        pin.forEachIndexed { i, c -> main.postDelayed({ press(keys.getValue(c)) }, i * 90L) }
        // Phones that want OK after the PIN.
        main.postDelayed({
            rootInActiveWindow?.findAccessibilityNodeInfosByViewId("$SYSTEM_UI:id/key_enter")?.firstOrNull()?.let { press(it) }
        }, pin.length * 90L + 150)
        return true
    }

    /** The password field. */
    private fun passwordField(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        findNode(root) { n -> n.isPassword && n.isEditable && n.isVisibleToUser }

    private fun typePassword(field: AccessibilityNodeInfo, password: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, password)
        }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        main.postDelayed({
            val ime = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else {
                false
            }
            if (!ime) rootInActiveWindow?.findAccessibilityNodeInfosByViewId("$SYSTEM_UI:id/key_enter")?.firstOrNull()?.let { press(it) }
        }, 150)
        return true
    }

    /** The first node under [root] (itself included) that [match]es. */
    private fun findNode(root: AccessibilityNodeInfo, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (match(root)) return root
        for (i in 0 until root.childCount) root.getChild(i)?.let { c -> findNode(c, match)?.let { return it } }
        return null
    }

    /** Click [n] (or the row that takes its taps); where the click action
     *  does nothing (vivo's pop-up lists), a tap on its middle instead. */
    private fun press(n: AccessibilityNodeInfo): Boolean {
        val target = clickable(n) ?: n
        if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val r = android.graphics.Rect().also { target.getBoundsInScreen(it) }
        if (r.isEmpty) return false
        return touch(r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), 60)
    }

    /** The text box that has focus now (editable), or null. */
    private fun focusedField(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    /** What [field] holds, less its hint (an empty box reports its hint as text). */
    private fun fieldText(field: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && field.isShowingHintText) return ""
        return field.text?.toString() ?: ""
    }

    /** What this helper last put in a box (the computer's keyboard): its
     *  node, text, cursor and when. A box's own report lags behind a fast
     *  typist (the next letters would overwrite the last), and a password
     *  box reports only dots, so the helper goes by its own copy while it
     *  is the one typing there. */
    private var typedNode: AccessibilityNodeInfo? = null
    private var typedText = ""
    private var typedCursor = 0
    private var typedAt = 0L

    /** [field]'s text and selection as this helper should see them: its
     *  own copy for the box it just typed into (always for a password box),
     *  else what the box says. A password box it hasn't typed into yet
     *  starts empty (its dots say nothing of what's there). */
    private fun current(field: AccessibilityNodeInfo): Triple<String, Int, Int> {
        // A password box's own copy holds only while its dots still match it:
        // the box was cleared (sent, signed in) or typed into on the phone itself.
        // Its report lags a fast typist, so a fresh copy is trusted either way.
        val fresh = android.os.SystemClock.uptimeMillis() - typedAt < TYPED_FRESH_MS
        val mine = typedNode == field &&
            (fresh || (field.isPassword && fieldText(field).length == typedText.length))
        if (mine) return Triple(typedText, typedCursor, typedCursor)
        if (field.isPassword) return Triple("", 0, 0)
        val now = fieldText(field)
        val (a, b) = selection(field, now.length)
        return Triple(now, a, b)
    }

    /** Put [text] in [field] with the cursor at [cursor]. */
    private fun setField(field: AccessibilityNodeInfo, text: String, cursor: Int): Boolean {
        val set = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, set)) return false
        val at = cursor.coerceIn(0, text.length)
        moveCursor(field, at)
        typedNode = field
        typedText = text
        typedCursor = at
        typedAt = android.os.SystemClock.uptimeMillis()
        return true
    }

    private fun moveCursor(field: AccessibilityNodeInfo, at: Int): Boolean {
        val sel = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, at)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, at)
        }
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
    }

    /** The cursor (or selection) in [field], within [len]. */
    private fun selection(field: AccessibilityNodeInfo, len: Int): Pair<Int, Int> {
        val a = field.textSelectionStart.takeIf { it in 0..len } ?: len
        val b = field.textSelectionEnd.takeIf { it in 0..len } ?: a
        return minOf(a, b) to maxOf(a, b)
    }

    /** Type [text] at the cursor of the focused box (a computer's keyboard
     *  while it controls this screen); false if no box has focus. */
    fun typeText(text: String): Boolean {
        markUse()
        val field = focusedField() ?: return false
        val (now, a, b) = current(field)
        return setField(field, now.substring(0, a) + text + now.substring(b), a + text.length)
    }

    /** A computer's key while it controls this screen: Backspace and Enter
     *  in the focused box, Esc is Back, arrows move about (Android 13+) or
     *  the cursor (a whole character at a time: an emoji is one). */
    fun editKey(key: String): Boolean {
        markUse()
        val field = focusedField()
        when (key) {
            "esc" -> return performGlobalAction(GLOBAL_ACTION_BACK)
            "backspace" -> {
                field ?: return false
                val (now, a, b) = current(field)
                if (a == b && a == 0) return true
                val from = if (a == b) now.offsetByCodePoints(a, -1) else a
                return setField(field, now.substring(0, from) + now.substring(b), from)
            }
            "enter" -> {
                if (field != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                ) return true
                return if (Build.VERSION.SDK_INT >= 33) performGlobalAction(20) else false
            }
            "left", "right" -> if (field != null) {
                val (now, a, b) = current(field)
                val at = when {
                    a != b -> if (key == "left") a else b
                    key == "left" -> if (a == 0) 0 else now.offsetByCodePoints(a, -1)
                    else -> if (b >= now.length) now.length else now.offsetByCodePoints(b, 1)
                }
                if (!moveCursor(field, at)) return false
                if (typedNode == field) {
                    typedCursor = at
                    typedAt = android.os.SystemClock.uptimeMillis()
                }
                return true
            }
        }
        return press("dpad_$key")
    }

    /** Press a phone key; false if [key] is unknown or it didn't work. */
    fun press(key: String): Boolean {
        markUse()
        val action = when (key) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return false
            // A TV's D-pad (TvRemote; Android 13+: GLOBAL_ACTION_DPAD_UP .. _CENTER).
            "dpad_up" -> if (Build.VERSION.SDK_INT >= 33) 16 else return false
            "dpad_down" -> if (Build.VERSION.SDK_INT >= 33) 17 else return false
            "dpad_left" -> if (Build.VERSION.SDK_INT >= 33) 18 else return false
            "dpad_right" -> if (Build.VERSION.SDK_INT >= 33) 19 else return false
            "dpad_center" -> if (Build.VERSION.SDK_INT >= 33) 20 else return false
            else -> return false
        }
        return performGlobalAction(action)
    }

    /** Touch the screen at ([x], [y]) and move to ([x2], [y2]) over [ms]
     *  milliseconds, in screen pixels: a tap, a long press (held still) or
     *  a swipe. Only for a computer you share this screen with and allowed
     *  control (ScreenShare.onInput). Played on the main thread, in the
     *  order they came; false if it couldn't be built. */
    fun touch(x: Float, y: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val gesture = runCatching {
            val path = android.graphics.Path().apply {
                moveTo(x, y)
                lineTo(x2, y2)
            }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, ms.coerceIn(1, 3_000))
            android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build()
        }.onFailure { Log.w(TAG, "touch: $it") }.getOrNull() ?: return false
        main.post {
            markUse()
            if (!runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)) Log.w(TAG, "touch not played")
        }
        return true
    }

    companion object {
        private const val TAG = "mydomain_helper"
        /** How long the helper trusts its own copy of a box it typed into
         *  over the box's report (which lags behind fast typing). */
        private const val TYPED_FRESH_MS = 1_500L
        /** The panel's first draw. */
        private const val FIRST_LOOK_MS = 700L
        private const val STEP_MS = 300L
        private const val TIMEOUT_MS = 6_000L
        /** How long it looks for the screen-capture prompt. */
        private const val CAPTURE_MS = 12_000L
        /** How long it waits for the PIN / pattern / password screen. */
        private const val UNLOCK_MS = 6_000L
        /** After entering it: unlocked by then, or not. */
        private const val UNLOCK_CHECK_MS = 3_000L
        // Unlock pacing: look every 50 ms. Right after the screen went off,
        // the dismiss request brings up the unlock screen itself (vivo:
        // ~0.15 s after the screen is on); from a real sleep it doesn't, so
        // flick up 0.25 s after the screen is on if it hasn't come, and again
        // 0.9 s later.
        private const val UNLOCK_STEP_MS = 50L
        private const val SWIPE_AFTER_ON_MS = 250L
        private const val SWIPE_AGAIN_MS = 900L
        private const val SWIPE_MS = 120L
        // Pattern drawing: the rest on the first and last dot, and each
        // dot-to-dot move. One touch-sample step (~16 ms) each: a piece's
        // end is always sent and lands on a dot, so 9 dots take ~0.25 s.
        private const val PATTERN_HOLD_MS = 16L
        private const val PATTERN_DOT_MS = 16L
        private const val SYSTEM_UI = "com.android.systemui"
        private const val DIALOG_ID = "com.android.systemui:id/screen_share_permission_dialog"
        private const val SCOPE_SPINNER = "com.android.systemui:id/screen_share_mode_spinner"
        private const val SCOPE_VALUE = "com.android.systemui:id/real_screen_share_mode_spinner"
        private const val VIVO_START = "com.android.systemui:id/yes"
        private const val VIVO_REMIND = "com.android.systemui:id/not_show_again"
        /** After a tap: the screen changes before the next look. */
        private const val SETTLE_MS = 800L
        /** Any lock screen's unlock screen (the bouncer), shown. */
        private val BOUNCER_IDS = listOf(
            "com.android.systemui:id/keyguard_bouncer_frame",
            "com.android.systemui:id/keyguard_security_container",
        )
        /** Lock screens' pattern views: vivo's, then stock Android's. */
        private val PATTERN_IDS = listOf(
            "com.android.systemui:id/vivo_lock_pattern_view",
            "com.android.systemui:id/lockPatternView",
        )
        private val ENTIRE_SCREEN = listOf("entire screen", "whole screen", "full screen")
        private val START_WORDS = listOf("start now", "start", "share screen", "continue")

        /** The first node under [root] whose own text has one of [words]. */
        private fun findText(root: AccessibilityNodeInfo, words: List<String>): AccessibilityNodeInfo? {
            val t = ownText(root)
            if (words.any { it in t }) return root
            for (i in 0 until root.childCount) root.getChild(i)?.let { c -> findText(c, words)?.let { return it } }
            return null
        }
        /** Long enough to see the switch move. */
        private const val CLOSE_DELAY_MS = 600L

        val KEYS = listOf("back", "home", "recents", "notifications", "quick_settings", "lock")

        @Volatile
        var instance: PhoneHelper? = null
            private set

        /** On, and able to act now (Settings can't open over the lock screen). */
        fun ready(ctx: Context): Boolean {
            if (instance == null) return false
            val km = ctx.getSystemService(KeyguardManager::class.java)
            return km?.isKeyguardLocked != true
        }

        /** Turned on in Settings → Accessibility (it may still be starting). */
        fun enabled(ctx: Context): Boolean {
            val me = ComponentName(ctx, PhoneHelper::class.java).flattenToString()
            val list = runCatching {
                Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull()
            return SecureModePlan.contains(list, me)
        }

        /** Words a radio's switch is labelled with (English; the panel's
         *  first switch is the fallback for Wi-Fi and Bluetooth). */
        private val LABELS = mapOf(
            "wifi" to listOf("wi-fi", "wifi", "wlan"),
            "bluetooth" to listOf("bluetooth"),
            "airplane" to listOf("airplane", "aeroplane", "flight"),
            "data" to listOf("mobile data", "cellular data", "mobile network"),
            "hotspot" to listOf("hotspot", "tethering"),
            "location" to listOf("location"),
        )

        /** The switch for [what] in this window: a checkable node labelled
         *  (itself or its row) with one of the radio's words. */
        fun findSwitch(root: AccessibilityNodeInfo, what: String): AccessibilityNodeInfo? {
            val words = LABELS[what] ?: return null
            val switches = mutableListOf<AccessibilityNodeInfo>()
            collect(root, switches)
            val says = { t: String -> words.any { it in t } }
            // Its own label first (vivo: the row's Switch is described
            // "Bluetooth"), then its row's, then the page's first switch.
            switches.firstOrNull { says(ownText(it)) }?.let { return it }
            switches.firstOrNull { says(rowText(it)) }?.let { return it }
            return if (what == "wifi" || what == "bluetooth" || what == "location") switches.firstOrNull() else null
        }

        private const val BT_TIMEOUT_MS = 15_000L

        /** A confirm button for disconnecting (English, then the usual OK). */
        private val DISCONNECT_WORDS = listOf("disconnect", "ok", "yes")

        /** The node whose own text is exactly [text] (a device's row). */
        fun findText(root: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
            val want = text.trim().lowercase()
            fun walk(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (n.text?.toString()?.trim()?.lowercase() == want) return n
                for (i in 0 until n.childCount) n.getChild(i)?.let { c -> walk(c)?.let { return it } }
                return null
            }
            return walk(root)
        }

        /** A button whose text is one of [words], in that order of preference.
         *  Some makers' buttons (vivo's) are plain text in a clickable box:
         *  text with a clickable parent counts too, but never a dialog's
         *  title ("Disconnect" over "Disconnect"). */
        fun findButton(root: AccessibilityNodeInfo, words: List<String>): AccessibilityNodeInfo? {
            val found = mutableListOf<AccessibilityNodeInfo>()
            fun pressable(n: AccessibilityNodeInfo): Boolean {
                if (n.isClickable || n.className?.contains("Button") == true) return true
                if (n.viewIdResourceName?.endsWith("alertTitle") == true) return false
                var p = n.parent
                repeat(2) { if (p?.isClickable == true) return true; p = p?.parent }
                return false
            }
            fun walk(n: AccessibilityNodeInfo) {
                val t = n.text?.toString()?.trim()?.lowercase()
                if (t != null && t in words && pressable(n)) found += n
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
            }
            walk(root)
            return words.firstNotNullOfOrNull { w -> found.firstOrNull { it.text?.toString()?.trim()?.lowercase() == w } }
        }

        /** Settings, or a maker's own Settings app. */
        fun isSettings(pkg: CharSequence?): Boolean = pkg?.toString()?.lowercase()?.contains("settings") == true

        private fun ownText(n: AccessibilityNodeInfo): String =
            "${n.text ?: ""} ${n.contentDescription ?: ""}".lowercase()

        private fun collect(n: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
            if (n.isCheckable && n.isEnabled) out += n
            for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, out) }
        }

        /** The text of a switch and of the row it sits in (two levels up). */
        private fun rowText(sw: AccessibilityNodeInfo): String {
            val row = sw.parent?.parent ?: sw.parent ?: sw
            val sb = StringBuilder()
            fun walk(n: AccessibilityNodeInfo, depth: Int) {
                n.text?.let { sb.append(it).append(' ') }
                n.contentDescription?.let { sb.append(it).append(' ') }
                if (depth < 4) for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
            }
            walk(row, 0)
            return sb.toString().lowercase()
        }

        /** The node to click: the switch, or the row that handles its taps. */
        private fun clickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            var cur: AccessibilityNodeInfo? = n
            repeat(4) {
                if (cur?.isClickable == true) return cur
                cur = cur?.parent
            }
            return n
        }
    }
}
