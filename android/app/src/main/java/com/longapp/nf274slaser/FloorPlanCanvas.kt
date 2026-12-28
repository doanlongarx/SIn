package com.longapp.nf274slaser

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.*

@Composable
fun FloorPlanCanvas(
    project: FloorPlanProject,
    palette: SInPalette,
    interactionMode: CanvasInteractionMode,
    sketchAnchorPoint: Offset?,
    selectedWallId: String?,
    selectedBeamId: String?,
    flipEdgeAnchor: Boolean,
    nextWallAngleDeg: Float,
    snapOrtho: Boolean,
    drawStartPoint: Offset,
    drawLineMode: Boolean,
    fitTrigger: Int,
    modifier: Modifier = Modifier,
    onSelectWall: (String?) -> Unit,
    onSelectBeam: (String?) -> Unit,
    onSketchTapWorld: (wx: Float, wy: Float, closedLoop: Boolean) -> Unit,
    onAimDirectionDeg: (Float) -> Unit,
    onMoveBeam: (beamId: String, newCx: Float, newCy: Float) -> Unit
) {
    var scale by remember { mutableStateOf(0.065f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var canvasSize by remember { mutableStateOf(Size.Zero) }

    fun worldToScreen(wx: Float, wy: Float): Offset {
        val cx = canvasSize.width / 2f + pan.x
        val cy = canvasSize.height / 2f + pan.y
        return Offset(cx + wx * scale, cy - wy * scale)
    }

    fun screenToWorld(sx: Float, sy: Float): Offset {
        val cx = canvasSize.width / 2f + pan.x
        val cy = canvasSize.height / 2f + pan.y
        return Offset((sx - cx) / scale, (cy - sy) / scale)
    }

    fun fitToView() {
        if (canvasSize.width <= 0f || canvasSize.height <= 0f) return
        val xs = mutableListOf<Float>()
        val ys = mutableListOf<Float>()
        project.walls.forEach { w -> xs.add(w.x1); xs.add(w.x2); ys.add(w.y1); ys.add(w.y2) }
        project.beams.forEach { b ->
            xs.add(b.cx - b.lengthMm / 2f); xs.add(b.cx + b.lengthMm / 2f)
            ys.add(b.cy - b.lengthMm / 2f); ys.add(b.cy + b.lengthMm / 2f)
        }
        if (xs.isEmpty()) {
            scale = 0.065f
            pan = Offset.Zero
            return
        }
        val minX = xs.min(); val maxX = xs.max()
        val minY = ys.min(); val maxY = ys.max()
        val spanX = max(1200f, maxX - minX)
        val spanY = max(1200f, maxY - minY)
        scale = min((canvasSize.width * 0.72f) / spanX, (canvasSize.height * 0.72f) / spanY).coerceIn(0.008f, 0.60f)
        pan = Offset(-((minX + maxX) / 2f) * scale, ((minY + maxY) / 2f) * scale)
    }

    LaunchedEffect(fitTrigger, canvasSize) {
        if (fitTrigger > 0 && canvasSize.width > 0f) {
            fitToView()
        }
    }

    var draggingBeamId by remember { mutableStateOf<String?>(null) }
    val latestProject by rememberUpdatedState(project)
    val latestMode by rememberUpdatedState(interactionMode)
    val latestPin by rememberUpdatedState(sketchAnchorPoint)
    val latestSelectedBeam by rememberUpdatedState(selectedBeamId)
    val latestSelectedWall by rememberUpdatedState(selectedWallId)
    val latestStartPt by rememberUpdatedState(drawStartPoint)
    val latestSnap by rememberUpdatedState(snapOrtho)

    // Compute current open chain start corner (for magnetic auto-close in SKETCH mode)
    fun currentOpenChainStart(walls: List<WallSegment>): Offset? {
        if (walls.isEmpty()) return null
        val last = walls.last()
        var first = last
        for (i in walls.size - 2 downTo 0) {
            val prev = walls[i]
            if (hypot((first.x1 - prev.x2).toDouble(), (first.y1 - prev.y2).toDouble()) < 30.0) {
                first = prev
            } else break
        }
        // Already closed?
        if (walls.size >= 3 && hypot((first.x1 - last.x2).toDouble(), (first.y1 - last.y2).toDouble()) < 30.0) {
            return null
        }
        return Offset(first.x1, first.y1)
    }

    Box(
        modifier = modifier
            .background(palette.canvasBg)
            .border(1.dp, palette.borderStrong)
    ) {
        fun handleCanvasTap(tap: Offset) {
            val wPt = screenToWorld(tap.x, tap.y)
            val hitRadiusMm = (26f / scale).coerceAtLeast(160f)

            // === MODE 1: BOLDR FINGER SKETCH (TAP CORNERS -> AUTO-STRAIGHTEN H/V -> MAGNETIC CLOSE) ===
            if (latestMode == CanvasInteractionMode.SKETCH) {
                val walls = latestProject.walls
                val openStart = currentOpenChainStart(walls)
                val activeAnchor: Offset? = when {
                    openStart != null -> Offset(walls.last().x2, walls.last().y2)
                    latestPin != null -> latestPin
                    else -> null
                }

                if (activeAnchor == null) {
                    val sx = (wPt.x / 100f).roundToInt() * 100f
                    val sy = (wPt.y / 100f).roundToInt() * 100f
                    onSketchTapWorld(sx, sy, false)
                    return
                }

                if (walls.size >= 2 && openStart != null) {
                    val startScr = worldToScreen(openStart.x, openStart.y)
                    val pxDist = hypot((tap.x - startScr.x).toDouble(), (tap.y - startScr.y).toDouble())
                    if (pxDist <= 48.0) {
                        onSketchTapWorld(openStart.x, openStart.y, true)
                        return
                    }
                }

                val dx = wPt.x - activeAnchor.x
                val dy = wPt.y - activeAnchor.y
                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                if (dist < 100f) return

                var nx = (wPt.x / 100f).roundToInt() * 100f
                var ny = (wPt.y / 100f).roundToInt() * 100f

                if (latestSnap) {
                    var deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                    if (deg < 0f) deg += 360f
                    when {
                        deg <= 24f || deg >= 336f || abs(deg - 180f) <= 24f -> {
                            ny = activeAnchor.y
                            if (openStart != null && abs(nx - openStart.x) <= max(240f, 22f / scale)) {
                                nx = openStart.x
                            }
                        }
                        abs(deg - 90f) <= 24f || abs(deg - 270f) <= 24f -> {
                            nx = activeAnchor.x
                            if (openStart != null && abs(ny - openStart.y) <= max(240f, 22f / scale)) {
                                ny = openStart.y
                            }
                        }
                        else -> {
                            val snappedDeg = ((deg / 45f).roundToInt() * 45f) % 360f
                            val rad = Math.toRadians(snappedDeg.toDouble())
                            val snappedLen = (dist / 100f).roundToInt() * 100f
                            nx = activeAnchor.x + (cos(rad) * snappedLen).toFloat()
                            ny = activeAnchor.y + (sin(rad) * snappedLen).toFloat()
                        }
                    }
                }
                onSketchTapWorld(nx, ny, false)
                return
            }

            // === MODE 2 & 3 (ASSIGN / AIM): HIT-TEST BEAMS & WALLS FIRST ===
            var hitBeam: BeamElement? = null
            for (b in latestProject.beams.reversed()) {
                val rad = Math.toRadians(-b.angleDeg.toDouble())
                val dx = wPt.x - b.cx
                val dy = wPt.y - b.cy
                val lx = (dx * cos(rad) - dy * sin(rad)).toFloat()
                val ly = (dx * sin(rad) + dy * cos(rad)).toFloat()
                if (abs(lx) <= b.lengthMm / 2f + hitRadiusMm * 0.5f &&
                    abs(ly) <= b.widthMm / 2f + hitRadiusMm * 0.75f
                ) {
                    hitBeam = b
                    break
                }
            }
            if (hitBeam != null) {
                onSelectWall(null)
                onSelectBeam(hitBeam.id)
                return
            }

            var bestWall: WallSegment? = null
            var bestDist = hitRadiusMm
            for (w in latestProject.walls) {
                val d = distPointToSegment(wPt.x, wPt.y, w.x1, w.y1, w.x2, w.y2)
                if (d < bestDist) {
                    bestDist = d
                    bestWall = w
                }
            }
            if (bestWall != null) {
                onSelectBeam(null)
                onSelectWall(bestWall.id)
                return
            }

            if (latestSelectedWall != null || latestSelectedBeam != null) {
                onSelectWall(null)
                onSelectBeam(null)
            }

            if (latestMode == CanvasInteractionMode.AIM) {
                val dx = wPt.x - latestStartPt.x
                val dy = wPt.y - latestStartPt.y
                if (hypot(dx.toDouble(), dy.toDouble()) > 30.0) {
                    var deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                    if (deg < 0f) deg += 360f
                    deg = if (latestSnap) ((deg / 45f).roundToInt() * 45f) % 360f else deg.roundToInt().toFloat() % 360f
                    onAimDirectionDeg(deg)
                }
            }
        }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        val downPos = firstDown.position
                        var wasMultiTouch = false
                        var movedBeyondSlop = false
                        var prevSinglePos = downPos

                        // Check if starting a 1-finger drag on the currently selected beam
                        val startWorld = screenToWorld(downPos.x, downPos.y)
                        val selBeam = latestProject.beams.find { it.id == latestSelectedBeam }
                        var activeBeamDrag: String? = if (selBeam != null) {
                            val d = hypot((startWorld.x - selBeam.cx).toDouble(), (startWorld.y - selBeam.cy).toDouble()).toFloat()
                            if (d <= max(selBeam.lengthMm / 2f, 400f) + 380f) selBeam.id else null
                        } else null
                        draggingBeamId = activeBeamDrag

                        while (true) {
                            val event = awaitPointerEvent()
                            val pressedChanges = event.changes.filter { it.pressed }
                            if (pressedChanges.isEmpty()) {
                                // All fingers lifted
                                draggingBeamId = null
                                if (!wasMultiTouch && !movedBeyondSlop) {
                                    handleCanvasTap(downPos)
                                }
                                break
                            }

                            if (pressedChanges.size >= 2) {
                                // 2-finger Pinch-to-Zoom (focal-centered) + 2-finger Pan!
                                wasMultiTouch = true
                                movedBeyondSlop = true
                                activeBeamDrag = null
                                draggingBeamId = null

                                // Guard against 1-frame centroid jump on the exact frame the 2nd finger lands
                                if (pressedChanges.count { it.previousPressed } >= 2) {
                                    val zoomChange = event.calculateZoom()
                                    val panChange = event.calculatePan()
                                    val centroid = event.calculateCentroid(useCurrent = false)

                                    if ((zoomChange.isFinite() && zoomChange > 0f && zoomChange != 1f) || panChange != Offset.Zero) {
                                        val oldScale = scale
                                        val newScale = (oldScale * zoomChange).coerceIn(0.008f, 0.60f)
                                        val ratio = newScale / oldScale
                                        val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                                        val newPan = if (centroid != Offset.Unspecified) {
                                            (centroid + panChange - center) - (centroid - center - pan) * ratio
                                        } else {
                                            pan + panChange
                                        }
                                        scale = newScale
                                        pan = newPan
                                    }
                                }
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            } else if (!wasMultiTouch) {
                                // Single finger drag (move selected beam OR pan blueprint)
                                val ch = pressedChanges.first()
                                val totalDist = (ch.position - downPos).getDistance()
                                if (!movedBeyondSlop && totalDist >= touchSlop) {
                                    movedBeyondSlop = true
                                }
                                if (movedBeyondSlop) {
                                    val delta = ch.position - prevSinglePos
                                    if (delta != Offset.Zero) {
                                        val bId = activeBeamDrag
                                        if (bId != null) {
                                            val b = latestProject.beams.find { it.id == bId }
                                            if (b != null) {
                                                onMoveBeam(bId, b.cx + delta.x / scale, b.cy - delta.y / scale)
                                            }
                                        } else {
                                            pan += delta
                                        }
                                        ch.consume()
                                    }
                                }
                                prevSinglePos = ch.position
                            } else {
                                // Transitioned from 2 fingers back to 1 finger: smoothly pan without jump
                                val ch = pressedChanges.first()
                                val delta = ch.position - ch.previousPosition
                                if (delta != Offset.Zero) {
                                    pan += delta
                                    ch.consume()
                                }
                                prevSinglePos = ch.position
                            }
                        }
                    }
                }
        ) {
            canvasSize = size

            // 1) Technical Blueprint Grid
            val stepMm = when {
                scale < 0.016f -> 2000f
                scale < 0.032f -> 1000f
                scale > 0.22f -> 200f
                else -> 500f
            }
            val topLeftW = screenToWorld(0f, 0f)
            val botRightW = screenToWorld(size.width, size.height)
            val startX = floor(topLeftW.x / stepMm) * stepMm
            val endX = ceil(botRightW.x / stepMm) * stepMm
            val startY = floor(botRightW.y / stepMm) * stepMm
            val endY = ceil(topLeftW.y / stepMm) * stepMm

            var gx = startX
            while (gx <= endX) {
                val major = (gx.roundToInt() % 1000) == 0
                drawLine(
                    color = if (major) palette.gridMajor else palette.gridMinor,
                    start = worldToScreen(gx, startY),
                    end = worldToScreen(gx, endY),
                    strokeWidth = if (major) 1.4f else 0.8f
                )
                gx += stepMm
            }
            var gy = startY
            while (gy <= endY) {
                val major = (gy.roundToInt() % 1000) == 0
                drawLine(
                    color = if (major) palette.gridMajor else palette.gridMinor,
                    start = worldToScreen(startX, gy),
                    end = worldToScreen(endX, gy),
                    strokeWidth = if (major) 1.4f else 0.8f
                )
                gy += stepMm
            }

            // Origin datum cross
            val orig = worldToScreen(0f, 0f)
            drawLine(palette.laserAccent.copy(alpha = 0.5f), orig - Offset(12f, 0f), orig + Offset(22f, 0f), strokeWidth = 1.4f)
            drawLine(palette.okAccent.copy(alpha = 0.5f), orig + Offset(0f, 12f), orig - Offset(0f, 22f), strokeWidth = 1.4f)

            val solidWalls = project.walls.filter { !it.isLineOnly }
            val lineSegs = project.walls.filter { it.isLineOnly }

            val textPaint = Paint().apply {
                isAntiAlias = true
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textSize = 23f
            }

            // 2) Continuous Room Floor Fill + BOLDR Center Space Area Callout
            var polyCenterX = 0f
            var polyCenterY = 0f
            var hasPolyCenter = false
            if (solidWalls.size >= 3) {
                val fillPath = Path()
                var sumX = 0f; var sumY = 0f
                solidWalls.forEachIndexed { i, w ->
                    val p = worldToScreen(w.x1, w.y1)
                    if (i == 0) fillPath.moveTo(p.x, p.y) else fillPath.lineTo(p.x, p.y)
                    sumX += w.x1; sumY += w.y1
                }
                polyCenterX = sumX / solidWalls.size
                polyCenterY = sumY / solidWalls.size
                hasPolyCenter = true
                fillPath.close()
                drawPath(fillPath, color = palette.floorFill)

                val centerScr = worldToScreen(polyCenterX, polyCenterY)
                val area = project.computeAreaSqm()
                val doneCnt = project.measuredWallCount()
                val totalCnt = project.walls.size
                if (area > 0.05) {
                    textPaint.color = if (doneCnt == totalCnt && totalCnt > 0) palette.canvasDoorInt else palette.canvasInkInt
                    textPaint.textSize = 25f
                    drawContext.canvas.nativeCanvas.drawText(
                        "${String.format(Locale.US, "%.2f", area)} m²",
                        centerScr.x,
                        centerScr.y - 4f,
                        textPaint
                    )
                    textPaint.textSize = 18f
                    textPaint.color = palette.canvasInkInt
                    drawContext.canvas.nativeCanvas.drawText(
                        "ĐÃ ĐO $doneCnt/$totalCnt · CV ${String.format(Locale.US, "%.2f", project.computePerimeterM())}m",
                        centerScr.x,
                        centerScr.y + 18f,
                        textPaint
                    )
                }
            }

            // 3) Beams
            project.beams.forEach { b ->
                val isSel = b.id == selectedBeamId
                val rad = Math.toRadians(b.angleDeg.toDouble())
                val ux = (cos(rad) * (b.lengthMm / 2.0)).toFloat()
                val uy = (sin(rad) * (b.lengthMm / 2.0)).toFloat()
                val vx = (-sin(rad) * (b.widthMm / 2.0)).toFloat()
                val vy = (cos(rad) * (b.widthMm / 2.0)).toFloat()

                val p1 = worldToScreen(b.cx - ux - vx, b.cy - uy - vy)
                val p2 = worldToScreen(b.cx + ux - vx, b.cy + uy - vy)
                val p3 = worldToScreen(b.cx + ux + vx, b.cy + uy + vy)
                val p4 = worldToScreen(b.cx - ux + vx, b.cy - uy + vy)

                val bPath = Path().apply {
                    moveTo(p1.x, p1.y); lineTo(p2.x, p2.y); lineTo(p3.x, p3.y); lineTo(p4.x, p4.y); close()
                }
                drawPath(bPath, color = palette.beamFill)
                drawPath(bPath, color = palette.beamStroke, style = Stroke(width = if (isSel) 3.8f else 2.0f))
                val cScr = worldToScreen(b.cx, b.cy)
                drawCircle(palette.beamStroke, radius = if (isSel) 8f else 4.5f, center = cScr)
                textPaint.color = palette.canvasBeamInt
                textPaint.textSize = 20f
                drawContext.canvas.nativeCanvas.drawText("CD:${b.bottomHeightMm} / R:${b.widthMm}", cScr.x, cScr.y - 12f, textPaint)
            }

            // 4) SOLID WALLS — BOLDR COLOR CODING:
            //    - Measured & locked -> CRISP SOLID GREEN (palette.okAccent)
            //    - Draft unmeasured  -> Muted dashed technical stroke (~approx mm)
            //    - Selected active   -> Bold LASER RED + Anchor dot ● + Stretch arrow →
            if (solidWalls.isNotEmpty()) {
                val avgThick = solidWalls.map { it.thicknessMm }.average().toFloat()
                val wallStrokePx = (avgThick * scale).coerceIn(7f, 18f)
                val chains = groupContiguousChains(solidWalls)
                chains.forEach { chain ->
                    val isClosed = chain.size >= 3 &&
                        hypot((chain.last().x2 - chain.first().x1).toDouble(), (chain.last().y2 - chain.first().y1).toDouble()) < 30.0
                    val chainPath = Path().apply {
                        val s0 = worldToScreen(chain.first().x1, chain.first().y1)
                        moveTo(s0.x, s0.y)
                        chain.forEach { w ->
                            val e = worldToScreen(w.x2, w.y2)
                            lineTo(e.x, e.y)
                        }
                        if (isClosed) close()
                    }
                    // Base structural contour (muted for draft look)
                    drawPath(
                        path = chainPath,
                        color = palette.wallColor.copy(alpha = 0.25f),
                        style = Stroke(width = wallStrokePx, cap = StrokeCap.Square, join = StrokeJoin.Miter)
                    )
                }

                solidWalls.forEachIndexed { idx, w ->
                    val isSel = w.id == selectedWallId
                    val p1 = worldToScreen(w.x1, w.y1)
                    val p2 = worldToScreen(w.x2, w.y2)
                    val wallStroke = (w.thicknessMm * scale).coerceIn(7f, 18f)

                    when {
                        isSel -> {
                            drawLine(palette.wallSelected, p1, p2, strokeWidth = wallStroke + 3f, cap = StrokeCap.Square)
                        }
                        w.isMeasured -> {
                            // BOLDR Green Fully-Defined Wall!
                            drawLine(palette.okAccent, p1, p2, strokeWidth = wallStroke, cap = StrokeCap.Square)
                        }
                        else -> {
                            // Rough Draft Unmeasured Wall (dashed center line over ghost wall)
                            drawLine(
                                color = palette.wallColor.copy(alpha = 0.78f),
                                start = p1,
                                end = p2,
                                strokeWidth = 3.2f,
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 8f), 0f)
                            )
                        }
                    }

                    val nodeCol = when {
                        isSel -> palette.wallSelected
                        w.isMeasured -> palette.okAccent
                        else -> palette.wallColor
                    }
                    drawCircle(nodeCol, radius = 5.5f, center = p1)
                    drawCircle(nodeCol, radius = 5.5f, center = p2)

                    // On selected wall: draw clear Fixed Anchor ● and Stretch Direction Arrow →
                    if (isSel) {
                        val anchorScr = if (flipEdgeAnchor) p2 else p1
                        val moveScr = if (flipEdgeAnchor) p1 else p2
                        drawCircle(palette.canvasBg, radius = 10f, center = anchorScr)
                        drawCircle(palette.wallSelected, radius = 7f, center = anchorScr)
                        // Outward arrow marker at moving end
                        val adx = moveScr.x - anchorScr.x
                        val ady = moveScr.y - anchorScr.y
                        val alen = hypot(adx.toDouble(), ady.toDouble()).toFloat().coerceAtLeast(1f)
                        val ux = adx / alen; val uy = ady / alen
                        val tip = Offset(moveScr.x + ux * 18f, moveScr.y + uy * 18f)
                        drawLine(palette.wallSelected, moveScr, tip, strokeWidth = 3.2f)
                        val px = -uy; val py = ux
                        drawLine(palette.wallSelected, tip, Offset(tip.x - ux * 9f + px * 6f, tip.y - uy * 9f + py * 6f), strokeWidth = 2.6f)
                        drawLine(palette.wallSelected, tip, Offset(tip.x - ux * 9f - px * 6f, tip.y - uy * 9f - py * 6f), strokeWidth = 2.6f)
                    }

                    // Openings (Windows & Doors)
                    val ang = w.angleRad
                    val ux = cos(ang).toFloat(); val uy = sin(ang).toFloat()
                    val nx = -sin(ang).toFloat(); val ny = cos(ang).toFloat()

                    w.openings.forEach { op ->
                        val sWx = w.x1 + ux * op.offsetMm; val sWy = w.y1 + uy * op.offsetMm
                        val eWx = w.x1 + ux * (op.offsetMm + op.widthMm); val eWy = w.y1 + uy * (op.offsetMm + op.widthMm)
                        val opP1 = worldToScreen(sWx, sWy); val opP2 = worldToScreen(eWx, eWy)

                        if (op.type == OpeningType.WINDOW) {
                            drawLine(palette.canvasBg, opP1, opP2, strokeWidth = wallStroke + 2f)
                            drawLine(palette.windowColor, opP1, opP2, strokeWidth = 4.5f)
                            val midOp = Offset((opP1.x + opP2.x) / 2f, (opP1.y + opP2.y) / 2f)
                            textPaint.color = palette.canvasWinInt
                            textPaint.textSize = 19f
                            drawContext.canvas.nativeCanvas.drawText("CS:${op.widthMm} CB:${op.sillMm} CC:${op.heightMm}", midOp.x, midOp.y + 24f, textPaint)
                        } else {
                            drawLine(palette.canvasBg, opP1, opP2, strokeWidth = wallStroke + 2f)
                            val leafEnd = worldToScreen(sWx + nx * op.widthMm, sWy + ny * op.widthMm)
                            drawLine(palette.doorColor, opP1, leafEnd, strokeWidth = 4f)
                            drawLine(palette.doorColor.copy(alpha = 0.55f), leafEnd, opP2, strokeWidth = 1.6f)
                            val midOp = Offset((opP1.x + opP2.x) / 2f, (opP1.y + opP2.y) / 2f)
                            textPaint.color = palette.canvasDoorInt
                            textPaint.textSize = 19f
                            drawContext.canvas.nativeCanvas.drawText("CĐ:${op.widthMm} CC:${op.heightMm}", midOp.x, midOp.y + 24f, textPaint)
                        }
                    }

                    // Architectural Slash + Inline Centered DIM (matches SketchUp Model Info: Slash, Align to dim line, Centered, integer mm)
                    val sDx = p2.x - p1.x
                    val sDy = p2.y - p1.y
                    val sLen = hypot(sDx.toDouble(), sDy.toDouble()).toFloat()
                    if (sLen > 16f) {
                        val sux = sDx / sLen
                        val suy = sDy / sLen
                        var snx = -suy
                        var sny = sux
                        if (hasPolyCenter) {
                            val cScr = worldToScreen(polyCenterX, polyCenterY)
                            val mx = (p1.x + p2.x) / 2f
                            val my = (p1.y + p2.y) / 2f
                            if ((cScr.x - mx) * snx + (cScr.y - my) * sny > 0f) {
                                snx = -snx; sny = -sny
                            }
                        }
                        val offPx = (wallStroke / 2f) + 17f
                        val d1 = Offset(p1.x + snx * offPx, p1.y + sny * offPx)
                        val d2 = Offset(p2.x + snx * offPx, p2.y + sny * offPx)
                        val dimCol = when {
                            isSel -> palette.wallSelected
                            w.isMeasured -> palette.okAccent
                            else -> palette.inkMuted
                        }
                        if (w.isMeasured || isSel) {
                            // Extension lines + Dimension line + 45-deg Slash ticks
                            drawLine(dimCol.copy(alpha = 0.75f), Offset(p1.x + snx * (wallStroke / 2f + 2f), p1.y + sny * (wallStroke / 2f + 2f)), Offset(d1.x + snx * 5f, d1.y + sny * 5f), strokeWidth = 1.3f)
                            drawLine(dimCol.copy(alpha = 0.75f), Offset(p2.x + snx * (wallStroke / 2f + 2f), p2.y + sny * (wallStroke / 2f + 2f)), Offset(d2.x + snx * 5f, d2.y + sny * 5f), strokeWidth = 1.3f)
                            drawLine(dimCol, d1, d2, strokeWidth = 1.5f)
                            val slx = (sux + snx) * 0.7071f * 7.5f
                            val sly = (suy + sny) * 0.7071f * 7.5f
                            drawLine(dimCol, Offset(d1.x - slx, d1.y - sly), Offset(d1.x + slx, d1.y + sly), strokeWidth = 2.0f)
                            drawLine(dimCol, Offset(d2.x - slx, d2.y - sly), Offset(d2.x + slx, d2.y + sly), strokeWidth = 2.0f)
                        }
                        val dimMid = Offset((d1.x + d2.x) / 2f, (d1.y + d2.y) / 2f)
                        val cTag = if (w.constraint.isNotEmpty()) "[${w.constraint}] " else ""
                        val labelTxt = when {
                            w.isMeasured -> "${w.lengthMm}"
                            isSel -> "${w.lengthMm}?"
                            else -> "${cTag}~${w.lengthMm}"
                        }
                        var rotDeg = Math.toDegrees(atan2(sDy.toDouble(), sDx.toDouble())).toFloat()
                        if (rotDeg > 90f) rotDeg -= 180f
                        if (rotDeg <= -90f) rotDeg += 180f
                        textPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                        textPaint.textSize = if (w.isMeasured || isSel) 23f else 19f
                        textPaint.color = when {
                            isSel -> palette.canvasSelInt
                            w.isMeasured -> palette.canvasDoorInt
                            else -> palette.canvasInkInt
                        }
                        val tw = textPaint.measureText(labelTxt)
                        val bgPaint = Paint().apply {
                            color = android.graphics.Color.argb(
                                240,
                                (palette.canvasBg.red * 255).toInt(),
                                (palette.canvasBg.green * 255).toInt(),
                                (palette.canvasBg.blue * 255).toInt()
                            )
                            style = Paint.Style.FILL
                        }
                        val nc = drawContext.canvas.nativeCanvas
                        nc.save()
                        nc.translate(dimMid.x, dimMid.y)
                        nc.rotate(rotDeg)
                        nc.drawRect(-tw / 2f - 5f, -textPaint.textSize * 0.62f, tw / 2f + 5f, textPaint.textSize * 0.48f, bgPaint)
                        nc.drawText(labelTxt, 0f, textPaint.textSize * 0.34f, textPaint)
                        nc.restore()
                        textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    }
                }
            }

            // 5) LINE-ONLY SEGMENTS
            lineSegs.forEachIndexed { idx, l ->
                val isSel = l.id == selectedWallId
                val p1 = worldToScreen(l.x1, l.y1)
                val p2 = worldToScreen(l.x2, l.y2)
                val col = when {
                    isSel -> palette.wallSelected
                    l.isMeasured -> palette.okAccent
                    else -> palette.windowColor
                }
                drawLine(
                    color = col,
                    start = p1,
                    end = p2,
                    strokeWidth = if (isSel) 4.5f else if (l.isMeasured) 3.4f else 2.4f,
                    pathEffect = if (!l.isMeasured && !isSel) PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f) else null
                )
                drawCircle(col, radius = 4.5f, center = p1)
                drawCircle(col, radius = 4.5f, center = p2)
                val sDx = p2.x - p1.x
                val sDy = p2.y - p1.y
                val sLen = hypot(sDx.toDouble(), sDy.toDouble()).toFloat()
                if (sLen > 14f) {
                    val sux = sDx / sLen; val suy = sDy / sLen
                    val snx = -suy; val sny = sux
                    val d1 = Offset(p1.x + snx * 16f, p1.y + sny * 16f)
                    val d2 = Offset(p2.x + snx * 16f, p2.y + sny * 16f)
                    if (l.isMeasured || isSel) {
                        drawLine(col.copy(alpha = 0.7f), p1, Offset(d1.x + snx * 4f, d1.y + sny * 4f), strokeWidth = 1.2f)
                        drawLine(col.copy(alpha = 0.7f), p2, Offset(d2.x + snx * 4f, d2.y + sny * 4f), strokeWidth = 1.2f)
                        drawLine(col, d1, d2, strokeWidth = 1.3f)
                        val slx = (sux + snx) * 0.7071f * 6.5f
                        val sly = (suy + sny) * 0.7071f * 6.5f
                        drawLine(col, Offset(d1.x - slx, d1.y - sly), Offset(d1.x + slx, d1.y + sly), strokeWidth = 1.8f)
                        drawLine(col, Offset(d2.x - slx, d2.y - sly), Offset(d2.x + slx, d2.y + sly), strokeWidth = 1.8f)
                    }
                    val dimMid = Offset((d1.x + d2.x) / 2f, (d1.y + d2.y) / 2f)
                    var rotDeg = Math.toDegrees(atan2(sDy.toDouble(), sDx.toDouble())).toFloat()
                    if (rotDeg > 90f) rotDeg -= 180f
                    if (rotDeg <= -90f) rotDeg += 180f
                    textPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    textPaint.color = when {
                        isSel -> palette.canvasSelInt
                        l.isMeasured -> palette.canvasDoorInt
                        else -> palette.canvasWinInt
                    }
                    textPaint.textSize = 21f
                    val lbl = if (l.isMeasured) "${l.lengthMm}" else "~${l.lengthMm}"
                    val tw = textPaint.measureText(lbl)
                    val bgPaint = Paint().apply {
                        color = android.graphics.Color.argb(
                            240,
                            (palette.canvasBg.red * 255).toInt(),
                            (palette.canvasBg.green * 255).toInt(),
                            (palette.canvasBg.blue * 255).toInt()
                        )
                        style = Paint.Style.FILL
                    }
                    val nc = drawContext.canvas.nativeCanvas
                    nc.save()
                    nc.translate(dimMid.x, dimMid.y)
                    nc.rotate(rotDeg)
                    nc.drawRect(-tw / 2f - 4f, -textPaint.textSize * 0.6f, tw / 2f + 4f, textPaint.textSize * 0.45f, bgPaint)
                    nc.drawText(lbl, 0f, textPaint.textSize * 0.34f, textPaint)
                    nc.restore()
                    textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                }
            }

            // 6) MODE-SPECIFIC GUIDES
            if (interactionMode == CanvasInteractionMode.SKETCH) {
                val openStart = currentOpenChainStart(project.walls)
                val activePin = when {
                    openStart != null -> Offset(project.walls.last().x2, project.walls.last().y2)
                    sketchAnchorPoint != null -> sketchAnchorPoint
                    else -> null
                }
                if (activePin != null) {
                    val pScr = worldToScreen(activePin.x, activePin.y)
                    drawCircle(palette.laserAccent.copy(alpha = 0.22f), radius = 18f, center = pScr)
                    drawCircle(palette.laserAccent, radius = 7.5f, center = pScr)
                }
                // Magnetic Close-Loop target ring on Corner 1
                if (project.walls.size >= 2 && openStart != null) {
                    val s0 = worldToScreen(openStart.x, openStart.y)
                    drawCircle(
                        color = palette.okAccent,
                        radius = 22f,
                        center = s0,
                        style = Stroke(width = 2.4f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f))
                    )
                    textPaint.color = palette.canvasDoorInt
                    textPaint.textSize = 18f
                    drawContext.canvas.nativeCanvas.drawText("◎ KHÉP KÍN", s0.x, s0.y + 36f, textPaint)
                }
            } else if (interactionMode == CanvasInteractionMode.AIM) {
                // Original Tap-to-Aim direction ray
                val sScr = worldToScreen(drawStartPoint.x, drawStartPoint.y)
                val nextRad = Math.toRadians(nextWallAngleDeg.toDouble())
                val cosA = cos(nextRad).toFloat()
                val sinA = sin(nextRad).toFloat()
                val farScr = Offset(sScr.x + cosA * 900f, sScr.y - sinA * 900f)
                drawLine(
                    color = palette.laserAccent.copy(alpha = 0.35f),
                    start = sScr,
                    end = farScr,
                    strokeWidth = 1.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f), 0f)
                )
                val arrowLen = 68f
                val tipScr = Offset(sScr.x + cosA * arrowLen, sScr.y - sinA * arrowLen)
                drawCircle(palette.laserAccent, radius = 6.5f, center = sScr)
                drawLine(palette.laserAccent, sScr, tipScr, strokeWidth = 3.0f)
                val headAng1 = nextRad + Math.toRadians(150.0)
                val headAng2 = nextRad - Math.toRadians(150.0)
                val h1 = Offset(tipScr.x + cos(headAng1).toFloat() * 14f, tipScr.y - sin(headAng1).toFloat() * 14f)
                val h2 = Offset(tipScr.x + cos(headAng2).toFloat() * 14f, tipScr.y - sin(headAng2).toFloat() * 14f)
                drawLine(palette.laserAccent, tipScr, h1, strokeWidth = 2.6f)
                drawLine(palette.laserAccent, tipScr, h2, strokeWidth = 2.6f)

                textPaint.color = palette.canvasSelInt
                textPaint.textSize = 21f
                drawContext.canvas.nativeCanvas.drawText(
                    "${if (drawLineMode) "LINE" else "TƯỜNG"} ${nextWallAngleDeg.roundToInt()}°",
                    tipScr.x + cosA * 22f,
                    tipScr.y - sinA * 22f,
                    textPaint
                )
            }
        }

        // Top-left status badge
        val doneCnt = project.measuredWallCount()
        val totalCnt = project.walls.size
        val topLabel = when (interactionMode) {
            CanvasInteractionMode.SKETCH -> "BOLDR · VẼ PHÁC 2D (${if (drawLineMode) "LINE" else "TƯỜNG"})"
            CanvasInteractionMode.ASSIGN -> "BOLDR · CHỌN CẠNH ĐO ($doneCnt/$totalCnt XANH)"
            CanvasInteractionMode.AIM -> "SI-PLAN · ${if (drawLineMode) "LINE" else "TƯỜNG"} · ${nextWallAngleDeg.roundToInt()}°"
        }
        Text(
            text = topLabel,
            color = if (doneCnt == totalCnt && totalCnt > 0) palette.okAccent else palette.inkMuted,
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(6.dp)
                .background(palette.canvasBg.copy(alpha = 0.88f))
                .padding(horizontal = 5.dp, vertical = 2.dp)
        )

        // Top-right Zoom & Fit
        Row(
            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            MicroIndexTag("+", false, palette) { scale = (scale * 1.25f).coerceAtMost(0.60f) }
            MicroIndexTag("-", false, palette) { scale = (scale * 0.8f).coerceAtLeast(0.008f) }
            MicroIndexTag("FIT", false, palette) { fitToView() }
        }

        // Bottom-left visual touch hint
        val hintText = when {
            selectedBeamId != null -> "[DẦM] KÉO DI CHUYỂN · XOAY BÊN DƯỚI"
            selectedWallId != null -> "[● CẠNH ĐANG CHỌN] BẤM THƯỚC LASER ĐỂ GÁN SỐ ĐO NGAY"
            interactionMode == CanvasInteractionMode.SKETCH ->
                if (project.walls.isEmpty() && sketchAnchorPoint == null) "CHẠM LÊN LƯỚI ĐỂ ĐẶT GÓC ĐẦU · HOẶC BẤM [▭ HCN]"
                else "CHẠM GÓC TIẾP THEO (TỰ THẲNG H/V) · CHẠM ◎ ĐỂ KHÉP KÍN"
            interactionMode == CanvasInteractionMode.ASSIGN -> "CHẠM VÀO CẠNH BẤT KỲ → BẤM ĐO TRÊN THƯỚC LASER (XANH = XONG)"
            else -> "CHẠM LÊN BẢN VẼ ĐỂ CHỈ HƯỚNG ĐO TIẾP THEO → BẤM THƯỚC"
        }
        Text(
            text = hintText,
            color = if (selectedWallId != null) palette.laserAccent else palette.inkMuted,
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(6.dp)
                .background(palette.canvasBg.copy(alpha = 0.90f))
                .border(1.dp, if (selectedWallId != null) palette.laserAccent else palette.border)
                .padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

private fun groupContiguousChains(walls: List<WallSegment>): List<List<WallSegment>> {
    val chains = mutableListOf<MutableList<WallSegment>>()
    for (w in walls) {
        val lastChain = chains.lastOrNull()
        if (lastChain != null) {
            val prev = lastChain.last()
            if (hypot((w.x1 - prev.x2).toDouble(), (w.y1 - prev.y2).toDouble()) < 30.0) {
                lastChain.add(w)
                continue
            }
        }
        chains.add(mutableListOf(w))
    }
    return chains
}

private fun distPointToSegment(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
    val dx = x2 - x1
    val dy = y2 - y1
    val lenSq = dx * dx + dy * dy
    if (lenSq < 1e-4f) return hypot((px - x1).toDouble(), (py - y1).toDouble()).toFloat()
    val t = (((px - x1) * dx + (py - y1) * dy) / lenSq).coerceIn(0f, 1f)
    return hypot((px - (x1 + t * dx)).toDouble(), (py - (y1 + t * dy)).toDouble()).toFloat()
}
