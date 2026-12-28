package com.longapp.nf274slaser

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

enum class OpeningType { WINDOW, DOOR }

enum class CanvasInteractionMode(val label: String) {
    SKETCH("✎ VẼ PHÁC"),
    ASSIGN("⌖ CHỌN & ĐO"),
    AIM("➤ ĐO NỐI TIẾP")
}

fun detectWallConstraint(x1: Float, y1: Float, x2: Float, y2: Float): String {
    val len = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble())
    if (len < 10.0) return ""
    val deg = ((Math.toDegrees(atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())) % 360.0) + 360.0) % 360.0
    return when {
        deg <= 3.0 || deg >= 357.0 || abs(deg - 180.0) <= 3.0 -> "H"
        abs(deg - 90.0) <= 3.0 || abs(deg - 270.0) <= 3.0 -> "V"
        else -> ""
    }
}

data class WallOpening(
    val id: String = UUID.randomUUID().toString().take(8),
    val type: OpeningType,
    val offsetMm: Int = 500,   // Khoảng cách từ đầu tường
    val widthMm: Int = 1200,   // Rộng cửa
    val heightMm: Int = 1400,  // CC: Cao cửa
    val sillMm: Int = 900      // CB: Cao bệ (chỉ dùng cho Cửa sổ)
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", if (type == OpeningType.WINDOW) "window" else "door")
        put("offsetMm", offsetMm)
        put("widthMm", widthMm)
        put("heightMm", heightMm)
        put("sillMm", if (type == OpeningType.WINDOW) sillMm else 0)
    }

    companion object {
        fun fromJson(j: JSONObject): WallOpening = WallOpening(
            id = j.optString("id", UUID.randomUUID().toString().take(8)),
            type = if (j.optString("type", "door").equals("window", true)) OpeningType.WINDOW else OpeningType.DOOR,
            offsetMm = j.optInt("offsetMm", 500),
            widthMm = j.optInt("widthMm", 1000),
            heightMm = j.optInt("heightMm", 2200),
            sillMm = j.optInt("sillMm", 900)
        )
    }
}

data class WallSegment(
    val id: String = UUID.randomUUID().toString().take(8),
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val thicknessMm: Int = 110,
    val isLineOnly: Boolean = false,
    val isMeasured: Boolean = false,
    val constraint: String = detectWallConstraint(x1, y1, x2, y2),
    val openings: List<WallOpening> = emptyList()
) {
    val lengthMm: Int
        get() = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).roundToInt()

    val angleRad: Double
        get() = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())

    val angleDeg: Double
        get() = Math.toDegrees(angleRad)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("x1", x1.toDouble())
        put("y1", y1.toDouble())
        put("x2", x2.toDouble())
        put("y2", y2.toDouble())
        put("lengthMm", lengthMm)
        put("thicknessMm", if (isLineOnly) 0 else thicknessMm)
        put("isLineOnly", isLineOnly)
        put("isMeasured", isMeasured)
        put("constraint", constraint)
        put("openings", JSONArray().apply { openings.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(j: JSONObject): WallSegment {
            val ops = mutableListOf<WallOpening>()
            val arr = j.optJSONArray("openings")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    ops.add(WallOpening.fromJson(arr.getJSONObject(i)))
                }
            }
            val x1 = j.optDouble("x1", 0.0).toFloat()
            val y1 = j.optDouble("y1", 0.0).toFloat()
            val x2 = j.optDouble("x2", 1000.0).toFloat()
            val y2 = j.optDouble("y2", 0.0).toFloat()
            return WallSegment(
                id = j.optString("id", UUID.randomUUID().toString().take(8)),
                x1 = x1,
                y1 = y1,
                x2 = x2,
                y2 = y2,
                thicknessMm = j.optInt("thicknessMm", 110),
                isLineOnly = j.optBoolean("isLineOnly", false),
                isMeasured = j.optBoolean("isMeasured", false),
                constraint = j.optString("constraint", "").ifBlank { detectWallConstraint(x1, y1, x2, y2) },
                openings = ops
            )
        }
    }
}

