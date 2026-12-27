# SIn — All-in-One SketchUp Architectural Laser Survey Plugin
require 'sketchup.rb'
require 'extensions.rb'

module SInLaserPlugin
  unless file_loaded?(__FILE__)
    ex = SketchupExtension.new('SIn — Đo Hiện Trạng Laser', 'SIn/main')
    ex.description = 'SIn: Kết nối trực tiếp thước laser Bluetooth NF-274S và app điện thoại SIn để đo hiện trạng, dựng 3D tường/cửa đi/cửa sổ/dầm và nhập kích thước vào SketchUp.'
    ex.version     = '4.0.1'
    ex.creator     = 'SIn.'
    Sketchup.register_extension(ex, true)
    file_loaded(__FILE__)
  end
end
