import Foundation
import Security

/// In-memory TLS 1.2 mutual-auth pipe using Apple's SecureTransport custom I/O callbacks.
/// Matches Android's TlsPipe.kt + Identity.kt:
/// - TLSv1.2 strictly
/// - Cipher: TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256
/// - Mutual client certificate authentication
/// - 4-byte big-endian length-prefixed application messages (1..32_000 bytes)
final class SecureTransportTlsPipe {
    enum PipeError: Error {
        case contextCreationFailed
        case status(OSStatus, String)
        case peerTrustFailed(String)
        case frameLimitExceeded
        case notEstablished
    }

    private var context: SSLContext?
    private let isClient: Bool
    private let discoverParticipants: Bool
    private let verifyPinnedCert: ((Data) -> Bool)
    private let onWireSend: (Data) -> Bool
    private let onAuthenticated: (Data) -> Void
    private let onMessageReceived: (Data) -> Void

    private var inboundCiphertext = Data()
    private var inboundPlaintext = Data()
    private var established = false
    private(set) var peerCertDer: Data?
    private let lock = NSLock()

    init(
        identity: SecIdentity,
        isClient: Bool,
        discoverParticipants: Bool = true,
        verifyPinnedCert: @escaping (Data) -> Bool,
        onWireSend: @escaping (Data) -> Bool,
        onAuthenticated: @escaping (Data) -> Void,
        onMessageReceived: @escaping (Data) -> Void
    ) throws {
        self.isClient = isClient
        self.discoverParticipants = discoverParticipants
        self.verifyPinnedCert = verifyPinnedCert
        self.onWireSend = onWireSend
        self.onAuthenticated = onAuthenticated
        self.onMessageReceived = onMessageReceived

        guard let ctx = SSLCreateContext(nil, isClient ? .clientSide : .serverSide, .streamType) else {
            throw PipeError.contextCreationFailed
        }
        self.context = ctx

        let ioStatus = SSLSetIOFuncs(ctx, Self.readCallback, Self.writeCallback)
        guard ioStatus == noErr else { throw PipeError.status(ioStatus, "SSLSetIOFuncs") }

        let connPtr = Unmanaged.passUnretained(self).toOpaque()
        let connStatus = SSLSetConnection(ctx, connPtr)
        guard connStatus == noErr else { throw PipeError.status(connStatus, "SSLSetConnection") }

        guard SSLSetProtocolVersionMin(ctx, .tlsProtocol12) == noErr,
              SSLSetProtocolVersionMax(ctx, .tlsProtocol12) == noErr else {
            throw PipeError.status(-1, "SSLSetProtocolVersion")
        }

        var cipher: SSLCipherSuite = TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256
        let cStatus = SSLSetEnabledCiphers(ctx, &cipher, 1)
        guard cStatus == noErr else { throw PipeError.status(cStatus, "SSLSetEnabledCiphers") }

        let certs: [Any] = [identity]
        let certStatus = SSLSetCertificate(ctx, certs as CFArray)
        guard certStatus == noErr else { throw PipeError.status(certStatus, "SSLSetCertificate") }

        if isClient {
            SSLSetSessionOption(ctx, .breakOnServerAuth, true)
        } else {
            SSLSetClientSideAuthenticate(ctx, .alwaysAuthenticate)
            SSLSetSessionOption(ctx, .breakOnClientAuth, true)
        }
    }

    deinit {
        close()
    }

    func begin() throws {
        var authCert: Data?
        var messages: [Data] = []
        lock.lock()
        do {
            try pumpLocked(authCert: &authCert, messages: &messages)
            lock.unlock()
        } catch {
            lock.unlock()
            throw error
        }
        if let der = authCert { onAuthenticated(der) }
        for msg in messages { onMessageReceived(msg) }
    }

    func receive(_ ciphertext: Data) throws {
        var authCert: Data?
        var messages: [Data] = []
        lock.lock()
        guard inboundCiphertext.count + ciphertext.count <= 65_536 else {
            lock.unlock()
            throw PipeError.frameLimitExceeded
        }
        inboundCiphertext.append(ciphertext)
        do {
            try pumpLocked(authCert: &authCert, messages: &messages)
            lock.unlock()
        } catch {
            lock.unlock()
            throw error
        }
        if let der = authCert { onAuthenticated(der) }
        for msg in messages { onMessageReceived(msg) }
    }

    func send(_ message: Data) throws {
        lock.lock()
        defer { lock.unlock() }
        guard established, let ctx = context else { throw PipeError.notEstablished }
        guard (1...32_000).contains(message.count) else { throw PipeError.frameLimitExceeded }

        var framed = Data(capacity: 4 + message.count)
        framed.appendBE(UInt32(message.count))
        framed.append(message)

        var sentTotal = 0
        while sentTotal < framed.count {
            var processed = 0
            let status = framed.withUnsafeBytes { rawPtr -> OSStatus in
                guard let base = rawPtr.baseAddress else { return errSSLInternal }
                return SSLWrite(ctx, base.advanced(by: sentTotal), framed.count - sentTotal, &processed)
            }
            sentTotal += processed
            if status == errSSLWouldBlock {
                if processed == 0 { throw PipeError.status(status, "SSLWrite stalled") }
                continue
            }
            guard status == noErr else { throw PipeError.status(status, "SSLWrite") }
        }
    }

