package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

typealias Line = ChatLine

/** The conversation lives here, outside any activity, so a rotation or a recreate mid-send loses nothing. */
object ChatModel {
    private fun Line(mine: Boolean, text: String, pending: Boolean = false, failed: Boolean = false) = ChatLine(mine, text, pending, failed, ++seqCounter)
    private var seqCounter = 0L

    val lines = mutableListOf<Line>()
    var historyNote: String? = null
    var draft = ""
    var image: ByteArray? = null
    var imageNote: String? = null
    var busy = false
    /** A photo is being prepared; Send waits. [photoGen] changes when it is removed, so a late result is dropped. */
    var preparing = false
    private var photoGen = 0
    /** The page currently showing the conversation, if any. */
    var page: ChatPage? = null

    /** Opens the live subscription; device tests replace it so nothing connects to a Muse. */
    @Volatile var subscriber: ChatSubscriber = ChatClient.PythonSubscriber
    /** How long to wait before subscribing again after it ended or couldn't open, while the page is showing. */
    @Volatile var retryMs = 3000L

    private class Live(val owner: Any = Any()) { var subscription: ChatSubscription? = null }
    private var current: Live? = null
    /** The line showing "Muse is answering…" for the send in flight, and the replies already attached to lines. */
    private var waitingLine: Line? = null
    private val bound = object : LinkedHashMap<String, Line>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Line>?) = size > 32
    }
    private val retry = Runnable { startLive() }
    /** The line the last send's result filled in, for a moment: a reply that only now reaches the page is already on it. */
    private var lastFinal: Line? = null
    private var lastFinalAt = 0L
    private const val GRACE_MS = 5000L

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** Opens and closes subscriptions and relays send outcomes to Python, one at a time, off the main thread. */
    private val live = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val app get() = GadgetApplication.app

    fun refresh() { page?.render() }
    fun showImageNote(text: String) { imageNote = text; page?.photoChanged() }

    private var historyRequests = 0
    private var historyApplied = 0
    /** The lines the last history answer made, and when: a live event for one of them just after is the same message. */
    private val fromHistory = mutableListOf<Line>()
    private val consumed = HashSet<Line>()
    private var historyAt = 0L

    private fun inHistoryGrace() = fromHistory.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - historyAt < GRACE_MS

    /**
     * Fetch the history each time the page opens, unless a send is in flight. The answer is merged, not swapped in: lines
     * made after the request (live events, a send) stay after the history, and the history rows they already cover are left
     * out. An answer older than one already applied is dropped.
     */
    fun loadHistory() {
        if (busy) return
        val id = ++historyRequests
        val asked = seqCounter
        ChatClient.history(app) { result ->
            if (id < historyApplied) return@history
            historyApplied = id
            val rows = result.optJSONArray("messages")
            if (result.optBoolean("ok") && rows != null) {
                val fetched = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                    .map { Line(it.optString("role") == "user", it.optString("text")).also { l -> l.raw = l.text; l.historic = true; l.id = it.optString("id").ifEmpty { null } } }.toMutableList()
                val newer = HistoryMerge.newerThan(lines, asked)
                val merged = HistoryMerge.merge(fetched, newer)
                val kept = HashSet<Line>(newer)
                lines.clear(); lines.addAll(merged)
                bound.entries.removeAll { it.value !in kept }
                if (lastFinal !in kept) lastFinal = null
                fromHistory.clear(); fromHistory.addAll(merged.filter { it.historic }); consumed.clear(); historyAt = android.os.SystemClock.elapsedRealtime()
                historyNote = null
            } else historyNote = app.getString(R.string.chat_history_unavailable)
            refresh()
        }
    }

    fun send(message: String, photo: ByteArray?) {
        busy = true
        val mine = Line(true, if (photo != null) app.getString(R.string.chat_with_photo, message) else message).also { it.raw = message }
        lines.add(mine)
        val waiting = Line(false, app.getString(R.string.chat_answering), pending = true)
        lines.add(waiting)
        draft = ""; image = null; imageNote = null; preparing = false; photoGen++
        sendStarted(waiting)
        ChatClient.send(app, message, photo, if (photo != null) "image/jpeg" else null) { result -> answered(waiting, mine, result) }
    }

    /** A recorded voice note: one line in the conversation, then Muse's reply as for a text message. */
    fun sendVoice(wav: ByteArray, seconds: Int) {
        busy = true
        val mine = Line(true, app.getString(R.string.chat_voice_line, seconds))
        lines.add(mine)
        val waiting = Line(false, app.getString(R.string.chat_answering), pending = true)
        lines.add(waiting)
        sendStarted(waiting)
        ChatClient.sendVoice(app, wav) { result -> answered(waiting, mine, result) }
    }

    private fun sendStarted(waiting: Line) {
        waitingLine = waiting
        current?.subscription?.sending()   // set at once: our own message must not come back as one from elsewhere
    }

    private fun answered(waiting: Line, mine: Line, result: JSONObject) {
        busy = false
        // The id the Muse gave the sent message: the history row for it is matched by it.
        mine.ack = ChatClient.acknowledgedId(result)
        waiting.pending = false
        if (waitingLine === waiting) waitingLine = null
        val streamed = bound.containsValue(waiting)
        val ok = result.optBoolean("ok")
        if (ok) {
            // The result's reply is the final text (upstream joins a turn's messages); a reply that streamed in stays when the result carries none.
            val text = ChatClient.replyText(result)
            if (text.isNotBlank() || !streamed) waiting.text = text.ifBlank { app.getString(R.string.chat_no_reply) }
            // A partial result (the wait ran out mid-answer) is not final: the stream keeps filling the line.
            if (text.isNotBlank() && !result.optBoolean("partial")) { waiting.sealed = true; lastFinal = waiting; lastFinalAt = android.os.SystemClock.elapsedRealtime() }
        } else { waiting.failed = true; waiting.text = app.getString(R.string.chat_failed, ErrorText.safe(app, result.optString("error", app.getString(R.string.err_no_detail)))) }
        // On the main thread like sending(), so a quick next send's flag can't be cleared by this one.
        current?.subscription?.sent(if (ok) result.toString() else null)
        refresh()
    }

    /** Subscribe while the page shows; a subscription that ends or can't open is tried again after [retryMs]. */
    fun startLive() {
        main.removeCallbacks(retry)
        if (page == null || current != null) return
        val mine = Live(); current = mine
        val mineListener = object : ChatListener {
            override fun onUser(text: String) { main.post { if (current === mine) userArrived(text) } }
            override fun onReply(messageId: String, text: String, done: Boolean) { main.post { if (current === mine) replyArrived(messageId, text, done) } }
            override fun onEnded(text: String) { main.post { if (current === mine) { dropLive(); scheduleRetry() } } }
        }
        live.execute {
            val sub = try { subscriber.subscribe(mineListener) } catch (_: Throwable) { null }
            main.post {
                if (current !== mine) sub?.let { s -> live.execute { s.close() } }
                else if (sub == null) { current = null; scheduleRetry() }
                else { mine.subscription = sub; if (busy) sub.sending() }
            }
        }
    }

    private fun scheduleRetry() { if (page != null) main.postDelayed(retry, retryMs) }

    private fun dropLive() {
        val sub = current?.subscription
        current = null
        if (sub != null) live.execute { sub.close() }
    }

    /** The page went away: close the subscription and stop retrying. */
    fun stopLive() { main.removeCallbacks(retry); dropLive() }

    private fun userArrived(text: String) {
        if (inHistoryGrace()) {
            val seen = HistoryMerge.matchUser(fromHistory, consumed, text)
            if (seen != null) { consumed.add(seen); return }
        }
        lines.add(Line(true, text).also { it.raw = text }); refresh()
    }

    /** New replies seen just after a send's result, kept off screen until they finish, by id. */
    private val held = LinkedHashMap<String, String>()

    /**
     * A reply, whole so far ([done] when Muse finished it). It goes on the line already showing it; else, while a send is
     * pending, on that send's line (every message of the turn, joined with a blank line in arrival order, as upstream's
     * reply is). Just after a send's result a new id is held back until it is done, because it may be a message the result
     * already delivered: if its whole text is in the final reply it is dropped, else it gets its own line (and so does one
     * that is still unfinished after [GRACE_MS]).
     */
    private fun replyArrived(id: String, text: String, done: Boolean) {
        if (text.isBlank()) return
        val existing = bound[id]
        val waiting = waitingLine
        val final = lastFinal
        if (existing == null && !(waiting != null && waiting.pending)) {
            // The same message the history already shows, by id: that line is the message, whatever the wording.
            val seen = fromHistory.firstOrNull { !it.mine && it.id == id }
            if (seen != null) { attachToHistory(seen, id, text); return }
        }
        val inGrace = final != null && android.os.SystemClock.elapsedRealtime() - lastFinalAt < GRACE_MS
        if (existing == null && !(waiting != null && waiting.pending) && (inGrace || inHistoryGrace() || held.containsKey(id))) {
            if (!held.containsKey(id)) { heldSince[id] = android.os.SystemClock.elapsedRealtime(); main.postDelayed({ releaseHeld(id) }, GRACE_MS) }
            held[id] = text
            if (done) releaseHeld(id)
            return
        }
        val line = existing ?: if (waiting != null && waiting.pending) waiting else Line(false, text).also { lines.add(it) }
        bound[id] = line
        if (!line.sealed) {
            line.parts[id] = text
            line.text = line.parts.values.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
        }
        refresh()
    }

    private val heldSince = HashMap<String, Long>()

    private fun releaseHeld(id: String) {
        val text = held.remove(id) ?: return
        val since = heldSince.remove(id) ?: Long.MAX_VALUE
        val final = lastFinal
        if (bound[id] != null) return
        // A history answer that came after (or just before) this reply already shows it: that line is the message.
        if (fromHistory.isNotEmpty() && (inHistoryGrace() || historyAt >= since)) {
            val seen = HistoryMerge.matchReply(fromHistory, consumed, id, text)
            if (seen != null) { attachToHistory(seen, id, text); return }
        }
        // The final line already shows it: record its id there (the line is sealed, its text stays), so a history row with it is that line.
        if (final != null && final.text.contains(text.trim())) { bound[id] = final; final.parts[id] = text }
        else { bound[id] = Line(false, text).also { it.parts[id] = text; lines.add(it) } }
        refresh()
    }

    /** The live message is a line the history already made: the live text goes on it (older history never beats newer live text), and later events keep updating it. */
    private fun attachToHistory(line: Line, id: String, text: String) {
        consumed.add(line); bound[id] = line
        line.parts[id] = text
        line.text = line.parts.values.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
        refresh()
    }

    fun prepare(uri: Uri) {
        val mine = ++photoGen
        preparing = true; image = null
        showImageNote(app.getString(R.string.chat_preparing))
        worker.execute {
            // Throwable: an Error escaping an executor task would end the process.
            val outcome = try { ImagePrep.forMuse(app, uri).first to null } catch (e: IllegalArgumentException) { null to e.message?.let { m -> ErrorText.safe(app, m) } } catch (_: Throwable) { null to null }
            main.post {
                if (mine != photoGen) return@post   // removed, or another photo was picked since
                preparing = false
                image = outcome.first
                showImageNote(if (outcome.first != null) app.getString(R.string.chat_photo_ready, outcome.first!!.size / 1024)
                             else outcome.second ?: app.getString(R.string.chat_image_failed))
            }
        }
    }

    /** Drops the photo, or the one still being prepared. */
    fun removePhoto() { photoGen++; preparing = false; image = null; imageNote = null; page?.photoChanged() }

    fun reset() { stopLive(); bound.clear(); held.clear(); heldSince.clear(); waitingLine = null; lastFinal = null; lines.clear(); historyNote = null; draft = ""; image = null; imageNote = null; busy = false
        preparing = false; photoGen++; fromHistory.clear(); consumed.clear(); historyApplied = ++historyRequests }
}

