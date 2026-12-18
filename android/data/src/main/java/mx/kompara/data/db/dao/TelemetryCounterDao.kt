package mx.kompara.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import mx.kompara.data.db.entity.TelemetryCounterEntity
import java.util.UUID

/** Each total in [rows] whose bucket has no batch in [rows] moves to a new batch (TD-V4-23); the batches made. */
private suspend fun TelemetryCounterDao.batch(rows: List<TelemetryCounterEntity>): List<TelemetryCounterEntity> {
    val waiting = rows.filter { it.variant.startsWith(TelemetryCounterEntity.BATCH) }.map { it.bucket() }.toSet()
    return rows.filter { it.variant == TelemetryCounterEntity.TOTAL && it.bucket() !in waiting }.map { row ->
        row.copy(variant = TelemetryCounterEntity.BATCH + UUID.randomUUID()).also { batch ->
            increment(batch.hostPackage, batch.hostVersionCode, batch.specVersion, batch.variant, batch.dayUtc,
                batch.attempts, batch.successes, batch.failures)
            deleteAcked(listOf(row))
        }
    }
}

/**
 * DAO for [TelemetryCounterEntity]. The hot path is [increment]: an
 * upsert-by-increment keyed on the composite PK so the collector can fold many
 * parse outcomes into a handful of rows without read-modify-write races.
 */
@Dao
interface TelemetryCounterDao {

    /**
     * Atomically add the given deltas to the counter for
     * `(hostPackage, hostVersionCode, specVersion, variant, dayUtc)`, inserting
     * a fresh row when none exists. Runs in a transaction so the insert + update
     * pair is consistent under concurrent collectors.
     */
    @Transaction
    suspend fun increment(
        hostPackage: String,
        hostVersionCode: Long,
        specVersion: Int,
        variant: String,
        dayUtc: String,
        attempts: Long = 0,
        successes: Long = 0,
        failures: Long = 0,
    ) {
        // Ensure the row exists (no-op on conflict), then add the deltas.
        insertIgnore(
            TelemetryCounterEntity(
                hostPackage = hostPackage,
                hostVersionCode = hostVersionCode,
                specVersion = specVersion,
                variant = variant,
                dayUtc = dayUtc,
            ),
        )
        addDeltas(
            hostPackage = hostPackage,
            hostVersionCode = hostVersionCode,
            specVersion = specVersion,
            variant = variant,
            dayUtc = dayUtc,
            attempts = attempts,
            successes = successes,
            failures = failures,
        )
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(row: TelemetryCounterEntity)

    @Query(
        """
        UPDATE telemetry_counters
        SET attempts = attempts + :attempts,
            successes = successes + :successes,
            failures = failures + :failures
        WHERE hostPackage = :hostPackage
          AND hostVersionCode = :hostVersionCode
          AND specVersion = :specVersion
          AND variant = :variant
          AND dayUtc = :dayUtc
        """,
    )
    suspend fun addDeltas(
        hostPackage: String,
        hostVersionCode: Long,
        specVersion: Int,
        variant: String,
        dayUtc: String,
        attempts: Long,
        successes: Long,
        failures: Long,
    )

    /** All accumulated counters, oldest day first — the uploader batches these. */
    @Query("SELECT * FROM telemetry_counters ORDER BY dayUtc ASC")
    suspend fun all(): List<TelemetryCounterEntity>

    /** Total number of queued counter rows (used to decide whether to flush). */
    @Query("SELECT COUNT(*) FROM telemetry_counters")
    suspend fun count(): Int

    /**
     * Take an acknowledged upload's counts off its row (B-13). Counts that arrived during the upload stay, to be sent
     * once on the next run. Never below zero: "Borrar datos del teléfono" can empty the table during an upload.
     */
    @Query(
        """
        UPDATE telemetry_counters
        SET attempts = MAX(attempts - :attempts, 0),
            successes = MAX(successes - :successes, 0),
            failures = MAX(failures - :failures, 0)
        WHERE hostPackage = :hostPackage
          AND hostVersionCode = :hostVersionCode
          AND specVersion = :specVersion
          AND variant = :variant
          AND dayUtc = :dayUtc
        """,
    )
    suspend fun subtractAcked(
        hostPackage: String,
        hostVersionCode: Long,
        specVersion: Int,
        variant: String,
        dayUtc: String,
        attempts: Long,
        successes: Long,
        failures: Long,
    )

    /** Delete a counter with nothing left to send. */
    @Query(
        """
        DELETE FROM telemetry_counters
        WHERE hostPackage = :hostPackage
          AND hostVersionCode = :hostVersionCode
          AND specVersion = :specVersion
          AND variant = :variant
          AND dayUtc = :dayUtc
          AND attempts = 0
          AND successes = 0
          AND failures = 0
        """,
    )
    suspend fun deleteIfEmpty(
        hostPackage: String,
        hostVersionCode: Long,
        specVersion: Int,
        variant: String,
        dayUtc: String,
    )

    /**
     * TD-V4-23: every [TelemetryCounterEntity.TOTAL] bucket with no upload waiting gets one. Its counts move, in this
     * transaction, to a row whose variant is [TelemetryCounterEntity.BATCH] and a new UUID: that row is the upload,
     * sent under that id with exactly those counts until it is acknowledged ([deleteAcked]), across retries and
     * restarts. Counts recorded meanwhile build up on the total row for a later batch. Returns every row.
     */
    @Transaction
    suspend fun prepareBatches(): List<TelemetryCounterEntity> {
        batch(all())
        return all()
    }

    /**
     * Codex review of TD-V4-23: [prepareBatches] for one [bucket] only, the follow-up of its acknowledged batch, so a
     * count recorded meanwhile in another bucket stays on that bucket's total. The batch made, or null when [bucket] has
     * no total or still has a batch waiting.
     */
    @Transaction
    suspend fun prepareBatch(bucket: TelemetryCounterEntity): TelemetryCounterEntity? =
        batch(all().filter { it.bucket() == bucket }).singleOrNull()

    /** On ack, each row loses exactly the counts it was sent with, and goes once nothing is left. */
    @Transaction
    suspend fun deleteAcked(rows: List<TelemetryCounterEntity>) {
        for (row in rows) {
            subtractAcked(
                hostPackage = row.hostPackage,
                hostVersionCode = row.hostVersionCode,
                specVersion = row.specVersion,
                variant = row.variant,
                dayUtc = row.dayUtc,
                attempts = row.attempts,
                successes = row.successes,
                failures = row.failures,
            )
            deleteIfEmpty(row.hostPackage, row.hostVersionCode, row.specVersion, row.variant, row.dayUtc)
        }
    }
}
