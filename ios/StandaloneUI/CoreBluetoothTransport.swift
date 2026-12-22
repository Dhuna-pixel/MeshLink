import Foundation
import CoreBluetooth
import Combine

struct DiscoveredPeer: Identifiable, Equatable {
    let id: UUID
    let name: String
    var tokenHex: String?
    var rssi: Int
    var isConnected: Bool
}

struct ConnectedPeer: Identifiable, Equatable {
    let id: String
    let displayName: String
    let fingerprint: String
    let viaCentral: Bool
}

struct MeshLogEntry: Identifiable, Equatable {
    enum Level: String { case info = "INFO", success = "SUCCESS", warning = "WARN", error = "ERROR" }
    let id = UUID()
    let timestamp: Date
    let tag: String
    let message: String
    let level: Level

    var formatted: String {
        let stamp = DateFormatter.localizedString(from: timestamp, dateStyle: .none, timeStyle: .medium)
        return "[\(stamp)] [\(tag)] \(message)"
    }
}

/// Dual-role CoreBluetooth transport speaking the EXACT current Android MeshLink wire protocol:
/// - Service UUID: A17E0001-83B8-4F28-9E44-1C9C8DE4A630
/// - TX Char:      A17E0002-83B8-4F28-9E44-1C9C8DE4A630 (write with response)
/// - RX Char:      A17E0003-83B8-4F28-9E44-1C9C8DE4A630 (INDICATE)
/// - Pipeline:     BleFragments (0x4D, 11B BE) -> MeshLinkFrame (0x01, 0x04 TLS, CRC-16)
///                 -> SecureTransportTlsPipe (TLS 1.2 mTLS) -> BleHandshake v2 -> MessagePacket JSON
@MainActor
final class CoreBluetoothTransport: NSObject, ObservableObject {
    nonisolated static let serviceUUID = CBUUID(string: MeshProtocol.serviceUUIDString)
    nonisolated static let txCharUUID  = CBUUID(string: MeshProtocol.txCharUUIDString)
    nonisolated static let rxCharUUID  = CBUUID(string: MeshProtocol.rxCharUUIDString)

    @Published private(set) var isRunning = false
    @Published private(set) var isBluetoothOff = false
    @Published private(set) var bluetoothStatusText = "Idle"
    @Published private(set) var discoveredPeers: [DiscoveredPeer] = []
    @Published private(set) var connectedPeers: [ConnectedPeer] = []
    @Published private(set) var logEntries: [MeshLogEntry] = []

    var onPeerConnected: ((ConnectedPeer) -> Void)?
    var onPeerDisconnected: ((String) -> Void)?
    var onPacketReceived: ((MessagePacket, String) -> Void)?
    var onPacketSent: ((String) -> Void)?

    private let identity: MeshIdentity
    private(set) var localNodeId: String
    private var localName: String
    private var localAbout: String

    private var centralManager: CBCentralManager?
    private var peripheralManager: CBPeripheralManager?
    private var rxCharacteristic: CBMutableCharacteristic?
    private var serviceAdded = false
    private var transferCounter: UInt32 = 0

    // Per-peer sessions keyed by CoreBluetooth identifier
    private final class Session {
        let uuid: UUID
        let viaCentral: Bool
        var peripheral: CBPeripheral?
        var txChar: CBCharacteristic?
        var central: CBCentral?
        var nodeId: String?
        var displayName: String?
        var card: PeerCard?
        var isReady = false
        let assembler = FragmentAssembler()
        var tls: SecureTransportTlsPipe?
        var sendQueue: [Data] = []
        var writeInFlight = false
        var lastTxMessageIds: [String] = []
        init(uuid: UUID, viaCentral: Bool) {
            self.uuid = uuid
            self.viaCentral = viaCentral
        }
    }

    private var sessions: [UUID: Session] = [:]
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var nodeIdToUUID: [String: UUID] = [:]
    private var peerInfo: [String: ConnectedPeer] = [:]
    private var autoDialCooldown: [UUID: Date] = [:]

    init(identity: MeshIdentity, localNodeId: String, localName: String, localAbout: String) {
        self.identity = identity
        self.localNodeId = localNodeId
        self.localName = localName
        self.localAbout = localAbout
        super.init()
    }

