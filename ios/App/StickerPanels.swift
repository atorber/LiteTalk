import CryptoKit
import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct StickerSelection: Identifiable {
    let key: MessageKey
    var id: MessageKey { key }
}

struct StickerCard: View {
    let note: String?

    var body: some View {
        HStack(spacing: 11) {
            Image(systemName: "face.smiling")
                .font(.title3.weight(.semibold)).foregroundStyle(.teal)
                .frame(width: 44, height: 44)
                .background(.teal.opacity(0.12), in: RoundedRectangle(cornerRadius: 11))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text("表情").font(.subheadline.weight(.semibold))
                if let note { Text(note).font(.caption).foregroundStyle(.secondary) }
            }
        }
        .frame(minHeight: 44)
        .accessibilityElement(children: .combine)
    }
}

struct AnimatedSticker: View {
    let frames: StickerFrames
    var animated = true
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var start = Date()

    var body: some View {
        if reduceMotion || !animated || frames.images.count < 2 {
            content(0)
        } else {
            TimelineView(.animation(minimumInterval: 1.0 / 24.0)) { context in
                content(frames.frameIndex(at: max(0, context.date.timeIntervalSince(start))))
            }
        }
    }

    private func content(_ index: Int) -> some View {
        Image(decorative: frames.images[index], scale: 1)
            .resizable().scaledToFit()
    }
}

/// A cached outgoing sticker may retain its frames after its lazy row
/// scrolls off screen. Render a still without scheduling animation ticks.
struct VisibleAnimatedSticker: View {
    let frames: StickerFrames
    @State private var visible = false

    var body: some View {
        AnimatedSticker(frames: frames, animated: visible)
            .mediaRowVisibility { visible = $0 }
            .onDisappear { visible = false }
    }
}

@Observable
@MainActor
final class TimelineRowVisibility {
    var isVisible = false
}

private struct TimelineRowVisibilityKey: EnvironmentKey {
    static let defaultValue: TimelineRowVisibility? = nil
}

extension EnvironmentValues {
    var timelineRowVisibility: TimelineRowVisibility? {
        get { self[TimelineRowVisibilityKey.self] }
        set { self[TimelineRowVisibilityKey.self] = newValue }
    }
}

private struct MediaRowVisibilityModifier: ViewModifier {
    @Environment(\.timelineRowVisibility) private var rowVisibility
    let changed: (Bool) -> Void

    @ViewBuilder func body(content: Content) -> some View {
        if let rowVisibility {
            content
                .onChange(of: rowVisibility.isVisible, initial: true) { _, visible in
                    changed(visible)
                }
                .onDisappear { changed(false) }
        } else if #available(iOS 18, macOS 15, *) {
            content
                .onScrollVisibilityChange(threshold: 0.1, changed)
                .onAppear { changed(true) }
                .onDisappear { changed(false) }
        } else {
            content
                .onGeometryChange(for: Bool.self) { proxy in
                    guard let viewport = proxy.bounds(of: .scrollView(axis: .vertical)) else { return false }
                    return AutomaticMediaItem.visibleEnough(proxy.frame(in: .scrollView(axis: .vertical)), in: viewport.size)
                } action: { changed($0) }
        }
    }
}

extension View {
    func mediaRowVisibility(_ changed: @escaping (Bool) -> Void) -> some View {
        modifier(MediaRowVisibilityModifier(changed: changed))
    }
}

@MainActor
final class InlineStickerFramesCache {
    static let shared = InlineStickerFramesCache()
    private final class Box: NSObject {
        let frames: StickerFrames
        init(_ frames: StickerFrames) { self.frames = frames }
    }
    private let cache: NSCache<NSString, Box> = {
        let c = NSCache<NSString, Box>()
        c.countLimit = 48
        c.totalCostLimit = 24 * 1024 * 1024
        return c
    }()
    private func cacheKey(key: MessageKey?, digest: String?, maxEdge: Int) -> NSString {
        if let digest, AttachedSticker.validDigest(digest) {
            return "md5|\(digest)|\(maxEdge)" as NSString
        }
        return "msg|\(key?.threadID ?? "")|\(key?.serverOrLocalID ?? "")|\(maxEdge)" as NSString
    }
    private func frameCost(_ frames: StickerFrames) -> Int {
        frames.images.reduce(0) { $0 + $1.width * $1.height * 4 }
    }
    func get(_ key: MessageKey, digest: String?, maxEdge: Int = 144) -> StickerFrames? {
        cache.object(forKey: cacheKey(key: key, digest: digest, maxEdge: maxEdge))?.frames
    }
    func put(_ frames: StickerFrames, key: MessageKey, digest: String?, maxEdge: Int = 144) {
        cache.setObject(Box(frames), forKey: cacheKey(key: key, digest: digest, maxEdge: maxEdge), cost: max(1, frameCost(frames)))
    }
    func get(digest: String, maxEdge: Int) -> StickerFrames? {
        guard AttachedSticker.validDigest(digest) else { return nil }
        return cache.object(forKey: cacheKey(key: nil, digest: digest, maxEdge: maxEdge))?.frames
    }
    func put(_ frames: StickerFrames, digest: String, maxEdge: Int) {
        guard AttachedSticker.validDigest(digest) else { return }
        cache.setObject(Box(frames), forKey: cacheKey(key: nil, digest: digest, maxEdge: maxEdge), cost: max(1, frameCost(frames)))
    }
    func clearAll() {
        cache.removeAllObjects()
    }
}

/// The existing visible-media queue owns network work. This view decodes
/// only a scoped cached original, keeps a still fallback, and releases its
/// small frame set as soon as the row leaves the screen.
@MainActor
struct InlineStickerBubble: View {
    let key: MessageKey
    let sticker: AttachedSticker
    let store: DemoStore
    let workspace: NativeWorkspace?
    var scrollState: TimelineScrollState? = nil
    @Environment(\.scenePhase) private var scene
    @State private var visible = true
    @State private var decoded: Decoded?

    private struct Demand: Equatable {
        let source: AttachedSticker
        let data: Data?
        let cacheRevision: UUID?
        let queueRevision: UUID?
        let workspaceReady: Bool
    }

    private struct Decoded {
        let demand: Demand
        let frames: StickerFrames
    }

    var body: some View {
        let validSticker = store.sticker(for: key, cachedOnly: true) == sticker
        let onScreen = visible && validSticker
        let workspaceReady = workspace.map { $0.phase == .connected && $0.appInForeground } ?? true
        let cachedFrames = onScreen ? InlineStickerFramesCache.shared.get(key, digest: sticker.digest) : nil
        let original = (onScreen && cachedFrames == nil) ? workspace?.cachedStickerAnimation(key, in: store, cachedOnly: true) : nil
        let demand: Demand? = (onScreen && scene == .active && workspaceReady && cachedFrames == nil && (original != nil || sticker.protectedPacket != nil))
            ? .init(source: sticker, data: original, cacheRevision: workspace?.verifiedStickerCacheRevision, queueRevision: workspace?.downloadQueueRevision, workspaceReady: workspaceReady) : nil
        let still = (onScreen && cachedFrames == nil) ? workspace?.cachedStickerThumbnail(key, in: store, cachedOnly: true) : nil
        Group {
            if let frames = cachedFrames ?? (decoded?.demand.source == sticker && onScreen ? decoded?.frames : nil) {
                AnimatedSticker(frames: frames, animated: onScreen && scene == .active && scrollState?.isScrolling != true)
            } else if let still {
                Image(decorative: still, scale: 1).resizable().scaledToFit()
            } else {
                Image(systemName: "face.smiling").font(.title2).foregroundStyle(.teal)
            }
        }
        .frame(width: 100, height: 100)
        .background(.teal.opacity(0.08), in: RoundedRectangle(cornerRadius: 12))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .accessibilityLabel(AppLanguage.text("表情"))
        .mediaRowVisibility { showing in
            visible = showing
            if !showing { decoded = nil }
        }
        .task(id: demand) {
            guard !Task.isCancelled else { return }
            if decoded?.demand.source != (demand?.source ?? sticker) || !validSticker {
                decoded = nil
            }
            guard let demand else { return }
            if decoded?.demand == demand { return }
            do {
                let bytes: Data
                if let cached = demand.data { bytes = cached }
                else if let workspace {
                    guard let cached = await workspace.restoreVerifiedStickerAnimation(key, in: store) else { return }
                    bytes = cached
                } else { bytes = try store.demoSticker(for: key) }
                let frames = try await StickerFrames.presentation(bytes, maxDisplayEdge: 144)
                guard !Task.isCancelled, visible, store.sticker(for: key) == demand.source else { return }
                InlineStickerFramesCache.shared.put(frames, key: key, digest: demand.source.digest)
                decoded = .init(demand: demand, frames: frames)
            } catch { /* Keep the thumbnail or the manual-open placeholder. */ }
        }
        .onDisappear { visible = false; decoded = nil }
    }
}

