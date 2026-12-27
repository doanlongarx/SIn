package com.longapp.nf274slaser

import java.util.Locale
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

object FloorPlanExporters {

    /**
     * Generates a self-contained SketchUp Ruby (.rb) script in either "3d" or "2d" mode.
     * Unified clean groups:
     *   - SIn_Tuong  (1 continuous mitered wall group, openings punched cleanly)
     *   - SIn_San    (1 continuous floor group)
     *   - SIn_Tran   (1 continuous ceiling group at Z = CT in 3D mode)
     *   - SIn_Dam    (1 beams group at Z = CD..CT)
     *   - SIn_Lines  (1 line-only group)
     *   - SIn_Cua    (1 window glass / door swing symbols group)
     *   - SIn_GhiChu (1 dimension text annotations group)
     */
    fun generateSketchUpRuby(project: FloorPlanProject, mode: String = "3d"): String {
        val payload = project.toJson().apply { put("exportMode", mode.lowercase()) }
        val jsonEscaped = payload.toString()
            .replace("\\", "\\\\")
            .replace("'", "\\'")
        return """
# SIn — SketchUp ${mode.uppercase()} Generator (${project.name})
# Nhóm chuẩn: SIn_Tuong (liền mạch) · SIn_San · SIn_Tran · SIn_Dam · SIn_Lines
require 'sketchup.rb'
require 'json'

plan = JSON.parse('$jsonEscaped')
if defined?(SInLaserPlugin) && SInLaserPlugin.respond_to?(:build_floorplan)
  SInLaserPlugin.build_floorplan(plan)
else
  # Standalone fallback (no plugin required)
  def sin_intersect_2d(p1, d1, p2, d2)
    cross = d1[0] * d2[1] - d1[1] * d2[0]
    return nil if cross.abs < 1e-6
    t = ((p2[0] - p1[0]) * d2[1] - (p2[1] - p1[1]) * d2[0]) / cross
    [p1[0] + d1[0] * t, p1[1] + d1[1] * t]
  end

  def sin_chain_walls(walls)
    chains = []
    cur = []
    walls.each do |w|
      if cur.empty?
        cur = [w]
      else
        prev = cur.last
        if Math.hypot(w['x1'].to_f - prev['x2'].to_f, w['y1'].to_f - prev['y2'].to_f) < 15.0
          cur << w
        else
          chains << cur
          cur = [w]
        end
      end
    end
    chains << cur unless cur.empty?
    chains
  end

  model = Sketchup.active_model
  u = model.options['UnitsOptions']
  if u
    u['LengthFormat']         = Length::Decimal
    u['LengthUnit']           = Length::Millimeter
    u['LengthPrecision']      = 0
    u['AreaUnit']             = defined?(Length::SquareMeter) ? Length::SquareMeter : 4
    u['AreaPrecision']        = 2
    u['VolumeUnit']           = defined?(Length::CubicMeter) ? Length::CubicMeter : 4
    u['VolumePrecision']      = 2
    u['LengthSnapEnabled']    = true
    u['LengthSnapLength']     = 1.mm
    u['SuppressUnitsDisplay'] = true
    u['AnglePrecision']       = 1
    u['AngleSnapEnabled']     = true
    u['SnapAngle']            = 15.0
  end
  mat_dim = model.materials['SIn_DimInk'] || model.materials.add('SIn_DimInk')
  mat_dim.color = Sketchup::Color.new(51, 51, 51)
  sin_style_dim = lambda do |d|
    next unless d && d.valid?
    d.arrow_type = Sketchup::Dimension::ARROW_SLASH if defined?(Sketchup::Dimension::ARROW_SLASH)
    d.has_aligned_text = true if d.respond_to?(:has_aligned_text=)
    d.aligned_text_position = Sketchup::DimensionLinear::ALIGNED_TEXT_CENTER if d.respond_to?(:aligned_text_position=) && defined?(Sketchup::DimensionLinear::ALIGNED_TEXT_CENTER)
    d.text_position = Sketchup::DimensionLinear::TEXT_CENTERED if d.respond_to?(:text_position=) && defined?(Sketchup::DimensionLinear::TEXT_CENTERED)
    d.material = mat_dim
  end

  is_3d = (plan['exportMode'] || '3d').to_s.downcase != '2d'
  ct = (plan['ceilingHeightMm'] || 3000).to_f
  ct = 3000.0 if ct < 100.0
  all_segs = plan['walls'] || []
  solid_walls = all_segs.reject { |w| w['isLineOnly'] }
  line_segs = all_segs.select { |w| w['isLineOnly'] }
  beams = plan['beams'] || []

  model.start_operation("SIn ${mode.uppercase()}: #{plan['name']}", true)
  root = model.active_entities.add_group
  root.name = "SIn_#{plan['name']}_#{is_3d ? '3D' : '2D'}"

  grp_wall  = root.entities.add_group; grp_wall.name  = 'SIn_Tuong'
  grp_floor = root.entities.add_group; grp_floor.name = 'SIn_San'
  grp_ceil  = is_3d ? root.entities.add_group : nil; grp_ceil.name = 'SIn_Tran' if grp_ceil
  grp_beam  = root.entities.add_group; grp_beam.name  = 'SIn_Dam'
  grp_lines = root.entities.add_group; grp_lines.name = 'SIn_Lines'
  grp_dim   = root.entities.add_group; grp_dim.name   = 'SIn_Dim'
  grp_notes = root.entities.add_group; grp_notes.name = 'SIn_GhiChu'

  # 1) Line-only segments + Slash/Centered DIMs
  line_segs.each do |l|
    lp1 = Geom::Point3d.new(l['x1'].to_f.mm, l['y1'].to_f.mm, 0)
    lp2 = Geom::Point3d.new(l['x2'].to_f.mm, l['y2'].to_f.mm, 0)
    grp_lines.entities.add_line(lp1, lp2)
    llen = Math.hypot(l['x2'].to_f - l['x1'].to_f, l['y2'].to_f - l['y1'].to_f)
    if llen > 5.0
      ux = (l['x2'].to_f - l['x1'].to_f) / llen; uy = (l['y2'].to_f - l['y1'].to_f) / llen
      sin_style_dim.call(grp_dim.entities.add_dimension_linear(lp1, lp2, Geom::Vector3d.new((-uy * 115.0).mm, (ux * 115.0).mm, 0)))
    end
  end

  # 2) Continuous mitered wall chains -> 1 unified SIn_Tuong group + SIn_San + SIn_Tran
  sin_chain_walls(solid_walls).each do |chain|
    next if chain.empty?
    closed = chain.length >= 3 && Math.hypot(chain.last['x2'].to_f - chain.first['x1'].to_f, chain.last['y2'].to_f - chain.first['y1'].to_f) < 20.0
    pts = chain.map { |w| [w['x1'].to_f, w['y1'].to_f] }
    pts << [chain.last['x2'].to_f, chain.last['y2'].to_f] unless closed

    # Determine outward normal sign (+1 right of edge for CCW, -1 left for CW)
    sign = 1.0
    if closed
      area2 = 0.0
      pts.each_with_index { |p, i| q = pts[(i + 1) % pts.length]; area2 += (p[0] * q[1] - q[0] * p[1]) }
      sign = area2 >= 0 ? 1.0 : -1.0
    end

    off_lines = chain.map do |w|
      dx = w['x2'].to_f - w['x1'].to_f; dy = w['y2'].to_f - w['y1'].to_f
      len = [Math.hypot(dx, dy), 1e-3].max
      t = (w['thicknessMm'] || 110).to_f; t = 110.0 if t < 20.0
      nx = sign * (dy / len) * t; ny = sign * (-dx / len) * t
      [[w['x1'].to_f + nx, w['y1'].to_f + ny], [dx / len, dy / len], t]
    end

    outer = []
    if closed
      n = chain.length
      n.times do |i|
        l_prev = off_lines[(i - 1) % n]
        l_curr = off_lines[i]
        pt = sin_intersect_2d(l_prev[0], l_prev[1], l_curr[0], l_curr[1]) || l_curr[0]
        outer << pt
      end
      in_3d = pts.map { |p| Geom::Point3d.new(p[0].mm, p[1].mm, 0) }
      out_3d = outer.map { |p| Geom::Point3d.new(p[0].mm, p[1].mm, 0) }

      # Floor & Ceiling (1 continuous group each)
      ff = grp_floor.entities.add_face(in_3d)
      ff.reverse! if ff && ff.normal.z < 0
      if grp_ceil
        cf = grp_ceil.entities.add_face(pts.map { |p| Geom::Point3d.new(p[0].mm, p[1].mm, ct.mm) })
        cf.reverse! if cf && cf.normal.z > 0
      end

      # Unified continuous wall ring
      of = grp_wall.entities.add_face(out_3d)
      inf = grp_wall.entities.add_face(in_3d)
      inf.erase! if inf && inf.valid?
      if is_3d && of && of.valid?
        of.reverse! if of.normal.z < 0
        of.pushpull(ct.mm)
      end
    else
      m = chain.length
      outer << off_lines.first[0]
      (1...m).each do |i|
        pt = sin_intersect_2d(off_lines[i - 1][0], off_lines[i - 1][1], off_lines[i][0], off_lines[i][1]) || off_lines[i][0]
        outer << pt
      end
      last_w = chain.last
      last_l = off_lines.last
      end_dx = last_w['x2'].to_f - last_w['x1'].to_f; end_dy = last_w['y2'].to_f - last_w['y1'].to_f
      outer << [last_l[0][0] + end_dx, last_l[0][1] + end_dy]
      ribbon = pts.map { |p| Geom::Point3d.new(p[0].mm, p[1].mm, 0) } + outer.reverse.map { |p| Geom::Point3d.new(p[0].mm, p[1].mm, 0) }
      wf = grp_wall.entities.add_face(ribbon)
      if is_3d && wf && wf.valid?
        wf.reverse! if wf.normal.z < 0
        wf.pushpull(ct.mm)
      end
    end

    # Native Slash + Inline Centered DIMs for every wall
    chain.each_with_index do |w, wi|
      dx = w['x2'].to_f - w['x1'].to_f; dy = w['y2'].to_f - w['y1'].to_f
      len = Math.hypot(dx, dy); next if len < 5.0
      t = off_lines[wi][2]
      nx = sign * (dy / len) * (t + 115.0); ny = sign * (-dx / len) * (t + 115.0)
      sin_style_dim.call(grp_dim.entities.add_dimension_linear(
        Geom::Point3d.new(w['x1'].to_f.mm, w['y1'].to_f.mm, 0),
        Geom::Point3d.new(w['x2'].to_f.mm, w['y2'].to_f.mm, 0),
        Geom::Vector3d.new(nx.mm, ny.mm, 0)
      ))
    end
  end

  # 3) Beams (1 group SIn_Dam)
  beams.each do |b|
    hl = (b['lengthMm'].to_f / 2.0).mm; hw = (b['widthMm'].to_f / 2.0).mm
    cd = b['bottomHeightMm'].to_f; bh = [ct - cd, 100.0].max
    z0 = is_3d ? cd.mm : 0.mm
    pts = [[-hl,-hw,z0], [hl,-hw,z0], [hl,hw,z0], [-hl,hw,z0]]
    tr = Geom::Transformation.translation([b['cx'].to_f.mm, b['cy'].to_f.mm, 0]) *
         Geom::Transformation.rotation([0,0,0], [0,0,1], b['angleDeg'].to_f.degrees)
    wpts = pts.map { |pt| Geom::Point3d.new(pt).transform(tr) }
    bf = grp_beam.entities.add_face(wpts)
    if is_3d && bf && bf.valid?
      bf.reverse! if bf.normal.z < 0
      bf.pushpull(bh.mm)
    end
  end

  grp_notes.entities.add_text("CT: #{ct.round(0)} mm", [0, 0, is_3d ? ct.mm : 0])
  model.commit_operation
  model.active_view.zoom(root)
end
        """.trimIndent()
    }

