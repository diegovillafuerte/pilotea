package mx.kompara.data.settings

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.retryWhen
import java.io.IOException

/**
 * For a settings reader that runs with no screen to show an error (the reader's readiness monitor, the watchdog): a
 * read that fails with an [IOException] (the file cannot be read, or is corrupt) is tried again after
 * [readRetryDelayMs], until one succeeds. Nothing is emitted meanwhile, so the reader keeps its "not read yet" state;
 * a failed read is never an answer. Cancellation and any other exception pass through. A flow that does not fail is
 * unchanged: no extra read, no wait, no extra value.
 */
fun <T> Flow<T>.retryReadFailures(): Flow<T> = retryWhen { cause, attempt ->
    (cause is IOException).also { if (it) delay(readRetryDelayMs(attempt)) }
}

/** The wait before retry [attempt] (0 for the first): 1, 2, 4, 8 and 16 s, then 30 s each. */
fun readRetryDelayMs(attempt: Long): Long = minOf(1_000L shl attempt.coerceAtMost(5).toInt(), 30_000L)
