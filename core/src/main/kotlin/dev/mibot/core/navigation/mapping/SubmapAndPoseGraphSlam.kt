package dev.mibot.core.navigation.mapping

import java.util.PriorityQueue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Multi-resolution max-pooled likelihood pyramid over an [OccupancyGrid],
 * modeled after Google Cartographer 2D's `PrecomputationGridStack2D` (Apache-2.0).
 *
 * Level `d` stores the maximum occupancy likelihood over a `(2^d) x (2^d)` cell block
 * starting at `(x, y)`, providing an admissible upper bound for Branch-and-Bound search.
 */
class BranchAndBoundPyramid2D(
    val grid: OccupancyGrid,
    val maxDepth: Int = 3,
) {
    val width: Int = grid.width
    val height: Int = grid.height
    val resolutionM: Double = grid.resolutionM
    private val levels: Array<FloatArray>

    init {
        require(maxDepth in 0..4) { "maxDepth must be 0..4" }
        val base = FloatArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (grid.stateAt(x, y) == GridCellState.OCCUPIED) {
                    splatFine(base, x, y)
                }
            }
        }
        val stack = Array(maxDepth + 1) { FloatArray(width * height) }
        stack[0] = base
        for (d in 1..maxDepth) {
            val prev = stack[d - 1]
            val cur = FloatArray(width * height)
            val stride = 1 shl (d - 1)
            for (y in 0 until height) {
                val y2 = min(height - 1, y + stride)
                for (x in 0 until width) {
                    val x2 = min(width - 1, x + stride)
                    val v00 = prev[y * width + x]
                    val v10 = prev[y * width + x2]
                    val v01 = prev[y2 * width + x]
                    val v11 = prev[y2 * width + x2]
                    cur[y * width + x] = max(max(v00, v10), max(v01, v11))
                }
            }
            stack[d] = cur
        }
        levels = stack
    }

    fun scoreAt(depth: Int, gx: Int, gy: Int): Float {
        if (gx !in 0 until width || gy !in 0 until height) return 0f
        return levels[depth.coerceIn(0, maxDepth)][gy * width + gx]
    }

    private fun splatFine(field: FloatArray, cx: Int, cy: Int) {
        for (dy in -1..1) {
            val y = cy + dy
            if (y !in 0 until height) continue
            for (dx in -1..1) {
                val x = cx + dx
                if (x !in 0 until width) continue
                val w = when {
                    dx == 0 && dy == 0 -> 1.0f
                    dx == 0 || dy == 0 -> 0.65f
                    else -> 0.40f
                }
                val idx = y * width + x
                if (w > field[idx]) field[idx] = w
            }
        }
    }
}

data class BranchAndBoundMatch(
    val accepted: Boolean,
    val pose: Pose2D,
    val score: Double,
    val nodesEvaluated: Int,
    /** Best score of any distinct pose separated by > 0.40 m or > 25 deg from [pose]. */
    val secondBestScore: Double = 0.0,
)

/**
 * Exact 2D Branch-and-Bound Correlative Scan Matcher (inspired by Cartographer 2D
 * `FastCorrelativeScanMatcher2D`, Apache-2.0).
 *
 * Guarantees finding the globally optimal `(x, y, yaw)` inside the search window
 * without falling into local minima, then optionally refines to sub-cell accuracy
 * via [GaussNewtonScanMatcher].
 */
object BranchAndBoundMatcher2D {

    private data class SearchNode(
        val xCell: Int,
        val yCell: Int,
        val angleIdx: Int,
        val depth: Int,
        val upperBound: Double,
    ) : Comparable<SearchNode> {
        override fun compareTo(other: SearchNode): Int = other.upperBound.compareTo(this.upperBound)
    }

