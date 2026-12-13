import AVFoundation
import CryptoKit
import ImageIO
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

struct CloudNoteTarget: Identifiable {
    let id = UUID()
    let account: String
    let generation: UInt64
    let lease: UUID
    let version: CloudFavoriteVersion?
    let initial: [CloudNoteBlock]

    @MainActor init(workspace: NativeWorkspace) {
        account = workspace.account
        generation = workspace.receptionGeneration
        lease = workspace.lease
        version = nil
        initial = [.init()]
    }

    @MainActor init?(workspace: NativeWorkspace, record: CloudFavoriteRecord, document: CloudNoteDocument) {
        guard record.valid, let version = record.version, record.rich.editableNote == true, document.editable else { return nil }
        account = workspace.account
        generation = workspace.receptionGeneration
        lease = workspace.lease
        self.version = version
        var result = [CloudNoteBlock]()
        for block in document.blocks {
            switch block {
            case .text(let text): result.append(.init(text: text))
            case .media(let index):
                guard let media = record.rich.media.first(where: { $0.index == index }), media.anchor != nil else { return nil }
                result.append(.init(existing: media))
            case .heading, .bullet, .unknownAttachment, .missingAttachment: return nil
            }
        }
        initial = result
    }

    @MainActor func current(_ workspace: NativeWorkspace, in store: DemoStore) -> Bool {
        workspace.account == account && workspace.lease == lease && generation != 0 &&
            workspace.receptionGeneration == generation && workspace.phase == .connected &&
            workspace.displayedFavoritesInbox === store
    }
}

private struct CloudNoteUpload: Sendable {
    enum Kind: String, Sendable {
        case image, video, file
        var types: [UTType] {
            switch self {
            case .image: [.jpeg, .png, .gif, .webP]
            case .video: [.mpeg4Movie, .quickTimeMovie]
            case .file: [.data]
            }
        }
    }
    let kind: Kind
    let original: DiskOutgoingFile
    let format: String
    let duration: UInt32
    let thumb: DiskOutgoingFile?
    let preview: Data?

    func payload(sources: inout [FileHandle]) throws -> [String: Any] {
        func freeze(_ file: DiskOutgoingFile) throws -> [String: Any] {
            sources.append(try file.staging.openVerifiedReadHandle())
            return ["size": file.staging.expectedBytes, "sha256": file.sha256]
        }
        var result: [String: Any] = [
            "kind": "upload", "media": kind.rawValue, "title": original.staging.name,
            "format": format, "duration": duration, "file": try freeze(original),
        ]
        if let thumb { result["thumb"] = try freeze(thumb) }
        return result
    }

    static func stage(_ url: URL, kind: Kind, remaining: UInt64) async throws -> Self {
        try Task.checkCancellation()
        let original = try DiskOutgoingFile.stage(url, name: url.lastPathComponent, minimum: 1,
                                                   maximum: min(200 << 20, remaining), cancelled: { Task.isCancelled })
        return try await prepare(original, kind: kind, ext: url.pathExtension.lowercased())
    }

    static func stage(_ item: PhotosPickerItem, remaining: UInt64) async throws -> Self {
        let kind: Kind
        let bytes: Data
        let ext: String
        if item.supportedContentTypes.contains(where: { $0.conforms(to: .movie) }) {
            guard let clip = try await item.loadTransferable(type: PickedVideo.self) else { throw FileChoiceError.changed }
            kind = .video; bytes = clip.payload.movie; ext = "mp4"
        } else {
            guard let photo = try await item.loadTransferable(type: PickedPhoto.self) else { throw FileChoiceError.changed }
            kind = .image; bytes = photo.picture.jpeg; ext = "jpg"
        }
        try Task.checkCancellation()
        guard bytes.count <= remaining else { throw FileChoiceError.tooLarge }
        let name = (kind == .image ? "照片." : "视频.") + ext
        let staged = try await VerifiedStagedCopy.stage(bytes, name: name, maximum: 200 << 20)
        let file = DiskOutgoingFile(staging: staged.staging,
                                    sha256: SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined())
        return try await prepare(file, kind: kind, ext: ext)
    }