data class BeamElement(
    val id: String = UUID.randomUUID().toString().take(8),
    val cx: Float = 1500f,
    val cy: Float = 1500f,
    val lengthMm: Int = 3000,       // Dài dầm
    val widthMm: Int = 220,         // Độ rộng dầm
    val bottomHeightMm: Int = 2600, // CD: Cao từ mặt đất tới đáy dầm
    val angleDeg: Float = 0f        // Góc xoay dầm
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("cx", cx.toDouble())
        put("cy", cy.toDouble())
        put("lengthMm", lengthMm)
        put("widthMm", widthMm)
        put("bottomHeightMm", bottomHeightMm)
        put("angleDeg", angleDeg.toDouble())
    }

    companion object {
        fun fromJson(j: JSONObject): BeamElement = BeamElement(
            id = j.optString("id", UUID.randomUUID().toString().take(8)),
            cx = j.optDouble("cx", 1500.0).toFloat(),
            cy = j.optDouble("cy", 1500.0).toFloat(),
            lengthMm = j.optInt("lengthMm", 3000),
            widthMm = j.optInt("widthMm", 220),
            bottomHeightMm = j.optInt("bottomHeightMm", 2600),
            angleDeg = j.optDouble("angleDeg", 0.0).toFloat()
        )
    }
}

const val DEFAULT_SURVEY_PROJECT_ID = "default-proj"
const val DEFAULT_SURVEY_PROJECT_NAME = "Dự án mặc định"

data class SurveyProject(
    val id: String = UUID.randomUUID().toString().take(10),
    val name: String = DEFAULT_SURVEY_PROJECT_NAME,
    val locked: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("locked", locked)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
    }

    companion object {
        fun fromJson(j: JSONObject): SurveyProject {
            val now = System.currentTimeMillis()
            val upd = j.optLong("updatedAt", now)
            return SurveyProject(
                id = j.optString("id", UUID.randomUUID().toString().take(10)).ifBlank { DEFAULT_SURVEY_PROJECT_ID },
                name = j.optString("name", DEFAULT_SURVEY_PROJECT_NAME).ifBlank { DEFAULT_SURVEY_PROJECT_NAME },
                locked = j.optBoolean("locked", false),
                createdAt = j.optLong("createdAt", upd),
                updatedAt = upd
            )
        }
    }
}