    func updateProfile(nodeId: String, name: String, about: String) {
        if !nodeId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { localNodeId = nodeId }
        if !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { localName = name }
        localAbout = about
    }

    func start() {
        guard !isRunning else { return }
        isRunning = true
        emitLog("BLE-INIT", "Starting Android-compatible BLE GATT transport as '\(localName)' [\(localNodeId.prefix(8))]", .info)
        if centralManager == nil {
            centralManager = CBCentralManager(
                delegate: self,
                queue: .main,
                options: [CBCentralManagerOptionShowPowerAlertKey: true]
            )
        } else if centralManager?.state == .poweredOn {
            isBluetoothOff = false
            startScanning()
        }
        if peripheralManager == nil {
            peripheralManager = CBPeripheralManager(delegate: self, queue: .main)
        } else if peripheralManager?.state == .poweredOn {
            setupServiceAndAdvertise()
        }
    }

    func stop() {
        isRunning = false
        centralManager?.stopScan()
        peripheralManager?.stopAdvertising()
        for session in sessions.values {
            session.tls?.close()
            if let p = session.peripheral { centralManager?.cancelPeripheralConnection(p) }
        }
        sessions.removeAll()
        peripherals.removeAll()
        nodeIdToUUID.removeAll()
        peerInfo.removeAll()
        autoDialCooldown.removeAll()
        discoveredPeers.removeAll()
        connectedPeers.removeAll()
        bluetoothStatusText = "Stopped"
        emitLog("BLE-STOP", "BLE transport stopped.", .info)
    }

    func connect(to peer: DiscoveredPeer) {
        guard isRunning, let peripheral = peripherals[peer.id] else { return }
        emitLog("BLE-STATE", "Connecting to \(peer.name)...", .info)
        centralManager?.connect(peripheral, options: nil)
    }

    func disconnect(peer: ConnectedPeer) {
        guard let uuid = nodeIdToUUID[peer.id] else { return }
        teardownSession(uuid, reason: "manual_disconnect")
    }

    @discardableResult
    func sendPacket(_ packet: MessagePacket, toNodeId nodeId: String) -> Bool {
        guard let uuid = nodeIdToUUID[nodeId],
              let session = sessions[uuid],
              session.isReady,
              let tls = session.tls else {
            return false
        }
        do {
            let bytes = packet.toData()
            session.lastTxMessageIds.append(packet.messageId)
            try tls.send(bytes)
            if session.sendQueue.isEmpty && !session.writeInFlight {
                session.lastTxMessageIds.removeAll { $0 == packet.messageId }
                onPacketSent?(packet.messageId)
            }
            return true
        } catch {
            emitLog("BLE-ERROR", "TLS send failed to \(nodeId): \(error.localizedDescription)", .error)
            teardownSession(uuid, reason: "tls_send_failed")
            return false
        }
    }

    func broadcastPacket(_ packet: MessagePacket, excluding: Set<String> = []) -> Int {
        var count = 0
        for id in peerInfo.keys where !excluding.contains(id) {
            if sendPacket(packet, toNodeId: id) { count += 1 }
        }
        return count
    }

    // MARK: - TLS Session Lifecycle

    private func startTlsHandshake(for session: Session) {
        guard session.tls == nil else { return }
        do {
            let secId = try identity.secIdentity()
            let uuid = session.uuid
            let pipe = try SecureTransportTlsPipe(
                identity: secId,
                isClient: session.viaCentral,
                discoverParticipants: true,
                verifyPinnedCert: { [weak self] der in
                    self?.identity.pinned(certDer: der) != nil
                },
                onWireSend: { [weak self] tlsBytes in
                    guard let self else { return false }
                    return self.enqueueTlsBytes(tlsBytes, for: uuid)
                },
                onAuthenticated: { [weak self] _ in
                    self?.sendHello(for: uuid)
                },
                onMessageReceived: { [weak self] appBytes in
                    self?.handleDecryptedMessage(appBytes, for: uuid)
                }
            )
            session.tls = pipe
            emitLog("TLS", "Starting TLS 1.2 mTLS handshake (\(session.viaCentral ? "client" : "server"))", .info)
            try pipe.begin()
        } catch {
            emitLog("SECURITY", "TLS init failed: \(error.localizedDescription)", .error)
            teardownSession(session.uuid, reason: "tls_init_failed")
        }
    }

