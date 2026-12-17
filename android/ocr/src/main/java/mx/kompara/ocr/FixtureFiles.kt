package mx.kompara.ocr

import java.io.File

/**
 * TEMP DIAG (debug builds only): the debug recorder's newest frame files, oldest first, for the whole process, so both
 * lanes' pipelines keep the cap with one delete per recorded frame (TD-V4-34). Only [prune] lists the directory: each
 * lane calls it when it starts, outside the capture lock. A frame recorded while that listing runs can escape the count
 * until the next lane start.
 */
internal object FixtureFiles {
    private var directory: File? = null
    private val kept = LinkedHashSet<File>()

    /** List [dir] once, delete all but the newest [keep] by the milliseconds in their names, and remember those. */
    fun prune(dir: File, keep: Int) {
        val listed = dir.list { _, name -> name.startsWith("ocr_") }.orEmpty()
            .map { it to (it.removePrefix("ocr_").substringBefore('.').toLongOrNull() ?: 0L) }
            .sortedBy { it.second }.map { File(dir, it.first) }
        listed.dropLast(keep).forEach { runCatching { it.delete() } }
        synchronized(this) {
            directory = dir
            kept.clear()
            kept.addAll(listed.takeLast(keep))
        }
    }

    /** [file] was just written: the oldest files over [keep] go. A directory no lane has listed is listed here once. */
    fun recorded(file: File, keep: Int) {
        val dir = requireNotNull(file.parentFile)
        if (synchronized(this) { directory != dir }) prune(dir, keep)
        synchronized(this) {
            kept.remove(file)
            kept.add(file)
            while (kept.size > keep) kept.first().let { oldest -> kept.remove(oldest); runCatching { oldest.delete() } }
        }
    }
}
