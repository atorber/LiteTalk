import Foundation
import UniformTypeIdentifiers

/// Files are explicitly picked by the user. The JS bridge never queries chat
/// history or exposes provider URLs or host paths; the native picker may return
/// only the names and frozen bytes of user-confirmed attachments.
struct MiniProgramDocumentRequest: Sendable {
    let count: Int
    let type: String
    let extensions: Set<String>
    static let maxBytes = 100 * 1024 * 1024

    init?(_ params: [String: Any]) {
        let count = params["count"] as? Int ?? (params["count"] == nil ? 1 : 0)
        let type = params["type"] as? String ?? (params["type"] == nil ? "all" : "")
        guard (1...100).contains(count), ["all", "file", "image", "video"].contains(type) else { return nil }
        let filters = params["extension"] as? [String] ?? []
        guard params["extension"] == nil || (1...64).contains(filters.count) else { return nil }
        var cleaned = Set<String>()
        for value in filters {
            let name = String(value.hasPrefix(".") ? value.dropFirst() : value[...]).lowercased()
            guard (1...16).contains(name.utf8.count),
                name.utf8.allSatisfy({ (48...57).contains($0) || (97...122).contains($0) })
            else { return nil }
            cleaned.insert(name)
        }
        self.count = count
        self.type = type
        extensions = cleaned
    }

    var allowedTypes: [UTType] {
        let types = extensions.sorted().compactMap { UTType(filenameExtension: $0) }
        if !types.isEmpty && types.count == extensions.count { return types }
        if type == "image" { return [.image] }
        if type == "video" { return [.movie] }
        return [.data]
    }

    struct Item: Sendable {
        let name: String
        let type: String
        let ext: String
        let data: Data
        let time: Double?
    }

    func kind(for name: String) -> String? {
        let ext = (name as NSString).pathExtension.lowercased()
        guard (1...512).contains(name.utf8.count), !name.hasPrefix("."),!name.hasSuffix("."),
              name == name.trimmingCharacters(in:.whitespacesAndNewlines),
              name.rangeOfCharacter(from:CharacterSet(charactersIn:"/\\:")) == nil,
              !name.unicodeScalars.contains(where:{CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl}),
              extensions.isEmpty || extensions.contains(ext) else { return nil }
        let uti = UTType(filenameExtension:ext)
        let kind = uti?.conforms(to:.image) == true ? "image" : uti?.conforms(to:.movie) == true ? "video" : "file"
        return type == "all" || type == kind ? kind : nil
    }

    func confirmed(_ selected: [MiniProgramPickedAttachment]) throws -> [Item] {
        guard (1...count).contains(selected.count),Set(selected.map(\.id)).count == selected.count else {
            throw CocoaError(.fileReadInvalidFileName)
        }
        var remaining = Self.maxBytes
        return try selected.map { file in
            guard let kind = kind(for:file.name),!file.data.isEmpty,file.data.count <= remaining else {
                throw CocoaError(.fileReadInvalidFileName)
            }
            remaining -= file.data.count
            return Item(name:file.name,type:kind,ext:(file.name as NSString).pathExtension.lowercased(),data:file.data,time:nil)
        }
    }

    func read(_ urls: [URL]) throws -> [Item] {
        guard (1...count).contains(urls.count), Set(urls).count == urls.count else {
            throw CocoaError(.fileReadInvalidFileName)
        }
        var result: [Item] = []
        var remaining = Self.maxBytes
        for url in urls {
            try Task.checkCancellation()
            guard url.isFileURL, url.host == nil || url.host == "" || url.host == "localhost" else {
                throw CocoaError(.fileReadNoPermission)
            }
            let name = url.lastPathComponent
            let ext = url.pathExtension.lowercased()
            guard let kind = kind(for:name) else { throw CocoaError(.fileReadInvalidFileName) }
            let access = url.startAccessingSecurityScopedResource()
            defer { if access { url.stopAccessingSecurityScopedResource() } }
            let props = try url.resourceValues(forKeys: [
                .fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey, .contentModificationDateKey,
            ])
            guard props.isRegularFile == true, props.isSymbolicLink != true, let size = props.fileSize,
                size >= 0, size <= remaining
            else { throw CocoaError(.fileReadTooLarge) }
            let data = try Data(contentsOf: url)
            guard data.count == size else { throw CocoaError(.fileReadCorruptFile) }
            result.append(
                Item(
                    name: name, type: kind, ext: ext, data: data,
                    time: props.contentModificationDate?.timeIntervalSince1970))
            remaining -= size
        }
        return result
    }