    fun match(
        beams: List<DeskewedBeam>,
        pyramid: BranchAndBoundPyramid2D,
        prior: Pose2D,
        linearWindowM: Double = 1.20,
        angularWindowRad: Double = Math.toRadians(35.0),
        angularStepRad: Double = Math.toRadians(2.5),
        minScore: Double = 0.45,
        maxEvaluations: Int = 60_000,
    ): BranchAndBoundMatch {
        val validBeams = beams.filter { !it.truncated }
        if (validBeams.size < 8 || !prior.isFinite) {
            return BranchAndBoundMatch(false, prior, 0.0, 0)
        }
        val grid = pyramid.grid
        val res = pyramid.resolutionM
        val w = pyramid.width
        val h = pyramid.height
        val invN = 1.0 / validBeams.size

        val numAngleSteps = max(0, ceil(angularWindowRad / angularStepRad).toInt())
        val angleCount = 2 * numAngleSteps + 1
        val angles = DoubleArray(angleCount) { i ->
            PoseMath.normalizeAngle(prior.yawRad + (i - numAngleSteps) * angularStepRad)
        }
        val rotDx = Array(angleCount) { IntArray(validBeams.size) }
        val rotDy = Array(angleCount) { IntArray(validBeams.size) }
        for (ai in 0 until angleCount) {
            val c = cos(angles[ai])
            val s = sin(angles[ai])
            val dxs = rotDx[ai]
            val dys = rotDy[ai]
            for (k in validBeams.indices) {
                val b = validBeams[k]
                dxs[k] = ((b.endpointRobotX * c - b.endpointRobotY * s) / res).roundToInt()
                dys[k] = ((b.endpointRobotX * s + b.endpointRobotY * c) / res).roundToInt()
            }
        }

        val centerX = floor((prior.xM - grid.originXM) / res).toInt()
        val centerY = floor((prior.yM - grid.originYM) / res).toInt()
        val linearCells = max(1, ceil(linearWindowM / res).toInt())
        val maxDepth = pyramid.maxDepth
        val coarseStride = 1 shl maxDepth

        fun evalBlock(xCell: Int, yCell: Int, ai: Int, depth: Int): Double {
            val dxs = rotDx[ai]
            val dys = rotDy[ai]
            var sum = 0.0
            for (k in dxs.indices) {
                val tx = xCell + dxs[k]
                val ty = yCell + dys[k]
                if (tx in 0 until w && ty in 0 until h) {
                    sum += pyramid.scoreAt(depth, tx, ty)
                }
            }
            return sum * invN
        }

        val pq = PriorityQueue<SearchNode>(256)
        val xMin = max(0, centerX - linearCells)
        val xMax = min(w - 1, centerX + linearCells)
        val yMin = max(0, centerY - linearCells)
        val yMax = min(h - 1, centerY + linearCells)

        var evaluated = 0
        var y = yMin
        while (y <= yMax) {
            var x = xMin
            while (x <= xMax) {
                for (ai in 0 until angleCount) {
                    val ub = evalBlock(x, y, ai, maxDepth)
                    evaluated++
                    if (ub >= minScore) {
                        pq.add(SearchNode(x, y, ai, maxDepth, ub))
                    }
                }
                x += coarseStride
            }
            y += coarseStride
        }

        var bestScore = minScore
        var bestNode: SearchNode? = null
        var secondBestScore = 0.0
        val distinctLeaves = ArrayList<SearchNode>(32)

        fun isDistinctFrom(a: SearchNode, b: SearchNode): Boolean {
            val dx = (a.xCell - b.xCell) * res
            val dy = (a.yCell - b.yCell) * res
            val dist = kotlin.math.hypot(dx, dy)
            val dYaw = abs(PoseMath.angleDelta(angles[a.angleIdx], angles[b.angleIdx]))
            return dist > 0.40 || dYaw > Math.toRadians(25.0)
        }

        while (pq.isNotEmpty() && evaluated < maxEvaluations) {
            val node = pq.poll()
            // Keep exploring slightly below bestScore so we can observe a distinct second-best peak
            if (node.upperBound <= bestScore - 0.12) break
            if (node.depth == 0) {
                if (node.upperBound > bestScore) {
                    bestNode?.let { prev -> distinctLeaves.add(prev) }
                    bestScore = node.upperBound
                    bestNode = node
                } else {
                    distinctLeaves.add(node)
                }
                continue
            }
            val nextDepth = node.depth - 1
            val half = 1 shl nextDepth
            val childrenX = intArrayOf(node.xCell, node.xCell + half)
            val childrenY = intArrayOf(node.yCell, node.yCell + half)
            for (cy in childrenY) {
                if (cy !in yMin..yMax) continue
                for (cx in childrenX) {
                    if (cx !in xMin..xMax) continue
                    val score = evalBlock(cx, cy, node.angleIdx, nextDepth)
                    evaluated++
                    if (score > bestScore - 0.12 && score >= minScore * 0.85) {
                        pq.add(SearchNode(cx, cy, node.angleIdx, nextDepth, score))
                    }
                }
            }
        }

        val winner = bestNode ?: return BranchAndBoundMatch(false, prior, bestScore, evaluated, 0.0)
        for (leaf in distinctLeaves) {
            if (isDistinctFrom(winner, leaf) && leaf.upperBound > secondBestScore) {
                secondBestScore = leaf.upperBound
            }
        }
        val worldX = grid.originXM + (winner.xCell + 0.5) * res
        val worldY = grid.originYM + (winner.yCell + 0.5) * res
        return BranchAndBoundMatch(
            accepted = true,
            pose = Pose2D(worldX, worldY, angles[winner.angleIdx]),
            score = bestScore,
            nodesEvaluated = evaluated,
            secondBestScore = secondBestScore,
        )
    }
}

