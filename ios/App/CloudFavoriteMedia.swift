import SwiftUI
import AVKit
import ImageIO

private enum FavoriteAssetIssue: Error {
    case expired, temporary, unreadable

    var message: LocalizedStringKey {
        switch self {
        case .expired: "微信已无法提供此资源，可能已过期、被移除或无权读取。请重新同步收藏。"
        case .temporary: "微信暂时无法提供此资源，请稍后重试。"
        case .unreadable: "无法安全读取内容，请刷新收藏详情后重试。"
        }
    }
}

extension NativeWorkspace {
    var canPreviewFavoriteThumbnail: Bool {
        !pausesAutomaticMediaForCall && !syncing && mediaPolicy.visiblePreviewsEnabled &&
            mediaPolicy.visiblePolicy.allows(mediaNetwork, foreground: appInForeground)
    }

    func downloadFavorite(_ asset: CloudFavoriteAsset, version: CloudFavoriteVersion, thumbnail: Bool,
                          in store: DemoStore) async throws -> VerifiedStagedCopy {
        guard !Task.isCancelled, displayedFavoritesInbox === store, phase == .connected, let owner = link,
              receptionGeneration != 0, asset.valid, version.valid,
              thumbnail ? asset.thumbnail : asset.downloadable else { throw NativeIssue.unavailable }
        let request = lease, generation = receptionGeneration, expected = account
        let limit: UInt64 = thumbnail ? 4 << 20 : asset.limit
        let size = thumbnail ? nil : asset.size
        let name: String
        switch asset.kind {
        case .body: name = "笔记正文.txt"
        case .channels: name = thumbnail ? "视频号封面.jpg" : "视频号视频.mp4"
        case .cover: name = "视频号封面.jpg"
        case .video: name = thumbnail ? "预览.jpg" : "收藏视频.mp4"
        case .image:
            let ext = ["png", "gif", "webp", "heic", "jpg", "jpeg"].contains(asset.format ?? "") ? asset.format : nil
            name = thumbnail ? "预览.jpg" : "收藏图片." + (ext ?? "jpg")
        case .file:
            name = AttachedFile.validName(asset.title) ? asset.title : "收藏文件.bin"
        }
        let staging = try AttachmentStaging(name: name, boundary: size.map { .exact($0) } ?? .atMost(limit), readable: true)
        let reply = try await owner.streamFile(["account": expected, "generation": generation,
            "selection": version.selection(asset.index, thumbnail: thumbnail)], into: staging, kind: .favorite)
        guard acceptsRead(reply, owner: owner, request: request), !Task.isCancelled,
              displayedFavoritesInbox === store, account == expected, receptionGeneration == generation,
              reply.account == nil || reply.account == expected else { throw NativeIssue.unavailable }
        if reply.kind == "error" {
            if reply.error == "favorite_expired" { throw FavoriteAssetIssue.expired }
            if reply.error == "favorite_temporary" { throw FavoriteAssetIssue.temporary }
        }
        guard reply.kind == "verifiedFile", reply.error == nil, reply.account == expected, let receipt = reply.verifiedFile,
              receipt.isValid, receipt.byteCount <= limit, size.map({ $0 == receipt.byteCount }) ?? true,
              staging.ready(at: staging.url, confirmedBytes: receipt.byteCount) else { throw NativeIssue.invalidReply }
        return VerifiedStagedCopy(staging: staging, url: staging.url, bytes: receipt.byteCount)
    }
}

enum FavoriteImage {
    static func frame(at url: URL, edge: Int) -> CGImage? {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, [kCGImageSourceShouldCache: false] as CFDictionary),
              CGImageSourceGetCount(source) > 0, let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = info[kCGImagePropertyPixelWidth] as? Int, let height = info[kCGImagePropertyPixelHeight] as? Int,
              (1...PickedPhoto.stillEdge).contains(width), (1...PickedPhoto.stillEdge).contains(height), width * height <= 50_000_000
        else { return nil }
        return CGImageSourceCreateThumbnailAtIndex(source, 0, [
            kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: edge, kCGImageSourceShouldCacheImmediately: true,
        ] as CFDictionary)
    }
}