    func publish(_ items: [Item], to files: MiniProgramFileSystem) throws -> [[String: Any]] {
        guard (1...count).contains(items.count) else { throw CocoaError(.fileReadInvalidFileName) }
        var published: [URL] = []
        do {
            var output: [[String: Any]] = []
            for item in items {
                try Task.checkCancellation()
                let path = files.makeTempPath(ext: item.ext)
                try item.data.write(to: path.fileURL, options: .withoutOverwriting)
                published.append(path.fileURL)
                var row: [String: Any] = [
                    "name": item.name, "type": item.type, "path": path.wxPath, "size": item.data.count,
                ]
                if let time = item.time { row["time"] = Int(time) }
                output.append(row)
            }
            return output
        } catch {
            for url in published { try? FileManager.default.removeItem(at: url) }
            throw error
        }
    }
}

public struct MiniProgramPickedAttachment: Sendable {
    let id: UUID
    let name: String
    let data: Data
    public init(id: UUID, name: String, data: Data) {
        self.id = id
        self.name = name
        self.data = data
    }
}

public struct MiniProgramAttachmentRequest: Identifiable, Sendable {
    public let id = UUID()
    public let account: String
    public let title: String
    let pageId: Int
    let filter: MiniProgramDocumentRequest
    public var count: Int { filter.count }
    public var limit: Int { MiniProgramDocumentRequest.maxBytes }
    public func accepts(_ name: String) -> Bool { filter.kind(for: name) != nil }

    init?(session: MiniProgramSessionHandle, pageId: Int, filter: MiniProgramDocumentRequest) {
        let info = session.launchInfo
        guard pageId > 0, let account = info.accountUsername, !account.isEmpty, !session.sessionId.isEmpty,
            info.localWxapkgBase64 == nil, !info.isBuiltInDemo, info.versionType == 0,
            info.appId == session.metadata.appId, !info.appId.isEmpty
        else { return nil }
        self.account = account
        self.title = info.displayTitle
        self.pageId = pageId
        self.filter = filter
    }
}

public enum MiniProgramAttachmentOutcome: Sendable {
    case selected([MiniProgramPickedAttachment])
    case systemFiles, cancelled
}

#if canImport(SwiftUI)
import SwiftUI
public typealias MiniProgramAttachmentPresenter =
    @MainActor (
        MiniProgramAttachmentRequest, @escaping @MainActor (MiniProgramAttachmentOutcome) -> Void
    ) -> AnyView
#endif

/// Export a frozen copy from this account/app's writable files only. The
/// destination and any file-provider access tokens stay in the native picker.
struct MiniProgramDocumentExport: Sendable {
    let name: String
    private let source: URL

