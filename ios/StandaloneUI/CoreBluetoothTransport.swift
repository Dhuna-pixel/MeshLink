import Foundation
import CoreBluetooth
import Combine

struct DiscoveredPeer: Identifiable, Equatable {
    let id: UUID
    let name: String
    var rssi: Int
    var isConnected: Bool
}

struct ConnectedPeer: Identifiable, Equatable {
    let id: String
    let displayName: String
    let status: String
    let viaCentral: Bool
}

/// Dual-role CoreBluetooth transport (Central + Peripheral) for iOS-to-iOS MeshLink BLE communication.
@MainActor
final class CoreBluetoothTransport: NSObject, ObservableObject {
    static let serviceUUID = CBUUID(string: "7C9A0001-4E5B-4B2A-9D1C-2F3E4A5B6C7D")
    static let txCharUUID  = CBUUID(string: "7C9A0002-4E5B-4B2A-9D1C-2F3E4A5B6C7D") // Central writes -> Peripheral
    static let rxCharUUID  = CBUUID(string: "7C9A0003-4E5B-4B2A-9D1C-2F3E4A5B6C7D") // Peripheral notifies -> Central

    @Published private(set) var isRunning = false
    @Published private(set) var bluetoothStatusText = "Idle"
    @Published private(set) var discoveredPeers: [DiscoveredPeer] = []
    @Published private(set) var connectedPeers: [ConnectedPeer] = []
    @Published private(set) var logs: [String] = []

    var onPacketDelivered: ((@MainActor (MeshPacket) -> Void))?

    let localNodeId: String
    private var localName: String
    private var localStatus: String
    private let routing: RoutingEngine

    private var centralManager: CBCentralManager?
    private var peripheralManager: CBPeripheralManager?
    private var rxCharacteristic: CBMutableCharacteristic?
    private var serviceAdded = false
    private var transferCounter: UInt32 = 0

    // Central-side state (this iPhone initiated the connection)
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var txChars: [UUID: CBCharacteristic] = [:]
    private var centralSendQueue: [UUID: [Data]] = [:]
    private var centralWriteInFlight: Set<UUID> = []

    // Peripheral-side state (a peer connected to this iPhone)
    private var subscribedCentrals: [UUID: CBCentral] = [:]
    private var peripheralSendQueue: [UUID: [Data]] = [:]

    // Peer identity & framing keyed by CoreBluetooth identifier
    private var assemblers: [UUID: FragmentAssembler] = [:]
    private var peerIdToNodeId: [UUID: String] = [:]
    private var nodeIdToLink: [String: (uuid: UUID, viaCentral: Bool)] = [:]
    private var peerInfo: [String: ConnectedPeer] = [:]

    init(localNodeId: String, localName: String, localStatus: String) {
        self.localNodeId = localNodeId
        self.localName = localName
        self.localStatus = localStatus
        self.routing = RoutingEngine(localNodeId: localNodeId)
        super.init()
    }

