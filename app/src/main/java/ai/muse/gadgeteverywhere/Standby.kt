package ai.muse.gadgeteverywhere

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.dreams.DreamService
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

/** Muse's latest card, for the standby screen. Only in memory: it may be private, and after a restart it is old news. Main thread. */
object LastCard {
    /** In the settings: cards are not kept. */
    const val OFF = "standby_no_card"
    private const val KEEP_MS = 12 * 3_600_000L
    @Volatile internal var now: () -> Long = { SystemClock.elapsedRealtime() }

    class Card internal constructor(val title: String, val text: String, internal val until: Long)
    private var card: Card? = null

    fun keep(request: JSONObject) {
        val title = request.optString("title").trim(); val text = request.optString("text").trim()
        val forMs = if (request.has("ttl_s")) minOf(KEEP_MS, request.optLong("ttl_s") * 1000) else KEEP_MS
        // A picture alone is not shown here, and the card before it is not the latest any more.
        card = if (title.isEmpty() && text.isEmpty()) null else Card(title, text, now() + forMs)
    }

    fun clear() { card = null }

    fun current(context: Context): Card? {
        if (card?.let { now() >= it.until } == true || AppSettings.read(context).optBoolean(OFF)) card = null
        return card
    }
}

/** Which standby zone holds the emphasis. The chat itself is a separate screen, not a fourth zone here. */
private enum class Focus { CLOCK, CALENDAR, BOARD }

private enum class Role { PRIMARY, SECONDARY, ACCENT }

private class ZoneLine(val view: TextView, val fullSp: Float, val dimSp: Float, val role: Role, val detail: Boolean = false)

/** One zone: [root] fills the zone's rectangle on screen, [content] is the column of lines inside it.
 *  The wing zones scroll, so their root is a ScrollView around the column; the clock's root is the column itself. */
private class Zone(val root: View, val content: LinearLayout) {
    val lines = mutableListOf<ZoneLine>()
    fun clear() { content.removeAllViews(); lines.clear() }
    fun resetScroll() { (root as? ScrollView)?.scrollTo(0, 0) }
}

/** The dome's background: the top half of an ellipse whose flat side lies on the screen's
 *  bottom edge — Mumu's silhouette, abstracted to one smooth arc. */
private class DomeDrawable(color: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val oval = RectF()
    var color: Int = color
        set(value) { field = value; invalidateSelf() }

    override fun draw(canvas: Canvas) {
        val b = bounds
        // The full ellipse is twice the dome's height; only its top half is on screen.
        oval.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top + 2f * b.height())
        paint.color = color
        canvas.drawArc(oval, 180f, 180f, true, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Drawable opacity") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** A short row of vertical bars: the waveform glyph that sits inside the dome. Still, it is
 *  the fixed glyph; while the dome records, [tickLive] feeds it the microphone's real level
 *  (the recorder's RMS), and the bars breathe with the voice. */
private class WaveformView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    var color: Int = Color.BLACK
        set(value) { field = value; invalidate() }

    private var liveLevel = -1f   // below zero: the still glyph
    private var smooth = 0f
    private var phase = 0f

    /** One beat of the recording ticker: the bars take the level on, smoothed, with a
     *  travelling ripple so a steady tone does not freeze them. */
    fun tickLive(level: Float) {
        smooth += (level - smooth) * 0.35f
        phase += 0.55f
        liveLevel = smooth
        invalidate()
    }

    fun goStill() { liveLevel = -1f; smooth = 0f; invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.color = color
        val unit = width / (2f * BARS.size - 1f)   // a bar and a gap share the same width
        for ((i, share) in BARS.withIndex()) {
            val barH = if (liveLevel >= 0f) {
                val ripple = 0.84f + 0.16f * kotlin.math.sin(phase + i * 0.9f)
                minOf(height.toFloat(), height * share * (0.22f + 1.05f * liveLevel) * ripple)
            } else height * share
            canvas.drawRoundRect(i * 2f * unit, (height - barH) / 2f, i * 2f * unit + unit, (height + barH) / 2f, unit / 2f, unit / 2f, paint)
        }
    }

    private companion object { val BARS = floatArrayOf(0.32f, 0.55f, 0.78f, 1f, 0.68f, 0.9f, 0.5f, 0.72f, 1f, 0.6f, 0.84f, 0.44f, 0.28f) }
}

/** The resting clock in its two drawn faces: an outline (stroke only, the digits hollow)
 *  and a dot matrix (the digits made of small round dots). The text and its size are the
 *  TextClock's own, so the drawn faces keep the same measure as the typed ones; the view
 *  is laid out over the clock zone and shares its wander. A character with no dot glyph
 *  (a letter, say) is drawn as a narrow space — the resting format is digits and a colon. */
/**
 * The battery ring, in the phone-widget manner: a thin ring whose aqua arc is the
 * charge itself - its length the percentage, the rest a dark grey track - with the
 * number small inside it. The colours are handed in by the standby (its own steps:
 * aqua, the cancel red at a low level, the dim ink), so the ring only draws. While
 * the battery charges, the arc breathes - its alpha swells and settles on a slow
 * cycle, driven by a light invalidate tick that runs only then.
 */
private class BatteryRingView(context: Context) : View(context) {
    /** Charge, 0-100; a negative level draws nothing. */
    var level = -1
        set(value) { if (field != value) { field = value; invalidate() } }
    var charging = false
        set(value) { if (field != value) { field = value; invalidate() } }
    var arcColor: Int = Color.rgb(169, 220, 216)
        set(value) { if (field != value) { field = value; invalidate() } }
    var trackColor: Int = Color.rgb(52, 54, 62)
        set(value) { if (field != value) { field = value; invalidate() } }
    var textColor: Int = Color.rgb(155, 160, 174)
        set(value) { if (field != value) { field = value; invalidate() } }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (level < 0 || width == 0 || height == 0) return
        val stroke = context.dp(3).toFloat()
        val inset = stroke / 2f + context.dp(2)
        oval.set(inset, inset, width - inset, height - inset)
        // The track: the whole circle, dark grey.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = trackColor
        paint.alpha = 255
        canvas.drawArc(oval, 0f, 360f, false, paint)
        // The charge: an arc from the top, as long as the level. Charging, it breathes.
        if (level > 0) {
            // Static, charging or not: the arc is the charge and nothing moves.
            paint.color = arcColor
            paint.alpha = 255
            canvas.drawArc(oval, -90f, 3.6f * level, false, paint)
        }
        // The number, small, centred.
        paint.style = Paint.Style.FILL
        paint.color = textColor
        paint.alpha = 255
        paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        paint.textSize = context.dp(11).toFloat()
        paint.textAlign = Paint.Align.CENTER
        val fm = paint.fontMetrics
        canvas.drawText(level.toString(), width / 2f, height / 2f - (fm.ascent + fm.descent) / 2f, paint)
    }
}

private class RestClockView(context: Context) : View(context) {
    /** 2 = outline, 4 = dot matrix (the resting style numbers). */
    var mode = 2
    var text: String = ""
        set(value) { if (field != value) { field = value; invalidate() } }
    var textSizePx: Float = 100f
        set(value) { if (field != value) { field = value; invalidate() } }
    var color: Int = Color.GRAY
        set(value) { if (field != value) { field = value; invalidate() } }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (text.isEmpty() || width == 0 || height == 0) return
        if (mode == 2) drawOutline(canvas) else drawDots(canvas)
    }

    private fun drawOutline(canvas: Canvas) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = maxOf(1.5f, textSizePx * 0.02f)
        paint.typeface = Typeface.create("sans-serif-thin", Typeface.NORMAL)
        paint.textSize = textSizePx
        paint.color = color
        paint.textAlign = Paint.Align.CENTER
        val fm = paint.fontMetrics
        canvas.drawText(text, width / 2f, height / 2f - (fm.ascent + fm.descent) / 2f, paint)
    }

    private fun drawDots(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.color = color
        // Each glyph is 3 cells wide and 5 tall, with one cell of air between glyphs;
        // a character without a glyph takes two cells of air instead.
        val units = text.sumOf { if (GLYPHS.containsKey(it)) 4 else 2 } - 1
        if (units <= 0) return
        var pitch = textSizePx * 0.78f / 5f
        if (pitch * units > width) pitch = width / units.toFloat()
        val gridW = pitch * units; val gridH = pitch * 5f
        var cx = (width - gridW) / 2f + pitch / 2f
        val cy0 = (height - gridH) / 2f + pitch / 2f
        val radius = pitch * 0.31f
        for (ch in text) {
            val glyph = GLYPHS[ch]
            if (glyph == null) { cx += pitch * 2f; continue }
            for (row in 0 until 5) for (col in 0 until 3) {
                if (glyph[row][col] == '1') canvas.drawCircle(cx + col * pitch, cy0 + row * pitch, radius, paint)
            }
            cx += pitch * 4f
        }
    }

    private companion object {
        val GLYPHS: Map<Char, Array<String>> = mapOf(
            '0' to arrayOf("111", "101", "101", "101", "111"),
            '1' to arrayOf("010", "010", "010", "010", "010"),
            '2' to arrayOf("111", "001", "111", "100", "111"),
            '3' to arrayOf("111", "001", "111", "001", "111"),
            '4' to arrayOf("101", "101", "111", "001", "001"),
            '5' to arrayOf("111", "100", "111", "001", "111"),
            '6' to arrayOf("111", "100", "111", "101", "111"),
            '7' to arrayOf("111", "001", "001", "010", "010"),
            '8' to arrayOf("111", "101", "111", "101", "111"),
            '9' to arrayOf("111", "101", "111", "001", "111"),
            ':' to arrayOf("000", "010", "000", "010", "000"),
            ' ' to arrayOf("000", "000", "000", "000", "000"),
        )
    }
}

private const val DAY_MS = 86_400_000L

/**
 * The standby screen as four zones on one black screen: calendar on the left, the clock in the
 * middle, a board on the right, and a Mumu dome along the bottom. Exactly one zone is emphasised
 * at a time; the others stay present at a low colour step (a dimmer palette, never alpha or blur),
 * so the eye always knows where everything lives. Tapping a zone emphasises it, tapping the clock
 * or the emphasised zone again settles back to the clock.
 * Swipes run parallel to the taps: from the clock, right opens the calendar and left the board,
 * the opposite swipe from a wing comes back. An emphasised wing scrolls: a drag inside it runs
 * through its whole list, while a tap (a touch without travel) still just switches the emphasis.
 * The whole arrangement still wanders a little every minute, so that nothing burns into the
 * display. Twenty seconds without a touch, in any standby state, drops it straight to a resting level
 * that keeps only the clock and the date, one colour step below presence; any touch brings
 * the full screen back, and that touch does nothing else. A double tap on the standby
 * drops it there at once.
 *
 * The dome is the voice terminal (stage 5): there is no chat screen behind it any more.
 * Holding the dome grows it in place and records a voice note down the chat page's own
 * path; sliding up while holding arms the cancel, lifting sends or discards. A reply —
 * the answer to a note, or a card that has just arrived — is read where it lands: the
 * clock shrinks to a small strip at the top and the text settles in a centred reading
 * column above the dome, the newest one arriving in Mumu aqua and settling to white.
 * A tap anywhere closes it. Recording and reading never fall to the resting level.
 */