    private static func prepare(_ original: DiskOutgoingFile, kind: Kind, ext: String) async throws -> Self {
        let format = ext.utf8.count <= 12 && ext.utf8.allSatisfy { (48...57).contains($0) || (97...122).contains($0) } ? ext : ""
        let frame: CGImage
        var duration: UInt32 = 0
        switch kind {
        case .file:
            return .init(kind: kind, original: original, format: format, duration: 0, thumb: nil, preview: nil)
        case .image:
            guard !format.isEmpty, let still = FavoriteImage.frame(at: original.staging.url, edge: 400) else {
                throw FileChoiceError.changed
            }
            frame = still
        case .video:
            let movie = PrivateClip.localAsset(original.staging.url)
            let seconds = try await movie.load(.duration).seconds
            guard !format.isEmpty, seconds.isFinite, seconds > 0, seconds <= 86400, try await movie.load(.isPlayable)
            else { throw FileChoiceError.changed }
            duration = UInt32(seconds.rounded(.up))
            let generator = AVAssetImageGenerator(asset: movie)
            generator.appliesPreferredTrackTransform = true
            generator.maximumSize = CGSize(width: 400, height: 400)
            frame = try await generator.image(at: .zero).image
        }
        let bytes = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(bytes, UTType.jpeg.identifier as CFString, 1, nil)
        else { throw FileChoiceError.changed }
        CGImageDestinationAddImage(dest, frame, [kCGImageDestinationLossyCompressionQuality: 0.8] as CFDictionary)
        guard CGImageDestinationFinalize(dest) else { throw FileChoiceError.changed }
        let data = bytes as Data
        let staged = try await VerifiedStagedCopy.stage(data, name: "preview.jpg", maximum: 512 << 10)
        let thumb = DiskOutgoingFile(staging: staged.staging,
                                     sha256: SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined())
        return .init(kind: kind, original: original, format: format, duration: duration, thumb: thumb, preview: data)
    }
}

struct CloudNoteBlock: Identifiable, Sendable {
    let id = UUID()
    var text = ""
    var existing: CloudFavoriteAsset?
    fileprivate var upload: CloudNoteUpload?
    var hasAttachment: Bool { existing != nil || upload != nil }
    var bytes: UInt64 { upload?.original.staging.expectedBytes ?? 0 }
}

