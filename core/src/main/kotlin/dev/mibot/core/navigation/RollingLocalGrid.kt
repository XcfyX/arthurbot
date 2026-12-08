package dev.mibot.core.navigation

import kotlin.math.floor

/** One bounded local odometry map; it never infers free space from a missing detection. */
enum class LocalCellState { FREE, BLOCKED, UNKNOWN }
enum class LocalGridLayer { STATIC, DYNAMIC }

data class LocalGridEvidence(
    val state: LocalCellState,
    val source: PassabilitySource,
    val observedAtMs: Long,
    val validUntilMs: Long,
    val confidence: Double,
) {
    init {
        require(state != LocalCellState.UNKNOWN) { "UNKNOWN is represented by missing/expired evidence" }
        require(observedAtMs >= 0 && validUntilMs >= observedAtMs)
        require(confidence.isFinite() && confidence in 0.0..1.0)
        require(state != LocalCellState.FREE || source in CLEARANCE_CAPABLE_SOURCES) {
            "FREE requires measured clearance, never a 2D box or absence of detection"
        }
    }
    fun fresh(nowMs: Long) = nowMs in observedAtMs..validUntilMs
}

data class LocalGridSample(
    val xCell: Int,
    val yCell: Int,
    val state: LocalCellState,
    val evidence: LocalGridEvidence?,
)

/**
 * 4 m default rolling local map in the ESP odometry frame (40x40 cells at 10 cm).
 * An ESP reboot, pose reset or re-localization must start a new [epoch].
 *
 * This is an evidence store, not a motor controller. Consumers must still check
 * footprint clearance, pose age and the runtime motion safety contract.
 */
class RollingLocalGrid(
    val widthCells: Int = 40,
    val heightCells: Int = 40,
    val cellSizeM: Double = 0.10,
) {
    init {
        require(widthCells in 2..128 && heightCells in 2..128)
        require(cellSizeM.isFinite() && cellSizeM in 0.02..1.0)
    }

    private data class Cell(val x: Int, val y: Int)
    private val staticCells = HashMap<Cell, LocalGridEvidence>()
    private val dynamicCells = HashMap<Cell, LocalGridEvidence>()
    private var center = Cell(0, 0)
    var epoch: String? = null
        private set

    private fun cell(xM: Double, yM: Double): Cell? {
        if (!xM.isFinite() || !yM.isFinite() ||
            xM !in -100_000.0..100_000.0 || yM !in -100_000.0..100_000.0) return null
        return Cell(floor(xM / cellSizeM).toInt(), floor(yM / cellSizeM).toInt())
    }

    private fun inWindow(c: Cell): Boolean =
        c.x >= center.x - widthCells / 2 && c.x < center.x + (widthCells + 1) / 2 &&
        c.y >= center.y - heightCells / 2 && c.y < center.y + (heightCells + 1) / 2

    /** Geometry-only bounds check; doesn't infer whether a cell is FREE. */
    @Synchronized fun insideWindow(xM: Double, yM: Double): Boolean =
        cell(xM, yM)?.let(::inWindow) == true

    /** Returns false when pose is invalid; an epoch change discards all old cells. */
    @Synchronized fun updatePose(xM: Double, yM: Double, frameEpoch: String): Boolean {
        if (frameEpoch.isBlank()) return false
        val point = cell(xM, yM) ?: return false
        if (epoch != frameEpoch) {
            staticCells.clear()
            dynamicCells.clear()
            epoch = frameEpoch
        }
        center = point
        staticCells.keys.removeAll { !inWindow(it) }
        dynamicCells.keys.removeAll { !inWindow(it) }
        return true
    }

    /**
     * Only explicit observations are stored. DYNAMIC accepts obstructions only;
     * a disappearance cannot by itself provide measured FREE evidence.
     */
    @Synchronized fun observe(
        xM: Double, yM: Double, frameEpoch: String,
        layer: LocalGridLayer, evidence: LocalGridEvidence,
    ): Boolean {
        if (epoch == null || epoch != frameEpoch) return false
        if (layer == LocalGridLayer.DYNAMIC && evidence.state != LocalCellState.BLOCKED) return false
        val location = cell(xM, yM) ?: return false
        if (!inWindow(location)) return false
        val target = if (layer == LocalGridLayer.STATIC) staticCells else dynamicCells
        val older = target[location]
        if (older != null && older.observedAtMs > evidence.observedAtMs) return false
        target[location] = evidence
        return true
    }

    /** Expired dynamic blockers suppress older FREE claims until re-observed. */
    @Synchronized fun sample(xM: Double, yM: Double, nowMs: Long, frameEpoch: String): LocalGridSample {
        val location = cell(xM, yM) ?: return LocalGridSample(0, 0, LocalCellState.UNKNOWN, null)
        return sampleCell(location, nowMs, frameEpoch)
    }

    private fun sampleCell(location: Cell, nowMs: Long, frameEpoch: String): LocalGridSample {
        fun unknown() = LocalGridSample(location.x, location.y, LocalCellState.UNKNOWN, null)
        if (nowMs < 0 || epoch != frameEpoch || !inWindow(location)) return unknown()
        val moving = dynamicCells[location]
        val fixed = staticCells[location]
        if (moving != null && moving.fresh(nowMs))
            return LocalGridSample(location.x, location.y, LocalCellState.BLOCKED, moving)
        if (fixed != null && fixed.fresh(nowMs) &&
            (moving == null || fixed.state == LocalCellState.BLOCKED || fixed.observedAtMs > moving.observedAtMs))
            return LocalGridSample(location.x, location.y, fixed.state, fixed)
        return unknown()
    }

    /** Sparse read-only preview, with UNKNOWN as the default for unobserved cells. */
    @Synchronized fun snapshot(nowMs: Long, frameEpoch: String): List<LocalGridSample> {
        if (epoch != frameEpoch || nowMs < 0) return emptyList()
        return (staticCells.keys + dynamicCells.keys).distinct().filter(::inWindow).map { key ->
            sampleCell(key, nowMs, frameEpoch)
        }
    }
}