    func updateProfile(name: String, status: String) {
        let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanName.isEmpty { localName = cleanName }
        localStatus = status.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    func start() {
        guard !isRunning else { return }
        isRunning = true
        log("Starting BLE mesh as \(localName) (\(localNodeId.prefix(8)))")
        if centralManager == nil {
            centralManager = CBCentralManager(delegate: self, queue: .main)
        } else if centralManager?.state == .poweredOn {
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
        for peripheral in peripherals.values {
            centralManager?.cancelPeripheralConnection(peripheral)
        }
        peripherals.removeAll()
        txChars.removeAll()
        centralSendQueue.removeAll()
        centralWriteInFlight.removeAll()
        subscribedCentrals.removeAll()
        peripheralSendQueue.removeAll()
        assemblers.removeAll()
        peerIdToNodeId.removeAll()
        nodeIdToLink.removeAll()
        peerInfo.removeAll()
        discoveredPeers.removeAll()
        connectedPeers.removeAll()
        bluetoothStatusText = "Stopped"
        log("Stopped BLE mesh")
    }

    func connect(to peer: DiscoveredPeer) {
        guard isRunning, let peripheral = peripherals[peer.id] else { return }
        log("Connecting to \(peer.name)...")
        centralManager?.connect(peripheral, options: nil)
    }

    func disconnect(peer: ConnectedPeer) {
        guard let link = nodeIdToLink[peer.id] else { return }
        if link.viaCentral, let peripheral = peripherals[link.uuid] {
            centralManager?.cancelPeripheralConnection(peripheral)
        } else {
            subscribedCentrals.removeValue(forKey: link.uuid)
            peripheralSendQueue.removeValue(forKey: link.uuid)
            cleanupPeer(link.uuid)
        }
    }

    func send(_ packet: MeshPacket) {
        routing.markSeen(packet.messageId)
        let neighbors = Array(nodeIdToLink.keys)
        guard !neighbors.isEmpty else {
            log("Queued locally (no connected peers)")
            return
        }
        if packet.destinationId == "BROADCAST" || packet.kind == .channel {
            for id in neighbors { transmit(packet, toNodeId: id) }
        } else if neighbors.contains(packet.destinationId) {
            transmit(packet, toNodeId: packet.destinationId)
        } else {
            // Flood across connected neighbors so intermediate relays can forward to destination.
            for id in neighbors { transmit(packet, toNodeId: id) }
        }
    }

    // MARK: - Framing & Send Queues

    private func sendHandshake(to uuid: UUID, viaCentral: Bool) {
        let hs = BleHandshake(nodeId: localNodeId, displayName: localName, status: localStatus)
        enqueue(.handshake(hs), to: uuid, viaCentral: viaCentral)
    }

    private func transmit(_ packet: MeshPacket, toNodeId nodeId: String) {
        guard let link = nodeIdToLink[nodeId] else { return }
        enqueue(.packet(packet), to: link.uuid, viaCentral: link.viaCentral)
    }

    private func enqueue(_ envelope: BleEnvelope, to uuid: UUID, viaCentral: Bool) {
        guard let data = try? JSONEncoder().encode(envelope) else { return }
        transferCounter &+= 1

        if viaCentral {
            guard let peripheral = peripherals[uuid] else { return }
            let maxLen = peripheral.maximumWriteValueLength(for: .withResponse)
            let chunks = BleFraming.split(data, maxChunkSize: maxLen, transferId: transferCounter)
            centralSendQueue[uuid, default: []].append(contentsOf: chunks)
            drainCentralQueue(for: uuid)
        } else {
            guard let central = subscribedCentrals[uuid] else { return }
            let maxLen = central.maximumUpdateValueLength
            let chunks = BleFraming.split(data, maxChunkSize: maxLen, transferId: transferCounter)
            peripheralSendQueue[uuid, default: []].append(contentsOf: chunks)
            drainPeripheralQueue(for: uuid)
        }
    }

    private func drainCentralQueue(for uuid: UUID) {
        guard !centralWriteInFlight.contains(uuid),
              let peripheral = peripherals[uuid],
              let tx = txChars[uuid],
              var queue = centralSendQueue[uuid], !queue.isEmpty else { return }
        let chunk = queue.removeFirst()
        centralSendQueue[uuid] = queue
        centralWriteInFlight.insert(uuid)
        peripheral.writeValue(chunk, for: tx, type: .withResponse)
    }

    private func drainPeripheralQueue(for uuid: UUID) {
        guard let pm = peripheralManager,
              let rx = rxCharacteristic,
              let central = subscribedCentrals[uuid],
              var queue = peripheralSendQueue[uuid] else { return }
        while !queue.isEmpty {
            let chunk = queue[0]
            if pm.updateValue(chunk, for: rx, onSubscribedCentrals: [central]) {
                queue.removeFirst()
            } else {
                // Transmit queue is full; retry in peripheralManagerIsReady(toUpdateSubscribers:).
                break
            }
        }
        peripheralSendQueue[uuid] = queue
    }

    // MARK: - Inbound Handling

    private func handleIncomingChunk(_ chunk: Data, from uuid: UUID, viaCentral: Bool) {
        let assembler = assemblers[uuid] ?? FragmentAssembler()
        assemblers[uuid] = assembler
        guard let fullData = assembler.accept(chunk),
              let envelope = try? JSONDecoder().decode(BleEnvelope.self, from: fullData) else { return }

        switch envelope {
        case .handshake(let hs):
            guard hs.nodeId != localNodeId else { return }
            // Deterministic tie-breaker when both iPhones connect to each other simultaneously.
            if let existing = nodeIdToLink[hs.nodeId], existing.uuid != uuid {
                let keepCurrent = (localNodeId < hs.nodeId) ? viaCentral : !viaCentral
                if !keepCurrent {
                    if viaCentral, let peripheral = peripherals[uuid] {
                        centralManager?.cancelPeripheralConnection(peripheral)
                    }
                    return
                }
            }
            peerIdToNodeId[uuid] = hs.nodeId
            nodeIdToLink[hs.nodeId] = (uuid, viaCentral)
            peerInfo[hs.nodeId] = ConnectedPeer(
                id: hs.nodeId,
                displayName: hs.displayName,
                status: hs.status,
                viaCentral: viaCentral
            )
            connectedPeers = Array(peerInfo.values).sorted {
                $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending
            }
            refreshDiscoveredFlags()
            log("Connected: \(hs.displayName) (\(hs.nodeId.prefix(8)))")

        case .packet(let packet):
            let neighbors = Array(nodeIdToLink.keys)
            switch routing.process(packet, connectedNeighborIds: neighbors) {
            case .deliver(let pkt):
                onPacketDelivered?(pkt)
            case .forward(let fwd, let hops):
                log("Relaying \(pktId(fwd)) hop \(fwd.hopCount) -> \(hops.count) peer(s)")
                for id in hops { transmit(fwd, toNodeId: id) }
            case .deliverAndForward(let pkt, let fwd, let hops):
                onPacketDelivered?(pkt)
                for id in hops { transmit(fwd, toNodeId: id) }
            case .dropDuplicate, .dropTtlExpired, .dropNoRoute:
                break
            }
        }
    }

    private func cleanupPeer(_ uuid: UUID) {
        assemblers.removeValue(forKey: uuid)
        if let nodeId = peerIdToNodeId.removeValue(forKey: uuid),
           nodeIdToLink[nodeId]?.uuid == uuid {
            let removedName = peerInfo[nodeId]?.displayName ?? String(nodeId.prefix(8))
            nodeIdToLink.removeValue(forKey: nodeId)
            peerInfo.removeValue(forKey: nodeId)
            connectedPeers = Array(peerInfo.values).sorted {
                $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending
            }
            log("Disconnected: \(removedName)")
        }
        refreshDiscoveredFlags()
    }

    private func startScanning() {
        centralManager?.scanForPeripherals(
            withServices: [Self.serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
        updateStatusText()
        log("Scanning for MeshLink peers...")
    }

    private func setupServiceAndAdvertise() {
        guard let pm = peripheralManager else { return }
        if !serviceAdded {
            let tx = CBMutableCharacteristic(
                type: Self.txCharUUID,
                properties: [.write],
                value: nil,
                permissions: [.writeable]
            )
            let rx = CBMutableCharacteristic(
                type: Self.rxCharUUID,
                properties: [.notify, .read],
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
        } else if centralManager?.state == .poweredOn && peripheralManager?.state == .poweredOn {
            bluetoothStatusText = "Scanning & Advertising"
        } else if centralManager?.state == .poweredOn {
            bluetoothStatusText = "Scanning"
        } else if peripheralManager?.state == .poweredOn {
            bluetoothStatusText = "Advertising"
        }
    }

    private func refreshDiscoveredFlags() {
        for i in discoveredPeers.indices {
            discoveredPeers[i].isConnected = peerIdToNodeId[discoveredPeers[i].id] != nil
        }
    }

    private func pktId(_ packet: MeshPacket) -> String {
        String(packet.messageId.prefix(6))
    }

    private func log(_ message: String) {
        let stamp = DateFormatter.localizedString(from: Date(), dateStyle: .none, timeStyle: .medium)
        logs.insert("[\(stamp)] \(message)", at: 0)
        if logs.count > 100 { logs.removeLast() }
    }
}

// MARK: - CBCentralManagerDelegate

extension CoreBluetoothTransport: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        let state = central.state
        MainActor.assumeIsolated {
            switch state {
            case .poweredOn:
                if isRunning { startScanning() }
            case .poweredOff:
                bluetoothStatusText = "Bluetooth is turned off"
            case .unauthorized:
                bluetoothStatusText = "Bluetooth permission denied in Settings"
            case .unsupported:
                bluetoothStatusText = "Bluetooth LE is unsupported on this device"
            default:
                bluetoothStatusText = "Waiting for Bluetooth..."
            }
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let advName = advertisementData[CBAdvertisementDataLocalNameKey] as? String
        let name = advName ?? peripheral.name ?? "MeshLink iPhone"
        let rssiValue = RSSI.intValue
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            peripherals[uuid] = peripheral
            let peer = DiscoveredPeer(
                id: uuid,
                name: name,
                rssi: rssiValue,
                isConnected: peerIdToNodeId[uuid] != nil
            )
            if let idx = discoveredPeers.firstIndex(where: { $0.id == uuid }) {
                discoveredPeers[idx] = peer
            } else {
                discoveredPeers.append(peer)
            }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        MainActor.assumeIsolated {
            peripheral.delegate = self
            peripheral.discoverServices([Self.serviceUUID])
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        let message = error?.localizedDescription ?? "unknown error"
        MainActor.assumeIsolated {
            log("Connection failed: \(message)")
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            txChars.removeValue(forKey: uuid)
            centralSendQueue.removeValue(forKey: uuid)
            centralWriteInFlight.remove(uuid)
            cleanupPeer(uuid)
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
            for ch in chars {
                if ch.uuid == Self.txCharUUID {
                    txChars[uuid] = ch
                }
                if ch.uuid == Self.rxCharUUID {
                    peripheral.setNotifyValue(true, for: ch)
                }
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, characteristic.isNotifying else { return }
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            sendHandshake(to: uuid, viaCentral: true)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        let uuid = peripheral.identifier
        let failed = error != nil
        MainActor.assumeIsolated {
            centralWriteInFlight.remove(uuid)
            if failed {
                centralSendQueue.removeValue(forKey: uuid)
                log("BLE write failed for \(uuid.uuidString.prefix(8))")
            } else {
                drainCentralQueue(for: uuid)
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, let value = characteristic.value else { return }
        let uuid = peripheral.identifier
        MainActor.assumeIsolated {
            handleIncomingChunk(value, from: uuid, viaCentral: true)
        }
    }
}

// MARK: - CBPeripheralManagerDelegate

extension CoreBluetoothTransport: CBPeripheralManagerDelegate {
    nonisolated func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        let state = peripheral.state
        MainActor.assumeIsolated {
            if state == .poweredOn, isRunning {
                setupServiceAndAdvertise()
            } else if state == .poweredOff {
                bluetoothStatusText = "Bluetooth is turned off"
            } else if state == .unauthorized {
                bluetoothStatusText = "Bluetooth permission denied in Settings"
            }
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        let errorMessage = error?.localizedDescription
        MainActor.assumeIsolated {
            if let errorMessage {
                log("Service add failed: \(errorMessage)")
                return
            }
            guard isRunning else { return }
            peripheral.startAdvertising([
                CBAdvertisementDataServiceUUIDsKey: [Self.serviceUUID],
                CBAdvertisementDataLocalNameKey: String(localName.prefix(16))
            ])
            updateStatusText()
            log("Advertising MeshLink service")
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        let uuid = central.identifier
        MainActor.assumeIsolated {
            subscribedCentrals[uuid] = central
            sendHandshake(to: uuid, viaCentral: false)
        }
    }

    nonisolated func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        let uuid = central.identifier
        MainActor.assumeIsolated {
            subscribedCentrals.removeValue(forKey: uuid)
            peripheralSendQueue.removeValue(forKey: uuid)
            cleanupPeer(uuid)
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
                    handleIncomingChunk(value, from: req.central.identifier, viaCentral: false)
                }
            }
            peripheral.respond(to: first, withResult: .success)
        }
    }

    nonisolated func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        MainActor.assumeIsolated {
            for uuid in subscribedCentrals.keys {
                drainPeripheralQueue(for: uuid)
            }
        }
    }
}