struct CloudNoteSubmission: Identifiable {
    let id = UUID()
    let target: CloudNoteTarget
    let blocks: [CloudNoteBlock]
    let conflict: String?
    var version: CloudFavoriteVersion? { conflict == nil ? target.version : nil }
    var hasMedia: Bool { blocks.contains { $0.hasAttachment } }
    var valid: Bool {
        let count = blocks.filter(\.hasAttachment).count
        guard !blocks.isEmpty, blocks.count <= 61, count <= 30,
              blocks.reduce(UInt64(0), { $0 + $1.bytes }) <= 512 << 20,
              blocks.reduce(0, { $0 + $1.text.unicodeScalars.count }) <= 100_000,
              blocks.allSatisfy({ !$0.text.contains("\0") && $0.text.split(whereSeparator: \.isNewline)
                .allSatisfy { $0.unicodeScalars.count <= 10_000 } }) else { return false }
        return count > 0 || blocks.contains { !$0.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    }

    func prepare(operation: UUID) throws -> (Data, [FileHandle]) {
        var sources: [FileHandle] = []
        var plan: [String: Any]
        if let conflict {
            let day = Calendar(identifier: .gregorian).dateComponents([.year, .month, .day], from: Date())
            guard let year = day.year, let month = day.month, let date = day.day,
                  target.version != nil else { throw NativeIssue.unavailable }
            plan = ["kind": "copy", "conflict": conflict, "year": year, "month": month, "day": date]
        } else {
            let parts: [[String: Any]] = try blocks.compactMap { block in
                if let asset = block.existing {
                    guard let anchor = asset.anchor, version != nil else { throw NativeIssue.unavailable }
                    return ["kind": "keep", "anchor": anchor]
                }
                if let upload = block.upload { return try upload.payload(sources: &sources) }
                return block.text.isEmpty ? nil : ["kind": "text", "text": block.text]
            }
            plan = ["kind": version == nil ? "create" : "edit", "blocks": parts]
            if let version { plan["version"] = version.wire }
        }
        let data = try JSONSerialization.data(withJSONObject: [
            "account": target.account, "generation": target.generation,
            "operation": CloudFavoriteCommand.operationToken(operation), "plan": plan,
        ])
        guard data.count <= 1 << 20 else { throw NativeIssue.unavailable }
        return (data, sources)
    }
}

struct CloudNoteCommit {
    let outcome: CloudFavoriteOutcome
    var conflict: String?
}

extension NativeWorkspace {
    func submitFavoriteNote(_ draft: CloudNoteSubmission, in store: DemoStore) async throws -> CloudNoteCommit {
        guard !Task.isCancelled, draft.valid, draft.target.current(self, in: store), !cloudFavoritesWriting,
              let owner = link else { return .init(outcome: .notSubmitted) }
        let cache = CloudFavoritesCache(account: draft.target.account)
        let operation = UUID()
        let (request, sources) = try draft.prepare(operation: operation)
        defer { for handle in sources { try? handle.close() } }
        cloudFavoritesWriting = true
        defer { cloudFavoritesWriting = false }
        let review = try cache.beginNote(.init(draftID: draft.target.id, revision: draft.id), editing: draft.version,
                                         media: draft.hasMedia, operation: operation)
        defer { withExtendedLifetime(draft) {} }
        let receipt = await confirmFavoriteUpload(request, sources: sources, target: draft.target,
                                                 store: store, owner: owner, review: review, cache: cache)
        let token = receipt.noteConflict && draft.version != nil ? CloudFavoriteCommand.operationToken(operation) : nil
        return .init(outcome: receipt.outcome, conflict: token)
    }

    private func confirmFavoriteUpload(_ request: Data, sources: [FileHandle], target: CloudNoteTarget,
                                       store: DemoStore, owner: NativeLink, review: CloudFavoritesCache.Review,
                                       cache: CloudFavoritesCache) async -> CloudFavoriteReceipt {
        let uncertain = CloudFavoriteReceipt(outcome: .needsReview, id: nil)
        do {
            let reply = try await owner.uploadFavorite(request, sources: sources)
            guard target.current(self, in: store), acceptsRead(reply, owner: owner, request: target.lease),
                  reply.kind == "cloud_favorite_write", reply.account == target.account,
                  let receipt = reply.cloudFavoriteWrite, receipt.tagResults == nil, receipt.deleteResults == nil else {
                return uncertain
            }
            if receipt.outcome == .needsReview {
                if let id = receipt.id, review.note != nil || review.chatVisualSourceID != nil {
                    try cache.retainAcknowledgedSaveID(review, id: id)
                }
                return uncertain
            }
            try cache.finish(review, receipt: receipt)
            return receipt
        } catch { return uncertain }
    }