@MainActor
final class FavoriteThumbnailCache {
    private let images = NSCache<NSString, UIImage>()
    init() { images.countLimit = 48; images.totalCostLimit = 5 << 20 }
    subscript(_ key: String) -> UIImage? {
        get { images.object(forKey: key as NSString) }
        set {
            guard let image = newValue else { images.removeObject(forKey: key as NSString); return }
            images.setObject(image, forKey: key as NSString, cost: Int(image.size.width * image.size.height * 4))
        }
    }
}

struct FavoriteRowThumbnail: View {
    let workspace: NativeWorkspace
    let inbox: DemoStore
    let cache: FavoriteThumbnailCache
    let item: CloudFavorite
    let version: CloudFavoriteVersion
    let index: Int
    let idle: Bool
    @State private var rendered: (key: String, image: UIImage)?
    private var key: String { "\(workspace.lease)-\(item.id)-\(item.sequence)-\(index)-\(version.revision)" }
    private var permitted: Bool {
        idle && workspace.displayedFavoritesInbox === inbox && workspace.phase == .connected &&
            workspace.canPreviewFavoriteThumbnail
    }
    var body: some View {
        Group {
            if let rendered, rendered.key == key, workspace.displayedFavoritesInbox === inbox {
                Image(uiImage: rendered.image).resizable().scaledToFill()
            } else { Image(systemName: item.kind?.symbol ?? "bookmark") }
        }
        .frame(width: 44, height: 44).clipped().clipShape(RoundedRectangle(cornerRadius: 8))
        .task(id: key + String(permitted)) {
            let expected = key
            guard workspace.displayedFavoritesInbox === inbox else { rendered = nil; return }
            if let image = cache[expected] { rendered = (expected, image); return }
            guard permitted else { return }
            do {
                // Do not create a network request for a row scrolled past.
                try await Task.sleep(for: .milliseconds(350))
                guard permitted, expected == key else { return }
                let ref = CloudFavoriteAsset(index: index, kind: .cover, title: "", format: nil,
                                             thumbnail: true, size: nil, anchor: nil)
                let copy = try await workspace.downloadFavorite(ref, version: version, thumbnail: true, in: inbox)
                let frame = await Task.detached(priority: .utility) {
                    FavoriteImage.frame(at: copy.url, edge: 144)
                }.value
                guard let frame, !Task.isCancelled, expected == key, permitted else { return }
                let image = UIImage(cgImage: frame)
                cache[expected] = image
                rendered = (expected, image)
            } catch { /* A missing preview must not hide the row. */ }
        }
    }
}

struct CloudFavoriteMediaSection: View {
    let workspace: NativeWorkspace
    let inbox: DemoStore
    let version: CloudFavoriteVersion
    let rich: CloudFavoriteRich
    let canEdit: Bool
    let edit: (CloudNoteDocument) -> Void
    var didRead: ((CloudNoteDocument) -> Void)? = nil
    @Environment(\.scenePhase) private var scene
    @State private var note: CloudNoteDocument?
    @State private var failure: FavoriteAssetIssue?
    @State private var attempt = 0
    private var active: Bool {
        scene == .active && workspace.displayedFavoritesInbox === inbox && workspace.phase == .connected
    }

