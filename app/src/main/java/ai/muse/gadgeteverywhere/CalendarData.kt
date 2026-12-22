package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import java.util.Calendar

/** One calendar instance inside the standby window (today 00:00 to tomorrow 24:00). */
data class StandbyEvent(
    val title: String,
    val begin: Long,
    val end: Long,
    val location: String,
    val allDay: Boolean,
)

/** What the calendar zone can show. No permission is a state, not an error: the zone degrades to the date alone. */
sealed interface CalendarState {
    object NoPermission : CalendarState
    data class Loaded(val events: List<StandbyEvent>) : CalendarState
}

/** Reads the device calendar for the standby screen. The Pixel syncs the owner's Google calendar locally,
 *  so this stays on the device: no network, no account access beyond the one runtime permission. */
object CalendarReader {
    const val REQUEST_CODE = 4711

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Asks for the calendar permission when the standby screen lives in an activity. In the screen saver
     *  there is no activity to ask from, and the zone simply stays in its degraded state. */
    fun request(activity: Activity) {
        if (!hasPermission(activity)) activity.requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), REQUEST_CODE)
    }

    fun todayStart(now: Long = System.currentTimeMillis()): Long = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** Instances overlapping [today 00:00, the day after tomorrow 00:00), sorted by begin. */
    fun load(context: Context): CalendarState {
        if (!hasPermission(context)) return CalendarState.NoPermission
        val begin = todayStart()
        val end = begin + 2 * DAY_MS
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, begin); ContentUris.appendId(it, end)
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.ALL_DAY,
        )
        return try {
            val events = mutableListOf<StandbyEvent>()
            context.contentResolver.query(uri, projection, null, null, CalendarContract.Instances.BEGIN + " ASC")?.use { cursor ->
                while (cursor.moveToNext()) {
                    events += StandbyEvent(
                        title = cursor.getString(0)?.trim().orEmpty(),
                        begin = cursor.getLong(1),
                        end = cursor.getLong(2),
                        location = cursor.getString(3)?.trim().orEmpty(),
                        allDay = cursor.getInt(4) != 0,
                    )
                }
            }
            CalendarState.Loaded(events)
        } catch (e: SecurityException) {
            CalendarState.NoPermission
        } catch (e: Exception) {
            CalendarState.Loaded(emptyList())
        }
    }

    private const val DAY_MS = 86_400_000L
}
