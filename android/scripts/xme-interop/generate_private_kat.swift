import CryptoKit
import Foundation

// Regenerates the cross-platform test vectors for the private message envelope.
// Run: swift android/scripts/xme-interop/generate_private_kat.swift
// It re-implements ios/App/PrivateMessageCodec.swift with software P-256 keys and writes
// /tmp/xme_private_kat.json. The committed copy at
// android/app/src/androidTest/assets/private-message-kat.json is the same JSON without
// the redundant cardJson fields (the private scalar/public point change on every run,
// so the committed file is kept as the frozen fixture).
// verify_android_sealed.swift in this directory opens what the Android codec sealed.

// Reproduces PrivateMessageCodec seal/open with software keys so the Android
// implementation can be checked byte-for-byte.
let magic = Data([0x58, 0x4d, 0x45, 0x50, 1])
let chunk = 256 * 1024
let maxEnvelope = 16 * 1024 * 1024
let maxPayload = 15 * 1024 * 1024

func encode<T: Encodable>(_ value: T) throws -> Data {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
    return try encoder.encode(value)
}
func number(_ value: Int) -> Data { var n = UInt32(value).bigEndian; return withUnsafeBytes(of: &n) { Data($0) } }
struct Metadata: Codable { let kind: String; let name: String }
struct Card: Codable { let version: Int; let account: String; let peer: String; let publicKey: Data }
struct PairInfo { let local: Card; let remote: Card; let digest: Data; let isFirst: Bool }
func makePair(local: Card, remote: Card) throws -> PairInfo {
    let isFirst = local.account.utf8.lexicographicallyPrecedes(remote.account.utf8)
    let digest = Data(SHA256.hash(data: try encode(isFirst ? [local, remote] : [remote, local])))
    return PairInfo(local: local, remote: remote, digest: digest, isFirst: isFirst)
}
func info(_ pair: PairInfo, _ id: UUID, _ length: Int, own: Bool) -> Data {
    magic + pair.digest + Data(id.uuidString.utf8) + number(length) + Data([pair.isFirst ? 1 : 0, own ? 1 : 0])
}
struct Header: Codable {
    let id: UUID; let pair: Data; let fromFirst: Bool; let length: Int
    let remoteEncapsulation: Data; let remoteKey: Data
    let ownEncapsulation: Data; let ownKey: Data
}
func seal(kind: String, name: String, bytes: Data, id: UUID, pair: PairInfo, key: P256.KeyAgreement.PrivateKey) throws -> Data {
    let metadata = try encode(Metadata(kind: kind, name: name))
    let plain = number(metadata.count) + metadata + bytes
    let remote = try P256.KeyAgreement.PublicKey(compressedRepresentation: pair.remote.publicKey)
    let own = try P256.KeyAgreement.PublicKey(compressedRepresentation: pair.local.publicKey)
    let contentKey = SymmetricKey(size: .bits256)
    let rawKey = contentKey.withUnsafeBytes { Data($0) }
    var recipient = try HPKE.Sender(recipientKey: remote, ciphersuite: .P256_SHA256_AES_GCM_256,
        info: info(pair, id, plain.count, own: false), authenticatedBy: key)
    var sender = try HPKE.Sender(recipientKey: own, ciphersuite: .P256_SHA256_AES_GCM_256,
        info: info(pair, id, plain.count, own: true), authenticatedBy: key)
    let header = try encode(Header(id: id, pair: pair.digest, fromFirst: pair.isFirst, length: plain.count,
        remoteEncapsulation: recipient.encapsulatedKey, remoteKey: try recipient.seal(rawKey),
        ownEncapsulation: sender.encapsulatedKey, ownKey: try sender.seal(rawKey)))
    let prefix = magic + number(header.count) + header
    let aad = Data(SHA256.hash(data: prefix))
    var envelope = prefix
    for (index, offset) in stride(from: 0, to: plain.count, by: chunk).enumerated() {
        let part = plain[offset..<min(offset + chunk, plain.count)]
        let sealed = try AES.GCM.seal(part, using: contentKey, authenticating: aad + number(index))
        envelope.append(sealed.combined!)
    }
    return envelope
}

func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }

let aKey = P256.KeyAgreement.PrivateKey()
let bKey = P256.KeyAgreement.PrivateKey()
let aCard = Card(version: 1, account: "wxid_alice", peer: "wxid_bob", publicKey: aKey.publicKey.compressedRepresentation)
let bCard = Card(version: 1, account: "wxid_bob", peer: "wxid_alice", publicKey: bKey.publicKey.compressedRepresentation)
let pair = try makePair(local: aCard, remote: bCard)

var vectors: [[String: String]] = []
func addCase(_ label: String, kind: String, name: String, bytes: Data, id: UUID) throws {
    let envelope = try seal(kind: kind, name: name, bytes: bytes, id: id, pair: pair, key: aKey)
    vectors.append(["label": label, "id": id.uuidString.lowercased(), "kind": kind, "name": name,
                    "bytes": hex(bytes), "envelope": hex(envelope)])
}
let textID = UUID(uuidString: "11111111-1111-4111-8111-111111111111")!
let picID = UUID(uuidString: "22222222-2222-4222-8222-222222222222")!
let bigID = UUID(uuidString: "33333333-3333-4333-8333-333333333333")!
try addCase("text-ascii", kind: "text", name: "message.txt", bytes: Data("hello 私密 世界".utf8), id: textID)
try addCase("picture-name", kind: "picture", name: "IMG_0001.JPG", bytes: Data([0xff, 0xd8, 0xff, 0xe0, 1, 2, 3]), id: picID)
var big = Data()
for i in 0..<600000 { big.append(UInt8(i % 251)) }
try addCase("two-chunks", kind: "file", name: "notes.bin", bytes: big, id: bigID)

let cardA = String(data: try encode(aCard), encoding: .utf8)!
let cardB = String(data: try encode(bCard), encoding: .utf8)!
let out: [String: Any] = [
    "a": ["account": "wxid_alice", "peer": "wxid_bob",
          "private": hex(aKey.rawRepresentation), "public": hex(aKey.publicKey.compressedRepresentation),
          "cardJson": cardA, "cardB64": "XME1:" + (try encode(aCard)).base64EncodedString()],
    "b": ["account": "wxid_bob", "peer": "wxid_alice",
          "private": hex(bKey.rawRepresentation), "public": hex(bKey.publicKey.compressedRepresentation),
          "cardJson": cardB, "cardB64": "XME1:" + (try encode(bCard)).base64EncodedString()],
    "pairDigest": hex(pair.digest),
    "isFirst": pair.isFirst,
    "vectors": vectors,
]
let json = try JSONSerialization.data(withJSONObject: out, options: [.sortedKeys])
try json.write(to: URL(fileURLWithPath: "/tmp/xme_private_kat.json"))
print("wrote /tmp/xme_private_kat.json", json.count)
