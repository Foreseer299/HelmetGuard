# HelmetGuard BLE Audio Protocol v1 — implementation draft

Status: software prototype. Android and ESP32 codec/protocol code builds, and the firmware exposes an authenticated audio endpoint with `outputReady=false`. This does not claim physical ESP32/MAX98357A playback has passed; decoded prototype blocks are deliberately not played.

## UUIDs

| Item | UUID | Properties |
|---|---|---|
| Service | `8F7A0000-6B1D-4A63-9F2A-4F5E52A21000` | Primary |
| Capabilities | `8F7A0001-6B1D-4A63-9F2A-4F5E52A21000` | Read |
| Control | `8F7A0002-6B1D-4A63-9F2A-4F5E52A21000` | Write + Indicate |
| Data | `8F7A0003-6B1D-4A63-9F2A-4F5E52A21000` | Write Without Response |
| Status | `8F7A0004-6B1D-4A63-9F2A-4F5E52A21000` | Notify |

Existing safety service FFF0–FFF3 remains unchanged and has priority over audio.
All multi-byte values are little-endian. Control and Data use CRC-16/CCITT-FALSE (`poly=1021`, `init=FFFF`, no reflection, `xorout=0000`).

## Audio format

- mono, 16 kHz;
- IMA ADPCM 4-bit;
- maximum 256 valid samples per independently decodable block;
- block header: `predictor:i16, stepIndex:u8, reserved:u8=0, validSamples:u16, encodedBytes:u16`;
- predictor is valid sample 0;
- remaining samples are low nibble first, then high nibble;
- `encodedBytes = ceil((validSamples - 1)/2)`.

Cross-language vectors are in `audio_vectors_v1.json`. The required equality is Android decode == ESP32 decode. ADPCM is lossy, so decoded PCM is not required to equal original PCM.

## Startup buffering and cumulative authorization

At 16 kHz and 256 samples/block each block covers 16 ms. An 800 ms startup buffer therefore needs **50 blocks**.

Audio v1 does not use replaceable/delta credits. The receiver reports an inclusive cumulative frontier:

```text
authorizedThroughSeq:u16
```

The sender may transmit only sequences from its current `nextToSend` through that frontier. `nextToSend` is never overwritten by a status update. A stale or duplicate status cannot grant capacity twice. Before playback, the receiver must authorize at least the 50 startup blocks, and it may continue extending the frontier whenever buffer capacity is available. After playback begins, it extends the frontier as blocks leave the receive buffer.

A lost Status notification can only stall the sender. After 750 ms without progress, the sender uses reliable `QUERY_STATUS`; it must not speculate beyond the frontier.

## Control, capabilities and status prototype frames

All frames below end in CRC16 over every preceding byte.

```text
Capabilities (18 bytes):
version:u8, codec:u8, flags:u8, channels:u8, sampleRate:u32,
blockSamples:u16, startupBlocks:u16, maximumBlockBytes:u16,
preferredMtu:u16, crc16:u16
flags bit0=decoderSupported, bit1=outputReady

Control:
version:u8, opcode:u8, sessionId:u32, audioId:u32,
payloadLength:u16, payload:N, crc16:u16

Status (14 bytes in alpha01):
version:u8, code:u8, sessionId:u32, expectedSeq:u16,
authorizedThroughSeq:u16, flags:u8, reserved:u8, crc16:u16
flags bit0=outputReady
```

Alpha01 status code 1 means `DECODED_NOT_PLAYED`; it must never be interpreted as audible playback. Later bench firmware will add explicit STARTED/COMPLETED/CRC_ERROR/UNDERRUN/ABORTED states before setting `outputReady=true`.

## Data packet

```text
version:u8
flags:u8
sessionId:u32
audioId:u32
blockSeq:u16
payloadLength:u16
adpcmBlock:N
packetCrc16:u16
```

Fixed overhead is 16 bytes. ATT value max is `negotiatedMtu - 3`; therefore maximum ADPCM block bytes are `MTU - 3 - 16`. Dynamic TTS is enabled only after measured MTU, encrypted throughput, buffer capacity and concurrent telemetry are acceptable.

## Sessions and recovery

- A new random non-zero sessionId is opened on each BLE READY connection.
- Every utterance has a new non-zero audioId.
- Receiver accepts only expectedSeq; future blocks return `SEQ_GAP` and are not queued.
- Duplicates at or below ackThroughSeq are ignored idempotently.
- App retains unacknowledged blocks and resends from expectedSeq.
- Disconnect or new session clears audio state. Old packets cannot resume playback.
- Expiry is relative: phone checks age before START; helmet counts expiry from START acceptance using its own monotonic clock.

## Streaming integrity

Each Data packet is checked before decode with CRC16. A whole-audio CRC32 covers the concatenation of encoded ADPCM blocks in sequence order and is checked at the end. Because playback is streamed, final CRC32 cannot protect or retract audio already played; a mismatch is reported as partial/error.

## Accident preemption

On a hardware or phone incident, the helmet rejects the current audioId, stops ordinary I2S DMA without waiting for a long fade, clears DMA/ring buffers, rejects late packets for the aborted session/audio pair, and emits `ABORTED_BY_INCIDENT`. FFF2 incident and FFF3 ACK/Cancel remain ahead of audio traffic.

## Security

Audio Capabilities/Control/Data require an authenticated encrypted BLE link. Companion Device association is not sufficient. The prototype firmware generates and stores a per-device six-digit passkey, exposes it on the serial provisioning channel, and uses it in SMP bonding. Production packaging must replace the serial provisioning step with a per-device printed/QR credential and a physical pairing window. Performance and preemption tests must use the final encrypted mode.
