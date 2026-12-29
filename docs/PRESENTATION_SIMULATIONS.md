# MeshLink — Interactive Presentation Simulations Brief

This document outlines the interactive simulations to build for the **MeshLink** project presentation. Each simulation visually explains a core layer of MeshLink’s actual Android implementation so the audience and evaluators can *see* what happens under the hood during offline multi-hop Bluetooth messaging.

---

## Recommended Format & Tech Stack

- **Format:** A single standalone web app with **4 tabs** (so we don't have to switch windows or apps during the live presentation).
- **Tech Stack:** Plain **HTML/CSS/JS** (or **React + Vite + Tailwind**) running completely offline in a browser—no backend required.
- **Presentation UX Guidelines:**
  - Large, readable fonts and high-contrast colors that look clear on a projector.
  - **Step-by-Step** mode (`Next Step` / `Play` / `Pause` / `Reset`) plus a speed slider so we can pause and explain while speaking.
  - **1-click Preset buttons** (e.g., *"6-Node Relay Demo"*, *"Check Vector: 123456789"*, *"Simulate Bit Flip"*) so we never fumble typing live on stage.
  - A live **Event Log / Inspector panel** on the side showing real-time protocol events.

---

## Core Simulations (Priority Build — 4 Tabs)

### Tab 1: Interactive AODV Mesh Routing & Self-Healing
**Question it answers:** *"How does a message find its way from Phone A to Phone E with no internet or central router, and what happens if a phone in the middle walks away?"*

#### Real MeshLink Specs (`AodvEngine.kt`)
- **Protocol:** On-demand AODV subset (only the destination answers `RREQ`).
- **Control Packet Types:** `RREQ` (Route Request), `RREP` (Route Reply), `RERR` (Route Error), `ANNOUNCE`.
- **Limits & Timers:** Default `TTL = 16`, Route expiry = `60s`, Duplicate cache (`seenRequests` / `seenData`), Bounded retries = up to `3` attempts.
- **Delivery Guarantee:** Source only marks a message **Delivered** when it receives an authenticated destination **ACK** traveling back along `returnPath` (local BLE write alone does not confirm delivery).

#### Interactive Controls
1. **Node Count Slider** (e.g., `4` to `12` nodes) + **"Generate Mesh"** button (plus ability to drag nodes around; links connect automatically when two nodes are within BLE range).
2. **BLE Radio Range Slider** (shows faint dashed radius circles around nodes).
3. **Select Source Node** and **Select Destination Node** (click on canvas or dropdown).
4. **Message Text Input** + **"Send Message"** button.
5. **"Kill / Toggle Offline"** mode: click any intermediate relay node to disable it mid-demo.
6. **Playback Controls:** `Play`, `Pause`, `Step`, `Reset`.

#### Visual Flow to Animate
1. **Phase 1 — Route Discovery (`RREQ` Flood):**
   - Source broadcasts `RREQ` packets (e.g., blue pulses) outward to neighbors.
   - Show `TTL` decrementing and `hops` incrementing at each hop.
   - When a node receives a duplicate `RREQ`, show a small *"Dropped (Seen)"* badge to prove broadcast storms/loops are prevented.
2. **Phase 2 — Route Reply (`RREP` Unicast):**
   - Destination receives `RREQ` and sends `RREP` (e.g., green pulse) back along the reverse path.
   - As `RREP` passes each node, visibly populate/highlight that node's **Routing Table** (`Destination | Next Hop | Hops | Seq #`).
3. **Phase 3 — Data Forwarding & End-to-End ACK:**
   - Encrypted message packet (e.g., gold/teal pulse) hops along the installed route.
   - Destination sends back an **ACK** packet along `returnPath` → Source status updates: `Discovering route` → `Sending over Bluetooth` → `Delivered (destination ACK)`.
4. **Phase 4 — Node Failure & Self-Healing (`RERR`):**
   - User clicks a relay node on the active path to kill it (node turns grey/red with an `X`).
   - Adjacent nodes emit **`RERR`** (red pulse) upstream, invalidating broken routes in their routing tables.
   - Source automatically triggers a fresh `RREQ`, discovers an alternate path around the dead node, and delivers the message.

---

### Tab 2: CRC-16-CCITT Frame Integrity & Bit-Flip Detection
**Question it answers:** *"How does MeshLink detect accidental radio/transmission corruption over BLE GATT?"*

#### Real MeshLink Specs (`Crc16Ccitt.kt` & `MeshLinkFrame.kt`)
- **Algorithm:** `CRC-16/CCITT-FALSE`
  - **Polynomial:** `0x1021` ($x^{16} + x^{12} + x^5 + 1$)
  - **Initial Value:** `0xFFFF`
  - **Reflect Input / Output:** `false` (MSB-first)
  - **XOR Output:** `0x0000`
  - **Standard Test Vector:** ASCII `"123456789"` → **`0x29B1`**
- **MeshLink Wire Frame Format (Big-Endian, 6 bytes overhead):**
  ```text
  +--------------+--------------+-------------------+--------------------+-------------------+
  | VERSION (1B) | TYPE (1B)    | PAYLOAD_LEN (2B)  | PAYLOAD (N Bytes)  | CRC-16-CCITT (2B) |
  | 0x01         | 0x01=Packet  | Big-Endian uint16 | UTF-8 Payload      | Computed over     |
  |              | 0x02=Hello   |                   |                    | Header + Payload  |
  |              | 0x03=Heartbt |                   |                    |                   |
  |              | 0x04=TLS     |                   |                    |                   |
  +--------------+--------------+-------------------+--------------------+-------------------+
  ```

#### Interactive Controls
1. **Message Input Box** + **Frame Type Dropdown** (`0x01 Routed Packet`, `0x02 Hello Handshake`, `0x03 Heartbeat`).
2. **Preset Buttons:** `"Hello Mesh!"`, `"123456789"` (pure payload check-vector mode so evaluators can verify `0x29B1`).
3. **Mode Toggle:** **Bitwise Shift-Register View** (educational step-by-step XOR animation) vs. **Fast Lookup-Table View** (how MeshLink runs on Android).
4. **Channel Interference Tool:** Click any **bit** (or click **"Flip Random Bit"**) on the transmitted frame before it reaches the receiver.

#### Visual Flow to Animate
1. **Step 1 — Frame Assembly:** Convert the user's text into UTF-8 hex/binary bytes and wrap it with the 4-byte MeshLink header (`0x01 | Type | Length`), color-coding each field.
2. **Step 2 — CRC-16 Computation:**
   - Start with 16-bit register = `0xFFFF` (`11111111 11111111`).
   - For each byte, show `crc ^= (byte << 8)`, then step through the 8 bit-shifts:
     - If MSB is `1` → shift left 1 and **XOR with `0x1021`** (highlight the XOR!).
     - If MSB is `0` → just shift left 1.
   - Display final 2-byte CRC in Hex (`0xXXXX`) and append it to the frame.
3. **Step 3 — Transmission & Corruption Test:**
   - Send frame across the BLE link. Allow clicking any bit in the binary view to flip `0 ↔ 1` (highlight corrupted bit in red).
4. **Step 4 — Receiver Verification:**
   - Receiver recalculates CRC-16 over `Header + Payload` and compares with the trailing 2-byte CRC.
   - **Match:** Green badge — *"Frame Valid — Passed to Routing Layer"*.
   - **Mismatch:** Red badge — *"CRC Mismatch (Expected `0xXXXX`, Got `0xYYYY`) — Corrupted Frame Dropped!"*
   - Include a small callout note: *"CRC detects accidental radio errors; cryptographic authenticity is handled separately by ECDSA & AES-GCM."*

---

### Tab 3: End-to-End Hybrid Encryption & Relay Privacy
**Question it answers:** *"If my message bounces through a stranger's phone, can they read it or change it?"*

#### Real MeshLink Specs (`EndToEnd.kt`)
- **Symmetric Cipher:** `AES-256-GCM` with a fresh random 256-bit session key and random 12-byte IV per message.
- **Additional Authenticated Data (AAD):** Binds packet metadata (`messageId`, `sourceId`, `destinationId`, `timestamp`, `ttl + hopCount`, `ackFor`, `returnPath`) so headers can’t be forged.
- **Key Wrapping:** Recipient's public key wraps the 32-byte AES key using `RSA-OAEP` (`SHA-256`).
- **Digital Signature:** Sender signs `(header, wrappedKey, iv, ciphertext)` with `SHA256withECDSA`.
- **Replay Window:** Message timestamp checked against a `300s` (5-minute) lifetime.

#### Interactive Controls
1. **Plaintext Message Input** (e.g., `"Meet at Library Gate B"`).
2. **Malicious Relay Toggle:** **"Tamper in Transit"** button (options: *Modify Ciphertext Byte* or *Forge Sender/Timestamp Metadata*).
3. **Step / Auto-Play Controls.**

#### Visual Flow to Animate
Use a 3-column layout: **Sender (Alice)** → **Intermediate Relay (Stranger)** → **Recipient (Bob)**.
1. **Sender (`seal`):**
   - Visually generate random `AES-256 Key` + `12B IV`.
   - Encrypt plaintext + metadata AAD → produces `Ciphertext` + `GCM Auth Tag`.
   - Lock the `AES-256 Key` inside an `RSA-OAEP` box using **Bob's Public Key**.
   - Attach **Alice's ECDSA Signature** badge over the whole envelope.
2. **Relay Phone View (The "Aha!" Moment):**
   - Show an X-ray card of what the intermediate phone sees:
     - **Visible:** Routing info (`From: Alice → To: Bob`, `TTL`, `Hop count`).
     - **Unreadable:** `wrapped`, `iv`, `body` (scrambled Base64/hex gibberish).
   - If **"Tamper in Transit"** is toggled, visually alter 1 byte in red before forwarding.
3. **Recipient (`open`):**
   - **Check 1 — ECDSA Signature Verification** using Alice's Public Key (if tampered → **FAIL & DROP** in red).
   - **Check 2 — Unwrap AES Key** using Bob's Private Key.
   - **Check 3 — AES-256-GCM Decrypt & AAD Check** (if ciphertext or metadata was altered → **GCM Tag Mismatch — REJECTED**).
   - **Success:** Original plaintext reveals cleanly on Bob's screen.

---

### Tab 4: BLE MTU Fragmentation & Out-of-Order Reassembly
**Question it answers:** *"Bluetooth Low Energy packets are tiny—how does MeshLink reliably send large encrypted JSON envelopes over BLE?"*

#### Real MeshLink Specs (`BleFragments.kt`)
- **Max Frame Size:** Up to `4,102 bytes` (`4,096 B` max payload + `6 B` frame header/CRC).
- **BLE Payload Size / MTU:** `20` to `512` bytes.
- **11-Byte Fragment Header:**
  ```text
  +------------+------------------+------------+------------+-----------------+--------------------+
  | MAGIC (1B) | TRANSFER ID (4B) | INDEX (2B) | COUNT (2B) | TOTAL LEN (2B)  | CHUNK DATA         |
  | 0x4D ('M') | uint32           | 0..count-1 | total #    | original length | (MTU - 11) bytes   |
  +------------+------------------+------------+------------+-----------------+--------------------+
  ```
- **Reassembly Safety:** Handles out-of-order arrival, rejects conflicting duplicates, caps concurrent incomplete transfers to `4`, and expires stalled transfers (`10s` no progress / `60s` max age).

#### Interactive Controls
1. **Message / Envelope Size Input** (or presets: *Short Text ~120 B*, *Encrypted Envelope ~680 B*, *GPS Pin + Group Roster ~1,200 B*).
2. **BLE MTU Slider:** `23 B` (legacy BLE default), `64 B`, `185 B`, `247 B`, `512 B` (negotiated MTU).
3. **Chaos Toggles:**
   - **"Shuffle Arrival Order"** (simulate packets arriving out of sequence).
   - **"Drop Fragment #k"** (simulate BLE packet loss + expiry timeout).

#### Visual Flow to Animate
1. **Split (`BleFragments.split`):** Take the full `MeshLinkFrame` bar and visually slice it into `N` equal chunks of `(MTU - 11)` bytes. Dynamically update the fragment count as the user drags the MTU slider (great visual contrast between MTU 23 vs. MTU 247!).
2. **Header Tagging:** Attach the 11-byte header badge (`0x4D | ID | idx/count | total`) onto each chunk.
3. **In-Flight & Reassembly (`FragmentAssembler`):**
   - Animate chunks traveling across BLE GATT. If **Shuffle** is on, show them arriving out of order (e.g., `#2`, `#0`, `#3`, `#1`) and snapping into their numbered slots in the receiver's buffer.
   - Show progress counter (`3 / 4 fragments received`) → once complete, merge back into the intact `MeshLinkFrame` and verify `size == total`.
   - If **Drop Fragment** is on, show the missing slot waiting, the `10s` inactivity timer counting down (accelerated for demo), and the buffer safely expiring and freeing memory.

---

## Optional Bonus Simulations (If Time Permits)

### Bonus A: Broadcast Channels & Passphrase Privacy (`MeshChannel.kt`)
- Show a message sent to `#emergency` (public) vs. `#rescue-team` (passphrase-protected) flooding across a mesh.
- Highlight:
  - Controlled flooding (`TTL` decrement + `SeenMessageManager` deduplication prevents infinite loops).
  - For passphrase channels, every node relays the **opaque topic hash** (`enc:<SHA-256 prefix>`) without even knowing the channel name, while only nodes with the matching passphrase derive the `PBKDF2-HMAC-SHA256` (10,000 iterations) + `AES-256-GCM` key to decrypt it.

### Bonus B: Replay Attack & Timestamp Window Defense (`EndToEnd.kt`)
- Show an eavesdropper copying a valid encrypted packet and re-broadcasting it:
  1. **Immediate replay:** Blocked by `seenData` duplicate cache.
  2. **Delayed replay (> 5 minutes later):** Rejected by the `300s` `EndToEnd.LIFETIME` check (and timestamp cannot be edited because it is locked inside GCM AAD + ECDSA signature).

---

## Suggested Build Order (So We Always Have Something Demo-Ready)

1. **First (Must-Have):** **Tab 1 (AODV Mesh + Node Kill)** & **Tab 2 (CRC-16-CCITT + Bit Flip)**
2. **Second (High-Impact):** **Tab 3 (End-to-End Hybrid Encryption + Relay View)**
3. **Third (Great Technical Depth):** **Tab 4 (BLE MTU Fragmentation & Reassembly)**
4. **Stretch:** Bonus A / Bonus B if there is leftover time.

---

## Reference Files in This Repo

If you want to verify exact logic or test vectors directly from the Android code:
- AODV Routing: `app/src/main/java/com/meshlink/app/domain/routing/AodvEngine.kt`
- CRC-16-CCITT: `app/src/main/java/com/meshlink/app/domain/crc/Crc16Ccitt.kt`
- Binary Framing: `app/src/main/java/com/meshlink/app/data/transport/framing/MeshLinkFrame.kt`
- BLE Fragmentation: `app/src/main/java/com/meshlink/app/data/transport/framing/BleFragments.kt`
- End-to-End Crypto: `app/src/main/java/com/meshlink/app/security/EndToEnd.kt`
- Passphrase Channels: `app/src/main/java/com/meshlink/app/security/MeshChannel.kt`
