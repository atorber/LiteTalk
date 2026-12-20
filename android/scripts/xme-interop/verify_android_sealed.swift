import CryptoKit
import Foundation

// Opens envelopes sealed by the Android codec with the same rules as
// ios/App/PrivateMessageCodec.swift (info binds header.fromFirst, see its line 184).
// Usage (from the repository root, after :app:testDebugUnitTest wrote the sealed file):
//   swift android/scripts/xme-interop/verify_android_sealed.swift \
//     android/app/src/androidTest/assets/private-message-kat.json \
//     android/app/build/outputs/xme-android-sealed.json
let magic = Data([0x58, 0x4d, 0x45, 0x50, 1])
let chunk = 256 * 1024
func number(_ value: Int) -> Data { var n = UInt32(value).bigEndian; return withUnsafeBytes(of: &n) { Data($0) } }
func encode<T: Encodable>(_ value: T) throws -> Data {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
    return try encoder.encode(value)
}
struct Metadata: Codable { let kind: String; let name: String }
struct Card: Codable { let version: Int; let account: String; let peer: String; let publicKey: Data }
struct PairInfo { let local: Card; let remote: Card; let digest: Data; let isFirst: Bool }
func makePair(local: Card, remote: Card) throws -> PairInfo {
    let isFirst = local.account.utf8.lexicographicallyPrecedes(remote.account.utf8)
    let digest = Data(SHA256.hash(data: try encode(isFirst ? [local, remote] : [remote, local])))
    return PairInfo(local: local, remote: remote, digest: digest, isFirst: isFirst)
}
func info(_ pair: PairInfo, _ id: UUID, _ length: Int, _ fromFirst: Bool, own: Bool) -> Data {
    magic + pair.digest + Data(id.uuidString.utf8) + number(length) + Data([fromFirst ? 1 : 0, own ? 1 : 0])
}
struct Header: Codable {
    let id: UUID; let pair: Data; let fromFirst: Bool; let length: Int
    let remoteEncapsulation: Data; let remoteKey: Data
    let ownEncapsulation: Data; let ownKey: Data
}
func unhex(_ value: String) -> Data {
    var out = Data()
    var index = value.startIndex
    while index < value.endIndex {
        let next = value.index(index, offsetBy: 2)
        out.append(UInt8(value[index..<next], radix: 16)!)
        index = next
    }
    return out
}
func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
func open(_ envelope: Data, _ id: UUID, _ pair: PairInfo, _ key: P256.KeyAgreement.PrivateKey, outgoing: Bool) throws -> (Metadata, Data) {
    precondition(envelope.count > 9 && envelope.prefix(5) == magic, "bad magic")
    let headerSize = Int(envelope[5..<9].reduce(0) { $0 << 8 | Int($1) })
    let header = try JSONDecoder().decode(Header.self, from: envelope[9..<9 + headerSize])
    precondition(header.id == id && header.pair == pair.digest, "header identity")
    let own = header.fromFirst == pair.isFirst
    precondition(own == outgoing, "direction")
    let sender = try P256.KeyAgreement.PublicKey(compressedRepresentation: own ? pair.local.publicKey : pair.remote.publicKey)
    var recipient = try HPKE.Recipient(privateKey: key, ciphersuite: .P256_SHA256_AES_GCM_256,
        info: info(pair, id, header.length, header.fromFirst, own: own),
        encapsulatedKey: own ? header.ownEncapsulation : header.remoteEncapsulation, authenticatedBy: sender)
    let contentKey = try recipient.open(own ? header.ownKey : header.remoteKey)
    let prefix = envelope[0..<9 + headerSize]
    let aad = Data(SHA256.hash(data: prefix))
    var plain = Data()
    var offset = 9 + headerSize
    var index = 0
    while plain.count < header.length {
        let partLength = min(chunk, header.length - plain.count)
        let end = offset + 28 + partLength
        let sealed = try AES.GCM.SealedBox(combined: envelope[offset..<end])
        plain += try AES.GCM.open(sealed, using: SymmetricKey(data: contentKey), authenticating: aad + number(index))
        offset = end
        index += 1
    }
    let metaSize = Int(plain[0..<4].reduce(0) { $0 << 8 | Int($1) })
    let metadata = try JSONDecoder().decode(Metadata.self, from: plain[4..<4 + metaSize])
    return (metadata, plain[4 + metaSize..<plain.count])
}
func load(_ path: String) throws -> [String: Any] {
    try JSONSerialization.jsonObject(with: Data(contentsOf: URL(fileURLWithPath: path))) as! [String: Any]
}
let arguments = CommandLine.arguments
guard arguments.count == 3 else { print("usage: verify <kat.json> <sealed.json>"); exit(2) }
let kat = try load(arguments[1])
let sealed = try load(arguments[2])
func side(_ name: String) throws -> (Card, P256.KeyAgreement.PrivateKey) {
    let fields = kat[name] as! [String: String]
    let raw = fields["cardB64"]!
    let cardData = Data(base64Encoded: String(raw.dropFirst(5)))!
    let card = try JSONDecoder().decode(Card.self, from: cardData)
    let key = try P256.KeyAgreement.PrivateKey(rawRepresentation: unhex(fields["private"]!))
    return (card, key)
}
let (aCard, aKey) = try side("a")
let (bCard, bKey) = try side("b")
let fromA = try makePair(local: aCard, remote: bCard)
let fromB = try makePair(local: bCard, remote: aCard)
let vectors = try load(arguments[1])["vectors"] as! [[String: String]]
var failures = 0
for vector in vectors {
    let label = vector["label"]!
    let entry = sealed[label] as! [String: String]
    let id = UUID(uuidString: entry["id"]!)!
    let envelope = unhex(entry["envelope"]!)
    let expected = unhex(vector["bytes"]!)
    for (who, pair, key, outgoing) in [("alice", fromA, aKey, true), ("bob", fromB, bKey, false)] {
        do {
            let (metadata, plain) = try open(envelope, id, pair, key, outgoing: outgoing)
            let ok = plain == expected && metadata.kind == vector["kind"]! && metadata.name == vector["name"]!
            print("\(label) opened by \(who): \(ok ? "OK" : "MISMATCH"), kind=\(metadata.kind) name=\(metadata.name) bytes=\(plain.count) envelope=\(envelope.count)")
            if !ok { failures += 1 }
        } catch {
            print("\(label) opened by \(who): FAILED \(error)")
            failures += 1
        }
    }
}
print(failures == 0 ? "ALL ANDROID-SEALED ENVELOPES OPEN" : "FAILURES: \(failures)")
exit(failures == 0 ? 0 : 1)