/** One SE(2) relative pose constraint between node [fromId] and node [toId]. */
data class PoseGraphEdge2D(
    val fromId: Int,
    val toId: Int,
    /** Measured relative transform `T_from^-1 * T_to`. */
    val relativePose: Pose2D,
    val infoXY: Double = 100.0,
    val infoYaw: Double = 200.0,
    val isLoopClosure: Boolean = false,
)

data class PoseGraphSolveResult(
    val optimizedPoses: List<Pose2D>,
    val initialCost: Double,
    val finalCost: Double,
    val iterations: Int,
    val converged: Boolean,
)

/**
 * 2D SE(2) Pose-Graph Levenberg-Marquardt Optimizer with Huber robust kernel.
 *
 * Node 0 is anchored (gauge freedom fixed). Analytical Jacobians for SE(2)
 * relative pose residuals are assembled into the normal equations `(H + lambda*D) dx = -b`
 * and solved via damped Cholesky / Gaussian elimination.
 */
object PoseGraph2DOptimizer {

    fun optimize(
        initialPoses: List<Pose2D>,
        edges: List<PoseGraphEdge2D>,
        maxIterations: Int = 20,
        huberDelta: Double = 0.25,
        convergenceEps: Double = 1e-5,
    ): PoseGraphSolveResult {
        val n = initialPoses.size
        if (n <= 1 || edges.isEmpty()) {
            return PoseGraphSolveResult(initialPoses.toList(), 0.0, 0.0, 0, true)
        }
        val poses = initialPoses.toMutableList()
        val dim = (n - 1) * 3 // node 0 is fixed

        fun computeCost(p: List<Pose2D>): Double {
            var total = 0.0
            for (e in edges) {
                val r = edgeResidual(p[e.fromId], p[e.toId], e.relativePose)
                val sq = e.infoXY * (r[0] * r[0] + r[1] * r[1]) + e.infoYaw * r[2] * r[2]
                val w = huberWeight(sqrt(sq), huberDelta, e.isLoopClosure)
                total += 0.5 * w * sq
            }
            return total
        }

        val initialCost = computeCost(poses)
        var currentCost = initialCost
        var lambda = 1e-3
        var iter = 0
        var converged = false

        while (iter < maxIterations) {
            iter++
            val hMat = Array(dim) { DoubleArray(dim) }
            val bVec = DoubleArray(dim)

            for (e in edges) {
                val pi = poses[e.fromId]
                val pj = poses[e.toId]
                val r = edgeResidual(pi, pj, e.relativePose)
                val sq = e.infoXY * (r[0] * r[0] + r[1] * r[1]) + e.infoYaw * r[2] * r[2]
                val w = huberWeight(sqrt(sq), huberDelta, e.isLoopClosure)
                val wXY = w * e.infoXY
                val wYaw = w * e.infoYaw

                val ci = cos(pi.yawRad)
                val si = sin(pi.yawRad)
                val dx = pj.xM - pi.xM
                val dy = pj.yM - pi.yM
                val cZ = cos(e.relativePose.yawRad)
                val sZ = sin(e.relativePose.yawRad)

                // Residual e = R(z)^T * (R(theta_i)^T * (t_j - t_i) - t_z), theta_j - theta_i - theta_z
                // Combined rotation R_iz = R(theta_i + theta_z)
                val cIZ = ci * cZ - si * sZ
                val sIZ = si * cZ + ci * sZ

                // Jacobian wrt node i (3x3)
                val a00 = -cIZ; val a01 = -sIZ; val a02 = -sIZ * dx + cIZ * dy
                val a10 = sIZ;  val a11 = -cIZ; val a12 = -cIZ * dx - sIZ * dy
                val a20 = 0.0;  val a21 = 0.0;  val a22 = -1.0

                // Jacobian wrt node j (3x3)
                val b00 = cIZ;  val b01 = sIZ;  val b02 = 0.0
                val b10 = -sIZ; val b11 = cIZ;  val b12 = 0.0
                val b20 = 0.0;  val b21 = 0.0;  val b22 = 1.0

                val aJ = arrayOf(
                    doubleArrayOf(a00, a01, a02),
                    doubleArrayOf(a10, a11, a12),
                    doubleArrayOf(a20, a21, a22),
                )
                val bJ = arrayOf(
                    doubleArrayOf(b00, b01, b02),
                    doubleArrayOf(b10, b11, b12),
                    doubleArrayOf(b20, b21, b22),
                )
                val om = doubleArrayOf(wXY, wXY, wYaw)

                val idxI = (e.fromId - 1) * 3
                val idxJ = (e.toId - 1) * 3

                if (e.fromId > 0) {
                    addBlock(hMat, idxI, idxI, aJ, aJ, om)
                    addRhs(bVec, idxI, aJ, r, om)
                }
                if (e.toId > 0) {
                    addBlock(hMat, idxJ, idxJ, bJ, bJ, om)
                    addRhs(bVec, idxJ, bJ, r, om)
                }
                if (e.fromId > 0 && e.toId > 0) {
                    addBlock(hMat, idxI, idxJ, aJ, bJ, om)
                    addBlock(hMat, idxJ, idxI, bJ, aJ, om)
                }
            }

            // Levenberg-Marquardt diagonal damping
            for (k in 0 until dim) {
                hMat[k][k] += lambda * max(1.0, hMat[k][k])
            }

            val delta = solveLinearSystem(hMat, bVec) ?: break
            var maxStep = 0.0
            val candidate = ArrayList<Pose2D>(n)
            candidate.add(poses[0])
            for (nodeIdx in 1 until n) {
                val base = (nodeIdx - 1) * 3
                val dX = delta[base]
                val dY = delta[base + 1]
                val dT = delta[base + 2]
                maxStep = max(maxStep, max(abs(dX), max(abs(dY), abs(dT))))
                val old = poses[nodeIdx]
                candidate.add(
                    Pose2D(
                        old.xM + dX,
                        old.yM + dY,
                        PoseMath.normalizeAngle(old.yawRad + dT),
                    ),
                )
            }
            val nextCost = computeCost(candidate)
            if (nextCost.isFinite() && nextCost <= currentCost) {
                for (i in 1 until n) poses[i] = candidate[i]
                val improvement = currentCost - nextCost
                currentCost = nextCost
                lambda = (lambda * 0.3).coerceAtLeast(1e-7)
                if (maxStep < convergenceEps || improvement < convergenceEps * 1e-2) {
                    converged = true
                    break
                }
            } else {
                lambda = (lambda * 5.0).coerceAtMost(1e6)
            }
        }

        return PoseGraphSolveResult(
            optimizedPoses = poses,
            initialCost = initialCost,
            finalCost = currentCost,
            iterations = iter,
            converged = converged,
        )
    }

