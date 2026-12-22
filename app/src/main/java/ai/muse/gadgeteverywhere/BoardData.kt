package ai.muse.gadgeteverywhere

import android.content.Context

/**
 * Data for the standby board zone that does not live on the device: countdowns to near
 * deadlines and progress lines (for example a practice count with its as-of date).
 *
 * TODO(stage 2b): feed this from the Dash data channel (the daily refresh writes a small
 * data file with upcoming deadlines and progress summaries). That channel does not exist
 * yet, so the only implementation is [EmptyBoardData] and the board zone falls back to
 * what the device knows locally: the next alarm and the date / week. Nothing personal is
 * hardcoded here, and nothing should be: dates belong in the data file, not in the code.
 */
interface BoardDataProvider {
    /** Ready-to-show countdown lines, nearest first. */
    fun countdowns(context: Context): List<String>

    /** Ready-to-show progress lines, each carrying its own as-of note where relevant. */
    fun progress(context: Context): List<String>
}

/** The stage 2a provider: no external data yet, so both lists are empty. */
object EmptyBoardData : BoardDataProvider {
    override fun countdowns(context: Context): List<String> = emptyList()
    override fun progress(context: Context): List<String> = emptyList()
}