@MainActor
struct StickerComposePanel: View {
    let recipient: String
    var chatID: String = ""
    let simulated: Bool
    var workspace: NativeWorkspace? = nil
    var quotePreview: String? = nil
    let submit: (OutgoingSticker) -> Void
    @Environment(\.dismiss) private var dismiss

    private enum TrayTab: Hashable {
        case search
        case saved
        case pack(String)
        case localPack(String)
        case builtin
    }

    private struct Entry: Identifiable, Sendable {
        let title: String
        let sticker: OutgoingSticker
        var id: String { sticker.id }
    }

    private struct PreviewSelection: Identifiable {
        let id: String
        let pack: String?
    }

    @State private var tab: TrayTab = .builtin
    @State private var initializedTab = false
    @State private var catalog: [Entry] = []
    @State private var savedIDs: [String] = []
    @State private var savedLoaded = false
    @State private var savedLimit = 28
    @State private var addedPacks: [StickerPackRow] = []
    @State private var packEntries: [String: [StickerPackEntry]] = [:]
    @State private var cachedBundles: [String: StickerPackBundle] = [:]
    @State private var loadingTray = false
    @State private var sendingID: String?
    @State private var editMode = false
    @State private var mutating = false
    @State private var pendingRemoval: String?
    @State private var previewTarget: PreviewSelection?
    @State private var showImport = false
    @State private var showMaker = false
    @State private var showLibrary = false
    @State private var reading = false
    @State private var message: String?
    @State private var pending: Task<Void, Never>?
    @State private var searchQuery = ""
    @State private var searchItems: [EmojiItemSummaryPayload] = []
    @State private var searchLoading = false
    @State private var searchError: String?
    @State private var searchCursor: String?
    @State private var searchSessionId: String?
    @State private var searchHasMore = false
    @State private var loadingMoreSearch = false
    @State private var savingFavoriteID: String?
    @State private var preparedThumbs: [String: UIImage] = [:]

    private let quickSearchKeywords = ["开心", "谢谢", "哈哈", "点赞", "晚安", "加油", "委屈", "OK"]

