/*
 * Film (Yousuf-eng-bot) — export diagnostics facts. GPLv3.
 * Film modeling powered by spektrafilm (Andrea Volpato).
 *
 * A tiny process-wide breadcrumb for the CURRENT/LAST export attempt, shown alongside the
 * failure message so a user screenshot alone carries the facts a fix needs (which stage it
 * reached, the render size, the memory tier and the budget state) — after four rounds of
 * fixing the export blind, the next report must come with evidence. Bounded, non-sensitive
 * numbers only; nothing leaves the device except what the user sends.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.SpektraEngine
import org.json.JSONObject

object ExportFacts {
    @Volatile
    var last: String = ""
        private set

    /** Wall-clock start of the running simulate (0 when not in one) for live elapsed. */
    @Volatile
    private var simulateStartMs: Long = 0L

    /** Live engine work rate (dispatch ticks/s), sampled by the export watchdog. */
    @Volatile
    private var renderRate: Double = 0.0

    @Volatile
    private var renderRateAtMs: Long = 0L

    /** Replace the breadcrumb wholesale (a new attempt starts). */
    fun reset(stage: String) {
        simulateStartMs = 0L
        renderRate = 0.0
        renderRateAtMs = 0L
        last = "stage=$stage"
    }

    /** Watchdog sample: the engine issued ~[ticksPerSec] dispatches/s at [nowMs]. */
    fun noteRenderRate(ticksPerSec: Double, nowMs: Long) {
        renderRate = ticksPerSec
        renderRateAtMs = nowMs
    }

    /** Update the stage marker in place, keeping the size/tier/budget facts. */
    fun stage(stage: String) {
        val rest = last.substringAfter(' ', "")
        last = ("stage=$stage " + rest).trim()
    }

    /** Record the decode/render geometry + memory context. Numbers only. */
    fun update(
        stage: String,
        decodeEdge: Int,
        renderW: Int,
        renderH: Int,
        budgetLimitMiB: Int,
        budgetUsedMiB: Int,
    ) {
        if (stage == "simulate") simulateStartMs = System.currentTimeMillis()
        last = "stage=$stage render=${renderW}x${renderH}px decodeEdge=$decodeEdge " +
            "budget=$budgetUsedMiB/$budgetLimitMiB MiB"
    }

    /**
     * The display line, refreshed live: while a simulate runs, the budget and elapsed
     * seconds are re-read each poll, so a screenshot taken WHILE the export hangs already
     * carries the diagnosis (pinned budget = leak/pressure, climbing = thrash; elapsed
     * against the render size = compute stall).
     */
    fun live(): String {
        val base = last
        if (!base.startsWith("stage=simulate") || simulateStartMs == 0L) return base
        val (limit, used) = budgetFacts()
        val elapsedS = (System.currentTimeMillis() - simulateStartMs) / 1000L
        val rate = if (System.currentTimeMillis() - renderRateAtMs <= 6_000L && renderRate > 0.0) {
            " work=+%.0f/s".format(renderRate)
        } else ""
        return base.substringBefore(" budget=") +
            " budget=$used/$limit MiB elapsed=${elapsedS}s$rate"
    }
}

/** (limit MiB, used MiB) from the engine's memory-budget snapshot; (0, 0) when unreadable. */
internal fun budgetFacts(): Pair<Int, Int> = runCatching {
    val json = JSONObject(SpektraEngine.memoryBudgetSnapshotJson())
    val limit = (json.getLong("limit_bytes") / 1_048_576L).toInt()
    val used = (json.getJSONObject("total").getLong("current_bytes") / 1_048_576L).toInt()
    limit to used
}.getOrDefault(0 to 0)