    func close() {
        lock.lock()
        defer { lock.unlock() }
        if let ctx = context {
            SSLClose(ctx)
            context = nil
        }
        established = false
    }

    private func pumpLocked(authCert: inout Data?, messages: inout [Data]) throws {
        guard let ctx = context else { return }

        if !established {
            for _ in 0..<64 {
                let status = SSLHandshake(ctx)
                if status == noErr {
                    if let der = peerCertDer {
                        established = true
                        authCert = der
                    } else {
                        let der = try extractAndVerifyPeerCert(ctx)
                        peerCertDer = der
                        established = true
                        authCert = der
                    }
                    break
                } else if status == errSSLPeerAuthCompleted {
                    peerCertDer = try extractAndVerifyPeerCert(ctx)
                } else if status == errSSLWouldBlock {
                    return
                } else {
                    throw PipeError.status(status, "SSLHandshake")
                }
            }
        }

        var buffer = [UInt8](repeating: 0, count: 16_384)
        for _ in 0..<64 {
            var processed = 0
            let status = SSLRead(ctx, &buffer, buffer.count, &processed)
            if processed > 0 {
                inboundPlaintext.append(contentsOf: buffer[0..<processed])
                while inboundPlaintext.count >= 4 {
                    let msgLen = Int(inboundPlaintext.readBEUInt32(at: 0))
                    guard (1...32_000).contains(msgLen) else {
                        throw PipeError.frameLimitExceeded
                    }
                    guard inboundPlaintext.count >= 4 + msgLen else { break }
                    let s = inboundPlaintext.startIndex
                    let msg = inboundPlaintext.subdata(in: (s + 4)..<(s + 4 + msgLen))
                    inboundPlaintext.removeSubrange(s..<(s + 4 + msgLen))
                    messages.append(msg)
                }
            }
            if status == errSSLWouldBlock {
                return
            } else if status == noErr {
                if processed == 0 { return }
            } else {
                throw PipeError.status(status, "SSLRead")
            }
        }
    }

    private func extractAndVerifyPeerCert(_ ctx: SSLContext) throws -> Data {
        var trustRef: SecTrust?
        let status = SSLCopyPeerTrust(ctx, &trustRef)
        guard status == noErr, let trust = trustRef else {
            throw PipeError.peerTrustFailed("No peer trust")
        }
        guard let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate],
              chain.count == 1 else {
            throw PipeError.peerTrustFailed("Expected single self-signed peer cert")
        }
        let cert = chain[0]
        guard let pubKey = SecCertificateCopyKey(cert),
              let attrs = SecKeyCopyAttributes(pubKey) as? [String: Any],
              (attrs[kSecAttrKeyType as String] as? String) == (kSecAttrKeyTypeECSECPrimeRandom as String),
              (attrs[kSecAttrKeySizeInBits as String] as? Int) == 256 else {
            throw PipeError.peerTrustFailed("Peer cert must be EC P-256")
        }
        let der = SecCertificateCopyData(cert) as Data
        guard Asn1Der.checkCertificateValidity(der) else {
            throw PipeError.peerTrustFailed("Peer cert is expired or not yet valid")
        }
        if !discoverParticipants && !verifyPinnedCert(der) {
            throw PipeError.peerTrustFailed("Unverified peer cert")
        }
        return der
    }

    // MARK: - C I/O callbacks

    private static let readCallback: SSLReadFunc = { connection, data, dataLength in
        let pipe = Unmanaged<SecureTransportTlsPipe>.fromOpaque(connection).takeUnretainedValue()
        let requested = dataLength.pointee
        if pipe.inboundCiphertext.isEmpty {
            dataLength.pointee = 0
            return errSSLWouldBlock
        }
        let toCopy = min(requested, pipe.inboundCiphertext.count)
        pipe.inboundCiphertext.copyBytes(to: data.assumingMemoryBound(to: UInt8.self), count: toCopy)
        pipe.inboundCiphertext.removeFirst(toCopy)
        dataLength.pointee = toCopy
        return toCopy < requested ? errSSLWouldBlock : noErr
    }

    private static let writeCallback: SSLWriteFunc = { connection, data, dataLength in
        let pipe = Unmanaged<SecureTransportTlsPipe>.fromOpaque(connection).takeUnretainedValue()
        let count = dataLength.pointee
        let bytes = Data(bytes: data, count: count)
        if pipe.onWireSend(bytes) {
            dataLength.pointee = count
            return noErr
        } else {
            dataLength.pointee = 0
            return errSSLClosedAbort
        }
    }
}