    private var isConnected: Bool { workspace?.phase == .connected }
    private var localEmojiPacks: [LocalEmojiPackLibrary.LocalEmojiPack] {
        let remoteIDs = Set(addedPacks.map(\.id))
        return LocalEmojiPackLibrary.shared.packs(for: workspace?.account).filter { !remoteIDs.contains($0.productId) }
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                if isConnected || !localEmojiPacks.isEmpty {
                    collectionTabs
                    Divider()
                }
                ScrollView {
                    VStack(alignment: .leading, spacing: 14) {
                        if let quotePreview {
                            Label(quotePreview, systemImage: "quote.bubble")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                                .lineLimit(2)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 8)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .background(.secondary.opacity(0.1), in: RoundedRectangle(cornerRadius: 10))
                                .padding(.horizontal, 14)
                        }
                        if let message {
                            Text(verbatim: message)
                                .font(.footnote)
                                .foregroundStyle(.orange)
                                .padding(.horizontal, 14)
                                .padding(.top, 8)
                        }
                        if simulated {
                            Text("仅在本机演示，不会上传表情。")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                                .padding(.horizontal, 14)
                        }
                        trayBody
                    }
                    .padding(.vertical, 12)
                }
                Divider()
                bottomBar
            }
            .navigationTitle("表情")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
                if isConnected && tab != .search {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button {
                            tab = .search
                        } label: {
                            Image(systemName: "magnifyingglass")
                        }
                        .accessibilityLabel(AppLanguage.text("联想搜图"))
                        .disabled(mutating || sendingID != nil)
                    }
                }
                if tab == .saved, isConnected, !savedIDs.isEmpty {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button(editMode ? "完成" : "编辑") {
                            editMode.toggle()
                        }
                        .disabled(mutating || sendingID != nil)
                    }
                }
            }
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
        }
        .onAppear {
            if !initializedTab {
                initializedTab = true
                tab = isConnected ? .saved : .builtin
            }
        }
        .task {
            let shelf = Task.detached(priority: .userInitiated) {
                [AppLanguage.text("心意"), AppLanguage.text("好呀"), AppLanguage.text("闪亮")].enumerated().compactMap { index, title in
                    (try? OutgoingSticker.builtin(UInt8(index))).map { Entry(title: title, sticker: $0) }
                }
            }
            let entries = await shelf.value
            if !Task.isCancelled { catalog = entries }
        }
        .task(id: isConnected) {
            if isConnected {
                await refreshLibrary()
            } else {
                savedIDs = []
                addedPacks = []
                savedLoaded = false
                tab = .builtin
            }
        }
        .task(id: tab) {
            editMode = false
            if case .pack(let packID) = tab {
                await loadPackIfNeeded(packID)
            }
        }
        .onChange(of: workspace?.stickerLibraryUpdate) { _, _ in
            guard isConnected else { return }
            Task { await refreshLibrary() }
        }
        .sheet(isPresented: $showMaker) {
            StickerMakerPanel(recipient: recipient, workspace: workspace) { draft in
                showMaker = false
                submit(draft)
                dismiss()
            }
        }
        .sheet(isPresented: $showLibrary) {
            if let workspace {
                NavigationStack {
                    StickerLibraryPanel(workspace: workspace, initialTab: .catalog) { draft in
                        showLibrary = false
                        submit(draft)
                        dismiss()
                    }
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("关闭") { showLibrary = false }
                        }
                    }
                }
            }
        }
        .sheet(item: $previewTarget) { target in
            if let workspace {
                NavigationStack {
                    StickerLibraryAssetPanel(
                        workspace: workspace,
                        id: target.id,
                        pack: target.pack,
                        select: { draft in
                            previewTarget = nil
                            submit(draft)
                            dismiss()
                        },
                        canSelect: true,
                        restoreAdded: target.pack != nil
                    )
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("关闭") { previewTarget = nil }
                        }
                    }
                }
            }
        }
        .alert("从微信收藏中移除此表情？", isPresented: Binding(
            get: { pendingRemoval != nil },
            set: { if !$0 { pendingRemoval = nil } }
        )) {
            Button("移除", role: .destructive) {
                if let id = pendingRemoval { mutateSaved(.remove(id)) }
                pendingRemoval = nil
            }
            Button(AppLanguage.text("取消"), role: .cancel) { pendingRemoval = nil }
        }
        .fileImporter(isPresented: $showImport, allowedContentTypes: [.gif, .png, .jpeg]) { result in
            switch result {
            case .success(let url): importStickerFile(url)
            case .failure: message = AppLanguage.text("无法读取选中的图片或 GIF。")
            }
        }
        .onDisappear { pending?.cancel() }
    }

    private var collectionTabs: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                if isConnected {
                    tabChip(selected: tab == .search, title: AppLanguage.text("搜表情"), systemImage: "magnifyingglass", pack: nil) {
                        tab = .search
                    }
                    tabChip(selected: tab == .saved, title: "收藏", systemImage: "heart.fill", pack: nil) {
                        tab = .saved
                    }
                    if let workspace {
                        ForEach(addedPacks) { pack in
                            tabChip(selected: tab == .pack(pack.id), title: pack.displayTitle, systemImage: nil, pack: (workspace, pack)) {
                                tab = .pack(pack.id)
                            }
                        }
                    }
                }
                ForEach(localEmojiPacks) { localPack in
                    tabChip(selected: tab == .localPack(localPack.productId), title: localPack.packName, systemImage: "face.smiling.inverse", pack: nil) {
                        tab = .localPack(localPack.productId)
                    }
                }
                tabChip(selected: tab == .builtin, title: "默认", systemImage: "face.smiling", pack: nil) {
                    tab = .builtin
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
        }
    }

    @ViewBuilder
    private func tabChip(
        selected: Bool,
        title: String,
        systemImage: String?,
        pack: (NativeWorkspace, StickerPackRow)?,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if let (ws, row) = pack {
                    StickerPackIconView(workspace: ws, packID: row.id, hasIcon: row.hasIcon == true, size: 22)
                } else if let systemImage {
                    Image(systemName: systemImage).font(.caption.weight(.semibold))
                }
                Text(title).font(.caption.weight(.medium)).lineLimit(1)
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .background(selected ? Color.teal.opacity(0.18) : Color.secondary.opacity(0.10), in: Capsule())
            .foregroundStyle(selected ? Color.teal : Color.primary)
        }
        .buttonStyle(.plain)
    }

    @ViewBuilder
    private var trayBody: some View {
        switch tab {
        case .search:
            if let workspace {
                searchTray(workspace: workspace)
            } else {
                builtinGrid
            }
        case .saved:
            if let workspace {
                savedGrid(workspace: workspace)
            } else {
                builtinGrid
            }
        case .pack(let packID):
            if let workspace {
                packGrid(workspace: workspace, packID: packID)
            } else {
                builtinGrid
            }
        case .localPack(let packID):
            localPackGrid(packID: packID)
        case .builtin:
            builtinGrid
        }
    }

    @ViewBuilder
    private func searchTray(workspace: NativeWorkspace) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                HStack(spacing: 6) {
                    Image(systemName: "magnifyingglass")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    TextField(AppLanguage.text("输入关键词搜表情，如开心、谢谢"), text: $searchQuery)
                        .textInputAutocapitalization(.never)
                        .disableAutocorrection(true)
                        .submitLabel(.search)
                        .onSubmit {
                            Task { await runEmojiSearch(reset: true) }
                        }
                    if !searchQuery.isEmpty {
                        Button {
                            searchQuery = ""
                            searchItems = []
                            searchError = nil
                            searchCursor = nil
                            searchHasMore = false
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundStyle(.secondary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 8)
                .background(Color.secondary.opacity(0.10), in: RoundedRectangle(cornerRadius: 10))

                Button(AppLanguage.text("搜索")) {
                    Task { await runEmojiSearch(reset: true) }
                }
                .buttonStyle(.borderedProminent)
                .tint(.teal)
                .disabled(searchLoading || searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .padding(.horizontal, 14)

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    ForEach(quickSearchKeywords, id: \.self) { kw in
                        Button {
                            searchQuery = kw
                            Task { await runEmojiSearch(reset: true) }
                        } label: {
                            Text(AppLanguage.text(String.LocalizationValue(kw)))
                                .font(.caption)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .background(Color.secondary.opacity(0.10), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 14)
            }

            if searchLoading {
                ProgressView(AppLanguage.text("正在联想表情…"))
                    .frame(maxWidth: .infinity, minHeight: 140)
            } else if searchItems.isEmpty {
                ContentUnavailableView(
                    AppLanguage.text(searchError == nil ? "输入关键词联想搜图" : "暂未找到相关表情"),
                    systemImage: "magnifyingglass",
                    description: Text(searchError ?? AppLanguage.text("输入如「开心」「赞」「晚安」后点击搜索，点按表情即可直接发送。"))
                )
                .frame(maxWidth: .infinity, minHeight: 160)
            } else {
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: 4), spacing: 10) {
                    ForEach(searchItems) { item in
                        Button {
                            Task { await sendSearchedEmoji(item) }
                        } label: {
                            ZStack {
                                RoundedRectangle(cornerRadius: 10)
                                    .fill(Color.secondary.opacity(0.08))
                                searchEmojiThumb(item: item, workspace: workspace)
                                    .padding(4)
                                if sendingID == item.id || savingFavoriteID == item.id {
                                    RoundedRectangle(cornerRadius: 10)
                                        .fill(.ultraThinMaterial)
                                    ProgressView()
                                }
                            }
                            .frame(maxWidth: .infinity)
                            .aspectRatio(1, contentMode: .fit)
                        }
                        .buttonStyle(.plain)
                        .disabled(sendingID != nil || savingFavoriteID != nil)
                        .accessibilityLabel(item.meaning.isEmpty ? AppLanguage.text("联想表情") : item.meaning)
                        .contextMenu {
                            Button {
                                Task { await sendSearchedEmoji(item) }
                            } label: {
                                Label(AppLanguage.text("发送表情"), systemImage: "paperplane")
                            }
                            Button {
                                Task { await saveSearchedEmoji(item) }
                            } label: {
                                Label(AppLanguage.text("添加到收藏表情"), systemImage: "heart")
                            }
                        }
                        .task(id: item.id) {
                            await preloadThumbIfNeeded(item: item, workspace: workspace)
                        }
                    }
                }
                .padding(.horizontal, 14)

                if searchHasMore, searchCursor != nil {
                    HStack {
                        Spacer()
                        if loadingMoreSearch {
                            ProgressView()
                        } else {
                            Button(AppLanguage.text("加载更多")) {
                                Task { await runEmojiSearch(reset: false) }
                            }
                            .font(.subheadline)
                            .foregroundStyle(.teal)
                        }
                        Spacer()
                    }
                    .padding(.vertical, 6)
                }
            }
        }
    }

    @ViewBuilder
    private func searchEmojiThumb(item: EmojiItemSummaryPayload, workspace: NativeWorkspace) -> some View {
        if let local = preparedThumbs[item.id] {
            Image(uiImage: local)
                .resizable()
                .scaledToFit()
        } else if let urlStr = item.thumbUrl ?? item.url, let url = URL(string: urlStr) {
            AsyncImage(url: url) { phase in
                switch phase {
                case .success(let image):
                    image.resizable().scaledToFit()
                case .failure:
                    Image(systemName: "face.smiling")
                        .font(.title3)
                        .foregroundStyle(.secondary)
                default:
                    ProgressView()
                        .controlSize(.small)
                }
            }
        } else {
            ProgressView()
                .controlSize(.small)
        }
    }

    private func preloadThumbIfNeeded(item: EmojiItemSummaryPayload, workspace: NativeWorkspace) async {
        guard item.thumbUrl == nil, item.url == nil, preparedThumbs[item.id] == nil else { return }
        if let path = await prepareEmojiLocalPath(item: item, workspace: workspace),
           let data = try? Data(contentsOf: URL(fileURLWithPath: path)) {
            if let img = UIImage(data: data) {
                preparedThumbs[item.id] = img
            } else if let frames = try? await StickerFrames.presentation(data, maxDisplayEdge: 144),
                      let cg = frames.images.first {
                preparedThumbs[item.id] = UIImage(cgImage: cg)
            }
        }
    }

    private func prepareEmojiLocalPath(item: EmojiItemSummaryPayload, workspace: NativeWorkspace) async -> String? {
        var params: [String: Any] = ["md5": item.md5]
        if let url = item.url { params["url"] = url }
        if let enc = item.encryptUrl { params["encrypt_url"] = enc }
        if let aes = item.aesKey { params["aes_key"] = aes }
        if let thumb = item.thumbUrl { params["thumb_url"] = thumb }
        if let ext = item.externUrl { params["extern_url"] = ext }
        if case .success(let reply) = await workspace.callMobileFeature("prepare_emoji_sticker", params: params) {
            return reply.preparedEmoji?.localPath
        }
        return nil
    }

    private func prepareSearchedSticker(_ item: EmojiItemSummaryPayload, workspace: NativeWorkspace) async throws -> OutgoingSticker {
        var params: [String: Any] = ["md5": item.md5]
        if let url = item.url { params["url"] = url }
        if let enc = item.encryptUrl { params["encrypt_url"] = enc }
        if let aes = item.aesKey { params["aes_key"] = aes }
        if let thumb = item.thumbUrl { params["thumb_url"] = thumb }
        if let ext = item.externUrl { params["extern_url"] = ext }

        let localPath: String
        switch await workspace.callMobileFeature("prepare_emoji_sticker", params: params) {
        case .success(let reply):
            guard let p = reply.preparedEmoji?.localPath, !p.isEmpty else {
                throw StickerIssue.unsupported
            }
            localPath = p
        case .failure(let err):
            throw NSError(domain: "EmojiSearch", code: 1, userInfo: [
                NSLocalizedDescriptionKey: MobileFeatureError.friendly(err.message) ?? err.message
            ])
        }
        let bytes = try Data(contentsOf: URL(fileURLWithPath: localPath))
        if let direct = try? await OutgoingSticker.prepare(bytes) {
            return direct
        }
        let fallbackCG: CGImage?
        if let ui = UIImage(data: bytes)?.cgImage {
            fallbackCG = ui
        } else if let frames = try? await StickerFrames.presentation(bytes, maxDisplayEdge: 512) {
            fallbackCG = frames.images.first
        } else {
            fallbackCG = nil
        }
        if let cg = fallbackCG {
            let fitted = try StickerFrames.fitFrame(cg, edge: 512)
            if let png = UIImage(cgImage: fitted).pngData() {
                return try await OutgoingSticker.prepare(png)
            }
        }
        throw StickerIssue.unsupported
    }

    private func runEmojiSearch(reset: Bool = true) async {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty, let workspace, isConnected else { return }
        message = nil
        if reset {
            searchCursor = nil
            searchSessionId = nil
            searchHasMore = false
            searchLoading = true
            searchError = nil
        } else {
            guard searchHasMore, let cursor = searchCursor, !cursor.isEmpty, !loadingMoreSearch else { return }
            loadingMoreSearch = true
        }
        defer {
            searchLoading = false
            loadingMoreSearch = false
        }
        var params: [String: Any] = ["op": "recommend", "query": q]
        if !chatID.isEmpty {
            params["chat_id"] = chatID
        }
        if !reset {
            if let cursor = searchCursor, !cursor.isEmpty {
                params["cursor_base64"] = cursor
            }
            if let sid = searchSessionId, !sid.isEmpty {
                params["session_id"] = sid
            }
        }
        switch await workspace.callMobileFeature("emoji_store_action", params: params) {
        case .success(let reply):
            let incoming = reply.emojiStore?.items ?? []
            if reset {
                searchItems = incoming
            } else {
                var seen = Set(searchItems.map(\.id))
                for item in incoming where !seen.contains(item.id) {
                    searchItems.append(item)
                    seen.insert(item.id)
                }
            }
            searchCursor = reply.emojiStore?.nextCursorBase64
            searchSessionId = reply.emojiStore?.sessionId ?? searchSessionId
            searchHasMore = (reply.emojiStore?.hasMore ?? false) && (searchCursor?.isEmpty == false)
            if reset && incoming.isEmpty {
                searchError = AppLanguage.text("没有找到相关表情，换个关键词试试。")
            } else {
                searchError = nil
            }
        case .failure(let err):
            if reset {
                searchItems = []
            }
            searchError = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func sendSearchedEmoji(_ item: EmojiItemSummaryPayload) async {
        guard let workspace, sendingID == nil else { return }
        sendingID = item.id
        message = nil
        defer { sendingID = nil }
        do {
            let draft = try await prepareSearchedSticker(item, workspace: workspace)
            guard !Task.isCancelled else { return }
            submit(draft)
            dismiss()
        } catch {
            if !Task.isCancelled {
                message = error.localizedDescription.isEmpty
                    ? AppLanguage.text("该表情暂时无法发送。")
                    : error.localizedDescription
            }
        }
    }

    private func saveSearchedEmoji(_ item: EmojiItemSummaryPayload) async {
        guard let workspace, savingFavoriteID == nil, sendingID == nil else { return }
        savingFavoriteID = item.id
        message = nil
        defer { savingFavoriteID = nil }
        do {
            let draft = try await prepareSearchedSticker(item, workspace: workspace)
            let outcome = await workspace.savePreparedSticker(draft)
            guard !Task.isCancelled else { return }
            message = outcome == .accepted
                ? AppLanguage.text("已添加到收藏表情。")
                : outcome.title
            if outcome == .accepted {
                await refreshLibrary()
            }
        } catch {
            if !Task.isCancelled {
                message = error.localizedDescription.isEmpty
                    ? AppLanguage.text("暂时无法收藏该表情。")
                    : error.localizedDescription
            }
        }
    }

    @ViewBuilder
    private func savedGrid(workspace: NativeWorkspace) -> some View {
        if !savedLoaded && loadingTray {
            ProgressView("正在同步收藏表情…")
                .frame(maxWidth: .infinity, minHeight: 120)
        } else if savedIDs.isEmpty {
            ContentUnavailableView(
                "还没有收藏表情",
                systemImage: "heart",
                description: Text("可以从聊天记录长按/点击表情收藏，或使用下方「自制表情」。")
            )
            .frame(maxWidth: .infinity, minHeight: 160)
        } else {
            let visible = Array(savedIDs.prefix(savedLimit))
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: 4), spacing: 10) {
                ForEach(Array(visible.enumerated()), id: \.element) { index, id in
                    VStack(spacing: 4) {
                        ZStack(alignment: .topTrailing) {
                            Button {
                                if editMode {
                                    previewTarget = PreviewSelection(id: id, pack: nil)
                                } else {
                                    Task { await sendLibrarySticker(id: id, pack: nil) }
                                }
                            } label: {
                                StickerGridTile(workspace: workspace, id: id, pack: nil, restoreAdded: false)
                                    .overlay {
                                        if sendingID == id {
                                            RoundedRectangle(cornerRadius: 10)
                                                .fill(.ultraThinMaterial)
                                            ProgressView()
                                        }
                                    }
                            }
                            .buttonStyle(.plain)
                            .disabled(sendingID != nil || mutating)
                            .contextMenu {
                                Button {
                                    previewTarget = PreviewSelection(id: id, pack: nil)
                                } label: {
                                    Label("预览大图", systemImage: "magnifyingglass")
                                }
                                if index > 0 {
                                    Button { mutateSaved(.move(id, after: nil)) } label: {
                                        Label("移至首位", systemImage: "arrow.up.to.line")
                                    }
                                }
                                if index > 1 {
                                    Button { mutateSaved(.move(id, after: savedIDs[index - 2])) } label: {
                                        Label("上移一位", systemImage: "arrow.up")
                                    }
                                }
                                if index + 1 < savedIDs.count {
                                    Button { mutateSaved(.move(id, after: savedIDs[index + 1])) } label: {
                                        Label("下移一位", systemImage: "arrow.down")
                                    }
                                }
                                Button(role: .destructive) { pendingRemoval = id } label: {
                                    Label(AppLanguage.text("从收藏移除"), systemImage: "heart.slash")
                                }
                            }

                            if editMode {
                                Button {
                                    pendingRemoval = id
                                } label: {
                                    Image(systemName: "xmark.circle.fill")
                                        .font(.title3)
                                        .foregroundStyle(.white, .red)
                                }
                                .offset(x: 4, y: -4)
                                .disabled(mutating)
                            }
                        }

                        if editMode {
                            HStack(spacing: 6) {
                                Button {
                                    mutateSaved(.move(id, after: index > 1 ? savedIDs[index - 2] : nil))
                                } label: {
                                    Image(systemName: "chevron.left")
                                        .font(.caption2.weight(.semibold))
                                        .frame(maxWidth: .infinity, minHeight: 24)
                                }
                                .disabled(mutating || index == 0)

                                Button {
                                    mutateSaved(.move(id, after: savedIDs[index + 1]))
                                } label: {
                                    Image(systemName: "chevron.right")
                                        .font(.caption2.weight(.semibold))
                                        .frame(maxWidth: .infinity, minHeight: 24)
                                }
                                .disabled(mutating || index + 1 >= savedIDs.count)
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                }
            }
            .padding(.horizontal, 14)

            if savedLimit < savedIDs.count {
                Button("加载更多（剩余 \(savedIDs.count - savedLimit) 个）") {
                    savedLimit += 28
                }
                .font(.subheadline)
                .frame(maxWidth: .infinity, minHeight: 40)
            }
        }
    }

    @ViewBuilder
    private func packGrid(workspace: NativeWorkspace, packID: String) -> some View {
        if let bundle = cachedBundles[packID] {
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: 4), spacing: 10) {
                ForEach(bundle.entries, id: \.id) { entry in
                    Button {
                        Task { await sendCachedBundleEntry(entry, bundle: bundle) }
                    } label: {
                        PackArchiveThumbnail(bytes: bundle.thumbnail(entry), edge: 68)
                            .frame(maxWidth: .infinity)
                            .aspectRatio(1, contentMode: .fit)
                            .background(.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 10))
                            .overlay {
                                if sendingID == entry.id {
                                    RoundedRectangle(cornerRadius: 10).fill(.ultraThinMaterial)
                                    ProgressView()
                                }
                            }
                    }
                    .buttonStyle(.plain)
                    .disabled(sendingID != nil)
                }
            }
            .padding(.horizontal, 14)
        } else if let entries = packEntries[packID] {
            if entries.isEmpty {
                ContentUnavailableView("此表情包暂无可用表情", systemImage: "face.smiling")
                    .frame(maxWidth: .infinity, minHeight: 140)
            } else {
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: 4), spacing: 10) {
                    ForEach(entries) { entry in
                        VStack(spacing: 3) {
                            Button {
                                Task { await sendLibrarySticker(id: entry.id, pack: packID) }
                            } label: {
                                StickerGridTile(workspace: workspace, id: entry.id, pack: packID, restoreAdded: true)
                                    .overlay {
                                        if sendingID == entry.id {
                                            RoundedRectangle(cornerRadius: 10).fill(.ultraThinMaterial)
                                            ProgressView()
                                        }
                                    }
                            }
                            .buttonStyle(.plain)
                            .disabled(sendingID != nil)
                            .contextMenu {
                                Button {
                                    previewTarget = PreviewSelection(id: entry.id, pack: packID)
                                } label: {
                                    Label("预览大图", systemImage: "magnifyingglass")
                                }
                            }
                            if let cap = entry.caption, !cap.isEmpty {
                                Text(cap).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                            }
                        }
                    }
                }
                .padding(.horizontal, 14)
            }
        } else {
            ProgressView("正在加载表情包…")
                .frame(maxWidth: .infinity, minHeight: 120)
        }
    }

    @ViewBuilder
    private func localPackGrid(packID: String) -> some View {
        let account = workspace?.account ?? ""
        if let localPack = localEmojiPacks.first(where: { $0.productId == packID }) {
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: 4), spacing: 10) {
                ForEach(localPack.items) { item in
                    if let bytes = LocalEmojiPackLibrary.shared.loadStickerBytes(item: item, packID: packID, account: account) {
                        VStack(spacing: 3) {
                            Button {
                                Task { await sendLocalPackSticker(bytes: bytes, itemID: item.id) }
                            } label: {
                                PackArchiveThumbnail(bytes: bytes, edge: 68)
                                    .frame(maxWidth: .infinity)
                                    .aspectRatio(1, contentMode: .fit)
                                    .background(.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 10))
                                    .overlay {
                                        if sendingID == item.id {
                                            RoundedRectangle(cornerRadius: 10).fill(.ultraThinMaterial)
                                            ProgressView()
                                        }
                                    }
                            }
                            .buttonStyle(.plain)
                            .disabled(sendingID != nil)
                            if !item.meaning.isEmpty {
                                Text(item.meaning).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                            }
                        }
                    }
                }
            }
            .padding(.horizontal, 14)
        } else {
            ContentUnavailableView("本地表情包已移除", systemImage: "face.smiling")
                .frame(maxWidth: .infinity, minHeight: 140)
        }
    }

    private func sendLocalPackSticker(bytes: Data, itemID: String) async {
        guard sendingID == nil else { return }
        sendingID = itemID
        message = nil
        defer { sendingID = nil }
        do {
            let draft = try await OutgoingSticker.prepare(bytes)
            guard !Task.isCancelled else { return }
            submit(draft)
            dismiss()
        } catch {
            if !Task.isCancelled {
                message = AppLanguage.text("该表情格式暂不支持直接发送。")
            }
        }
    }

    private var builtinGrid: some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 3), spacing: 12) {
            ForEach(catalog) { entry in
                Button {
                    submit(entry.sticker)
                    dismiss()
                } label: {
                    VStack(spacing: 6) {
                        AnimatedSticker(frames: entry.sticker.frames, animated: false)
                            .frame(height: 64)
                            .clipShape(RoundedRectangle(cornerRadius: 9))
                        Text(entry.title).font(.caption)
                    }
                    .frame(maxWidth: .infinity, minHeight: 88)
                    .padding(6)
                    .background(.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 12))
                }
                .buttonStyle(.plain)
                .accessibilityLabel(entry.title)
            }
        }
        .padding(.horizontal, 14)
    }

    private var bottomBar: some View {
        HStack(spacing: 12) {
            Button { showMaker = true } label: {
                Label("自制表情", systemImage: "sparkles")
                    .font(.caption.weight(.medium))
            }
            .disabled(reading || sendingID != nil)

            Button { showImport = true } label: {
                Label(reading ? AppLanguage.text("读取中…") : AppLanguage.text("导入图片/GIF"), systemImage: "doc.badge.plus")
                    .font(.caption.weight(.medium))
            }
            .disabled(reading || sendingID != nil)

            Spacer()

            if isConnected {
                Button { showLibrary = true } label: {
                    Label("表情商店", systemImage: "bag")
                        .font(.caption.weight(.medium))
                }
                .disabled(reading || sendingID != nil)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(.thinMaterial)
    }

    private func refreshLibrary() async {
        guard let workspace, isConnected else { return }
        loadingTray = true
        defer { loadingTray = false }
        async let savedTask = try? workspace.stickerLibrary(["command": "saved"])
        async let packsTask = try? workspace.stickerLibrary(["command": "packs", "added": true])
        let (savedRes, packsRes) = await (savedTask, packsTask)
        guard !Task.isCancelled else { return }
        if let savedRes {
            savedIDs = savedRes.saved ?? []
            savedLoaded = true
        }
        if let packsRes {
            addedPacks = packsRes.packs ?? []
        }
    }

    private func loadPackIfNeeded(_ packID: String) async {
        guard let workspace, isConnected else { return }
        if cachedBundles[packID] != nil || packEntries[packID] != nil { return }
        if let local = await workspace.cachedStickerPack(packID), !Task.isCancelled {
            cachedBundles[packID] = local
            return
        }
        if let detail = try? await workspace.stickerLibrary(["command": "detail", "pack": packID]),
           !Task.isCancelled {
            packEntries[packID] = (detail.entries ?? []).filter(\.isLoadable)
        }
    }

    private func sendLibrarySticker(id: String, pack: String?) async {
        guard let workspace, sendingID == nil else { return }
        sendingID = id
        message = nil
        defer { sendingID = nil }
        do {
            let bytes = try await StickerTileLoader.shared.fetchBytes(
                workspace: workspace,
                id: id,
                pack: pack,
                restoreAdded: pack != nil
            )
            let draft = try await OutgoingSticker.prepare(bytes)
            guard !Task.isCancelled else { return }
            submit(draft)
            dismiss()
        } catch {
            if !Task.isCancelled {
                message = "该表情暂时无法发送，可长按预览或重新下载整包。"
            }
        }
    }

    private func sendCachedBundleEntry(_ entry: StickerPackBundle.Entry, bundle: StickerPackBundle) async {
        guard sendingID == nil else { return }
        sendingID = entry.id
        message = nil
        defer { sendingID = nil }
        do {
            let bytes = bundle.original(entry)
            let draft = try await OutgoingSticker.prepare(bytes)
            guard !Task.isCancelled else { return }
            submit(draft)
            dismiss()
        } catch {
            if !Task.isCancelled {
                message = "该表情格式暂不支持直接发送。"
            }
        }
    }

    private func mutateSaved(_ edit: StickerLibraryEdit) {
        guard let workspace, !mutating else { return }
        mutating = true
        message = nil
        Task {
            let outcome = await workspace.changeStickerLibrary(edit)
            if outcome != .accepted {
                message = outcome.title
            }
            await refreshLibrary()
            mutating = false
        }
    }

    private func importStickerFile(_ url: URL) {
        guard !reading else { return }
        reading = true
        message = nil
        pending = Task {
            let worker = Task.detached(priority: .userInitiated) {
                try OutgoingFile.read(url, limit: OutgoingSticker.maxBytes).bytes
            }
            defer { reading = false; pending = nil }
            do {
                let bytes = try await withTaskCancellationHandler { try await worker.value } onCancel: { worker.cancel() }
                let draft = try await OutgoingSticker.prepare(bytes)
                guard !Task.isCancelled else { return }
                submit(draft)
                dismiss()
            } catch {
                if !Task.isCancelled {
                    message = AppLanguage.text("请选择不超过 1 MiB、每边不超过 512 像素的 GIF、PNG 或 JPEG。动画最多 60 帧，所有帧合计不超过 1200 万像素。")
                }
            }
        }
    }
}

@MainActor
struct StickerPreviewPanel: View {
    let key: MessageKey
    let store: DemoStore
    let workspace: NativeWorkspace?
    var allowsLibraryChanges = true
    var quoted = false
    var permits: () -> Bool = { true }
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    @State private var frames: StickerFrames?
    @State private var showingOriginal = false
    @State private var retry = 0
    @State private var saving = false
    @State private var saveOutcome: StickerLibraryOutcome?
    @State private var problem: StickerDownloadIssue?
    @State private var failureLog: DownloadDiagnostic?

    private var available: AttachedSticker? {
        guard scene == .active, permits() else { return nil }
        if let workspace, workspace.phase != .connected || workspace.inbox !== store { return nil }
        guard let sticker = quoted ? store.quotedMedia(for: key)?.sticker : store.sticker(for: key),
              sticker.hasRenderableSource else { return nil }
        return sticker
    }

    var body: some View {
        NavigationStack {
            Group {
                if available == nil {
                    ContentUnavailableView("表情已不可查看", systemImage: "lock")
                } else if let frames {
                    VStack(spacing: 16) {
                        AnimatedSticker(frames: frames)
                            .frame(maxWidth: 240, maxHeight: 240)
                            .clipShape(RoundedRectangle(cornerRadius: 18))
                            .accessibilityLabel("表情预览")
                        if showingOriginal, allowsLibraryChanges, !quoted, let workspace, let digest = available?.digest {
                            Button {
                                guard allowsLibraryChanges, permits(), !saving, saveOutcome != .accepted else { return }
                                saving = true
                                Task {
                                    guard permits() else { saving = false; return }
                                    saveOutcome = await workspace.changeStickerLibrary(.save(digest), original: key)
                                    saving = false
                                }
                            } label: {
                                Label(saveOutcome == .accepted ? AppLanguage.text("已收藏") : AppLanguage.text("收藏到微信"), systemImage: "heart")
                                    .frame(minHeight: 44)
                            }
                            .buttonStyle(.bordered)
                            .disabled(saving || saveOutcome == .accepted || saveOutcome == .needsReview)
                            if saving { ProgressView("正在同步收藏…") }
                            if let saveOutcome, saveOutcome != .accepted {
                                Text(saveOutcome.title).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                    .padding()
                } else if let problem {
                    VStack(spacing: 12) {
                        Label(problem.title, systemImage: "face.smiling")
                        if let failureLog { DownloadLogButton(diagnostic: failureLog) }
                        if problem == .addressNotApproved {
                            Text("微信表情地址会自动识别。这个来源无法安全访问，请让对方重新发送。")
                                .font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
                        } else if problem == .expired {
                            Text("如果这台 iPhone 从未校验过该表情，请让对方重新发送。")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                        if problem != .noSource && problem != .cancelled && problem != .expired {
                            Button("重新加载") { retry += 1 }.buttonStyle(.borderedProminent)
                        }
                    }
                } else { ProgressView("正在校验表情…") }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .navigationTitle(quoted ? AppLanguage.text("引用表情") : AppLanguage.text("表情"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("完成") { dismiss() } } }
        }
        .task(id: Load(source: available, retry: retry)) {
            guard !Task.isCancelled else { return }
            frames = nil
            showingOriginal = false
            problem = nil
            failureLog = nil
            guard let source = available else { return }
            var issue: StickerDownloadIssue = .noSource
            var originalTrace: [DownloadDiagnostic.Attempt] = []
            var previewTrace: [DownloadDiagnostic.Attempt] = []
            var attemptedThumbnail = false
            var originalIssue: StickerDownloadIssue?
            @MainActor func current() -> Bool { !Task.isCancelled && available == source }
            @MainActor func fetchThumbnail(recoverLength: Bool) async {
                guard current(), let workspace else { return }
                attemptedThumbnail = true
                do {
                    _ = try await workspace.previewStickerThumbnail(key, quoted: quoted, recoverLength: recoverLength,
                                                                       permits: current, display: { copy in
                        guard current(), !showingOriginal, let still = copy.images.first else { return }
                        frames = .init(images: [still], ends: [0.12])
                    })
                } catch {
                    guard current(), frames == nil else { return }
                    issue = .strongest(issue, .classify(error))
                    previewTrace = Array((previewTrace + ((error as? StickerReadFailure)?.attempts ?? [])).suffix(32))
                }
            }

            // If a small preview is offered, publish its first frame
            // immediately, then try upgrading it to the verified original.
            // A cached animation does not need a network thumbnail first.
            let cachedAnimation = quoted ? nil : workspace?.cachedStickerAnimation(key, in: store)
            if source.thumbnailPacket != nil, cachedAnimation == nil {
                await fetchThumbnail(recoverLength: false)
            }
            guard current() else { return }
            if source.protectedPacket != nil {
                do {
                    let data: Data
                    if let workspace { data = try await workspace.downloadSticker(key, quoted: quoted, permits: current) }
                    else { data = try store.demoSticker(for: key) }
                    let decoded = try await StickerFrames.presentation(data)
                    guard current() else { return }
                    frames = decoded
                    showingOriginal = true
                    return
                } catch {
                    if !current() { return }
                    let failure = StickerDownloadIssue.classify(error)
                    originalIssue = failure
                    issue = .strongest(issue, failure)
                    originalTrace = (error as? StickerReadFailure)?.attempts ?? []
                }
            }
            // Preserve a usable first frame if the animation cannot load.
            // Recovery may find a verified still in older original packets.
            if frames == nil && (!attemptedThumbnail || originalIssue == .integrity) {
                await fetchThumbnail(recoverLength: originalIssue == .integrity)
            }
            if current(), frames == nil {
                problem = issue
                let trace = previewTrace.isEmpty ? originalTrace :
                    Array(originalTrace.suffix(16)) + Array(previewTrace.suffix(16))
                let kind: DownloadDiagnostic.Kind = source.protectedPacket == nil ? .stickerPreview : .sticker
                failureLog = .init(kind, issue == .format ? .decode : .request, .init(sticker: issue), attempts: trace)
            }
        }
        .onDisappear { frames = nil; showingOriginal = false }

    }

    private struct Load: Equatable {
        let source: AttachedSticker?
        let retry: Int
    }
}

// MARK: - 表情商店

@MainActor
struct EmojiStoreAndRecommendPanel: View {
    let workspace: NativeWorkspace?

    @State private var packs: [EmojiStorePackPayload] = []
    @State private var selectedPack: EmojiStorePackPayload?
    @State private var loading = false
    @State private var storeError: String?
    @State private var storeCursor: String?
    @State private var storeHasMore = false
    @State private var loadingMoreStore = false

    var body: some View {
        List {
            if loading {
                ProgressView(AppLanguage.text("正在加载表情…"))
            } else if packs.isEmpty {
                ContentUnavailableView(
                    AppLanguage.text("暂无表情专辑"),
                    systemImage: "face.smiling",
                    description: Text(storeError ?? AppLanguage.text("连接微信账号后可浏览表情商店。"))
                )
            } else {
                ForEach(Array(packs.enumerated()), id: \.offset) { _, pack in
                    Button {
                        selectedPack = pack
                    } label: {
                        HStack(spacing: 12) {
                            if let urlStr = pack.iconUrl, let url = URL(string: urlStr) {
                                AsyncImage(url: url) { phase in
                                    if case .success(let img) = phase {
                                        img.resizable().scaledToFill()
                                    } else {
                                        Color.secondary.opacity(0.15)
                                    }
                                }
                                .frame(width: 48, height: 48)
                                .clipShape(RoundedRectangle(cornerRadius: 10))
                            }
                            VStack(alignment: .leading, spacing: 3) {
                                Text(pack.packName).font(.headline).foregroundStyle(.primary)
                                if !pack.packDesc.isEmpty {
                                    Text(pack.packDesc).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                                }
                            }
                            Spacer()
                            Text(pack.price.isEmpty ? AppLanguage.text("免费") : pack.price)
                                .font(.caption)
                                .foregroundStyle(.teal)
                        }
                    }
                }
                if storeHasMore, storeCursor != nil {
                    HStack {
                        Spacer()
                        if loadingMoreStore {
                            ProgressView()
                        } else {
                            Button(AppLanguage.text("加载更多")) {
                                Task { await loadStore(reset: false) }
                            }
                            .foregroundStyle(.teal)
                        }
                        Spacer()
                    }
                }
            }
        }
        .refreshable { await loadStore(reset: true) }
        .navigationTitle(AppLanguage.text("表情商店"))
        .navigationBarTitleDisplayMode(.inline)
        .sheet(item: $selectedPack) { pack in
            EmojiPackDetailSheet(pack: pack, workspace: workspace)
        }
        .task { await loadStore(reset: true) }
    }

    private func loadStore(reset: Bool = true) async {
        guard let workspace, workspace.phase == .connected else { return }
        if reset {
            storeCursor = nil
            storeHasMore = false
            loading = true
        } else {
            guard storeHasMore, let cursor = storeCursor, !cursor.isEmpty, !loadingMoreStore else { return }
            loadingMoreStore = true
        }
        defer {
            loading = false
            loadingMoreStore = false
        }
        var params: [String: Any] = ["op": "list", "req_type": 5]
        if !reset, let cursor = storeCursor, !cursor.isEmpty {
            params["cursor_base64"] = cursor
        }
        switch await workspace.callMobileFeature("emoji_store_action", params: params) {
        case .success(let reply):
            let incoming = reply.emojiStore?.packs ?? []
            if reset {
                packs = incoming
            } else {
                var seen = Set(packs.map { $0.productId })
                for pack in incoming where !seen.contains(pack.productId) {
                    packs.append(pack)
                    seen.insert(pack.productId)
                }
            }
            storeCursor = reply.emojiStore?.nextCursorBase64
            storeHasMore = (reply.emojiStore?.hasMore ?? false) && (storeCursor?.isEmpty == false)
            storeError = nil
        case .failure(let err):
            storeError = err.message
        }
    }
}

@MainActor
@Observable
final class LocalEmojiPackLibrary {
    static let shared = LocalEmojiPackLibrary()

    struct LocalEmojiItem: Codable, Identifiable, Equatable, Sendable {
        var id: String { fileName }
        let md5: String
        let meaning: String
        let fileName: String
    }

    struct LocalEmojiPack: Codable, Identifiable, Equatable, Sendable {
        var id: String { productId }
        let productId: String
        let packName: String
        let packDesc: String
        let iconUrl: String?
        let items: [LocalEmojiItem]
        let installedAt: TimeInterval
    }

    private var packsByAccount: [String: [LocalEmojiPack]] = [:]

    private init() {}

    func packs(for account: String?) -> [LocalEmojiPack] {
        guard let account, !account.isEmpty else { return [] }
        if let cached = packsByAccount[account] { return cached }
        let loaded = loadFromDisk(account: account)
        packsByAccount[account] = loaded
        return loaded
    }

    func isInstalled(packID: String, account: String?) -> Bool {
        packs(for: account).contains { $0.productId == packID && !$0.items.isEmpty }
    }

    func loadStickerBytes(item: LocalEmojiItem, packID: String, account: String) -> Data? {
        if !item.md5.isEmpty, let hit = StickerTileLoader.shared.cachedBytes(id: item.md5) {
            return hit
        }
        guard let dir = packDirectory(account: account, packID: packID) else { return nil }
        let fileURL = dir.appendingPathComponent(item.fileName)
        guard let data = try? Data(contentsOf: fileURL), !data.isEmpty else { return nil }
        if !item.md5.isEmpty {
            StickerTileLoader.shared.cacheVerifiedBytes(id: item.md5, bytes: data)
        }
        return data
    }

    func savePack(
        _ pack: EmojiStorePackPayload,
        downloaded: [(item: EmojiItemSummaryPayload, bytes: Data)],
        account: String
    ) throws -> LocalEmojiPack {
        guard !account.isEmpty, let baseDir = rootDirectory(account: account),
              let packDir = packDirectory(account: account, packID: pack.productId) else {
            throw StickerPackCacheError.damaged
        }
        let fm = FileManager.default
        try fm.createDirectory(at: packDir, withIntermediateDirectories: true)

        var storedItems: [LocalEmojiItem] = []
        var seenFiles = Set<String>()
        for (index, entry) in downloaded.enumerated() {
            let safeDigest = AttachedSticker.validDigest(entry.item.md5)
                ? entry.item.md5
                : SHA256.hash(data: entry.bytes).map { String(format: "%02x", $0) }.joined()
            let fileName = "\(safeDigest)-\(index).sticker"
            guard seenFiles.insert(fileName).inserted else { continue }
            let target = packDir.appendingPathComponent(fileName)
            try entry.bytes.write(to: target, options: .atomic)
            if AttachedSticker.validDigest(entry.item.md5) {
                StickerTileLoader.shared.cacheVerifiedBytes(id: entry.item.md5, bytes: entry.bytes)
            }
            storedItems.append(LocalEmojiItem(md5: entry.item.md5, meaning: entry.item.meaning, fileName: fileName))
        }

        let record = LocalEmojiPack(
            productId: pack.productId,
            packName: pack.packName.isEmpty ? AppLanguage.text("表情包") : pack.packName,
            packDesc: pack.packDesc,
            iconUrl: pack.iconUrl,
            items: storedItems,
            installedAt: Date().timeIntervalSince1970
        )

        var current = packs(for: account)
        current.removeAll { $0.productId == record.productId }
        current.insert(record, at: 0)
        try persist(current, into: baseDir)
        packsByAccount[account] = current
        return record
    }

    func removePack(packID: String, account: String) {
        guard !account.isEmpty, let baseDir = rootDirectory(account: account) else { return }
        if let packDir = packDirectory(account: account, packID: packID) {
            try? FileManager.default.removeItem(at: packDir)
        }
        var current = packs(for: account)
        current.removeAll { $0.productId == packID }
        try? persist(current, into: baseDir)
        packsByAccount[account] = current
    }

    private func rootDirectory(account: String) -> URL? {
        try? StickerPackCache.appCache(account: account).root.appendingPathComponent("local_emoji", isDirectory: true)
    }

    private func packDirectory(account: String, packID: String) -> URL? {
        guard let root = rootDirectory(account: account) else { return nil }
        let hash = SHA256.hash(data: Data(packID.utf8)).map { String(format: "%02x", $0) }.joined()
        return root.appendingPathComponent(hash, isDirectory: true)
    }

    private func manifestURL(in root: URL) -> URL {
        root.appendingPathComponent("packs.json")
    }

    private func loadFromDisk(account: String) -> [LocalEmojiPack] {
        guard let root = rootDirectory(account: account),
              let data = try? Data(contentsOf: manifestURL(in: root)),
              let decoded = try? JSONDecoder().decode([LocalEmojiPack].self, from: data) else {
            return []
        }
        return decoded
    }

    private func persist(_ packs: [LocalEmojiPack], into root: URL) throws {
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let data = try JSONEncoder().encode(packs)
        try data.write(to: manifestURL(in: root), options: .atomic)
    }
}

@MainActor
private struct EmojiPackDetailSheet: View {
    let pack: EmojiStorePackPayload
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss
    @State private var detail: EmojiStorePackPayload?
    @State private var items: [EmojiItemSummaryPayload] = []
    @State private var loading = true
    @State private var installing = false
    @State private var downloadedCount = 0
    @State private var totalCount = 0
    @State private var installNotice: String?
    @State private var installError: String?

    private var isInstalled: Bool {
        LocalEmojiPackLibrary.shared.isInstalled(packID: pack.productId, account: workspace?.account)
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text(detail?.packDesc ?? pack.packDesc)
                        .font(.subheadline)
                }
                if !loading && !items.isEmpty, let workspace, workspace.phase == .connected {
                    Section {
                        if installing {
                            VStack(alignment: .leading, spacing: 8) {
                                ProgressView(value: Double(downloadedCount), total: Double(max(1, totalCount)))
                                    .tint(.teal)
                                Text("正在下载并缓存（\(downloadedCount)/\(totalCount)）…")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .monospacedDigit()
                            }
                            .padding(.vertical, 4)
                        } else {
                            Button {
                                Task { await installPack(workspace: workspace) }
                            } label: {
                                HStack {
                                    Label(
                                        AppLanguage.text(isInstalled ? "重新缓存到我的表情库" : "添加到我的表情库"),
                                        systemImage: isInstalled ? "checkmark.circle.fill" : "plus.circle.fill"
                                    )
                                    .foregroundStyle(.teal)
                                    Spacer()
                                    if isInstalled {
                                        Text(AppLanguage.text("已添加"))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                            if isInstalled {
                                Button(role: .destructive) {
                                    LocalEmojiPackLibrary.shared.removePack(packID: pack.productId, account: workspace.account)
                                    installNotice = AppLanguage.text("已从本地表情库移除")
                                } label: {
                                    Label(AppLanguage.text("从我的表情库移除"), systemImage: "trash")
                                }
                            }
                        }
                        if let installNotice {
                            Label(installNotice, systemImage: "checkmark.seal.fill")
                                .font(.caption)
                                .foregroundStyle(.teal)
                        }
                        if let installError {
                            Label(installError, systemImage: "exclamationmark.triangle")
                                .font(.caption)
                                .foregroundStyle(.orange)
                        }
                    }
                }
                if loading {
                    ProgressView(AppLanguage.text("正在加载专辑详情…"))
                } else {
                    Section("\(AppLanguage.text("表情列表")) (\(items.count))") {
                        ForEach(Array(items.enumerated()), id: \.offset) { _, it in
                            HStack(spacing: 12) {
                                if let urlStr = it.thumbUrl ?? it.url, let url = URL(string: urlStr) {
                                    AsyncImage(url: url) { phase in
                                        if case .success(let img) = phase { img.resizable().scaledToFit() }
                                    }
                                    .frame(width: 48, height: 48)
                                }
                                Text(it.meaning.isEmpty ? it.md5 : it.meaning).font(.subheadline)
                            }
                        }
                    }
                }
            }
            .navigationTitle(pack.packName)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .task {
                guard let workspace, workspace.phase == .connected else { loading = false; return }
                if case .success(let reply) = await workspace.callMobileFeature("emoji_store_action", params: [
                    "op": "detail",
                    "product_id": pack.productId,
                ]) {
                    detail = reply.emojiStore?.detailPack
                    items = reply.emojiStore?.items ?? []
                }
                loading = false
            }
        }
    }

    private func installPack(workspace: NativeWorkspace) async {
        guard !installing, !items.isEmpty, workspace.phase == .connected else { return }
        installing = true
        installNotice = nil
        installError = nil
        downloadedCount = 0
        totalCount = items.count
        defer { installing = false }

        var prepared: [(item: EmojiItemSummaryPayload, bytes: Data)] = []
        var failedCount = 0

        for item in items {
            if Task.isCancelled || workspace.phase != .connected { break }
            var params: [String: Any] = ["md5": item.md5]
            if let url = item.url { params["url"] = url }
            if let enc = item.encryptUrl { params["encrypt_url"] = enc }
            if let aes = item.aesKey { params["aes_key"] = aes }
            if let thumb = item.thumbUrl { params["thumb_url"] = thumb }
            if let ext = item.externUrl { params["extern_url"] = ext }

            if case .success(let reply) = await workspace.callMobileFeature("prepare_emoji_sticker", params: params),
               let localPath = reply.preparedEmoji?.localPath, !localPath.isEmpty,
               let rawBytes = try? Data(contentsOf: URL(fileURLWithPath: localPath)),
               !rawBytes.isEmpty {
                if let normalized = await normalizeStickerData(rawBytes) {
                    prepared.append((item, normalized))
                } else {
                    failedCount += 1
                }
            } else {
                failedCount += 1
            }
            downloadedCount += 1
        }

        guard !prepared.isEmpty else {
            installError = AppLanguage.text("未能下载该表情专辑中的表情，请稍后重试。")
            return
        }

        do {
            let targetPack = detail ?? pack
            _ = try LocalEmojiPackLibrary.shared.savePack(targetPack, downloaded: prepared, account: workspace.account)
            if failedCount > 0 {
                installNotice = AppLanguage.text("已添加 \(prepared.count) 个表情到我的表情库（\(failedCount) 个下载失败）")
            } else {
                installNotice = AppLanguage.text("已将全部 \(prepared.count) 个表情添加到我的表情库，可在聊天表情面板直接使用")
            }
        } catch {
            installError = AppLanguage.text("保存本地表情缓存失败，请检查存储空间。")
        }
    }

    private func normalizeStickerData(_ bytes: Data) async -> Data? {
        if let direct = try? await OutgoingSticker.prepare(bytes) {
            return direct.original
        }
        let fallbackCG: CGImage?
        if let ui = UIImage(data: bytes)?.cgImage {
            fallbackCG = ui
        } else if let frames = try? await StickerFrames.presentation(bytes, maxDisplayEdge: 512) {
            fallbackCG = frames.images.first
        } else {
            fallbackCG = nil
        }
        if let cg = fallbackCG,
           let fitted = try? StickerFrames.fitFrame(cg, edge: 512),
           let png = UIImage(cgImage: fitted).pngData(),
           let prepared = try? await OutgoingSticker.prepare(png) {
            return prepared.original
        }
        return nil
    }
}