    var body: some View {
        if let body = rich.body {
            Section("笔记正文") {
                if let note {
                    ForEach(Array(note.blocks.enumerated()), id: \.offset) { _, block in
                        switch block {
                        case .text(let value): Text(verbatim: value).textSelection(.enabled)
                        case .heading(let value): Text(verbatim: value).font(.title3.bold()).textSelection(.enabled)
                        case .bullet(let value): Text(verbatim: "• " + value).textSelection(.enabled)
                        case .unknownAttachment: Text("［未识别的附件］").foregroundStyle(.secondary)
                        case .missingAttachment: Text("［附件不可用］").foregroundStyle(.secondary)
                        case .media(let index):
                            if let asset = rich.media.first(where: { $0.index == index }) { row(asset) }
                        }
                    }
                    if rich.editableNote == true && note.editable {
                        Button { edit(note) } label: { Label("编辑笔记", systemImage: "square.and.pencil") }
                            .disabled(!active || !canEdit)
                    } else {
                        Label("此格式仅支持阅读，已保留原笔记。", systemImage: "lock").font(.footnote).foregroundStyle(.secondary)
                    }
                } else if let failure {
                    Label(failure.message, systemImage: "exclamationmark.circle").foregroundStyle(.secondary)
                    if body.downloadable && failure != .expired {
                        Button("重新读取") { self.failure = nil; attempt += 1 }.disabled(!active)
                    }
                } else { ProgressView("读取正文…") }
            }
            .task(id: "\(active)-\(attempt)") { await load(body) }
        }
        let more = rich.media.filter { note?.blocks.contains(.media($0.index)) != true }
        if !more.isEmpty {
            Section(rich.body == nil ? "媒体与文件" : "附件") {
                ForEach(more) { asset in row(asset) }
            }
        }
    }

    private func row(_ asset: CloudFavoriteAsset) -> some View {
        FavoriteAssetView(workspace: workspace, inbox: inbox, version: version, asset: asset)
    }

    private func load(_ asset: CloudFavoriteAsset) async {
        guard active, note == nil, failure == nil else { return }
        do {
            let copy = try await workspace.downloadFavorite(asset, version: version, thumbnail: false, in: inbox)
            let media = rich.media
            let result = try await Task.detached(priority: .userInitiated) {
                guard copy.ready else { throw NativeIssue.unavailable }
                return CloudNoteDocument.read(try Data(contentsOf: copy.url), type: asset.format, media: media)
            }.value
            guard !Task.isCancelled, active else { return }
            note = result
            if let result { didRead?(result) } else { failure = .unreadable }
        } catch {
            if !Task.isCancelled, active { failure = error as? FavoriteAssetIssue ?? .unreadable }
        }
    }
}