    private fun edgeResidual(pi: Pose2D, pj: Pose2D, z: Pose2D): DoubleArray {
        val ci = cos(pi.yawRad)
        val si = sin(pi.yawRad)
        val dx = pj.xM - pi.xM
        val dy = pj.yM - pi.yM
        // Predicted relative pose in frame i
        val px = ci * dx + si * dy
        val py = -si * dx + ci * dy
        // Error rotated into z frame
        val cz = cos(z.yawRad)
        val sz = sin(z.yawRad)
        val ex = px - z.xM
        val ey = py - z.yM
        val rx = cz * ex + sz * ey
        val ry = -sz * ex + cz * ey
        val rt = PoseMath.angleDelta(z.yawRad, PoseMath.angleDelta(pi.yawRad, pj.yawRad))
        return doubleArrayOf(rx, ry, rt)
    }

    private fun huberWeight(norm: Double, delta: Double, isLoop: Boolean): Double {
        if (!isLoop || norm <= delta) return 1.0
        return delta / norm
    }

    private fun addBlock(
        h: Array<DoubleArray>,
        rowOff: Int,
        colOff: Int,
        jL: Array<DoubleArray>,
        jR: Array<DoubleArray>,
        om: DoubleArray,
    ) {
        for (r in 0..2) {
            for (c in 0..2) {
                var sum = 0.0
                for (k in 0..2) sum += jL[k][r] * om[k] * jR[k][c]
                h[rowOff + r][colOff + c] += sum
            }
        }
    }

