# SIn v4.2.1 — All-in-One SketchUp 2025 Plugin (Project-Based Backup & Bidirectional Android Sync + Global Shortcuts + Locked NF-274S Engine)
require 'sketchup.rb'
require 'json'
require 'socket'
require 'set'

module SInLaserPlugin
  PLUGIN_DIR = File.dirname(__FILE__)
  SERVICE_EXE = File.join(PLUGIN_DIR, 'bin', 'nf274s_ble_service.exe')
  SERVICE_PORT = 47835

  @dialog = nil
  @cursor_pt = Geom::Point3d.new(0, 0, 0)
  @chain_pts = [Geom::Point3d.new(0, 0, 0)]
  @service_started_by_us = false
  @edge_flip_anchor = false
  @sel_observer = nil
  @observed_model = nil

  def self.service_alive?
    s = TCPSocket.new('127.0.0.1', SERVICE_PORT)
    s.close
    true
  rescue StandardError
    false
  end

  def self.ensure_service_running
    return true if service_alive?
    return false unless File.exist?(SERVICE_EXE)
    begin
      pid = Process.spawn(SERVICE_EXE, '--parent-pid', Process.pid.to_s)
      Process.detach(pid)
      @service_started_by_us = true
      true
    rescue StandardError => e
      puts "[SIn] Không khởi chạy được dịch vụ BLE: #{e.message}"
      false
    end
  end

  def self.stop_service_if_owned
    return unless @service_started_by_us
    begin
      s = TCPSocket.new('127.0.0.1', SERVICE_PORT)
      body = '{"cmd":"shutdown"}'
      req = "POST /api/command HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: #{body.bytesize}\r\nConnection: close\r\n\r\n#{body}"
      s.write(req)
      s.close
    rescue StandardError
    end
  end

  class QuitObserver < Sketchup::AppObserver
    def onQuit
      SInLaserPlugin.stop_service_if_owned
    end

    def onNewModel(model)
      SInLaserPlugin.attach_selection_observer(model)
      SInLaserPlugin.apply_sin_units_and_dim_defaults(model)
    end

    def onOpenModel(model)
      SInLaserPlugin.attach_selection_observer(model)
    end
  end

  def self.focus_sketchup_viewport
    if Sketchup.respond_to?(:focus)
      Sketchup.focus
      UI.start_timer(0.05, false) do
        begin
          Sketchup.focus
          m = Sketchup.active_model
          m.active_view.invalidate if m && m.active_view
        rescue StandardError
        end
      end
    end
  rescue StandardError
  end

  def self.new_survey_file
    @cursor_pt = Geom::Point3d.new(0, 0, 0)
    @chain_pts = [Geom::Point3d.new(0, 0, 0)]
    @edge_flip_anchor = false
    Sketchup.file_new
    UI.start_timer(0.18, false) do
      begin
        m = Sketchup.active_model
        if m
          attach_selection_observer(m)
          apply_sin_units_and_dim_defaults(m)
          m.active_view.camera.perspective = false
          Sketchup.send_action('viewTop:')
          m.active_view.invalidate
          focus_sketchup_viewport
        end
      rescue StandardError
      end
    end
    update_dialog_status('✓ ĐÃ TẠO HỒ SƠ BẢN VẼ MỚI (2D · MM)')
  rescue StandardError => e
    update_dialog_status("ERR HỒ SƠ MỚI: #{e.message}")
  end

  class DraftSelectionObserver < Sketchup::SelectionObserver
    def onSelectionBulkChange(_selection)
      SInLaserPlugin.notify_edge_selection
    end

    def onSelectionCleared(_selection)
      SInLaserPlugin.notify_edge_selection
    end

    def onSelectionAdded(_selection, _entity)
      SInLaserPlugin.notify_edge_selection
    end

    def onSelectionRemoved(_selection, _entity)
      SInLaserPlugin.notify_edge_selection
    end
  end

  def self.attach_selection_observer(model = Sketchup.active_model)
    return unless model
    @sel_observer ||= DraftSelectionObserver.new
    if @observed_model && @observed_model != model
      begin
        @observed_model.selection.remove_observer(@sel_observer)
      rescue StandardError
      end
    end
    begin
      model.selection.remove_observer(@sel_observer)
    rescue StandardError
    end
    model.selection.add_observer(@sel_observer)
    @observed_model = model
    notify_edge_selection
  end

  def self.selected_single_edge
    model = Sketchup.active_model
    return nil unless model
    sel = model.selection
    return nil unless sel.length == 1 && sel.first.is_a?(Sketchup::Edge) && sel.first.valid?
    sel.first
  end

  def self.resolve_edge_vertices(edge)
    v1 = edge.start
    v2 = edge.end
    # Prefer anchoring the vertex connected to already-measured edges so measured walls stay locked
    v1_locked = v1.edges.any? { |e| e != edge && e.get_attribute('SInDraft', 'measured', false) }
    v2_locked = v2.edges.any? { |e| e != edge && e.get_attribute('SInDraft', 'measured', false) }
    anchor_v, move_v = if v2_locked && !v1_locked
                         [v2, v1]
                       else
                         [v1, v2]
                       end
    @edge_flip_anchor ? [move_v, anchor_v] : [anchor_v, move_v]
  end

  def self.notify_edge_selection
    return unless @dialog && @dialog.visible?
    edge = selected_single_edge
    if edge
      anchor_v, move_v = resolve_edge_vertices(edge)
      p1 = anchor_v.position
      p2 = move_v.position
      len_mm = edge.length.to_mm.round(0)
      ang_deg = (Math.atan2(p2.y - p1.y, p2.x - p1.x) * 180.0 / Math::PI).round(1)
      measured = edge.get_attribute('SInDraft', 'measured', false) ? true : false
      conn = edge.all_connected.grep(Sketchup::Edge)
      done_cnt = conn.count { |e| e.get_attribute('SInDraft', 'measured', false) }
      info = {
        hasEdge: true,
        lenMm: len_mm,
        angleDeg: ang_deg,
        measured: measured,
        doneCount: done_cnt,
        totalCount: conn.length,
        flipped: @edge_flip_anchor
      }
    else
      @edge_flip_anchor = false
      info = { hasEdge: false }
    end
    @dialog.execute_script("if(window.onEdgeSelection) window.onEdgeSelection(#{info.to_json});")
    UI.start_timer(0.0, false) do
      begin
        m = Sketchup.active_model
        m.active_view.invalidate if m && m.active_view
      rescue StandardError
      end
    end
  rescue StandardError
  end

  def self.start_draft_2d_tool(tool_kind = 'line')
    model = Sketchup.active_model
    return unless model
    apply_sin_units_and_dim_defaults(model)
    view = model.active_view
    cam = view.camera
    if tool_kind == 'line' || tool_kind == 'rect'
      cam.perspective = false
      Sketchup.send_action('viewTop:')
      Sketchup.send_action(tool_kind == 'rect' ? 'selectRectangleTool:' : 'selectLineTool:')
      update_dialog_status(tool_kind == 'rect' ? 'DRAFT 2D: KÉO VẼ HCN PHÁC THẢO → CLICK CẠNH ĐỂ ĐO' : 'DRAFT 2D: VẼ PHÁC CÁC CẠNH → CLICK CẠNH ĐỂ ĐO')
    elsif tool_kind == 'select'
      Sketchup.send_action('selectSelectionTool:')
      update_dialog_status('CHỌN 1 CẠNH (CLICK 1 LẦN HIỆN XANH) RỒI BẤM ĐO TRÊN THƯỚC LASER')
    end
    view.invalidate
    focus_sketchup_viewport
  end

  def self.flip_selected_edge_anchor
    @edge_flip_anchor = !@edge_flip_anchor
    notify_edge_selection
    update_dialog_status(@edge_flip_anchor ? 'ĐÃ ĐẢO ĐẦU CỐ ĐỊNH CẠNH (←)' : 'ĐẦU CỐ ĐỊNH MẶC ĐỊNH (→)')
    focus_sketchup_viewport
  end

  def self.reset_draft_measured_flags
    model = Sketchup.active_model
    return unless model
    edge = selected_single_edge
    targets = edge ? edge.all_connected.grep(Sketchup::Edge) : model.active_entities.grep(Sketchup::Edge)
    model.start_operation('SIn Xóa đánh dấu cạnh đã đo', true)
    targets.each do |e|
      e.delete_attribute('SInDraft', 'measured')
      e.delete_attribute('SInDraft', 'measured_mm')
    end
    model.commit_operation
    notify_edge_selection
    update_dialog_status('ĐÃ XÓA TRẠNG THÁI ĐÃ ĐO — LẦN ĐO TỚI SẼ TỰ SCALE LẠI')
    focus_sketchup_viewport
  end

  def self.apply_sin_units_and_dim_defaults(model = Sketchup.active_model)
    return unless model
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
      u['SuppressUnitsDisplay'] = true # [ ] Display units format -> hiển thị số nguyên 9542, không kèm 'mm'
      u['AnglePrecision']       = 1    # 0.0
      u['AngleSnapEnabled']     = true
      u['SnapAngle']            = 15.0
    end
    ro = model.rendering_options
    ro['DisplayDims'] = true if ro && ro.key?('DisplayDims')
  rescue StandardError
  end

  def self.style_sin_dimension(dim, model = Sketchup.active_model)
    return unless dim && dim.valid?
    dim.arrow_type = Sketchup::Dimension::ARROW_SLASH if defined?(Sketchup::Dimension::ARROW_SLASH)
    dim.has_aligned_text = true if dim.respond_to?(:has_aligned_text=)
    if dim.respond_to?(:aligned_text_position=) && defined?(Sketchup::DimensionLinear::ALIGNED_TEXT_CENTER)
      dim.aligned_text_position = Sketchup::DimensionLinear::ALIGNED_TEXT_CENTER
    end
    if dim.respond_to?(:text_position=) && defined?(Sketchup::DimensionLinear::TEXT_CENTERED)
      dim.text_position = Sketchup::DimensionLinear::TEXT_CENTERED
    end
    if model
      mat = model.materials['SIn_DimInk'] || model.materials.add('SIn_DimInk')
      mat.color = Sketchup::Color.new(51, 51, 51)
      dim.material = mat
    end
  rescue StandardError
  end

  def self.apply_dim_style_to_all_model
    model = Sketchup.active_model
    return unless model
    model.start_operation('SIn Áp dụng chuẩn DIM & Units', true)
    apply_sin_units_and_dim_defaults(model)
    cnt = 0
    restyle = lambda do |ents|
      ents.each do |e|
        if e.is_a?(Sketchup::DimensionLinear)
          style_sin_dimension(e, model)
          cnt += 1
        elsif e.is_a?(Sketchup::Group)
          restyle.call(e.entities)
        elsif e.is_a?(Sketchup::ComponentInstance)
          restyle.call(e.definition.entities)
        end
      end
    end
    restyle.call(model.entities)
    model.commit_operation
    model.active_view.invalidate
    update_dialog_status("✓ CHUẨN UNITS (MM·0·KHÔNG ĐUÔI) + SLASH/CENTERED (#{cnt} DIM)")
    focus_sketchup_viewport
  rescue StandardError => e
    model.abort_operation
    update_dialog_status("ERR DIM: #{e.message}")
  end

  def self.upsert_edge_dimension(ents, edge, anchor_v, move_v, offset_mm = 115.0)
    model = Sketchup.active_model
    apply_sin_units_and_dim_defaults(model)
    pid = edge.persistent_id
    ents.grep(Sketchup::DimensionLinear).each do |d|
      d.erase! if d.valid? && d.get_attribute('SInDraft', 'edge_pid') == pid
    end
    p1 = anchor_v.position
    p2 = move_v.position
    u = p1.vector_to(p2)
    return if u.length < 0.01
    u.normalize!
    perp = Geom::Vector3d.new(-u.y, u.x, 0)
    perp = Geom::Vector3d.new(0, 1, 0) if perp.length < 0.01
    perp.normalize!
    # Push DIM cleanly outward away from attached room face if edge bounds a single face
    if edge.respond_to?(:faces) && edge.faces.length == 1
      f = edge.faces.first
      mid = Geom.linear_combination(0.5, p1, 0.5, p2)
      fc = f.bounds.center
      to_in = mid.vector_to(fc)
      perp.reverse! if (to_in % perp) > 0
    end
    perp.length = offset_mm.mm
    dim = ents.add_dimension_linear(anchor_v, move_v, perp)
    if dim
      dim.set_attribute('SInDraft', 'edge_pid', pid)
      style_sin_dimension(dim, model)
    end
  rescue StandardError
  end

  def self.apply_edge_measure(mm_val, keep_ortho = true, auto_scale_first = true, auto_dim = true, auto_next = false)
    mm = mm_val.to_f
    return if mm < 10.0
    edge = selected_single_edge
    unless edge
      update_dialog_status('HÃY CLICK CHỌN 1 CẠNH TRÊN SKETCHUP TRƯỚC!')
      return
    end

    model = Sketchup.active_model
    ents = edge.parent.entities
    anchor_v, move_v = resolve_edge_vertices(edge)
    old_len = edge.length
    new_len = mm.mm
    return if old_len < 0.001

    connected_all = edge.all_connected
    connected_edges = connected_all.grep(Sketchup::Edge)
    any_measured = connected_edges.any? { |e| e.get_attribute('SInDraft', 'measured', false) }

    model.start_operation("SIn Gán cạnh #{mm.round(0)}mm", true)
    begin
      if auto_scale_first && !any_measured && connected_edges.length >= 2
        ratio = new_len / old_len
        if (ratio - 1.0).abs > 1e-4
          scale_targets = connected_all.select { |e| e.is_a?(Sketchup::Edge) || e.is_a?(Sketchup::Face) }
          tr = Geom::Transformation.scaling(anchor_v.position, ratio)
          ents.transform_entities(tr, scale_targets)
        end
        action_tag = "SCALE TOÀN BẢN VẼ · CẠNH = #{mm.round(0)} MM"
      else
        diff = new_len - old_len
        if diff.abs > 0.0005
          u = anchor_v.position.vector_to(move_v.position).normalize
          delta_vec = u.clone
          delta_vec.length = diff.abs
          delta_vec.reverse! if diff < 0

          # 1) Check if edge is a bridge (open chain) via BFS from move_v without crossing edge
          visited_open = Set.new([move_v])
          q_open = [move_v]
          touches_anchor = false
          until q_open.empty?
            v = q_open.shift
            v.edges.each do |e2|
              next if e2 == edge
              ov = e2.other_vertex(v)
              if ov == anchor_v
                touches_anchor = true
                break
              end
              unless visited_open.include?(ov)
                visited_open.add(ov)
                q_open << ov
              end
            end
            break if touches_anchor
          end

          if !touches_anchor
            move_verts = visited_open.to_a
          elsif keep_ortho
            # Closed loop with 90-degree H/V constraint preservation:
            # propagate shift across edges perpendicular to target edge (keeps rectangles & L-shapes square!)
            mset = Set.new([move_v])
            q = [move_v]
            until q.empty?
              v = q.shift
              v.edges.each do |e2|
                next if e2 == edge
                ov = e2.other_vertex(v)
                next if ov == anchor_v || mset.include?(ov)
                e2_vec = v.position.vector_to(ov.position)
                next if e2_vec.length < 0.001
                e2_vec.normalize!
                # Perpendicular within ~5 degrees
                if (e2_vec % u).abs < 0.087
                  mset.add(ov)
                  q << ov
                end
              end
            end
            move_verts = mset.to_a
          else
            move_verts = [move_v]
          end

          ents.transform_by_vectors(move_verts, Array.new(move_verts.length, delta_vec))
        end
        action_tag = "CẠNH = #{mm.round(0)} MM" + (keep_ortho ? ' [GIỮ 90°]' : '')
      end

      if edge.valid?
        edge.set_attribute('SInDraft', 'measured', true)
        edge.set_attribute('SInDraft', 'measured_mm', mm.round(0))
        upsert_edge_dimension(ents, edge, anchor_v, move_v) if auto_dim
      end

      if auto_next && edge.valid?
        next_e = move_v.edges.find { |e| e != edge && e.valid? && !e.get_attribute('SInDraft', 'measured', false) }
        next_e ||= connected_edges.find { |e| e != edge && e.valid? && !e.get_attribute('SInDraft', 'measured', false) }
        if next_e
          @edge_flip_anchor = false
          model.selection.clear
          model.selection.add(next_e)
          action_tag += ' → CẠNH KẾ TIẾP'
        end
      end

      model.commit_operation
      model.active_view.invalidate
      update_dialog_status("✓ #{action_tag}")
      notify_edge_selection
      focus_sketchup_viewport
    rescue StandardError => e
      model.abort_operation
      update_dialog_status("ERR CẠNH: #{e.message}")
    end
  end

  # === Quick 1-Tap Drawing Helpers ===

  def self.reset_origin
    model = Sketchup.active_model
    sel = model.selection
    if sel.length == 1 && sel.first.is_a?(Sketchup::Edge)
      @cursor_pt = sel.first.end.position
    elsif sel.length == 1 && sel.first.is_a?(Sketchup::ConstructionPoint)
      @cursor_pt = sel.first.position
    else
      @cursor_pt = Geom::Point3d.new(0, 0, 0)
    end
    @chain_pts = [@cursor_pt]
    update_dialog_status("ORIGIN (#{@cursor_pt.x.to_mm.round(0)}, #{@cursor_pt.y.to_mm.round(0)}, #{@cursor_pt.z.to_mm.round(0)}) MM")
    focus_sketchup_viewport
  end

  def self.axis_vector(axis)
    case axis
    when '+x' then Geom::Vector3d.new(1, 0, 0)
    when '-x' then Geom::Vector3d.new(-1, 0, 0)
    when '+y' then Geom::Vector3d.new(0, 1, 0)
    when '-y' then Geom::Vector3d.new(0, -1, 0)
    when '+z' then Geom::Vector3d.new(0, 0, 1)
    when '-z' then Geom::Vector3d.new(0, 0, -1)
    else Geom::Vector3d.new(1, 0, 0)
    end
  end

  def self.draw_line_axis(mm_val, axis, auto_dim = true)
    mm = mm_val.to_f
    return if mm <= 0
    model = Sketchup.active_model
    ents = model.active_entities
    vec = axis_vector(axis)
    vec.length = mm.mm
    p2 = @cursor_pt.offset(vec)

    model.start_operation("SIn Vẽ cạnh #{mm.round(0)}mm", true)
    apply_sin_units_and_dim_defaults(model)
    edge = ents.add_line(@cursor_pt, p2)
    if edge
      edge.set_attribute('SInDraft', 'measured', true)
      edge.set_attribute('SInDraft', 'measured_mm', mm.round(0))
      upsert_edge_dimension(ents, edge, edge.start, edge.end) if auto_dim
    end
    model.selection.clear
    model.selection.add(edge) if edge
    model.commit_operation

    @cursor_pt = p2
    @chain_pts << p2
    model.active_view.invalidate
    update_dialog_status("DRAW #{mm.round(0)} MM [#{axis.upcase}]")
    focus_sketchup_viewport
  end

  def self.draw_wall_axis(len_mm, axis, thick_mm, height_mm)
    l = len_mm.to_f
    t = thick_mm.to_f
    h = height_mm.to_f
    return if l <= 0 || t <= 0 || h <= 0

    dir = axis_vector(axis)
    dir = Geom::Vector3d.new(1, 0, 0) if dir.parallel?(Geom::Vector3d.new(0, 0, 1))
    perp = Geom::Vector3d.new(-dir.y, dir.x, 0)
    dir.length = l.mm
    perp.length = t.mm

    p0 = @cursor_pt
    p1 = p0.offset(dir)
    p2 = p1.offset(perp)
    p3 = p0.offset(perp)

    model = Sketchup.active_model
    ents = model.active_entities
    model.start_operation("SIn Vẽ tường #{l.round(0)}mm", true)
    apply_sin_units_and_dim_defaults(model)
    grp = ents.add_group
    face = grp.entities.add_face(p0, p1, p2, p3)
    if face
      face.reverse! if face.normal.z < 0
      face.pushpull(h.mm)
    end
    d_off = perp.clone; d_off.length = (t + 115.0).mm
    dim = ents.add_dimension_linear(p0, p1, d_off)
    style_sin_dimension(dim, model)
    model.selection.clear
    model.selection.add(grp)
    model.commit_operation

    @cursor_pt = p1
    @chain_pts << p1
    model.active_view.invalidate
    update_dialog_status("WALL #{l.round(0)}×#{t.round(0)}×#{h.round(0)} MM")
    focus_sketchup_viewport
  end

  def self.close_face
    return if @chain_pts.length < 3
    model = Sketchup.active_model
    ents = model.active_entities
    model.start_operation('SIn Khép kín mặt', true)
    ents.add_line(@cursor_pt, @chain_pts.first)
    face = ents.add_face(@chain_pts)
    model.selection.clear
    model.selection.add(face) if face
    model.commit_operation
    @cursor_pt = @chain_pts.first
    @chain_pts = [@cursor_pt]
    model.active_view.invalidate
    update_dialog_status(face ? 'CLOSED FACE OK' : 'CLOSED LOOP')
    focus_sketchup_viewport
  end

  def self.draw_rectangle(len_mm, wid_mm)
    l = len_mm.to_f
    w = wid_mm.to_f
    return if l <= 0 || w <= 0
    model = Sketchup.active_model
    ents = model.active_entities
    p0 = @cursor_pt
    p1 = p0.offset(Geom::Vector3d.new(l.mm, 0, 0))
    p2 = p1.offset(Geom::Vector3d.new(0, w.mm, 0))
    p3 = p0.offset(Geom::Vector3d.new(0, w.mm, 0))

    model.start_operation("SIn Vẽ HCN #{l.round(0)}x#{w.round(0)}mm", true)
    apply_sin_units_and_dim_defaults(model)
    face = ents.add_face(p0, p1, p2, p3)
    dim1 = ents.add_dimension_linear(p0, p1, Geom::Vector3d.new(0, -115.mm, 0))
    dim2 = ents.add_dimension_linear(p1, p2, Geom::Vector3d.new(115.mm, 0, 0))
    style_sin_dimension(dim1, model)
    style_sin_dimension(dim2, model)
    model.selection.clear
    model.selection.add(face) if face
    model.commit_operation
    model.active_view.invalidate
    update_dialog_status("RECT #{l.round(0)}×#{w.round(0)} MM (#{((l * w) / 1_000_000.0).round(2)} M²)")
    focus_sketchup_viewport
  end

  def self.pushpull_selected(mm_val)
    mm = mm_val.to_f
    return if mm == 0
    model = Sketchup.active_model
    faces = model.selection.grep(Sketchup::Face)
    if faces.empty?
      update_dialog_status('CHỌN 1 MẶT PHẲNG (FACE) TRƯỚC KHI PUSH/PULL')
      return
    end
    model.start_operation("SIn Đẩy khối #{mm.round(0)}mm", true)
    faces.each { |f| f.pushpull(mm.mm) }
    model.commit_operation
    model.active_view.invalidate
    update_dialog_status("PUSH/PULL #{faces.length} FACE · #{mm.round(0)} MM")
    focus_sketchup_viewport
  end

  # === Unified Continuous 2D/3D Architectural Floorplan Builder ===
  # Groups:
  #   - SIn_Tuong  (1 single unified group for all continuous miter-joined walls)
  #   - SIn_San    (1 single unified group for continuous floor)
  #   - SIn_Tran   (1 single unified group for continuous ceiling at Z = CT, 3D mode)
  #   - SIn_Dam    (1 unified group for all beams CD..CT)
  #   - SIn_Cua    (1 unified group for window glass panes / 2D door-window symbols)
  #   - SIn_Lines  (1 unified group for line-only measurements)
  #   - SIn_GhiChu (1 unified group for dimension & elevation labels)

  def self.intersect_2d(p1, d1, p2, d2)
    cross = d1[0] * d2[1] - d1[1] * d2[0]
    return nil if cross.abs < 1e-6
    t = ((p2[0] - p1[0]) * d2[1] - (p2[1] - p1[1]) * d2[0]) / cross
    [p1[0] + d1[0] * t, p1[1] + d1[1] * t]
  end

  def self.chain_contiguous_walls(walls)
    chains = []
    cur = []
    walls.each do |w|
      dx = w['x2'].to_f - w['x1'].to_f
      dy = w['y2'].to_f - w['y1'].to_f
      next if Math.hypot(dx, dy) < 10.0
      if cur.empty?
        cur = [w]
      else
        prev = cur.last
        if Math.hypot(w['x1'].to_f - prev['x2'].to_f, w['y1'].to_f - prev['y2'].to_f) < 20.0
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

  def self.build_floorplan(plan_hash)
    return unless plan_hash.is_a?(Hash)
    name = (plan_hash['name'] || 'MatBang_SIn').to_s
    export_mode = (plan_hash['exportMode'] || '3d').to_s.downcase
    is_3d = export_mode != '2d'
    ct_mm = (plan_hash['ceilingHeightMm'] || 3000).to_f
    ct_mm = 3000.0 if ct_mm <= 100
    all_segs = plan_hash['walls'] || []
    solid_walls = all_segs.reject { |w| w['isLineOnly'] }
    line_segs = all_segs.select { |w| w['isLineOnly'] }
    beams = plan_hash['beams'] || []

    model = Sketchup.active_model
    mats = model.materials
    mat_wall = mats['SIn_Wall'] || mats.add('SIn_Wall')
    mat_wall.color = Sketchup::Color.new(235, 238, 242)
    mat_beam = mats['SIn_Beam'] || mats.add('SIn_Beam')
    mat_beam.color = Sketchup::Color.new(245, 185, 95)
    mat_glass = mats['SIn_Glass'] || mats.add('SIn_Glass')
    mat_glass.color = Sketchup::Color.new(120, 200, 245)
    mat_glass.alpha = 0.35
    mat_floor = mats['SIn_Floor'] || mats.add('SIn_Floor')
    mat_floor.color = Sketchup::Color.new(210, 216, 224)
    mat_ceil = mats['SIn_Ceiling'] || mats.add('SIn_Ceiling')
    mat_ceil.color = Sketchup::Color.new(244, 244, 240)

    mode_tag = is_3d ? '3D' : '2D'
    model.start_operation("SIn Dựng #{mode_tag}: #{name}", true)
    apply_sin_units_and_dim_defaults(model)
    root_grp = model.active_entities.add_group
    root_grp.name = "SIn_#{name}_#{mode_tag}"

    grp_wall  = root_grp.entities.add_group; grp_wall.name  = 'SIn_Tuong'
    grp_floor = root_grp.entities.add_group; grp_floor.name = 'SIn_San'
    grp_ceil  = is_3d ? root_grp.entities.add_group : nil
    grp_ceil.name = 'SIn_Tran' if grp_ceil
    grp_beam  = beams.empty? ? nil : root_grp.entities.add_group
    grp_beam.name = 'SIn_Dam' if grp_beam
    grp_cua   = root_grp.entities.add_group; grp_cua.name   = 'SIn_Cua'
    grp_lines = line_segs.empty? ? nil : root_grp.entities.add_group
    grp_lines.name = 'SIn_Lines' if grp_lines
    grp_dim   = root_grp.entities.add_group; grp_dim.name   = 'SIn_Dim'
    grp_note  = root_grp.entities.add_group; grp_note.name  = 'SIn_GhiChu'

    chains = chain_contiguous_walls(solid_walls)
    opening_jobs = []
    floor_built = false

    chains.each do |chain|
      n = chain.length
      closed = n >= 3 && Math.hypot(chain.last['x2'].to_f - chain.first['x1'].to_f, chain.last['y2'].to_f - chain.first['y1'].to_f) < 20.0

      # Compute outward normal orientation so laser-measured INTERIOR dimensions stay exact!
      normal_sign = 1.0
      if closed
        area2 = 0.0
        chain.each { |w| area2 += w['x1'].to_f * w['y2'].to_f - w['x2'].to_f * w['y1'].to_f }
        # In XY plane: CCW (area2 > 0) => right-hand normal (dy, -dx) is outward (sign = -1 from left-hand)
        normal_sign = area2 >= 0.0 ? -1.0 : 1.0
      end

      segs = chain.map do |w|
        x1 = w['x1'].to_f; y1 = w['y1'].to_f; x2 = w['x2'].to_f; y2 = w['y2'].to_f
        len = Math.hypot(x2 - x1, y2 - y1)
        ux = (x2 - x1) / len; uy = (y2 - y1) / len
        nx = -uy * normal_sign; ny = ux * normal_sign
        thick = (w['thicknessMm'] || 110).to_f
        thick = 110.0 if thick < 20.0
        {
          w: w, x1: x1, y1: y1, x2: x2, y2: y2, len: len,
          ux: ux, uy: uy, nx: nx, ny: ny, thick: thick,
          o1: [x1 + nx * thick, y1 + ny * thick],
          o2: [x2 + nx * thick, y2 + ny * thick]
        }
      end

      # Compute miter-joined outer vertices
      outer_xy = []
      if closed
        n.times do |i|
          prev = segs[(i - 1) % n]
          curr = segs[i]
          hit = intersect_2d(prev[:o1], [prev[:ux], prev[:uy]], curr[:o1], [curr[:ux], curr[:uy]])
          if hit && Math.hypot(hit[0] - curr[:x1], hit[1] - curr[:y1]) <= [prev[:thick], curr[:thick]].max * 4.5
            outer_xy << hit
          else
            outer_xy << curr[:o1]
          end
        end
      else
        outer_xy << segs.first[:o1]
        (1...n).each do |i|
          prev = segs[i - 1]
          curr = segs[i]
          hit = intersect_2d(prev[:o1], [prev[:ux], prev[:uy]], curr[:o1], [curr[:ux], curr[:uy]])
          if hit && Math.hypot(hit[0] - curr[:x1], hit[1] - curr[:y1]) <= [prev[:thick], curr[:thick]].max * 4.5
            outer_xy << hit
          else
            outer_xy << prev[:o2]
            outer_xy << curr[:o1]
          end
        end
        outer_xy << segs.last[:o2]
      end

      inner_pts_3d = segs.map { |s| Geom::Point3d.new(s[:x1].mm, s[:y1].mm, 0) }
      inner_pts_3d << Geom::Point3d.new(segs.last[:x2].mm, segs.last[:y2].mm, 0) unless closed
      outer_pts_3d = outer_xy.map { |p| Geom::Point3d.new(p[0].mm, p[1].mm, 0) }

      wents = grp_wall.entities
      existing_faces = wents.grep(Sketchup::Face)

      if closed
        begin
          wents.add_face(outer_pts_3d)
          inner_f = wents.add_face(inner_pts_3d)
          # Erase only the inner room hole face so the continuous wall ring remains as 1 face!
          if inner_f && inner_f.valid?
            inner_f.erase!
          end
        rescue StandardError
        end

        # Build unified continuous floor in SIn_San & ceiling in SIn_Tran
        begin
          ff = grp_floor.entities.add_face(inner_pts_3d)
          if ff
            ff.reverse! if ff.normal.z < 0
            ff.material = mat_floor
            ff.back_material = mat_floor
            floor_built = true
          end
        rescue StandardError
        end

        if is_3d && grp_ceil
          begin
            ceil_pts = inner_pts_3d.map { |pt| Geom::Point3d.new(pt.x, pt.y, ct_mm.mm) }
            cf = grp_ceil.entities.add_face(ceil_pts)
            if cf
              cf.reverse! if cf.normal.z > 0
              cf.material = mat_ceil
              cf.back_material = mat_ceil
            end
          rescue StandardError
          end
        end
      else
        begin
          poly = inner_pts_3d + outer_pts_3d.reverse
          wents.add_face(poly)
        rescue StandardError
        end
      end

      new_faces = wents.grep(Sketchup::Face) - existing_faces
      new_faces.each do |f|
        next unless f.valid?
        f.reverse! if f.normal.z < 0
        f.material = mat_wall
        f.back_material = mat_wall
        f.pushpull(ct_mm.mm) if is_3d
      end

      # Collect door & window openings + add native Slash/Centered architectural DIMs on walls
      segs.each do |s|
        begin
          dp1 = Geom::Point3d.new(s[:x1].mm, s[:y1].mm, 0)
          dp2 = Geom::Point3d.new(s[:x2].mm, s[:y2].mm, 0)
          d_off = Geom::Vector3d.new((s[:nx] * (s[:thick] + 115.0)).mm, (s[:ny] * (s[:thick] + 115.0)).mm, 0)
          wdim = grp_dim.entities.add_dimension_linear(dp1, dp2, d_off)
          style_sin_dimension(wdim, model)
        rescue StandardError
        end
        (s[:w]['openings'] || []).each do |op|
          opening_jobs << [s, op]
        end
      end
    end

    # Fallback floor & ceiling if user did not close loop yet (open chain with >= 3 points)
    if !floor_built && solid_walls.length >= 2
      pts = []
      solid_walls.each do |w|
        pts << Geom::Point3d.new(w['x1'].to_f.mm, w['y1'].to_f.mm, 0)
        pts << Geom::Point3d.new(w['x2'].to_f.mm, w['y2'].to_f.mm, 0)
      end
      uniq_pts = pts.uniq { |pt| [pt.x.to_mm.round(0), pt.y.to_mm.round(0)] }
      if uniq_pts.length >= 3
        begin
          ff = grp_floor.entities.add_face(uniq_pts)
          if ff
            ff.reverse! if ff.normal.z < 0
            ff.material = mat_floor
            ff.back_material = mat_floor
          end
          if is_3d && grp_ceil
            cpts = uniq_pts.map { |pt| Geom::Point3d.new(pt.x, pt.y, ct_mm.mm) }
            cf = grp_ceil.entities.add_face(cpts)
            if cf
              cf.reverse! if cf.normal.z > 0
              cf.material = mat_ceil
              cf.back_material = mat_ceil
            end
          end
        rescue StandardError
        end
      end
    end

    # Punch Openings into unified SIn_Tuong (3D) or draw 2D symbols in SIn_Cua (2D)
    wents = grp_wall.entities
    opening_jobs.each do |s, op|
      kind = op['type'].to_s.downcase
      off_mm = op['offsetMm'].to_f
      op_w = op['widthMm'].to_f
      cc_mm = op['heightMm'].to_f
      cb_mm = kind == 'window' ? op['sillMm'].to_f : 0.0
      len = s[:len]
      thick = s[:thick]
      next if op_w < 50.0 || cc_mm < 50.0

      x_start = [[off_mm, 5.0].max, len - 55.0].min
      x_end = [[x_start + op_w, x_start + 50.0].max, len - 5.0].min
      z_bot = [[cb_mm, 0.0].max, ct_mm - 50.0].min
      z_top = [[z_bot + cc_mm, z_bot + 50.0].max, ct_mm - 5.0].min

      sx = s[:x1] + s[:ux] * x_start; sy = s[:y1] + s[:uy] * x_start
      ex = s[:x1] + s[:ux] * x_end;   ey = s[:y1] + s[:uy] * x_end

      if is_3d
        p0 = Geom::Point3d.new(sx.mm, sy.mm, z_bot.mm)
        p1 = Geom::Point3d.new(ex.mm, ey.mm, z_bot.mm)
        p2 = Geom::Point3d.new(ex.mm, ey.mm, z_top.mm)
        p3 = Geom::Point3d.new(sx.mm, sy.mm, z_top.mm)
        begin
          op_face = wents.add_face(p0, p1, p2, p3)
          if op_face && op_face.valid?
            out_vec = Geom::Vector3d.new(s[:nx], s[:ny], 0)
            dist = (op_face.normal % out_vec) >= 0 ? thick.mm : -thick.mm
            op_face.pushpull(dist)
          end
        rescue StandardError
        end

        if kind == 'window'
          mx = s[:nx] * (thick / 2.0); my = s[:ny] * (thick / 2.0)
          begin
            gf = grp_cua.entities.add_face(
              Geom::Point3d.new((sx + mx).mm, (sy + my).mm, z_bot.mm),
              Geom::Point3d.new((ex + mx).mm, (ey + my).mm, z_bot.mm),
              Geom::Point3d.new((ex + mx).mm, (ey + my).mm, z_top.mm),
              Geom::Point3d.new((sx + mx).mm, (sy + my).mm, z_top.mm)
            )
            if gf
              gf.material = mat_glass
              gf.back_material = mat_glass
            end
          rescue StandardError
          end
        end

        lbl_txt = kind == 'window' ? "CS #{op_w.round(0)}x#{cc_mm.round(0)} CB:#{cb_mm.round(0)}" : "CDi #{op_w.round(0)}x#{cc_mm.round(0)}"
        grp_note.entities.add_text(lbl_txt, Geom::Point3d.new(((sx + ex) / 2.0).mm, ((sy + ey) / 2.0).mm, z_top.mm))
      else
        # 2D Plan Symbols for Windows and Doors
        ox = s[:nx] * thick; oy = s[:ny] * thick
        if kind == 'window'
          [0.33, 0.67].each do |frac|
            grp_cua.entities.add_line(
              Geom::Point3d.new((sx + ox * frac).mm, (sy + oy * frac).mm, 0),
              Geom::Point3d.new((ex + ox * frac).mm, (ey + oy * frac).mm, 0)
            )
          end
        else
          # Door jamb lines + 90-deg open leaf inward
          grp_cua.entities.add_line(Geom::Point3d.new(sx.mm, sy.mm, 0), Geom::Point3d.new((sx + ox).mm, (sy + oy).mm, 0))
          grp_cua.entities.add_line(Geom::Point3d.new(ex.mm, ey.mm, 0), Geom::Point3d.new((ex + ox).mm, (ey + oy).mm, 0))
          leaf_w = x_end - x_start
          lx = sx - s[:nx] * leaf_w; ly = sy - s[:ny] * leaf_w
          grp_cua.entities.add_line(Geom::Point3d.new(sx.mm, sy.mm, 0), Geom::Point3d.new(lx.mm, ly.mm, 0))
        end
        lbl_txt = kind == 'window' ? "CS #{op_w.round(0)} CB:#{cb_mm.round(0)} CC:#{cc_mm.round(0)}" : "CDi #{op_w.round(0)} CC:#{cc_mm.round(0)}"
        grp_note.entities.add_text(lbl_txt, Geom::Point3d.new(((sx + ex) / 2.0).mm, ((sy + ey) / 2.0).mm, 0))
      end
    end

    # Line-Only Segments inside SIn_Lines + native Slash/Centered DIMs
    if grp_lines
      line_segs.each_with_index do |w, _idx|
        p1 = Geom::Point3d.new(w['x1'].to_f.mm, w['y1'].to_f.mm, 0)
        p2 = Geom::Point3d.new(w['x2'].to_f.mm, w['y2'].to_f.mm, 0)
        len = Math.hypot(w['x2'].to_f - w['x1'].to_f, w['y2'].to_f - w['y1'].to_f)
        next if len < 5.0
        grp_lines.entities.add_line(p1, p2)
        ux = (w['x2'].to_f - w['x1'].to_f) / len
        uy = (w['y2'].to_f - w['y1'].to_f) / len
        ldim = grp_dim.entities.add_dimension_linear(p1, p2, Geom::Vector3d.new((-uy * 115.0).mm, (ux * 115.0).mm, 0))
        style_sin_dimension(ldim, model)
      end
    end

    # Beams inside unified SIn_Dam
    if grp_beam
      beams.each do |b|
        cx = b['cx'].to_f; cy = b['cy'].to_f
        b_len = (b['lengthMm'] || 3000).to_f
        b_wid = (b['widthMm'] || 220).to_f
        cd_mm = (b['bottomHeightMm'] || 2600).to_f
        ang_rad = (b['angleDeg'] || 0).to_f * Math::PI / 180.0
        b_height = [ct_mm - cd_mm, 100.0].max
        hl = b_len / 2.0; hw = b_wid / 2.0
        ca = Math.cos(ang_rad); sa = Math.sin(ang_rad)
        z_base = is_3d ? cd_mm : 0.0
        corners = [[-hl, -hw], [hl, -hw], [hl, hw], [-hl, hw]].map do |lx, ly|
          wx = cx + lx * ca - ly * sa
          wy = cy + lx * sa + ly * ca
          Geom::Point3d.new(wx.mm, wy.mm, z_base.mm)
        end
        bf = grp_beam.entities.add_face(corners)
        if bf
          bf.reverse! if bf.normal.z < 0
          bf.material = mat_beam
          bf.back_material = mat_beam
          bf.pushpull(b_height.mm) if is_3d
        end
        grp_note.entities.add_text("Dam CD:#{cd_mm.round(0)} R:#{b_wid.round(0)}", Geom::Point3d.new(cx.mm, cy.mm, z_base.mm))
      end
    end

    grp_note.entities.add_text("CT: #{ct_mm.round(0)} mm", Geom::Point3d.new(0, 0, is_3d ? ct_mm.mm : 0))

    # Remove empty helper groups so Outliner stays razor-clean
    [grp_wall, grp_floor, grp_ceil, grp_cua, grp_dim, grp_note].each do |g|
      g.erase! if g && g.valid? && g.entities.empty?
    end

    model.selection.clear
    model.selection.add(root_grp)
    model.commit_operation
    model.active_view.zoom(root_grp)
    update_dialog_status("#{mode_tag} OK: '#{name}' · #{solid_walls.length}W · #{line_segs.length}L · #{beams.length}B · CT #{ct_mm.round(0)}")
  rescue StandardError => e
    update_dialog_status("ERR #{export_mode.upcase}: #{e.message}")
  end

  # Backward compatibility alias
  def self.build_floorplan_3d(plan_hash)
    build_floorplan(plan_hash)
  end

  def self.open_sin_json_file(mode = '3d')
    path = UI.openpanel("Mở file mặt bằng SIn (.sin.json) — Chế độ #{mode.upcase}", '', 'SIn Project|*.sin.json;*.json||')
    return unless path && File.exist?(path)
    plan = JSON.parse(File.read(path, encoding: 'UTF-8'))
    plan['exportMode'] = mode
    build_floorplan(plan)
  rescue StandardError => e
    UI.messagebox("Không đọc được file dự án SIn:\n#{e.message}")
  end

  def self.export_csv_rows(rows_json)
    rows = JSON.parse(rows_json) rescue []
    if rows.empty?
      UI.messagebox('Chưa có số đo nào để xuất CSV.')
      return
    end
    path = UI.savepanel('Xuất bảng đo hiện trạng SIn (CSV)', '', "SIn_DoHienTrang_#{Time.now.strftime('%Y%m%d_%H%M')}.csv")
    return unless path && !path.empty?
    path = "#{path}.csv" unless path.downcase.end_with?('.csv')
    File.open(path, 'wb') do |f|
      f.write("\xEF\xBB\xBF")
      f.write("STT,Gio,GhiChu,KhoangCach_mm,KhoangCach_cm,KhoangCach_m,Nguon\r\n")
      rows.each do |r|
        lbl = r['label'].to_s.gsub('"', '""')
        f.write("#{r['seq']},#{r['time']},\"#{lbl}\",#{r['mm']},#{r['cm']},#{r['m']},#{r['source']}\r\n")
      end
    end
    update_dialog_status("EXPORT CSV: #{File.basename(path)}")
  end

  def self.install_rbz_update(rbz_path)
    return unless rbz_path && File.exist?(rbz_path)
    begin
      # Stop embedded service so Windows releases file lock on bin/nf274s_ble_service.exe
      begin
        s = TCPSocket.new('127.0.0.1', SERVICE_PORT)
        body = '{"cmd":"shutdown"}'
        req = "POST /api/command HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: #{body.bytesize}\r\nConnection: close\r\n\r\n#{body}"
        s.write(req)
        s.close
      rescue StandardError
      end
      sleep(0.9)
      Sketchup.install_from_archive(rbz_path)
      sleep(0.3)
      ensure_service_running
      update_dialog_status('UPDATE INSTALLED — KHỞI ĐỘNG LẠI SKETCHUP ĐỂ ÁP DỤNG')
      UI.messagebox("Đã cập nhật SIn từ GitHub thành công!\nHãy khởi động lại SketchUp để sử dụng phiên bản mới nhất.")
    rescue StandardError => e
      ensure_service_running
      update_dialog_status("ERR UPDATE: #{e.message}")
      UI.messagebox("Lỗi cài bản cập nhật SIn:\n#{e.message}")
    end
  end

  def self.backup_skp_to_targets(local_path, gdrive_path)
    model = Sketchup.active_model
    return unless model
    saved = []
    [local_path, gdrive_path].each do |p|
      next if p.nil? || p.to_s.strip.empty?
      begin
        dir = File.dirname(p)
        Dir.mkdir(dir) unless Dir.exist?(dir)
        if model.respond_to?(:save_copy)
          model.save_copy(p)
        else
          model.save(p)
        end
        saved << p
      rescue StandardError
      end
    end
    update_dialog_status(saved.empty? ? 'ĐÃ LƯU BẢN ĐO JSON/CSV VÀO DỰ ÁN' : "✓ ĐÃ SAO LƯU .SKP + ĐO (#{saved.length} NƠI)")
  end

  def self.open_folder_in_explorer(dir_path)
    return if dir_path.nil? || dir_path.to_s.strip.empty?
    p = dir_path.to_s.tr('/', '\\')
    UI.openURL("file:///#{p.tr('\\', '/')}") if Dir.exist?(p)
  rescue StandardError
  end

  def self.update_dialog_status(msg)
    return unless @dialog && @dialog.visible?
    @dialog.execute_script("if(window.setSuStatus) window.setSuStatus(#{msg.to_json});")
  end

  def self.show_dialog
    ensure_service_running
    if @dialog && @dialog.visible?
      @dialog.bring_to_front
      return
    end

    @dialog = UI::HtmlDialog.new(
      dialog_title: 'SIn. — Micrographics Laser Console',
      preferences_key: 'com.longapp.sin.sketchup.v31',
      scrollable: true,
      resizable: true,
      width: 410,
      height: 675,
      left: 60,
      top: 60,
      style: UI::HtmlDialog::STYLE_DIALOG
    )

    @dialog.add_action_callback('draw_axis') { |_ctx, mm, axis, auto_dim| draw_line_axis(mm, axis, auto_dim != false) }
    @dialog.add_action_callback('apply_dim_defaults') { |_ctx| apply_dim_style_to_all_model }
    @dialog.add_action_callback('draw_wall') { |_ctx, l, axis, t, h| draw_wall_axis(l, axis, t, h) }
    @dialog.add_action_callback('draw_rect') { |_ctx, l, w| draw_rectangle(l, w) }
    @dialog.add_action_callback('pushpull') { |_ctx, mm| pushpull_selected(mm) }
    @dialog.add_action_callback('close_face') { |_ctx| close_face }
    @dialog.add_action_callback('reset_origin') { |_ctx| reset_origin }
    @dialog.add_action_callback('export_csv') { |_ctx, json_str| export_csv_rows(json_str) }
    @dialog.add_action_callback('open_sin_file') { |_ctx, mode| open_sin_json_file((mode || '3d').to_s) }
    @dialog.add_action_callback('build_plan_3d') { |_ctx, plan_json| build_floorplan(JSON.parse(plan_json)) }
    @dialog.add_action_callback('install_rbz_update') { |_ctx, rbz_path| install_rbz_update(rbz_path) }
    @dialog.add_action_callback('ensure_service') { |_ctx| ensure_service_running }
    @dialog.add_action_callback('start_draft_tool') { |_ctx, kind| start_draft_2d_tool(kind.to_s) }
    @dialog.add_action_callback('flip_edge_anchor') { |_ctx| flip_selected_edge_anchor }
    @dialog.add_action_callback('reset_draft_flags') { |_ctx| reset_draft_measured_flags }
    @dialog.add_action_callback('sync_edge_selection') { |_ctx| notify_edge_selection }
    @dialog.add_action_callback('focus_viewport') { |_ctx| focus_sketchup_viewport }
    @dialog.add_action_callback('new_survey_file') { |_ctx| new_survey_file }
    @dialog.add_action_callback('backup_skp_targets') { |_ctx, lp, gp| backup_skp_to_targets(lp, gp) }
    @dialog.add_action_callback('open_project_folder') { |_ctx, dir_path| open_folder_in_explorer(dir_path) }
    @dialog.add_action_callback('apply_edge_measure') do |_ctx, mm, keep_ortho, auto_scale, auto_dim, auto_next|
      apply_edge_measure(mm, keep_ortho, auto_scale, auto_dim, auto_next)
    end

    attach_selection_observer(Sketchup.active_model)
    apply_sin_units_and_dim_defaults(Sketchup.active_model)
    @dialog.set_html(build_html)
    @dialog.show
  end

  def self.build_html
    <<~'HTML'
      <!DOCTYPE html>
      <html>
      <head>
      <meta charset="utf-8">
      <style>
        /* === 3 SWISS MICROGRAPHICS THEMES === */
        :root, [data-theme="light"] {
          --bg: #F3F3EE;
          --surface: #EAEAE3;
          --input: #FAF9F5;
          --ink: #111110;
          --muted: #6B6B63;
          --border: #C6C6BC;
          --strong: #141413;
          --active-bg: #111110;
          --active-fg: #F3F3EE;
          --laser: #D92D20;
          --grid-bg: none;
        }
        [data-theme="dark"] {
          --bg: #0E0F10;
          --surface: #151719;
          --input: #101214;
          --ink: #EFEFE9;
          --muted: #8A8D91;
          --border: #2C2F34;
          --strong: #EFEFE9;
          --active-bg: #EFEFE9;
          --active-fg: #0E0F10;
          --laser: #FF453A;
          --grid-bg: none;
        }
        [data-theme="blueprint"] {
          --bg: #0A2A5B;
          --surface: #0F356E;
          --input: #07214A;
          --ink: #FFFFFF;
          --muted: #A6C4EC;
          --border: #3E6CB0;
          --strong: #FFFFFF;
          --active-bg: #FFFFFF;
          --active-fg: #0A2A5B;
          --laser: #FF5A4E;
          --grid-bg: linear-gradient(to right, rgba(255,255,255,0.06) 1px, transparent 1px),
                     linear-gradient(to bottom, rgba(255,255,255,0.06) 1px, transparent 1px);
        }

        * { box-sizing: border-box; border-radius: 0px !important; }
        body {
          margin: 0; padding: 14px;
          background-color: var(--bg);
          background-image: var(--grid-bg);
          background-size: 20px 20px;
          color: var(--ink);
          font-family: 'Segoe UI', -apple-system, sans-serif;
          font-size: 12px;
        }
        .mono { font-family: 'Consolas', 'JetBrains Mono', monospace; }
        .flex { display: flex; align-items: center; justify-content: space-between; gap: 6px; }
        .row { display: flex; align-items: center; gap: 6px; }

        /* Top Masthead */
        .eyebrow { font-size: 10px; letter-spacing: 1.2px; color: var(--muted); text-transform: uppercase; margin-bottom: 4px; }
        .masthead { display: flex; align-items: center; justify-content: space-between; padding-bottom: 10px; border-bottom: 1px solid var(--border); margin-bottom: 12px; }
        .title { font-size: 24px; font-weight: 700; letter-spacing: -0.5px; line-height: 1; display: flex; align-items: center; gap: 8px; }
        .dot-laser { color: var(--laser); }

        /* Theme switcher Index Tags */
        .theme-bar { display: flex; gap: 3px; }

        /* MG-01 Section Rule */
        .sec-rule { border-top: 1px solid var(--strong); padding-top: 4px; margin: 12px 0 8px; display: flex; justify-content: space-between; align-items: baseline; }
        .sec-code { font-size: 10px; color: var(--muted); }
        .sec-title { font-size: 12px; font-weight: 700; }

        /* MG-01 Index Tag Button */
        button, .tag {
          border: 1px solid var(--strong);
          background: var(--input);
          color: var(--ink);
          font-family: 'Consolas', monospace;
          font-size: 11px;
          font-weight: 700;
          padding: 6px 8px;
          cursor: pointer;
          transition: transform 0.09s cubic-bezier(0.2, 0.8, 0.2, 1), background 0.1s, color 0.1s, box-shadow 0.12s, border-color 0.1s;
          position: relative;
        }
        button:hover, .tag:hover { background: var(--surface); }
        button:active:not(:disabled) { transform: translateY(1.5px) scale(0.97); }
        button.active, .tag.active { background: var(--active-bg); color: var(--active-fg); border-color: var(--active-bg); }
        button.laser-btn { background: var(--laser); color: #FFFFFF; border-color: var(--laser); }
        button:disabled { opacity: 0.4; cursor: not-allowed; }
        button.xs { padding: 3px 7px; font-size: 10px; }

        /* Synchronized Keyboard Press Feedback (matches active Light / Dark / Blueprint theme) */
        .kb-pressed {
          transform: translateY(2px) scale(0.94) !important;
          background: var(--laser) !important;
          color: #FFFFFF !important;
          border-color: var(--laser) !important;
          box-shadow: 0 0 0 2px var(--bg), 0 0 0 4px var(--laser), inset 0 2px 6px rgba(0,0,0,0.30) !important;
          z-index: 5;
        }
        .kb-pressed .kbd-tag {
          background: #FFFFFF !important;
          color: var(--laser) !important;
          border-color: #FFFFFF !important;
        }
        .kbd-tag {
          display: inline-block;
          margin-left: 4px;
          padding: 1px 4px;
          font-size: 8.5px;
          line-height: 1.2;
          font-family: 'Consolas', monospace;
          font-weight: 700;
          border: 1px solid currentColor;
          opacity: 0.78;
          vertical-align: middle;
        }
        .kbd-tag:empty { display: none; }

        /* Gear Settings Button */
        .gear-btn {
          display: inline-flex; align-items: center; justify-content: center;
          width: 24px; height: 22px; padding: 0;
        }
        .gear-btn svg { width: 13px; height: 13px; transition: transform 0.25s ease; }
        .gear-btn:hover svg { transform: rotate(45deg); }

        /* 2D 4-Way Directional Pad (+X/-X/+Y/-Y) + Right-Side Z-Axis (+Z/-Z) */
        .nav-cluster {
          display: flex;
          align-items: stretch;
          gap: 8px;
          margin-bottom: 7px;
          padding: 8px;
          border: 1px solid var(--border);
          background: var(--surface);
        }
        .dpad-2d {
          flex: 1;
          display: grid;
          grid-template-columns: 1fr 1fr 1fr;
          grid-template-rows: 1fr 1fr 1fr;
          gap: 4px;
        }
        .zpad-col {
          width: 82px;
          padding-left: 8px;
          border-left: 1px solid var(--border);
          display: flex;
          flex-direction: column;
          justify-content: space-between;
          gap: 4px;
        }
        .zpad-mid {
          text-align: center;
          font-size: 9.5px;
          font-weight: 700;
          color: var(--muted);
          letter-spacing: 0.8px;
          padding: 2px 0;
        }
        .dir-btn {
          display: flex;
          flex-direction: column;
          align-items: center;
          justify-content: center;
          gap: 2px;
          padding: 5px 4px;
          min-height: 46px;
          background: var(--input);
          border: 1px solid var(--strong);
        }
        .dir-btn.dir-active {
          background: var(--active-bg);
          color: var(--active-fg);
          border-color: var(--active-bg);
        }
        .dir-btn .dir-ico { width: 22px; height: 22px; display: block; }
        .dir-btn .dir-lbl { font-size: 10px; line-height: 1; font-weight: 700; }
        .dir-btn .kbd-tag { margin-left: 0; font-size: 8px; padding: 0 3px; }
        .dir-center {
          display: flex;
          flex-direction: column;
          align-items: center;
          justify-content: center;
          gap: 1px;
          padding: 4px;
          background: var(--bg);
          border: 1px dashed var(--border);
          color: var(--muted);
          font-size: 13px;
        }
        .dir-center:hover { border-style: solid; border-color: var(--strong); color: var(--ink); }
        .dir-center .kbd-tag { margin-left: 0; font-size: 7.5px; padding: 0 3px; }

        /* Floating Synchronized Shortcut HUD Toast */
        .kb-hud {
          position: fixed;
          left: 14px; right: 14px; bottom: 12px;
          background: var(--active-bg);
          color: var(--active-fg);
          border: 1px solid var(--laser);
          padding: 6px 10px;
          display: flex;
          align-items: center;
          justify-content: space-between;
          font-family: 'Consolas', monospace;
          font-size: 11px;
          font-weight: 700;
          pointer-events: none;
          opacity: 0;
          transform: translateY(10px);
          transition: opacity 0.14s ease, transform 0.14s ease;
          z-index: 90;
        }
        .kb-hud.show { opacity: 1; transform: translateY(0); }
        .kb-hud-key { background: var(--laser); color: #FFFFFF; padding: 1px 6px; font-size: 10.5px; }

        /* Settings & Shortcuts Overlay Modal */
        .modal-overlay {
          position: fixed; inset: 0;
          background: rgba(0, 0, 0, 0.55);
          display: none;
          align-items: stretch;
          justify-content: center;
          padding: 10px;
          z-index: 100;
        }
        .modal-overlay.open { display: flex; }
        .modal-panel {
          width: 100%;
          background: var(--bg);
          border: 1.5px solid var(--strong);
          display: flex;
          flex-direction: column;
          overflow: hidden;
        }
        .modal-head {
          padding: 10px 12px;
          border-bottom: 1px solid var(--strong);
          background: var(--surface);
          display: flex;
          align-items: center;
          justify-content: space-between;
        }
        .modal-body {
          flex: 1;
          overflow-y: auto;
          padding: 10px 12px;
        }
        .modal-foot {
          padding: 8px 12px;
          border-top: 1px solid var(--border);
          background: var(--surface);
          display: flex;
          justify-content: space-between;
          gap: 6px;
        }
        .sc-group {
          font-size: 9.5px; font-weight: 700; color: var(--muted);
          letter-spacing: 0.9px; text-transform: uppercase;
          border-bottom: 1px solid var(--border);
          padding: 6px 0 3px; margin-top: 6px;
        }
        .sc-row {
          display: flex; align-items: center; justify-content: space-between; gap: 6px;
          padding: 5px 0; border-bottom: 1px solid var(--border);
        }
        .sc-name { font-size: 11px; flex: 1; }
        .sc-key-btn {
          min-width: 96px; text-align: center; padding: 4px 7px; font-size: 10.5px;
        }
        .sc-key-btn.recording {
          background: var(--laser); color: #FFFFFF; border-color: var(--laser);
          animation: scPulse 0.7s infinite alternate;
        }
        @keyframes scPulse { from { opacity: 1; } to { opacity: 0.65; } }

        /* Big Technical Readout */
        .readout-box {
          border: 1px solid var(--border);
          background: var(--input);
          padding: 10px 12px;
          margin-bottom: 8px;
        }
        .big-num { font-size: 36px; font-weight: 700; letter-spacing: -1px; line-height: 1.05; }
        .sub { font-size: 10.5px; color: var(--muted); }

        /* MG-02 Status Brackets */
        .bracket {
          display: inline-flex; align-items: center; gap: 5px;
          cursor: pointer; font-family: 'Consolas', monospace; font-size: 11px;
          user-select: none; padding: 3px 2px;
        }
        .bracket.off { color: var(--muted); }
        .bracket-box { font-weight: 700; }

        /* MG-09 Density Bar */
        .density { display: inline-flex; align-items: center; gap: 4px; }
        .d-dot { border-radius: 50% !important; background: var(--border); }
        .d-dot.on { background: var(--ink); }

        .grid2 { display: grid; grid-template-columns: 1fr 1fr; gap: 5px; }
        .grid3 { display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 5px; }
        .tabs { display: grid; grid-template-columns: 1fr 1fr 1fr 1fr; gap: 3px; margin: 10px 0 6px; }
        .tabs button { padding: 5px 3px; font-size: 10px; }
        .proj-card { border: 1px solid var(--strong); background: var(--input); margin-bottom: 7px; }
        .proj-head { display: flex; align-items: center; justify-content: space-between; gap: 4px; padding: 6px 7px; background: var(--surface); border-bottom: 1px solid var(--border); cursor: pointer; }
        .proj-head.active-proj { background: var(--active-bg); color: var(--active-fg); }
        .proj-body { padding: 5px 7px; }
        .draw-row { display: flex; align-items: center; justify-content: space-between; gap: 4px; padding: 4px 0; border-bottom: 1px solid var(--border); font-size: 10.5px; }
        .draw-row:last-child { border-bottom: none; }
        .lock-pill { font-size: 9.5px; padding: 1px 5px; border: 1px solid currentColor; }
        .pane { display: none; }
        .pane.active { display: block; }

        input[type=text], input[type=number], select {
          border: 1px solid var(--border);
          background: var(--input);
          color: var(--ink);
          font-family: 'Consolas', monospace;
          font-size: 11.5px;
          padding: 5px 6px;
        }
        input:focus, select:focus { outline: 1px solid var(--strong); }

        .scan-box { border: 1px solid var(--strong); background: var(--input); padding: 6px; margin-bottom: 8px; display: none; }
        .scan-item { display: flex; justify-content: space-between; padding: 4px 5px; cursor: pointer; border-bottom: 1px solid var(--border); }
        .scan-item:hover { background: var(--active-bg); color: var(--active-fg); }

        .hist { max-height: 220px; overflow-y: auto; border: 1px solid var(--border); background: var(--input); }
        .hist-item { display: flex; justify-content: space-between; align-items: center; padding: 5px 7px; border-bottom: 1px solid var(--border); cursor: pointer; }
        .hist-item:hover { background: var(--surface); }

        .ip-box {
          border: 1px solid var(--strong);
          background: var(--input);
          padding: 10px;
          text-align: center;
          font-size: 17px;
          font-weight: 700;
          margin: 8px 0;
        }
        .footer {
          margin-top: 12px; padding-top: 6px; border-top: 1px solid var(--border);
          display: flex; justify-content: space-between; font-size: 10px; color: var(--muted);
        }
      </style>
      </head>
      <body data-theme="light">
        <div class="eyebrow mono">01 — ARCHITECTURAL LASER TELEMETRY</div>
        <div class="masthead">
          <div class="title">
            <svg width="26" height="26" viewBox="0 0 100 100">
              <g stroke="currentColor" stroke-width="2" opacity="0.45">
                <line x1="45" y1="12" x2="15" y2="50"/><line x1="15" y1="50" x2="24" y2="86"/>
                <line x1="24" y1="86" x2="72" y2="84"/><line x1="72" y1="84" x2="90" y2="60"/>
                <line x1="72" y1="84" x2="70" y2="22"/><line x1="15" y1="50" x2="70" y2="22"/>
              </g>
              <polygon points="45,12 70,22 90,60 24,86" fill="none" stroke="currentColor" stroke-width="5"/>
              <circle cx="45" cy="12" r="5.5" fill="var(--laser)"/>
              <circle cx="70" cy="22" r="4.2" fill="currentColor"/>
              <circle cx="90" cy="60" r="4.2" fill="currentColor"/>
              <circle cx="24" cy="86" r="4.5" fill="currentColor"/>
            </svg>
            <span>SIn<span class="dot-laser">.</span></span>
          </div>
          <div class="theme-bar">
            <button id="th_light" class="xs active" onclick="setTheme('light')">TRẮNG</button>
            <button id="th_dark" class="xs" onclick="setTheme('dark')">DARK</button>
            <button id="th_blueprint" class="xs" onclick="setTheme('blueprint')">XANH KT</button>
            <button id="btnSettings" class="xs gear-btn" onclick="openSettings()" title="Cài đặt & Phím tắt (Shortcuts)">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                <circle cx="12" cy="12" r="3.2"/>
                <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.85 1 1.51 1H21a2 2 0 1 1 0 4h-.09c-.66 0-1.25.4-1.51 1z"/>
              </svg>
            </button>
          </div>
        </div>

        <!-- SI-01: TELEMETRY -->
        <div class="sec-rule" style="margin-top:0;">
          <span class="sec-code mono">SI-01</span>
          <span class="sec-title">NF-274S Telemetry</span>
        </div>

        <div class="readout-box">
          <div class="flex" style="margin-bottom:6px;">
            <span id="connStatus" class="mono" style="font-size:10.5px;font-weight:700;">[ ] BLE: CONNECTING...</span>
            <div class="density" id="densityBar">
              <div class="d-dot" style="width:3px;height:3px;"></div>
              <div class="d-dot" style="width:4px;height:4px;"></div>
              <div class="d-dot" style="width:5px;height:5px;"></div>
              <div class="d-dot" style="width:6px;height:6px;"></div>
              <div class="d-dot" style="width:7px;height:7px;"></div>
              <div class="d-dot" style="width:8px;height:8px;"></div>
            </div>
          </div>
          <div id="valMm" class="big-num mono">--- mm</div>
          <div id="valM" class="sub mono">0.000 M  |  0.0 CM  ·  READY</div>
          <div class="flex" style="margin-top:7px;">
            <span id="basisBadge" class="tag mono" style="font-size:10px;padding:3px 7px;cursor:pointer;" onclick="toggleBasisInvert()" title="Đồng bộ tự động từ thước · Bấm để đảo cực nếu cần">MỐC: CHƯA RÕ</span>
            <span id="basisRaw" class="sub mono" style="font-size:9.5px;cursor:pointer;" onclick="sendCmd('state')" title="Bấm để đồng bộ trạng thái ngay">S1:-- S0:-- ↻</span>
          </div>
          <div class="flex" style="margin-top:8px;">
            <div class="row" style="flex-wrap:wrap;gap:4px;">
              <button class="xs" onclick="doScan()">QUÉT BLE</button>
              <button class="xs" onclick="sendCmd('reconnect')">NỐI LẠI</button>
              <button id="btnNewDoc" class="xs active" onclick="createNewDrawing()" title="Tạo hồ sơ bản vẽ SketchUp mới">＋ HỒ SƠ MỚI<span class="kbd-tag" data-sc="new_drawing"></span></button>
              <button class="xs" onclick="sketchup.open_sin_file('3d')">.SIN 3D</button>
              <button class="xs" onclick="sketchup.open_sin_file('2d')">.SIN 2D</button>
            </div>
          </div>
        </div>

        <div id="scanBox" class="scan-box mono"></div>

        <div class="grid2" style="margin-bottom:5px;">
          <button id="btnSingle" class="active" onclick="triggerSingle()"><span class="btn-txt">ĐO 1 PHÁT · TỰ TẮT</span><span class="kbd-tag" data-sc="single_measure"></span></button>
          <button id="btnCont" onclick="toggleContinuous()"><span class="btn-txt">ĐO LIÊN TIẾP</span><span class="kbd-tag" data-sc="continuous_toggle"></span></button>
        </div>
        <div class="grid3">
          <button id="btnLaserOn" onclick="triggerLaserOn()"><span class="btn-txt">BẬT TIA NGẮM</span><span class="kbd-tag" data-sc="laser_on"></span></button>
          <button id="btnLaserOff" onclick="triggerLaserOff()"><span class="btn-txt">TẮT LASER</span><span class="kbd-tag" data-sc="laser_off"></span></button>
          <button id="btnTake" class="laser-btn" disabled onclick="takeLiveReading()"><span class="btn-txt">LẤY SỐ ĐO</span><span class="kbd-tag" data-sc="take_live"></span></button>
        </div>

        <!-- INDEX TABS -->
        <div class="tabs">
          <button id="t1" class="active" onclick="openTab(1)">A1 · VẼ</button>
          <button id="t2" onclick="openTab(2)">B1 · ĐO</button>
          <button id="t3" onclick="openTab(3)">C1 · DỰ ÁN</button>
          <button id="t4" onclick="openTab(4)">D1 · SYNC</button>
        </div>

        <!-- TAB A1: DRAFT 2D EDGE-ASSIGN + VCB + DIRECT RUBY GEOMETRY -->
        <div id="p1" class="pane active">
          <div class="sec-rule">
            <span class="sec-code mono">SI-02</span>
            <span class="sec-title">Draft 2D → Gán Cạnh Laser</span>
          </div>

          <div id="edgeBox" class="readout-box" style="padding:7px 9px;margin-bottom:6px;border-color:var(--strong);">
            <div class="flex" style="margin-bottom:4px;">
              <span id="edgeTitle" class="mono" style="font-size:10.5px;font-weight:700;">[ ] CHƯA CHỌN CẠNH SKETCHUP</span>
              <span id="edgeProgress" class="sub mono" style="font-size:10px;"></span>
            </div>
            <div id="edgeSub" class="sub mono" style="margin-bottom:6px;">VẼ PHÁC 2D → CLICK CHỌN 1 CẠNH → BẤM ĐO TRÊN THƯỚC</div>
            <div class="grid3" style="margin-bottom:5px;">
              <button id="btnDraftLine" class="xs active" onclick="startDraft('line')">✎ PHÁC LINE<span class="kbd-tag" data-sc="draft_line"></span></button>
              <button id="btnDraftRect" class="xs" onclick="startDraft('rect')">▭ PHÁC HCN<span class="kbd-tag" data-sc="draft_rect"></span></button>
              <button id="btnDraftSelect" class="xs" onclick="startDraft('select')">↖ CHỌN CẠNH<span class="kbd-tag" data-sc="draft_select"></span></button>
            </div>
            <div class="grid3" style="margin-bottom:5px;">
              <button id="btnFlipAnchor" class="xs" onclick="triggerFlipAnchor()">⇄ ĐẢO MỐC<span class="kbd-tag" data-sc="flip_anchor"></span></button>
              <button class="xs" onclick="sketchup.reset_draft_flags()">↺ XÓA KHÓA</button>
              <button id="btnApplyDim" class="xs" onclick="triggerApplyDim()" title="Áp dụng chuẩn Decimal mm (0, không đuôi) · Slash · Align Centered">⚙ CHUẨN DIM<span class="kbd-tag" data-sc="apply_dim"></span></button>
            </div>
            <div class="grid2">
              <div id="brDraftEdge" class="bracket" onclick="toggleDraftOpt('draftEdgeMode')"><span class="bracket-box">[x]</span> GÁN VÀO CẠNH CHỌN</div>
              <div id="brDraftOrtho" class="bracket" onclick="toggleDraftOpt('draftKeepOrtho')"><span class="bracket-box">[x]</span> GIỮ VUÔNG GÓC 90°</div>
              <div id="brDraftScale" class="bracket" onclick="toggleDraftOpt('draftAutoScale')"><span class="bracket-box">[x]</span> TỰ SCALE LẦN ĐẦU</div>
              <div id="brDraftDim" class="bracket" onclick="toggleDraftOpt('draftAutoDim')"><span class="bracket-box">[x]</span> TỰ GHI KÍCH THƯỚC</div>
              <div id="brDraftNext" class="bracket off" onclick="toggleDraftOpt('draftAutoNext')"><span class="bracket-box">[ ]</span> TỰ CHUYỂN CẠNH KẾ</div>
            </div>
          </div>

          <div class="sec-rule">
            <span class="sec-code mono">SI-03</span>
            <span class="sec-title">VCB Auto-Input & Voice</span>
          </div>

          <div class="grid2" style="margin-bottom:6px;">
            <div id="brAutoType" class="bracket" onclick="toggleBracket('autoType')"><span class="bracket-box">[x]</span> AUTO VCB</div>
            <div id="brEnter" class="bracket" onclick="toggleBracket('pressEnter')"><span class="bracket-box">[x]</span> AUTO ENTER</div>
            <div id="brSuffix" class="bracket off" onclick="toggleBracket('suffix')"><span class="bracket-box">[ ]</span> ĐUÔI (MM/M)</div>
            <div id="brComma" class="bracket off" onclick="toggleBracket('comma')"><span class="bracket-box">[ ]</span> DẤU PHẨY (,)</div>
            <div id="brVoiceVi" class="bracket" onclick="toggleBracket('voiceVi')"><span class="bracket-box">[x]</span> ĐỌC TIẾNG VIỆT</div>
            <div id="brVoiceUnit" class="bracket" onclick="toggleBracket('voiceUnit')"><span class="bracket-box">[x]</span> ĐUÔI MM (MI-LI-MÉT)</div>
          </div>
          <div class="flex" style="margin-bottom:6px;">
            <div class="row">
              <button id="vs_mm" class="xs active" onclick="setVoiceStyle('mm')">MM</button>
              <button id="vs_natural" class="xs" onclick="setVoiceStyle('natural')">TỰ NHIÊN</button>
              <button id="vs_decimal" class="xs" onclick="setVoiceStyle('decimal')">THẬP PHÂN</button>
            </div>
            <button class="xs" onclick="speakVi(currentMm > 0 ? currentMm : 3450)">🔊 THỬ</button>
          </div>

          <div class="flex" style="margin-bottom:6px;">
            <div class="row">
              <button id="u_mm" class="xs active" onclick="setUnit('mm')">MM</button>
              <button id="u_cm" class="xs" onclick="setUnit('cm')">CM</button>
              <button id="u_m" class="xs" onclick="setUnit('m')">M</button>
            </div>
            <div class="row">
              <button id="m_single" class="xs active" onclick="setMode('single')">1 CẠNH</button>
              <button id="m_rect" class="xs" onclick="setMode('rect')">HCN (D,R)</button>
            </div>
            <div class="row mono" style="font-size:10.5px;">
              <span>±</span>
              <input type="number" id="cfgOffset" value="0" style="width:54px;" onchange="pushCfg()" title="Bù trừ (mm)">
            </div>
          </div>
          <div id="rectHint" class="sub mono" style="color:var(--laser);min-height:13px;"></div>

          <div class="sec-rule">
            <span class="sec-code mono">SI-04</span>
            <span class="sec-title">Điều Hướng 2D (+X/-X/+Y/-Y) & Trục Z</span>
          </div>

          <div class="nav-cluster">
            <div class="dpad-2d">
              <div></div>
              <button id="btnAxisPosY" class="dir-btn" onclick="drawAxis('+y')" title="Vẽ hướng +Y (Lên 2D)">
                <svg class="dir-ico" viewBox="0 0 36 36"><rect x="3" y="3" width="30" height="30" rx="7" fill="none" stroke="currentColor" stroke-width="3.2"/><path d="M12 21 L18 15 L24 21" fill="none" stroke="currentColor" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/></svg>
                <span class="dir-lbl">+Y</span>
                <span class="kbd-tag" data-sc="axis_+y"></span>
              </button>
              <div></div>

              <button id="btnAxisNegX" class="dir-btn" onclick="drawAxis('-x')" title="Vẽ hướng -X (Trái 2D)">
                <svg class="dir-ico" viewBox="0 0 36 36"><rect x="3" y="3" width="30" height="30" rx="7" fill="none" stroke="currentColor" stroke-width="3.2"/><path d="M21 12 L15 18 L21 24" fill="none" stroke="currentColor" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/></svg>
                <span class="dir-lbl">-X</span>
                <span class="kbd-tag" data-sc="axis_-x"></span>
              </button>
              <button id="btnResetOrigin" class="dir-center" onclick="triggerResetOrigin()" title="Đặt mốc vẽ (0,0)">
                <span>⌖</span>
                <span class="kbd-tag" data-sc="reset_origin"></span>
              </button>
              <button id="btnAxisPosX" class="dir-btn dir-active" onclick="drawAxis('+x')" title="Vẽ hướng +X (Phải 2D)">
                <svg class="dir-ico" viewBox="0 0 36 36"><rect x="3" y="3" width="30" height="30" rx="7" fill="none" stroke="currentColor" stroke-width="3.2"/><path d="M15 12 L21 18 L15 24" fill="none" stroke="currentColor" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/></svg>
                <span class="dir-lbl">+X</span>
                <span class="kbd-tag" data-sc="axis_+x"></span>
              </button>

              <div></div>
              <button id="btnAxisNegY" class="dir-btn" onclick="drawAxis('-y')" title="Vẽ hướng -Y (Xuống 2D)">
                <svg class="dir-ico" viewBox="0 0 36 36"><rect x="3" y="3" width="30" height="30" rx="7" fill="none" stroke="currentColor" stroke-width="3.2"/><path d="M12 15 L18 21 L24 15" fill="none" stroke="currentColor" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/></svg>
                <span class="dir-lbl">-Y</span>
                <span class="kbd-tag" data-sc="axis_-y"></span>
              </button>
              <div></div>
            </div>

            <div class="zpad-col">
              <button id="btnAxisPosZ" class="dir-btn" onclick="drawAxis('+z')" title="Vẽ trục +Z (Lên cao)">
                <svg class="dir-ico" viewBox="0 0 36 36"><rect x="3" y="3" width="30" height="30" rx="7" fill="none" stroke="currentColor" stroke-width="3.2"/><path d="M12 21 L18 15 L24 21" fill="none" stroke="currentColor" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/></svg>
                <span class="dir-lbl">+Z</span>
                <span class="kbd-tag" data-sc="axis_+z"></span>
              </button>
              <div class="zpad-mid mono">TRỤC Z</div>
              <button id="btnAxisNegZ" class="dir-btn" onclick="drawAxis('-z')" title="Vẽ trục -Z (Xuống thấp)">
                <svg class="dir-ico" viewBox="0 0 36 36"><rect x="3" y="3" width="30" height="30" rx="7" fill="none" stroke="currentColor" stroke-width="3.2"/><path d="M12 15 L18 21 L24 15" fill="none" stroke="currentColor" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/></svg>
                <span class="dir-lbl">-Z</span>
                <span class="kbd-tag" data-sc="axis_-z"></span>
              </button>
            </div>
          </div>

          <div class="grid2" style="margin-bottom:6px;">
            <button onclick="drawRectLast2()">HCN (2 SỐ CUỐI)</button>
            <button id="btnPushPull" onclick="doPushPull()">PUSH/PULL FACE<span class="kbd-tag" data-sc="pushpull"></span></button>
            <button id="btnCloseFace" onclick="triggerCloseFace()">KHÉP KÍN MẶT<span class="kbd-tag" data-sc="close_face"></span></button>
            <button onclick="triggerResetOrigin()">ĐẶT MỐC VẼ</button>
          </div>
          <div class="flex" style="margin-bottom:6px;">
            <button id="btnDrawWall" class="active" style="flex:1;" onclick="drawWall()">DỰNG TƯỜNG 3D<span class="kbd-tag" data-sc="draw_wall"></span></button>
            <select id="wallThick" style="width:70px;">
              <option value="110">T 110</option>
              <option value="220">T 220</option>
              <option value="100">T 100</option>
            </select>
            <input type="number" id="wallHeight" value="3000" style="width:66px;" title="CT (mm)">
          </div>
          <div id="brAutoDraw" class="bracket off" onclick="toggleAutoDraw()"><span class="bracket-box">[ ]</span> TỰ VẼ NỐI TIẾP THEO HƯỚNG KHI BẤM ĐO</div>
          <div id="status" class="sub mono" style="margin-top:4px;min-height:14px;">SIGNAL READY</div>
        </div>

        <!-- TAB B1: HISTORY -->
        <div id="p2" class="pane">
          <div class="sec-rule">
            <span class="sec-code mono">SI-04</span>
            <span class="sec-title">Survey Log</span>
          </div>
          <div class="flex" style="margin-bottom:6px;">
            <input type="text" id="lblInput" placeholder="GHI CHÚ HẠNG MỤC (VD: TƯỜNG 1)..." style="flex:1;" onchange="pushCfg()">
          </div>
          <div id="statsBar" class="sub mono" style="margin-bottom:6px;">N=0 · SUM=0.000 M</div>
          <div class="flex" style="margin-bottom:6px;">
            <span class="sub mono">CLICK CHỌN · [⌨] NHẬP VCB</span>
            <div class="row">
              <button class="xs active" onclick="doExportCsv()">CSV</button>
              <button class="xs" onclick="sendCmd('clear')">CLEAR</button>
            </div>
          </div>
          <div id="histList" class="hist mono"></div>
        </div>

        <!-- TAB C1: PROJECT-BASED BACKUP & SYNCED PROJECT MANAGER -->
        <div id="p3" class="pane">
          <div class="sec-rule">
            <span class="sec-code mono">SI-05</span>
            <span class="sec-title">Sao Lưu & Quản Lý Theo Dự Án</span>
          </div>
          <div class="readout-box" style="padding:7px 9px;margin-bottom:7px;border-color:var(--strong);">
            <div class="flex" style="margin-bottom:4px;">
              <span id="activeProjBanner" class="mono" style="font-size:11px;font-weight:700;">📁 DỰ ÁN: ...</span>
              <button class="xs" onclick="reloadProjects(true)">↻ LÀM MỚI</button>
            </div>
            <div class="flex" style="margin-bottom:5px;">
              <input type="text" id="pcDrawName" value="BanVe_SketchUp" placeholder="Tên bản vẽ SketchUp..." style="flex:1;" onchange="savePcDrawName()">
              <button class="xs active" onclick="backupSketchUpToProject()">💾 LƯU .SKP+ĐO</button>
            </div>
            <div class="flex">
              <div id="brAutoBackupProj" class="bracket" onclick="toggleBracket('autoBackupProj')"><span class="bracket-box">[x]</span> TỰ SAO LƯU THEO DỰ ÁN</div>
              <button class="xs" onclick="openActiveProjFolder()">📂 THƯ MỤC</button>
            </div>
            <div id="projPathHint" class="sub mono" style="margin-top:3px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;"></div>
          </div>

          <div class="flex" style="margin-bottom:7px;">
            <input type="text" id="newProjInput" placeholder="Tên dự án mới (vd: Căn hộ 1204)..." style="flex:1;">
            <button class="xs active" onclick="createProjectPc()">+ TẠO DỰ ÁN</button>
          </div>
          <div id="projListBox" class="mono" style="max-height:290px;overflow-y:auto;"></div>
        </div>

        <!-- TAB D1: SIN MOBILE SYNC & GITHUB OTA -->
        <div id="p4" class="pane">
          <div class="sec-rule">
            <span class="sec-code mono">SI-06</span>
            <span class="sec-title">SIn Mobile & Drive Sync</span>
          </div>
          <div id="lanIpBox" class="ip-box mono">127.0.0.1:47835</div>
          <div id="gdriveBadge" class="sub mono" style="margin-bottom:8px;"></div>
          <div class="sub mono" style="line-height:1.65;">
            [1] MỞ APP <b>SIn</b> TRÊN ĐIỆN THOẠI (CÙNG WI-FI).<br>
            [2] BẤM <b>TÌM PC</b> ĐỂ KẾT NỐI ĐỊA CHỈ TRÊN.<br>
            [3] MỌI DỰ ÁN, BẢN VẼ & TRẠNG THÁI KHÓA TỰ ĐỘNG ĐỒNG BỘ 2 CHIỀU GIỮA ANDROID ↔ PC ↔ GOOGLE DRIVE.
          </div>

          <div class="sec-rule">
            <span class="sec-code mono">SI-07</span>
            <span class="sec-title">GitHub OTA Update</span>
          </div>
          <div class="flex" style="margin-bottom:6px;">
            <span class="mono" style="font-size:11px;font-weight:700;">VER: v4.2.1</span>
            <button class="xs active" onclick="checkGitHubUpdate(false)">KIỂM TRA UPDATE</button>
          </div>
          <div class="flex" style="margin-bottom:6px;">
            <input type="text" id="ghRepoInput" value="doanlongarx/SIn" placeholder="owner/repo" style="flex:1;" onchange="saveGhRepo()">
          </div>
          <div id="updStatus" class="sub mono" style="margin-bottom:6px;white-space:pre-wrap;">CHƯA KIỂM TRA GITHUB RELEASES</div>
          <div id="updActionBox" style="display:none;margin-bottom:6px;">
            <button id="btnDoUpdate" class="laser-btn" style="width:100%;" onclick="downloadAndInstallUpdate()">TẢI & CÀI BẢN MỚI</button>
          </div>
        </div>

        <div class="footer mono">
          <span id="logFooter" style="max-width:270px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">SIn-4.2.1</span>
          <span id="updBadge" style="cursor:pointer;" onclick="openTab(4)">SIn. v4.2.1</span>
        </div>

        <!-- NON-BLOCKING INLINE PROJECT ACTION MODAL (Rename / Confirm Delete) -->
        <div id="projModalOverlay" class="modal-overlay" onclick="if(event.target===this) closeProjModal()">
          <div class="modal-panel" style="max-height:220px;margin:auto;">
            <div class="modal-head">
              <span id="projModalTitle" class="mono" style="font-weight:700;font-size:11.5px;">XÁC NHẬN</span>
              <button class="xs" onclick="closeProjModal()">✕</button>
            </div>
            <div class="modal-body" style="padding:10px 12px;">
              <div id="projModalMsg" class="mono" style="font-size:11px;line-height:1.5;margin-bottom:8px;"></div>
              <input type="text" id="projModalInput" style="width:100%;display:none;" onkeydown="if(event.key==='Enter') submitProjModal(); else if(event.key==='Escape') closeProjModal();">
            </div>
            <div class="modal-foot">
              <button class="xs" onclick="closeProjModal()">HỦY</button>
              <button id="projModalOk" class="xs active" onclick="submitProjModal()">XÁC NHẬN</button>
            </div>
          </div>
        </div>

        <!-- FLOATING SYNCHRONIZED KEYBOARD PRESS HUD -->
        <div id="kbHud" class="kb-hud">
          <span id="kbHudText">PHÍM TẮT</span>
          <span id="kbHudKey" class="kb-hud-key">F2</span>
        </div>

        <!-- SETTINGS & SHORTCUTS MODAL -->
        <div id="settingsOverlay" class="modal-overlay" onclick="if(event.target===this) closeSettings()">
          <div class="modal-panel">
            <div class="modal-head">
              <span class="mono" style="font-weight:700;font-size:12px;">⚙ CÀI ĐẶT · SHORTCUTS</span>
              <button class="xs active" onclick="closeSettings()">✕ ĐÓNG</button>
            </div>
            <div class="modal-body">
              <div id="brShortcutsEnabled" class="bracket" style="margin-bottom:4px;" onclick="toggleShortcutsEnabled()"><span class="bracket-box">[x]</span> BẬT PHÍM TẮT BÀN PHÍM TOÀN CỤC (HOẠT ĐỘNG NGAY TRONG SKETCHUP)</div>
              <div class="sub mono" style="margin-bottom:6px;line-height:1.45;">
                Bấm vào ô phím bên phải rồi nhấn phím hoặc tổ hợp phím muốn gán (F1–F12, Ctrl/Alt/Shift + phím, Mũi tên, Numpad). Nhấn <b>ESC</b> để hủy · <b>✕</b> để xóa phím.
              </div>
              <div id="shortcutList" class="mono"></div>
            </div>
            <div class="modal-foot">
              <button class="xs" onclick="resetDefaultShortcuts()">↺ KHÔI PHỤC MẶC ĐỊNH</button>
              <button class="xs active" onclick="closeSettings()">✓ XONG</button>
            </div>
          </div>
        </div>

      <script>
        const API = 'http://127.0.0.1:47835';
        let lastSeq = 0, lastPlanSeq = 0, currentMm = 0, recent = [], lastAxis = '+x';
        let unit = 'mm', mode = 'single', cfgLoaded = false, offlineTicks = 0;
        let voiceStyle = 'mm', invertBasis = false, ttsAudio = null, ttsBlobUrl = null, ttsAbort = null, isContinuous = false, isSingleBusy = false, liveMm = 0, speakGen = 0;
        let state = {
          autoType: true, pressEnter: true, suffix: false, comma: false, autoDraw: false, voiceVi: true, voiceUnit: true,
          draftEdgeMode: true, draftKeepOrtho: true, draftAutoScale: true, draftAutoDim: true, draftAutoNext: false,
          autoBackupProj: true
        };
        let workspaceData = { activeProjectId: '', activeProjectDir: '', activeGdriveDir: '', projects: [], drawings: [] };
        let lastProjRefreshSig = '';
        let selectedEdgeInfo = { hasEdge: false };
        let lastSentAutoType = null;
        let pendingDownloadUrl = '';
        let updTimer = null;
        let autoCheckedUpd = false;

        // === PC KEYBOARD SHORTCUTS CATALOG & SYNCHRONIZED PRESS ENGINE ===
        const DEFAULT_SHORTCUTS = {
          single_measure: 'F2',
          laser_on: 'F3',
          laser_off: 'F4',
          continuous_toggle: 'F5',
          take_live: 'F6',
          draft_line: 'F7',
          draft_rect: 'F8',
          draft_select: 'F9',
          new_drawing: 'Ctrl+Shift+N',
          'axis_+y': 'Alt+Up',
          'axis_-y': 'Alt+Down',
          'axis_-x': 'Alt+Left',
          'axis_+x': 'Alt+Right',
          'axis_+z': 'Alt+PageUp',
          'axis_-z': 'Alt+PageDown',
          draw_wall: 'Alt+W',
          pushpull: 'Alt+P',
          close_face: 'Alt+C',
          reset_origin: 'Alt+O',
          flip_anchor: 'Alt+F',
          apply_dim: 'Alt+M',
          toggle_voice: 'Alt+V'
        };
        const SHORTCUT_GROUPS = [
          {
            title: 'ĐO THƯỚC LASER (NF-274S)',
            items: [
              { id: 'single_measure', label: 'Đo 1 phát · tự tắt', btn: 'btnSingle' },
              { id: 'laser_on', label: 'Bật tia ngắm', btn: 'btnLaserOn' },
              { id: 'laser_off', label: 'Tắt laser', btn: 'btnLaserOff' },
              { id: 'continuous_toggle', label: 'Đo liên tiếp (Bật/Tắt)', btn: 'btnCont' },
              { id: 'take_live', label: 'Lấy số đo (Live)', btn: 'btnTake' }
            ]
          },
          {
            title: 'HỒ SƠ & DRAFT 2D SKETCHUP',
            items: [
              { id: 'new_drawing', label: 'Tạo hồ sơ bản vẽ mới', btn: 'btnNewDoc' },
              { id: 'draft_line', label: 'Phác Line 2D', btn: 'btnDraftLine' },
              { id: 'draft_rect', label: 'Phác HCN 2D', btn: 'btnDraftRect' },
              { id: 'draft_select', label: 'Chọn cạnh gán đo (1 click)', btn: 'btnDraftSelect' },
              { id: 'flip_anchor', label: 'Đảo mốc cố định cạnh', btn: 'btnFlipAnchor' },
              { id: 'apply_dim', label: 'Áp dụng chuẩn DIM & Units', btn: 'btnApplyDim' }
            ]
          },
          {
            title: 'ĐIỀU HƯỚNG 2D (+X/-X/+Y/-Y) & TRỤC Z',
            items: [
              { id: 'axis_+y', label: 'Mũi tên lên (+Y)', btn: 'btnAxisPosY' },
              { id: 'axis_-y', label: 'Mũi tên xuống (-Y)', btn: 'btnAxisNegY' },
              { id: 'axis_-x', label: 'Mũi tên trái (-X)', btn: 'btnAxisNegX' },
              { id: 'axis_+x', label: 'Mũi tên phải (+X)', btn: 'btnAxisPosX' },
              { id: 'axis_+z', label: 'Trục Z lên (+Z)', btn: 'btnAxisPosZ' },
              { id: 'axis_-z', label: 'Trục Z xuống (-Z)', btn: 'btnAxisNegZ' }
            ]
          },
          {
            title: 'DỰNG HÌNH 3D & GIỌNG ĐỌC',
            items: [
              { id: 'draw_wall', label: 'Dựng tường 3D', btn: 'btnDrawWall' },
              { id: 'pushpull', label: 'Push/Pull Face', btn: 'btnPushPull' },
              { id: 'close_face', label: 'Khép kín mặt', btn: 'btnCloseFace' },
              { id: 'reset_origin', label: 'Đặt mốc vẽ (0,0)', btn: 'btnResetOrigin' },
              { id: 'toggle_voice', label: 'Bật/Tắt đọc tiếng Việt', btn: 'brVoiceVi' }
            ]
          }
        ];
        const ACTION_META = {};
        SHORTCUT_GROUPS.forEach(g => g.items.forEach(it => { ACTION_META[it.id] = it; }));

        let shortcutsEnabled = true;
        let shortcuts = Object.assign({}, DEFAULT_SHORTCUTS);
        let recordingActionId = null;
        let lastHotkeySeq = 0;
        let hudTimer = null;
        const pressTimestamps = {};
        const pressReleaseTimers = {};

        function prettyKeyLabel(combo) {
          if (!combo) return '';
          return combo
            .replace(/\bArrowUp\b|\bUp\b/g, '↑')
            .replace(/\bArrowDown\b|\bDown\b/g, '↓')
            .replace(/\bArrowLeft\b|\bLeft\b/g, '←')
            .replace(/\bArrowRight\b|\bRight\b/g, '→')
            .replace(/\bPageUp\b/g, 'PgUp')
            .replace(/\bPageDown\b/g, 'PgDn')
            .replace(/\bShift\b/g, '⇧')
            .replace(/\bNumpad/g, 'Num');
        }

        function updateKeycapBadges() {
          document.querySelectorAll('[data-sc]').forEach(el => {
            const aid = el.getAttribute('data-sc');
            const c = shortcutsEnabled ? (shortcuts[aid] || '') : '';
            el.textContent = prettyKeyLabel(c);
          });
        }

        function setShortcutPause(paused) {
          fetch(API + '/api/shortcuts/state', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ paused: !!paused })
          }).catch(() => {});
        }

        function isSettingsOpen() {
          const s1 = document.getElementById('settingsOverlay');
          const s2 = document.getElementById('projModalOverlay');
          return !!(s1 && s1.classList.contains('open')) || !!(s2 && s2.classList.contains('open'));
        }

        function isEditingText() {
          const ae = document.activeElement;
          if (!ae) return false;
          const tag = (ae.tagName || '').toUpperCase();
          return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT';
        }

        let pointerInsideDialog = true;
        function returnFocusToSketchUp(delayMs, onlyWhenOutside) {
          if (isSettingsOpen() || isEditingText()) return;
          setTimeout(() => {
            if (isSettingsOpen() || isEditingText()) return;
            if (onlyWhenOutside && pointerInsideDialog) return;
            try { if (document.activeElement && document.activeElement.blur) document.activeElement.blur(); } catch (e) {}
            try { sketchup.focus_viewport(); } catch (e) {}
          }, delayMs || 40);
        }

        // Auto-return focus to SketchUp viewport when pointer glides off SIn panel -> 1st click on any line turns BLUE immediately!
        document.addEventListener('mouseenter', () => { pointerInsideDialog = true; });
        document.addEventListener('mouseleave', () => {
          pointerInsideDialog = false;
          if (!isSettingsOpen() && !isEditingText()) {
            returnFocusToSketchUp(30, true);
          }
        });
        document.addEventListener('focusin', (e) => {
          const tag = (e.target && e.target.tagName || '').toUpperCase();
          if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') setShortcutPause(true);
        });
        document.addEventListener('focusout', () => {
          setTimeout(() => {
            if (!recordingActionId && !isEditingText()) setShortcutPause(false);
          }, 30);
        });

        function showKeyHud(actionId, combo) {
          const meta = ACTION_META[actionId];
          const hud = document.getElementById('kbHud');
          document.getElementById('kbHudText').textContent = '⌨ ' + (meta ? meta.label.toUpperCase() : actionId.toUpperCase());
          document.getElementById('kbHudKey').textContent = prettyKeyLabel(combo || shortcuts[actionId] || '');
          hud.classList.add('show');
          if (hudTimer) clearTimeout(hudTimer);
          hudTimer = setTimeout(() => hud.classList.remove('show'), 950);
        }

        function syncButtonPressEffect(actionId, phase, combo) {
          const meta = ACTION_META[actionId];
          const el = meta ? document.getElementById(meta.btn) : null;
          if (phase === 'down') {
            if (combo) showKeyHud(actionId, combo);
            if (!el) return;
            if (pressReleaseTimers[actionId]) { clearTimeout(pressReleaseTimers[actionId]); delete pressReleaseTimers[actionId]; }
            pressTimestamps[actionId] = Date.now();
            el.classList.add('kb-pressed');
            // Safety auto-release in case keyup wasn't seen
            pressReleaseTimers[actionId] = setTimeout(() => {
              el.classList.remove('kb-pressed');
              delete pressReleaseTimers[actionId];
            }, 900);
          } else {
            if (!el) return;
            const elapsed = Date.now() - (pressTimestamps[actionId] || 0);
            const remain = Math.max(0, 210 - elapsed);
            if (pressReleaseTimers[actionId]) clearTimeout(pressReleaseTimers[actionId]);
            pressReleaseTimers[actionId] = setTimeout(() => {
              el.classList.remove('kb-pressed');
              delete pressReleaseTimers[actionId];
            }, remain);
          }
        }

        function flashTap(actionId) {
          syncButtonPressEffect(actionId, 'down', '');
          setTimeout(() => syncButtonPressEffect(actionId, 'up', ''), 200);
        }

        function executeShortcutAction(actionId, handledByService) {
          if (!handledByService) {
            if (actionId === 'single_measure') triggerSingle();
            else if (actionId === 'laser_on') triggerLaserOn();
            else if (actionId === 'laser_off') triggerLaserOff();
            else if (actionId === 'continuous_toggle') toggleContinuous();
            else if (actionId === 'take_live') takeLiveReading();
          }
          if (actionId === 'new_drawing') createNewDrawing();
          else if (actionId === 'draft_line') startDraft('line');
          else if (actionId === 'draft_rect') startDraft('rect');
          else if (actionId === 'draft_select') startDraft('select');
          else if (actionId === 'flip_anchor') triggerFlipAnchor();
          else if (actionId === 'apply_dim') triggerApplyDim();
          else if (actionId.startsWith('axis_')) drawAxis(actionId.slice(5));
          else if (actionId === 'draw_wall') drawWall();
          else if (actionId === 'pushpull') doPushPull();
          else if (actionId === 'close_face') triggerCloseFace();
          else if (actionId === 'reset_origin') triggerResetOrigin();
          else if (actionId === 'toggle_voice') toggleBracket('voiceVi');
        }

        function handleIncomingHotkeyEvent(ev) {
          if (!ev || !ev.action) return;
          if (ev.phase === 'down') {
            if (ev.seq && ev.seq <= lastHotkeySeq) return;
            if (ev.seq) lastHotkeySeq = ev.seq;
            syncButtonPressEffect(ev.action, 'down', ev.key);
            executeShortcutAction(ev.action, !!ev.handled);
          } else if (ev.phase === 'up') {
            syncButtonPressEffect(ev.action, 'up', ev.key);
          }
        }

        // Instant <3ms SSE stream for synchronized keyboard press animation
        let hotkeyEs = null;
        function connectHotkeyStream() {
          if (hotkeyEs) { try { hotkeyEs.close(); } catch (e) {} }
          try {
            hotkeyEs = new EventSource(API + '/api/hotkey_stream');
            hotkeyEs.onmessage = (e) => {
              try { handleIncomingHotkeyEvent(JSON.parse(e.data)); } catch (err) {}
            };
            hotkeyEs.onerror = () => {
              try { hotkeyEs.close(); } catch (err) {}
              hotkeyEs = null;
              setTimeout(connectHotkeyStream, 2000);
            };
          } catch (e) {
            setTimeout(connectHotkeyStream, 2500);
          }
        }

        function normalizeDomKeyEvent(e) {
          const code = e.code || '';
          const key = e.key || '';
          if (['Control', 'Alt', 'Shift', 'Meta', 'OS'].includes(key)) return null;
          let main = '';
          if (/^F([1-9]|1[0-2])$/.test(key)) main = key;
          else if (/^Key([A-Z])$/.test(code)) main = code.slice(3);
          else if (/^Digit([0-9])$/.test(code)) main = code.slice(5);
          else if (code.startsWith('Numpad')) main = code;
          else if (key === 'ArrowUp') main = 'Up';
          else if (key === 'ArrowDown') main = 'Down';
          else if (key === 'ArrowLeft') main = 'Left';
          else if (key === 'ArrowRight') main = 'Right';
          else if (key === 'PageUp' || key === 'PageDown' || key === 'Home' || key === 'End' || key === 'Insert' || key === 'Tab') main = key;
          else if (key === ' ' || code === 'Space') main = 'Space';
          else if (['-', '=', '[', ']', ';', "'", ',', '.', '/', '`', '\\'].includes(key)) main = key;
          else if (key.length === 1) main = key.toUpperCase();
          else return null;

          const parts = [];
          if (e.ctrlKey) parts.push('Ctrl');
          if (e.altKey) parts.push('Alt');
          if (e.shiftKey) parts.push('Shift');
          parts.push(main);
          return parts.join('+');
        }

        function openSettings() {
          recordingActionId = null;
          document.getElementById('settingsOverlay').classList.add('open');
          setShortcutPause(true);
          renderShortcutList();
        }
        function closeSettings() {
          recordingActionId = null;
          document.getElementById('settingsOverlay').classList.remove('open');
          setShortcutPause(false);
          returnFocusToSketchUp(40);
        }
        function toggleShortcutsEnabled() {
          shortcutsEnabled = !shortcutsEnabled;
          const el = document.getElementById('brShortcutsEnabled');
          el.classList.toggle('off', !shortcutsEnabled);
          el.querySelector('.bracket-box').textContent = shortcutsEnabled ? '[x]' : '[ ]';
          updateKeycapBadges();
          saveShortcutsToService();
        }
        function startRecordShortcut(actionId) {
          recordingActionId = actionId;
          setShortcutPause(true);
          renderShortcutList();
        }
        function clearShortcut(actionId) {
          shortcuts[actionId] = '';
          if (recordingActionId === actionId) recordingActionId = null;
          updateKeycapBadges();
          renderShortcutList();
          saveShortcutsToService();
        }
        function resetDefaultShortcuts() {
          shortcuts = Object.assign({}, DEFAULT_SHORTCUTS);
          recordingActionId = null;
          updateKeycapBadges();
          renderShortcutList();
          saveShortcutsToService();
        }
        function saveShortcutsToService() {
          fetch(API + '/api/config', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ shortcuts: shortcuts, shortcuts_enabled: shortcutsEnabled })
          }).catch(() => {});
        }
        function renderShortcutList() {
          const enEl = document.getElementById('brShortcutsEnabled');
          if (enEl) {
            enEl.classList.toggle('off', !shortcutsEnabled);
            enEl.querySelector('.bracket-box').textContent = shortcutsEnabled ? '[x]' : '[ ]';
          }
          const wrap = document.getElementById('shortcutList');
          if (!wrap) return;
          let html = '';
          SHORTCUT_GROUPS.forEach(g => {
            html += `<div class="sc-group">${g.title}</div>`;
            g.items.forEach(it => {
              const isRec = (recordingActionId === it.id);
              const val = shortcuts[it.id] || '';
              const txt = isRec ? 'NHẤN PHÍM...' : (val ? prettyKeyLabel(val) : 'CHƯA GÁN');
              html += `<div class="sc-row">
                <span class="sc-name">${it.label}</span>
                <button class="xs sc-key-btn ${isRec ? 'recording' : (val ? 'active' : '')}" onclick="startRecordShortcut('${it.id}')">${txt}</button>
                <button class="xs" onclick="clearShortcut('${it.id}')" title="Xóa phím tắt">✕</button>
              </div>`;
            });
          });
          wrap.innerHTML = html;
        }

        window.addEventListener('keydown', (e) => {
          if (!recordingActionId) return;
          e.preventDefault();
          e.stopPropagation();
          if (e.key === 'Escape') {
            recordingActionId = null;
            renderShortcutList();
            return;
          }
          if (e.key === 'Backspace' || e.key === 'Delete') {
            clearShortcut(recordingActionId);
            return;
          }
          const combo = normalizeDomKeyEvent(e);
          if (!combo) return;
          // Auto-resolve duplicate shortcut binding cleanly
          Object.keys(shortcuts).forEach(k => {
            if (k !== recordingActionId && (shortcuts[k] || '').toUpperCase() === combo.toUpperCase()) {
              shortcuts[k] = '';
            }
          });
          shortcuts[recordingActionId] = combo;
          recordingActionId = null;
          updateKeycapBadges();
          renderShortcutList();
          saveShortcutsToService();
        }, true);

        function setTheme(t) {
          document.body.setAttribute('data-theme', t);
          try { localStorage.setItem('sin_theme', t); } catch (e) {}
          ['light','dark','blueprint'].forEach(k => document.getElementById('th_'+k).classList.toggle('active', k === t));
        }
        try {
          const savedT = localStorage.getItem('sin_theme');
          if (savedT) setTheme(savedT);
        } catch (e) {}

        function openTab(n) {
          [1,2,3,4].forEach(i => {
            const tb = document.getElementById('t'+i);
            const pn = document.getElementById('p'+i);
            if (tb) tb.classList.toggle('active', i===n);
            if (pn) pn.classList.toggle('active', i===n);
          });
          if (n === 3) reloadProjects(false);
        }

        function escHtml(s) {
          return String(s || '').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
        }

        async function reloadProjects(forceDisk) {
          try {
            const r = await fetch(API + '/api/projects' + (forceDisk ? '?reload=1' : ''), { cache: 'no-store' });
            const d = await r.json();
            if (d && d.ok) {
              workspaceData = d;
              renderProjectsUi();
            }
          } catch (e) {}
        }

        function renderProjectsUi() {
          const projs = workspaceData.projects || [];
          const draws = workspaceData.drawings || [];
          const activeId = workspaceData.activeProjectId || '';
          const activeProj = projs.find(p => p.id === activeId) || projs[0];
          const bEl = document.getElementById('activeProjBanner');
          if (bEl) bEl.textContent = activeProj ? ('📁 ' + activeProj.name + (activeProj.locked ? ' 🔒' : '')) : '📁 DỰ ÁN';
          const pHint = document.getElementById('projPathHint');
          if (pHint) {
            pHint.textContent = workspaceData.activeGdriveDir
              ? ('DRIVE: ' + workspaceData.activeGdriveDir)
              : ('LOCAL: ' + (workspaceData.activeProjectDir || ''));
          }
          const box = document.getElementById('projListBox');
          if (!box) return;
          if (projs.length === 0) {
            box.innerHTML = '<div class="sub" style="padding:8px;">CHƯA CÓ DỰ ÁN</div>';
            return;
          }
          let html = '';
          projs.forEach(p => {
            const isAct = p.id === activeId;
            const childDraws = draws.filter(x => x.projectId === p.id);
            const hasLockedChild = childDraws.some(x => x.locked);
            const canDelProj = !p.locked && !hasLockedChild && projs.length > 1;
            html += `<div class="proj-card">
              <div class="proj-head ${isAct ? 'active-proj' : ''}" onclick="selectProjectPc('${p.id}')">
                <span style="font-weight:700;font-size:11px;flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${isAct ? '▶ ' : '📁 '}${escHtml(p.name)} (${childDraws.length})</span>
                <div class="row" style="gap:3px;" onclick="event.stopPropagation()">
                  <button class="xs" onclick="toggleProjectLockPc('${p.id}', ${!p.locked})" title="${p.locked ? 'Mở khóa dự án' : 'Khóa chống xóa dự án'}">${p.locked ? '🔒' : '🔓'}</button>
                  <button class="xs" onclick="renameProjectPc('${p.id}', '${escHtml(p.name).replace(/'/g, '&#39;')}')" title="Đổi tên dự án">✎</button>
                  <button class="xs" ${canDelProj ? '' : 'disabled'} onclick="deleteProjectPc('${p.id}', '${escHtml(p.name).replace(/'/g, '&#39;')}')" title="${p.locked || hasLockedChild ? 'Đang khóa chống xóa' : 'Xóa dự án'}">✕</button>
                </div>
              </div>
              <div class="proj-body">`;
            if (childDraws.length === 0) {
              html += `<div class="sub" style="font-size:10px;">Chưa có bản đo/bản vẽ trong dự án này</div>`;
            } else {
              childDraws.forEach(dr => {
                const locked = !!(dr.locked || p.locked);
                const meta = dr.wallCount > 0 ? (`${dr.wallCount}W · CT:${dr.ceilingHeightMm}`) : (`${dr.measureCount || 0} số đo`);
                html += `<div class="draw-row">
                  <div style="flex:1;overflow:hidden;">
                    <div style="font-weight:700;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${dr.locked ? '🔒 ' : ''}${escHtml(dr.name)}</div>
                    <div class="sub" style="font-size:9.5px;">${meta} · ${escHtml(dr.source || 'SIn')}</div>
                  </div>
                  <div class="row" style="gap:3px;">
                    ${dr.wallCount > 0 ? `<button class="xs active" onclick="openDrawingInSu('${dr.id}','3d')">3D</button><button class="xs" onclick="openDrawingInSu('${dr.id}','2d')">2D</button>` : ''}
                    <button class="xs" onclick="toggleDrawingLockPc('${dr.id}', ${!dr.locked})" title="${dr.locked ? 'Mở khóa bản vẽ' : 'Khóa chống xóa bản vẽ'}">${dr.locked ? '🔒' : '🔓'}</button>
                    <button class="xs" ${locked ? 'disabled' : ''} onclick="deleteDrawingPc('${dr.id}', '${escHtml(dr.name).replace(/'/g, '&#39;')}')" title="${locked ? 'Đang khóa chống xóa' : 'Xóa bản vẽ lẻ'}">✕</button>
                  </div>
                </div>`;
              });
            }
            html += `</div></div>`;
          });
          box.innerHTML = html;
        }

        async function createProjectPc() {
          const inp = document.getElementById('newProjInput');
          const name = (inp.value || '').trim();
          if (!name) return;
          inp.value = '';
          const r = await fetch(API + '/api/projects/create', {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ name })
          });
          const d = await r.json();
          if (d.ok) setSuStatus('✓ ĐÃ TẠO DỰ ÁN: ' + d.project.name);
          reloadProjects(false);
        }

        async function selectProjectPc(id) {
          await fetch(API + '/api/projects/select', {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id })
          });
          reloadProjects(false);
        }

        async function toggleProjectLockPc(id, locked) {
          await fetch(API + '/api/projects/update', {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id, locked })
          });
          setSuStatus(locked ? '🔒 ĐÃ KHÓA DỰ ÁN CHỐNG XÓA' : '🔓 ĐÃ MỞ KHÓA DỰ ÁN');
          reloadProjects(false);
        }

        let projModalCallback = null;
        function openProjModal(title, msg, opts, onConfirm) {
          projModalCallback = onConfirm;
          document.getElementById('projModalTitle').textContent = title;
          document.getElementById('projModalMsg').textContent = msg;
          const inp = document.getElementById('projModalInput');
          const okBtn = document.getElementById('projModalOk');
          okBtn.textContent = (opts && opts.okLabel) || 'XÁC NHẬN';
          okBtn.className = 'xs ' + ((opts && opts.danger) ? 'laser-btn' : 'active');
          if (opts && opts.withInput) {
            inp.style.display = 'block';
            inp.value = opts.defaultValue || '';
          } else {
            inp.style.display = 'none';
            inp.value = '';
          }
          document.getElementById('projModalOverlay').classList.add('open');
          setShortcutPause(true);
          if (opts && opts.withInput) setTimeout(() => { inp.focus(); inp.select(); }, 25);
        }
        function closeProjModal() {
          projModalCallback = null;
          document.getElementById('projModalOverlay').classList.remove('open');
          setShortcutPause(false);
        }
        async function submitProjModal() {
          const cb = projModalCallback;
          const val = document.getElementById('projModalInput').value;
          closeProjModal();
          if (cb) await cb(val);
        }

        function renameProjectPc(id, oldName) {
          openProjModal('ĐỔI TÊN DỰ ÁN', 'Nhập tên mới cho dự án:', { withInput: true, defaultValue: oldName, okLabel: 'LƯU' }, async (nn) => {
            if (!nn || !nn.trim()) return;
            await fetch(API + '/api/projects/update', {
              method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id, name: nn.trim() })
            });
            setSuStatus('✓ ĐÃ ĐỔI TÊN DỰ ÁN: ' + nn.trim());
            reloadProjects(false);
          });
        }

        function deleteProjectPc(id, name) {
          openProjModal('XÓA DỰ ÁN?', 'Xóa dự án "' + name + '" cùng toàn bộ bản vẽ bên trong (và đồng bộ sang Android)?', { danger: true, okLabel: 'XÓA DỰ ÁN' }, async () => {
            const r = await fetch(API + '/api/projects/delete', {
              method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id })
            });
            const d = await r.json();
            if (!d.ok) setSuStatus('🔒 ' + (d.error || 'KHÔNG THỂ XÓA DỰ ÁN ĐANG KHÓA!'));
            else setSuStatus('✓ ĐÃ XÓA DỰ ÁN: ' + name);
            reloadProjects(false);
          });
        }

        async function toggleDrawingLockPc(id, locked) {
          await fetch(API + '/api/drawings/update', {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id, locked })
          });
          setSuStatus(locked ? '🔒 ĐÃ KHÓA BẢN VẼ' : '🔓 ĐÃ MỞ KHÓA BẢN VẼ');
          reloadProjects(false);
        }

        function deleteDrawingPc(id, name) {
          openProjModal('XÓA BẢN VẼ LẺ?', 'Xóa bản vẽ "' + name + '" khỏi dự án?', { danger: true, okLabel: 'XÓA' }, async () => {
            const r = await fetch(API + '/api/drawings/delete', {
              method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id })
            });
            const d = await r.json();
            if (!d.ok) setSuStatus('🔒 ' + (d.error || 'BẢN VẼ ĐANG KHÓA!'));
            else setSuStatus('✓ ĐÃ XÓA BẢN VẼ: ' + name);
            reloadProjects(false);
          });
        }

        async function openDrawingInSu(id, mode) {
          const r = await fetch(API + '/api/drawings/open', {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id, mode })
          });
          const d = await r.json();
          if (d.ok) setSuStatus('ĐANG DỰNG ' + mode.toUpperCase() + ': ' + d.name);
        }

        function savePcDrawName() {
          const nm = (document.getElementById('pcDrawName').value || 'BanVe_SketchUp').trim();
          fetch(API + '/api/config', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ active_pc_drawing_name: nm })
          }).catch(() => {});
        }

        async function backupSketchUpToProject() {
          const nm = (document.getElementById('pcDrawName').value || 'BanVe_SketchUp').trim();
          const r = await fetch(API + '/api/projects/backup_pc', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ name: nm, projectId: workspaceData.activeProjectId })
          });
          const d = await r.json();
          if (d.ok && d.targets) {
            sketchup.backup_skp_targets(d.targets.local || '', d.targets.gdrive || '');
            reloadProjects(false);
          }
        }

        function openActiveProjFolder() {
          const dir = workspaceData.activeGdriveDir || workspaceData.activeProjectDir || '';
          if (dir) sketchup.open_project_folder(dir);
        }
        function setSuStatus(s) { document.getElementById('status').textContent = s; }

        function renderBrackets() {
          const map = [
            ['brAutoType', state.autoType],
            ['brEnter', state.pressEnter],
            ['brSuffix', state.suffix],
            ['brComma', state.comma],
            ['brAutoDraw', state.autoDraw],
            ['brVoiceVi', state.voiceVi],
            ['brVoiceUnit', state.voiceUnit],
            ['brDraftEdge', state.draftEdgeMode],
            ['brDraftOrtho', state.draftKeepOrtho],
            ['brDraftScale', state.draftAutoScale],
            ['brDraftDim', state.draftAutoDim],
            ['brDraftNext', state.draftAutoNext],
            ['brAutoBackupProj', state.autoBackupProj]
          ];
          map.forEach(([id, val]) => {
            const el = document.getElementById(id);
            if (!el) return;
            el.classList.toggle('off', !val);
            el.querySelector('.bracket-box').textContent = val ? '[x]' : '[ ]';
          });
        }

        function syncEffectiveAutoType() {
          const eff = !!(state.autoType && !(state.draftEdgeMode && selectedEdgeInfo.hasEdge));
          if (eff === lastSentAutoType) return;
          lastSentAutoType = eff;
          fetch(API + '/api/config', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ auto_type: eff })
          }).catch(() => {});
        }

        function toggleDraftOpt(key) {
          state[key] = !state[key];
          renderBrackets();
          syncEffectiveAutoType();
        }

        window.onEdgeSelection = function(info) {
          selectedEdgeInfo = info || { hasEdge: false };
          const box = document.getElementById('edgeBox');
          const tEl = document.getElementById('edgeTitle');
          const sEl = document.getElementById('edgeSub');
          const pEl = document.getElementById('edgeProgress');
          if (selectedEdgeInfo.hasEdge) {
            box.style.borderColor = selectedEdgeInfo.measured ? '#16A34A' : 'var(--laser)';
            tEl.style.color = selectedEdgeInfo.measured ? '#16A34A' : 'var(--laser)';
            tEl.textContent = (selectedEdgeInfo.measured ? '[✓ ĐÃ ĐO] ' : '[● ĐANG CHỌN] ') + selectedEdgeInfo.lenMm + ' MM · ' + selectedEdgeInfo.angleDeg + '°';
            pEl.textContent = selectedEdgeInfo.totalCount ? ('ĐO ' + selectedEdgeInfo.doneCount + '/' + selectedEdgeInfo.totalCount) : '';
            sEl.textContent = state.draftEdgeMode
              ? ('BẤM ĐO TRÊN THƯỚC LASER ĐỂ NHẬP THẲNG VÀO CẠNH NÀY (' + (selectedEdgeInfo.flipped ? 'MỐC ←' : 'MỐC →') + ')')
              : 'BẬT [x] GÁN VÀO CẠNH CHỌN ĐỂ TỰ NHẬP KÍCH THƯỚC';
          } else {
            box.style.borderColor = 'var(--strong)';
            tEl.style.color = '';
            tEl.textContent = '[ ] CHƯA CHỌN CẠNH SKETCHUP';
            pEl.textContent = '';
            sEl.textContent = 'VẼ PHÁC 2D → CLICK CHỌN 1 CẠNH → BẤM ĐO TRÊN THƯỚC';
          }
          syncEffectiveAutoType();
        };

        function toggleBracket(key) {
          state[key] = !state[key];
          if (key === 'autoType') {
            try { localStorage.setItem('sin_user_auto_type', state.autoType ? '1' : '0'); } catch (e) {}
            lastSentAutoType = null;
          }
          renderBrackets();
          pushCfg();
        }
        function toggleAutoDraw() {
          state.autoDraw = !state.autoDraw;
          renderBrackets();
        }
        function setUnit(u) {
          unit = u;
          ['mm','cm','m'].forEach(k => document.getElementById('u_'+k).classList.toggle('active', k===u));
          pushCfg();
        }
        function setMode(m) {
          mode = m;
          document.getElementById('m_single').classList.toggle('active', m==='single');
          document.getElementById('m_rect').classList.toggle('active', m==='rect');
          pushCfg();
        }
        function setVoiceStyle(s) {
          voiceStyle = s;
          ['natural','decimal','mm'].forEach(k => document.getElementById('vs_'+k).classList.toggle('active', k===s));
          pushCfg();
        }
        function stopAllVoice() {
          if (ttsAbort) {
            try { ttsAbort.abort(); } catch (e) {}
            ttsAbort = null;
          }
          if (ttsAudio) {
            try { ttsAudio.pause(); ttsAudio.src = ''; } catch (e) {}
            ttsAudio = null;
          }
          if (ttsBlobUrl) {
            try { URL.revokeObjectURL(ttsBlobUrl); } catch (e) {}
            ttsBlobUrl = null;
          }
        }

        async function speakVi(mm) {
          if (mm === null || mm === undefined || mm < 0) return;
          const myGen = ++speakGen;
          stopAllVoice();
          try {
            const ctrl = new AbortController();
            ttsAbort = ctrl;
            const uFlag = state.voiceUnit ? '1' : '0';
            const url = API + '/api/tts?mm=' + encodeURIComponent(mm) + '&style=' + encodeURIComponent(voiceStyle) + '&unit=' + uFlag + '&t=' + Date.now();
            const r = await fetch(url, { signal: ctrl.signal, cache: 'no-store' });
            if (!r.ok || myGen !== speakGen) return;
            const blob = await r.blob();
            if (myGen !== speakGen) return;
            const burl = URL.createObjectURL(blob);
            stopAllVoice();
            if (myGen !== speakGen) { URL.revokeObjectURL(burl); return; }
            ttsBlobUrl = burl;
            const au = new Audio(burl);
            au.onended = () => { if (ttsAudio === au) stopAllVoice(); };
            ttsAudio = au;
            au.play().catch(() => {});
          } catch (e) {}
        }
        function toggleBasisInvert() {
          invertBasis = !invertBasis;
          pushCfg();
        }
        function triggerSingle() {
          if (isSingleBusy) return;
          isSingleBusy = true;
          const b = document.getElementById('btnSingle');
          b.disabled = true;
          const t = b.querySelector('.btn-txt');
          if (t) t.textContent = 'ĐANG ĐO 1 PHÁT...';
          sendCmd('single_measure');
          returnFocusToSketchUp(45);
        }
        function triggerLaserOn() {
          sendCmd('laser_on');
          returnFocusToSketchUp(45);
        }
        function triggerLaserOff() {
          sendCmd('laser_off');
          returnFocusToSketchUp(45);
        }
        function toggleContinuous() {
          sendCmd(isContinuous ? 'continuous_stop' : 'continuous_start');
          returnFocusToSketchUp(45);
        }
        function takeLiveReading() {
          if (!isContinuous) {
            setSuStatus('HÃY BẬT [ĐO LIÊN TIẾP] TRƯỚC RỒI BẤM [LẤY SỐ ĐO]');
            returnFocusToSketchUp(45);
            return;
          }
          if (liveMm > 0) {
            sendCmd('take_live');
          } else {
            setSuStatus('ĐANG CHỜ SỐ ĐO LIVE TỪ THƯỚC...');
          }
          returnFocusToSketchUp(45);
        }
        function createNewDrawing() {
          sendCmd('clear');
          currentMm = 0;
          lastSeq = 0;
          document.getElementById('valMm').textContent = '--- mm';
          document.getElementById('valM').textContent = '0.000 M  |  0.0 CM  ·  HỒ SƠ MỚI';
          sketchup.new_survey_file();
        }
        function startDraft(kind) {
          sketchup.start_draft_tool(kind);
          returnFocusToSketchUp(45);
        }
        function triggerFlipAnchor() {
          sketchup.flip_edge_anchor();
          returnFocusToSketchUp(45);
        }
        function triggerApplyDim() {
          sketchup.apply_dim_defaults();
          returnFocusToSketchUp(45);
        }
        function triggerCloseFace() {
          sketchup.close_face();
          returnFocusToSketchUp(45);
        }
        function triggerResetOrigin() {
          sketchup.reset_origin();
          returnFocusToSketchUp(45);
        }
        function pushCfg() {
          const effAutoType = !!(state.autoType && !(state.draftEdgeMode && selectedEdgeInfo.hasEdge));
          lastSentAutoType = effAutoType;
          fetch(API + '/api/config', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              auto_type: effAutoType, sketchup_only: true, unit, mode,
              press_enter: state.pressEnter, include_suffix: state.suffix,
              decimal_comma: state.comma,
              voice_vi: state.voiceVi, voice_style: voiceStyle, voice_unit: state.voiceUnit, invert_basis: invertBasis,
              auto_backup_project: state.autoBackupProj,
              offset_mm: parseInt(document.getElementById('cfgOffset').value || '0', 10) || 0,
              label: document.getElementById('lblInput').value || ''
            })
          }).catch(() => {});
        }
        function sendCmd(cmd, extra) {
          fetch(API + '/api/command', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(Object.assign({ cmd }, extra || {}))
          }).catch(() => sketchup.ensure_service());
        }
        function doScan() {
          const box = document.getElementById('scanBox');
          box.style.display = 'block';
          box.innerHTML = '<div class="sub">SCANNING NF27-*...</div>';
          sendCmd('scan');
        }
        function connectMac(mac) {
          document.getElementById('scanBox').style.display = 'none';
          sendCmd('reconnect', { mac });
        }
        function highlightActiveAxis(ax) {
          const map = { '+x':'btnAxisPosX', '-x':'btnAxisNegX', '+y':'btnAxisPosY', '-y':'btnAxisNegY', '+z':'btnAxisPosZ', '-z':'btnAxisNegZ' };
          Object.keys(map).forEach(k => {
            const el = document.getElementById(map[k]);
            if (el) el.classList.toggle('dir-active', k === ax);
          });
        }
        function drawAxis(ax) {
          lastAxis = ax;
          highlightActiveAxis(ax);
          if (currentMm > 0) sketchup.draw_axis(currentMm, ax, state.draftAutoDim);
          else setSuStatus('ĐÃ CHỌN HƯỚNG [' + ax.toUpperCase() + '] — HÃY ĐO SỐ ĐO');
          returnFocusToSketchUp(45);
        }
        function drawWall() {
          if (currentMm <= 0) { setSuStatus('NO WALL LENGTH'); returnFocusToSketchUp(45); return; }
          const t = parseInt(document.getElementById('wallThick').value, 10) || 110;
          const h = parseInt(document.getElementById('wallHeight').value, 10) || 3000;
          sketchup.draw_wall(currentMm, lastAxis, t, h);
          returnFocusToSketchUp(45);
        }
        function drawRectLast2() {
          if (recent.length >= 2) sketchup.draw_rect(recent[recent.length-2].mm, recent[recent.length-1].mm);
          else setSuStatus('NEED 2 MEASUREMENTS');
          returnFocusToSketchUp(45);
        }
        function doPushPull() {
          if (currentMm > 0) sketchup.pushpull(currentMm);
          else setSuStatus('NO VALUE FOR PUSH/PULL');
          returnFocusToSketchUp(45);
        }
        function typeVal(mm, ev) {
          if (ev) ev.stopPropagation();
          fetch(API + '/api/type', {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ mm })
          }).catch(() => {});
        }
        function pickVal(mm) {
          currentMm = mm;
          document.getElementById('valMm').textContent = mm + ' mm';
          document.getElementById('valM').textContent = (mm/1000).toFixed(3) + ' M  |  ' + (mm/10).toFixed(1) + ' CM  ·  HISTORY';
        }
        function doExportCsv() { sketchup.export_csv(JSON.stringify(recent)); }

        function saveGhRepo() {
          const repo = (document.getElementById('ghRepoInput').value || 'doanlongarx/SIn').trim();
          fetch(API + '/api/config', {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ github_repo: repo })
          }).catch(() => {});
        }

        async function checkGitHubUpdate(silent) {
          const repo = (document.getElementById('ghRepoInput').value || 'doanlongarx/SIn').trim();
          const st = document.getElementById('updStatus');
          const box = document.getElementById('updActionBox');
          if (!silent) st.textContent = 'ĐANG KIỂM TRA GITHUB (' + repo + ')...';
          try {
            const r = await fetch(API + '/api/update/check?repo=' + encodeURIComponent(repo), { cache: 'no-store' });
            const d = await r.json();
            if (!d.ok) {
              if (!silent) st.textContent = '[!] ' + (d.error || 'LỖI KIỂM TRA');
              box.style.display = 'none';
              return;
            }
            if (d.has_update && d.download_url) {
              pendingDownloadUrl = d.download_url;
              st.textContent = '[NEW] v' + d.latest_version + ' (' + d.asset_name + ')' + (d.notes ? '\n' + d.notes.slice(0, 220) : '');
              document.getElementById('btnDoUpdate').textContent = 'TẢI & CÀI ĐẶT v' + d.latest_version;
              box.style.display = 'block';
              const badge = document.getElementById('updBadge');
              badge.textContent = '[UPD v' + d.latest_version + ']';
              badge.style.color = 'var(--laser)';
              badge.style.fontWeight = '700';
            } else {
              box.style.display = 'none';
              if (!silent) st.textContent = '[x] ĐANG Ở BẢN MỚI NHẤT (v' + d.current_version + ')';
            }
          } catch (e) {
            if (!silent) st.textContent = '[!] KHÔNG KẾT NỐI ĐƯỢC DỊCH VỤ CẬP NHẬT';
          }
        }

        async function downloadAndInstallUpdate() {
          if (!pendingDownloadUrl) return;
          const st = document.getElementById('updStatus');
          st.textContent = 'ĐANG TẢI BẢN CẬP NHẬT TỪ GITHUB... 0%';
          await fetch(API + '/api/update/download', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ download_url: pendingDownloadUrl })
          });
          if (updTimer) clearInterval(updTimer);
          updTimer = setInterval(async () => {
            try {
              const r = await fetch(API + '/api/update/status', { cache: 'no-store' });
              const s = await r.json();
              if (s.status === 'downloading') {
                st.textContent = 'ĐANG TẢI TỪ GITHUB... ' + s.percent + '%';
              } else if (s.status === 'ready' && s.path) {
                clearInterval(updTimer); updTimer = null;
                st.textContent = 'ĐANG CÀI ĐẶT VÀO SKETCHUP...';
                sketchup.install_rbz_update(s.path);
              } else if (s.status === 'error') {
                clearInterval(updTimer); updTimer = null;
                st.textContent = '[!] LỖI TẢI: ' + (s.error || '');
              }
            } catch (e) {}
          }, 400);
        }

        async function fetchAndBuildPlan() {
          try {
            const r = await fetch(API + '/api/pending_plan', { cache: 'no-store' });
            const d = await r.json();
            if (d.plan) sketchup.build_plan_3d(JSON.stringify(d.plan));
          } catch (e) {}
        }

        function setDensity(level) {
          const dots = document.getElementById('densityBar').children;
          for (let i = 0; i < dots.length; i++) dots[i].classList.toggle('on', i < level);
        }

        async function poll() {
          try {
            const r = await fetch(API + '/api/latest', { cache: 'no-store' });
            const d = await r.json();
            offlineTicks = 0;

            const stEl = document.getElementById('connStatus');
            if (d.ble_connected) {
              stEl.textContent = '[x] BLE: ' + (d.device || 'NF-274S');
              setDensity(6);
            } else {
              stEl.textContent = '[ ] ' + (d.ble_status || 'WAIT BLE / MOBILE').toUpperCase();
              setDensity(2);
            }

            if (d.ip) document.getElementById('lanIpBox').textContent = d.ip + ':' + d.port;
            document.getElementById('gdriveBadge').textContent = d.gdrive_mounted
              ? '[x] GOOGLE DRIVE MIRROR: H:\\MY DRIVE\\SIN PROJECTS'
              : '[ ] LOCAL BACKUP ONLY';
            if (d.log) document.getElementById('logFooter').textContent = d.log;
            document.getElementById('rectHint').textContent = d.pending_rect_mm ? ('[RECT] L=' + d.pending_rect_mm + 'MM → WAIT WIDTH') : '';

            const bEl = document.getElementById('basisBadge');
            if (d.basis === 'rear') {
              bEl.textContent = 'MỐC: ĐUÔI THƯỚC ⇥';
              bEl.classList.add('active');
            } else if (d.basis === 'front') {
              bEl.textContent = 'MỐC: ⇤ ĐẦU THƯỚC';
              bEl.classList.remove('active');
            } else {
              bEl.textContent = 'MỐC: CHƯA RÕ';
              bEl.classList.remove('active');
            }
            const lTag = d.laser_on ? 'LASER:ON' : 'LASER:OFF';
            document.getElementById('basisRaw').textContent = lTag + ' · S0:' + (d.status_s0 || '--') + ' ↻';

            isContinuous = (d.measure_mode === 'continuous');
            isSingleBusy = (d.measure_mode === 'single_shot') || !!d.single_busy;
            liveMm = d.live_mm || 0;

            const btnSingle = document.getElementById('btnSingle');
            btnSingle.disabled = isSingleBusy || !d.ble_connected;
            btnSingle.querySelector('.btn-txt').textContent = isSingleBusy ? 'ĐANG ĐO 1 PHÁT...' : 'ĐO 1 PHÁT · TỰ TẮT';

            const btnLaserOn = document.getElementById('btnLaserOn');
            btnLaserOn.disabled = !d.ble_connected;
            btnLaserOn.classList.toggle('active', !!(d.laser_on && !isContinuous));

            const btnLaserOff = document.getElementById('btnLaserOff');
            btnLaserOff.disabled = !d.ble_connected;

            const btnCont = document.getElementById('btnCont');
            btnCont.disabled = !d.ble_connected || isSingleBusy;
            btnCont.querySelector('.btn-txt').textContent = isContinuous ? '■ DỪNG LIÊN TIẾP' : 'ĐO LIÊN TIẾP';
            btnCont.classList.toggle('laser-btn', isContinuous);
            btnCont.classList.toggle('active', false);

            const btnTake = document.getElementById('btnTake');
            btnTake.disabled = !(isContinuous && liveMm > 0);
            btnTake.querySelector('.btn-txt').textContent = (isContinuous && liveMm > 0) ? ('LẤY ' + liveMm + ' MM') : 'LẤY SỐ ĐO';

            const valEl = document.getElementById('valMm');
            if (isContinuous) {
              valEl.style.color = 'var(--laser)';
              if (liveMm > 0) {
                valEl.textContent = liveMm + ' mm';
                document.getElementById('valM').textContent =
                  (liveMm/1000).toFixed(3) + ' M  |  ' + (liveMm/10).toFixed(1) + ' CM  ·  [LIVE · CHỈ HIỂN THỊ · BẤM LẤY SỐ ĐO]';
              } else {
                valEl.textContent = '... mm';
                document.getElementById('valM').textContent = '[LIVE · ĐANG ĐO LIÊN TIẾP · CHƯA LẤY VÀO BẢN VẼ]';
              }
            } else if (isSingleBusy) {
              valEl.style.color = 'var(--laser)';
              document.getElementById('valM').textContent = '[ĐANG BẮN LASER ĐO 1 PHÁT...]';
            } else {
              valEl.style.color = '';
            }

            if (!cfgLoaded && d.config) {
              cfgLoaded = true;
              let savedAuto = null;
              try { savedAuto = localStorage.getItem('sin_user_auto_type'); } catch (e) {}
              state.autoType = savedAuto !== null ? (savedAuto === '1') : !!d.config.auto_type;
              state.pressEnter = !!d.config.press_enter;
              state.suffix = !!d.config.include_suffix;
              state.comma = !!d.config.decimal_comma;
              state.voiceVi = d.config.voice_vi !== false;
              state.voiceUnit = d.config.voice_unit !== false;
              state.autoBackupProj = d.config.auto_backup_project !== false;
              if (d.config.active_pc_drawing_name) document.getElementById('pcDrawName').value = d.config.active_pc_drawing_name;
              voiceStyle = d.config.voice_style || 'mm';
              invertBasis = !!d.config.invert_basis;
              ['mm','natural','decimal'].forEach(k => document.getElementById('vs_'+k).classList.toggle('active', k===voiceStyle));
              document.getElementById('cfgOffset').value = d.config.offset_mm || 0;
              unit = d.config.unit || 'mm';
              mode = d.config.mode || 'single';
              if (d.config.github_repo) document.getElementById('ghRepoInput').value = d.config.github_repo;
              if (d.config.shortcuts && typeof d.config.shortcuts === 'object') {
                shortcuts = Object.assign({}, DEFAULT_SHORTCUTS, d.config.shortcuts);
              }
              shortcutsEnabled = d.config.shortcuts_enabled !== false;
              updateKeycapBadges();
              ['mm','cm','m'].forEach(k => document.getElementById('u_'+k).classList.toggle('active', k===unit));
              document.getElementById('m_single').classList.toggle('active', mode==='single');
              document.getElementById('m_rect').classList.toggle('active', mode==='rect');
              renderBrackets();
              if (!autoCheckedUpd) { autoCheckedUpd = true; setTimeout(() => checkGitHubUpdate(true), 1200); }
            }

            // Fallback hotkey catch if SSE was momentarily reconnecting
            if (d.last_hotkey && d.last_hotkey.seq && d.last_hotkey.seq > lastHotkeySeq) {
              if ((Date.now() / 1000) - (d.last_hotkey.ts || 0) < 1.5) {
                handleIncomingHotkeyEvent(d.last_hotkey);
                setTimeout(() => syncButtonPressEffect(d.last_hotkey.action, 'up', d.last_hotkey.key), 220);
              } else {
                lastHotkeySeq = d.last_hotkey.seq;
              }
            }

            const projSig = (d.active_project_id || '') + ':' + (d.project_count || 0) + ':' + (d.drawing_count || 0);
            if (projSig !== lastProjRefreshSig) {
              lastProjRefreshSig = projSig;
              reloadProjects(false);
            }

            if (d.plan_seq && d.plan_seq !== lastPlanSeq) {
              lastPlanSeq = d.plan_seq;
              fetchAndBuildPlan();
            }

            const box = document.getElementById('scanBox');
            if (box.style.display === 'block' && !d.is_scanning) {
              const devs = d.scanned_devices || [];
              box.innerHTML = devs.length === 0
                ? '<div class="sub">NO NF27-* FOUND</div>'
                : devs.map(x => `<div class="scan-item" onclick="connectMac('${x.mac}')"><b>${x.name}</b><span>${x.mac} →</span></div>`).join('');
            }

            recent = d.recent || [];
            if (d.seq && d.seq !== lastSeq && d.latest) {
              const isFirstSync = (lastSeq === 0);
              lastSeq = d.seq;
              currentMm = d.latest.mm;
              if (!isContinuous) {
                document.getElementById('valMm').textContent = currentMm + ' mm';
                document.getElementById('valM').textContent =
                  (currentMm/1000).toFixed(3) + ' M  |  ' + (currentMm/10).toFixed(1) + ' CM  ·  ' + (d.latest.source || '').toUpperCase();
              } else {
                setSuStatus('✓ ĐÃ LẤY SỐ ĐO: ' + currentMm + ' MM');
              }
              if (!isFirstSync && state.voiceVi) speakVi(currentMm);
              if (!isFirstSync && state.draftEdgeMode && selectedEdgeInfo.hasEdge) {
                sketchup.apply_edge_measure(currentMm, state.draftKeepOrtho, state.draftAutoScale, state.draftAutoDim, state.draftAutoNext);
              } else if (!isFirstSync && state.autoDraw) {
                sketchup.draw_axis(currentMm, lastAxis, state.draftAutoDim);
              }
            }

            const totalM = recent.reduce((a, b) => a + b.mm, 0) / 1000;
            let st = `N=${recent.length} · SUM=${totalM.toFixed(3)}M`;
            if (recent.length >= 2) st += ` · A=${((recent[recent.length-1].mm/1000)*(recent[recent.length-2].mm/1000)).toFixed(2)}M²`;
            if (recent.length >= 3) st += ` · V=${((recent[recent.length-1].mm/1000)*(recent[recent.length-2].mm/1000)*(recent[recent.length-3].mm/1000)).toFixed(2)}M³`;
            document.getElementById('statsBar').textContent = st;

            const hl = document.getElementById('histList');
            hl.innerHTML = recent.slice().reverse().map(x =>
              `<div class="hist-item" onclick="pickVal(${x.mm})">
                 <span>#${x.seq} ${x.label || x.source}</span>
                 <span><b>${x.mm}</b> <button class="xs" onclick="typeVal(${x.mm}, event)">⌨</button></span>
               </div>`
            ).join('') || '<div class="sub" style="padding:8px;">EMPTY LOG</div>';
          } catch (e) {
            offlineTicks++;
            document.getElementById('connStatus').textContent = '[ ] STARTING SERVICE...';
            setDensity(1);
            if (offlineTicks === 5) sketchup.ensure_service();
          }
        }
        renderBrackets();
        updateKeycapBadges();
        connectHotkeyStream();
        try { sketchup.sync_edge_selection(); } catch (e) {}
        async function pollLoop() {
          await poll();
          setTimeout(pollLoop, 110);
        }
        pollLoop();
      </script>
      </body>
      </html>
    HTML
  end

  unless file_loaded?(__FILE__)
    Sketchup.add_observer(QuitObserver.new)

    menu = UI.menu('Extensions')
    menu.add_item('SIn — Đo Hiện Trạng Laser') { show_dialog }

    tb = UI::Toolbar.new('SIn')
    cmd = UI::Command.new('SIn') { show_dialog }
    icon_path = File.join(PLUGIN_DIR, 'icon.svg')
    if File.exist?(icon_path)
      cmd.small_icon = icon_path
      cmd.large_icon = icon_path
    end
    cmd.tooltip = 'SIn — Đo Hiện Trạng Laser (NF-274S & SIn Mobile)'
    cmd.status_bar_text = 'Mở SIn (BLE NF-274S + VCB + Dựng 3D hiện trạng)'
    tb.add_item(cmd)
    tb.restore

    file_loaded(__FILE__)
  end
end