    init?(_ params: [String: Any], files: MiniProgramFileSystem) {
        guard let path = params["filePath"] as? String, path.hasPrefix("wxfile://"),
              ["usr/", "temp/", "tmp_", "store/", "store_"].contains(where: { path.dropFirst("wxfile://".count).hasPrefix($0) }),
              !path.contains("\\"), !path.contains("?"), !path.contains("#"), !path.hasSuffix("/"),
              case .local(let url, true) = files.resolve(path),
              params["fileName"] == nil || params["fileName"] is String else { return nil }
        let name = params["fileName"] as? String ?? url.lastPathComponent
        guard !name.hasPrefix("."), !name.hasSuffix("."), (1...200).contains(name.utf8.count),
              name == name.trimmingCharacters(in: .whitespacesAndNewlines),
              name.rangeOfCharacter(from: CharacterSet(charactersIn: "/\\:")) == nil,
              !name.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl }),
              (name as NSString).pathExtension.lowercased() == url.pathExtension.lowercased() else { return nil }
        self.name = name
        source = url
    }

    // A message share is a user-driven system activity, never a direct
    // send. Only the app-owned source chosen by this API can be staged.
    static func share(_ event: String, params: [String: Any], files: MiniProgramFileSystem) -> Self? {
        guard params["toUserName"] == nil, params["recipient"] == nil, params["chatId"] == nil else { return nil }
        switch event {
        case "shareFileMessage": return Self(params, files: files)
        case "shareVideoMessage":
            guard let path = params["videoPath"] as? String,
                let item = Self(["filePath": path], files: files),
                ["mov", "mp4", "m4v"].contains(item.source.pathExtension.lowercased())
            else { return nil }
            return item
        default: return nil
        }
    }

    func snapshot() throws -> URL {
        let values = try source.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard values.isRegularFile == true, values.isSymbolicLink == false, let size = values.fileSize,
              (0...MiniProgramDocumentRequest.maxBytes).contains(size) else { throw CocoaError(.fileReadNoPermission) }
        let manager = FileManager.default
        let folder = manager.temporaryDirectory.appendingPathComponent("lt-export-" + UUID().uuidString, isDirectory: true)
        try manager.createDirectory(at: folder, withIntermediateDirectories: false, attributes: [.posixPermissions: 0o700])
        do {
            try Task.checkCancellation()
            let file = folder.appendingPathComponent(name)
            let bytes = try Data(contentsOf: source)
            guard bytes.count == size else { throw CocoaError(.fileReadCorruptFile) }
            try bytes.write(to: file, options: .withoutOverwriting)
            return file
        } catch {
            try? manager.removeItem(at: folder)
            throw error
        }
    }
}

struct MiniProgramContactSelection: Sendable {
    let name: String
    let number: String

    init?(name: String, number: String) {
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let number = number.trimmingCharacters(in: .whitespacesAndNewlines)
        guard name.utf8.count <= 512, (1...80).contains(number.utf8.count), number.contains(where: \.isNumber),
            !(name + number).unicodeScalars.contains(where: {
                CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl
            })
        else { return nil }
        self.name = name
        self.number = number
    }

    var values: [String: Any] { ["phoneNumber": number, "displayName": name, "phoneNumberList": [number]] }
}

#if os(iOS)
import UIKit
import ContactsUI