    private func sendHello(for uuid: UUID) {
        guard let session = sessions[uuid], let tls = session.tls else { return }
        do {
            let signedProfile = try identity.profile(id: localNodeId, name: localName, about: localAbout)
            let hello = BleHandshake(
                type: "HANDSHAKE",
                protocolVersion: 2,
                nodeId: localNodeId,
                displayName: localName,
                isRelayCapable: true,
                profile: signedProfile.export()
            )
            try tls.send(hello.toData())
            emitLog("HANDSHAKE", "Sent Handshake v2 with signed profile", .info)
        } catch {
            emitLog("SECURITY", "Handshake send failed: \(error.localizedDescription)", .error)
            teardownSession(uuid, reason: "hello_send_failed")
        }
    }

    private func handleDecryptedMessage(_ bytes: Data, for uuid: UUID) {
        guard let session = sessions[uuid] else { return }
        if !session.isReady {
            do {
                guard let hello = BleHandshake.fromData(bytes),
                      let peerDer = session.tls?.peerCertDer else {
                    throw NSError(domain: "BLE", code: 1, userInfo: [NSLocalizedDescriptionKey: "Malformed Handshake v2"])
                }
                let localCard = try identity.own(id: localNodeId, name: localName)
                let pin = try identity.authenticateHello(hello, peerCertDer: peerDer, local: localCard, expectedId: nil)
                if let oldUUID = nodeIdToUUID[pin.id], oldUUID != uuid {
                    teardownSession(oldUUID, reason: "rotated_session")
                }
                session.nodeId = pin.id
                session.displayName = pin.name
                session.card = pin
                session.isReady = true
                nodeIdToUUID[pin.id] = uuid
                let peer = ConnectedPeer(id: pin.id, displayName: pin.name, fingerprint: pin.fingerprint(), viaCentral: session.viaCentral)
                peerInfo[pin.id] = peer
                connectedPeers = peerInfo.values.sorted { $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending }
                refreshDiscoveredFlags()
                emitLog("HANDSHAKE", "READY: Authenticated \(pin.name) [\(pin.id.prefix(8))] over TLS 1.2", .success)
                onPeerConnected?(peer)
            } catch {
                emitLog("SECURITY", "Peer authentication failed: \(error.localizedDescription)", .error)
                teardownSession(uuid, reason: "auth_failed")
            }
            return
        }

        guard let pin = session.card,
              identity.linkCard(pin.id)?.sameKeys(pin) == true,
              let packet = MessagePacket.fromData(bytes),
              (1...80).contains(packet.sourceId.count),
              (1...200).contains(packet.messageId.count),
              packet.destinationId.count <= 80,
              packet.routeHistory.count <= 32,
              packet.returnPath.count <= 32 else {
            emitLog("SECURITY", "Rejected invalid packet on session \(uuid.uuidString.prefix(8))", .warning)
            return
        }
        emitLog("CRC-PASS", "CRC+TLS verified packet from \(pin.id.prefix(8))", .info)
        onPacketReceived?(packet, pin.id)
    }

    // MARK: - Framing & Fragmentation

    private func enqueueTlsBytes(_ bytes: Data, for uuid: UUID) -> Bool {
        guard let session = sessions[uuid] else { return false }
        let usableChunk = usableChunkSize(for: session)
        let segmentCap = min(MeshLinkFrame.maxPayloadSize, max(64, (usableChunk - BleFragments.headerSize) * 24 - 6))
        var offset = bytes.startIndex
        while offset < bytes.endIndex {
            let end = min(bytes.endIndex, offset + segmentCap)
            let slice = bytes.subdata(in: offset..<end)
            do {
                let frame = try MeshLinkFrame.encode(frameType: MeshLinkFrame.frameTypeTls, payload: slice)
                transferCounter &+= 1
                let fragments = BleFragments.split(frame: frame, payloadSize: usableChunk, id: transferCounter)
                guard !fragments.isEmpty else { return false }
                session.sendQueue.append(contentsOf: fragments)
            } catch {
                return false
            }
            offset = end
        }
        drainQueue(for: uuid)
        return true
    }

