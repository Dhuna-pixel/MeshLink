import Foundation
import SwiftUI
import CoreImage
import CoreImage.CIFilterBuiltins
import AVFoundation

// MARK: - PairingQr (matches Android PairingQr.kt: ML2Z: / ML2B: / raw JSON)

enum PairingQr {
    static let binaryPrefix = "ML2B:"
    static let deflatedPrefix = "ML2Z:"
    static let maxDecompressed = 12_000

    static func encodeCardPayload(_ card: PeerCard) -> String {
        let rawJson = card.export()
        let packed = packBinary(card)
        let binaryCandidate = binaryPrefix + packed.b64
        var candidates = [rawJson, binaryCandidate]
        if let deflated = ZlibCodec.compress(packed) {
            candidates.append(deflatedPrefix + deflated.b64)
        }
        return candidates.min(by: { $0.count < $1.count }) ?? rawJson
    }

    static func decodeCardPayload(_ raw: String) throws -> PeerCard {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (1...8_000).contains(trimmed.count) else {
            throw NSError(domain: "PairingQr", code: 1, userInfo: [NSLocalizedDescriptionKey: "QR payload size out of bounds"])
        }
        if trimmed.hasPrefix(deflatedPrefix) {
            let b64 = String(trimmed.dropFirst(deflatedPrefix.count))
            guard let compressed = Data(b64: b64),
                  let packed = ZlibCodec.decompress(compressed, maxBytes: maxDecompressed) else {
                throw NSError(domain: "PairingQr", code: 2, userInfo: [NSLocalizedDescriptionKey: "Could not decompress QR card"])
            }
            return try unpackBinary(packed)
        } else if trimmed.hasPrefix(binaryPrefix) {
            let b64 = String(trimmed.dropFirst(binaryPrefix.count))
            guard let packed = Data(b64: b64) else {
                throw NSError(domain: "PairingQr", code: 3, userInfo: [NSLocalizedDescriptionKey: "Invalid binary QR card"])
            }
            return try unpackBinary(packed)
        } else {
            return try PeerCard.parse(trimmed)
        }
    }

    private static func packBinary(_ card: PeerCard) -> Data {
        let idBytes = Data(card.id.utf8)
        let nameBytes = Data(card.name.utf8)
        let certBytes = Data(b64: card.certificate) ?? Data()
        let encBytes = Data(b64: card.encryption) ?? Data()
        var out = Data()
        out.append(UInt8(card.version))
        out.appendBE(UInt16(idBytes.count)); out.append(idBytes)
        out.appendBE(UInt16(nameBytes.count)); out.append(nameBytes)
        out.appendBE(UInt16(certBytes.count)); out.append(certBytes)
        out.appendBE(UInt16(encBytes.count)); out.append(encBytes)
        return out
    }

    private static func unpackBinary(_ bytes: Data) throws -> PeerCard {
        guard (10...maxDecompressed).contains(bytes.count) else {
            throw NSError(domain: "PairingQr", code: 4, userInfo: [NSLocalizedDescriptionKey: "Binary card size invalid"])
        }
        var offset = 0
        let version = Int(bytes[bytes.startIndex + offset]); offset += 1

        func readField(minLen: Int, maxLen: Int) throws -> Data {
            guard offset + 2 <= bytes.count else {
                throw NSError(domain: "PairingQr", code: 5, userInfo: [NSLocalizedDescriptionKey: "Truncated QR card"])
            }
            let len = Int(bytes.readBEUInt16(at: offset)); offset += 2
            guard (minLen...maxLen).contains(len), offset + len <= bytes.count else {
                throw NSError(domain: "PairingQr", code: 6, userInfo: [NSLocalizedDescriptionKey: "QR field length out of bounds"])
            }
            let slice = bytes.subdata(in: (bytes.startIndex + offset)..<(bytes.startIndex + offset + len))
            offset += len
            return slice
        }

        let id = String(data: try readField(minLen: 1, maxLen: 80), encoding: .utf8) ?? ""
        let name = String(data: try readField(minLen: 0, maxLen: 256), encoding: .utf8) ?? ""
        let cert = try readField(minLen: 1, maxLen: 4096)
        let enc = try readField(minLen: 1, maxLen: 4096)
        guard offset == bytes.count else {
            throw NSError(domain: "PairingQr", code: 7, userInfo: [NSLocalizedDescriptionKey: "Trailing bytes in QR card"])
        }
        return try PeerCard.parse(PeerCard(version: version, id: id, name: name, certificate: cert.b64, encryption: enc.b64).export())
    }

    static func generateImage(for payload: String) -> UIImage? {
        let context = CIContext()
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(payload.utf8)
        filter.correctionLevel = "L"
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 10, y: 10))
        guard let cgImage = context.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cgImage)
    }
}

// MARK: - SwiftUI QR Camera Scanner (AVFoundation)

struct QrScannerRepresentable: UIViewControllerRepresentable {
    var onScanned: (String) -> Void

    func makeUIViewController(context: Context) -> QrScannerViewController {
        let vc = QrScannerViewController()
        vc.onScanned = onScanned
        return vc
    }

    func updateUIViewController(_ uiViewController: QrScannerViewController, context: Context) {
        uiViewController.onScanned = onScanned
    }
}

final class QrScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onScanned: ((String) -> Void)?
    private let session = AVCaptureSession()
    private let sessionQueue = DispatchQueue(label: "com.meshlink.qr.session", qos: .userInitiated)
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var statusLabel: UILabel?
    private var didConfigure = false
    private var didEmit = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black

        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            configureAndStart()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                DispatchQueue.main.async {
                    guard let self else { return }
                    if granted {
                        self.configureAndStart()
                    } else {
                        self.showStatus("Camera permission denied. Enable Camera access in Settings to scan QR codes.")
                    }
                }
            }
        default:
            showStatus("Camera permission denied. Enable Camera access in Settings to scan QR codes.")
        }
    }

    private func showStatus(_ message: String) {
        statusLabel?.removeFromSuperview()
        let label = UILabel()
        label.text = message
        label.textColor = .white
        label.textAlignment = .center
        label.numberOfLines = 0
        label.font = .preferredFont(forTextStyle: .callout)
        label.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(label)
        NSLayoutConstraint.activate([
            label.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 24),
            label.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -24),
            label.centerYAnchor.constraint(equalTo: view.centerYAnchor)
        ])
        statusLabel = label
    }

    private func configureAndStart() {
        guard !didConfigure else { return }
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input) else {
            showStatus("Camera unavailable on this device.")
            return
        }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else {
            showStatus("QR metadata scanner unavailable.")
            return
        }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]
        didConfigure = true

        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = view.bounds
        view.layer.addSublayer(layer)
        previewLayer = layer

        sessionQueue.async { [weak self] in
            self?.session.startRunning()
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        sessionQueue.async { [weak self] in
            if self?.session.isRunning == true {
                self?.session.stopRunning()
            }
        }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard !didEmit,
              let obj = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
              obj.type == .qr,
              let text = obj.stringValue else { return }
        didEmit = true
        sessionQueue.async { [weak self] in
            self?.session.stopRunning()
        }
        onScanned?(text)
    }
}