class StandbyView(context: Context) : ViewGroup(context) {
    private fun contentColumn(centered: Boolean = false) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        if (centered) gravity = Gravity.CENTER
        setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
    }

    private fun scrollable(content: LinearLayout) = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private val calendarContent = contentColumn()
    private val calendarZone = Zone(scrollable(calendarContent), calendarContent)
    private val clockContent = contentColumn(centered = true)
    private val clockZone = Zone(clockContent, clockContent)
    private val boardContent = contentColumn()
    private val boardZone = Zone(scrollable(boardContent), boardContent)
    private val zones: Map<Focus, Zone> = mapOf(Focus.CALENDAR to calendarZone, Focus.CLOCK to clockZone, Focus.BOARD to boardZone)

    private val clock = TextClock(context).apply {
        includeFontPadding = false; gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-thin", Typeface.NORMAL)   // the design's clock is a hairline white
    }
    private val microphone: TextView
    private val connection: TextView
    private var dateLine: TextView? = null

    private val domeBackground = DomeDrawable(context.getColor(R.color.mumu_aqua))
    private val dome = LinearLayout(context)
    private val domeWave = WaveformView(context)
    private val domeDot = View(context)
    private val domeText = TextView(context)

    /** Role colours as [presence, full, night presence, night full]: de-emphasis swaps the palette
     *  step. The confirmed standby design is black and white only, so the steps are greys — presence
     *  a dark grey, emphasis white or light grey — and night is the same scale one step darker.
     *  The screen's one colour is the dome's Mumu aqua, which the accent role (the wake-word / call
     *  line under the clock) shares. */
    private val palettes: Map<Role, IntArray> = run {
        val ink = context.getColor(R.color.ink); val dim = context.getColor(R.color.ink_dim); val aqua = context.getColor(R.color.mumu_aqua)
        mapOf(
            Role.PRIMARY to intArrayOf(scaled(ink, 0.40f), ink, scaled(ink, 0.22f), scaled(ink, 0.74f)),
            Role.SECONDARY to intArrayOf(scaled(dim, 0.40f), dim, scaled(dim, 0.22f), scaled(dim, 0.72f)),
            Role.ACCENT to intArrayOf(scaled(aqua, 0.45f), aqua, scaled(aqua, 0.25f), scaled(aqua, 0.78f)),
        )
    }
    private val evaluator = ArgbEvaluator()

    private var focus = Focus.CLOCK
    private val emphasis = mutableMapOf(Focus.CLOCK to 1f, Focus.CALENDAR to 0f, Focus.BOARD to 0f)
    private var animator: ValueAnimator? = null
    private val idleHandler = Handler(Looper.getMainLooper())
    /** The one idle countdown. The reading states close back to the standby at
     *  their own deadline; the standby itself, in any of its states, falls
     *  straight to the resting level after [IDLE_MS] untouched (stage 5.3 -
     *  a wing no longer settles at the clock first). */
    private val idleBack = Runnable {
        when {
            convShown -> exitConversation()
            // Reading ends back at the clock state; the zones' own countdown is re-armed by exitReply.
            replyShown -> exitReply()
            voiceActive() || awaitLine != null -> Unit   // never rest mid-conversation (resetIdle does not arm here anyway)
            else -> enterRest()
        }
    }

    private val calRect = RectF(); private val clockRect = RectF(); private val boardRect = RectF(); private val domeRect = RectF()
    private val domeBand = RectF()
    private var clockShiftX = 0f
    private var wanderX = 0f; private var wanderY = 0f
    private var shortSide = 0

    private var downX = 0f; private var downY = 0f; private var gestured = false
    /** The last clean tap, kept for the double tap that drops the screen to rest. */
    private var lastTapAt = 0L; private var lastTapX = 0f; private var lastTapY = 0f
    private var domeLongPress: Runnable? = null
    private var domeLongFired = false

    // The dome as a voice terminal: a hold on the dome records in place.
    private var voiceRecorder: VoiceNoteRecorder? = null
    /** The hold has fired and the wake word is still letting go of the microphone. */
    private var voiceStarting = false
    /** The finger of the dome hold is still down (also while the microphone is being freed). */
    private var pressHeld = false
    /** The held finger has slid up past the cancel threshold; lifting now discards. */
    private var releaseCancel = false
    /** The verdict of a lift that came before the microphone was free: true sends, false discards, null = still held. */
    private var releasePending: Boolean? = null
    /** How far the dome has grown for recording, 0 (its standby height) to 1. */
    private var domeGrow = 0f
    private var domeGrowAnimator: ValueAnimator? = null
    /** How far the wings have faded away, 0 (present) to 1 (gone): recording and the reply share the fade. */
    private var wingsOut = 0f
    private var wingsAnimator: ValueAnimator? = null
    private val voiceTicker = object : Runnable {
        override fun run() {
            val r = voiceRecorder ?: return
            domeWave.tickLive(r.level())
            val label = context.getString(R.string.chat_voice_recording, (r.elapsedMs / 1000).toInt())
            if (microphone.text.toString() != label) microphone.text = label
            postDelayed(this, 90)
        }
    }
    /** The conversation line a note sent from the dome is waiting on, and its poll. */
    private var awaitLine: ChatLine? = null
    private var awaitDeadline = 0L
    private val awaitPoll = object : Runnable {
        override fun run() {
            val line = awaitLine ?: return
            if (!line.pending) {
                awaitLine = null
                // Reading the conversation back, the reply lands in the column
                // itself; the reply state is only for the standby screen.
                if (convShown) { refreshConversation(); resetIdle() } else showReply(line.text, fresh = true)
                return
            }
            if (SystemClock.elapsedRealtime() > awaitDeadline) { awaitLine = null; resetIdle(); return }
            postDelayed(this, 400)
        }
    }

    // The reply, read on this screen: a centred column above the dome.
    private val replyScroll: ScrollView
    private val replyBody: TextView
    private val replyRect = RectF()
    private var replyShown = false
    private var replyT = 0f
    private var replyAnimator: ValueAnimator? = null
    private var replyFadeAnimator: ValueAnimator? = null
    /** The first card seen after attach only sets the baseline; a later, different one is news. */
    private var replyCardBaseline = false
    private var replyCardShown: LastCard.Card? = null

    // The conversation, read back on this screen (stage 5.1): an upward swipe
    // starting on the dome opens the whole transcript in the reading column; the
    // dome shrinks to a small head at the bottom that still takes a hold to
    // record, and the clock steps aside into a rail on the left (stage 5.2).
    private val convScroll: ScrollView
    private val convColumn: LinearLayout
    private val convRect = RectF()
    private var convShown = false
    private var convT = 0f
    private var convAnimator: ValueAnimator? = null
    private var convSignature = ""
    private var convFollow = true
    /** The standby touch now going down started on the dome band: the conversation
     *  opens only for an upward swipe that starts there (stage 5.2) - a swipe up
     *  from anywhere else on the clock state is not the door any more. */
    private var downOnDome = false
    /** In the conversation, whether the reading drag is currently inside the dome
     *  band: entering it from above is the slide home (stage 5.2). */
    private var convInBand = false
    /** The slide home fired mid-drag; the lift that ends the drag is spent. */
    private var convDomeExit = false
    private val convTicker = object : Runnable {
        override fun run() {
            if (!convShown) return
            refreshConversation()
            postDelayed(this, CONV_TICK_MS)
        }
    }

    /** A three-second hold on the clock zone. Only the terminal activity sets this (its way
     *  out of the screen pin); the screen saver leaves it null. */
    var onClockLongPress: (() -> Unit)? = null
    private var clockLongPress: Runnable? = null
    private var clockLongFired = false

    /** The resting level: only the clock and the date, dimmer than presence. */
    private var resting = false
    /** The resting clock's face, one of five, advancing at every entry to the resting level. */
    private var restStyle = 0
    private var restStyleApplied = -1
    private val restClock = RestClockView(context)
    /** The battery ring in the bottom-left corner: standby furniture only - it rides
     *  the wander with the zones and the dome, fades with the wings, and never rests. */
    private val batteryRing = BatteryRingView(context)
    private val batteryRect = RectF()
    private var batteryKnown = false
    /** The resting drift: a slow, wide wander on top of the ordinary one, resting only. */
    private var restAnimX = 0f; private var restAnimY = 0f
    private var restSlot = Long.MIN_VALUE
    private var restDriftAnimator: ValueAnimator? = null
    private var lastW = 0; private var lastH = 0
    private var wokeGesture = false
    /** While resting, a just-arrived card lights the dome until this time. */
    private var peekUntil = 0L
    private val peekBack = Runnable { applyVisibility() }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var velocityTracker: VelocityTracker? = null

    /** A tap that landed outside every zone and the dome. The hosting activity ends the screen on
     *  it; the screen saver leaves this null and simply stays. Scroll drags never reach it. */
    var onTapOutside: (() -> Unit)? = null

    private var calendarState: CalendarState = CalendarState.NoPermission
    private var calendarLoadedAt = Long.MIN_VALUE
    private var calendarSignature = ""
    private var boardSignature = ""
    private var seenCard: LastCard.Card? = null

    private val observer: () -> Unit = { refresh() }
    private val tick = object : Runnable { override fun run() { refresh(); postDelayed(this, 5000) } }

    init {
        setBackgroundColor(Color.BLACK)
        clockZone.content.addView(clock)
        val date = TextClock(context).apply {
            val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEMMMMd")
            format12Hour = pattern; format24Hour = pattern
            includeFontPadding = false; gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        clockZone.lines += ZoneLine(date, 20f, 15f, Role.SECONDARY)
        dateLine = date
        clockZone.content.addView(date)
        microphone = addLine(clockZone, 16f, 13f, Role.ACCENT)
        connection = addLine(clockZone, 14f, 11f, Role.SECONDARY)
        // The clock block reads as one centred column: each line spans the zone and
        // centres its text, and onLayout shifts the whole block by clockShiftX so it
        // centres on the screen itself, not on the middle zone the wings leave it.
        for (line in listOf(clock, date, microphone, connection)) {
            line.gravity = Gravity.CENTER
            line.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        dome.orientation = LinearLayout.VERTICAL
        dome.gravity = Gravity.CENTER_HORIZONTAL
        dome.background = domeBackground
        dome.setPadding(context.dp(24), context.dp(14), context.dp(24), 0)
        domeWave.color = context.getColor(R.color.mumu_ink)
        dome.addView(domeWave, LinearLayout.LayoutParams(context.dp(84), context.dp(24)))
        val domeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, context.dp(7), 0, 0)
        }
        domeDot.background = dot(scaled(context.getColor(R.color.mumu_ink), 0.4f))
        domeRow.addView(domeDot, LinearLayout.LayoutParams(context.dp(9), context.dp(9)).apply { marginEnd = context.dp(8) })
        domeText.maxLines = 1; domeText.ellipsize = TextUtils.TruncateAt.END; domeText.textSize = 15f; domeText.includeFontPadding = false
        domeText.setTextColor(context.getColor(R.color.mumu_ink))
        domeRow.addView(domeText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        dome.addView(domeRow)
        // The reply's reading column: the chat reading column's own shape (an aqua dot
        // beside large body text), in a scroll of its own above the dome.
        replyBody = Ui.bodyText(context, 20f).apply {
            setLineSpacing(0f, 1.45f)
            setTextColor(context.getColor(R.color.ink))
        }
        val replyRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        replyRow.addView(View(context).apply {
            setBackgroundResource(R.drawable.dot_aqua)
            layoutParams = LinearLayout.LayoutParams(context.dp(9), context.dp(9)).apply { topMargin = context.dp(10); marginEnd = context.dp(12) }
        })
        replyRow.addView(replyBody, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val replyColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(replyRow) }
        replyScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
            addView(replyColumn, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        // The conversation column: the reply column's wider family - every line
        // of the transcript, his in aqua bubbles, Muse's as large body text.
        convColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        convScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
            addView(convColumn, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnScrollChangeListener { _, _, _, _, _ -> convFollow = !canScrollVertically(1) }
        }
        restClock.visibility = View.GONE
        batteryRing.visibility = View.GONE
        for (zone in zones.values) addView(zone.root)
        addView(dome)
        addView(batteryRing)
        addView(replyScroll)
        addView(convScroll)
        addView(restClock)
        rebuildCalendar()
        rebuildBoard(locked = false)
        applyEmphasis()
        applyVisibility()
    }

    private fun addLine(zone: Zone, fullSp: Float, dimSp: Float, role: Role, maxLines: Int = 1, detail: Boolean = false): TextView {
        val view = TextView(context).apply {
            this.maxLines = maxLines; ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, context.dp(2), 0, 0)
        }
        zone.content.addView(view)
        zone.lines += ZoneLine(view, fullSp, dimSp, role, detail)
        return view
    }

    /** A board line: the board hugs the right edge, so its lines span the zone and set
     *  their text against the right, mirroring the calendar against the left. */
    private fun addBoardLine(fullSp: Float, dimSp: Float, role: Role, maxLines: Int = 1, detail: Boolean = false): TextView {
        val view = addLine(boardZone, fullSp, dimSp, role, maxLines, detail)
        view.gravity = Gravity.END
        view.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        return view
    }

    private fun dot(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec); val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        shortSide = minOf(w, h)
        lastW = w; lastH = h
        computeRects(w, h)
        measureZone(calendarZone.root, calRect)
        measureZone(clockZone.root, clockRect)
        measureZone(boardZone.root, boardRect)
        measureZone(dome, domeRect)
        measureZone(replyScroll, replyRect)
        measureZone(convScroll, convRect)
        measureZone(restClock, clockRect)
        measureZone(batteryRing, batteryRect)
    }

    private fun measureZone(view: View, rect: RectF) {
        view.measure(
            MeasureSpec.makeMeasureSpec((rect.right - rect.left).toInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((rect.bottom - rect.top).toInt(), MeasureSpec.EXACTLY),
        )
    }

    /** Zone shares of the content area. The emphasised wing grows to 44% and borrows its width
     *  from the clock alone; the other wing never moves. Portrait stacks the same shares instead. */
    private fun computeRects(w: Int, h: Int) {
        if (w == 0 || h == 0) return
        val edge = context.dp(EDGE_DP)
        val travelX = maxOf(context.dp(10), w / 40)
        val areaW = (w - 2 * edge - travelX).toFloat()
        val left = edge.toFloat(); val top = edge.toFloat()
        // The dome: a half-ellipse 58% of the screen wide whose flat side lies on the screen's
        // bottom edge; the zones end a breath above its arc. For recording the dome grows
        // upward from the same base (domeGrow), over the zones' lower reaches; the zones
        // keep the ungrown height, so nothing jumps when it settles back.
        val domeH = minOf(w, h) * 0.27f
        // Reading the conversation back, the dome shrinks to a small head at
        // the bottom (its hold still records; grown from the small base it
        // grows proportionally further). The zones keep the full dome's height.
        val domeW = w * lerp(0.58f, 0.20f, convT)
        val domeBaseH = domeH * lerp(1f, 0.48f, convT)
        val zonesH = (h - domeH) - top - context.dp(8)
        val grownH = domeBaseH * (1f + lerp(0.85f, 1.5f, convT) * domeGrow)
        domeRect.set((w - domeW) / 2f, h - grownH, (w + domeW) / 2f, h.toFloat())
        // The dome's hit area is the whole band along the bottom, not the dome's own
        // rectangle: the full width, and a little above the arc, so a tap anywhere
        // along the bottom counts as the dome. Like the zone rects it is kept
        // untranslated; tapAt takes the wander off the touch for all of them alike.
        domeBand.set(0f, domeRect.top - context.dp(12), w.toFloat(), h.toFloat())
        // The battery ring: bottom-left corner, in the empty ground under the calendar
        // wing, clear of the centred dome. It is furniture, not a zone - computeRects
        // only parks it; place() drifts it with everything else.
        val ringSize = context.dp(40).toFloat()
        val ringBottom = h - context.dp(20).toFloat()
        batteryRect.set(left, ringBottom - ringSize, left + ringSize, ringBottom)
        if (w >= h) {
            val calW = areaW * lerp(0.22f, 0.44f, emphasis.getValue(Focus.CALENDAR))
            val boardW = areaW * lerp(0.28f, 0.44f, emphasis.getValue(Focus.BOARD))
            val clockW = areaW - calW - boardW
            calRect.set(left, top, left + calW, top + zonesH)
            clockRect.set(left + calW, top, left + calW + clockW, top + zonesH)
            boardRect.set(left + calW + clockW, top, left + areaW, top + zonesH)
        } else {
            val calH = zonesH * 0.22f; val boardH = zonesH * 0.28f; val clockH = zonesH - calH - boardH
            calRect.set(left, top, left + areaW, top + calH)
            clockRect.set(left, top + calH, left + areaW, top + calH + clockH)
            boardRect.set(left, top + calH + clockH, left + areaW, top + zonesH)
        }
        // How far the clock zone's centre sits from the screen's: its block is shifted
        // back by this much in onLayout, so the clock centres on the screen even
        // though the wings take unequal shares on either side of it.
        clockShiftX = w / 2f - (clockRect.left + clockRect.right) / 2f
        val standbyShiftX = clockShiftX
        // The reply: the column takes the middle 60% of the width, from below the
        // clock's strip to a breath above the dome; the clock zone itself glides to
        // a shallow strip across the top as replyT runs.
        replyRect.set(w * 0.20f, top + minOf(w, h) * 0.17f + context.dp(6), w * 0.80f, h - domeH - context.dp(8))
        // The conversation (stage 5.2): the clock steps aside into a narrow rail
        // on the left instead, so the column takes the screen's full height -
        // from the top edge down to a breath above the small dome head.
        convRect.set(w * 0.20f, top, w * 0.80f, h - domeBaseH - context.dp(8))
        if (convT > 0f) {
            val railW = minOf(minOf(w, h) * 0.22f, w * 0.18f)
            clockRect.left = lerp(clockRect.left, left, convT)
            clockRect.right = lerp(clockRect.right, left + railW, convT)
            clockRect.top = lerp(clockRect.top, top, convT)
            clockRect.bottom = lerp(clockRect.bottom, top + zonesH, convT)
            clockShiftX = lerp(standbyShiftX, 0f, convT)
        } else if (replyT > 0f) {
            val stripTop = top
            val stripBottom = top + minOf(w, h) * 0.17f
            clockRect.left = lerp(clockRect.left, left, replyT)
            clockRect.right = lerp(clockRect.right, left + areaW, replyT)
            clockRect.top = lerp(clockRect.top, stripTop, replyT)
            clockRect.bottom = lerp(clockRect.bottom, stripBottom, replyT)
            clockShiftX = w / 2f - (clockRect.left + clockRect.right) / 2f
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        layoutChild(calendarZone.root, calRect)
        layoutChild(clockZone.root, clockRect)
        layoutChild(boardZone.root, boardRect)
        layoutChild(dome, domeRect)
        layoutChild(replyScroll, replyRect)
        layoutChild(convScroll, convRect)
        layoutChild(restClock, clockRect)
        layoutChild(batteryRing, batteryRect)
        for (i in 0 until clockContent.childCount) clockContent.getChildAt(i).translationX = clockShiftX
        place()
    }

    private fun layoutChild(view: View, rect: RectF) {
        view.layout(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); WakeWord.observe(observer); CallSession.observe(observer); tick.run(); resetIdle() }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick); removeCallbacks(convTicker); removeCallbacks(peekBack); removeCallbacks(awaitPoll); removeCallbacks(voiceTicker)
        idleHandler.removeCallbacks(idleBack); animator?.cancel()
        domeGrowAnimator?.cancel(); wingsAnimator?.cancel(); replyAnimator?.cancel(); replyFadeAnimator?.cancel(); restDriftAnimator?.cancel(); convAnimator?.cancel()
        disarmDomeLongPress(); disarmClockLongPress()
        // A recording that loses its screen is discarded, never sent, and the wake word is given back its microphone.
        if (voiceRecorder != null || voiceStarting) { voiceRecorder?.cancel(); voiceRecorder = null; voiceStarting = false; pressHeld = false; WakeWord.resume(WakeWord.VOICE_NOTE) }
        WakeWord.unobserve(observer); CallSession.unobserve(observer); super.onDetachedFromWindow()
    }

    internal fun refresh() {
        val locked = Hardware.isLocked(context)   // as a screen saver it also shows then, to anybody
        fun set(view: TextView, text: String?) {
            if (view.text.toString() != text.orEmpty()) view.text = text.orEmpty()
        }
        set(connection, context.getString(GadgetService.stateLabel(DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState)))
        set(microphone, when {
            voiceRecorder != null -> context.getString(R.string.chat_voice_recording, ((voiceRecorder?.elapsedMs ?: 0) / 1000).toInt())
            CallSession.isLive() -> context.getString(R.string.standby_call)
            WakeWord.sign() == WakeWord.Sign.LISTENING -> context.getString(R.string.wake_listening)
            else -> null
        })
        // Resting, a new five-minute slot teleports the drift to its next
        // ground and takes the next of the clock's faces at the same instant
        // (stage 5.2): a whole rest no longer wears one face - it changes
        // with every move.
        if (resting) {
            val slot = System.currentTimeMillis() / REST_SLOT_MS
            if (slot != restSlot) {
                restSlot = slot
                val (tx, ty) = restTarget(slot)
                restDriftAnimator?.cancel()
                restAnimX = tx; restAnimY = ty
                restStyle = (restStyle + 1) % REST_STYLES
                restStyleApplied = -1   // force the new face on
            }
        }
        refreshCalendar()
        refreshBoard(locked)
        refreshDome(locked)
        refreshBattery(isNight())
        if (convShown) refreshConversation()
        applyEmphasis()
        applyVisibility()
        place()
    }

    private fun refreshCalendar() {
        val now = SystemClock.elapsedRealtime()
        if (calendarLoadedAt == Long.MIN_VALUE || now - calendarLoadedAt > 60_000) {
            calendarLoadedAt = now
            calendarState = CalendarReader.load(context)
        }
        val signature = when (val state = calendarState) {
            CalendarState.NoPermission -> "none"
            is CalendarState.Loaded -> state.events.joinToString("|") { "${it.begin}:${it.end}:${it.title}" }
        }
        if (signature != calendarSignature) { calendarSignature = signature; rebuildCalendar(); applyEmphasis(); applyVisibility() }
    }

    private fun timeLabel(event: StandbyEvent): String =
        if (event.allDay) context.getString(R.string.standby_all_day)
        else DateUtils.formatDateTime(context, event.begin, DateUtils.FORMAT_SHOW_TIME)

    private fun rebuildCalendar() {
        calendarZone.clear()
        val header = addLine(calendarZone, 17f, 13f, Role.SECONDARY)
        header.text = DateUtils.formatDateTime(context, System.currentTimeMillis(), DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE)
        when (val state = calendarState) {
            CalendarState.NoPermission -> addLine(calendarZone, 15f, 12f, Role.PRIMARY).text = context.getString(R.string.standby_cal_no_permission)
            is CalendarState.Loaded -> {
                val now = System.currentTimeMillis()
                val todayStart = CalendarReader.todayStart(now)
                val tomorrowStart = todayStart + DAY_MS
                val events = state.events
                val next = events.firstOrNull { it.end > now && it.begin < tomorrowStart }
                val tomorrowFirst = events.firstOrNull { it.begin >= tomorrowStart }
                if (next != null) {
                    addLine(calendarZone, 18f, 14f, Role.PRIMARY, maxLines = 2).text = "${timeLabel(next)} ${next.title}"
                    if (next.location.isNotEmpty()) addLine(calendarZone, 13f, 11f, Role.SECONDARY).text = next.location
                } else {
                    addLine(calendarZone, 15f, 12f, Role.PRIMARY).text = context.getString(R.string.standby_cal_none)
                    if (tomorrowFirst != null) {
                        addLine(calendarZone, 14f, 12f, Role.SECONDARY).text =
                            context.getString(R.string.standby_cal_tomorrow, "${timeLabel(tomorrowFirst)} ${tomorrowFirst.title}")
                    }
                }
                // The emphasised state opens the whole of today's timeline, past items struck through.
                // Every entry is added: the zone scrolls, so nothing has to be held back.
                val today = events.filter { it.begin < tomorrowStart }
                for (event in today) {
                    val line = addLine(calendarZone, 15f, 12f, if (event.end <= now) Role.SECONDARY else Role.PRIMARY, detail = true)
                    line.text = "${timeLabel(event)} ${event.title}"
                    if (event.end <= now) line.paintFlags = line.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                }
                if (next != null && tomorrowFirst != null) {
                    addLine(calendarZone, 14f, 12f, Role.SECONDARY, detail = true).text =
                        context.getString(R.string.standby_cal_tomorrow, "${timeLabel(tomorrowFirst)} ${tomorrowFirst.title}")
                }
            }
        }
    }

    private fun refreshBoard(locked: Boolean) {
        RemoteBoardData.maybeFetch(context)   // throttled inside; the board rebuilds when the cache lands
        val alarm = Alarms.next(context)
        val signature = listOf(
            alarm?.at?.toString().orEmpty(), alarm?.label.orEmpty(), locked.toString(),
            Calendar.getInstance().get(Calendar.WEEK_OF_YEAR).toString(),
            RemoteBoardData.cachedJson(context),
        ).joinToString("|")
        if (signature != boardSignature) { boardSignature = signature; rebuildBoard(locked); applyEmphasis(); applyVisibility() }
    }

    private fun rebuildBoard(locked: Boolean) {
        boardZone.clear()
        addBoardLine(13f, 11f, Role.SECONDARY).text = context.getString(R.string.standby_board)
        var shown = 0   // summary slots used; the rest of the board is detail, as before
        // The data channel first (stage 5.3): each line as two dim columns, label and
        // value, with a stale file marked above them. No snapshot - nothing fetched
        // yet, or the fetch failed - and the board is the device's own lines alone.
        val snapshot = RemoteBoardData.snapshot(context)
        if (snapshot != null) {
            if (snapshot.stale) {
                addBoardLine(11f, 10f, Role.SECONDARY).text =
                    context.getString(R.string.standby_board_stale, snapshot.generatedDay)
            }
            snapshot.lines.forEach { line ->
                addBoardRow(line.label, line.value, detail = shown >= SUMMARY_LINES)
                shown++
            }
        }
        val lines = mutableListOf<Pair<String, Role>>()
        Alarms.next(context)?.let {
            val time = DateUtils.formatDateTime(context, it.at, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
            lines += context.getString(R.string.standby_next, listOf(time, if (locked) "" else it.label).filter { part -> part.isNotEmpty() }.joinToString(" · ")) to Role.PRIMARY
        }
        lines += context.getString(R.string.standby_week, Calendar.getInstance().get(Calendar.WEEK_OF_YEAR)) to Role.SECONDARY
        lines.forEachIndexed { index, (text, role) ->
            addBoardLine(17f, 13f, role, maxLines = 2, detail = shown + index >= SUMMARY_LINES).text = text
        }
    }

    /** One channel line on the board: the label dim at the row's start, the value at
     *  its end - the board's two columns. Both halves are zone lines, so emphasis
     *  sizes and colours them with the rest of the board, and visibility treats the
     *  pair as one. */
    private fun addBoardRow(label: String, value: String, detail: Boolean) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val labelView = TextView(context).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, context.dp(2), 0, 0)
            text = label
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valueView = TextView(context).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.END
            setPadding(context.dp(8), context.dp(2), 0, 0)
            text = value
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        row.addView(labelView)
        row.addView(valueView)
        boardZone.content.addView(row)
        boardZone.lines += ZoneLine(labelView, 15f, 12f, Role.SECONDARY, detail)
        boardZone.lines += ZoneLine(valueView, 15f, 12f, Role.PRIMARY, detail)
    }

    private fun refreshDome(locked: Boolean) {
        // While the dome records, its text and wave belong to the recording; the card waits.
        if (voiceRecorder != null || voiceStarting) return
        val card = if (locked) null else LastCard.current(context)
        if (card == null) seenCard = null
        val unread = card != null && card !== seenCard
        domeText.text = when {
            locked || card == null -> context.getString(R.string.standby_pill_prompt)
            else -> card.text.ifEmpty { card.title }.replace('\n', ' ').trim()
                .ifEmpty { context.getString(R.string.standby_pill_prompt) }
        }
        // The dome is the screen's one patch of colour; at night it dims a step but stays aqua.
        domeBackground.color = context.getColor(if (isNight()) R.color.mumu_aqua_night else R.color.mumu_aqua)
        val ink = context.getColor(R.color.mumu_ink)
        domeDot.background = dot(if (unread) ink else scaled(ink, 0.4f))
        // Resting, a card that has just arrived is worth a brief light: the dome
        // comes up for a few seconds (applyVisibility times it by peekUntil), then
        // the screen settles back. A card already seen never peeks, and the peek
        // is not extended while it runs.
        if (resting && unread) {
            if (peekUntil == 0L) {
                peekUntil = SystemClock.elapsedRealtime() + PEEK_MS
                removeCallbacks(peekBack)
                postDelayed(peekBack, PEEK_MS)
            }
        } else if (!unread) peekUntil = 0L
        // A card that has just arrived is a reply arriving: in the full state it is
        // read on this screen. The first card seen after the screen attaches only
        // sets the baseline — it was already there, it is not news.
        if (!replyCardBaseline) {
            replyCardBaseline = true
            replyCardShown = card
        } else if (card != null && unread && card !== replyCardShown && !replyShown && !convShown && awaitLine == null) {
            replyCardShown = card
            showReply(cardText(card), fresh = true, card = card)
        }
    }

    /** A card read as one text: its title, then its body. */
    private fun cardText(card: LastCard.Card): String =
        listOf(card.title, card.text).filter { it.isNotEmpty() }.joinToString("\n\n")

    /** The dome's hit test, in untranslated coordinates (the caller has taken the
     *  wander off the touch, exactly as for the zone rects, so the test follows the
     *  dome wherever the wander has carried it): the whole band along the bottom. */
    private fun domeHit(px: Float, py: Float) = domeBand.contains(px, py)

    /** A tap somewhere on the screen, in this view's coordinates. True when it landed on a zone or the dome. */
    internal fun tapAt(x: Float, y: Float): Boolean {
        val px = x - wanderX; val py = y - wanderY
        if (domeHit(px, py)) {
            noteTouch()
            // A tap on the dome reads what it carries: an unread card opens as a reply
            // on this screen. With nothing unread the tap is simply spent — the dome's
            // conversation is the hold, not the tap, and no chat screen opens any more.
            val card = if (Hardware.isLocked(context)) null else LastCard.current(context)
            if (card != null && card !== seenCard) { replyCardShown = card; showReply(cardText(card), fresh = true, card = card) }
            return true
        }
        if (Hardware.isLocked(context)) return false   // locked: summaries only, details wait for the system unlock
        return when {
            calRect.contains(px, py) -> {
                (context as? Activity)?.let { CalendarReader.request(it) }
                setFocus(if (focus == Focus.CALENDAR) Focus.CLOCK else Focus.CALENDAR); true
            }
            boardRect.contains(px, py) -> { setFocus(if (focus == Focus.BOARD) Focus.CLOCK else Focus.BOARD); true }
            clockRect.contains(px, py) -> { setFocus(Focus.CLOCK); true }
            else -> false
        }
    }

    /** A second clean tap landing on the first one's spot inside the double-tap
     *  window. The pair is spent on resting at once, and the window is cleared, so
     *  a third tap starts a new pair. The taps are told apart at the second tap:
     *  it never reaches [tapAt], so no single-tap action fires twice - but the
     *  first tap has already done its own work (a zone switch, say), which the
     *  resting screen simply covers. One exception: a double tap that starts on
     *  the dome with an unread card - the first tap opens the card as a reply,
     *  and in the reply state the second tap closes the reading, as any tap
     *  there does. A hold is never a tap (it fires or is disarmed long before
     *  the lift), and a drag is not one either (it ends in [swipe]). */
    private fun isDoubleTap(x: Float, y: Float): Boolean {
        val slop = context.dp(DOUBLE_TAP_SLOP_DP).toFloat()
        val hit = SystemClock.uptimeMillis() - lastTapAt <= DOUBLE_TAP_MS &&
            abs(x - lastTapX) <= slop && abs(y - lastTapY) <= slop
        if (hit) lastTapAt = 0L
        return hit
    }

    private fun markTap(x: Float, y: Float) {
        lastTapAt = SystemClock.uptimeMillis(); lastTapX = x; lastTapY = y
    }

    /** Every touch passes through here first, so a tap, a scroll drag and a swipe can be told
     *  apart before any of them is acted on: travel beyond the touch slop makes the gesture a
     *  drag (the wing's ScrollView then runs it if it is a scroll), a drag that ends as a fling
     *  is handed to [swipe], and only a touch that lifts where it landed counts as a tap.
     *  Dragging also counts as activity for the idle timer, like any other touch. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; gestured = false
                downOnDome = domeHit(event.x - wanderX, event.y - wanderY)
                convInBand = downOnDome; convDomeExit = false
                if (replyShown || convShown) {
                    // Reading: a touch restarts the reading deadline. A drag scrolls
                    // the column (the children get it below); only a clean tap closes.
                    noteTouch()
                    if (convShown && !voiceActive() && !pressHeld && domeLongPress == null && clockLongPress == null) {
                        // The small dome head still takes a hold to record.
                        domeLongFired = false; clockLongFired = false
                        armDomeLongPress(event.x, event.y)
                        armClockLongPress(event.x, event.y)
                    }
                } else if (resting) {
                    // The touch that wakes the screen only wakes it: it does not also
                    // switch a zone, open the dome or read as a tap outside. One
                    // exception: while a just-arrived card lights the dome, a touch
                    // on the dome reads that card here at once.
                    wokeGesture = true
                    val peeking = SystemClock.elapsedRealtime() < peekUntil
                    val card = if (peeking) LastCard.current(context) else null
                    val onDome = domeHit(event.x - wanderX, event.y - wanderY)
                    exitRest()
                    if (card != null && onDome) { replyCardShown = card; showReply(cardText(card), fresh = true, card = card) }
                } else if (!voiceActive() && !pressHeld && domeLongPress == null && clockLongPress == null) {
                    noteTouch()
                    domeLongFired = false; clockLongFired = false
                    armDomeLongPress(event.x, event.y)
                    armClockLongPress(event.x, event.y)
                }
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                if (pressHeld || voiceActive()) {
                    // Holding the dome: travel is the cancel gesture, not a drag.
                    updateSlideCancel(event.y)
                } else if (!replyShown && !convShown && !resting) {
                    if (!gestured && (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)) gestured = true
                    if (gestured) noteTouch()
                    // A press on the dome is not given up for a tremble: only travel past
                    // the slide-to-cancel threshold disarms it - and upward, that travel
                    // is exactly the cancel gesture, so the recording never starts.
                    if (domeLongPress != null && (abs(event.x - downX) > context.dp(70) || abs(event.y - downY) > context.dp(70))) disarmDomeLongPress()
                    if (clockLongPress != null && (abs(event.x - downX) > context.dp(70) || abs(event.y - downY) > context.dp(70))) disarmClockLongPress()
                } else if (replyShown || convShown) {
                    if (!gestured && (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)) gestured = true
                    if (convShown && domeLongPress != null && (abs(event.x - downX) > context.dp(70) || abs(event.y - downY) > context.dp(70))) disarmDomeLongPress()
                    if (convShown && clockLongPress != null && (abs(event.x - downX) > context.dp(70) || abs(event.y - downY) > context.dp(70))) disarmClockLongPress()
                    if (convShown) {
                        // Sliding home: a reading drag that reaches the dome band
                        // from above ends the reading where it lands. A drag that
                        // started on the small dome itself never counts - it
                        // starts inside the band, and while its hold is armed the
                        // press guards below keep it the recording's.
                        val inBand = domeHit(event.x - wanderX, event.y - wanderY)
                        if (inBand && !convInBand && gestured && domeLongPress == null && clockLongPress == null && !pressHeld && !voiceActive()) {
                            convDomeExit = true
                            exitConversation()
                        }
                        convInBand = inBand
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(event)
                disarmDomeLongPress(); disarmClockLongPress()
                if (convDomeExit) convDomeExit = false
                else if (wokeGesture) wokeGesture = false
                else if (pressHeld || voiceActive()) finishVoicePress(send = !releaseCancel)
                else if (domeLongFired) domeLongFired = false
                else if (clockLongFired) clockLongFired = false
                else if (convShown) {
                    if (!gestured) {
                        // A clean tap: on the small dome it is spent (its conversation
                        // is the hold); outside the column it closes the reading.
                        val px = event.x - wanderX; val py = event.y - wanderY
                        if (!domeHit(px, py) && !convRect.contains(px, py)) exitConversation()
                    }
                    // A drag in the conversation is the column's own native
                    // scrolling and nothing else (stage 5.2): no overscroll or
                    // fling home. The ways back are the tap outside and the
                    // slide down into the dome band (the MOVE branch above).
                }
                else if (replyShown) { if (!gestured) exitReply() }
                else if (gestured) swipe(event.x - downX, event.y - downY)
                else if (isDoubleTap(event.x, event.y)) enterRest()
                else { markTap(event.x, event.y); if (!tapAt(event.x, event.y)) onTapOutside?.invoke() }
                velocityTracker?.recycle(); velocityTracker = null
            }
            MotionEvent.ACTION_CANCEL -> {
                // A gesture the system took away mid-hold cancels the note, as in the chat.
                if (pressHeld || voiceActive()) finishVoicePress(send = false)
                gestured = false; disarmDomeLongPress(); disarmClockLongPress(); domeLongFired = false; clockLongFired = false; wokeGesture = false; convDomeExit = false
                velocityTracker?.recycle(); velocityTracker = null
            }
        }
        super.dispatchTouchEvent(event)
        return true
    }

    /** A fling: travel well past the slop with real fling velocity behind it, one axis clearly
     *  dominant. Sideways swipes move between the states, mirroring where the zones sit: from
     *  the clock, right opens the calendar on its left and left opens the board on its right;
     *  from a wing, the opposite swipe settles back to the clock. A wing's own vertical drags
     *  stay its scroll. Like taps on the zones, swipes change nothing while the device is
     *  locked, and a swipe never ends the screen saver: only a tap outside the zones does
     *  that. While the dome records or a reply is being read, swipes are off altogether. */
    private fun swipe(dx: Float, dy: Float) {
        if (replyShown || voiceActive() || pressHeld) return
        val tracker = velocityTracker ?: return
        tracker.computeCurrentVelocity(1000)
        val minFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat()
        val travel = context.dp(48).toFloat()
        if (Hardware.isLocked(context)) return
        // Up from the dome, on the clock state: the conversation opens for
        // reading back (stage 5.2 - the swipe must have started on the dome
        // band; from anywhere else it opens nothing. The wings keep their
        // sideways swipes; their vertical drags are scrolls.)
        if (abs(dy) > abs(dx) && dy < -travel && abs(tracker.yVelocity) > minFling) {
            if (focus == Focus.CLOCK && !convShown && downOnDome) showConversation()
            return
        }
        if (abs(dx) > abs(dy) && abs(dx) > travel && abs(tracker.xVelocity) > minFling) {
            when (focus) {
                Focus.CLOCK -> setFocus(if (dx > 0) Focus.CALENDAR else Focus.BOARD)
                Focus.CALENDAR -> if (dx < 0) setFocus(Focus.CLOCK)
                Focus.BOARD -> if (dx > 0) setFocus(Focus.CLOCK)
            }
        }
    }

    /** A press that stays on the dome band grows into a long press: still down after the
     *  system's long-press timeout, it starts a voice note right here (see beginVoicePress).
     *  Any travel disarms it - the gesture is a scroll or a swipe instead - and lifting
     *  the finger disarms it too, leaving the plain tap to the dome. When it has fired,
     *  the lift that follows belongs to the recording: dispatchTouchEvent routes it to
     *  finishVoicePress, never to a tap. */
    private fun armDomeLongPress(x: Float, y: Float) {
        disarmDomeLongPress()
        if (!domeHit(x - wanderX, y - wanderY)) return
        val press = Runnable {
            domeLongPress = null
            noteTouch()
            beginVoicePress()
        }
        domeLongPress = press
        postDelayed(press, ViewConfiguration.getLongPressTimeout().toLong())
    }

    private fun disarmDomeLongPress() {
        domeLongPress?.let { removeCallbacks(it) }
        domeLongPress = null
    }

    /** A hold on the clock zone, three seconds: the terminal activity's deliberate way
     *  out of the screen pin. Armed only when a host is listening ([onClockLongPress]);
     *  travel disarms it like the dome's press. */
    private fun armClockLongPress(x: Float, y: Float) {
        disarmClockLongPress()
        if (onClockLongPress == null) return
        if (!clockRect.contains(x - wanderX, y - wanderY)) return
        val press = Runnable {
            clockLongPress = null
            clockLongFired = true
            onClockLongPress?.invoke()
        }
        clockLongPress = press
        postDelayed(press, CLOCK_HOLD_MS)
    }

    private fun disarmClockLongPress() {
        clockLongPress?.let { removeCallbacks(it) }
        clockLongPress = null
    }

    private fun voiceActive() = voiceRecorder != null || voiceStarting

    /** The dome's long press, fired with the finger still down: the recording starts
     *  here, on this screen, down the chat page's own path - the wake word lets go of
     *  the microphone first, the note goes out through ChatModel.sendVoice. The guards
     *  are the chat page's: not while locked, not during a call, not while a reply is
     *  still owed. Without the microphone permission the press only asks for it (from
     *  an activity; the screen saver cannot): a grant is not a press, so nothing
     *  records until the next hold - the chat page's rule, kept. */
    private fun beginVoicePress() {
        domeLongFired = true   // whatever happens, the coming lift is this press's, never a tap
        if (voiceActive() || pressHeld || replyShown) return
        if (Hardware.isLocked(context)) return
        if (CallSession.isActive() || ChatModel.busy) return
        if (!micGrantedNow()) {
            (context as? Activity)?.let { ChatPage.requestMic(it) }
            return
        }
        pressHeld = true; releaseCancel = false; releasePending = null; voiceStarting = true
        WakeWord.pause(WakeWord.VOICE_NOTE) { free ->
            voiceStarting = false
            if (free && startVoiceRecorder()) {
                // The finger lifted while the microphone was being freed: the press's
                // verdict was kept, and the note ends at once by it.
                val verdict = releasePending
                if (verdict != null) { releasePending = null; finishVoicePress(send = verdict) }
            } else {
                WakeWord.resume(WakeWord.VOICE_NOTE)
                pressHeld = false; releasePending = null
            }
        }
    }

    private fun micGrantedNow(): Boolean {
        val activity = context as? Activity
        return if (activity != null) ChatPage.micGranted(activity)
        else context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun startVoiceRecorder(): Boolean {
        if (ChatModel.busy || CallSession.isActive()) return false
        val r = VoiceNoteRecorder(context)
        r.onLimit = { post { if (voiceRecorder === r) finishVoicePress(send = true) } }
        r.onEnded = { post { if (voiceRecorder === r) finishVoicePress(send = r.elapsedMs > 0) } }
        if (!r.start()) return false
        voiceRecorder = r
        enterRecordingVisuals()
        removeCallbacks(voiceTicker); post(voiceTicker)
        resetIdle()   // the idle countdown is disarmed while the dome records
        return true
    }

    /** The recording's face: the dome grows, the wings fade away, the dome's line
     *  becomes the release hint. The clock stays: the seconds ride its second line. */
    private fun enterRecordingVisuals() {
        animateWings(out = true, ms = 260)
        domeGrowAnimator?.cancel()
        val from = domeGrow
        domeGrowAnimator = ValueAnimator.ofFloat(from, 1f).apply {
            duration = (300 * (1f - from)).toLong().coerceAtLeast(80)
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { domeGrow = it.animatedValue as Float; requestLayout() }
            start()
        }
        applyCancelVisual()
    }

    /** The dome settles back with an exhale, the wings return, and the dome's text and
     *  colours go back to the card's (refresh). */
    private fun exitRecordingVisuals() {
        animateWings(out = false, ms = 300)
        domeGrowAnimator?.cancel()
        val from = domeGrow
        domeGrowAnimator = ValueAnimator.ofFloat(from, 0f).apply {
            duration = (350 * from).toLong().coerceAtLeast(80)
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { domeGrow = it.animatedValue as Float; requestLayout() }
            start()
        }
        domeWave.goStill()
    }

    /** While holding, sliding up past the threshold arms the cancel: the hint turns
     *  to release-to-cancel in red and the dome's aqua takes a red cast; sliding back
     *  restores both. */
    private fun updateSlideCancel(rawY: Float) {
        val cancel = downY - rawY > context.dp(70)
        if (cancel == releaseCancel) return
        releaseCancel = cancel
        if (voiceRecorder == null) return   // still starting: the verdict is kept, the face follows when the recording starts
        applyCancelVisual()
    }

    /** The dome's recording face for the press's current verdict: release-to-send in
     *  the dome's ink, or release-to-cancel in red on a reddened dome. */
    private fun applyCancelVisual() {
        if (releaseCancel) {
            domeText.text = context.getString(R.string.chat_voice_release_cancel)
            domeText.setTextColor(context.getColor(R.color.mumu_cancel))
            domeBackground.color = blend(domeAqua(), context.getColor(R.color.mumu_cancel), 0.38f)
        } else {
            domeText.text = context.getString(R.string.standby_voice_release_send)
            domeText.setTextColor(context.getColor(R.color.mumu_ink))
            domeBackground.color = domeAqua()
        }
    }

    private fun domeAqua() = context.getColor(if (isNight()) R.color.mumu_aqua_night else R.color.mumu_aqua)

    private fun blend(a: Int, b: Int, t: Float): Int = evaluator.evaluate(t, a, b) as Int

    /** The lift (or the limit, or a cancel) ends the note. Sending goes out through
     *  ChatModel, the conversation's own door, and the reply is watched for on the
     *  line the send made. Discarding deletes the temp file and leaves no draft -
     *  the recorder's cancel, as in the chat. A lift that came while the microphone
     *  was still being freed is only recorded here; the pause callback finishes the
     *  note by it the moment the recording starts. */
    private fun finishVoicePress(send: Boolean) {
        val r = voiceRecorder
        if (r == null) {
            if (voiceStarting) { releasePending = send; pressHeld = false }
            return
        }
        voiceRecorder = null
        removeCallbacks(voiceTicker)
        pressHeld = false; releasePending = null; releaseCancel = false
        val seconds = ((r.elapsedMs + 500) / 1000).toInt().coerceAtLeast(1)
        val wav = if (send) r.stop() else { r.cancel(); null }
        WakeWord.resume(WakeWord.VOICE_NOTE)
        exitRecordingVisuals()
        refresh()
        if (!send || wav == null || ChatModel.busy) return
        val before = ChatModel.lines.lastOrNull()?.seq ?: 0L
        ChatModel.sendVoice(wav, seconds)
        val line = ChatModel.lines.lastOrNull { !it.mine && it.seq > before }
        if (line != null) {
            awaitLine = line
            awaitDeadline = SystemClock.elapsedRealtime() + AWAIT_MS
            removeCallbacks(awaitPoll); postDelayed(awaitPoll, 400)
            resetIdle()   // disarmed while the answer is owed
        }
    }

    /** The wings' one fade, shared by the recording and the reply: their alpha and
     *  their visibility follow wingsOut and replyT together, so the two never fight. */
    private fun animateWings(out: Boolean, ms: Long) {
        wingsAnimator?.cancel()
        val from = wingsOut
        val to = if (out) 1f else 0f
        if (from == to) { applyWingFade(); return }
        wingsAnimator = ValueAnimator.ofFloat(from, to).apply {
            duration = (ms * abs(to - from)).toLong().coerceAtLeast(60)
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { wingsOut = it.animatedValue as Float; applyWingFade() }
            start()
        }
    }

    private fun applyWingFade() {
        val a = (1f - wingsOut) * (1f - replyT) * (1f - convT)
        for (zone in listOf(calendarZone, boardZone)) {
            zone.root.alpha = a
            if (!resting) zone.root.visibility = if (a <= 0f) View.GONE else View.VISIBLE
        }
        // The battery ring is standby furniture: it fades with the wings, is gone
        // while resting (the resting screen is clock and date only), and stays
        // hidden until the system has given a first reading.
        batteryRing.alpha = a
        batteryRing.visibility = if (resting || !batteryKnown || a <= 0f) View.GONE else View.VISIBLE
    }

    /** The battery, read off the system's sticky battery broadcast on the ordinary
     *  refresh tick - no receiver is registered, nothing is held. The ring takes the
     *  level, the charging state, and colours at the standby's own steps: the dome's
     *  aqua for the arc (the cancel red when the level runs low), a dark grey track,
     *  the dim ink for the number; night takes the arc one step darker. */
    private fun refreshBattery(night: Boolean) {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (intent == null || level < 0 || scale <= 0) { batteryKnown = false; return }
        batteryKnown = true
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        batteryRing.level = level * 100 / scale
        batteryRing.charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        // One step dimmer than the standby's own steps: the ring is furniture,
        // never the thing the eye lands on. The low-charge red is dimmed too.
        batteryRing.arcColor = when {
            batteryRing.level <= 20 -> scaled(context.getColor(R.color.mumu_cancel), 0.55f)
            night -> scaled(context.getColor(R.color.mumu_aqua_night), 0.5f)
            else -> scaled(context.getColor(R.color.mumu_aqua), 0.55f)
        }
        batteryRing.trackColor = if (night) Color.rgb(24, 25, 30) else Color.rgb(33, 35, 41)
        batteryRing.textColor = scaled(context.getColor(R.color.ink_dim), 0.6f)
    }

    /** A reply to read, on this screen: the column fades and rises in, the wings fade
     *  out, the clock glides to its strip (computeRects follows replyT). A fresh reply
     *  arrives in Mumu aqua and settles to white over a few seconds; one already read
     *  never colours again. Reading arms the 90-second deadline (resetIdle). */
    private fun showReply(text: String, fresh: Boolean, card: LastCard.Card? = null) {
        if (card != null) seenCard = card
        if (replyShown && replyBody.text.toString() == text) { resetIdle(); return }
        replyBody.text = text
        replyScroll.scrollTo(0, 0)
        replyShown = true
        resetIdle()
        replyAnimator?.cancel()
        val from = replyT
        replyAnimator = ValueAnimator.ofFloat(from, 1f).apply {
            duration = (320 * (1f - from)).toLong().coerceAtLeast(100)
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                replyT = it.animatedValue as Float
                replyScroll.alpha = replyT
                applyWingFade()
                applyEmphasis()
                applyVisibility()
                requestLayout()
            }
            start()
        }
        applyVisibility()
        if (fresh) {
            replyFadeAnimator?.cancel()
            val aqua = context.getColor(R.color.mumu_aqua)
            val ink = context.getColor(R.color.ink)
            replyBody.setTextColor(aqua)
            replyFadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = REPLY_FADE_MS
                addUpdateListener { replyBody.setTextColor(evaluator.evaluate(it.animatedValue as Float, aqua, ink) as Int) }
                start()
            }
        } else {
            replyFadeAnimator?.cancel()
            replyBody.setTextColor(context.getColor(R.color.ink))
        }
    }

    /** Reading is over: the column settles away and the zones come back. */
    private fun exitReply() {
        if (!replyShown) return
        replyShown = false
        replyFadeAnimator?.cancel()
        replyBody.setTextColor(context.getColor(R.color.ink))
        replyAnimator?.cancel()
        val from = replyT
        replyAnimator = ValueAnimator.ofFloat(from, 0f).apply {
            duration = (280 * from).toLong().coerceAtLeast(100)
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                replyT = it.animatedValue as Float
                replyScroll.alpha = replyT
                applyWingFade()
                applyEmphasis()
                applyVisibility()
                requestLayout()
            }
            start()
        }
        applyVisibility()
        resetIdle()
    }

    /** The conversation, opened by an upward swipe that starts on the dome: the
     *  clock steps aside into its rail on the left, the wings fade, the dome
     *  shrinks to its small head, and the whole transcript stands in the reading
     *  column at the screen's full height, newest at the end. A reading state of
     *  this same screen - no chat screen opens. */
    private fun showConversation() {
        if (convShown || replyShown || resting || voiceActive() || pressHeld) return
        if (Hardware.isLocked(context)) return
        convShown = true
        convSignature = ""
        convFollow = true
        refreshConversation()
        resetIdle()
        removeCallbacks(convTicker); post(convTicker)
        convAnimator?.cancel()
        val from = convT
        convAnimator = ValueAnimator.ofFloat(from, 1f).apply {
            duration = (320 * (1f - from)).toLong().coerceAtLeast(100)
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                convT = it.animatedValue as Float
                convScroll.alpha = convT
                applyWingFade()
                applyEmphasis()
                applyVisibility()
                requestLayout()
            }
            start()
        }
        applyVisibility()
        // Land on the newest line once the glide has laid the column out.
        convScroll.postDelayed({ if (convShown && convFollow) convScroll.scrollTo(0, convColumn.height) }, 360)
    }

    /** Back to the clock state: the column settles away, the dome and the wings return. */
    private fun exitConversation() {
        if (!convShown) return
        convShown = false
        removeCallbacks(convTicker)
        convAnimator?.cancel()
        val from = convT
        convAnimator = ValueAnimator.ofFloat(from, 0f).apply {
            duration = (280 * from).toLong().coerceAtLeast(100)
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                convT = it.animatedValue as Float
                convScroll.alpha = convT
                applyWingFade()
                applyEmphasis()
                applyVisibility()
                requestLayout()
            }
            start()
        }
        applyVisibility()
        resetIdle()
    }

    /** Rebuilds the transcript column when the conversation has moved. The
     *  reader's place is kept: a reader at the end follows new lines down; a
     *  reader scrolled up to re-read is left where they are. */
    private fun refreshConversation() {
        val lines = ChatModel.lines
        val signature = lines.joinToString("|") { "${it.seq}:${it.text.hashCode()}:${it.pending}:${it.failed}" }
        if (signature == convSignature) return
        convSignature = signature
        val follow = convFollow
        convColumn.removeAllViews()
        if (lines.isEmpty()) {
            convColumn.addView(Ui.bodyText(context, 15f).apply {
                text = context.getString(R.string.standby_conv_empty)
                setTextColor(context.getColor(R.color.ink_dim))
                setPadding(0, context.dp(16), 0, 0)
            })
        }
        for (line in lines) convColumn.addView(if (line.mine) convBubble(line) else convReply(line))
        if (follow) convScroll.post { convScroll.scrollTo(0, convColumn.height) }
    }

    /** Muse's line in the conversation column: the reading column's own shape -
     *  an aqua dot beside large body text. A line still owed, or a failure, is a
     *  small note standing in the same column. */
    private fun convReply(line: ChatLine): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(12); bottomMargin = context.dp(12) }
        }
        row.addView(View(context).apply {
            setBackgroundResource(R.drawable.dot_aqua)
            layoutParams = LinearLayout.LayoutParams(context.dp(9), context.dp(9)).apply { topMargin = context.dp(10); marginEnd = context.dp(12) }
        })
        val note = line.failed || (line.pending && line.parts.isEmpty())
        row.addView(Ui.bodyText(context, if (note) 14f else 20f).apply {
            text = line.text
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            if (note) {
                setLineSpacing(0f, 1.3f)
                setTextColor(context.getColor(if (line.failed) R.color.bad else R.color.ink_dim))
            } else {
                setLineSpacing(0f, 1.45f)
                setTextColor(context.getColor(R.color.ink))
            }
        })
        return row
    }

    /** His line: the aqua bubble, right-aligned. A voice note keeps the shape
     *  the chat page gives it - the wave glyph and its length - because the
     *  line itself carries no transcript, only the note's seconds. */
    private fun convBubble(line: ChatLine): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6); bottomMargin = context.dp(6) }
        }
        val seconds = voiceSeconds(line.text)
        if (seconds == null) {
            row.addView(Ui.bodyText(context, 20f).apply {
                text = line.text
                setBackgroundResource(R.drawable.bubble_mine_aqua)
                setPadding(context.dp(16), context.dp(11), context.dp(16), context.dp(11))
                maxWidth = (resources.displayMetrics.widthPixels * 0.5f).toInt()
                setLineSpacing(0f, 1.3f)
                setTextColor(context.getColor(R.color.mumu_ink))
            })
            return row
        }
        val bubble = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bubble_mine_aqua)
            setPadding(context.dp(16), context.dp(11), context.dp(16), context.dp(11))
        }
        bubble.addView(WaveformView(context).apply {
            color = context.getColor(R.color.mumu_ink)
            layoutParams = LinearLayout.LayoutParams(context.dp(84), context.dp(24)).apply { marginEnd = context.dp(12) }
        })
        bubble.addView(Ui.bodyText(context, 20f).apply {
            text = line.text
            setTextColor(context.getColor(R.color.mumu_ink))
        })
        row.addView(bubble)
        return row
    }

    /** The seconds in a voice note's line, or null when the line is not one - the
     *  chat page's probe: the line's text is the chat_voice_line format filled in. */
    private fun voiceSeconds(text: String): Int? {
        val probe = context.getString(R.string.chat_voice_line, 424242)
        val marker = "424242"
        val at = probe.indexOf(marker)
        if (at < 0) return null
        val prefix = probe.substring(0, at)
        val suffix = probe.substring(at + marker.length)
        if (text.length <= prefix.length + suffix.length || !text.startsWith(prefix) || !text.endsWith(suffix)) return null
        return text.substring(prefix.length, text.length - suffix.length).trim().toIntOrNull()
    }

    private fun setFocus(target: Focus) {
        if (target != focus) {
            focus = target
            for (zone in zones.values) zone.resetScroll()   // a zone is always entered at its top
            applyVisibility()   // the content set changes at once; sizes and colours then glide
            val from = emphasis.toMap()
            val to = Focus.values().associateWith { if (it == target) 1f else 0f }
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 260
                addUpdateListener { animation ->
                    val t = animation.animatedValue as Float
                    for (zone in Focus.values()) emphasis[zone] = lerp(from.getValue(zone), to.getValue(zone), t)
                    applyEmphasis()
                    requestLayout()
                }
                start()
            }
        }
        resetIdle()
    }

    private fun noteTouch() { resetIdle() }

    /** The one idle countdown: any touch starts it over, whatever state the screen
     *  is in; while the screen rests it stays disarmed, because only a touch brings
     *  the full screen back - and that touch starts the countdown again. While the
     *  dome records or an answer is owed it stays disarmed too (neither state may
     *  fall to rest); while a reply is read, the deadline is the reading one. */
    private fun resetIdle() {
        idleHandler.removeCallbacks(idleBack)
        if (resting || voiceActive() || awaitLine != null) return
        idleHandler.postDelayed(idleBack, if (replyShown || convShown) REPLY_IDLE_MS else IDLE_MS)
    }

    /** The resting level: the wings and the dome go away, the clock and the date
     *  stay, one colour step below presence. The wander still runs - place() moves
     *  the clock zone like any other - so nothing sits still long enough to burn in.
     *  Each entry wears the next of the clock's five resting faces, faded in, and
     *  starts the wide resting drift. */
    private fun enterRest() {
        if (resting || replyShown || convShown || voiceActive() || awaitLine != null) return
        resting = true
        restStyle = (restStyle + 1) % REST_STYLES
        restStyleApplied = -1   // force the new face on
        applyEmphasis()
        applyVisibility()
        // The new face fades in over the settle.
        clockZone.root.alpha = 0f
        clockZone.root.animate().alpha(1f).setDuration(450).start()
        restClock.alpha = 0f
        restClock.animate().alpha(1f).setDuration(450).start()
        restSlot = System.currentTimeMillis() / REST_SLOT_MS
        val (tx, ty) = restTarget(restSlot)
        restDriftAnimator?.cancel()
        restAnimX = tx; restAnimY = ty
    }

    private fun exitRest() {
        if (!resting) return
        resting = false
        peekUntil = 0L
        clockZone.root.animate().cancel()
        clockZone.root.alpha = 1f
        restClock.animate().cancel()
        restClock.alpha = 1f
        // The wide drift folds back to the ordinary wander, gently.
        animateRestDrift(0f, 0f, 600)
        applyEmphasis()
        applyVisibility()
        resetIdle()
    }

    /** The resting drift's ground for one five-minute slot: a pseudo-random place,
     *  seeded by the slot itself (so the date and the hour are the seed), anywhere
     *  within a seventh of the screen in either direction of centre. */
    private fun restTarget(slot: Long): Pair<Float, Float> {
        val random = java.util.Random(slot * 1_000_003L + 17L)
        val tx = (random.nextFloat() * 2f - 1f) * (lastW / 7f)
        val ty = (random.nextFloat() * 2f - 1f) * (lastH / 7f)
        return tx to ty
    }

    /** The resting drift's one remaining glide: folding back to the ordinary
     *  wander as the screen wakes. Inside the rest the drift teleports instead
     *  (enterRest and the slot change in refresh). */
    private fun animateRestDrift(tx: Float, ty: Float, ms: Long) {
        restDriftAnimator?.cancel()
        val sx = restAnimX; val sy = restAnimY
        if (sx == tx && sy == ty) return
        restDriftAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                restAnimX = lerp(sx, tx, t); restAnimY = lerp(sy, ty, t)
                place()
            }
            start()
        }
    }

    /** The resting level's colours: the presence greys taken one step further down. */
    private fun restColor(role: Role, night: Boolean): Int =
        scaled(palettes.getValue(role)[1], if (night) 0.16f else 0.28f)

    private fun applyVisibility() {
        // Resting, the wings and the dome are gone - except for the dome's brief
        // peek at a card that has just arrived, which peekUntil times.
        val peeking = resting && SystemClock.elapsedRealtime() < peekUntil
        dome.visibility = if (resting && !peeking) View.GONE else View.VISIBLE
        // The resting screen is clock and date only: the battery ring never rests.
        if (resting) batteryRing.visibility = View.GONE
        replyScroll.visibility = if (replyT > 0f) View.VISIBLE else View.GONE
        convScroll.visibility = if (convT > 0f) View.VISIBLE else View.GONE
        // The small dome head keeps only its wave; its text row returns while it records.
        val domeRowGone = convT > 0.5f && !voiceActive()
        domeText.visibility = if (domeRowGone) View.GONE else View.VISIBLE
        domeDot.visibility = if (domeRowGone) View.GONE else View.VISIBLE
        for ((zoneFocus, zone) in zones) {
            zone.root.visibility = if (resting && zoneFocus != Focus.CLOCK) View.GONE else View.VISIBLE
            for (line in zone.lines) {
                val wanted = when {
                    resting -> zoneFocus == Focus.CLOCK && line.view === dateLine
                    // Reading, the clock zone keeps only the clock itself, in its strip;
                    // its small lines go once the glide is half done, not at its first frame.
                    maxOf(replyT, convT) > 0.5f && zoneFocus == Focus.CLOCK -> false
                    else -> (!line.detail || focus == zoneFocus) && line.view.text.isNotEmpty()
                }
                line.view.visibility = if (wanted) View.VISIBLE else View.GONE
            }
        }
        // The wings' fade owns their visibility whenever it has run them out.
        if (!resting) applyWingFade()
    }

    private fun applyEmphasis() {
        val night = isNight()
        for ((zoneFocus, zone) in zones) {
            val e = emphasis.getValue(zoneFocus)
            for (line in zone.lines) {
                line.view.setTextSize(TypedValue.COMPLEX_UNIT_SP, lerp(line.dimSp, line.fullSp, e))
                line.view.setTextColor(colorFor(line.role, e, night))
            }
        }
        val clockE = emphasis.getValue(Focus.CLOCK)
        if (shortSide > 0) {
            var size = lerp(shortSide * 0.105f, shortSide * 0.24f, clockE)
            // Reading, the clock is a small strip at the top: its size glides down with the reading.
            val readT = maxOf(replyT, convT)
            if (readT > 0f) size = lerp(size, shortSide * 0.085f, readT)
            clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        }
        clock.setTextColor(colorFor(Role.PRIMARY, clockE, night))
        fitClockText()
        if (resting) {
            dateLine?.setTextColor(restColor(Role.SECONDARY, night))
            applyRestStyle(night)
        } else if (restStyleApplied != -1) {
            // Out of rest, the clock is its standby self again.
            clock.visibility = View.VISIBLE
            clock.typeface = Typeface.create("sans-serif-thin", Typeface.NORMAL)
            restClock.visibility = View.GONE
            restStyleApplied = -1
        }
        if (restClock.visibility == View.VISIBLE) {
            restClock.text = clock.text?.toString().orEmpty()
            restClock.textSizePx = clock.textSize
        }
    }

    /** The resting clock's five faces, all at the resting level's dim step, never brighter:
     *  0 the standby's own thin white, 1 the same hand in warm ivory, 2 an outline in dark
     *  aqua (drawn, hollow), 3 a serif in warm grey, 4 a dot matrix in pale grey (drawn).
     *  The drawn faces hand the TextClock's place to [restClock]; the typed ones only
     *  restyle it. */
    private fun applyRestStyle(night: Boolean) {
        val style = restStyle
        when (style) {
            2, 4 -> {
                clock.visibility = View.INVISIBLE
                restClock.mode = style
                restClock.color = restStyleColor(style, night)
                restClock.text = clock.text?.toString().orEmpty()
                restClock.textSizePx = clock.textSize
                restClock.visibility = View.VISIBLE
            }
            else -> {
                clock.visibility = View.VISIBLE
                restClock.visibility = View.GONE
                clock.typeface = if (style == 3) Typeface.SERIF else Typeface.create("sans-serif-thin", Typeface.NORMAL)
                clock.setTextColor(restStyleColor(style, night))
            }
        }
        restStyleApplied = style
    }

    /** One resting face's colour: the resting dim factors (0.28 by day, 0.16 by night)
     *  on the face's own base colour - the same step the greys take, never a step up. */
    private fun restStyleColor(style: Int, night: Boolean): Int {
        val factor = if (night) 0.16f else 0.28f
        return when (style) {
            1 -> scaled(Color.rgb(239, 230, 208), factor)          // warm ivory
            2 -> scaled(context.getColor(R.color.mumu_aqua), factor)   // dark aqua, for the outline
            3 -> scaled(Color.rgb(207, 200, 188), factor)          // warm grey, for the serif
            4 -> restColor(Role.PRIMARY, night)                    // pale grey, for the dots
            else -> restColor(Role.PRIMARY, night)
        }
    }

    /** The clock keeps its anchor in the middle zone, but an emphasised wing borrows width from it.
     *  If the time at the dimmed size would be wider than what is left of the zone, shrink it to
     *  fit rather than letting it clip against the zone's edge. */
    private fun fitClockText() {
        val room = clockRect.width() - clockContent.paddingLeft - clockContent.paddingRight
        if (room <= 0) return
        val text = clock.text?.toString().orEmpty()
        if (text.isEmpty()) return
        val width = clock.paint.measureText(text)
        if (width > room) clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, clock.textSize * room / width)
    }

    private fun colorFor(role: Role, e: Float, night: Boolean): Int {
        val palette = palettes.getValue(role)
        return evaluator.evaluate(e, if (night) palette[2] else palette[0], if (night) palette[3] else palette[1]) as Int
    }

    private fun isNight(): Boolean {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return hour >= 23 || hour < 7
    }

    private fun place() {
        if (width == 0 || height == 0) return
        val travelX = maxOf(context.dp(10), width / 40); val travelY = maxOf(context.dp(10), height / 40)
        // Teleport (stage 5.2, replacing the W1 continuous glide): the wander
        // holds one pseudo-random ground per five-minute slot - seeded by the
        // slot, anywhere within the travel in either direction - and jumps to
        // the next outright. No glide, no steps; place() runs on the refresh
        // tick, so a new slot is taken within seconds of its boundary. The hit
        // tests subtract whatever ground is current, exactly as before.
        val wanderSlot = System.currentTimeMillis() / WANDER_SLOT_MS
        val wanderRandom = java.util.Random(wanderSlot * 1_000_003L + 91L)
        wanderX = (wanderRandom.nextFloat() * 2f - 1f) * travelX
        wanderY = (wanderRandom.nextFloat() * 2f - 1f) * travelY
        for ((zoneFocus, zone) in zones) {
            // The clock zone carries the resting drift on top of the wander; the
            // wings and the dome keep the ordinary one, so their hit tests (which
            // take off wanderX/wanderY only) are untouched.
            val drift = zoneFocus == Focus.CLOCK
            zone.root.translationX = wanderX + if (drift) restAnimX else 0f
            zone.root.translationY = wanderY + if (drift) restAnimY else 0f
        }
        dome.translationX = wanderX; dome.translationY = wanderY
        batteryRing.translationX = wanderX; batteryRing.translationY = wanderY
        restClock.translationX = wanderX + restAnimX
        restClock.translationY = wanderY + restAnimY
        replyScroll.translationX = wanderX
        replyScroll.translationY = wanderY + (1f - replyT) * context.dp(28)
        convScroll.translationX = wanderX
        convScroll.translationY = wanderY + (1f - convT) * context.dp(28)
    }

    companion object {
        private const val EDGE_DP = 24
        /** The standby untouched this long, in any state, falls to the resting level. */
        private const val IDLE_MS = 20_000L
        /** A double tap: two clean taps this close in time and space rest the screen. */
        private const val DOUBLE_TAP_MS = 300L
        private const val DOUBLE_TAP_SLOP_DP = 48
        private const val REPLY_IDLE_MS = 90_000L
        private const val PEEK_MS = 15_000L
        private const val SUMMARY_LINES = 2
        private const val AWAIT_MS = 120_000L
        private const val REPLY_FADE_MS = 2_500L
        private const val CLOCK_HOLD_MS = 3_000L
        private const val REST_STYLES = 5
        /** The resting drift changes its ground this often - and teleports
         *  there, taking the next of the clock's faces with it (stage 5.2). */
        private const val REST_SLOT_MS = 5 * 60_000L
        /** The conversation column's live-update beat while it is open. */
        private const val CONV_TICK_MS = 600L
        /** The ordinary wander's slot: one pseudo-random ground per slot,
         *  jumped to outright (stage 5.2 teleport, replacing the stage 5.1
         *  continuous glide; the slot boundary is the resting drift's too). */
        private const val WANDER_SLOT_MS = 5 * 60_000L

        /** Where it is at [minute] within [room]: to the far end in [steps] minutes, and back. */
        internal fun wander(minute: Long, steps: Int, room: Int): Int {
            val at = (minute % (2 * steps)).toInt()
            return maxOf(0, room) * (if (at <= steps) at else 2 * steps - at) / steps
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        private fun scaled(color: Int, factor: Float): Int = Color.rgb(
            (Color.red(color) * factor).toInt(), (Color.green(color) * factor).toInt(), (Color.blue(color) * factor).toInt()
        )
    }
}
/**
 * The standby screen as a resident terminal: a plain activity the user opens on
 * purpose - the home page's Terminal mode - and leaves on purpose. It hosts the
 * same [StandbyView] as the screen saver. In terminal mode the activity also asks
 * the system to pin it (startLockTask): pinned, the status bar cannot be pulled
 * down and no stray gesture leaves - the one way out is the view's three-second
 * hold on the clock, which unpins and finishes. Pinning needs the system's own
 * "app pinning" setting; without it startLockTask fails or is refused, and the
 * activity simply stays the plain immersive screen it was, where Back and Home
 * leave as usual. The dream cannot be pinned (a system limit) and keeps its own
 * behaviour; it remains the second road to the same screen.
 */