/// A one-shot, system-owned selector. The contacts picker hands us one
/// selected property, never the full list of numbers or a contacts grant.
@MainActor
final class MiniProgramSystemSelection: NSObject, UIDocumentPickerDelegate, CNContactPickerDelegate,
    UIAdaptivePresentationControllerDelegate
{
    enum Value {
        case files([URL])
        case contact(MiniProgramContactSelection)
    }
    private var pending: CheckedContinuation<Value?, Never>?
    private weak var active: UIViewController?

    func choose(_ request: MiniProgramDocumentRequest?, from host: UIViewController) async -> Value? {
        guard pending == nil, host.view.window != nil, host.presentedViewController == nil, !Task.isCancelled else {
            return nil
        }
        let view: UIViewController
        if let request {
            let picker = UIDocumentPickerViewController(forOpeningContentTypes: request.allowedTypes, asCopy: true)
            picker.allowsMultipleSelection = request.count > 1
            picker.delegate = self
            view = picker
        } else {
            let picker = CNContactPickerViewController()
            picker.displayedPropertyKeys = [CNContactPhoneNumbersKey]
            picker.predicateForEnablingContact = NSPredicate(format: "phoneNumbers.@count > 0")
            picker.predicateForSelectionOfContact = NSPredicate(value: false)
            picker.predicateForSelectionOfProperty = NSPredicate(format: "key == %@", CNContactPhoneNumbersKey)
            picker.delegate = self
            view = picker
        }
        return await present(view, from: host)
    }

    func export(_ snapshot: URL, from host: UIViewController) async -> Bool {
        guard pending == nil, host.view.window != nil, host.presentedViewController == nil, !Task.isCancelled else {
            return false
        }
        let view = UIDocumentPickerViewController(forExporting: [snapshot], asCopy: true)
        view.delegate = self
        guard case .files(let urls) = await present(view, from: host) else { return false }
        return urls.count == 1
    }

    func share(_ snapshot: URL, from host: UIViewController) async -> Bool {
        guard pending == nil, host.view.window != nil, host.presentedViewController == nil, !Task.isCancelled else {
            return false
        }
        let view = UIActivityViewController(activityItems: [snapshot], applicationActivities: nil)
        let identity = ObjectIdentifier(view)
        view.popoverPresentationController?.sourceView = host.view
        view.popoverPresentationController?.sourceRect = CGRect(
            x: host.view.bounds.midX, y: host.view.bounds.midY, width: 1, height: 1)
        view.completionWithItemsHandler = { [weak self] _, completed, _, error in
            let success = completed && error == nil
            Task { @MainActor in
                guard let self, let view = self.active, ObjectIdentifier(view) == identity else { return }
                self.finish(success ? .files([snapshot]) : nil)
            }
        }
        guard case .files(let urls) = await present(view, from: host) else { return false }
        return urls == [snapshot]
    }

    private func present(_ view: UIViewController, from host: UIViewController) async -> Value? {
        active = view
        return await withCheckedContinuation { callback in
            pending = callback
            host.present(view, animated: true)
            view.presentationController?.delegate = self
            if view.presentingViewController == nil { cancel() }
        }
    }

    func cancel() { finish(nil) }
    private func finish(_ selection: Value?) {
        guard let callback = pending else { return }
        pending = nil
        let view = active
        active = nil
        if let view, view.presentingViewController != nil, !view.isBeingDismissed {
            view.dismiss(animated: true) { callback.resume(returning: selection) }
        } else {
            callback.resume(returning: selection)
        }
    }

    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        if presentationController.presentedViewController === active { cancel() }
    }
    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { if controller === active { cancel() } }
    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard controller === active else { return }
        finish(.files(urls))
    }
    nonisolated func contactPickerDidCancel(_ picker: CNContactPickerViewController) {
        let id = ObjectIdentifier(picker)
        Task { @MainActor [weak self] in
            guard let self, let active = self.active, ObjectIdentifier(active) == id else { return }
            self.cancel()
        }
    }

    nonisolated func contactPicker(_ picker: CNContactPickerViewController, didSelect property: CNContactProperty) {
        guard property.key == CNContactPhoneNumbersKey, let phone = property.value as? CNPhoneNumber else {
            contactPickerDidCancel(picker)
            return
        }
        // Transfer only the chosen fields across the actor boundary. Never keep
        // a CNContact object, the original picker or unselected phone numbers.
        let id = ObjectIdentifier(picker)
        let person = property.contact
        let formatter = CNContactFormatter.descriptorForRequiredKeys(for: .fullName)
        let name =
            person.areKeysAvailable([formatter])
            ? (CNContactFormatter.string(from: person, style: .fullName) ?? "") : ""
        let selected = MiniProgramContactSelection(name: name, number: phone.stringValue)
        Task { @MainActor [weak self] in
            guard let self, let active = self.active, ObjectIdentifier(active) == id else { return }
            self.finish(selected.map(Value.contact))
        }
    }

}
#endif