private struct FavoriteAssetView: View {
    let workspace: NativeWorkspace
    let inbox: DemoStore
    let version: CloudFavoriteVersion
    let asset: CloudFavoriteAsset
    @Environment(\.scenePhase) private var scene
    @State private var copy: VerifiedStagedCopy?
    @State private var image: CGImage?
    @State private var request: Bool?
    @State private var failure: FavoriteAssetIssue?
    @State private var exporting: VerifiedStagedCopy?
    @State private var showing = false
    @State private var movie: AVPlayer?
    private var active: Bool {
        scene == .active && workspace.displayedFavoritesInbox === inbox && workspace.phase == .connected
    }
    private var label: String {
        if !asset.title.isEmpty { return asset.title }
        switch asset.kind {
        case .image: return AppLanguage.text("收藏图片")
        case .video: return AppLanguage.text("收藏视频")
        case .channels, .cover: return AppLanguage.text("视频号")
        default: return AppLanguage.text("收藏文件")
        }
    }
    private var video: Bool { asset.kind == .video || asset.kind == .channels }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Label { Text(verbatim: label).lineLimit(2) } icon: {
                    Image(systemName: video ? "film" : (asset.kind == .image ? "photo" : "doc"))
                }
                Spacer()
                if let size = asset.size, size <= UInt64(Int64.max) {
                    Text(ByteCountFormatter.string(fromByteCount: Int64(size), countStyle: .file))
                        .font(.caption).foregroundStyle(.secondary)
                }
            }
            if let image {
                Image(decorative: image, scale: 1).resizable().scaledToFit()
                    .frame(maxWidth: .infinity, maxHeight: 320).clipShape(RoundedRectangle(cornerRadius: 12))
                    .onTapGesture { if active && asset.kind == .image { showing = true } }
            }
            if let failure {
                Label(failure.message, systemImage: "exclamationmark.circle")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if let copy, copy.ready {
                if let movie { VideoPlayer(player: movie).frame(height: 240) }
                Button { if active { exporting = copy } } label: { Label("存储到文件", systemImage: "square.and.arrow.down") }
            } else if request != nil {
                HStack { ProgressView("正在读取…"); Spacer(); Button("取消", role: .cancel) { request = nil } }
            } else if failure == .expired {
                EmptyView()
            } else if video {
                VideoStreamPreview(workspace: workspace, source: .favorite(workspace.account, version, asset.index),
                                   permits: { active }, download: asset.downloadable ? { request = false } : nil)
            } else if asset.downloadable {
                Button { request = false } label: {
                    Label(asset.kind == .image ? "查看原图" : "下载文件", systemImage: "arrow.down.circle")
                }.disabled(!active)
            } else if asset.kind == .cover {
                if asset.thumbnail && image == nil {
                    Button("查看封面") { request = true }.disabled(!active)
                } else { Text("此视频号卡片没有可播放的视频。").font(.footnote).foregroundStyle(.secondary) }
            } else { Text("文件大小超出可下载范围").foregroundStyle(.secondary) }
        }
        .buttonStyle(.borderless)
        .onAppear { if asset.thumbnail && asset.index < 5 && image == nil && copy == nil && workspace.canPreviewFavoriteThumbnail { request = true } }
        .task(id: request) { if let thumbnail = request { await download(thumbnail) } }
        .onDisappear { movie?.pause(); request = nil }
        .onChange(of: active) { _, allowed in
            if !allowed { request = nil; movie?.pause(); movie = nil; copy = nil; image = nil; exporting = nil; showing = false }
        }
        .sheet(item: $exporting) { file in
            if active, file.ready { VerifiedAttachmentExporter(file: file.staging, exportURL: file.url) { _ in exporting = nil } }
        }
        .fullScreenCover(isPresented: $showing) {
            if active, let image {
                ZStack(alignment: .topTrailing) {
                    Color.black.ignoresSafeArea()
                    Image(decorative: image, scale: 1).resizable().scaledToFit().frame(maxWidth: .infinity, maxHeight: .infinity)
                    Button("关闭") { showing = false }.buttonStyle(.borderedProminent).padding()
                }
            }
        }
    }

    private func download(_ thumbnail: Bool) async {
        guard active else { request = nil; return }
        if !thumbnail { failure = nil }
        defer { if !Task.isCancelled, request == thumbnail { request = nil } }
        do {
            let result = try await workspace.downloadFavorite(asset, version: version, thumbnail: thumbnail, in: inbox)
            if thumbnail || asset.kind == .image {
                let frame = await Task.detached(priority: .userInitiated) {
                    FavoriteImage.frame(at: result.url, edge: thumbnail ? 720 : 3072)
                }.value
                guard active, !Task.isCancelled, request == thumbnail, let frame else { throw NativeIssue.unavailable }
                image = frame
            } else if video {
                let local = PrivateClip.localAsset(result.url)
                guard try await local.load(.isPlayable), active, !Task.isCancelled, request == thumbnail,
                      !workspace.pausesAutomaticMediaForCall else { throw NativeIssue.unavailable }
                movie = AVPlayer(playerItem: AVPlayerItem(asset: local))
            }
            if !thumbnail, active, !Task.isCancelled, request == thumbnail { copy = result }
        } catch {
            if !Task.isCancelled, !thumbnail, active { failure = error as? FavoriteAssetIssue ?? .unreadable }
        }
    }
}

struct MomentNotePicker: View {
    let workspace: NativeWorkspace
    let inbox: DemoStore
    let select: (MomentFavoriteNote) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var notes: [CloudFavorite]?
    @State private var failed = false
    @State private var search = ""