    private func usableChunkSize(for session: Session) -> Int {
        if session.viaCentral, let p = session.peripheral {
            return min(512, max(20, p.maximumWriteValueLength(for: .withResponse)))
        } else if let c = session.central {
            return min(512, max(20, c.maximumUpdateValueLength))
        }
        return 20
    }

    private func drainQueue(for uuid: UUID) {
        guard let session = sessions[uuid] else { return }
        if session.viaCentral {
            guard !session.writeInFlight,
                  let p = session.peripheral,
                  let tx = session.txChar,
                  !session.sendQueue.isEmpty else { return }
            let chunk = session.sendQueue.removeFirst()
            session.writeInFlight = true
            p.writeValue(chunk, for: tx, type: .withResponse)
        } else {
            guard let pm = peripheralManager,
                  let rx = rxCharacteristic,
                  let central = session.central else { return }
            while !session.sendQueue.isEmpty {
                let chunk = session.sendQueue[0]
                if pm.updateValue(chunk, for: rx, onSubscribedCentrals: [central]) {
                    session.sendQueue.removeFirst()
                } else {
                    break
                }
            }
            if session.sendQueue.isEmpty && !session.lastTxMessageIds.isEmpty {
                let completed = session.lastTxMessageIds
                session.lastTxMessageIds.removeAll()
                completed.forEach { onPacketSent?($0) }
            }
        }
    }

    private func handleIncomingChunk(_ chunk: Data, from uuid: UUID) {
        guard let session = sessions[uuid] else { return }
        do {
            guard let frameBytes = try session.assembler.accept(chunk) else { return }
            let decoded = MeshLinkFrame.decode(frameBytes)
            switch decoded {
            case .success(let frameType, let payload, _):
                guard frameType == MeshLinkFrame.frameTypeTls else {
                    emitLog("BLE-REJECT", "Non-TLS frame rejected (protocol 2 required)", .warning)
                    teardownSession(uuid, reason: "non_tls_frame")
                    return
                }
                startTlsHandshake(for: session)
                try session.tls?.receive(payload)
            case .crcError(_, _, let recv, let calc):
                emitLog("CRC-FAIL", "CRC mismatch recv=0x\(String(recv, radix: 16)) calc=0x\(String(calc, radix: 16))", .warning)
                teardownSession(uuid, reason: "crc_error")
            case .corruptedHeader(let reason):
                emitLog("BLE-REJECT", "Corrupted header: \(reason)", .warning)
                teardownSession(uuid, reason: "corrupt_header")
            }
        } catch {
            emitLog("FRAGMENT", "Fragment/TLS error: \(error.localizedDescription)", .warning)
            teardownSession(uuid, reason: "fragment_or_tls_error")
        }
    }

    private func teardownSession(_ uuid: UUID, reason: String) {
        guard let session = sessions.removeValue(forKey: uuid) else { return }
        session.tls?.close()
        if let p = session.peripheral { centralManager?.cancelPeripheralConnection(p) }
        if let nodeId = session.nodeId, nodeIdToUUID[nodeId] == uuid {
            nodeIdToUUID.removeValue(forKey: nodeId)
            let name = peerInfo.removeValue(forKey: nodeId)?.displayName ?? String(nodeId.prefix(8))
            connectedPeers = peerInfo.values.sorted { $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending }
            emitLog("BLE-DISCONNECT", "Disconnected \(name) (\(reason))", .warning)
            onPeerDisconnected?(nodeId)
        }
        refreshDiscoveredFlags()
    }