    fun generateDxf(project: FloorPlanProject): String {
        val sb = StringBuilder()
        fun addLine(layer: String, x1: Double, y1: Double, x2: Double, y2: Double, color: Int) {
            sb.append("0\nLINE\n8\n$layer\n62\n$color\n")
            sb.append("10\n${fmt(x1)}\n20\n${fmt(y1)}\n30\n0.0\n")
            sb.append("11\n${fmt(x2)}\n21\n${fmt(y2)}\n31\n0.0\n")
        }
        fun addText(layer: String, x: Double, y: Double, text: String, height: Double = 110.0, color: Int = 7) {
            sb.append("0\nTEXT\n8\n$layer\n62\n$color\n")
            sb.append("10\n${fmt(x)}\n20\n${fmt(y)}\n30\n0.0\n")
            sb.append("40\n${fmt(height)}\n1\n$text\n")
        }

        sb.append("0\nSECTION\n2\nHEADER\n9\n\$INSUNITS\n70\n4\n0\nENDSEC\n")
        sb.append("0\nSECTION\n2\nENTITIES\n")
        addText("SIN_TEXT", 0.0, -350.0, "SIn: ${project.name} | CT=${project.ceilingHeightMm}mm", 140.0, 4)

        project.walls.forEachIndexed { idx, w ->
            val x1 = w.x1.toDouble(); val y1 = w.y1.toDouble()
            val x2 = w.x2.toDouble(); val y2 = w.y2.toDouble()
            if (w.isLineOnly) {
                addLine("SIN_LINE", x1, y1, x2, y2, 6)
                addText("SIN_TEXT", (x1 + x2) / 2.0, (y1 + y2) / 2.0 + 110.0, "L${idx + 1}:${w.lengthMm}", 90.0, 6)
            } else {
                val ang = w.angleRad
                val nx = -sin(ang) * w.thicknessMm
                val ny = cos(ang) * w.thicknessMm
                addLine("SIN_WALL", x1, y1, x2, y2, 7)
                addLine("SIN_WALL", x1 + nx, y1 + ny, x2 + nx, y2 + ny, 7)
                addText("SIN_TEXT", (x1 + x2) / 2.0, (y1 + y2) / 2.0 + 140.0, "W${idx + 1}:${w.lengthMm}", 100.0, 7)

                val ux = cos(ang); val uy = sin(ang)
                w.openings.forEach { op ->
                    val sx = x1 + ux * op.offsetMm; val sy = y1 + uy * op.offsetMm
                    val ex = x1 + ux * (op.offsetMm + op.widthMm); val ey = y1 + uy * (op.offsetMm + op.widthMm)
                    if (op.type == OpeningType.WINDOW) {
                        addLine("SIN_WINDOW", sx, sy, ex, ey, 4)
                        addLine("SIN_WINDOW", sx + nx, sy + ny, ex + nx, ey + ny, 4)
                        addText("SIN_TEXT", (sx + ex) / 2.0, (sy + ey) / 2.0 - 140.0, "CS ${op.widthMm} CB:${op.sillMm} CC:${op.heightMm}", 85.0, 4)
                    } else {
                        addLine("SIN_DOOR", sx, sy, sx + nx, sy + ny, 3)
                        addLine("SIN_DOOR", ex, ey, ex + nx, ey + ny, 3)
                        addLine("SIN_DOOR", sx, sy, sx - sin(ang) * op.widthMm, sy + cos(ang) * op.widthMm, 3)
                        addText("SIN_TEXT", (sx + ex) / 2.0, (sy + ey) / 2.0 - 140.0, "CDi ${op.widthMm} CC:${op.heightMm}", 85.0, 3)
                    }
                }
            }
        }

        project.beams.forEachIndexed { idx, b ->
            val rad = Math.toRadians(b.angleDeg.toDouble())
            val ux = cos(rad) * (b.lengthMm / 2.0); val uy = sin(rad) * (b.lengthMm / 2.0)
            val vx = -sin(rad) * (b.widthMm / 2.0); val vy = cos(rad) * (b.widthMm / 2.0)
            val c1x = b.cx - ux - vx; val c1y = b.cy - uy - vy
            val c2x = b.cx + ux - vx; val c2y = b.cy + uy - vy
            val c3x = b.cx + ux + vx; val c3y = b.cy + uy + vy
            val c4x = b.cx - ux + vx; val c4y = b.cy - uy + vy
            addLine("SIN_BEAM", c1x, c1y, c2x, c2y, 2)
            addLine("SIN_BEAM", c2x, c2y, c3x, c3y, 2)
            addLine("SIN_BEAM", c3x, c3y, c4x, c4y, 2)
            addLine("SIN_BEAM", c4x, c4y, c1x, c1y, 2)
            addText("SIN_TEXT", b.cx.toDouble(), b.cy.toDouble(), "Dam${idx + 1} CD:${b.bottomHeightMm} R:${b.widthMm}", 95.0, 2)
        }

        sb.append("0\nENDSEC\n0\nEOF\n")
        return sb.toString()
    }