    var body: some View {
        NavigationStack {
            Group {
                if workspace.displayedFavoritesInbox !== inbox {
                    ContentUnavailableView("收藏暂不可用", systemImage: "lock")
                } else if failed {
                    ContentUnavailableView("无法读取本机收藏", systemImage: "exclamationmark.circle")
                } else if let notes {
                    if notes.isEmpty {
                        ContentUnavailableView("暂无笔记", systemImage: "note.text", description: Text("请先在「微信收藏」中同步笔记。"))
                    } else {
                        List(notes.filter { search.isEmpty || ($0.title + $0.displayPreview).localizedCaseInsensitiveContains(search) }) { row in
                            NavigationLink {
                                MomentNoteReview(workspace: workspace, inbox: inbox, row: row, select: select)
                            } label: {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(verbatim: row.title.isEmpty ? AppLanguage.text("收藏笔记") : row.title).lineLimit(1)
                                    if !row.displayPreview.isEmpty { Text(verbatim: row.displayPreview).lineLimit(2).foregroundStyle(.secondary) }
                                    Text(Date(timeIntervalSince1970: Double(row.updated)), style: .date).font(.caption)
                                }
                            }
                        }.searchable(text: $search, prompt: "搜索已同步笔记")
                    }
                } else { ProgressView() }
            }
            .navigationTitle("选择收藏笔记")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } } }
            .task {
                guard workspace.displayedFavoritesInbox === inbox else { return }
                do { notes = try CloudFavoritesCache(account: workspace.account).load().favorites.filter { $0.kind == .note } }
                catch { failed = true }
            }
        }
    }
}

private struct MomentNoteReview: View {
    let workspace: NativeWorkspace
    let inbox: DemoStore
    let row: CloudFavorite
    let select: (MomentFavoriteNote) -> Void
    @State private var record: CloudFavoriteRecord?
    @State private var failed = false
    @State private var completePreview: Bool?
    @Environment(\.scenePhase) private var scene
    private var active: Bool {
        scene == .active && workspace.displayedFavoritesInbox === inbox && workspace.phase == .connected
    }
    var body: some View {
        List {
            if active, let record, let version = record.version, let title = record.rich.noteTitle {
                Text(verbatim: title).font(.headline)
                CloudFavoriteMediaSection(workspace: workspace, inbox: inbox, version: version, rich: record.rich,
                                          canEdit: false, edit: { _ in }, didRead: { document in
                    guard self.record?.version == version else { return }
                    completePreview = document.editable
                }).id(version)
                Section {
                    Button("添加到朋友圈草稿") {
                        guard active, completePreview == true, self.record?.version == version else { return }
                        select(.init(account: workspace.account, lease: workspace.lease,
                                     generation: workspace.receptionGeneration, version: version, title: title,
                                     attachments: record.rich.media.count))
                    }.disabled(completePreview != true)
                } footer: {
                    if completePreview == false {
                        Text("无法完整预览这篇笔记的原文或附件，已停用分享。")
                    } else {
                        Text("分享将包含笔记原文及全部附件。请核对内容，添加到草稿后仍需选择可见范围并确认发表。")
                    }
                }
            } else if failed || !active {
                ContentUnavailableView("此笔记暂不可分享", systemImage: "note.text",
                    description: Text("仅支持当前账号创建且内容完整的笔记。请在微信收藏同步后重试。"))
            } else { ProgressView("核对笔记版本…") }
        }
        .navigationTitle("核对分享内容").navigationBarTitleDisplayMode(.inline)
        .task(id: "\(active)-\(workspace.lease)-\(workspace.receptionGeneration)") {
            record = nil; completePreview = nil; failed = false
            guard active else { return }
            let result = try? await workspace.readCloudFavorite(row.id, in: inbox)
            guard !Task.isCancelled, active else { return }
            guard let result, result.rich.shareableNote == true, result.version != nil, result.rich.noteTitle != nil,
                  result.rich.media.count <= 30 else { failed = true; return }
            record = result
        }
    }
}
