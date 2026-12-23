package ai.muse.gadgeteverywhere

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Data for the standby board zone that does not live on the device: countdowns to near
 * deadlines and progress lines (for example a practice count with its as-of date).
 *
 * The channel is [RemoteBoardData] (stage 2b, landed in stage 5.3): a small JSON file
 * on this repo's `board-data` branch, fetched over its raw URL and cached on the
 * device. [EmptyBoardData] stays as the empty provider. Nothing personal is hardcoded
 * here, and nothing should be: dates belong in the data file, not in the code.
 */
interface BoardDataProvider {
    /** Ready-to-show countdown lines, nearest first. */
    fun countdowns(context: Context): List<String>

    /** Ready-to-show progress lines, each carrying its own as-of note where relevant. */
    fun progress(context: Context): List<String>
}

/** The stage 2a provider: no external data, so both lists are empty. */
object EmptyBoardData : BoardDataProvider {
    override fun countdowns(context: Context): List<String> = emptyList()
    override fun progress(context: Context): List<String> = emptyList()
}

/** One board line as the channel carries it: a short label and its value. */
data class BoardLine(val label: String, val value: String)

/** A parsed board file: the day it was generated, its lines, and whether it has gone stale. */
data class BoardSnapshot(val generatedAt: String, val stale: Boolean, val lines: List<BoardLine>) {
    /** The generated day as MM-DD, for the stale marker. */
    val generatedDay: String get() = generatedAt.drop(5)
}

/**
 * The board data channel. The file lives on the fork's `board-data` branch - the repo
 * is public, so the raw URL needs no token:
 *
 *     { "generated_at": "2026-12-23",
 *       "lines": [ { "label": "...", "value": "..." }, ... ] }     // at most four lines
 *
 * [maybeFetch] re-downloads it about every half hour on a background thread and caches
 * the raw JSON on the device; a file that does not parse never replaces the cache.
 * [snapshot] reads the cache only - no cache, or a cache that does not parse, gives
 * null and the board falls back to what the device knows (next alarm, week number).
 * A snapshot whose generated day is more than 36 hours old is stale; the board marks
 * it rather than hiding it. A Muse-side daily job rewrites the file; this side only
 * reads.
 */
object RemoteBoardData : BoardDataProvider {
    private const val BOARD_URL = "https://raw.githubusercontent.com/xiaoji00000/muse-gadget-everywhere/board-data/board.json"
    private const val PREFS = "board_channel"
    private const val KEY_JSON = "board_json"
    private const val KEY_ATTEMPT = "board_attempt"
    private const val REFRESH_MS = 30 * 60_000L
    private const val EMPTY_RETRY_MS = 2 * 60_000L
    private const val STALE_MS = 36 * 3_600_000L
    private const val MAX_LINES = 4

    @Volatile private var fetching = false

    override fun countdowns(context: Context): List<String> =
        snapshot(context)?.lines?.map { "${it.label} \u00b7 ${it.value}" } ?: emptyList()

    override fun progress(context: Context): List<String> = emptyList()

    /** The cached file's raw JSON, or "" - the board's rebuild signature rides on it. */
    fun cachedJson(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_JSON, null) ?: ""

    fun snapshot(context: Context): BoardSnapshot? {
        val json = cachedJson(context)
        return if (json.isEmpty()) null else parse(json)
    }

    /** Downloads the file when the last attempt is old enough; never blocks, never throws. */
    fun maybeFetch(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val window = if (prefs.getString(KEY_JSON, null) == null) EMPTY_RETRY_MS else REFRESH_MS
        val now = System.currentTimeMillis()
        if (fetching || now - prefs.getLong(KEY_ATTEMPT, 0L) < window) return
        fetching = true
        prefs.edit().putLong(KEY_ATTEMPT, now).apply()
        Thread {
            try {
                val conn = URL(BOARD_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.setRequestProperty("Cache-Control", "no-cache")
                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    // Only a file that parses may replace the cache.
                    if (parse(text) != null) prefs.edit().putString(KEY_JSON, text).apply()
                }
                conn.disconnect()
            } catch (e: Exception) {
                // Offline or a bad answer: whatever is cached (or the fallback) stands.
            } finally {
                fetching = false
            }
        }.start()
    }

    private fun parse(json: String): BoardSnapshot? {
        return try {
            val root = JSONObject(json)
            val generatedAt = root.getString("generated_at")
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(generatedAt)
            val lines = mutableListOf<BoardLine>()
            val array = root.getJSONArray("lines")
            for (i in 0 until minOf(array.length(), MAX_LINES)) {
                val item = array.getJSONObject(i)
                lines += BoardLine(item.getString("label"), item.getString("value"))
            }
            if (day == null || lines.isEmpty()) null
            else BoardSnapshot(generatedAt, System.currentTimeMillis() - day.time > STALE_MS, lines)
        } catch (e: Exception) {
            null
        }
    }
}
