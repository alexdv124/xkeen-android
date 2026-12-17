import AppKit

// Draw the XKeen shield at each icon size with the macOS rounded square inset.
for base in [16, 32, 128, 256, 512] {
    for scale in [1, 2] {
        let pixels = base * scale
        let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: pixels, pixelsHigh: pixels,
                                   bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                                   colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
        NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
        let context = NSGraphicsContext.current!.cgContext
        context.scaleBy(x: CGFloat(pixels)/1024, y: CGFloat(pixels)/1024)
        let tile = NSBezierPath(roundedRect: NSRect(x: 100, y: 100, width: 824, height: 824), xRadius: 186, yRadius: 186)
        NSGradient(starting: NSColor(srgbRed: 0.15, green: 0.57, blue: 0.97, alpha: 1),
                   ending: NSColor(srgbRed: 0.03, green: 0.14, blue: 0.39, alpha: 1))!.draw(in: tile, angle: -83)
        func shield(_ factor: CGFloat) -> NSBezierPath {
            let path = NSBezierPath()
            func point(_ x: CGFloat, _ y: CGFloat) -> NSPoint { NSPoint(x: 512+x*factor, y: 512+y*factor) }
            path.move(to: point(0, 274))
            path.line(to: point(230, 176))
            path.line(to: point(230, 0))
            path.curve(to: point(0,-286), controlPoint1: point(230,-134), controlPoint2: point(130,-227))
            path.curve(to: point(-230,0), controlPoint1: point(-130,-227), controlPoint2: point(-230,-134))
            path.line(to: point(-230,176))
            path.close()
            return path
        }
        NSColor.white.setFill()
        shield(1).fill()
        NSColor(srgbRed: 0.35, green: 0.68, blue: 1, alpha: 1).setFill()
        shield(0.56).fill()
        NSGraphicsContext.current = nil
        let suffix = scale == 1 ? "" : "@2x"
        let url = URL(fileURLWithPath: "build/XKeen.iconset/icon_\(base)x\(base)\(suffix).png")
        try rep.representation(using: .png, properties: [:])!.write(to: url)
    }
}
