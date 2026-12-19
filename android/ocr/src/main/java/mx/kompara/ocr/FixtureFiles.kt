package mx.kompara.ocr

import java.io.File

/**
 * TEMP DIAG (debug builds only): the debug recorder's newest frame files, oldest first, for the whole process, so both
 * lanes' pipelines keep the cap with one delete per recorded frame (TD-V4-34). Only [prune] lists the directory: each
 * lane calls it when it starts, outside the capture lock. A frame recorded while that listing runs can escape the count
 * until the next lane start. A file whose deletion fails is still on disk: it stays counted, is tried again with the next
 * frame, and a newer one goes in its place meanwhile (Codex final review, Part 1 leftover 11).
 */
internal object FixtureFiles {
    private var directory: File? = null
    private val kept = LinkedHashSet<File>()

    /** List [dir] once, delete all but the newest [keep] by the milliseconds in their names, and remember those. */
    fun prune(dir: File, keep: Int) {
        val listed = dir.list { _, name -> name.startsWith("ocr_") }.orEmpty()
            .map { it to (it.removePrefix("ocr_").substringBefore('.').toLongOrNull() ?: 0L) }
            .sortedBy { it.second }.map { File(dir, it.first) }
        val stuck = listed.dropLast(keep).filterNot(::delete)
        synchronized(this) {
            directory = dir
            kept.clear()
            kept.addAll(stuck + listed.takeLast(keep))
        }
    }

    /** [file] was just written: the oldest files over [keep] go. A directory no lane has listed is listed here once. */
    fun recorded(file: File, keep: Int) {
        val dir = requireNotNull(file.parentFile)
        if (synchronized(this) { directory != dir }) prune(dir, keep)
        synchronized(this) {
            kept.remove(file)
            kept.add(file)
            val oldestFirst = kept.iterator()
            while (kept.size > keep && oldestFirst.hasNext()) if (delete(oldestFirst.next())) oldestFirst.remove()
        }
    }

    /** Gone from disk, by this call or before it. */
    private fun delete(file: File) = runCatching { file.delete() || !file.exists() }.getOrDefault(false)
}
