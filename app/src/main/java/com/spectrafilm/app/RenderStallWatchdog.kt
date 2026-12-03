/*
 * Film (Yousuf-eng-bot) — export render stall watchdog. GPLv3.
 * Film modeling powered by spektrafilm (Andrea Volpato).
 *
 * v1.2.7 rework (evidence-driven): the F23 field data + host benchmarks showed the
 * simulate stage LEGITIMATELY runs 25-90+ s on mid-range phones (float64 spectral
 * pipeline + diffusion FFT at export sizes) — the previous fixed-time windows killed
 * healthy-but-slow renders at 90 s / 4 min, which the user read as "stuck at 11%".
 *
 * The engine now exposes a render-liveness tick (spk_render_progress_tick: one bump
 * per parallel dispatch, output-invariant), so the watchdog asks the ONLY question
 * that matters: is the render still issuing work?
 *
 * Contract:
 *  - render finishes -> return it (the happy path, however long it takes);
 *  - tick keeps advancing -> never cancelled; a hard cap (rare, runaway render)
 *    still fails with actionable guidance instead of hanging forever;
 *  - tick frozen for the stall window -> request the cooperative native stop, wait
 *    one grace window: a render that honours the stop surfaces its own cancellation;
 *    one that ignores it raises ExportRenderStalledException and the process refuses
 *    further engine renders until restart;
 *  - the calling coroutine is cancelled (user cancel) -> the token is cancelled and
 *    the CancellationException propagates, exactly as before.
 *
 * Generic over the result type so a JVM unit test can drive it with fakes.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.RenderCancellation
import com.spectrafilm.engine.SpektraEngine
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Raised when a render ignored the cooperative stop for the whole grace window. */
internal class ExportRenderStalledException(message: String) : RuntimeException(message)

/** No dispatch tick for this long = wedged native call; request the native stop. */
internal const val EXPORT_RENDER_STALL_NOPROGRESS_MS = 45_000L

/** Grace for a render to honour the cooperative stop once it is requested. */
internal const val EXPORT_RENDER_GRACE_MS = 30_000L

/** Absolute last resort so even a pathologically slow-but-ticking render ends. */
internal const val EXPORT_RENDER_HARD_CAP_MS = 12 * 60_000L

/**
 * True once an export render stalled past the watchdog AND ignored the cooperative stop
 * for the whole grace window. Such a render may still hold native state indefinitely, so
 * further engine renders this process lifetime are refused up front (fast, honest error)
 * instead of burning the stall window again — restarting the app resets the engine.
 */
@Volatile
internal var exportRenderStalled = false
    private set

/** Refuse engine renders once a render has stalled irrecoverably in this process. */
internal fun requireExportRenderNotStalled() {
    if (exportRenderStalled) {
        throw ExportRenderStalledException(
            "an earlier export render stalled and did not respond to cancellation",
        )
    }
}

/**
 * Runs [start] under the liveness watchdog. [progressTick] defaults to the engine's
 * dispatch counter; a JVM test injects its own. The other windows are parameters for
 * the same reason.
 */
internal suspend fun <T> withRenderStallWatchdog(
    onLateResult: (T) -> Unit = {},
    progressTick: () -> Long = { SpektraEngine.renderProgressTick() },
    noProgressMs: Long = EXPORT_RENDER_STALL_NOPROGRESS_MS,
    graceMs: Long = EXPORT_RENDER_GRACE_MS,
    hardCapMs: Long = EXPORT_RENDER_HARD_CAP_MS,
    pollEveryMs: Long = 2_000L,
    start: (RenderCancellation) -> T,
): T {
    val token = RenderCancellation()
    // Own scope: the render runs on a worker while this coroutine holds the watchdog.
    // SupervisorJob so a render failure never cancels the caller's other work.
    val runtime = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val consumed = AtomicBoolean(false)
    val deferred = runtime.async { start(token) }
    // Janitor: a result that lands after the watchdog gave up (or after the caller was
    // cancelled) must still be released — these hold hundreds of MB of native memory.
    runtime.launch {
        val late = runCatching { deferred.await() }.getOrNull()
        if (late != null && !consumed.get()) onLateResult(late)
    }

    suspend fun settle(): T? {
        if (!deferred.isCompleted) return null
        consumed.set(true)
        runtime.cancel()
        // The render may have completed OR failed; both settle the watchdog, and a
        // failure must propagate exactly as the previous inline await did.
        return deferred.await()
    }

    try {
        var lastTick = runCatching { progressTick() }.getOrDefault(0L)
        var lastProgressAt = System.currentTimeMillis()
        val startedAt = lastProgressAt
        while (true) {
            settle()?.let { return it }
            delay(pollEveryMs)
            settle()?.let { return it }
            val now = System.currentTimeMillis()
            val tick = runCatching { progressTick() }.getOrDefault(lastTick)
            if (tick != lastTick) {
                val dtMs = now - lastProgressAt
                if (dtMs > 0) {
                    ExportFacts.noteRenderRate(
                        (tick - lastTick) * 1000.0 / dtMs,
                        now,
                    )
                }
                lastTick = tick
                lastProgressAt = now
            } else if (now - lastProgressAt > noProgressMs) {
                Diag.w(
                    "export render issued no new dispatches for ${now - lastProgressAt}ms " +
                        "(elapsed ${now - startedAt}ms); requesting native stop",
                )
                token.cancel()
                // await() failing here = the render HONOURED the stop; its own
                // cancellation error must propagate (never marked sticky) — exactly
                // what withTimeoutOrNull does when the block throws.
                val stopped = withTimeoutOrNull(graceMs) { deferred.await() }
                consumed.set(true)
                runtime.cancel()
                if (stopped != null) return stopped
                throw ExportRenderStalledException(
                    "render froze for ${(now - lastProgressAt)}ms without progress " +
                        "and ignored the stop request",
                ).also { exportRenderStalled = true }
            }
            if (now - startedAt > hardCapMs) {
                Diag.w("export render exceeded the ${hardCapMs}ms hard cap; requesting native stop")
                token.cancel()
                val stopped = withTimeoutOrNull(graceMs) { deferred.await() }
                consumed.set(true)
                runtime.cancel()
                if (stopped != null) return stopped
                throw ExportRenderStalledException(
                    "render ran past the ${(hardCapMs / 1000)}s hard cap and ignored the stop request",
                ).also { exportRenderStalled = true }
            }
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        // The user (or the runtime) cancelled the export: relay the stop to the native
        // render and propagate, exactly like the previous inline call did.
        token.cancel()
        // Give the janitor a fair chance to release a late result: it runs on `runtime`,
        // which stays alive until the deferred settles.
        throw cancelled
    }
}