    fun generateCsv(project: FloorPlanProject): String {
        val sb = StringBuilder("\uFEFF")
        sb.append("DuAn,HangMuc,ThongSo,GiaTri_mm,GiaTri_m,GhiChu\n")
        sb.append("\"${project.name}\",Tran,CT (Cao tran),${project.ceilingHeightMm},${fmtM(project.ceilingHeightMm)},Cao tu dat toi tran\n")
        project.walls.forEachIndexed { idx, w ->
            val kind = if (w.isLineOnly) "Net Line ${idx + 1}" else "Tuong ${idx + 1}"
            sb.append("\"${project.name}\",$kind,Chieu dai,${w.lengthMm},${fmtM(w.lengthMm)},${if (w.isLineOnly) "Line 2D" else "Day ${w.thicknessMm}mm"}\n")
            w.openings.forEachIndexed { oIdx, op ->
                if (op.type == OpeningType.WINDOW) {
                    sb.append("\"${project.name}\",$kind - Cua so ${oIdx + 1},Rong,${op.widthMm},${fmtM(op.widthMm)},CB=${op.sillMm}mm | CC=${op.heightMm}mm | Cach goc=${op.offsetMm}mm\n")
                } else {
                    sb.append("\"${project.name}\",$kind - Cua di ${oIdx + 1},Rong,${op.widthMm},${fmtM(op.widthMm)},CC=${op.heightMm}mm | Cach goc=${op.offsetMm}mm\n")
                }
            }
        }
        project.beams.forEachIndexed { idx, b ->
            sb.append("\"${project.name}\",Dam ${idx + 1},CD (Cao day dam),${b.bottomHeightMm},${fmtM(b.bottomHeightMm)},Rong=${b.widthMm}mm | Dai=${b.lengthMm}mm | Goc=${b.angleDeg.roundToInt()} deg\n")
        }
        return sb.toString()
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)
    private fun fmtM(mm: Int): String = String.format(Locale.US, "%.3f", mm / 1000.0)
}