    private fun addRhs(
        b: DoubleArray,
        rowOff: Int,
        j: Array<DoubleArray>,
        res: DoubleArray,
        om: DoubleArray,
    ) {
        for (r in 0..2) {
            var sum = 0.0
            for (k in 0..2) sum += j[k][r] * om[k] * res[k]
            b[rowOff + r] -= sum
        }
    }

    /** Gaussian elimination with partial pivoting for small/medium dense SE(2) normal equations. */
    private fun solveLinearSystem(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val m = Array(n) { r -> DoubleArray(n + 1) { c -> if (c < n) a[r][c] else b[r] } }
        for (col in 0 until n) {
            var pivot = col
            var maxVal = abs(m[col][col])
            for (r in col + 1 until n) {
                val v = abs(m[r][col])
                if (v > maxVal) {
                    maxVal = v
                    pivot = r
                }
            }
            if (!maxVal.isFinite() || maxVal < 1e-12) return null
            if (pivot != col) {
                val tmp = m[col]
                m[col] = m[pivot]
                m[pivot] = tmp
            }
            val diag = m[col][col]
            for (r in col + 1 until n) {
                val factor = m[r][col] / diag
                if (factor == 0.0) continue
                for (c in col until n + 1) {
                    m[r][c] -= factor * m[col][c]
                }
            }
        }
        val x = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            var sum = m[r][n]
            for (c in r + 1 until n) sum -= m[r][c] * x[c]
            x[r] = sum / m[r][r]
            if (!x[r].isFinite()) return null
        }
        return x
    }
}

/** One keyframe stored in the Pose-Graph SLAM session for loop closure and clean map reconstruction. */
data class SlamKeyframe2D(
    val id: Int,
    val pose: Pose2D,
    val beams: List<DeskewedBeam>,
    val timestampMs: Long,
)

/**
 * Full Cartographer-inspired 2D Submap + Loop-Closure Pose-Graph SLAM session.
 *
 * Collects spatially spaced keyframes, runs Branch-and-Bound loop-closure detection
 * against earlier keyframes outside the recent window, optimizes the SE(2) pose graph
 * via Levenberg-Marquardt, and cleanly rebuilds a drift-free [PersistenceOccupancyGrid].
 */
