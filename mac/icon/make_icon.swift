import AppKit

// 画出 Mac 应用图标 AppIcon.icns，样子和手机端图标一样：深绿底，白色手机轮廓，绿色屏幕。
// 用法：swift mac/icon/make_icon.swift
// 图形坐标照抄安卓的 ic_launcher_foreground.xml，那边改了这里要跟着改。

/** 画布边长。所有尺寸先按 1024 算，再整体缩放到各个大小。 */
let canvas: CGFloat = 1024
/** 深绿底板在画布里的位置，四周留白是 macOS 图标的习惯。 */
let plate = NSRect(x: 100, y: 100, width: 824, height: 824)
/** 安卓图标 108 见方，桌面上只露出中间一块。这里取中间的 80 铺满底板，四周比手机上多留一点边。 */
let visible: CGFloat = 80
let unit = plate.width / visible
let inset = (108 - visible) / 2

/**
 把安卓图标里的一个矩形换成画布上的矩形。
 参数是安卓坐标系里的左、上、右、下，原点在左上角。
 返回值是 macOS 坐标系里的矩形，原点在左下角。
 */
func rect(_ left: CGFloat, _ top: CGFloat, _ right: CGFloat, _ bottom: CGFloat) -> NSRect {
    NSRect(
        x: plate.minX + (left - inset) * unit,
        y: plate.maxY - (bottom - inset) * unit,
        width: (right - left) * unit,
        height: (bottom - top) * unit
    )
}

/**
 画一张指定像素大小的图标。
 参数 pixels 是边长。返回值是 PNG 数据。
 */
func render(_ pixels: Int) -> Data {
    let bitmap = NSBitmapImageRep(
        bitmapDataPlanes: nil, pixelsWide: pixels, pixelsHigh: pixels,
        bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
        colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0
    )!
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: bitmap)
    let scale = NSAffineTransform()
    scale.scale(by: CGFloat(pixels) / canvas)
    scale.concat()

    // ------------ 深绿色圆角底板，带一点投影 ---------------
    let shadow = NSShadow()
    shadow.shadowColor = NSColor.black.withAlphaComponent(0.3)
    shadow.shadowOffset = NSSize(width: 0, height: -10)
    shadow.shadowBlurRadius = 20
    shadow.set()
    NSColor(red: 0x16 / 255, green: 0x35 / 255, blue: 0x2C / 255, alpha: 1).setFill()
    NSBezierPath(roundedRect: plate, xRadius: 185, yRadius: 185).fill()
    NSShadow().set()

    // ------------ 白色手机轮廓 ---------------
    let white = NSColor(red: 0xF4 / 255, green: 0xF7 / 255, blue: 0xF5 / 255, alpha: 1)
    white.setStroke()
    let body = NSBezierPath(roundedRect: rect(30, 24, 78, 84), xRadius: 8 * unit, yRadius: 8 * unit)
    body.lineWidth = 4 * unit
    body.stroke()

    // ------------ 绿色屏幕和底部的小圆点 ---------------
    NSColor(red: 0x1F / 255, green: 0x8A / 255, blue: 0x70 / 255, alpha: 1).setFill()
    NSBezierPath(roundedRect: rect(44, 34, 64, 66), xRadius: 2 * unit, yRadius: 2 * unit).fill()
    white.setFill()
    NSBezierPath(ovalIn: rect(51, 75, 57, 81)).fill()

    NSGraphicsContext.restoreGraphicsState()
    return bitmap.representation(using: .png, properties: [:])!
}

// ------------ 生成各个尺寸，再打包成 icns ---------------
let folder = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
let iconset = folder.appendingPathComponent("AppIcon.iconset")
try? FileManager.default.removeItem(at: iconset)
try FileManager.default.createDirectory(at: iconset, withIntermediateDirectories: true)
for size in [16, 32, 128, 256, 512] {
    try render(size).write(to: iconset.appendingPathComponent("icon_\(size)x\(size).png"))
    try render(size * 2).write(to: iconset.appendingPathComponent("icon_\(size)x\(size)@2x.png"))
}
let pack = Process()
pack.executableURL = URL(fileURLWithPath: "/usr/bin/iconutil")
pack.arguments = ["-c", "icns", iconset.path, "-o", folder.appendingPathComponent("AppIcon.icns").path]
try pack.run()
pack.waitUntilExit()
try FileManager.default.removeItem(at: iconset)
print(pack.terminationStatus == 0 ? "图标已生成 \(folder.path)/AppIcon.icns" : "iconutil 打包失败")