    private func startScanning() {
        centralManager?.scanForPeripherals(
            withServices: [Self.serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
        updateStatusText()
        emitLog("BLE-SCAN", "Scanning for Android & iOS peers [\(MeshProtocol.serviceUUIDString.prefix(8))...]", .success)
    }

    private func setupServiceAndAdvertise() {
        guard let pm = peripheralManager else { return }
        if !serviceAdded {
            let tx = CBMutableCharacteristic(
                type: Self.txCharUUID,
                properties: [.write, .writeWithoutResponse],
                value: nil,
                permissions: [.writeable]
            )
            let rx = CBMutableCharacteristic(
                type: Self.rxCharUUID,
                properties: [.indicate, .read],
                value: nil,
                permissions: [.readable]
            )
            let service = CBMutableService(type: Self.serviceUUID, primary: true)
            service.characteristics = [tx, rx]
            rxCharacteristic = rx
            pm.add(service)
            serviceAdded = true
        } else if !pm.isAdvertising {
            pm.startAdvertising([
                CBAdvertisementDataServiceUUIDsKey: [Self.serviceUUID],
                CBAdvertisementDataLocalNameKey: String(localName.prefix(16))
            ])
            updateStatusText()
        }
    }

    private func updateStatusText() {
        if !isRunning {
            bluetoothStatusText = "Stopped"
        } else if isBluetoothOff {
            bluetoothStatusText = "Bluetooth is turned off"
        } else if centralManager?.state == .poweredOn && peripheralManager?.state == .poweredOn {
            bluetoothStatusText = "Scanning & Advertising (TLS 1.2)"
        } else if centralManager?.state == .poweredOn {
            bluetoothStatusText = "Scanning"
        } else if peripheralManager?.state == .poweredOn {
            bluetoothStatusText = "Advertising"
        }
    }

    private func refreshDiscoveredFlags() {
        for i in discoveredPeers.indices {
            discoveredPeers[i].isConnected = sessions[discoveredPeers[i].id]?.isReady == true
        }
    }

    func emitLog(_ tag: String, _ message: String, _ level: MeshLogEntry.Level) {
        logEntries.insert(MeshLogEntry(timestamp: Date(), tag: tag, message: message, level: level), at: 0)
        if logEntries.count > 200 { logEntries.removeLast() }
    }
}

// MARK: - CBCentralManagerDelegate

extension CoreBluetoothTransport: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        let state = central.state
        MainActor.assumeIsolated {
            isBluetoothOff = (state == .poweredOff)
            switch state {
            case .poweredOn:
                if isRunning { startScanning() }
            case .poweredOff:
                bluetoothStatusText = "Bluetooth is turned off"
                emitLog("BLE-ERROR", "Bluetooth radio is turned off!", .error)
            case .unauthorized:
                bluetoothStatusText = "Bluetooth permission denied in Settings"
            case .unsupported:
                bluetoothStatusText = "Bluetooth LE is unsupported on this device"
            default:
                bluetoothStatusText = "Waiting for Bluetooth..."
            }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let advName = advertisementData[CBAdvertisementDataLocalNameKey] as? String
        let serviceDataMap = advertisementData[CBAdvertisementDataServiceDataKey] as? [CBUUID: Data]
        let tokenData = serviceDataMap?[Self.serviceUUID]
        let tokenHex = (tokenData?.count == 8) ? tokenData?.hexString : nil
        let name = advName ?? peripheral.name ?? (tokenHex != nil ? "MeshLink Android" : "MeshLink peer")
        let rssiValue = RSSI.intValue
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            peripherals[uuid] = peripheral
            let peer = DiscoveredPeer(id: uuid, name: name, tokenHex: tokenHex, rssi: rssiValue, isConnected: sessions[uuid]?.isReady == true)
            if let idx = discoveredPeers.firstIndex(where: { $0.id == uuid }) {
                discoveredPeers[idx] = peer
            } else {
                discoveredPeers.append(peer)
            }
            // Android cannot auto-dial iOS (iOS omits custom 128-bit service data), so iOS initiates when discovering Android tokens.
            if isRunning, let tokenHex, sessions[uuid] == nil, tokenHex != MeshProtocol.nodeTokenHex(localNodeId) {
                let now = Date()
                if autoDialCooldown[uuid].map({ now.timeIntervalSince($0) > 8 }) ?? true {
                    autoDialCooldown[uuid] = now
                    emitLog("BLE-AUTO", "Discovered Android token \(tokenHex.prefix(8)); connecting as Central", .info)
                    centralManager?.connect(peripheral, options: nil)
                }
            }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            let session = Session(uuid: uuid, viaCentral: true)
            session.peripheral = peripheral
            sessions[uuid] = session
            peripheral.delegate = self
            emitLog("BLE-STATE", "GATT connected to \(uuid.uuidString.prefix(8)); discovering MeshLink service...", .info)
            peripheral.discoverServices([Self.serviceUUID])
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        let msg = error?.localizedDescription ?? "unknown"
        MainActor.assumeIsolated {
            emitLog("BLE-ERROR", "Connection failed: \(msg)", .error)
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            teardownSession(uuid, reason: "remote_disconnect")
        }
    }
}

// MARK: - CBPeripheralDelegate

extension CoreBluetoothTransport: CBPeripheralDelegate {
    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil, let services = peripheral.services else { return }
        for service in services where service.uuid == Self.serviceUUID {
            peripheral.discoverCharacteristics([Self.txCharUUID, Self.rxCharUUID], for: service)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard error == nil, let chars = service.characteristics else { return }
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            guard let session = sessions[uuid] else { return }
            for ch in chars {
                if ch.uuid == Self.txCharUUID { session.txChar = ch }
                if ch.uuid == Self.rxCharUUID { peripheral.setNotifyValue(true, for: ch) }
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, characteristic.isNotifying else { return }
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            guard let session = sessions[uuid] else { return }
            emitLog("BLE-NOTIFY", "RX indications enabled; starting TLS 1.2 handshake", .success)
            startTlsHandshake(for: session)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        let uuid = peripheral.identifier
        let failed = error != nil
        MainActor.assumeIsolated {
            guard let session = sessions[uuid] else { return }
            session.writeInFlight = false
            if failed {
                emitLog("BLE-WRITE", "Write failed: \(error?.localizedDescription ?? "err")", .error)
                teardownSession(uuid, reason: "write_failed")
            } else if session.sendQueue.isEmpty {
                let completed = session.lastTxMessageIds
                session.lastTxMessageIds.removeAll()
                completed.forEach { onPacketSent?($0) }
            } else {
                drainQueue(for: uuid)
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, let value = characteristic.value else { return }
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            handleIncomingChunk(value, from: uuid)
        }
    }
}

// MARK: - CBPeripheralManagerDelegate

extension CoreBluetoothTransport: CBPeripheralManagerDelegate {
    nonisolated func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        let state = peripheral.state
        MainActor.assumeIsolated {
            isBluetoothOff = (state == .poweredOff)
            if state == .poweredOn, isRunning { setupServiceAndAdvertise() }
            updateStatusText()
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        let errMsg = error?.localizedDescription
        MainActor.assumeIsolated {
            if let errMsg {
                emitLog("BLE-ERROR", "GATT service failed: \(errMsg)", .error)
                return
            }
            guard isRunning else { return }
            peripheral.startAdvertising([
                CBAdvertisementDataServiceUUIDsKey: [Self.serviceUUID],
                CBAdvertisementDataLocalNameKey: String(localName.prefix(16))
            ])
            updateStatusText()
            emitLog("BLE-PERIPHERAL", "Advertising service A17E0001 with INDICATE RX", .success)
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        let uuid = central.identifier
        MainActor.assumeIsolated {
            let session = Session(uuid: uuid, viaCentral: false)
            session.central = central
            sessions[uuid] = session
            emitLog("BLE-PERIPHERAL", "Central subscribed to RX indications; awaiting TLS ClientHello", .info)
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        let uuid = central.identifier
        MainActor.assumeIsolated {
            teardownSession(uuid, reason: "central_unsubscribed")
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        MainActor.assumeIsolated {
            guard let first = requests.first else { return }
            guard requests.allSatisfy({ $0.characteristic.uuid == Self.txCharUUID }) else {
                peripheral.respond(to: first, withResult: .attributeNotFound)
                return
            }
            for req in requests {
                if let value = req.value {
                    handleIncomingChunk(value, from: req.central.identifier)
                }
            }
            peripheral.respond(to: first, withResult: .success)
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        MainActor.assumeIsolated {
            if request.characteristic.uuid == Self.rxCharUUID {
                let data = Data("\(localName)|\(localNodeId)".utf8)
                request.value = data
                peripheral.respond(to: request, withResult: .success)
            } else {
                peripheral.respond(to: request, withResult: .attributeNotFound)
            }
        }
    }

    nonisolated func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        MainActor.assumeIsolated {
            for (uuid, session) in sessions where !session.viaCentral {
                drainQueue(for: uuid)
            }
        }
    }
}
