/*
 * Spektrafilm for Android. GPLv3.
 * Film modeling powered by spektrafilm (GPLv3).
 */
package com.spectrafilm.app

import android.app.ActivityManager
import android.content.Context
import com.spectrafilm.engine.MemoryBudgetStage
import com.spectrafilm.engine.SpektraEngine
import java.util.concurrent.atomic.AtomicLong

internal enum class DeviceMemoryTier(val budgetBytes: Long) {
    /**
     * 4 GB phones (budget raised 512 → 768 MiB after the F23 field report demanded a
     * real 4 GB path: with Size-targeted half-size RAW decodes, tier-capped whole-frame
     * renders and banded renders above them, the FULL-resolution pipeline now fits —
     * the full 64-bit decode tier (~336 MiB) plus a banded render and the SimResult
     * stay inside this ceiling).
     */
    COMPACT(768L * MIB),

    /**
     * 4–6 GB phones. Raised from 768 MiB after the F23 field report: with whole-frame
     * renders now tier-capped (see [tierWholeFramePixelLimit]) and Size-targeted renders
     * downsampled before the engine (EditorExportAction), the remaining fixed costs are
     * the full-size RAW decode and the SimResult — 768 MiB denied them all.
     */
    STANDARD(1_024L * MIB),
    LARGE(1_024L * MIB),
    XLARGE(1_536L * MIB),

    /**
     * 12 GB and larger phones (#264: a 12 GB Snapdragon 8 Elite still failed export with
     * "native allocation failed"). A 12.5 MP full-res export was measured peaking at 1521 of
     * the 1536 MiB XLARGE ceiling on SM-S948W (#269), so XLARGE leaves no headroom at all for
     * heavier looks. 2 GiB is still under a fifth of physical RAM at this tier.
     */
    XXLARGE(2_048L * MIB),
}

/**
 * Largest frame a tier renders WHOLE (banded above) — see
 * [SpektraEngine.setWholeFramePixelLimit]. A whole-frame render was measured at roughly
 * 120 MiB per megapixel (#269: 12.5 MP peaked 1521 of 1536 MiB), so the previous flat
 * 32 MP limit let a 16 MP frame on a STANDARD (768 MiB) device demand ~1.9 GiB — the
 * memory-pressure thrash users read as an export stuck at 11%. Each limit keeps that
 * peak well inside its tier's budget; larger frames render in bands (same output,
 * near-exact banded effects, smaller per-pass memory), trading minutes of time for
 * actually finishing. No quality tier change: previews and 100% crops are far below
 * every limit.
 */
internal fun tierWholeFramePixelLimit(tier: DeviceMemoryTier): Long = when (tier) {
    DeviceMemoryTier.COMPACT -> 3L * MIB
    DeviceMemoryTier.STANDARD -> 5L * MIB
    DeviceMemoryTier.LARGE -> 8L * MIB
    DeviceMemoryTier.XLARGE -> 12L * MIB
    DeviceMemoryTier.XXLARGE -> 16L * MIB
}

internal data class DeviceMemoryPolicy(
    val tier: DeviceMemoryTier,
    val physicalBytes: Long,
)

/**
 * Select a conservative process-wide working-set ceiling from physical RAM.
 *
 * This deliberately does not use Android's `largeMemoryClass`: that is an ART heap allowance, not
 * evidence that native, GPU, writer, Bitmap, and JVM allocations can all grow independently. The
 * shared native coordinator is the single admission authority for those domains.
 */
internal fun deviceMemoryPolicy(physicalBytes: Long): DeviceMemoryPolicy {
    val tier = when {
        physicalBytes <= 0L -> DeviceMemoryTier.COMPACT
        physicalBytes <= 4L * GIB -> DeviceMemoryTier.COMPACT
        physicalBytes <= 6L * GIB -> DeviceMemoryTier.STANDARD
        physicalBytes <= 8L * GIB -> DeviceMemoryTier.LARGE
        // "12 GB" phones report ~11.2 GiB of totalMem and "10 GB" ones ~9.3 GiB, so the
        // boundary sits between them.
        physicalBytes <= 10L * GIB -> DeviceMemoryTier.XLARGE
        else -> DeviceMemoryTier.XXLARGE
    }
    return DeviceMemoryPolicy(tier, physicalBytes.coerceAtLeast(0L))
}

