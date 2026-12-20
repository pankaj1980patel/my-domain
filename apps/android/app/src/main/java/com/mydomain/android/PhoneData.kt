package com.mydomain.android

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone as P
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mydomain.android.core.AppScope
import com.mydomain.android.core.Core
import org.json.JSONArray
import org.json.JSONObject

/**
 * This phone's texts, call history and contacts for your computers (core
 * `features::phone_data`): the core lets through only requests from a
 * device allowed "phone" here (you're asked: Allow once / Always / Don't
 * allow), and this reads the providers and answers. Android's own
 * permissions (SMS, call log, contacts) are asked for the first time
 * they're needed, from a notification if the app isn't open.
 *
 * Texts sent from a computer go out from this phone's SIM (`SmsManager`);
 * Android files them under Sent like any app's (this app isn't the
 * default SMS app).
 */
object PhoneData {
    private const val TAG = "PhoneData"

    /** Extra on MainActivity's intent: ask for these permissions (from the
     *  "wants to see your messages" notification). */
    const val EXTRA_ASK = "ask_phone_data"
    private const val NOTE_ID = 7312
    private const val ASK_EVERY_MS = 60_000L
    @Volatile private var askedAt = 0L
    /** How long a text may take to leave the phone before we say "queued". */
    private const val SENT_WAIT_S = 10L