    func saveChatFavorite(_ selection: ChatCloudFavoriteCopy, in store: DemoStore) async throws -> CloudFavoriteReceipt {
        let target = CloudNoteTarget(workspace: self)
        let unsent = CloudFavoriteReceipt(outcome: .notSubmitted, id: nil)
        func current() -> Bool {
            !Task.isCancelled && target.current(self, in: store) && isCurrentCloudFavoriteCopy(selection, in: store)
        }
        guard current(), !cloudFavoritesWriting, let owner = link,
              let serverID = UInt64(selection.serviceKey.serverOrLocalID), serverID > 0 else { return unsent }
        let cache = CloudFavoritesCache(account: target.account)
        try cache.ensureChatEligible(serverID)
        cloudFavoritesWriting = true
        defer { cloudFavoritesWriting = false }
        var handles = [FileHandle]()
        var upload: CloudNoteUpload?
        defer { for handle in handles { try? handle.close() }; withExtendedLifetime(upload) {} }
        var input: [String: Any] = ["peer": selection.key.threadID, "server_id": serverID, "outgoing": selection.outgoing]
        if let sender = selection.sender { input["sender"] = sender }
        let location: Bool
        do {
            switch selection.content {
            case .text, .link: return unsent
            case .location(let place):
                location = true
                input["content"] = ["kind": "location", "latitude": place.latitude, "longitude": place.longitude,
                                    "scale": place.scale ?? 15, "name": place.name ?? "", "address": place.address ?? "",
                                    "poi": place.poiId ?? ""] as [String: Any]
            case .image(let source):
                location = false
                guard let packet = source.protectedPacket, let offer = originalPictureOffer(selection.key) else { return unsent }
                let stage = try AttachmentStaging(name: StagedOriginalPicture.stagingName, boundary: offer.boundary, readable: true)
                let photo = try await downloadOriginalPicture(selection.key, into: stage, permits: current)
                guard current(), photo.ready, photo.format != .wxgf else { return unsent }
                upload = try await CloudNoteUpload.stage(photo.url, kind: .image, remaining: StagedOriginalPicture.maxBytes)
                guard let upload, current(), photo.ready else { return unsent }
                input["content"] = ["kind": "visual", "packet": packet.base64EncodedString(), "original": true,
                                    "upload": try upload.payload(sources: &handles)] as [String: Any]
            case .video(let source, let copy):
                location = false
                guard let packet = source.protectedPacket else { return unsent }
                let stage = try copy.makeStaging()
                let receipt = try await downloadVideo(selection.key, copy: copy.kind, into: stage, permits: current)
                let movie = try StagedVideo(staging: stage, kind: copy.kind, receipt: receipt)
                guard current(), movie.ready else { return unsent }
                upload = try await CloudNoteUpload.stage(movie.url, kind: .video, remaining: 200 << 20)
                guard let upload, current(), movie.ready, upload.original.sha256 == receipt.file.sha256 else { return unsent }
                input["content"] = ["kind": "visual", "packet": packet.base64EncodedString(), "original": copy.kind == .original,
                                    "upload": try upload.payload(sources: &handles)] as [String: Any]
            }
        } catch { return unsent }
        guard current() else { return unsent }
        let operation = UUID()
        let request = try JSONSerialization.data(withJSONObject: [
            "account": target.account, "generation": target.generation,
            "operation": CloudFavoriteCommand.operationToken(operation), "plan": ["kind": "chat", "selection": input] as [String: Any],
        ])
        guard request.count <= 1 << 20 else { return unsent }
        let review = try cache.beginChatFavorite(serverID, location: location, operation: operation)
        return await confirmFavoriteUpload(request, sources: handles, target: target, store: store,
                                           owner: owner, review: review, cache: cache)
    }
}

struct CloudNoteEditor: View {
    let workspace: NativeWorkspace
    let inbox: DemoStore
    let target: CloudNoteTarget
    let submit: (CloudNoteSubmission) async throws -> CloudNoteCommit
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    @State private var blocks: [CloudNoteBlock]
    @State private var kind: CloudNoteUpload.Kind = .file
    @State private var importer = false
    @State private var picked: [PhotosPickerItem] = []
    @State private var preparing = false
    @State private var exporting = false
    @State private var review: CloudNoteSubmission?
    @State private var message: LocalizedStringKey?
    @State private var conflict: String?
    @State private var locked = false
    @State private var discard = false
    @State private var saved = false

    init(workspace: NativeWorkspace, inbox: DemoStore, target: CloudNoteTarget,
         submit: @escaping (CloudNoteSubmission) async throws -> CloudNoteCommit) {
        self.workspace = workspace
        self.inbox = inbox
        self.target = target
        self.submit = submit
        _blocks = State(initialValue: target.initial)
    }

    private var current: Bool { scene == .active && target.current(workspace, in: inbox) }
    private var busy: Bool { exporting || preparing }
    private var draft: CloudNoteSubmission { .init(target: target, blocks: blocks, conflict: conflict) }
    private var count: Int { blocks.filter(\.hasAttachment).count }
    private var changed: Bool {
        blocks.map(\.id) != target.initial.map(\.id) ||
            blocks.map(\.text) != target.initial.map(\.text)
    }