internal interface MemoryBudgetBridge {
    fun configure(limitBytes: Long)
    fun reserve(bytes: Long, stage: MemoryBudgetStage): Long
    fun release(token: Long): Boolean
    fun snapshotJson(): String
}

private object NativeMemoryBudgetBridge : MemoryBudgetBridge {
    override fun configure(limitBytes: Long) = SpektraEngine.configureMemoryBudget(limitBytes)
    override fun reserve(bytes: Long, stage: MemoryBudgetStage): Long =
        SpektraEngine.reserveJvmMemory(bytes, stage)

    override fun release(token: Long): Boolean = SpektraEngine.releaseJvmMemory(token)
    override fun snapshotJson(): String = SpektraEngine.memoryBudgetSnapshotJson()
}

internal class MemoryBudgetDeniedException(
    val requestedBytes: Long,
    val stage: MemoryBudgetStage,
) : OutOfMemoryError("memory budget denied $requestedBytes bytes at ${stage.name}")

/** Exact-once owner for bytes allocated outside the native coordinator (Bitmap/ART/GPU wrappers). */
internal class JvmMemoryReservation private constructor(
    token: Long,
    val bytes: Long,
    val stage: MemoryBudgetStage,
    private val bridge: MemoryBudgetBridge,
) : AutoCloseable {
    private val liveToken = AtomicLong(token)

    override fun close() {
        val token = liveToken.getAndSet(0L)
        if (token != 0L) check(bridge.release(token)) { "memory reservation token was not live" }
    }

    internal companion object {
        fun acquire(
            bytes: Long,
            stage: MemoryBudgetStage,
            bridge: MemoryBudgetBridge = NativeMemoryBudgetBridge,
            construct: (
                token: Long,
                bytes: Long,
                stage: MemoryBudgetStage,
                bridge: MemoryBudgetBridge,
            ) -> JvmMemoryReservation = ::JvmMemoryReservation,
        ): JvmMemoryReservation {
            require(bytes > 0L) { "memory reservation must be positive" }
            val token = bridge.reserve(bytes, stage)
            if (token == 0L) throw MemoryBudgetDeniedException(bytes, stage)
            return try {
                construct(token, bytes, stage, bridge)
            } catch (failure: Throwable) {
                try {
                    if (!bridge.release(token)) {
                        failure.addSuppressed(
                            IllegalStateException("admitted memory reservation token was not live"),
                        )
                    }
                } catch (releaseFailure: Throwable) {
                    failure.addSuppressed(releaseFailure)
                }
                throw failure
            }
        }
    }
}

/** Configures the process authority exactly once, before the shared engine is constructed. */
internal object AppMemoryBudget {
    @Volatile private var configuredPolicy: DeviceMemoryPolicy? = null

    fun configure(context: Context): DeviceMemoryPolicy {
        configuredPolicy?.let { return it }
        return synchronized(this) {
            configuredPolicy ?: run {
                val manager = context.applicationContext
                    .getSystemService(ActivityManager::class.java)
                val info = ActivityManager.MemoryInfo()
                manager?.getMemoryInfo(info)
                val policy = deviceMemoryPolicy(info.totalMem)
                NativeMemoryBudgetBridge.configure(policy.tier.budgetBytes)
                Diag.i(
                    "memory budget tier=${policy.tier.name.lowercase()} " +
                        "limit=${policy.tier.budgetBytes} physical=${policy.physicalBytes} " +
                        "snapshot=${NativeMemoryBudgetBridge.snapshotJson()}",
                )
                configuredPolicy = policy
                initDefaultExportSize(policy)
                policy
            }
        }
    }
}

private const val MIB = 1_048_576L
private const val GIB = 1_073_741_824L
