import CoreGraphics
import CoreImage
import Foundation
import ImageIO

func generateQR(text: String, outPath: String) -> Bool {
    guard let data = text.data(using: .utf8),
          let filter = CIFilter(name: "CIQRCodeGenerator") else {
        return false
    }
    filter.setValue(data, forKey: "inputMessage")
    filter.setValue("M", forKey: "inputCorrectionLevel")
    guard let output = filter.outputImage else {
        return false
    }
    let scale: CGFloat = 10.0
    let scaled = output.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
    let context = CIContext()
    guard let cgImage = context.createCGImage(scaled, from: scaled.extent) else {
        return false
    }
    let url = URL(fileURLWithPath: outPath) as CFURL
    guard let dest = CGImageDestinationCreateWithURL(url, "public.png" as CFString, 1, nil) else {
        return false
    }
    CGImageDestinationAddImage(dest, cgImage, nil)
    return CGImageDestinationFinalize(dest)
}

if CommandLine.arguments.count != 3 {
    fputs("Usage: qr.swift <text> <output.png>\n", stderr)
    exit(2)
}

if !generateQR(text: CommandLine.arguments[1], outPath: CommandLine.arguments[2]) {
    fputs("Failed to generate QR code\n", stderr)
    exit(1)
}
