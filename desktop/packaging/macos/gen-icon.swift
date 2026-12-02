import AppKit
import CoreGraphics
import Foundation

// Renders a crisp Hunt Desktop macOS .iconset (dark tactical radar + glowing cyan sweep + H emblem)
// using built-in CoreGraphics (zero external dependencies).
guard CommandLine.arguments.count == 2 else {
    fputs("Usage: gen-icon.swift <out.iconset>\n", stderr)
    exit(1)
}
let outDir = URL(fileURLWithPath: CommandLine.arguments[1])
try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)

func renderIcon(size px: Int) -> Data {
    let s = CGFloat(px)
    let rep = NSBitmapImageRep(
        bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: px,
        bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
        colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0
    )!
    NSGraphicsContext.saveGraphicsState()
    let ctx = NSGraphicsContext(bitmapImageRep: rep)!
    NSGraphicsContext.current = ctx
    let cg = ctx.cgContext

    // Squircle dark background
    let pad = s * 0.06
    let rect = CGRect(x: pad, y: pad, width: s - pad * 2, height: s - pad * 2)
    let corner = s * 0.22
    let bgPath = CGPath(roundedRect: rect, cornerWidth: corner, cornerHeight: corner, transform: nil)
    cg.saveGState()
    cg.addPath(bgPath)
    cg.clip()

    let cs = CGColorSpaceCreateDeviceRGB()
    let bgGrad = CGGradient(
        colorsSpace: cs,
        colors: [
            CGColor(red: 0.04, green: 0.08, blue: 0.13, alpha: 1.0),
            CGColor(red: 0.02, green: 0.04, blue: 0.07, alpha: 1.0),
        ] as CFArray,
        locations: [0.0, 1.0]
    )!
    cg.drawLinearGradient(bgGrad, start: CGPoint(x: 0, y: s), end: CGPoint(x: s, y: 0), options: [])

    let cx = s * 0.5, cy = s * 0.5

    // Subtle cyan radar sweep sector
    cg.saveGState()
    cg.move(to: CGPoint(x: cx, y: cy))
    cg.addArc(center: CGPoint(x: cx, y: cy), radius: s * 0.36, startAngle: .pi * 0.12, endAngle: .pi * 0.48, clockwise: false)
    cg.closePath()
    cg.setFillColor(CGColor(red: 0.33, green: 0.88, blue: 0.76, alpha: 0.18))
    cg.fillPath()
    cg.restoreGState()

    // Concentric radar rings
    cg.setStrokeColor(CGColor(red: 0.33, green: 0.88, blue: 0.76, alpha: 0.34))
    cg.setLineWidth(max(1.0, s * 0.012))
    for frac in [0.16, 0.26, 0.36] as [CGFloat] {
        let r = s * frac
        cg.strokeEllipse(in: CGRect(x: cx - r, y: cy - r, width: r * 2, height: r * 2))
    }

    // Crosshairs
    cg.setStrokeColor(CGColor(red: 0.33, green: 0.88, blue: 0.76, alpha: 0.22))
    cg.setLineWidth(max(1.0, s * 0.008))
    cg.move(to: CGPoint(x: cx - s * 0.38, y: cy)); cg.addLine(to: CGPoint(x: cx + s * 0.38, y: cy))
    cg.move(to: CGPoint(x: cx, y: cy - s * 0.38)); cg.addLine(to: CGPoint(x: cx, y: cy + s * 0.38))
    cg.strokePath()

    // Bright threat blip dot
    let blipR = s * 0.036
    let bx = cx + s * 0.17, by = cy + s * 0.18
    cg.setFillColor(CGColor(red: 1.0, green: 0.35, blue: 0.44, alpha: 1.0))
    cg.fillEllipse(in: CGRect(x: bx - blipR, y: by - blipR, width: blipR * 2, height: blipR * 2))

    // Bold tactical 'H' centerpiece
    let barW = s * 0.085
    let barH = s * 0.34
    let gap = s * 0.12
    cg.setFillColor(CGColor(red: 0.33, green: 0.88, blue: 0.76, alpha: 0.96))
    cg.fill(CGRect(x: cx - gap - barW / 2, y: cy - barH / 2, width: barW, height: barH))
    cg.fill(CGRect(x: cx + gap - barW / 2, y: cy - barH / 2, width: barW, height: barH))
    cg.fill(CGRect(x: cx - gap, y: cy - barW * 0.42, width: gap * 2, height: barW * 0.84))

    cg.restoreGState()

    // Subtle crisp cyan border
    cg.addPath(bgPath)
    cg.setStrokeColor(CGColor(red: 0.33, green: 0.88, blue: 0.76, alpha: 0.55))
    cg.setLineWidth(max(1.0, s * 0.016))
    cg.strokePath()

    NSGraphicsContext.restoreGraphicsState()
    return rep.representation(using: .png, properties: [:])!
}

let specs: [(String, Int)] = [
    ("icon_16x16.png", 16), ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32), ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128), ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256), ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512), ("icon_512x512@2x.png", 1024),
]
for (name, px) in specs {
    try renderIcon(size: px).write(to: outDir.appendingPathComponent(name))
}