    var body: some View {
        NavigationStack {
            Group {
                if current { form } else { ContentUnavailableView("笔记暂不可用", systemImage: "lock") }
            }
            .navigationTitle(target.version == nil ? "新建收藏笔记" : "编辑收藏笔记")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(locked ? "关闭" : "取消") {
                        if changed && !locked { discard = true } else { dismiss() }
                    }.disabled(busy)
                }
                ToolbarItemGroup(placement: .confirmationAction) {
                    if conflict == nil && !locked { EditButton().disabled(busy || blocks.isEmpty) }
                    Button(conflict == nil ? "预览" : "另存副本") { review = draft }
                        .disabled(!current || locked || busy || !draft.valid || !changed)
                }
            }
        }
        .interactiveDismissDisabled(busy || (changed && !locked))
        .confirmationDialog("放弃尚未保存的笔记更改？", isPresented: $discard, titleVisibility: .visible) {
            Button("放弃更改", role: .destructive) { dismiss() }
            Button("继续编辑", role: .cancel) {}
        }
        .fileImporter(isPresented: $importer, allowedContentTypes: kind.types, allowsMultipleSelection: true) { result in
            guard case .success(let urls) = result else { return }
            let type = kind
            importItems(urls) { url, available in try await CloudNoteUpload.stage(url, kind: type, remaining: available) }
        }
        .onChange(of: picked) { _, items in
            guard !items.isEmpty else { return }
            picked = []
            importItems(items) { item, available in try await CloudNoteUpload.stage(item, remaining: available) }
        }
        .sheet(item: $review, onDismiss: { if saved { dismiss() } }) { selected in
            NavigationStack {
                if current {
                    List {
                        Section {
                            Text("账号：\(workspace.accountDisplayName)")
                            ForEach(selected.blocks) { block in
                                if block.hasAttachment { attachment(block) }
                                else if !block.text.isEmpty { Text(verbatim: block.text) }
                            }
                        } footer: {
                            Text(selected.conflict != nil ? "只创建冲突副本，不覆盖云端笔记。" :
                                 selected.version == nil ? "所列文字和附件将保存至此账号的微信收藏。" :
                                 "将更新当前笔记，未列出的原附件会从这篇笔记移除。")
                        }
                        if exporting { ProgressView("正在提交并回读…") }
                        else {
                            Button(selected.conflict == nil ? "确认保存到微信收藏" : "确认另存为冲突副本") {
                                perform(selected)
                            }.disabled(!current)
                        }
                    }
                    .navigationTitle("确认笔记")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar { ToolbarItem(placement: .cancellationAction) {
                        Button("返回") { review = nil }.disabled(exporting)
                    } }
                    .interactiveDismissDisabled(exporting)
                }
            }
        }
    }

    private var form: some View {
        List {
            if let message {
                Section { Label(message, systemImage: locked ? "lock" : "exclamationmark.circle").font(.callout) }
            }
            Section {
                ForEach($blocks) { $block in
                    if block.hasAttachment { attachment(block) }
                    else {
                        TextField("写下文字…", text: $block.text, axis: .vertical)
                            .lineLimit(3...15).textFieldStyle(.plain)
                    }
                }
                .onDelete { blocks.remove(atOffsets: $0) }
                .onMove { blocks.move(fromOffsets: $0, toOffset: $1) }
            } header: { Text("正文 · \(count)/30 个附件") } footer: {
                let characters = blocks.reduce(0) { $0 + $1.text.unicodeScalars.count }
                Text("\(characters) / 100000 字").monospacedDigit()
                    .foregroundStyle(characters > 100_000 ? Color.red : Color.secondary)
                if changed && !draft.valid {
                    Text("请保留文字或附件；每行最多一万字，图片与文件共最多 30 项。").foregroundStyle(.orange)
                } else if !changed, target.version != nil {
                    Text("内容尚未更改。")
                }
            }
            .disabled(busy || locked || conflict != nil)
            if !locked && conflict == nil {
                Section {
                    Button { blocks.append(.init()) } label: { Label("添加文字段落", systemImage: "text.alignleft") }
                        .disabled(blocks.count >= 61)
                    PhotosPicker(selection: $picked, maxSelectionCount: max(1, 30 - count),
                                 selectionBehavior: .ordered, matching: .any(of: [.images, .videos])) {
                        Label("从相册添加照片或视频", systemImage: "photo.on.rectangle")
                    }.disabled(count >= 30 || blocks.count >= 61)
                    Menu {
                        Button("图片") { choose(.image) }
                        Button("视频") { choose(.video) }
                        Button("文件") { choose(.file) }
                    } label: { Label("从文件添加附件", systemImage: "paperclip") }
                        .disabled(count >= 30)
                    if preparing { ProgressView("准备附件…") }
                } footer: {
                    Text("点“编辑”可排序或移除内容。相册素材使用适配副本；保留原件请从文件选择。单个附件最多 200 MB，新增附件共最多 512 MB。")
                }.disabled(busy)
            }
        }
    }

    private func importItems<Item: Sendable>(_ items: [Item],
        stage: @escaping @Sendable (Item, UInt64) async throws -> CloudNoteUpload) {
        guard !items.isEmpty, !busy, !locked, conflict == nil else { return }
        guard count + items.count <= 30, blocks.count + items.count <= 61 else {
            message = "每篇笔记最多 30 个附件、61 个内容块。"; return
        }
        preparing = true
        Task { @MainActor in
            defer { preparing = false }
            do {
                var available = (UInt64(512) << 20) - blocks.reduce(UInt64(0)) { $0 + $1.bytes }
                var additions = [CloudNoteBlock]()
                for item in items {
                    let upload = try await stage(item, available)
                    guard current, !locked, conflict == nil else { return }
                    available -= upload.original.staging.expectedBytes
                    additions.append(CloudNoteBlock(upload: upload))
                }
                blocks.append(contentsOf: additions)
                message = nil
            } catch { message = "未添加附件。请检查文件格式、大小和读取权限。" }
        }
    }

    private func choose(_ value: CloudNoteUpload.Kind) { kind = value; importer = true }

    private func attachment(_ block: CloudNoteBlock) -> some View {
        HStack {
            if let jpeg = block.upload?.preview, let image = UIImage(data: jpeg) {
                Image(uiImage: image).resizable().scaledToFill().frame(width: 56, height: 56).clipped()
                    .clipShape(RoundedRectangle(cornerRadius: 8))
            } else { Image(systemName: "paperclip") }
            VStack(alignment: .leading, spacing: 4) {
                if let upload = block.upload {
                    Text(verbatim: upload.original.staging.name).lineLimit(2)
                    Text(ByteCountFormatter.string(fromByteCount: Int64(block.bytes), countStyle: .file))
                        .font(.caption).foregroundStyle(.secondary)
                } else if let existing = block.existing {
                    Text(verbatim: existing.title.isEmpty ? AppLanguage.text("原附件 \(existing.index + 1)") : existing.title)
                    Text("保留云端原件").font(.caption).foregroundStyle(.secondary)
                }
            }
        }
    }

    private func perform(_ selected: CloudNoteSubmission) {
        guard current, !busy, !locked, selected.id == review?.id else { return }
        exporting = true
        Task { @MainActor in
            defer { exporting = false; review = nil }
            let result: CloudNoteCommit
            do { result = try await submit(selected) }
            catch { message = "未提交，请检查附件或重新读取笔记。"; return }
            if let token = result.conflict {
                conflict = token
                message = "云端已修改。原笔记未被覆盖，可在 10 分钟内另存此版本。"
                return
            }
            switch result.outcome {
            case .accepted:
                locked = true
                saved = true
            case .needsReview:
                locked = true
                message = "结果待核对，请回到收藏列表确认。不要重复提交。"
            case .rejected: message = "微信拒绝了本次保存。"
            case .notSubmitted:
                message = conflict == nil ? "未提交，请检查文件并刷新笔记后再试。" : "冲突副本已失效，请重新读取笔记。"
            }
        }
    }
}