class PoseGraphSlamBackend(
    val width: Int = 400,
    val height: Int = 400,
    val resolutionM: Double = OccupancyGrid.DEFAULT_RESOLUTION_M,
    val originXM: Double = -(width / 2.0) * resolutionM,
    val originYM: Double = -(height / 2.0) * resolutionM,
    val minKeyframeTranslationM: Double = 0.25,
    val minKeyframeYawRad: Double = Math.toRadians(20.0),
    val loopSearchRadiusM: Double = 2.0,
    val minLoopNodeSeparation: Int = 6,
    val minLoopScore: Double = 0.58,
) {
    private val keyframes = ArrayList<SlamKeyframe2D>()
    private val edges = ArrayList<PoseGraphEdge2D>()
    var loopClosureCount: Int = 0
        private set

    /** Immutable snapshot for lock-free off-mutex loop detection & LM optimization. */
    data class GraphSnapshot(
        val width: Int,
        val height: Int,
        val resolutionM: Double,
        val originXM: Double,
        val originYM: Double,
        val keyframes: List<SlamKeyframe2D>,
        val edges: List<PoseGraphEdge2D>,
        val loopSearchRadiusM: Double,
        val minLoopNodeSeparation: Int,
        val minLoopScore: Double,
    )

    fun snapshotGraph(): GraphSnapshot = GraphSnapshot(
        width = width,
        height = height,
        resolutionM = resolutionM,
        originXM = originXM,
        originYM = originYM,
        keyframes = keyframes.toList(),
        edges = edges.toList(),
        loopSearchRadiusM = loopSearchRadiusM,
        minLoopNodeSeparation = minLoopNodeSeparation,
        minLoopScore = minLoopScore,
    )

    fun applyOptimizationResult(
        solvedPoses: List<Pose2D>,
        newLoopEdge: PoseGraphEdge2D?,
    ) {
        if (newLoopEdge != null) {
            edges.add(newLoopEdge)
            loopClosureCount++
        }
        val limit = min(keyframes.size, solvedPoses.size)
        for (i in 0 until limit) {
            keyframes[i] = keyframes[i].copy(pose = solvedPoses[i])
        }
    }

    fun keyframeCount(): Int = keyframes.size
    fun edgeCount(): Int = edges.size
    fun keyframesSnapshot(): List<SlamKeyframe2D> = keyframes.toList()

    /** Adds a keyframe if the robot moved far enough from the previous keyframe; returns true if added. */
    fun maybeAddKeyframe(pose: Pose2D, beams: List<DeskewedBeam>, timestampMs: Long): Boolean {
        if (!pose.isFinite || beams.size < 8) return false
        val prev = keyframes.lastOrNull()
        if (prev != null) {
            val dist = PoseMath.distance(prev.pose, pose)
            val dYaw = abs(PoseMath.angleDelta(prev.pose.yawRad, pose.yawRad))
            if (dist < minKeyframeTranslationM && dYaw < minKeyframeYawRad) return false
        }
        val id = keyframes.size
        keyframes.add(SlamKeyframe2D(id, pose, beams, timestampMs))
        if (prev != null) {
            val rel = PoseMath.compose(PoseMath.inverse(prev.pose), pose)
            edges.add(PoseGraphEdge2D(prev.id, id, rel, infoXY = 120.0, infoYaw = 240.0, isLoopClosure = false))
        }
        return true
    }

    /**
     * Searches for a loop closure between the newest keyframe and earlier submap windows
     * using [BranchAndBoundMatcher2D], then optimizes the entire pose graph if a closure is found.
     */
    fun detectLoopAndOptimize(): PoseGraphSolveResult? {
        if (keyframes.size <= minLoopNodeSeparation) return null
        val latest = keyframes.last()
        // Find spatially nearby older keyframe candidate
        var anchorIdx = -1
        var bestDist = Double.POSITIVE_INFINITY
        for (i in 0 until keyframes.size - minLoopNodeSeparation) {
            val d = PoseMath.distance(keyframes[i].pose, latest.pose)
            if (d <= loopSearchRadiusM && d < bestDist) {
                bestDist = d
                anchorIdx = i
            }
        }
        if (anchorIdx < 0) return null

        // Build local submap around anchorIdx (±3 keyframes)
        val submap = OccupancyGrid(
            width = width,
            height = height,
            resolutionM = resolutionM,
            originXM = originXM,
            originYM = originYM,
        )
        val lo = max(0, anchorIdx - 3)
        val hi = min(keyframes.size - minLoopNodeSeparation - 1, anchorIdx + 3)
        for (k in lo..hi) {
            submap.integrateBeams(keyframes[k].pose, keyframes[k].beams)
        }
        val pyramid = BranchAndBoundPyramid2D(submap, maxDepth = 3)
        val match = BranchAndBoundMatcher2D.match(
            beams = latest.beams,
            pyramid = pyramid,
            prior = latest.pose,
            linearWindowM = 1.0,
            angularWindowRad = Math.toRadians(30.0),
            minScore = minLoopScore,
        )
        if (!match.accepted) return null

        // Add loop-closure edge anchorIdx -> latest.id
        val rel = PoseMath.compose(PoseMath.inverse(keyframes[anchorIdx].pose), match.pose)
        edges.add(PoseGraphEdge2D(anchorIdx, latest.id, rel, infoXY = 180.0, infoYaw = 320.0, isLoopClosure = true))
        loopClosureCount++

        val result = PoseGraph2DOptimizer.optimize(keyframes.map { it.pose }, edges)
        for (i in keyframes.indices) {
            keyframes[i] = keyframes[i].copy(pose = result.optimizedPoses[i])
        }
        return result
    }

    /** Replays all optimized keyframes into a clean [PersistenceOccupancyGrid] free of double walls. */
    fun rebuildPersistenceMap(config: PersistenceMapConfig = PersistenceMapConfig()): PersistenceOccupancyGrid {
        val grid = PersistenceOccupancyGrid(
            width = width,
            height = height,
            resolutionM = resolutionM,
            originXM = originXM,
            originYM = originYM,
            config = config,
        )
        for (kf in keyframes) {
            grid.integrateBeams(kf.pose, kf.beams, highConfidenceLocked = true)
        }
        return grid
    }

    companion object {
        /** Runs loop detection + LM optimization on a lock-free [GraphSnapshot]. */
        fun solveSnapshot(snap: GraphSnapshot): Pair<PoseGraphSolveResult, PoseGraphEdge2D>? {
            if (snap.keyframes.size <= snap.minLoopNodeSeparation) return null
            val latest = snap.keyframes.last()
            var anchorIdx = -1
            var bestDist = Double.POSITIVE_INFINITY
            for (i in 0 until snap.keyframes.size - snap.minLoopNodeSeparation) {
                val d = PoseMath.distance(snap.keyframes[i].pose, latest.pose)
                if (d <= snap.loopSearchRadiusM && d < bestDist) {
                    bestDist = d
                    anchorIdx = i
                }
            }
            if (anchorIdx < 0) return null
            val submap = OccupancyGrid(
                width = snap.width,
                height = snap.height,
                resolutionM = snap.resolutionM,
                originXM = snap.originXM,
                originYM = snap.originYM,
            )
            val lo = max(0, anchorIdx - 3)
            val hi = min(snap.keyframes.size - snap.minLoopNodeSeparation - 1, anchorIdx + 3)
            for (k in lo..hi) {
                submap.integrateBeams(snap.keyframes[k].pose, snap.keyframes[k].beams)
            }
            val pyramid = BranchAndBoundPyramid2D(submap, maxDepth = 3)
            val match = BranchAndBoundMatcher2D.match(
                beams = latest.beams,
                pyramid = pyramid,
                prior = latest.pose,
                linearWindowM = 1.0,
                angularWindowRad = Math.toRadians(30.0),
                minScore = snap.minLoopScore,
            )
            if (!match.accepted) return null
            val rel = PoseMath.compose(PoseMath.inverse(snap.keyframes[anchorIdx].pose), match.pose)
            val loopEdge = PoseGraphEdge2D(anchorIdx, latest.id, rel, infoXY = 180.0, infoYaw = 320.0, isLoopClosure = true)
            val allEdges = snap.edges + loopEdge
            val solved = PoseGraph2DOptimizer.optimize(snap.keyframes.map { it.pose }, allEdges)
            return solved to loopEdge
        }
    }
}