/** The Chat page of the control screen. Views are rebuilt per visit; state is in [ChatModel].
 *  In [standalone] mode the same page fills its own activity (ChatActivity): no presence strip,
 *  the secondary actions hide behind a "+" beside the composer, the composer itself is
 *  hold-to-talk, and a tap on the empty part of the message list leaves the screen — the
 *  native-chat shape the standby pill opens. */
class ChatPage(private val activity: Activity, private val standalone: Boolean = false) {
    private val model = ChatModel
    private var container: LinearLayout? = null
    private var scroller: ScrollView? = null
    /** Whether the reader is at (or near) the end of the conversation: renders follow the tail
     *  only then. Scrolling up to read history parks the view where it is, and the new-message
     *  hint below the list offers the way back down. */
    private var followBottom = true
    private var hintBar: TextView? = null
    private var field: EditText? = null
    private var imageLabel: TextView? = null
    private var sendButton: Button? = null
    private var actionHost: LinearLayout? = null
    /** Standalone only: the "+" beside the composer, and whether the action row it opens is out. */
    private var moreButton: Button? = null
    private var actionsOpen = false
    private var attachButton: Button? = null
    private var lastButton: Button? = null
    private var pageRoot: LinearLayout? = null
    private var stripTime: TextView? = null
    private var stripNext: TextView? = null
    private var stripConn: TextView? = null
    private val stripHandler = Handler(Looper.getMainLooper())
    private val stripTicker = object : Runnable {
        override fun run() {
            if (stripTime == null) return
            refreshStrip(includeCalendar = true)
            stripHandler.postDelayed(this, STRIP_REFRESH_MS)
        }
    }
    private val idleHandler = Handler(Looper.getMainLooper())
    private val idleTimeout = Runnable { onIdleTimeout() }
    private var audio: android.media.AudioManager? = null
    private var shownMic: Boolean? = null
    private var recorder: VoiceNoteRecorder? = null
    /** Hold-to-talk on the composer (standalone only): the finger is still down on the text
     *  box, and the recording running (or starting) belongs to that press, not to the button. */
    private var voiceHeld = false
    private var holdToTalk = false
    /** The screen was opened by the standby dome's long press and the microphone still
     *  has to be asked for: the answer to that ask must not start a recording alone. */
    private var voiceOnEntry = false
    /** Hold-to-talk slid up past the cancel threshold: lifting the finger now
     *  discards the note instead of sending it (the WeChat gesture). */
    private var holdWillCancel = false
    /** A cancel released while the microphone was still being freed: the recording
     *  the press started is to be discarded the moment it exists. */
    private var holdCancelPending = false
    private var holdDownY = 0f
    private var recordButton: Button? = null
    private var dictateButton: Button? = null
    /** This page opened the speech screen, or is about to. */
    private var dictating = false
    private var timeLabel: TextView? = null
    /** A call going on (in the background on a phone) has the microphone: a voice note or dictation would compete with it. */
    private val callObserver: () -> Unit = { callChanged() }
    private fun callFree() = !CallSession.isActive()
    private fun callChanged() {
        recordButton?.isEnabled = !model.busy && callFree()
        dictateButton?.isEnabled = callFree()
    }
    private val ticker = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            timeLabel?.text = activity.getString(if (holdWillCancel) R.string.chat_voice_release_cancel else R.string.chat_voice_recording, (r.elapsedMs / 1000).toInt())
            timeLabel?.postDelayed(this, 250)
        }
    }
    private fun micMaybeChanged() { if (Hardware.micAvailable(activity) != shownMic) renderActions() }
    private val deviceCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>?) = micMaybeChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>?) = micMaybeChanged()
    }

    companion object {
        const val PICK_IMAGE = 41
        const val DICTATE = 42
        const val REQUEST_MIC = 62
        private const val STRIP_REFRESH_MS = 30_000L
        private const val IDLE_MS = 90_000L
        /** Slide up this far while holding to talk and the note is cancelled. */
        private const val HOLD_CANCEL_DP = 70

        /** Asks for the microphone; device tests replace these so no system dialog appears. */
        @Volatile var requestMic: (Activity) -> Unit = { it.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQUEST_MIC) }
        @Volatile var micGranted: (Activity) -> Boolean =
            { it.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        @Volatile var recorderFactory: (android.content.Context) -> VoiceNoteRecorder = { VoiceNoteRecorder(it) }
    }

    /** The activity stopped / started again with this page showing. */
    private var paused = false
    fun pauseLive() { if (model.page === this) { paused = true; model.stopLive(); idleHandler.removeCallbacks(idleTimeout) } }
    /** Back from the background: subscribe again and fetch what arrived meanwhile. */
    fun resumeLive() { if (model.page === this && paused) { paused = false; model.startLive(); model.loadHistory(); pokeIdle() } }

    /** A touch or a key anywhere in the window: the idle countdown starts over.
     *  ControlActivity's dispatch hooks call this while the chat page is showing. */
    fun userActed() { pokeIdle() }

    private fun pokeIdle() {
        if (container == null) return
        idleHandler.removeCallbacks(idleTimeout)
        if (!paused) idleHandler.postDelayed(idleTimeout, IDLE_MS)
    }

    /** Work in flight holds the page open: a reply still streaming in, a recording, a call,
     *  dictation, a photo still being prepared, or a draft not yet sent. */
    private fun idleHeld(): Boolean =
        model.busy || model.preparing || model.lines.any { it.pending } ||
            recorder != null || dictating || !callFree() || field?.text?.isNotBlank() == true

    private fun onIdleTimeout() {
        if (container == null || paused) return
        if (idleHeld()) { pokeIdle(); return }   // check again after another idle span
        activity.finish()   // back to the standby screen the page was opened from
    }

    /** Standalone: a tap outside the conversation — on the list's empty part, or, through
     *  ChatActivity, anywhere on the black around the reading column — leaves for the
     *  standby screen, under the same guard as the idle return: never mid-reply,
     *  mid-recording, mid-call, or with a draft or a photo in hand. */
    internal fun leaveFromOutsideTap() { if (!idleHeld()) activity.finish() }

    /** Keep what was typed; the views stay (the activity may only be stopped, not destroyed). */
    fun snapshot() { field?.let { model.draft = it.text.toString() } }

    /** Drop the views: another page is shown, or the activity is going away. */
    fun detach() {
        cancelRecording()
        snapshot()
        audio?.unregisterAudioDeviceCallback(deviceCallback); audio = null
        CallSession.unobserve(callObserver)
        actionHost = null; pageRoot = null
        idleHandler.removeCallbacks(idleTimeout)
        stripHandler.removeCallbacks(stripTicker)
        stripTime = null; stripNext = null; stripConn = null
        container = null; scroller = null; field = null; imageLabel = null; sendButton = null; attachButton = null; lastButton = null; recordButton = null; dictateButton = null; timeLabel = null
        hintBar = null; moreButton = null; actionsOpen = false; followBottom = true
        if (model.page === this) { model.page = null; model.stopLive() }
    }

    fun build(content: LinearLayout) {
        pageRoot = content
        // A slim presence strip instead of a title block: the time, the next calendar event and
        // the connection state, all dim. It is not a control; tapping it does nothing.
        // The standalone screen skips it: standby information lives on the standby screen.
        if (!standalone) {
            val strip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, activity.dp(2), 0, activity.dp(8))
            }
            stripTime = Ui.bodyText(activity, 14f).apply { setTextColor(activity.getColor(R.color.ink_dim)) }
            stripNext = Ui.bodyText(activity, 14f).apply {
                setTextColor(activity.getColor(R.color.ink_dim))
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(14); marginEnd = activity.dp(14) }
            }
            stripConn = Ui.bodyText(activity, 14f)
            strip.addView(stripTime)
            strip.addView(stripNext)
            strip.addView(stripConn)
            content.addView(strip)
            refreshStrip(includeCalendar = true)
            stripHandler.removeCallbacks(stripTicker)
            stripHandler.postDelayed(stripTicker, STRIP_REFRESH_MS)
        }
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            tag = "chat_list"
            setPadding(activity.dp(8), activity.dp(4), activity.dp(8), activity.dp(4))
            contentDescription = activity.getString(R.string.chat_messages)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        container = list
        // The reading column breathes more than the control page's list: the blocks stand
        // further apart, and the type below is larger.
        if (standalone) list.setPadding(activity.dp(10), activity.dp(14), activity.dp(10), activity.dp(10))
        // The messages get their own scroll area, weighted between the header and the composer:
        // the activity's page scroller hands the chat the full viewport height (it fills the
        // viewport when the content is shorter), so the composer stays pinned below.
        val scroll = ScrollView(activity).apply {
            setBackgroundResource(R.drawable.list_focus)
            isFillViewport = true
            minimumHeight = activity.dp(140)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            addView(list)
        }
        scroller = scroll
        scroll.setOnScrollChangeListener { v, _, scrollY, _, _ ->
            val child = (v as ScrollView).getChildAt(0)
            val atBottom = child == null || scrollY + v.height >= child.height - activity.dp(24)
            followBottom = atBottom
            if (atBottom) hintBar?.visibility = View.GONE
        }
        content.addView(scroll)
        // New messages landing while the reader is up in the history: one quiet line under the
        // list, never a yank back down. Tapping it rejoins the tail.
        val hint = Ui.bodyText(activity, 13f).apply {
            text = activity.getString(R.string.chat_new_messages)
            setTextColor(activity.getColor(if (standalone) R.color.mumu_aqua else R.color.accent))
            gravity = Gravity.CENTER
            setPadding(0, activity.dp(6), 0, activity.dp(2))
            visibility = View.GONE
            isClickable = true
            setOnClickListener {
                followBottom = true
                visibility = View.GONE
                scroller?.post { scroller?.fullScroll(View.FOCUS_DOWN) }
            }
        }
        hintBar = hint
        content.addView(hint)
        if (standalone) {
            // A tap on the empty part of the conversation (not a bubble, not the composer)
            // leaves for the standby screen, like tapping out of a native chat. The same guard
            // as the idle return applies: never mid-reply, mid-recording, mid-call, or with a
            // draft or a photo in hand, so a stray tap can't throw anything away.
            val leave = View.OnClickListener { leaveFromOutsideTap() }
            list.isClickable = true
            list.setOnClickListener(leave)
            scroll.setOnClickListener(leave)
            // Leaving downwards: the list itself scrolls vertically, so the exit gesture is
            // its overscroll — already at the top and still pulling down past a threshold,
            // under the same guard as the tap on empty space. The listener only observes and
            // never consumes, so scrolling keeps every event exactly as before.
            var pullStart = 0f
            var pullFired = false
            scroll.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { pullStart = event.y; pullFired = false }
                    MotionEvent.ACTION_MOVE -> {
                        if (!pullFired && scroll.scrollY == 0 && event.y - pullStart > activity.dp(72)) {
                            pullFired = true
                            if (!idleHeld()) activity.finish()
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pullFired = false
                }
                false
            }
        }
        val host = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        actionHost = host
        if (standalone) host.visibility = View.GONE   // the secondary actions wait behind "+"
        content.addView(host)
        imageLabel = Ui.bodyText(activity, 14f).apply { setTextColor(activity.getColor(R.color.ink_dim)); setPadding(0, activity.dp(8), 0, 0) }
        content.addView(imageLabel)
        // The composer is a bar pinned under the messages: the text box grows, Send sits at its foot.
        val input = Ui.field(activity, activity.getString(R.string.chat_hint), true).apply { setText(model.draft) }
        field = input
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { model.draft = s?.toString().orEmpty(); updateSend(); pokeIdle() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        if (standalone) {
            // Hold-to-talk: the text box is the voice button. A long press starts the same
            // recording the voice button starts (no second recording path), and lifting the
            // finger stops and sends; the recording row's Stop / Cancel stay as the fallback.
            // The long press is consumed, so no selection handles or paste menu fight it, and
            // a plain tap still just focuses the box. The touch listener only observes.
            input.setOnLongClickListener {
                if (shownMic != true) return@setOnLongClickListener false
                holdToTalk = true
                voiceHeld = true
                holdWillCancel = false; holdCancelPending = false
                startRecording()
                true
            }
            input.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> holdDownY = event.rawY
                    MotionEvent.ACTION_MOVE -> if (voiceHeld) updateHoldCancel(event.rawY)
                    MotionEvent.ACTION_UP -> if (voiceHeld) {
                        voiceHeld = false
                        if (recorder != null) finishRecording(send = !holdWillCancel)
                        else if (holdWillCancel) holdCancelPending = true   // the microphone is still being freed; the press's verdict stands
                        else holdToTalk = false
                        holdWillCancel = false
                    }
                    MotionEvent.ACTION_CANCEL -> if (voiceHeld) {
                        // The gesture was taken away mid-press: nothing is sent.
                        voiceHeld = false
                        if (recorder != null) finishRecording(send = false) else holdToTalk = false
                        holdWillCancel = false
                    }
                }
                false
            }
            // In the reading column the composer is one dark pill (wrapped below): the field
            // sits in it bare, in the same large type as the conversation, one line until it grows.
            input.setBackgroundResource(0)
            input.textSize = 20f
            input.minLines = 1
            input.setPadding(activity.dp(8), activity.dp(10), activity.dp(8), activity.dp(10))
        }
        val send = Ui.primaryButton(activity, activity.getString(R.string.chat_send)).apply { tag = "chat_send"; setOnClickListener { submit() } }
        sendButton = send
        if (standalone) {
            // Send is the aqua circle at the pill's end, an up-arrow as in the agreed mock.
            // The tag, the click and the enabled rule stay the page's own; updateSend owns
            // the colours (aqua with something to send, dim without).
            send.text = "↑"
            send.textSize = 20f
            send.minWidth = 0
            send.minimumWidth = 0
            send.minHeight = 0
            send.setPadding(0, 0, 0, 0)
        }
        attachButton = Ui.secondaryButton(activity, activity.getString(R.string.chat_attach)).apply { tag = "chat_attach"; setOnClickListener { pickImage() } }
        lastButton = Ui.secondaryButton(activity, activity.getString(R.string.chat_last_photo)).apply { tag = "chat_last_photo"; setOnClickListener { useLastCameraPhoto() } }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        input.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { topMargin = activity.dp(8) }
        send.layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8); topMargin = activity.dp(8) }
        if (standalone) {
            // The one composer row of a native chat: "+", the text box, Send. Everything else
            // (photos, call, dictation, voice notes) lives behind the "+".
            val more = Ui.secondaryButton(activity, "+").apply {
                tag = "chat_more"
                contentDescription = activity.getString(R.string.chat_more_actions)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = activity.dp(8); topMargin = activity.dp(8) }
                setOnClickListener { toggleActions() }
            }
            moreButton = more
            bar.addView(more)
        }
        bar.addView(input)
        bar.addView(send)
        if (standalone) {
            // The bar becomes the mock's dark pill, the reading column's width: the "+" a
            // dark circle at its head, the bare field, the aqua send circle at its end.
            bar.gravity = Gravity.CENTER_VERTICAL
            moreButton?.let { more ->
                more.minWidth = 0
                more.minimumWidth = 0
                more.minHeight = 0
                more.setPadding(0, 0, 0, 0)
                more.textSize = 22f
                more.setBackgroundResource(R.drawable.btn_circle_dark)
                more.layoutParams = LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)).apply { marginEnd = activity.dp(8) }
            }
            input.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            send.layoutParams = LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)).apply { marginStart = activity.dp(8) }
            val pill = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.composer_bar)
                setPadding(activity.dp(8), activity.dp(6), activity.dp(8), activity.dp(6))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(10); bottomMargin = activity.dp(2) }
                addView(bar)
            }
            content.addView(pill)
        } else {
            content.addView(bar)
        }
        updateImageLabel()
        renderActions()
        // The call and dictate buttons follow the microphone: plugging a headset in or out rebuilds the row.
        (activity.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager)?.let {
            it.registerAudioDeviceCallback(deviceCallback, android.os.Handler(android.os.Looper.getMainLooper()))
            audio = it
        }
        CallSession.unobserve(callObserver); CallSession.observe(callObserver)
        model.page = this
        render()
        ChatModel.loadHistory()
        ChatModel.startLive()
        pokeIdle()
    }

    /** Standalone: fold the secondary actions away behind "+", or bring them out. */
    private fun toggleActions() {
        actionsOpen = !actionsOpen
        actionHost?.visibility = if (actionsOpen) View.VISIBLE else View.GONE
        moreButton?.text = if (actionsOpen) "−" else "+"
        pokeIdle()
    }

    /** Send reads as the primary action only when there is something to send (a draft or a photo);
     *  the enabled rule itself is the one the page always had: never while a reply is awaited,
     *  a photo is being prepared, or a voice note is being recorded. */
    private fun updateSend() {
        val send = sendButton ?: return
        send.isEnabled = canSend() && recorder == null
        val hasContent = field?.text?.isNotBlank() == true || model.image != null || model.preparing
        if (standalone) {
            // The send circle: aqua with dark ink when there is something to send, a dim
            // circle when there is not. The enabled rule above is unchanged.
            send.setBackgroundResource(if (hasContent) R.drawable.btn_send_aqua else R.drawable.btn_send_idle)
            send.setTextColor(activity.getColor(if (hasContent) R.color.mumu_ink else R.color.ink_dim))
            return
        }
        send.setBackgroundResource(if (hasContent) R.drawable.btn_primary else R.drawable.btn_secondary)
        send.setTextColor(activity.getColor(if (hasContent) R.color.accent_ink else R.color.ink))
    }

    /** The extension row beside the composer (photo and voice actions in one scrollable line, never
     *  a TV-style stack) and, without a microphone, the one-line explanation.
     *  D-pad order: text box, Send, the row's buttons, the list. */
    private fun renderActions() {
        val host = actionHost ?: return
        val input = field ?: return
        val list = container ?: return
        val send = sendButton ?: return
        val hadFocus = pageRoot?.findFocus()?.tag
        shownMic = Hardware.micAvailable(activity)
        timeLabel?.removeCallbacks(ticker)
        if (shownMic != true) recorder?.let { it.cancel(); recorder = null; WakeWord.resume(WakeWord.VOICE_NOTE) }   // the microphone left mid-recording
        host.removeAllViews()
        val buttons = mutableListOf<Button>()
        attachButton?.let { buttons.add(it) }
        lastButton?.let { buttons.add(it) }
        if (model.image != null || model.preparing) {
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_remove_photo)).apply { tag = "chat_remove_photo"; setOnClickListener { model.removePhoto() } })
        }
        val mic = shownMic == true
        recordButton = null; dictateButton = null; timeLabel = null
        val recording = mic && recorder != null
        buttons.forEach { it.isEnabled = !recording }   // no second request while recording
        updateSend()
        if (mic && recorder != null) {
            // While recording only the recording controls are added: a call or dictation would fight for the microphone.
            buttons.add(Ui.primaryButton(activity, activity.getString(R.string.chat_voice_stop)).apply { tag = "chat_voice_stop"; setOnClickListener { finishRecording(send = true) } })
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_voice_cancel)).apply { tag = "chat_voice_cancel"; setOnClickListener { finishRecording(send = false) } })
        } else if (mic) {
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_call)).apply { tag = "chat_call"; setOnClickListener { activity.startActivity(Intent(activity, CallActivity::class.java)) } })
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_dictate)).apply {
                tag = "chat_dictate"; isEnabled = callFree(); setOnClickListener { dictate() }
            }.also { dictateButton = it })
            buttons.add(Ui.secondaryButton(activity, activity.getString(R.string.chat_voice_record)).apply {
                tag = "chat_voice"; isEnabled = !model.busy && callFree(); setOnClickListener { startRecording() }
            }.also { recordButton = it })
        }
        buttons.forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.forEachIndexed { index, button ->
            button.layoutParams = LinearLayout.LayoutParams(-2, -2).apply { if (index > 0) marginStart = activity.dp(8) }
            row.addView(button)
        }
        host.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(8) }
            addView(row)
        })
        if (mic && recorder != null) host.addView(note("").apply {
            tag = "chat_voice_time"; setPadding(0, activity.dp(8), 0, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            timeLabel = this; ticker.run()
        })
        if (!mic) host.addView(note(activity.getString(R.string.chat_call_needs_mic)).apply { tag = "chat_call_note"; setPadding(0, activity.dp(8), 0, 0) })
        val order = listOfNotNull(moreButton) + listOf<View>(input, send) + buttons + list
        order.forEach { it.id = if (it.id == View.NO_ID) View.generateViewId() else it.id }
        order.forEachIndexed { i, view ->
            if (i + 1 < order.size) { view.nextFocusDownId = order[i + 1].id; view.nextFocusForwardId = order[i + 1].id }
        }
        // The button that had focus may be gone (the microphone left); keep focus inside the page.
        // Focus goes back to the button that had it, or to Send when that one is gone.
        if (hadFocus != null) ((listOf(send) + buttons).firstOrNull { it.tag == hadFocus } ?: send).requestFocus()
        // Standalone: the rebuilt row stays behind "+" — except mid-recording, when its Stop
        // and Cancel are the only way out and must be on screen.
        if (recorder != null) actionsOpen = true
        host.visibility = if (!standalone || actionsOpen) View.VISIBLE else View.GONE
        moreButton?.text = if (actionsOpen) "−" else "+"
    }

    internal fun render() {
        val list = container ?: return
        list.removeAllViews()
        model.historyNote?.let { list.addView(note(it).apply { gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(-1, -2) }) }
        if (model.lines.isEmpty() && model.historyNote == null) list.addView(note(activity.getString(R.string.chat_empty)).apply { gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(-1, -2) })
        val maxBubble = bubbleMaxWidth()
        model.lines.forEach { line -> list.addView(if (standalone) readingRow(line, maxBubble) else bubbleRow(line, maxBubble)) }
        updateSend()
        recordButton?.isEnabled = !model.busy && callFree()
        updateImageLabel()
        refreshStrip(includeCalendar = false)
        // Follow the conversation while the reader is at the tail: a streaming reply grows the
        // last bubble, so stay at the bottom. A reader up in the history is left where they are;
        // the hint under the list says something new has landed.
        val scroll = scroller
        if (followBottom) {
            hintBar?.visibility = View.GONE
            scroll?.post { scroll.fullScroll(View.FOCUS_DOWN) }
        } else if (model.lines.isNotEmpty()) {
            hintBar?.visibility = View.VISIBLE
        }
    }

    /** The strip's three parts. The calendar is only re-read on the slow ticker and at build:
     *  a resolver query per streamed chunk would be waste. No permission or no event left
     *  today leaves the middle simply empty. */
    private fun refreshStrip(includeCalendar: Boolean) {
        stripTime?.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        if (includeCalendar) {
            stripNext?.text = when (val state = CalendarReader.load(activity)) {
                is CalendarState.Loaded -> {
                    val now = System.currentTimeMillis()
                    state.events.firstOrNull { it.end > now }?.let { event ->
                        val at = if (event.allDay) activity.getString(R.string.standby_all_day)
                                 else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(event.begin))
                        "$at ${event.title}"
                    }.orEmpty()
                }
                CalendarState.NoPermission -> ""
            }
        }
        stripConn?.let { view ->
            val state = DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState
            val text = activity.getString(GadgetService.stateLabel(state))
            if (view.text.toString() != text) view.text = text
            view.setTextColor(activity.getColor(when (state) { "connected" -> R.color.ok; "error" -> R.color.bad; else -> R.color.ink_dim }))
        }
    }

    /** Bubbles cap at about three quarters of the chat column. Inside ControlActivity the
     *  column is what's left of the sidebar and margins. On the standalone screen the column
     *  is the reading column ChatActivity centres — 60% of a wide screen — and the reader's
     *  own bubbles cap at four fifths of it, so the two stay in step. */
    private fun bubbleMaxWidth(): Int {
        val widthDp = activity.resources.configuration.screenWidthDp
        if (standalone) {
            val columnDp = if (widthDp >= 600) (widthDp * 0.60f).toInt() else widthDp - 32
            return activity.dp((columnDp * 0.80f).toInt().coerceAtLeast(120))
        }
        val chromeDp = if (widthDp >= 840) 180 + 32 + 80 else 32
        return activity.dp(((widthDp - chromeDp) * 0.78).toInt().coerceAtLeast(120))
    }

    /** One message as a bubble: mine hug the right edge in accent, Muse's the left on a card. */
    private fun bubbleRow(line: Line, maxWidth: Int): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (line.mine) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(3); bottomMargin = activity.dp(3) }
        }
        val bubble = Ui.bodyText(activity, 16f).apply {
            text = line.text
            setBackgroundResource(if (line.mine) R.drawable.bubble_mine else R.drawable.bubble_theirs)
            setPadding(activity.dp(12), activity.dp(8), activity.dp(12), activity.dp(8))
            this.maxWidth = maxWidth
            setTextColor(activity.getColor(when {
                line.failed -> R.color.bad
                line.mine -> R.color.accent_ink
                line.pending -> R.color.ink_dim
                else -> R.color.ink
            }))
            if (line.mine) contentDescription = activity.getString(R.string.chat_you, line.text)
        }
        row.addView(bubble)
        return row
    }

    /** One message in the reading column (standalone only). Muse's words are bare text at
     *  reading size with an aqua dot for a marker — no bubble to narrow the line, so a long
     *  reply reads like a page; the reader's own words keep a bubble, aqua with dark ink, at
     *  the same size. A reply that has not started (nothing streamed yet) and a failure are
     *  small notes standing in the same column, so the layout never jumps: the note grows
     *  into the body where it stands. */
    private fun readingRow(line: Line, maxWidth: Int): View {
        if (line.mine) return readingBubble(line, maxWidth)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(12); bottomMargin = activity.dp(12) }
        }
        row.addView(View(activity).apply {
            setBackgroundResource(R.drawable.dot_aqua)
            layoutParams = LinearLayout.LayoutParams(activity.dp(9), activity.dp(9)).apply { topMargin = activity.dp(10); marginEnd = activity.dp(12) }
        })
        val note = line.failed || (line.pending && line.parts.isEmpty())
        val body = Ui.bodyText(activity, if (note) 14f else 20f).apply {
            text = line.text
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            if (note) {
                setLineSpacing(0f, 1.3f)
                setTextColor(activity.getColor(if (line.failed) R.color.bad else R.color.ink_dim))
            } else {
                setLineSpacing(0f, 1.45f)
                setTextColor(activity.getColor(R.color.ink))
            }
        }
        row.addView(body)
        return row
    }

    /** The reader's own message in the reading column: the aqua bubble. A voice note shows
     *  its waveform and its length at the same scale, instead of the bare text line. */
    private fun readingBubble(line: Line, maxWidth: Int): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(6); bottomMargin = activity.dp(6) }
        }
        val seconds = voiceSeconds(line.text)
        if (seconds == null) {
            row.addView(Ui.bodyText(activity, 20f).apply {
                text = line.text
                setBackgroundResource(R.drawable.bubble_mine_aqua)
                setPadding(activity.dp(16), activity.dp(11), activity.dp(16), activity.dp(11))
                this.maxWidth = maxWidth
                setLineSpacing(0f, 1.3f)
                setTextColor(activity.getColor(R.color.mumu_ink))
                contentDescription = activity.getString(R.string.chat_you, line.text)
            })
            return row
        }
        val bubble = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bubble_mine_aqua)
            setPadding(activity.dp(16), activity.dp(11), activity.dp(16), activity.dp(11))
            contentDescription = activity.getString(R.string.chat_you, line.text)
        }
        bubble.addView(WaveBars(activity, activity.getColor(R.color.mumu_ink), seconds).apply {
            layoutParams = LinearLayout.LayoutParams(activity.dp(108), activity.dp(26)).apply { marginEnd = activity.dp(12) }
        })
        bubble.addView(Ui.bodyText(activity, 20f).apply {
            text = line.text
            setTextColor(activity.getColor(R.color.mumu_ink))
        })
        row.addView(bubble)
        return row
    }

    /** The seconds in a voice note's line, or null when the line is not one. The line's text
     *  is the chat_voice_line format filled in, so the probe is the same format carrying a
     *  sentinel number: whatever stands around the number is the wording, in any language. */
    private fun voiceSeconds(text: String): Int? {
        val probe = activity.getString(R.string.chat_voice_line, 424242)
        val marker = "424242"
        val at = probe.indexOf(marker)
        if (at < 0) return null
        val prefix = probe.substring(0, at)
        val suffix = probe.substring(at + marker.length)
        if (text.length <= prefix.length + suffix.length || !text.startsWith(prefix) || !text.endsWith(suffix)) return null
        return text.substring(prefix.length, text.length - suffix.length).trim().toIntOrNull()
    }

    /** Slide-to-cancel while holding to talk: past the threshold the recording line
     *  turns red and reads release-to-cancel; sliding back inside restores it. The
     *  ticker speaks for the line while recording, so it reads the same state. */
    private fun updateHoldCancel(rawY: Float) {
        val cancel = holdDownY - rawY > activity.dp(HOLD_CANCEL_DP)
        if (cancel == holdWillCancel) return
        holdWillCancel = cancel
        val label = timeLabel ?: return
        if (cancel) {
            label.text = activity.getString(R.string.chat_voice_release_cancel)
            label.setTextColor(activity.getColor(R.color.bad))
        } else {
            label.setTextColor(activity.getColor(R.color.ink_dim))
            recorder?.let { label.text = activity.getString(R.string.chat_voice_recording, (it.elapsedMs / 1000).toInt()) }
        }
    }

    /** Tap to start; the button row changes to Stop and send / Cancel. Needs the microphone permission, and Hey Muse to let go of the microphone. */
    private fun startRecording() {
        if (recorder != null || model.busy || !callFree()) return
        if (!micGrantedNow()) { requestMic(activity); return }
        WakeWord.pause(WakeWord.VOICE_NOTE) { free ->
            if (recorder != null) return@pause   // a second tap
            if (free && !model.busy && callFree() && record()) {
                // Hold-to-talk, with the finger already up while the microphone was being
                // freed: the press is over, so the note ends at once - sent, unless the
                // press had slid up to cancel, in which case it is discarded.
                if (holdToTalk && !voiceHeld) activity.runOnUiThread { if (recorder != null) finishRecording(send = !holdCancelPending) }
                return@pause
            }
            WakeWord.resume(WakeWord.VOICE_NOTE)
            showImageNote(activity.getString(R.string.chat_voice_mic_failed))
        }
    }
    private fun record(): Boolean {
        val r = recorderFactory(activity)
        r.onLimit = { activity.runOnUiThread { if (recorder === r) finishRecording(send = true) } }
        r.onEnded = { activity.runOnUiThread { if (recorder === r) {
            val kept = r.elapsedMs > 0
            finishRecording(send = kept)
            showImageNote(activity.getString(R.string.chat_voice_mic_stopped))
        } } }
        if (!r.start()) return false
        recorder = r
        renderActions()
        activity.window.decorView.findViewWithTag<View>("chat_voice_stop")?.requestFocus()
        return true
    }
    /** The standby dome's long press lands here, once the page is built: with the
     *  microphone already allowed, the recording starts at once - the same one the
     *  voice button starts, down the same path. Without it, the permission is asked
     *  for and that is the end of the request: a grant is not a press, so
     *  [onMicPermission] lets it go, and the next press is the one that records. */
    fun startVoiceOnEntry() {
        if (micGrantedNow()) startRecording()
        else { voiceOnEntry = true; requestMic(activity) }
    }

    private fun micGrantedNow() = micGranted(activity)

    /** The permission dialog answered; a grant starts the recording the user asked for. */
    fun onMicPermission(granted: Boolean) {
        // Asked for by the dome's long press on the way in: the answer ends that
        // request either way, so no recording starts with nobody pressing anything.
        if (voiceOnEntry) {
            voiceOnEntry = false
            if (!granted) showImageNote(activity.getString(R.string.chat_voice_permission))
            return
        }
        if (!granted) { showImageNote(activity.getString(R.string.chat_voice_permission)); return }
        // A hold-to-talk press ended at the permission dialog (the finger had to lift to answer
        // it): do not start a recording nobody is holding any more. The next hold records.
        if (holdToTalk && !voiceHeld) { holdToTalk = false; holdCancelPending = false; return }
        startRecording()
    }

    private fun finishRecording(send: Boolean) {
        val r = recorder ?: return
        recorder = null
        holdToTalk = false; voiceHeld = false; holdWillCancel = false; holdCancelPending = false
        val seconds = ((r.elapsedMs + 500) / 1000).toInt().coerceAtLeast(1)
        val wav = if (send) r.stop() else { r.cancel(); null }
        WakeWord.resume(WakeWord.VOICE_NOTE)
        renderActions()
        recordButton?.requestFocus()
        if (!send) return
        if (wav == null) { showImageNote(activity.getString(R.string.chat_voice_empty)); return }
        if (model.busy) { showImageNote(activity.getString(R.string.chat_voice_busy)); return }
        followBottom = true   // one's own message always lands at the tail
        model.sendVoice(wav, seconds)
        render()
        if (recordButton?.isEnabled != true) container?.requestFocus()   // the record button waits for the reply
    }

    /** Leaving the page or the app ends a recording with nothing sent; the temp file goes. So does one that still waits for the microphone. */
    fun cancelRecording() {
        val r = recorder
        recorder = null
        holdToTalk = false; voiceHeld = false; holdWillCancel = false; holdCancelPending = false
        r?.cancel()
        WakeWord.resume(WakeWord.VOICE_NOTE)
        if (r == null) return
        timeLabel?.removeCallbacks(ticker)
        if (actionHost != null) renderActions()
    }
    private fun note(text: String) = Ui.bodyText(activity, 14f).apply { this.text = text; setTextColor(activity.getColor(R.color.ink_dim)); setPadding(0, 0, 0, activity.dp(8)) }

    /** Not while a reply is awaited or a photo is still being prepared (it would go without it). */
    private fun canSend() = !model.busy && !model.preparing

    /** The photo was picked, finished, failed or removed: its label, the Remove button and Send follow. */
    internal fun photoChanged() { if (actionHost != null) renderActions(); render() }

    private fun submit() {
        if (model.busy || model.preparing || recorder != null) return
        snapshot()
        val text = model.draft.trim()
        val photo = model.image
        if (text.isEmpty() && photo == null) { field?.error = activity.getString(R.string.message_required); field?.requestFocus(); return }
        val message = text.ifEmpty { GadgetApplication.app.getString(R.string.chat_photo_only) }
        field?.setText("")
        followBottom = true   // one's own message always lands at the tail
        ChatModel.send(message, photo)
        render()
    }

    private fun pickImage() {
        val intents = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= 33) intents.add(Intent(MediaStore.ACTION_PICK_IMAGES))
        intents.add(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE))
        for (intent in intents) {
            try { activity.startActivityForResult(intent, PICK_IMAGE); return } catch (_: ActivityNotFoundException) { }
        }
        showImageNote(activity.getString(R.string.chat_no_picker))
    }

    private fun useLastCameraPhoto() {
        val newest = try {
            DeviceBridge.workspaceFile(activity, "camera").listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg", "png") }
                ?.maxByOrNull(File::lastModified)
        } catch (_: Exception) { null }
        if (newest == null) showImageNote(activity.getString(R.string.chat_no_camera_photo)) else ChatModel.prepare(Uri.fromFile(newest))
    }

    private fun dictate() {
        if (!callFree() || dictating) return
        dictating = true
        WakeWord.pause(WakeWord.DICTATION) { free ->
            if (paused || container == null) { endDictation(); return@pause }   // the page was left meanwhile
            if (!free) { endDictation(); showImageNote(activity.getString(R.string.chat_voice_mic_failed)); return@pause }
            try {
                activity.startActivityForResult(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM), DICTATE)
            } catch (_: Exception) { endDictation(); showImageNote(activity.getString(R.string.voice_unavailable)) }
        }
    }

    private fun endDictation() { dictating = false; WakeWord.resume(WakeWord.DICTATION) }

    /** The activity is gone for good, so no result will come. After a rotation the new one gets it. */
    fun destroyed() { if (dictating) endDictation() }

    fun onResult(request: Int, resultCode: Int, data: Intent?) {
        if (request == DICTATE) endDictation()   // whatever the result, the speech screen is done with the microphone
        if (resultCode != Activity.RESULT_OK) return
        when (request) {
            PICK_IMAGE -> data?.data?.let { ChatModel.prepare(it) }
            DICTATE -> {
                val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
                val box = field
                if (spoken.isNotBlank() && box != null) { box.setText((box.text.toString() + " " + spoken).trim()); box.setSelection(box.text.length) }
            }
        }
    }

    private fun showImageNote(text: String) = ChatModel.showImageNote(text)
    internal fun updateImageLabel() {
        imageLabel?.let { it.text = model.imageNote.orEmpty(); it.visibility = if (model.imageNote.isNullOrEmpty()) View.GONE else View.VISIBLE }
    }
}

/** A voice note's waveform as a row of bars, drawn in the reading column's bubble. The bar
 *  heights are a fixed pattern seeded by the note's length — a picture of a waveform, never
 *  the sound itself (a line of the conversation carries no samples). */
private class WaveBars(context: Context, color: Int, seconds: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val bars = FloatArray(18) { i -> (0.30 + 0.70 * Math.abs(Math.sin((i * 7 + seconds * 3) * 1.7))).toFloat() }

    override fun onDraw(canvas: Canvas) {
        val step = width.toFloat() / bars.size
        paint.strokeWidth = step * 0.42f
        val mid = height / 2f
        for (i in bars.indices) {
            val half = bars[i] * height * 0.46f
            val x = step * i + step / 2f
            canvas.drawLine(x, mid - half, x, mid + half, paint)
        }
    }
}
