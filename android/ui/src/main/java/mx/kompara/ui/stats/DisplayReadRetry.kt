package mx.kompara.ui.stats

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.retryWhen
import java.io.IOException

/**
 * For a screen that only shows settings (TD-V4-98): a read that fails with an [IOException] is read again after
 * [displayReadRetryMs], until one succeeds. Nothing is emitted meanwhile, so the screen keeps what it last showed (or
 * its loading state), never default settings. Cancellation and any other exception pass through; a flow that does not
 * fail is unchanged. Never for a read whose value is written, schedules work, decides consent or runs the reader: a late
 * value there can override what the driver did meanwhile (TD-V4-97). A write it only gates must re-check the stored
 * value itself (the costs screen's basis switch, TD-V4-110).
 */
internal fun <T> Flow<T>.retryDisplayReads(): Flow<T> = retryWhen { cause, attempt ->
    (cause is IOException).also { if (it) delay(displayReadRetryMs(attempt)) }
}

/** The wait before retry [attempt] (0 for the first): 1, 2, 4, 8 and 16 s, then 30 s each. */
internal fun displayReadRetryMs(attempt: Long): Long = minOf(1_000L shl attempt.coerceAtMost(5).toInt(), 30_000L)
