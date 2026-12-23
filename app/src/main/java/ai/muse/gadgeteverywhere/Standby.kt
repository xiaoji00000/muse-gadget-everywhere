package ai.muse.gadgeteverywhere

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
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

/** A short row of vertical bars: the waveform glyph that sits inside the dome. */
private class WaveformView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    var color: Int = Color.BLACK
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.color = color
        val unit = width / (2f * BARS.size - 1f)   // a bar and a gap share the same width
        for ((i, share) in BARS.withIndex()) {
            val barH = height * share
            canvas.drawRoundRect(i * 2f * unit, (height - barH) / 2f, i * 2f * unit + unit, (height + barH) / 2f, unit / 2f, unit / 2f, paint)
        }
    }

    private companion object { val BARS = floatArrayOf(0.32f, 0.55f, 0.78f, 1f, 0.68f, 0.9f, 0.5f, 0.72f, 1f, 0.6f, 0.84f, 0.44f, 0.28f) }
}

private const val DAY_MS = 86_400_000L

/**
 * The standby screen as four zones on one black screen: calendar on the left, the clock in the
 * middle, a board on the right, and a Mumu dome along the bottom. Exactly one zone is emphasised
 * at a time; the others stay present at a low colour step (a dimmer palette, never alpha or blur),
 * so the eye always knows where everything lives. Tapping a zone emphasises it, tapping the clock
 * or the emphasised zone again settles back to the clock, and 60 s without a touch does the same.
 * Swipes run parallel to the taps: from the clock, right opens the calendar and left the board,
 * the opposite swipe from a wing comes back, and an upward fling on the clock opens the chat.
 * An emphasised wing scrolls: a drag inside it runs through its whole list, while a tap (a touch
 * without travel) still just switches the emphasis. The whole arrangement still wanders a little
 * every minute, so that nothing burns into the display. A minute without a touch in
 * the full state settles it further, to a resting level that keeps only the clock and
 * the date, one colour step below presence; any touch brings the full screen back,
 * and that touch does nothing else.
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
    /** The one idle countdown, in two steps: a wing left alone comes back to the
     *  clock first; the clock left alone drops to the resting level. */
    private val idleBack = Runnable {
        if (focus != Focus.CLOCK) setFocus(Focus.CLOCK) else enterRest()
    }

    private val calRect = RectF(); private val clockRect = RectF(); private val boardRect = RectF(); private val domeRect = RectF()
    private val domeBand = RectF()
    private var clockShiftX = 0f
    private var wanderX = 0f; private var wanderY = 0f
    private var shortSide = 0

    private var downX = 0f; private var downY = 0f; private var gestured = false
    private var domeLongPress: Runnable? = null
    private var domeLongFired = false
    /** The resting level: only the clock and the date, dimmer than presence. */
    private var resting = false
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
        for (zone in zones.values) addView(zone.root)
        addView(dome)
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
        computeRects(w, h)
        measureZone(calendarZone.root, calRect)
        measureZone(clockZone.root, clockRect)
        measureZone(boardZone.root, boardRect)
        measureZone(dome, domeRect)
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
        // bottom edge; the zones end a breath above its arc.
        val domeW = w * 0.58f
        val domeH = minOf(w, h) * 0.27f
        val zonesH = (h - domeH) - top - context.dp(8)
        domeRect.set((w - domeW) / 2f, h - domeH, (w + domeW) / 2f, h.toFloat())
        // The dome's hit area is the whole band along the bottom, not the dome's own
        // rectangle: the full width, and a little above the arc, so a tap anywhere
        // along the bottom counts as the dome. Like the zone rects it is kept
        // untranslated; tapAt takes the wander off the touch for all of them alike.
        domeBand.set(0f, domeRect.top - context.dp(12), w.toFloat(), h.toFloat())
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
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        layoutChild(calendarZone.root, calRect)
        layoutChild(clockZone.root, clockRect)
        layoutChild(boardZone.root, boardRect)
        layoutChild(dome, domeRect)
        for (i in 0 until clockContent.childCount) clockContent.getChildAt(i).translationX = clockShiftX
        place()
    }

    private fun layoutChild(view: View, rect: RectF) {
        view.layout(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); WakeWord.observe(observer); CallSession.observe(observer); tick.run(); resetIdle() }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick); removeCallbacks(peekBack); idleHandler.removeCallbacks(idleBack); animator?.cancel()
        WakeWord.unobserve(observer); CallSession.unobserve(observer); super.onDetachedFromWindow()
    }

    internal fun refresh() {
        val locked = Hardware.isLocked(context)   // as a screen saver it also shows then, to anybody
        fun set(view: TextView, text: String?) {
            if (view.text.toString() != text.orEmpty()) view.text = text.orEmpty()
        }
        set(connection, context.getString(GadgetService.stateLabel(DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState)))
        set(microphone, when {
            CallSession.isLive() -> context.getString(R.string.standby_call)
            WakeWord.sign() == WakeWord.Sign.LISTENING -> context.getString(R.string.wake_listening)
            else -> null
        })
        refreshCalendar()
        refreshBoard(locked)
        refreshDome(locked)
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
        val alarm = Alarms.next(context)
        val signature = listOf(
            alarm?.at?.toString().orEmpty(), alarm?.label.orEmpty(), locked.toString(),
            Calendar.getInstance().get(Calendar.WEEK_OF_YEAR).toString(),
            EmptyBoardData.countdowns(context).joinToString(), EmptyBoardData.progress(context).joinToString(),
        ).joinToString("|")
        if (signature != boardSignature) { boardSignature = signature; rebuildBoard(locked); applyEmphasis(); applyVisibility() }
    }

    private fun rebuildBoard(locked: Boolean) {
        boardZone.clear()
        addBoardLine(13f, 11f, Role.SECONDARY).text = context.getString(R.string.standby_board)
        val lines = mutableListOf<Pair<String, Role>>()
        // External lines first (empty until the board data channel lands), then what the device knows.
        EmptyBoardData.countdowns(context).forEach { lines += it to Role.PRIMARY }
        EmptyBoardData.progress(context).forEach { lines += it to Role.SECONDARY }
        Alarms.next(context)?.let {
            val time = DateUtils.formatDateTime(context, it.at, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
            lines += context.getString(R.string.standby_next, listOf(time, if (locked) "" else it.label).filter { part -> part.isNotEmpty() }.joinToString(" · ")) to Role.PRIMARY
        }
        lines += context.getString(R.string.standby_week, Calendar.getInstance().get(Calendar.WEEK_OF_YEAR)) to Role.SECONDARY
        lines.forEachIndexed { index, (text, role) ->
            addBoardLine(17f, 13f, role, maxLines = 2, detail = index >= SUMMARY_LINES).text = text
        }
    }

    private fun refreshDome(locked: Boolean) {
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
    }

    /** The dome's hit test, in untranslated coordinates (the caller has taken the
     *  wander off the touch, exactly as for the zone rects, so the test follows the
     *  dome wherever the wander has carried it): the whole band along the bottom. */
    private fun domeHit(px: Float, py: Float) = domeBand.contains(px, py)

    /** A tap somewhere on the screen, in this view's coordinates. True when it landed on a zone or the dome. */
    internal fun tapAt(x: Float, y: Float): Boolean {
        val px = x - wanderX; val py = y - wanderY
        if (domeHit(px, py)) { noteTouch(); openChat(); return true }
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

    /** Every touch passes through here first, so a tap, a scroll drag and a swipe can be told
     *  apart before any of them is acted on: travel beyond the touch slop makes the gesture a
     *  drag (the wing's ScrollView then runs it if it is a scroll), a drag that ends as a fling
     *  is handed to [swipe], and only a touch that lifts where it landed counts as a tap.
     *  Dragging also counts as activity for the idle timer, like any other touch. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; gestured = false
                if (resting) {
                    // The touch that wakes the screen only wakes it: it does not also
                    // switch a zone, open the dome or read as a tap outside.
                    wokeGesture = true
                    exitRest()
                } else {
                    noteTouch()
                    domeLongFired = false; armDomeLongPress(event.x, event.y)
                }
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                if (!gestured && (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)) gestured = true
                if (gestured) noteTouch()
                // A press on the dome is not given up for a tremble: only travel past
                // the slide-to-cancel threshold disarms it - and upward, that travel
                // is exactly the cancel gesture, so the chat never opens.
                if (domeLongPress != null && (abs(event.x - downX) > context.dp(70) || abs(event.y - downY) > context.dp(70))) disarmDomeLongPress()
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(event)
                disarmDomeLongPress()
                if (wokeGesture) wokeGesture = false
                else if (domeLongFired) domeLongFired = false
                else if (gestured) swipe(event.x - downX, event.y - downY)
                else if (!tapAt(event.x, event.y)) onTapOutside?.invoke()
                velocityTracker?.recycle(); velocityTracker = null
            }
            MotionEvent.ACTION_CANCEL -> { gestured = false; disarmDomeLongPress(); domeLongFired = false; wokeGesture = false; velocityTracker?.recycle(); velocityTracker = null }
        }
        super.dispatchTouchEvent(event)
        return true
    }

    /** A fling: travel well past the slop with real fling velocity behind it, one axis clearly
     *  dominant. Sideways swipes move between the states, mirroring where the zones sit: from
     *  the clock, right opens the calendar on its left and left opens the board on its right;
     *  from a wing, the opposite swipe settles back to the clock. A wing's own vertical drags
     *  stay its scroll — the one vertical gesture is an upward fling that starts on the clock
     *  zone, which opens the chat exactly like the dome. Like taps on the zones, swipes change
     *  nothing while the device is locked, and a swipe never ends the screen saver: only a tap
     *  outside the zones does that. */
    private fun swipe(dx: Float, dy: Float) {
        val tracker = velocityTracker ?: return
        tracker.computeCurrentVelocity(1000)
        val minFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat()
        val travel = context.dp(48).toFloat()
        if (Hardware.isLocked(context)) return
        if (abs(dx) > abs(dy) && abs(dx) > travel && abs(tracker.xVelocity) > minFling) {
            when (focus) {
                Focus.CLOCK -> setFocus(if (dx > 0) Focus.CALENDAR else Focus.BOARD)
                Focus.CALENDAR -> if (dx < 0) setFocus(Focus.CLOCK)
                Focus.BOARD -> if (dx > 0) setFocus(Focus.CLOCK)
            }
        } else if (abs(dy) > abs(dx) && abs(dy) > travel && abs(tracker.yVelocity) > minFling && dy < 0) {
            val px = downX - wanderX; val py = downY - wanderY
            if (clockRect.contains(px, py)) { noteTouch(); openChat() }
        }
    }

    /** A press that stays on the dome band grows into a long press: still down after the
     *  system's long-press timeout, it opens the chat already recording (see openChat).
     *  Any travel disarms it - the gesture is a scroll or a swipe instead - and lifting
     *  the finger disarms it too, leaving the plain tap to open the chat as before.
     *  When it has fired, the lift that follows is spent: dispatchTouchEvent swallows it,
     *  so the chat does not open twice. */
    private fun armDomeLongPress(x: Float, y: Float) {
        disarmDomeLongPress()
        if (!domeHit(x - wanderX, y - wanderY)) return
        val press = Runnable {
            domeLongPress = null
            domeLongFired = true
            noteTouch()
            openChat(voice = true)
        }
        domeLongPress = press
        postDelayed(press, ViewConfiguration.getLongPressTimeout().toLong())
    }

    private fun disarmDomeLongPress() {
        domeLongPress?.let { removeCallbacks(it) }
        domeLongPress = null
    }

    private fun openChat(voice: Boolean = false) {
        seenCard = LastCard.current(context)
        // The dome opens the conversation's own screen; ControlActivity's chat page stays in
        // its navigation as the fallback. A long press on the dome asks the chat screen
        // to open already recording a voice note.
        context.startActivity(
            Intent(context, ChatActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply {
                if (voice) putExtra(ChatActivity.EXTRA_START_VOICE, true)
            }
        )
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
     *  the full screen back - and that touch starts the countdown again. */
    private fun resetIdle() {
        idleHandler.removeCallbacks(idleBack)
        if (!resting) idleHandler.postDelayed(idleBack, IDLE_MS)
    }

    /** The resting level: the wings and the dome go away, the clock and the date
     *  stay, one colour step below presence. The wander still runs - place() moves
     *  the clock zone like any other - so nothing sits still long enough to burn in. */
    private fun enterRest() {
        if (resting) return
        resting = true
        applyEmphasis()
        applyVisibility()
    }

    private fun exitRest() {
        if (!resting) return
        resting = false
        peekUntil = 0L
        applyEmphasis()
        applyVisibility()
        resetIdle()
    }

    /** The resting level's colours: the presence greys taken one step further down. */
    private fun restColor(role: Role, night: Boolean): Int =
        scaled(palettes.getValue(role)[1], if (night) 0.16f else 0.28f)

    private fun applyVisibility() {
        // Resting, the wings and the dome are gone - except for the dome's brief
        // peek at a card that has just arrived, which peekUntil times.
        val peeking = resting && SystemClock.elapsedRealtime() < peekUntil
        dome.visibility = if (resting && !peeking) View.GONE else View.VISIBLE
        for ((zoneFocus, zone) in zones) {
            zone.root.visibility = if (resting && zoneFocus != Focus.CLOCK) View.GONE else View.VISIBLE
            for (line in zone.lines) {
                val wanted = when {
                    resting -> zoneFocus == Focus.CLOCK && line.view === dateLine
                    else -> (!line.detail || focus == zoneFocus) && line.view.text.isNotEmpty()
                }
                line.view.visibility = if (wanted) View.VISIBLE else View.GONE
            }
        }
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
        if (shortSide > 0) clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, lerp(shortSide * 0.105f, shortSide * 0.24f, clockE))
        clock.setTextColor(colorFor(Role.PRIMARY, clockE, night))
        fitClockText()
        if (resting) {
            clock.setTextColor(restColor(Role.PRIMARY, night))
            dateLine?.setTextColor(restColor(Role.SECONDARY, night))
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

    private fun place(minute: Long = System.currentTimeMillis() / 60_000) {
        if (width == 0 || height == 0) return
        val travelX = maxOf(context.dp(10), width / 40); val travelY = maxOf(context.dp(10), height / 40)
        wanderX = wander(minute, 7, travelX).toFloat()
        wanderY = wander(minute, 11, travelY).toFloat()
        for (zone in zones.values) { zone.root.translationX = wanderX; zone.root.translationY = wanderY }
        dome.translationX = wanderX; dome.translationY = wanderY
    }

    companion object {
        private const val EDGE_DP = 24
        private const val IDLE_MS = 60_000L
        private const val PEEK_MS = 15_000L
        private const val SUMMARY_LINES = 2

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
 * purpose - the home page's Terminal mode - and leaves on purpose, with Back or
 * Home. It hosts the same [StandbyView] as the screen saver (zones, dome, swipes,
 * the dome's long press into a voice note), but where the dream is at the mercy of
 * the system's idle and lock flow, this is ordinary app behaviour: the screen stays
 * on, no stray tap outside the zones ends it, nothing finishes it from onPause,
 * and coming back after Home or a lock simply resumes it. The dream remains as
 * the second road to the same screen.
 */
class StandbyActivity : Activity() {
    private lateinit var standby: StandbyView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        standby = StandbyView(this)
        setContentView(standby)
        CalendarReader.request(this)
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
