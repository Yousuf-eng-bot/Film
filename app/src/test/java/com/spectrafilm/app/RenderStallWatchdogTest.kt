/*
 * Film (Yousuf-eng-bot) — export watchdog liveness contract tests. GPLv3.
 * Film modeling powered by spektrafilm (Andrea Volpato).
 *
 * The v1.2.7 watchdog decides on the ENGINE PROGRESS TICK, not on a fixed time
 * window: a slow-but-advancing render must NEVER be cancelled, a frozen render
 * must fail fast with the sticky stalled flag, and a render that honours the
 * cooperative stop must surface its own cancellation instead. These tests drive
 * withRenderStallWatchdog with fake tick suppliers and tiny windows.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.RenderCancellation
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderStallWatchdogTest {

    private class RenderError(message: String) : RuntimeException(message)

    @Test
    fun `fast render returns its result`() = runBlocking {
        val result = withRenderStallWatchdog(
            progressTick = { 0L },
            noProgressMs = 100L,
            pollEveryMs = 20L,
        ) { "done" }
        assertEquals("done", result)
    }

    @Test
    fun `slow but advancing render is never cancelled`() = runBlocking {
        val token = arrayOf<RenderCancellation?>(null)
        val tick = AtomicLong(0)
        val result = withRenderStallWatchdog(
            progressTick = { tick.incrementAndGet() },
            noProgressMs = 150L,
            pollEveryMs = 20L,
        ) { cancellation ->
            token[0] = cancellation
            // Each poll sees a fresh tick; finish well past the stall window.
            repeat(8) {
                Thread.sleep(60)
                if (cancellation.isCancellationRequested) throw RenderError("stopped")
            }
            "slow-done"
        }
        assertEquals("slow-done", result)
        assertTrue("a healthy render must never be cancelled", !token[0]!!.isCancellationRequested)
    }

    @Test
    fun `render that honours the stop surfaces its own cancellation`() = runBlocking {
        val result = runCatching {
            withRenderStallWatchdog(
                progressTick = { 7L }, // frozen from the very first sample
                noProgressMs = 100L,
                graceMs = 300L,
                pollEveryMs = 20L,
            ) { cancellation ->
                repeat(20) {
                    Thread.sleep(30)
                    if (cancellation.isCancellationRequested) throw RenderError("honoured stop")
                }
                "unreachable"
            }
        }
        assertTrue(
            "the render's own failure must propagate",
            result.exceptionOrNull()?.message == "honoured stop",
        )
    }

    @Test
    fun `render that ignores the stop raises the stalled failure`() = runBlocking {
        val result = runCatching {
            withRenderStallWatchdog(
                progressTick = { 42L }, // frozen forever
                noProgressMs = 100L,
                graceMs = 200L,
                pollEveryMs = 20L,
            ) { _ ->
                Thread.sleep(700)
                "unreachable"
            }
        }
        assertTrue(
            "expected ExportRenderStalledException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is ExportRenderStalledException,
        )
    }
}