    private const val CHANGED_DEBOUNCE_MS = 2_000L
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val watching = HashSet<String>()
    // Held here: the resolver doesn't keep an observer alive on its own.
    private val observer = object : android.database.ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            main.removeCallbacks(tell)
            main.postDelayed(tell, CHANGED_DEBOUNCE_MS)
        }
    }
    private val tell = Runnable {
        AppScope.bg("phone data changed") { Core.engine()?.phoneDataChanged() }
    }

    /** Tell the computers that show these lists when texts, calls or
     *  contacts change (one note per burst, 2 s after the last change), so
     *  they don't have to ask again and again. Watches what Android lets
     *  this app read now; call again after a permission is granted. */
    @Synchronized
    fun watch(ctx: Context) {
        val app = ctx.applicationContext
        val sources = listOf(
            Triple("sms", Manifest.permission.READ_SMS, Telephony.Sms.CONTENT_URI),
            Triple("calls", Manifest.permission.READ_CALL_LOG, CallLog.Calls.CONTENT_URI),
            Triple("contacts", Manifest.permission.READ_CONTACTS, ContactsContract.Contacts.CONTENT_URI),
        )
        for ((name, perm, uri) in sources) {
            if (name in watching || !granted(app, perm)) continue
            val ok = runCatching { app.contentResolver.registerContentObserver(uri, true, observer) }
                .onFailure { Log.w(TAG, "can't watch $name", it) }.isSuccess
            if (ok) watching += name
        }
    }

    /** What each kind of request needs from Android. */
    private fun needs(what: String): List<String> = when (what) {
        "sms_threads", "sms_thread" -> listOf(Manifest.permission.READ_SMS, Manifest.permission.READ_CONTACTS)
        "sms_send" -> listOf(Manifest.permission.SEND_SMS)
        "call_log" -> listOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS)
        "contacts" -> listOf(Manifest.permission.READ_CONTACTS)
        else -> emptyList()
    }

    /** Everything this asks Android for (MainActivity's prompt). */
    fun permissions(): Array<String> = arrayOf(
        Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS,
        Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS,
        Manifest.permission.CALL_PHONE,
    )

    private fun granted(ctx: Context, p: String) =
        ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    /** Placing a call from a computer (the "call" action) is allowed. */
    fun canCall(ctx: Context) = granted(ctx, Manifest.permission.CALL_PHONE)

    /** `phone_data_request` (core): read or send, then answer. Off the
     *  event thread: a provider query can take a while. */
    fun onRequest(ctx: Context, o: JSONObject) {
        val from = o.optString("from")
        val req = o.optString("req")
        val what = o.optString("what")
        val args = o.optJSONObject("args") ?: JSONObject()
        if (from.isEmpty() || req.isEmpty()) return
        val app = ctx.applicationContext
        AppScope.bg("phone data") {
            val engine = Core.engine() ?: return@bg
            watch(app)
            val missing = needs(what).filterNot { granted(app, it) }
            // Contacts only add names: the lists work without them.
            val blocking = missing.filter { it != Manifest.permission.READ_CONTACTS || what == "contacts" }
            // Ask only for what the request can't do without: a person who
            // said no to Contacts isn't asked again at every request.
            if (blocking.isNotEmpty()) askAccess(app, from)
            if (blocking.isNotEmpty()) {
                engine.phoneDataReply(from, req, what, "[]", null, "no_access")
                return@bg
            }
            val result = runCatching {
                when (what) {
                    "sms_threads" -> threads(app, args.optInt("offset"), args.optInt("limit", 50))
                    "sms_thread" -> thread(app, args.optString("thread"), args.optInt("offset"), args.optInt("limit", 50))
                    "call_log" -> calls(app, args.optInt("offset"), args.optInt("limit", 50))
                    "contacts" -> contacts(app, args.optString("query"), args.optInt("offset"), args.optInt("limit", 50))
                    "sms_send" -> send(app, args.optString("to"), args.optString("body"), Core.peerName(from))
                    else -> Page(JSONArray(), false)
                }
            }
            result.onSuccess { page ->
                val offset = args.optInt("offset")
                val limit = args.optInt("limit", 50)
                // A page too big for one frame is cut here, so the computer
                // still gets a "next" that continues right after it.
                var items = page.items
                var more = page.more
                var kept = items.length()
                var text = items.toString()
                while (text.length > MAX_REPLY_CHARS && kept > 1) {
                    kept = (kept * 2 / 3).coerceAtLeast(1)
                    items = JSONArray((0 until kept).map { items.get(it) })
                    text = items.toString()
                    more = true
                }
                val next = if (more) (offset + (if (kept < limit) kept else limit)).toULong() else null
                engine.phoneDataReply(from, req, what, text, next, null)
            }.onFailure {
                Log.w(TAG, "$what failed", it)
                // A fixed word, never the exception's own text.
                val code = when {
                    it is SecurityException -> "no_access"
                    it is IllegalStateException && it.message in SEND_CODES -> it.message!!
                    else -> "failed"
                }
                engine.phoneDataReply(from, req, what, "[]", null, code)
            }
        }
    }

    /** Most characters of items in one answer; the core's own cap is 512 KB
     *  of bytes, and text may take 3 bytes a character. */
    private const val MAX_REPLY_CHARS = 150_000
    private val SEND_CODES = setOf("not_sent", "no_sms")

    /** What Android lets this app do for a computer now: (label, allowed). */
    fun status(ctx: Context): List<Pair<Int, Boolean>> = listOf(
        R.string.phone_perm_texts to (granted(ctx, Manifest.permission.READ_SMS) && granted(ctx, Manifest.permission.SEND_SMS)),
        R.string.phone_perm_calls to granted(ctx, Manifest.permission.READ_CALL_LOG),
        R.string.phone_perm_contacts to granted(ctx, Manifest.permission.READ_CONTACTS),
        R.string.phone_perm_calling to granted(ctx, Manifest.permission.CALL_PHONE),
    )

    private class Page(val items: JSONArray, val more: Boolean)

    private inline fun Cursor.each(limit: Int, f: (Cursor) -> Unit): Boolean {
        var n = 0
        while (moveToNext()) {
            if (n == limit) return true
            f(this)
            n++
        }
        return false
    }

    private fun Cursor.str(col: String): String = getColumnIndex(col).let { if (it >= 0) getString(it).orEmpty() else "" }
    private fun Cursor.long(col: String): Long = getColumnIndex(col).let { if (it >= 0) getLong(it) else 0L }
    private fun Cursor.int(col: String): Int = getColumnIndex(col).let { if (it >= 0) getInt(it) else 0 }

    /** Names for numbers, from Contacts (empty without access). */
    private class Names(private val ctx: Context) {
        private val can = granted(ctx, Manifest.permission.READ_CONTACTS)
        private val seen = HashMap<String, String>()

        fun of(number: String): String {
            if (!can || number.isBlank()) return ""
            return seen.getOrPut(number) {
                runCatching {
                    val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
                    ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0).orEmpty() else ""
                    }.orEmpty()
                }.getOrDefault("")
            }
        }
    }

    /** Conversations, newest first: the latest message of each thread. */
    private fun threads(ctx: Context, offset: Int, limit: Int): Page {
        val names = Names(ctx)
        val out = JSONArray()
        val seen = HashSet<Long>()
        val unread = HashMap<Long, Int>()
        val cols = arrayOf(Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ)
        val latest = ArrayList<JSONObject>()
        // Newest messages first; the first one of a thread is its latest.
        // Bounded: enough messages for a few hundred threads.
        ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, cols, null, null, "${Telephony.Sms.DATE} DESC LIMIT 5000")?.use { c ->
            while (c.moveToNext()) {
                val t = c.long(Telephony.Sms.THREAD_ID)
                if (c.int(Telephony.Sms.READ) == 0 && c.int(Telephony.Sms.TYPE) == Telephony.Sms.MESSAGE_TYPE_INBOX) unread[t] = (unread[t] ?: 0) + 1
                if (!seen.add(t)) continue
                latest += JSONObject()
                    .put("thread", t.toString())
                    .put("address", c.str(Telephony.Sms.ADDRESS))
                    .put("snippet", c.str(Telephony.Sms.BODY).take(200))
                    .put("date", c.long(Telephony.Sms.DATE))
                    .put("sent", c.int(Telephony.Sms.TYPE) != Telephony.Sms.MESSAGE_TYPE_INBOX)
            }
        }
        val page = latest.drop(offset).take(limit)
        page.forEach { o ->
            val t = o.getString("thread").toLong()
            out.put(o.put("name", names.of(o.getString("address"))).put("unread", unread[t] ?: 0))
        }
        return Page(out, latest.size > offset + limit)
    }

    /** One conversation's messages, newest first. */
    private fun thread(ctx: Context, thread: String, offset: Int, limit: Int): Page {
        val id = thread.toLongOrNull() ?: return Page(JSONArray(), false)
        val out = JSONArray()
        val cols = arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.STATUS)
        var more = false
        ctx.contentResolver.query(
            Telephony.Sms.CONTENT_URI, cols, "${Telephony.Sms.THREAD_ID} = ?", arrayOf(id.toString()),
            "${Telephony.Sms.DATE} DESC LIMIT ${limit + 1} OFFSET $offset",
        )?.use { c ->
            more = c.each(limit) {
                val type = it.int(Telephony.Sms.TYPE)
                out.put(
                    JSONObject()
                        .put("id", it.long(Telephony.Sms._ID).toString())
                        .put("address", it.str(Telephony.Sms.ADDRESS))
                        .put("body", it.str(Telephony.Sms.BODY))
                        .put("date", it.long(Telephony.Sms.DATE))
                        .put("sent", type != Telephony.Sms.MESSAGE_TYPE_INBOX)
                        .put("failed", type == Telephony.Sms.MESSAGE_TYPE_FAILED)
                        .put("pending", type == Telephony.Sms.MESSAGE_TYPE_OUTBOX || type == Telephony.Sms.MESSAGE_TYPE_QUEUED),
                )
            }
        }
        // Read on this phone too, as when you open it here: not changed
        // (only the default SMS app may mark messages read).
        return Page(out, more)
    }

    /** Calls, newest first. */
    private fun calls(ctx: Context, offset: Int, limit: Int): Page {
        val names = Names(ctx)
        val out = JSONArray()
        val cols = arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION)
        var more = false
        val uri = CallLog.Calls.CONTENT_URI.buildUpon()
            .appendQueryParameter(CallLog.Calls.LIMIT_PARAM_KEY, (limit + 1).toString())
            .appendQueryParameter(CallLog.Calls.OFFSET_PARAM_KEY, offset.toString())
            .build()
        ctx.contentResolver.query(uri, cols, null, null, "${CallLog.Calls.DATE} DESC")?.use { c ->
            more = c.each(limit) {
                val number = it.str(CallLog.Calls.NUMBER)
                val kind = when (it.int(CallLog.Calls.TYPE)) {
                    CallLog.Calls.INCOMING_TYPE -> "in"
                    CallLog.Calls.OUTGOING_TYPE -> "out"
                    CallLog.Calls.MISSED_TYPE -> "missed"
                    CallLog.Calls.REJECTED_TYPE -> "rejected"
                    CallLog.Calls.BLOCKED_TYPE -> "blocked"
                    CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
                    else -> "other"
                }
                out.put(
                    JSONObject()
                        .put("id", it.long(CallLog.Calls._ID).toString())
                        .put("number", number)
                        .put("name", it.str(CallLog.Calls.CACHED_NAME).ifEmpty { names.of(number) })
                        .put("kind", kind)
                        .put("date", it.long(CallLog.Calls.DATE))
                        .put("duration", it.long(CallLog.Calls.DURATION)),
                )
            }
        }
        return Page(out, more)
    }

    /** People with a phone number, by name; [query] filters by name or
     *  number. Each person once, with their numbers. */
    private fun contacts(ctx: Context, query: String, offset: Int, limit: Int): Page {
        val cols = arrayOf(P.CONTACT_ID, P.DISPLAY_NAME_PRIMARY, P.NUMBER, P.TYPE, P.LABEL, P.STARRED)
        val uri = if (query.isBlank()) P.CONTENT_URI else Uri.withAppendedPath(P.CONTENT_FILTER_URI, Uri.encode(query))
        val people = LinkedHashMap<Long, JSONObject>()
        ctx.contentResolver.query(uri, cols, null, null, "${P.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC")?.use { c ->
            while (c.moveToNext()) {
                val id = c.long(P.CONTACT_ID)
                val person = people.getOrPut(id) {
                    JSONObject()
                        .put("id", id.toString())
                        .put("name", c.str(P.DISPLAY_NAME_PRIMARY))
                        .put("starred", c.int(P.STARRED) == 1)
                        .put("numbers", JSONArray())
                }
                val number = c.str(P.NUMBER)
                val numbers = person.getJSONArray("numbers")
                val norm = PhoneNumberUtils.normalizeNumber(number)
                val dup = (0 until numbers.length()).any { PhoneNumberUtils.normalizeNumber(numbers.getJSONObject(it).optString("number")) == norm }
                if (number.isNotBlank() && !dup) {
                    val label = P.getTypeLabel(ctx.resources, c.int(P.TYPE), c.str(P.LABEL)).toString()
                    numbers.put(JSONObject().put("number", number).put("label", label))
                }
            }
        }
        val all = people.values.toList()
        val out = JSONArray()
        all.drop(offset).take(limit).forEach { out.put(it) }
        return Page(out, all.size > offset + limit)
    }

    /** Send [body] to [to] from this phone's SIM. */
    private fun send(ctx: Context, to: String, body: String, fromName: String): Page {
        val sms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ctx.getSystemService(SmsManager::class.java)
        else @Suppress("DEPRECATION") SmsManager.getDefault()
        if (sms == null) throw IllegalStateException("no_sms")
        val parts = sms.divideMessage(body)
        // Android says whether the radio took each part: wait for that (a
        // few seconds at most) so "no signal" or "airplane mode" reaches
        // the computer instead of a "Sent" that never was.
        val action = "com.mydomain.android.SMS_SENT." + System.nanoTime()
        val latch = java.util.concurrent.CountDownLatch(parts.size)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val rx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (resultCode != android.app.Activity.RESULT_OK) failed.set(true)
                latch.countDown()
            }
        }
        ContextCompat.registerReceiver(ctx, rx, android.content.IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val sent = ArrayList<PendingIntent>()
            for (k in parts.indices) {
                sent += PendingIntent.getBroadcast(
                    ctx, k, Intent(action).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
                )
            }
            if (parts.size > 1) sms.sendMultipartTextMessage(to, null, parts, sent, null)
            else sms.sendTextMessage(to, null, body, sent[0], null)
            latch.await(SENT_WAIT_S, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            runCatching { ctx.unregisterReceiver(rx) }
        }
        if (failed.get()) throw IllegalStateException("not_sent")
        Log.i(TAG, "text sent for $fromName (${parts.size} part(s))")
        return Page(JSONArray(), false)
    }

    /** Android's permissions for these aren't granted yet: ask (the app
     *  opens to its prompt when it can, else a notification does). */
    fun askAccess(ctx: Context, from: String) {
        val now = System.currentTimeMillis()
        if (now - askedAt < ASK_EVERY_MS) return
        askedAt = now
        val app = ctx.applicationContext
        val open = Intent(app, MainActivity::class.java).putExtra(EXTRA_ASK, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Core.visible && runCatching { app.startActivity(open) }.isSuccess) return
        val who = Core.peerName(from).ifBlank { app.getString(R.string.gallery_ask_someone) }
        val text = app.getString(R.string.phone_data_ask_text, who)
        val pi = PendingIntent.getActivity(app, NOTE_ID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(app, DeviceActions.CH_LINKS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(app.getString(R.string.phone_data_ask_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { app.getSystemService(android.app.NotificationManager::class.java)?.notify(NOTE_ID, n) }
    }

    /** Place a call to [number] from this phone (the "call" action, from a
     *  computer allowed control or "phone"). */
    fun call(ctx: Context, number: String): Boolean {
        if (!canCall(ctx)) return false.also { askAccess(ctx, "") }
        if (number.isBlank() || number.length > 64 || !number.all { it.isDigit() || it in " +-().#*" }) return false
        val tm = ctx.getSystemService(android.telecom.TelecomManager::class.java) ?: return false
        return runCatching {
            tm.placeCall(Uri.fromParts("tel", number, null), android.os.Bundle())
            true
        }.onFailure { Log.w(TAG, "call failed", it) }.getOrDefault(false)
    }
}