data class FloorPlanProject(
    val id: String = UUID.randomUUID().toString().take(12),
    val projectId: String = DEFAULT_SURVEY_PROJECT_ID,
    val projectName: String = DEFAULT_SURVEY_PROJECT_NAME,
    val name: String = "Mặt bằng 1",
    val locked: Boolean = false,
    val ceilingHeightMm: Int = 3000, // CT: Cao từ mặt đất tới trần
    val walls: List<WallSegment> = emptyList(),
    val beams: List<BeamElement> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis(),
    val driveFileId: String = ""
) {
    fun computeAreaSqm(): Double {
        val solidWalls = walls.filter { !it.isLineOnly }
        if (solidWalls.size < 3) return 0.0
        val pts = solidWalls.map { Pair(it.x1.toDouble(), it.y1.toDouble()) }
        var sum = 0.0
        for (i in pts.indices) {
            val (x1, y1) = pts[i]
            val (x2, y2) = pts[(i + 1) % pts.size]
            sum += (x1 * y2 - x2 * y1)
        }
        return abs(sum) / 2_000_000.0
    }

    fun computePerimeterM(): Double = walls.sumOf { it.lengthMm } / 1000.0

    fun measuredWallCount(): Int = walls.count { it.isMeasured }

    fun toJson(projectLocked: Boolean = false): JSONObject = JSONObject().apply {
        put("id", id)
        put("projectId", projectId)
        put("projectName", projectName)
        put("projectLocked", projectLocked)
        put("name", name)
        put("locked", locked)
        put("ceilingHeightMm", ceilingHeightMm)
        put("updatedAt", updatedAt)
        put("driveFileId", driveFileId)
        put("source", "SIn Android")
        put("walls", JSONArray().apply { walls.forEach { put(it.toJson()) } })
        put("beams", JSONArray().apply { beams.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(j: JSONObject): FloorPlanProject {
            val ws = mutableListOf<WallSegment>()
            val wArr = j.optJSONArray("walls")
            if (wArr != null) {
                for (i in 0 until wArr.length()) ws.add(WallSegment.fromJson(wArr.getJSONObject(i)))
            }
            val bs = mutableListOf<BeamElement>()
            val bArr = j.optJSONArray("beams")
            if (bArr != null) {
                for (i in 0 until bArr.length()) bs.add(BeamElement.fromJson(bArr.getJSONObject(i)))
            }
            return FloorPlanProject(
                id = j.optString("id", UUID.randomUUID().toString().take(12)).ifBlank { UUID.randomUUID().toString().take(12) },
                projectId = j.optString("projectId", DEFAULT_SURVEY_PROJECT_ID).ifBlank { DEFAULT_SURVEY_PROJECT_ID },
                projectName = j.optString("projectName", DEFAULT_SURVEY_PROJECT_NAME).ifBlank { DEFAULT_SURVEY_PROJECT_NAME },
                name = j.optString("name", "Mặt bằng SIn").ifBlank { "Mặt bằng SIn" },
                locked = j.optBoolean("locked", false),
                ceilingHeightMm = j.optInt("ceilingHeightMm", 3000),
                walls = ws,
                beams = bs,
                updatedAt = j.optLong("updatedAt", System.currentTimeMillis()),
                driveFileId = j.optString("driveFileId", "")
            )
        }
    }
}

/** Which measurement field receives the next incoming NF-274S laser reading */
sealed class LaserTarget(val hint: String) {
    object NewWall : LaserTarget("Đo tạo nét tường / line mới")
    object CeilingCT : LaserTarget("Đo CT (Cao từ đất tới trần)")
    data class WallLength(val wallId: String) : LaserTarget("Gán số đo vào cạnh đang chọn")
    data class BeamCD(val beamId: String) : LaserTarget("Đo CD (Cao từ đất tới đáy dầm)")
    data class BeamWidth(val beamId: String) : LaserTarget("Đo độ rộng dầm")
    data class BeamLength(val beamId: String) : LaserTarget("Đo chiều dài dầm")
    data class OpeningCB(val wallId: String, val opId: String) : LaserTarget("Đo CB (Cao bệ cửa sổ)")
    data class OpeningCC(val wallId: String, val opId: String) : LaserTarget("Đo CC (Cao cửa)")
    data class OpeningWidth(val wallId: String, val opId: String) : LaserTarget("Đo rộng cửa")
    data class OpeningOffset(val wallId: String, val opId: String) : LaserTarget("Đo cách góc tường")
    object TriangulateA : LaserTarget("Đo cạnh tường A (mm)")
    object TriangulateB : LaserTarget("Đo cạnh tường chéo B (mm)")
    object TriangulateDiag : LaserTarget("Đo đường chéo C nối 2 đầu xa (mm)")
}

private data class WeldedNode(var x: Float, var y: Float)

/** Quick BOLDR draft preset: 4-wall unmeasured rough rectangle */
fun FloorPlanProject.withDraftRectangle(wMm: Float = 4000f, hMm: Float = 3000f, isLineOnly: Boolean = false): FloorPlanProject {
    val t = if (isLineOnly) 0 else 110
    val ws = listOf(
        WallSegment(x1 = 0f, y1 = 0f, x2 = wMm, y2 = 0f, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "H"),
        WallSegment(x1 = wMm, y1 = 0f, x2 = wMm, y2 = hMm, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "V"),
        WallSegment(x1 = wMm, y1 = hMm, x2 = 0f, y2 = hMm, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "H"),
        WallSegment(x1 = 0f, y1 = hMm, x2 = 0f, y2 = 0f, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "V")
    )
    return copy(walls = ws, updatedAt = System.currentTimeMillis())
}

/** Quick BOLDR draft preset: 6-wall unmeasured rough L-shaped room */
fun FloorPlanProject.withDraftLShape(isLineOnly: Boolean = false): FloorPlanProject {
    val t = if (isLineOnly) 0 else 110
    val ws = listOf(
        WallSegment(x1 = 0f, y1 = 0f, x2 = 2400f, y2 = 0f, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "H"),
        WallSegment(x1 = 2400f, y1 = 0f, x2 = 2400f, y2 = 1800f, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "V"),
        WallSegment(x1 = 2400f, y1 = 1800f, x2 = 4600f, y2 = 1800f, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "H"),
        WallSegment(x1 = 4600f, y1 = 1800f, x2 = 4600f, y2 = 3800f, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "V"),
        WallSegment(x1 = 4600f, y1 = 3800f, x2 = 0f, y2 = 3800f, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "H"),
        WallSegment(x1 = 0f, y1 = 3800f, x2 = 0f, y2 = 0f, thicknessMm = t, isLineOnly = isLineOnly, isMeasured = false, constraint = "V")
    )
    return copy(walls = ws, updatedAt = System.currentTimeMillis())
}

/**
 * BOLDR-style parametric wall dimension solver:
 *  - First measured wall on an unmeasured draft uniformly scales the entire floorplan to real proportions!
 *  - Subsequent measured walls resize parametrically while preserving H/V 90-degree room geometry (rectangles & L-shapes stay square!).
 *  - Marks the target wall `isMeasured = true` (turns solid GREEN on canvas).
 */
fun FloorPlanProject.withBoldrWallLength(
    wallId: String,
    newLenMm: Int,
    autoScaleFirst: Boolean = true,
    keepOrtho: Boolean = true,
    flipAnchor: Boolean = false
): FloorPlanProject {
    val safeLen = newLenMm.coerceAtLeast(50).toDouble()
    val targetIdx = walls.indexOfFirst { it.id == wallId }
    if (targetIdx < 0) return this
    val target = walls[targetIdx]
    val oldLen = hypot((target.x2 - target.x1).toDouble(), (target.y2 - target.y1).toDouble())
    if (oldLen < 10.0) return this

    // 1) Weld corner vertices within 30mm into a topological CAD graph
    val nodes = mutableListOf<WeldedNode>()
    fun findOrAddNode(x: Float, y: Float): Int {
        for (i in nodes.indices) {
            if (hypot((nodes[i].x - x).toDouble(), (nodes[i].y - y).toDouble()) <= 30.0) {
                return i
            }
        }
        nodes.add(WeldedNode(x, y))
        return nodes.lastIndex
    }

    val wallNodes = walls.map { w -> Pair(findOrAddNode(w.x1, w.y1), findOrAddNode(w.x2, w.y2)) }
    val adj = Array(nodes.size) { mutableListOf<Pair<Int, Int>>() } // node -> list of (wallIdx, otherNode)
    wallNodes.forEachIndexed { wi, (n1, n2) ->
        if (n1 != n2) {
            adj[n1].add(Pair(wi, n2))
            adj[n2].add(Pair(wi, n1))
        }
    }

    val (tn1, tn2) = wallNodes[targetIdx]
    val n1Locked = adj[tn1].any { (wi, _) -> wi != targetIdx && walls[wi].isMeasured }
    val n2Locked = adj[tn2].any { (wi, _) -> wi != targetIdx && walls[wi].isMeasured }
    val defaultAnchor = if (n2Locked && !n1Locked) tn2 else tn1
    val defaultMove = if (defaultAnchor == tn1) tn2 else tn1
    val anchorNode = if (flipAnchor) defaultMove else defaultAnchor
    val moveNode = if (flipAnchor) defaultAnchor else defaultMove

    val anyMeasured = walls.any { it.isMeasured }

    // 2) BOLDR First-Measurement Auto-Scale!
    if (autoScaleFirst && !anyMeasured && walls.size >= 2) {
        val ratio = (safeLen / oldLen).toFloat()
        val ax = nodes[anchorNode].x
        val ay = nodes[anchorNode].y
        nodes.forEach { n ->
            n.x = ax + (n.x - ax) * ratio
            n.y = ay + (n.y - ay) * ratio
        }
        val scaledWalls = walls.mapIndexed { wi, w ->
            val (n1, n2) = wallNodes[wi]
            val p1 = nodes[n1]; val p2 = nodes[n2]
            val newWLen = hypot((p2.x - p1.x).toDouble(), (p2.y - p1.y).toDouble()).roundToInt().coerceAtLeast(50)
            w.copy(
                x1 = p1.x, y1 = p1.y, x2 = p2.x, y2 = p2.y,
                isMeasured = (wi == targetIdx),
                constraint = detectWallConstraint(p1.x, p1.y, p2.x, p2.y),
                openings = w.openings.map { op ->
                    val newOff = (op.offsetMm * ratio).roundToInt().coerceIn(50, (newWLen - 100).coerceAtLeast(50))
                    op.copy(offsetMm = newOff)
                }
            )
        }
        val scaledBeams = beams.map { b ->
            b.copy(
                cx = ax + (b.cx - ax) * ratio,
                cy = ay + (b.cy - ay) * ratio,
                lengthMm = (b.lengthMm * ratio).roundToInt().coerceAtLeast(200)
            )
        }
        return copy(walls = scaledWalls, beams = scaledBeams, updatedAt = System.currentTimeMillis())
    }

    // 3) Parametric Resize (Bridge open-chain OR Closed Orthogonal Perpendicular Propagation!)
    val diff = safeLen - oldLen
    if (abs(diff) > 0.5) {
        val ax = nodes[anchorNode].x.toDouble()
        val ay = nodes[anchorNode].y.toDouble()
        val mx = nodes[moveNode].x.toDouble()
        val my = nodes[moveNode].y.toDouble()
        val ux = (mx - ax) / oldLen
        val uy = (my - ay) / oldLen
        val dx = (ux * diff).toFloat()
        val dy = (uy * diff).toFloat()

        // Check if target wall is a bridge (open chain)
        val visitedOpen = HashSet<Int>().apply { add(moveNode) }
        val qOpen = ArrayDeque<Int>().apply { add(moveNode) }
        var touchesAnchor = false
        while (qOpen.isNotEmpty() && !touchesAnchor) {
            val cur = qOpen.removeFirst()
            for ((wi, ov) in adj[cur]) {
                if (wi == targetIdx) continue
                if (ov == anchorNode) {
                    touchesAnchor = true
                    break
                }
                if (visitedOpen.add(ov)) qOpen.addLast(ov)
            }
        }

        val moveSet: Set<Int> = if (!touchesAnchor) {
            visitedOpen
        } else if (keepOrtho) {
            // Closed room with 90-degree H/V preservation: propagate shift across perpendicular attached walls
            val mset = HashSet<Int>().apply { add(moveNode) }
            val q = ArrayDeque<Int>().apply { add(moveNode) }
            while (q.isNotEmpty()) {
                val cur = q.removeFirst()
                for ((wi, ov) in adj[cur]) {
                    if (wi == targetIdx || ov == anchorNode || mset.contains(ov)) continue
                    val ex = (nodes[ov].x - nodes[cur].x).toDouble()
                    val ey = (nodes[ov].y - nodes[cur].y).toDouble()
                    val elen = hypot(ex, ey)
                    if (elen < 5.0) continue
                    val dot = abs((ex / elen) * ux + (ey / elen) * uy)
                    // Perpendicular within ~8 degrees (keeps rectangles & L-shapes crisp 90 deg!)
                    if (dot < 0.14) {
                        mset.add(ov)
                        q.addLast(ov)
                    }
                }
            }
            mset
        } else {
            setOf(moveNode)
        }

        moveSet.forEach { ni ->
            nodes[ni].x += dx
            nodes[ni].y += dy
        }
    }

    val updatedWalls = walls.mapIndexed { wi, w ->
        val (n1, n2) = wallNodes[wi]
        val p1 = nodes[n1]; val p2 = nodes[n2]
        w.copy(
            x1 = p1.x, y1 = p1.y, x2 = p2.x, y2 = p2.y,
            isMeasured = if (wi == targetIdx) true else w.isMeasured,
            constraint = detectWallConstraint(p1.x, p1.y, p2.x, p2.y)
        )
    }
    return copy(walls = updatedWalls, updatedAt = System.currentTimeMillis())
}

/** Find next unmeasured wall connected to or following `afterWallId` for BOLDR walk-around auto-advance. */
fun FloorPlanProject.findNextUnmeasuredWallId(afterWallId: String): String? {
    if (walls.isEmpty()) return null
    val idx = walls.indexOfFirst { it.id == afterWallId }
    if (idx < 0) return walls.firstOrNull { !it.isMeasured }?.id
    for (step in 1 until walls.size) {
        val cand = walls[(idx + step) % walls.size]
        if (!cand.isMeasured) return cand.id
    }
    return null
}

/** Legacy helper delegated to BOLDR parametric solver for backward compatibility. */
fun FloorPlanProject.withUpdatedWallLength(wallId: String, newLenMm: Int): FloorPlanProject =
    withBoldrWallLength(wallId = wallId, newLenMm = newLenMm, autoScaleFirst = false, keepOrtho = true, flipAnchor = false)
