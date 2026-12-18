package mx.kompara.capture

import android.content.Context
import android.content.pm.ApplicationInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.Json
import mx.kompara.data.service.DebugRecordings
import mx.kompara.parsers.snapshot.ParserSnapshot
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Records real offer-card snapshots for fixture capture. No-op unless explicitly enabled. */
interface SnapshotRecorder {
    fun record(snapshot: ParserSnapshot, outcome: String)
}

/** Default for tests and any non-recording context. */
object NoOpSnapshotRecorder : SnapshotRecorder {
    override fun record(snapshot: ParserSnapshot, outcome: String) = Unit
}

/**
 * Debug-only fixture recorder. Writes PII-scrubbed [ParserSnapshot]s of real offer cards to the
 * app's external files dir so they can be pulled with `adb pull` and turned into parser fixtures —
 * the reliable way to capture live cards, since `uiautomator dump` fails on the animated countdown
 * ring and our event-driven reader does not.
 *
 * No-op in release builds (gated on the debuggable flag, so no BuildConfig dependency). Records only
 * snapshots that look like an offer card (contain a currency token plus a distance/time unit) so a
 * busy host home screen doesn't flood storage. The input is already scrubbed by
 * [OfferEventPipeline], so names/plates/addresses are masked while the numeric offer data we tune
 * the spec against survives.
 *
 * Pull with: `adb pull /sdcard/Android/data/mx.kompara.app/files/fixtures ~/kompara-fixtures/`
 */
@Singleton
class FileSnapshotRecorder @Inject constructor(
    @ApplicationContext private val context: Context,
) : SnapshotRecorder {
    private val enabled: Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private val json = Json { prettyPrint = true }

    /** The snapshot directory [kept] was listed from; null until the first write of the process. */
    private var directory: File? = null
    /** The snapshot files counted against [MAX_SNAPSHOT_FILES], oldest first. */
    private val kept = LinkedHashSet<File>()

    override fun record(snapshot: ParserSnapshot, outcome: String) {
        if (!enabled || !looksLikeOffer(snapshot)) return
        runCatching {
            val dir = File(context.getExternalFilesDir(null), DebugRecordings.SNAPSHOTS).apply { mkdirs() }
            val safePkg = snapshot.packageName.replace('.', '_')
            val file = File(dir, "${safePkg}_${snapshot.timestampMs}_$outcome.json")
            file.writeText(json.encodeToString(ParserSnapshot.serializer(), snapshot))
            recorded(file)
        }
    }

    /**
     * TD-V4-25: keep the newest [MAX_SNAPSHOT_FILES], by the rule the OCR recorder keeps its frames with
     * (`mx.kompara.ocr.FixtureFiles`): the directory is listed once, at the process's first write, oldest first by the
     * milliseconds in the names, and each write then deletes the oldest files over the cap. A file whose deletion fails
     * stays counted and is tried again with the next write; a newer one goes in its place meanwhile. Codex review: a
     * listing that fails is tried again with the next write, and a write tries at most [MAX_DELETIONS_PER_WRITE]
     * deletions, so a large excess left by an earlier process drains over several writes instead of stalling the first.
     */
    @Synchronized
    private fun recorded(file: File) {
        val dir = requireNotNull(file.parentFile)
        if (directory != dir) {
            val names = dir.list() ?: return
            directory = dir
            kept.clear()
            names.mapNotNull { name -> recordedAt(name)?.let { File(dir, name) to it } }
                .sortedBy { it.second }.mapTo(kept) { it.first }
        }
        kept.remove(file)
        kept.add(file)
        val oldestFirst = kept.iterator()
        var tries = 0
        while (kept.size > MAX_SNAPSHOT_FILES && tries++ < MAX_DELETIONS_PER_WRITE && oldestFirst.hasNext()) {
            if (delete(oldestFirst.next())) oldestFirst.remove()
        }
    }

    /** The milliseconds in a `<package>_<ms>_<outcome>.json` name; null for any other name. */
    private fun recordedAt(name: String): Long? = name.takeIf { it.endsWith(".json") }?.removeSuffix(".json")
        ?.split('_')?.firstOrNull { part -> part.isNotEmpty() && part.all(Char::isDigit) }?.toLongOrNull()

    /** Gone from disk, by this call or before it. */
    private fun delete(file: File) = runCatching { file.delete() || !file.exists() }.getOrDefault(false)

    private fun looksLikeOffer(snapshot: ParserSnapshot): Boolean {
        val text = snapshot.nodes.asSequence().mapNotNull { it.text }.joinToString(" ")
        return text.contains("$") &&
            (text.contains("km", ignoreCase = true) || text.contains("min", ignoreCase = true))
    }

    companion object {
        /** As many node snapshots as the OCR recorder keeps frames (`OfferFramePipeline.MAX_FIXTURE_FILES`). */
        const val MAX_SNAPSHOT_FILES = 1_500

        /** The most deletions one write tries; steady state needs one. */
        const val MAX_DELETIONS_PER_WRITE = 10
    }
}