class StandbyActivity : Activity() {
    private lateinit var standby: StandbyView
    private var pinHint: TextView? = null
    private var pinTried = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        standby = StandbyView(this)
        standby.onClockLongPress = { exitTerminal() }
        val frame = android.widget.FrameLayout(this)
        frame.addView(standby)
        val hint = TextView(this).apply {
            text = getString(R.string.standby_pin_hint)
            setTextColor(getColor(R.color.ink_dim))
            textSize = 13f
            gravity = Gravity.CENTER
            alpha = 0f
            visibility = View.GONE
        }
        frame.addView(hint, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        ).apply { topMargin = dp(18) })
        pinHint = hint
        setContentView(frame)
        CalendarReader.request(this)
    }

    override fun onResume() {
        super.onResume()
        pinTerminal()
    }

    /** Pins the terminal, once per visit. A failure - the system's pinning setting
     *  is off, or the call is refused - is silent here: the plain immersive screen
     *  stays, and the delivery notes carry the one-time setting to the owner. When
     *  the pin engages, a small line at the top names the way out, then fades. */
    private fun pinTerminal() {
        val manager = getSystemService(android.app.ActivityManager::class.java) ?: return
        if (manager.lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE) { showPinHint(); return }
        if (pinTried) return
        pinTried = true
        try { startLockTask() } catch (_: Exception) { return }
        // The system may put its own confirmation first; read the state again shortly.
        standby.postDelayed({
            if (manager.lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE) showPinHint()
        }, 600)
    }

    private fun showPinHint() {
        val hint = pinHint ?: return
        hint.animate().cancel()
        hint.visibility = View.VISIBLE
        hint.animate().alpha(1f).setDuration(300).withEndAction {
            hint.animate().alpha(0f).setStartDelay(3_200).setDuration(600).withEndAction { hint.visibility = View.GONE }.start()
        }.start()
    }

    /** The clock hold's landing: unpin (when pinned) and finish - a deliberate exit. */
    private fun exitTerminal() {
        val manager = getSystemService(android.app.ActivityManager::class.java)
        if (manager?.lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE) {
            try { stopLockTask() } catch (_: Exception) {}
        }
        finish()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CalendarReader.REQUEST_CODE) standby.refresh()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.hide(android.view.WindowInsets.Type.systemBars())
        else @Suppress("DEPRECATION") run {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }
}

/** The same as Android's screen saver. Interactive, so that the zones and the dome can be tapped;
 *  the system unlock still gates the chat and the detail states when the device is locked. */
class StandbyDream : DreamService() {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = true
        isFullscreen = true
        setContentView(StandbyView(this))
    }
}
