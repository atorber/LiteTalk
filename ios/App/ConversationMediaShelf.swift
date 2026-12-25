import AVFoundation
import AVKit
import Compression
import PDFKit
import QuickLook
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import Vision

@MainActor
struct ConversationMediaShelf<Destination: View>: View {
    let chat: Chat
    let store: DemoStore
    let workspace: NativeWorkspace?
    @ViewBuilder let destination: (Chat, MessageKey) -> Destination

    @Environment(\.scenePhase) private var scene
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var filter = LocalArchiveReader.MediaFilter.all
    @State private var query = ""
    @State private var reader: LocalArchiveReader?
    @State private var items: [LocalArchiveReader.MediaItem] = []
    @State private var next: String?
    @State private var error: String?
    @State private var visible = false
    @State private var selection: Selection?
    @State private var choosingBatch = false
    @State private var checked: [String] = []
    @State private var batch: BatchReview?
    @State private var jump: Origin?

    private struct BatchReview: Identifiable {
        let id = UUID()
        let results: [LocalArchiveReader.MediaLookup]
        let titles: [String: String]
    }

    private struct Selection {
        let item: LocalArchiveReader.MediaItem
        let claim: LocalArchiveReader.Preview
    }

    private struct Origin: Hashable {
        let chat: Chat
        let key: MessageKey
    }

    private var permitted: Bool {
        scene == .active && store.canReadLocalThread(chat.id) &&
            (workspace.map { $0.receptionState != nil && $0.canSelectArchive(in: store) } ?? true)
    }

    private var grid: Bool {
        !typeSize.isAccessibilitySize && [.image, .video, .sticker].contains(filter)
    }

    var body: some View {
        Group {
            if !permitted {
                ContentUnavailableView(AppLanguage.text("会话媒体不可查看"), systemImage: "lock",
                                       description: Text(AppLanguage.text("请确认当前账户和会话仍可读取。")))
            } else if let reader, reader.isAuthorized {
                shelf(reader)
                    .searchable(text: $query, prompt: AppLanguage.text("搜索文件名或链接标题"))
            } else {
                ContentUnavailableView(AppLanguage.text("暂无会话媒体"), systemImage: "photo.on.rectangle.angled",
                                       description: error.map { Text($0) })
            }
        }
        .navigationTitle(AppLanguage.text("聊天文件与媒体"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if permitted, reader != nil, !items.isEmpty {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(choosingBatch ? AppLanguage.text("取消多选") : AppLanguage.text("多选")) {
                        if choosingBatch { clearBatch() }
                        else { choosingBatch = true }
                    }
                }
            }
        }
        .navigationDestination(item: $jump) { origin in
            if permitted, store.localReadMessage(origin.key, thread: chat.id) != nil {
                destination(origin.chat, origin.key)
            } else {
                ContentUnavailableView(AppLanguage.text("原消息已不可查看"), systemImage: "scope")
            }
        }
        .onAppear { visible = true; open() }
        .onDisappear { visible = false; revoke() }
        .onChange(of: permitted) { _, allowed in
            if allowed && visible { open() }
            else { revoke() }
        }
        .onChange(of: query) { clearBatch(); reload() }
        .onChange(of: filter) { clearBatch(); reload() }
        .onChange(of: reader?.recalls) { old, current in
            guard old != nil, current != nil, permitted else { return }
            if let selection, reader?.permitsPreview(selection.claim) != true { self.selection = nil }
            clearBatch()
            reload()
        }
        .sheet(isPresented: Binding(get: { selection != nil }, set: { if !$0 { selection = nil } })) {
            if let selection, let reader {
                preview(selection, reader: reader)
            }
        }
        .sheet(item: $batch) { review in
            batchReview(review)
        }
    }

    private func shelf(_ reader: LocalArchiveReader) -> some View {
        let origins = reader.visibleOrigins(items.map(\.id))
        let current = items.filter { origins[$0.id] != nil }
        return ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(verbatim: store.currentTitle(chat)).font(.title3.weight(.semibold))
                    Text(AppLanguage.text("只查看已同步到这台 iPhone 的媒体。浏览列表不会下载。"))
                        .font(.footnote).foregroundStyle(.secondary)
                }
                filterBar
                if let error {
                    Label(error, systemImage: "info.circle").font(.footnote).foregroundStyle(.secondary)
                    Button(AppLanguage.text("重新查看")) { reload() }.buttonStyle(.bordered)
                }
                if current.isEmpty && error == nil {
                    ContentUnavailableView(AppLanguage.text("没有匹配的媒体"), systemImage: filter.symbol)
                } else if grid {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 114), spacing: 10)], spacing: 10) {
                        ForEach(current) { item in
                            if let origin = origins[item.id] { entry(item, origin: origin, reader: reader) }
                        }
                    }
                } else {
                    LazyVStack(spacing: 8) {
                        ForEach(current) { item in
                            if let origin = origins[item.id] { entry(item, origin: origin, reader: reader) }
                        }
                    }
                }
                if next != nil {
                    Button(AppLanguage.text("显示更早的媒体")) { reload(more: true) }
                        .buttonStyle(.bordered)
                        .frame(maxWidth: .infinity, minHeight: 44)
                }
            }
            .padding()
        }
        .refreshable { clearBatch(); reload() }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if choosingBatch {
                HStack {
                    Text(AppLanguage.text("media.shelf.selected", defaultValue: "已选 \(checked.count)/\(LocalArchiveReader.MediaLookup.limit)"))
                        .font(.footnote.monospacedDigit()).foregroundStyle(.secondary)
                    Spacer()
                    Button {
                        inspectBatch(reader)
                    } label: {
                        Label(AppLanguage.text("查看媒体状态"), systemImage: "list.bullet.clipboard")
                            .frame(minHeight: 44)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(checked.isEmpty)
                }
                .padding(.horizontal).padding(.vertical, 7)
                .background(.regularMaterial)
            }
        }
    }

    private var filterBar: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 7) {
                ForEach(LocalArchiveReader.MediaFilter.allCases) { choice in
                    Button {
                        filter = choice
                    } label: {
                        Label(choice.title, systemImage: choice.symbol)
                            .font(.subheadline.weight(filter == choice ? .semibold : .regular))
                            .padding(.horizontal, 11)
                            .frame(minHeight: 44)
                            .foregroundStyle(filter == choice ? Color.teal : Color.primary)
                            .background(filter == choice ? Color.teal.opacity(0.14) : Color.secondary.opacity(0.10),
                                        in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(filter == choice ? .isSelected : [])
                }
            }
        }
        .scrollIndicators(.hidden)
        .accessibilityLabel(AppLanguage.text("媒体类型"))
    }

    @ViewBuilder private func entry(_ item: LocalArchiveReader.MediaItem, origin: (Chat, MessageKey),
                                    reader: LocalArchiveReader) -> some View {
        if choosingBatch {
            let selected = checked.contains(item.id)
            Button {
                if selected { checked.removeAll { $0 == item.id } }
                else if checked.count < LocalArchiveReader.MediaLookup.limit { checked.append(item.id) }
            } label: {
                tile(item, key: origin.1)
                    .overlay(alignment: .topTrailing) {
                        Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                            .font(.title3.weight(.semibold))
                            .foregroundStyle(selected ? Color.teal : Color.secondary)
                            .padding(5)
                            .background(.regularMaterial, in: Circle())
                            .padding(5)
                            .accessibilityHidden(true)
                    }
            }
            .buttonStyle(.plain)
            .disabled(!selected && checked.count >= LocalArchiveReader.MediaLookup.limit)
            .accessibilityAddTraits(selected ? .isSelected : [])
            .accessibilityHint(selected ? AppLanguage.text("从批量检查中移除") : AppLanguage.text("添加到批量检查"))
        } else if item.previewKind != nil {
            Button { inspect(item, reader: reader) } label: { tile(item, key: origin.1) }
                .buttonStyle(.plain)
                .accessibilityHint(AppLanguage.text("打开预览或下载选项"))
                .contextMenu {
                    Button {
                        guard permitted, self.reader === reader,
                              let current = reader.original(item.id), current.1 == origin.1 else { return }
                        jump = .init(chat: current.0, key: current.1)
                    } label: {
                        Label(AppLanguage.text("定位原消息"), systemImage: "scope")
                    }
                }
        } else {
            NavigationLink { destination(origin.0, origin.1) } label: { tile(item, key: origin.1) }
                .buttonStyle(.plain)
                .accessibilityHint(AppLanguage.text("定位原消息"))
        }
    }

    @ViewBuilder private func tile(_ item: LocalArchiveReader.MediaItem, key: MessageKey) -> some View {
        if grid {
            VStack(alignment: .leading, spacing: 5) {
                ZStack {
                    RoundedRectangle(cornerRadius: 11).fill(Color.teal.opacity(0.12))
                    if item.filter == .image, let thumb = workspace?.cachedConversationMediaImage(key, in: store) {
                        GeometryReader { proxy in
                            Image(decorative: thumb, scale: 1).resizable().scaledToFill()
                                .frame(width: proxy.size.width, height: proxy.size.height)
                                .clipped()
                        }
                        .clipShape(RoundedRectangle(cornerRadius: 11))
                    } else {
                        Image(systemName: item.filter.symbol).font(.title2).foregroundStyle(.teal)
                    }
                }
                .aspectRatio(1.2, contentMode: .fit)
                .accessibilityHidden(true)
                title(item)
            }
            .padding(8)
            .background(.background, in: RoundedRectangle(cornerRadius: 14))
            .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(.secondary.opacity(0.15)))
            .accessibilityElement(children: .combine)
        } else {
            HStack(spacing: 11) {
                Image(systemName: item.filter.symbol)
                    .foregroundStyle(.teal)
                    .frame(width: 40, height: 40)
                    .background(Color.teal.opacity(0.12), in: RoundedRectangle(cornerRadius: 11))
                    .accessibilityHidden(true)
                title(item)
                Spacer(minLength: 5)
                Image(systemName: "chevron.right").font(.caption.weight(.medium))
                    .foregroundStyle(.secondary).accessibilityHidden(true)
            }
            .padding(10)
            .background(.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 14))
            .accessibilityElement(children: .combine)
        }
    }

    private func title(_ item: LocalArchiveReader.MediaItem) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(verbatim: item.title).font(.subheadline.weight(.semibold)).lineLimit(grid ? 1 : 2)
            Text(item.date, format: .dateTime.month().day().hour().minute())
                .font(.caption).foregroundStyle(.secondary)
        }
        .foregroundStyle(.primary)
    }

    private func preview(_ selected: Selection, reader: LocalArchiveReader) -> some View {
        let origins = reader.visibleOrigins(items.map(\.id))
        let previews = items.filter { $0.previewKind != nil && origins[$0.id] != nil }
        let index = previews.firstIndex { $0.id == selected.item.id }
        return ArchiveAttachmentPreview(claim: selected.claim, store: store, workspace: workspace) {
            permitted && self.reader === reader && selection?.claim.id == selected.claim.id &&
                reader.permitsPreview(selected.claim)
        }
        .id(selected.claim.id)
        .safeAreaInset(edge: .bottom) {
            if permitted, let index, previews.count > 1 {
                HStack {
                    Button {
                        if index > 0 { inspect(previews[index - 1], reader: reader) }
                    } label: { Label(AppLanguage.text("上一项"), systemImage: "chevron.left") }
                    .disabled(index == 0)
                    Spacer()
                    Text("\(index + 1) / \(previews.count)").font(.caption).foregroundStyle(.secondary)
                    Spacer()
                    Button {
                        if index + 1 < previews.count { inspect(previews[index + 1], reader: reader) }
                    } label: { Label(AppLanguage.text("下一项"), systemImage: "chevron.right") }
                    .disabled(index + 1 == previews.count)
                }
                .padding(.horizontal)
                .frame(minHeight: 46)
                .background(.regularMaterial)
            }
        }
    }

    private func inspect(_ item: LocalArchiveReader.MediaItem, reader: LocalArchiveReader) {
        guard permitted, reader === self.reader, let claim = reader.preparePreview(item.id) else {
            error = AppLanguage.text("原消息已不可预览。")
            selection = nil
            reload()
            return
        }
        selection = .init(item: item, claim: claim)
    }

    private func inspectBatch(_ reader: LocalArchiveReader) {
        guard permitted, self.reader === reader, choosingBatch, !checked.isEmpty else { return }
        let selected = Set(checked)
        let titles = Dictionary(items.lazy.filter { selected.contains($0.id) }.map { ($0.id, $0.title) },
                                uniquingKeysWith: { first, _ in first })
        do {
            batch = .init(results: try reader.mediaBatch(checked), titles: titles)
            error = nil
        } catch {
            self.error = AppLanguage.text("媒体范围已变化，请重新选择。")
            clearBatch()
        }
    }

    private func batchReview(_ review: BatchReview) -> some View {
        NavigationStack {
            Group {
                if permitted, reader?.isAuthorized == true {
                    List {
                        Section {
                            LabeledContent(AppLanguage.text("检查项目"), value: AppLanguage.text("media.items.count", defaultValue: "\(review.results.count) 项"))
                            LabeledContent(AppLanguage.text("有已校验副本"), value: AppLanguage.text("media.items.count", defaultValue: "\(review.results.filter { $0.media?.state == .ready }.count) 项"))
                        } footer: {
                            Text(AppLanguage.text("只查询状态，不下载、保存或标记已读。「可下载」表示消息中有可用版本，不保证服务器仍保留文件。"))
                        }
                        Section(AppLanguage.text("逐项状态")) {
                            ForEach(review.results) { row in
                                VStack(alignment: .leading, spacing: 8) {
                                    HStack(alignment: .firstTextBaseline) {
                                        Text(verbatim: review.titles[row.messageId] ?? AppLanguage.text("媒体"))
                                            .font(.subheadline.weight(.semibold)).lineLimit(2)
                                        Spacer(minLength: 8)
                                        Text((row.media?.state ?? .unavailable).shelfTitle)
                                            .font(.footnote.weight(.medium))
                                            .foregroundStyle(row.media?.state == .ready ? Color.teal : .secondary)
                                    }
                                    ForEach(row.media?.copies ?? []) { copy in
                                        LabeledContent(copy.variant.shelfTitle, value: copy.state.shelfTitle)
                                            .font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                                .padding(.vertical, 3)
                            }
                        }
                    }
                } else {
                    ContentUnavailableView(AppLanguage.text("媒体状态已不可查看"), systemImage: "lock")
                }
            }
            .navigationTitle(AppLanguage.text("批量媒体状态"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button(AppLanguage.text("完成")) { batch = nil } }
            }
        }
        .privacySensitive()
    }

    private func clearBatch() {
        choosingBatch = false
        checked = []
        batch = nil
    }

    private func open() {
        guard permitted, reader == nil else { return }
        if let workspace {
            reader = workspace.localArchive(in: store, threads: [chat.id])
        } else {
            reader = LocalArchiveReader(store: store, threads: [chat.id]) { true }
        }
        if reader != nil { reload() }
    }

    private func reload(more: Bool = false) {
        guard permitted, let reader, reader.isAuthorized, !more || next != nil else { return }
        error = nil
        if !more { items = []; next = nil }
        do {
            let page = try reader.conversationMedia(in: chat.id, filter: filter, query: query,
                                                    cursor: more ? next : nil)
            items += page.items
            next = page.nextCursor
        } catch LocalArchiveReader.Issue.invalidQuery {
            next = nil
            error = AppLanguage.text("搜索词过长，请缩短后重试。")
        } catch {
            next = nil
            self.error = AppLanguage.text("媒体页已变化，请重新查看。")
        }
    }

    private func revoke() {
        clearBatch()
        selection = nil
        reader?.revoke()
        reader = nil
        items = []
        next = nil
        error = nil
    }
}

private extension LocalMediaStatus.State {
    var shelfTitle: String {
        switch self {
        case .ready: AppLanguage.text("本机已校验")
        case .verifying: AppLanguage.text("正在校验")
        case .downloading: AppLanguage.text("正在下载")
        case .queued: AppLanguage.text("排队中")
        case .offered: AppLanguage.text("可下载")
        case .unavailable: AppLanguage.text("暂不可用")
        case .connectionLimit: AppLanguage.text("已达本次下载额度")
        case .unsupported: AppLanguage.text("无可用版本")
        case .notAttachment: AppLanguage.text("无附件")
        case .recalled: AppLanguage.text("已撤回")
        }
    }
}

private extension LocalMediaStatus.Variant {
    var shelfTitle: String {
        switch self {
        case .file: AppLanguage.text("原文件")
        case .originalImage: AppLanguage.text("原图")
        case .standardImage: AppLanguage.text("标准图片")
        case .thumbnail: AppLanguage.text("缩略图")
        case .originalPreview: AppLanguage.text("原图预览")
        case .standardVideo: AppLanguage.text("标准视频")
        case .originalVideo: AppLanguage.text("原始视频")
        case .voice: AppLanguage.text("解码音频")
        case .voiceEncoded: AppLanguage.text("原始语音")
        case .sticker: AppLanguage.text("表情")
        case .stickerThumbnail: AppLanguage.text("表情缩略图")
        case .channels: AppLanguage.text("视频号视频")
        case .channelsCover: AppLanguage.text("视频号封面")
        }
    }
}

// MARK: - 微信 IPA 文件查看与类型视觉系统

struct WeChatFileTypeVisual {
    let color: Color
    let badgeText: String?
    let symbolName: String
    let typeDescription: String

    static func resolve(for fileName: String) -> WeChatFileTypeVisual {
        let ext = (fileName as NSString).pathExtension.lowercased()
        switch ext {
        case "pdf":
            return WeChatFileTypeVisual(
                color: Color(red: 0.878, green: 0.310, blue: 0.267),
                badgeText: "PDF",
                symbolName: "doc.richtext",
                typeDescription: "PDF 文档"
            )
        case "doc", "docx", "wps", "pages", "rtf":
            return WeChatFileTypeVisual(
                color: Color(red: 0.169, green: 0.490, blue: 0.914),
                badgeText: "W",
                symbolName: "doc.text",
                typeDescription: ext == "pages" ? "Pages 文稿" : "Word 文档"
            )
        case "xls", "xlsx", "et", "numbers", "csv":
            return WeChatFileTypeVisual(
                color: Color(red: 0.122, green: 0.639, blue: 0.357),
                badgeText: "X",
                symbolName: "tablecells",
                typeDescription: ext == "csv" ? "CSV 表格" : "Excel 表格"
            )
        case "ppt", "pptx", "dps", "key":
            return WeChatFileTypeVisual(
                color: Color(red: 0.910, green: 0.467, blue: 0.180),
                badgeText: "P",
                symbolName: "play.rectangle",
                typeDescription: ext == "key" ? "Keynote 演示" : "PPT 演示"
            )
        case "zip", "rar", "7z", "tar", "gz", "bz2", "xz":
            return WeChatFileTypeVisual(
                color: Color(red: 0.780, green: 0.545, blue: 0.212),
                badgeText: ext.uppercased(),
                symbolName: "doc.zipper",
                typeDescription: "压缩包"
            )
        case "txt", "md", "markdown", "log", "json", "xml", "yaml", "yml",
             "ini", "conf", "swift", "rs", "py", "js", "ts", "tsx", "jsx",
             "c", "cpp", "h", "hpp", "java", "kt", "go", "sh", "sql", "css",
             "html", "htm", "plist":
            let isCode = !["txt", "md", "markdown", "log"].contains(ext)
            return WeChatFileTypeVisual(
                color: Color(red: 0.361, green: 0.451, blue: 0.541),
                badgeText: isCode ? "</>" : "TXT",
                symbolName: isCode ? "chevron.left.forwardslash.chevron.right" : "doc.plaintext",
                typeDescription: isCode ? "\(ext.uppercased()) 代码/文本" : "纯文本文档"
            )
        case "mp3", "m4a", "wav", "aac", "flac", "caf", "amr", "ogg":
            return WeChatFileTypeVisual(
                color: Color(red: 0.357, green: 0.420, blue: 0.882),
                badgeText: nil,
                symbolName: "music.note",
                typeDescription: "音频文件"
            )
        case "mp4", "mov", "m4v", "3gp", "avi", "mkv":
            return WeChatFileTypeVisual(
                color: Color(red: 0.122, green: 0.620, blue: 0.702),
                badgeText: nil,
                symbolName: "play.fill",
                typeDescription: "视频文件"
            )
        case "jpg", "jpeg", "png", "gif", "webp", "heic", "bmp", "tiff", "tif":
            return WeChatFileTypeVisual(
                color: Color(red: 0.173, green: 0.659, blue: 0.498),
                badgeText: nil,
                symbolName: "photo.fill",
                typeDescription: "图片文件"
            )
        default:
            let short = ext.isEmpty ? nil : String(ext.uppercased().prefix(4))
            return WeChatFileTypeVisual(
                color: Color(red: 0.482, green: 0.529, blue: 0.580),
                badgeText: short,
                symbolName: "doc.fill",
                typeDescription: ext.isEmpty ? "未知类型" : "\(ext.uppercased()) 文件"
            )
        }
    }
}

struct WeChatFileIconBadge: View {
    let fileName: String
    var size: CGSize = CGSize(width: 42, height: 48)

    var body: some View {
        let visual = WeChatFileTypeVisual.resolve(for: fileName)
        let cornerFold = min(size.width, size.height) * 0.24
        let radius = max(5, min(size.width, size.height) * 0.12)
        ZStack {
            WeChatFoldedDocumentShape(cornerRadius: radius, foldSize: cornerFold)
                .fill(visual.color.gradient)
            WeChatFoldedDocumentCornerShape(foldSize: cornerFold)
                .fill(.white.opacity(0.32))
            VStack(spacing: 0) {
                Spacer(minLength: cornerFold * 0.75)
                if let badgeText = visual.badgeText, !badgeText.isEmpty {
                    let isSingleLetter = badgeText.count == 1
                    Text(badgeText)
                        .font(.system(
                            size: isSingleLetter
                                ? size.width * 0.44
                                : (badgeText.count >= 4 ? size.width * 0.21 : size.width * 0.26),
                            weight: .bold,
                            design: .rounded
                        ))
                        .foregroundStyle(.white)
                        .lineLimit(1)
                        .minimumScaleFactor(0.6)
                        .padding(.horizontal, 4)
                } else {
                    Image(systemName: visual.symbolName)
                        .font(.system(size: size.width * 0.36, weight: .semibold))
                        .foregroundStyle(.white)
                }
                Spacer(minLength: size.height * 0.14)
            }
        }
        .frame(width: size.width, height: size.height)
        .shadow(color: visual.color.opacity(0.20), radius: 3, y: 1.5)
        .accessibilityHidden(true)
    }
}

private struct WeChatFoldedDocumentShape: Shape {
    let cornerRadius: CGFloat
    let foldSize: CGFloat

    func path(in rect: CGRect) -> Path {
        var path = Path()
        let r = min(cornerRadius, min(rect.width, rect.height) * 0.25)
        let fold = min(foldSize, rect.width * 0.45)
        path.move(to: CGPoint(x: rect.minX + r, y: rect.minY))
        path.addLine(to: CGPoint(x: rect.maxX - fold, y: rect.minY))
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.minY + fold))
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.maxY - r))
        path.addQuadCurve(
            to: CGPoint(x: rect.maxX - r, y: rect.maxY),
            control: CGPoint(x: rect.maxX, y: rect.maxY)
        )
        path.addLine(to: CGPoint(x: rect.minX + r, y: rect.maxY))
        path.addQuadCurve(
            to: CGPoint(x: rect.minX, y: rect.maxY - r),
            control: CGPoint(x: rect.minX, y: rect.maxY)
        )
        path.addLine(to: CGPoint(x: rect.minX, y: rect.minY + r))
        path.addQuadCurve(
            to: CGPoint(x: rect.minX + r, y: rect.minY),
            control: CGPoint(x: rect.minX, y: rect.minY)
        )
        path.closeSubpath()
        return path
    }
}

private struct WeChatFoldedDocumentCornerShape: Shape {
    let foldSize: CGFloat

    func path(in rect: CGRect) -> Path {
        var path = Path()
        let fold = min(foldSize, rect.width * 0.45)
        path.move(to: CGPoint(x: rect.maxX - fold, y: rect.minY))
        path.addLine(to: CGPoint(x: rect.maxX - fold, y: rect.minY + fold))
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.minY + fold))
        path.closeSubpath()
        return path
    }
}

enum WeChatFilePreviewKind: Equatable {
    case pdf
    case text
    case office
    case image
    case audio
    case video
    case zip
    case unsupported

    static func classify(fileName: String) -> WeChatFilePreviewKind {
        let ext = (fileName as NSString).pathExtension.lowercased()
        switch ext {
        case "pdf":
            return .pdf
        case "txt", "md", "markdown", "log", "json", "xml", "yaml", "yml", "csv",
             "ini", "conf", "swift", "rs", "py", "js", "ts", "tsx", "jsx",
             "c", "cpp", "h", "hpp", "java", "kt", "go", "sh", "sql", "css",
             "html", "htm", "plist":
            return .text
        case "doc", "docx", "xls", "xlsx", "ppt", "pptx", "rtf",
             "pages", "numbers", "key", "wps", "et", "dps", "usdz":
            return .office
        case "jpg", "jpeg", "png", "gif", "webp", "heic", "bmp", "tiff", "tif":
            return .image
        case "mp3", "m4a", "wav", "aac", "flac", "caf", "ogg":
            return .audio
        case "mp4", "mov", "m4v", "3gp":
            return .video
        case "zip":
            return .zip
        default:
            return .unsupported
        }
    }
}

enum WeChatFloatingFileStore {
    private static var containerDir: URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("WeChatFloatingFiles", isDirectory: true)
    }

    private static func deterministicSlotName(for sourceURL: URL) -> String {
        let canonical = sourceURL.standardizedFileURL.resolvingSymlinksInPath().path
        var h1: UInt64 = 0xcbf2_9ce4_8422_2325
        var h2: UInt64 = 0x8422_2325_cbf2_9ce4
        for byte in canonical.utf8 {
            h1 ^= UInt64(byte)
            h1 &*= 0x0000_0100_0000_01b3
            h2 &*= 0x0000_0100_0000_01b3
            h2 ^= UInt64(byte)
        }
        return String(format: "%016llx%016llx", h1, h2)
    }

    @MainActor
    static func stageCopy(from sourceURL: URL, fileName: String) -> URL? {
        let fm = FileManager.default
        pruneOrphanedFolders()
        let safeBase = (fileName as NSString).lastPathComponent
        let cleanName = safeBase.isEmpty ? "file" : safeBase
        let slot = deterministicSlotName(for: sourceURL)
        let folder = containerDir.appendingPathComponent(slot, isDirectory: true)
        let dest = folder.appendingPathComponent(cleanName, isDirectory: false)
        do {
            try fm.createDirectory(at: folder, withIntermediateDirectories: true)
            if fm.fileExists(atPath: dest.path) {
                let srcSize = (try? fm.attributesOfItem(atPath: sourceURL.path)[.size] as? NSNumber)?.uint64Value
                let dstSize = (try? fm.attributesOfItem(atPath: dest.path)[.size] as? NSNumber)?.uint64Value
                if let srcSize, srcSize > 0, srcSize == dstSize {
                    try? fm.setAttributes([.modificationDate: Date()], ofItemAtPath: folder.path)
                    return dest
                }
                try fm.removeItem(at: dest)
            }
            try fm.copyItem(at: sourceURL, to: dest)
            return dest
        } catch {
            try? fm.removeItem(at: folder)
            return nil
        }
    }

    static func removeIfManaged(_ path: String?) {
        guard let path, !path.isEmpty else { return }
        let fm = FileManager.default
        let rootResolved = containerDir.standardizedFileURL.resolvingSymlinksInPath().path
        let folder = URL(fileURLWithPath: path).deletingLastPathComponent()
        let folderResolved = folder.standardizedFileURL.resolvingSymlinksInPath().path
        let parentResolved = folder.deletingLastPathComponent().standardizedFileURL.resolvingSymlinksInPath().path
        let prefix = rootResolved.hasSuffix("/") ? rootResolved : (rootResolved + "/")
        guard parentResolved == rootResolved, folderResolved.hasPrefix(prefix) else {
            return
        }
        try? fm.removeItem(atPath: folderResolved)
    }

    @MainActor
    static func pruneOrphanedFolders(maxAge: TimeInterval = 48 * 3600) {
        let fm = FileManager.default
        let root = containerDir
        guard let entries = try? fm.contentsOfDirectory(
            at: root,
            includingPropertiesForKeys: [.contentModificationDateKey, .creationDateKey],
            options: [.skipsHiddenFiles]
        ) else { return }
        let activeFolders = Set(
            FloatingTaskHub.shared.tasks
                .compactMap { $0.kind == .file ? $0.urlString : nil }
                .map { URL(fileURLWithPath: $0).deletingLastPathComponent().standardizedFileURL.resolvingSymlinksInPath().path }
        )
        let cutoff = Date().addingTimeInterval(-maxAge)
        for folder in entries {
            let resolved = folder.standardizedFileURL.resolvingSymlinksInPath().path
            if activeFolders.contains(resolved) { continue }
            let vals = try? folder.resourceValues(forKeys: [.contentModificationDateKey, .creationDateKey])
            let stamp = vals?.contentModificationDate ?? vals?.creationDate ?? .distantPast
            if stamp < cutoff {
                try? fm.removeItem(atPath: resolved)
            }
        }
    }
}

struct WeChatActivityShareSheet: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}

struct WeChatStandaloneExporter: UIViewControllerRepresentable {
    let exportURL: URL
    let completion: (Bool) -> Void

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let completion: (Bool) -> Void
        init(completion: @escaping (Bool) -> Void) { self.completion = completion }
        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            completion(!urls.isEmpty)
        }
        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { completion(false) }
    }

    func makeCoordinator() -> Coordinator { .init(completion: completion) }
    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forExporting: [exportURL], asCopy: true)
        picker.delegate = context.coordinator
        return picker
    }
    func updateUIViewController(_ picker: UIDocumentPickerViewController, context: Context) {}
}

@MainActor
struct WeChatFilePreviewContent: View {
    let fileURL: URL
    let fileName: String
    var byteCount: UInt64? = nil
    let onOpenExternal: () -> Void
    var onSaveToFiles: (() -> Void)? = nil

    var body: some View {
        switch WeChatFilePreviewKind.classify(fileName: fileName) {
        case .pdf:
            WeChatPDFPreviewView(fileURL: fileURL, fileName: fileName)
        case .text:
            WeChatTextCodePreviewView(fileURL: fileURL, fileName: fileName, onOpenExternal: onOpenExternal)
        case .office:
            WeChatQuickLookPreviewView(
                fileURL: fileURL,
                fileName: fileName,
                byteCount: byteCount,
                onOpenExternal: onOpenExternal,
                onSaveToFiles: onSaveToFiles
            )
        case .image:
            WeChatImageFilePreviewView(fileURL: fileURL, fileName: fileName)
        case .audio:
            WeChatAudioFilePreviewView(fileURL: fileURL, fileName: fileName, byteCount: byteCount)
        case .video:
            WeChatVideoFilePreviewView(fileURL: fileURL)
        case .zip:
            WeChatZipArchiveBrowserView(fileURL: fileURL, fileName: fileName, onOpenExternal: onOpenExternal)
        case .unsupported:
            WeChatUnsupportedFileView(
                fileName: fileName,
                byteCount: byteCount,
                onOpenExternal: onOpenExternal,
                onSaveToFiles: onSaveToFiles
            )
        }
    }
}

// MARK: - 1. PDF 原生预览（PDFKit + 页码指示 + 页内搜索）

@MainActor
private struct WeChatPDFPreviewView: View {
    let fileURL: URL
    let fileName: String

    @State private var currentPage = 1
    @State private var pageCount = 0
    @State private var showSearch = false
    @State private var searchText = ""
    @State private var searchResults: [PDFSelection] = []
    @State private var currentMatchIndex = 0
    @State private var activeSelection: PDFSelection?
    @State private var loadFailed = false
    @State private var document: PDFDocument?

    var body: some View {
        ZStack(alignment: .bottom) {
            if loadFailed {
                ContentUnavailableView(
                    AppLanguage.text("PDF 文件无法解析"),
                    systemImage: "doc.richtext",
                    description: Text(fileName)
                )
            } else if let document {
                VStack(spacing: 0) {
                    if showSearch {
                        HStack(spacing: 8) {
                            Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                            TextField(AppLanguage.text("搜索文档内容"), text: $searchText)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .submitLabel(.search)
                                .onSubmit { performSearch() }
                                .onChange(of: searchText) { _, _ in performSearch() }
                            if !searchResults.isEmpty {
                                Text("\(currentMatchIndex + 1)/\(searchResults.count)")
                                    .font(.caption.monospacedDigit())
                                    .foregroundStyle(.secondary)
                                Button { stepMatch(-1) } label: {
                                    Image(systemName: "chevron.up")
                                }
                                Button { stepMatch(1) } label: {
                                    Image(systemName: "chevron.down")
                                }
                            } else if !searchText.trimmingCharacters(in: .whitespaces).isEmpty {
                                Text(AppLanguage.text("无匹配"))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Button(AppLanguage.text("关闭")) {
                                showSearch = false
                                searchText = ""
                                searchResults = []
                                activeSelection = nil
                            }
                            .font(.subheadline)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(.bar)
                        Divider()
                    }
                    WeChatPDFKitRepresentable(
                        document: document,
                        highlights: searchResults,
                        activeSelection: activeSelection,
                        onPageChange: { page, total in
                            currentPage = page
                            pageCount = total
                        }
                    )
                }
            } else {
                ProgressView(AppLanguage.text("正在加载 PDF…"))
            }

            if pageCount > 0 && !loadFailed {
                HStack(spacing: 12) {
                    Text(AppLanguage.text("第 \(currentPage) / \(pageCount) 页"))
                        .font(.caption.monospacedDigit().weight(.medium))
                    if !showSearch {
                        Divider().frame(height: 12)
                        Button {
                            showSearch = true
                        } label: {
                            Label(AppLanguage.text("查找"), systemImage: "magnifyingglass")
                                .font(.caption.weight(.medium))
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 7)
                .background(.ultraThinMaterial, in: Capsule())
                .shadow(color: .black.opacity(0.12), radius: 6, y: 2)
                .padding(.bottom, 16)
            }
        }
        .task(id: fileURL) {
            loadFailed = false
            document = nil
            currentPage = 1
            pageCount = 0
            let url = fileURL
            let loaded: PDFDocument? = await Task.detached(priority: .userInitiated) {
                PDFDocument(url: url)
            }.value
            guard !Task.isCancelled else { return }
            if let loaded, loaded.pageCount > 0 {
                document = loaded
                pageCount = loaded.pageCount
                currentPage = 1
            } else {
                loadFailed = true
            }
        }
    }

    private func performSearch() {
        let query = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let document, !query.isEmpty else {
            searchResults = []
            currentMatchIndex = 0
            activeSelection = nil
            return
        }
        let matches = document.findString(query, withOptions: [.caseInsensitive])
        searchResults = matches
        currentMatchIndex = 0
        activeSelection = matches.first
    }

    private func stepMatch(_ delta: Int) {
        guard !searchResults.isEmpty else { return }
        let count = searchResults.count
        currentMatchIndex = (currentMatchIndex + delta + count) % count
        activeSelection = searchResults[currentMatchIndex]
    }
}

private struct WeChatPDFKitRepresentable: UIViewRepresentable {
    let document: PDFDocument
    let highlights: [PDFSelection]
    let activeSelection: PDFSelection?
    let onPageChange: (Int, Int) -> Void

    final class Coordinator: NSObject {
        let onPageChange: (Int, Int) -> Void
        weak var pdfView: PDFView?
        private var pageObserver: NSObjectProtocol?
        var lastSelectionID: ObjectIdentifier?

        init(onPageChange: @escaping (Int, Int) -> Void) {
            self.onPageChange = onPageChange
        }

        func attach(to view: PDFView) {
            pdfView = view
            pageObserver = NotificationCenter.default.addObserver(
                forName: .PDFViewPageChanged,
                object: view,
                queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated {
                    guard let self, let view = self.pdfView, let doc = view.document else { return }
                    let idx = view.currentPage.map { doc.index(for: $0) } ?? 0
                    self.onPageChange(idx + 1, doc.pageCount)
                }
            }
        }

        deinit {
            if let pageObserver {
                NotificationCenter.default.removeObserver(pageObserver)
            }
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(onPageChange: onPageChange) }

    func makeUIView(context: Context) -> PDFView {
        let view = PDFView()
        view.autoScales = true
        view.displayMode = .singlePageContinuous
        view.displayDirection = .vertical
        view.displaysPageBreaks = true
        view.backgroundColor = .systemGroupedBackground
        view.document = document
        context.coordinator.attach(to: view)
        return view
    }

    func updateUIView(_ view: PDFView, context: Context) {
        if view.document !== document {
            view.document = document
        }
        view.highlightedSelections = highlights.isEmpty ? nil : highlights
        if let activeSelection {
            let oid = ObjectIdentifier(activeSelection)
            if context.coordinator.lastSelectionID != oid {
                context.coordinator.lastSelectionID = oid
                view.setCurrentSelection(activeSelection, animate: true)
                view.go(to: activeSelection)
            }
        } else {
            context.coordinator.lastSelectionID = nil
            if highlights.isEmpty {
                view.clearSelection()
            }
        }
    }
}

// MARK: - 2. TXT / 代码文本预览（多编码识别 + 字号 + 换行 + 搜索）

@MainActor
private struct WeChatTextCodePreviewView: View {
    let fileURL: URL
    let fileName: String
    let onOpenExternal: () -> Void

    @State private var textContent: String?
    @State private var encodingName = "UTF-8"
    @State private var truncated = false
    @State private var loadError = false
    @State private var fontSize: CGFloat = 15
    @State private var wrapLines = true
    @State private var showSearch = false
    @State private var query = ""
    @State private var copiedToast = false

    private var isCodeStyle: Bool {
        let ext = (fileName as NSString).pathExtension.lowercased()
        return !["txt", "md", "markdown"].contains(ext)
    }

    private var filteredLines: [(offset: Int, text: String)]? {
        guard showSearch else { return nil }
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let textContent else { return nil }
        let lines = textContent.components(separatedBy: .newlines)
        return lines.enumerated().compactMap { idx, line in
            line.localizedCaseInsensitiveContains(trimmed) ? (idx + 1, line) : nil
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            if let textContent {
                HStack(spacing: 10) {
                    Text(encodingName)
                        .font(.caption2.monospaced())
                        .padding(.horizontal, 6)
                        .padding(.vertical, 3)
                        .background(Color.secondary.opacity(0.14), in: Capsule())

                    Spacer(minLength: 4)

                    Button {
                        showSearch.toggle()
                        if !showSearch { query = "" }
                    } label: {
                        Image(systemName: showSearch ? "magnifyingglass.circle.fill" : "magnifyingglass")
                    }
                    .buttonStyle(.borderless)

                    Button { fontSize = max(11, fontSize - 2) } label: {
                        Text("A-").font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.borderless)
                    .disabled(fontSize <= 11)

                    Button { fontSize = min(24, fontSize + 2) } label: {
                        Text("A+").font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.borderless)
                    .disabled(fontSize >= 24)

                    Button { wrapLines.toggle() } label: {
                        Image(systemName: wrapLines ? "text.alignleft" : "arrow.right.to.line")
                    }
                    .buttonStyle(.borderless)
                    .help(AppLanguage.text("切换自动换行"))

                    Button {
                        UIPasteboard.general.string = textContent
                        copiedToast = true
                        Task {
                            try? await Task.sleep(for: .seconds(1.5))
                            copiedToast = false
                        }
                    } label: {
                        Image(systemName: copiedToast ? "checkmark" : "doc.on.doc")
                    }
                    .buttonStyle(.borderless)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(.bar)
                Divider()

                if showSearch {
                    HStack(spacing: 8) {
                        TextField(AppLanguage.text("按关键字筛选文本行"), text: $query)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        if let matches = filteredLines {
                            Text("\(matches.count) 行")
                                .font(.caption.monospacedDigit())
                                .foregroundStyle(.secondary)
                        }
                        if !query.isEmpty {
                            Button { query = "" } label: {
                                Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(Color(.secondarySystemBackground))
                    Divider()
                }

                if truncated {
                    HStack(spacing: 8) {
                        Image(systemName: "info.circle").foregroundStyle(.orange)
                        Text(AppLanguage.text("文件较大，仅预览前 4 MB 内容"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Spacer()
                        Button(AppLanguage.text("其他应用打开")) { onOpenExternal() }
                            .font(.caption.weight(.semibold))
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 6)
                    .background(Color.orange.opacity(0.08))
                    Divider()
                }

                if let matches = filteredLines {
                    if matches.isEmpty {
                        ContentUnavailableView(AppLanguage.text("没有匹配的文本行"), systemImage: "text.magnifyingglass")
                    } else {
                        List(matches, id: \.offset) { item in
                            VStack(alignment: .leading, spacing: 2) {
                                Text("L\(item.offset)")
                                    .font(.caption2.monospacedDigit())
                                    .foregroundStyle(.secondary)
                                Text(item.text)
                                    .font(.system(size: fontSize, design: isCodeStyle ? .monospaced : .default))
                                    .textSelection(.enabled)
                            }
                            .padding(.vertical, 2)
                        }
                        .listStyle(.plain)
                    }
                } else {
                    ScrollView(wrapLines ? [.vertical] : [.vertical, .horizontal]) {
                        Text(textContent)
                            .font(.system(size: fontSize, design: isCodeStyle ? .monospaced : .default))
                            .lineSpacing(4)
                            .textSelection(.enabled)
                            .frame(maxWidth: wrapLines ? .infinity : nil, alignment: .leading)
                            .padding(14)
                    }
                }
            } else if loadError {
                WeChatUnsupportedFileView(
                    fileName: fileName,
                    byteCount: nil,
                    onOpenExternal: onOpenExternal,
                    onSaveToFiles: nil
                )
            } else {
                ProgressView(AppLanguage.text("正在读取文本…"))
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .task(id: fileURL) {
            loadError = false
            textContent = nil
            truncated = false
            let url = fileURL
            let decoded: (text: String, encoding: String, truncated: Bool)? = await Task.detached(priority: .userInitiated) {
                let cap = 4 * 1024 * 1024
                guard let handle = try? FileHandle(forReadingFrom: url) else { return nil }
                defer { try? handle.close() }
                let totalSize = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.intValue ?? 0
                guard let data = try? handle.read(upToCount: cap) else { return nil }
                let isTruncated = totalSize > cap
                if data.isEmpty { return ("", "UTF-8", false) }
                let gb18030 = String.Encoding(
                    rawValue: CFStringConvertEncodingToNSStringEncoding(
                        CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue)
                    )
                )
                let candidates: [(String.Encoding, String)] = [
                    (.utf8, "UTF-8"),
                    (.utf16, "UTF-16"),
                    (gb18030, "GB18030"),
                    (.utf16LittleEndian, "UTF-16LE"),
                    (.utf16BigEndian, "UTF-16BE"),
                    (.isoLatin1, "Latin-1"),
                ]
                for (enc, label) in candidates {
                    if let s = String(data: data, encoding: enc) {
                        return (s, label, isTruncated)
                    }
                }
                return nil
            }.value
            guard !Task.isCancelled else { return }
            if let decoded {
                textContent = decoded.text
                encodingName = decoded.encoding
                truncated = decoded.truncated
            } else {
                loadError = true
            }
        }
    }
}

// MARK: - 3. Office / iWork 预览（QuickLook + .wps/.dps/.et 兼容映射）

@MainActor
private struct WeChatQuickLookPreviewView: View {
    let fileURL: URL
    let fileName: String
    let byteCount: UInt64?
    let onOpenExternal: () -> Void
    let onSaveToFiles: (() -> Void)?

    @State private var resolvedURL: URL?
    @State private var tempAliasURL: URL?
    @State private var canQuickLook = false

    var body: some View {
        Group {
            if let resolvedURL {
                if canQuickLook {
                    WeChatQuickLookRepresentable(url: resolvedURL)
                } else {
                    WeChatUnsupportedFileView(
                        fileName: fileName,
                        byteCount: byteCount,
                        onOpenExternal: onOpenExternal,
                        onSaveToFiles: onSaveToFiles
                    )
                }
            } else {
                ProgressView(AppLanguage.text("正在加载文档…"))
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .onAppear { preparePreviewURL() }
        .onDisappear { cleanupAlias() }
    }

    private func preparePreviewURL() {
        cleanupAlias()
        let ext = (fileName as NSString).pathExtension.lowercased()
        let mappedExt: String? = switch ext {
        case "wps": "doc"
        case "dps": "ppt"
        case "et": "xls"
        default: nil
        }
        if let mappedExt {
            let base = ((fileName as NSString).deletingPathExtension as NSString).lastPathComponent
            let cleanBase = base.isEmpty ? "preview" : base
            let dir = FileManager.default.temporaryDirectory
                .appendingPathComponent("WeChatQL-\(UUID().uuidString)", isDirectory: true)
            let alias = dir.appendingPathComponent("\(cleanBase).\(mappedExt)", isDirectory: false)
            do {
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                try FileManager.default.copyItem(at: fileURL, to: alias)
                tempAliasURL = dir
                resolvedURL = alias
                canQuickLook = QLPreviewController.canPreview(alias as NSURL)
                return
            } catch {
                try? FileManager.default.removeItem(at: dir)
            }
        }
        resolvedURL = fileURL
        canQuickLook = QLPreviewController.canPreview(fileURL as NSURL)
    }

    private func cleanupAlias() {
        if let tempAliasURL {
            try? FileManager.default.removeItem(at: tempAliasURL)
            self.tempAliasURL = nil
        }
    }
}

private struct WeChatQuickLookRepresentable: UIViewControllerRepresentable {
    let url: URL

    final class Coordinator: NSObject, QLPreviewControllerDataSource {
        let url: URL
        init(url: URL) { self.url = url }
        func numberOfPreviewItems(in controller: QLPreviewController) -> Int { 1 }
        func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> any QLPreviewItem {
            url as NSURL
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(url: url) }

    func makeUIViewController(context: Context) -> QLPreviewController {
        let controller = QLPreviewController()
        controller.dataSource = context.coordinator
        return controller
    }

    func updateUIViewController(_ controller: QLPreviewController, context: Context) {}
}

// MARK: - 4. 图片文件预览（双指缩放 + 保存到相册 + 识别二维码）

private final class WeChatPhotoAlbumSaveHelper: NSObject {
    private let completion: (Bool) -> Void

    init(completion: @escaping (Bool) -> Void) {
        self.completion = completion
    }

    @objc func image(_ image: UIImage, didFinishSavingWithError error: Error?, contextInfo: UnsafeMutableRawPointer?) {
        let ok = error == nil
        let cb = completion
        DispatchQueue.main.async { cb(ok) }
    }
}

@MainActor
private struct WeChatImageFilePreviewView: View {
    let fileURL: URL
    let fileName: String

    @State private var image: UIImage?
    @State private var loadFailed = false
    @State private var zoom: CGFloat = 1
    @GestureState private var pinch: CGFloat = 1
    @State private var qrResults: [String] = []
    @State private var showQRSheet = false
    @State private var noticeText: String?
    @State private var saveHelper: WeChatPhotoAlbumSaveHelper?

    var body: some View {
        ZStack(alignment: .bottom) {
            Color.black.ignoresSafeArea(edges: .bottom)
            if let image {
                GeometryReader { proxy in
                    let effectiveZoom = min(max(zoom * pinch, 1), 5)
                    ScrollView([.vertical, .horizontal]) {
                        Image(uiImage: image)
                            .resizable()
                            .aspectRatio(contentMode: .fit)
                            .frame(
                                width: proxy.size.width * effectiveZoom,
                                height: proxy.size.height * effectiveZoom
                            )
                            .contentShape(Rectangle())
                            .onTapGesture(count: 2) {
                                withAnimation(.easeInOut(duration: 0.22)) {
                                    zoom = zoom > 1.2 ? 1.0 : 2.5
                                }
                            }
                            .gesture(
                                MagnificationGesture()
                                    .updating($pinch) { val, state, _ in state = val }
                                    .onEnded { scale in
                                        zoom = min(max(zoom * scale, 1), 5)
                                    }
                            )
                    }
                    .scrollDisabled(effectiveZoom <= 1.02)
                }

                HStack(spacing: 14) {
                    Button {
                        saveToPhotos(image)
                    } label: {
                        Label(AppLanguage.text("保存图片"), systemImage: "square.and.arrow.down")
                            .font(.caption.weight(.medium))
                    }
                    .buttonStyle(.plain)

                    Divider().frame(height: 14)

                    Button {
                        detectQRCode(in: image)
                    } label: {
                        Label(AppLanguage.text("识别二维码"), systemImage: "qrcode.viewfinder")
                            .font(.caption.weight(.medium))
                    }
                    .buttonStyle(.plain)
                }
                .foregroundStyle(.white)
                .padding(.horizontal, 16)
                .padding(.vertical, 9)
                .background(.ultraThinMaterial.opacity(0.9), in: Capsule())
                .environment(\.colorScheme, .dark)
                .padding(.bottom, 18)
            } else if loadFailed {
                ContentUnavailableView(
                    AppLanguage.text("无法加载图片"),
                    systemImage: "photo",
                    description: Text(fileName)
                )
                .foregroundStyle(.white)
            } else {
                ProgressView()
                    .tint(.white)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }

            if let noticeText {
                Text(noticeText)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(Color.black.opacity(0.75), in: Capsule())
                    .padding(.bottom, 64)
            }
        }
        .task(id: fileURL) {
            loadFailed = false
            image = nil
            let url = fileURL
            let loaded: UIImage? = await Task.detached(priority: .userInitiated) {
                UIImage(contentsOfFile: url.path)
            }.value
            guard !Task.isCancelled else { return }
            if let loaded { image = loaded } else { loadFailed = true }
        }
        .sheet(isPresented: $showQRSheet) {
            NavigationStack {
                List(qrResults, id: \.self) { payload in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(payload)
                            .font(.body)
                            .textSelection(.enabled)
                        HStack(spacing: 12) {
                            Button(AppLanguage.text("复制内容")) {
                                UIPasteboard.general.string = payload
                                showQRSheet = false
                                showNotice(AppLanguage.text("已复制二维码内容"))
                            }
                            .buttonStyle(.bordered)
                            if let url = URL(string: payload),
                               let scheme = url.scheme?.lowercased(),
                               scheme == "http" || scheme == "https" {
                                Link(AppLanguage.text("打开链接"), destination: url)
                                    .buttonStyle(.borderedProminent)
                            }
                        }
                    }
                    .padding(.vertical, 4)
                }
                .navigationTitle(AppLanguage.text("识别结果"))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(AppLanguage.text("关闭")) { showQRSheet = false }
                    }
                }
            }
        }
    }

    private func saveToPhotos(_ uiImage: UIImage) {
        let helper = WeChatPhotoAlbumSaveHelper { ok in
            self.saveHelper = nil
            showNotice(ok ? AppLanguage.text("已保存到相册") : AppLanguage.text("保存相册失败，请检查相册权限"))
        }
        saveHelper = helper
        UIImageWriteToSavedPhotosAlbum(
            uiImage,
            helper,
            #selector(WeChatPhotoAlbumSaveHelper.image(_:didFinishSavingWithError:contextInfo:)),
            nil
        )
    }

    private func detectQRCode(in uiImage: UIImage) {
        guard let cgImage = uiImage.cgImage else {
            showNotice(AppLanguage.text("未识别到二维码"))
            return
        }
        Task.detached(priority: .userInitiated) {
            let request = VNDetectBarcodesRequest()
            let handler = VNImageRequestHandler(cgImage: cgImage, options: [:])
            try? handler.perform([request])
            let payloads = (request.results ?? []).compactMap(\.payloadStringValue)
            await MainActor.run {
                if payloads.isEmpty {
                    showNotice(AppLanguage.text("未发现图中二维码"))
                } else {
                    qrResults = payloads
                    showQRSheet = true
                }
            }
        }
    }

    private func showNotice(_ text: String) {
        noticeText = text
        Task {
            try? await Task.sleep(for: .seconds(1.8))
            if noticeText == text { noticeText = nil }
        }
    }
}

// MARK: - 5. 音频文件预览（AVPlayer + 进度条 + 倍速）

@MainActor
private struct WeChatAudioFilePreviewView: View {
    let fileURL: URL
    let fileName: String
    let byteCount: UInt64?

    @State private var player: AVPlayer?
    @State private var timeObserver: Any?
    @State private var isPlaying = false
    @State private var currentTime: Double = 0
    @State private var duration: Double = 0
    @State private var playbackRate: Float = 1.0
    @State private var isDragging = false

    private let rates: [Float] = [1.0, 1.5, 2.0]

    var body: some View {
        VStack(spacing: 22) {
            Spacer()
            WeChatFileIconBadge(fileName: fileName, size: CGSize(width: 78, height: 90))
            VStack(spacing: 6) {
                Text(fileName)
                    .font(.headline)
                    .multilineTextAlignment(.center)
                    .lineLimit(3)
                    .padding(.horizontal, 28)
                if let byteCount {
                    Text(ByteCountFormatter.string(fromByteCount: Int64(byteCount), countStyle: .file))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }

            VStack(spacing: 10) {
                Slider(
                    value: Binding(
                        get: { currentTime },
                        set: { newVal in
                            currentTime = newVal
                            isDragging = true
                        }
                    ),
                    in: 0...max(duration, 1),
                    onEditingChanged: { editing in
                        isDragging = editing
                        if !editing {
                            player?.seek(to: CMTime(seconds: currentTime, preferredTimescale: 600))
                        }
                    }
                )
                .tint(Color(red: 0.027, green: 0.757, blue: 0.376))

                HStack {
                    Text(formatTime(currentTime))
                    Spacer()
                    Text(formatTime(duration))
                }
                .font(.caption.monospacedDigit())
                .foregroundStyle(.secondary)
            }
            .padding(.horizontal, 28)

            HStack(spacing: 32) {
                Button {
                    let idx = rates.firstIndex(of: playbackRate) ?? 0
                    let next = rates[(idx + 1) % rates.count]
                    playbackRate = next
                    if isPlaying { player?.rate = next }
                } label: {
                    Text(String(format: "%.1fx", playbackRate))
                        .font(.subheadline.monospacedDigit().weight(.semibold))
                        .frame(width: 52, height: 34)
                        .background(Color.secondary.opacity(0.14), in: Capsule())
                }
                .buttonStyle(.plain)

                Button {
                    togglePlayback()
                } label: {
                    Image(systemName: isPlaying ? "pause.circle.fill" : "play.circle.fill")
                        .font(.system(size: 62))
                        .foregroundStyle(Color(red: 0.027, green: 0.757, blue: 0.376))
                }
                .buttonStyle(.plain)

                Button {
                    player?.seek(to: .zero)
                    currentTime = 0
                } label: {
                    Image(systemName: "backward.end.fill")
                        .font(.title3)
                        .frame(width: 52, height: 34)
                }
                .buttonStyle(.plain)
            }
            Spacer()
        }
        .onAppear { setupPlayer() }
        .onDisappear { teardownPlayer() }
    }

    private func setupPlayer() {
        teardownPlayer()
        let item = AVPlayerItem(url: fileURL)
        let avPlayer = AVPlayer(playerItem: item)
        player = avPlayer
        Task {
            if let dur = try? await item.asset.load(.duration), dur.seconds.isFinite, dur.seconds > 0 {
                await MainActor.run { duration = dur.seconds }
            }
        }
        timeObserver = avPlayer.addPeriodicTimeObserver(
            forInterval: CMTime(seconds: 0.25, preferredTimescale: 600),
            queue: .main
        ) { [weak avPlayer] time in
            MainActor.assumeIsolated {
                guard let avPlayer else { return }
                if !isDragging {
                    currentTime = max(0, time.seconds)
                }
                if duration <= 0, let d = avPlayer.currentItem?.duration.seconds, d.isFinite, d > 0 {
                    duration = d
                }
                if duration > 0, currentTime >= duration - 0.15, avPlayer.rate == 0 {
                    isPlaying = false
                }
            }
        }
    }

    private func togglePlayback() {
        guard let player else { return }
        if isPlaying {
            player.pause()
            isPlaying = false
        } else {
            if duration > 0 && currentTime >= duration - 0.2 {
                player.seek(to: .zero)
                currentTime = 0
            }
            player.rate = playbackRate
            isPlaying = true
        }
    }

    private func teardownPlayer() {
        player?.pause()
        if let observer = timeObserver, let player {
            player.removeTimeObserver(observer)
        }
        timeObserver = nil
        player = nil
        isPlaying = false
    }

    private func formatTime(_ seconds: Double) -> String {
        guard seconds.isFinite && seconds >= 0 else { return "00:00" }
        let total = Int(seconds)
        return String(format: "%02d:%02d", total / 60, total % 60)
    }
}

// MARK: - 6. 视频文件预览（AVPlayer）

@MainActor
private struct WeChatVideoFilePreviewView: View {
    let fileURL: URL
    @State private var player: AVPlayer?

    var body: some View {
        Group {
            if let player {
                VideoPlayer(player: player)
            } else {
                ProgressView()
            }
        }
        .onAppear {
            let p = AVPlayer(url: fileURL)
            p.allowsExternalPlayback = false
            player = p
        }
        .onDisappear {
            player?.pause()
            player = nil
        }
    }
}

// MARK: - 7. ZIP 压缩包目录解析与嵌套预览（Stored + Deflate）

private struct WeChatZipEntry: Identifiable, Hashable {
    var id: String { fullPath }
    let fullPath: String
    let fileName: String
    let isDirectory: Bool
    let compressionMethod: UInt16
    let compressedSize: UInt32
    let uncompressedSize: UInt32
    let localHeaderOffset: UInt32
}

private enum WeChatZipArchiveReader {
    static let maxEntries = 2_000
    static let maxExtractBytes: UInt32 = 32 * 1024 * 1024

    static func listEntries(at url: URL) throws -> [WeChatZipEntry] {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        let fileSize = try handle.seekToEnd()
        guard fileSize >= 22 else { throw NSError(domain: "WeChatZip", code: 1) }

        let tailLen = UInt64(min(fileSize, 65_557))
        let tailOffset = fileSize - tailLen
        try handle.seek(toOffset: tailOffset)
        guard let tailData = try handle.read(upToCount: Int(tailLen)), tailData.count >= 22 else {
            throw NSError(domain: "WeChatZip", code: 2)
        }

        var eocdLocalOffset: Int?
        for i in stride(from: tailData.count - 22, through: 0, by: -1) {
            if tailData[i] == 0x50, tailData[i + 1] == 0x4b, tailData[i + 2] == 0x05, tailData[i + 3] == 0x06 {
                let commentLen = Int(readUInt16(tailData, i + 20))
                if i + 22 + commentLen <= tailData.count {
                    eocdLocalOffset = i
                    break
                }
            }
        }
        guard let eocdIdx = eocdLocalOffset else {
            throw NSError(domain: "WeChatZip", code: 3)
        }

        let totalEntries = Int(readUInt16(tailData, eocdIdx + 10))
        let cdSize = UInt64(readUInt32(tailData, eocdIdx + 12))
        let cdOffset = UInt64(readUInt32(tailData, eocdIdx + 16))
        guard cdOffset != 0xFFFF_FFFF, cdSize > 0, cdSize <= 16 * 1024 * 1024,
              cdOffset + cdSize <= fileSize else {
            throw NSError(domain: "WeChatZip", code: 4)
        }

        try handle.seek(toOffset: cdOffset)
        guard let cdData = try handle.read(upToCount: Int(cdSize)), cdData.count == Int(cdSize) else {
            throw NSError(domain: "WeChatZip", code: 5)
        }

        let gb18030 = String.Encoding(
            rawValue: CFStringConvertEncodingToNSStringEncoding(
                CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue)
            )
        )

        var entries: [WeChatZipEntry] = []
        var cursor = 0
        let countLimit = min(totalEntries, maxEntries)
        while cursor + 46 <= cdData.count && entries.count < countLimit {
            guard cdData[cursor] == 0x50, cdData[cursor + 1] == 0x4b,
                  cdData[cursor + 2] == 0x01, cdData[cursor + 3] == 0x02 else {
                break
            }
            let flags = readUInt16(cdData, cursor + 8)
            let method = readUInt16(cdData, cursor + 10)
            let compSize = readUInt32(cdData, cursor + 20)
            let uncompSize = readUInt32(cdData, cursor + 24)
            let nameLen = Int(readUInt16(cdData, cursor + 28))
            let extraLen = Int(readUInt16(cdData, cursor + 30))
            let commentLen = Int(readUInt16(cdData, cursor + 32))
            let localOffset = readUInt32(cdData, cursor + 42)
            let headerEnd = cursor + 46
            let nextRecord = headerEnd + nameLen + extraLen + commentLen
            guard nextRecord <= cdData.count else { break }

            let nameData = cdData.subdata(in: headerEnd..<(headerEnd + nameLen))
            cursor = nextRecord

            let useUTF8 = (flags & 0x0800) != 0
            let rawName = (useUTF8 ? String(data: nameData, encoding: .utf8) : nil)
                ?? String(data: nameData, encoding: .utf8)
                ?? String(data: nameData, encoding: gb18030)
                ?? String(decoding: nameData, as: UTF8.self)

            let normalized = rawName.replacingOccurrences(of: "\\", with: "/")
            let isDir = normalized.hasSuffix("/")
            let components = normalized.split(separator: "/").map(String.init)
            if components.isEmpty || components.contains("..") || normalized.hasPrefix("/") ||
                components.first == "__MACOSX" || components.last?.hasPrefix("._") == true {
                continue
            }
            if isDir { continue }

            let cleanPath = components.joined(separator: "/")
            let fileName = components.last ?? cleanPath
            entries.append(
                WeChatZipEntry(
                    fullPath: cleanPath,
                    fileName: fileName,
                    isDirectory: false,
                    compressionMethod: method,
                    compressedSize: compSize,
                    uncompressedSize: uncompSize,
                    localHeaderOffset: localOffset
                )
            )
        }
        return entries
    }

    static func extract(_ entry: WeChatZipEntry, from archiveURL: URL, to directory: URL) throws -> URL {
        guard !entry.isDirectory,
              entry.uncompressedSize <= maxExtractBytes,
              entry.compressedSize <= maxExtractBytes else {
            throw NSError(domain: "WeChatZip", code: 10)
        }
        let handle = try FileHandle(forReadingFrom: archiveURL)
        defer { try? handle.close() }
        let fileSize = try handle.seekToEnd()
        let offset = UInt64(entry.localHeaderOffset)
        guard offset + 30 <= fileSize else { throw NSError(domain: "WeChatZip", code: 11) }
        try handle.seek(toOffset: offset)
        guard let localHdr = try handle.read(upToCount: 30), localHdr.count == 30,
              localHdr[0] == 0x50, localHdr[1] == 0x4b, localHdr[2] == 0x03, localHdr[3] == 0x04 else {
            throw NSError(domain: "WeChatZip", code: 12)
        }
        let nameLen = UInt64(readUInt16(localHdr, 26))
        let extraLen = UInt64(readUInt16(localHdr, 28))
        let dataOffset = offset + 30 + nameLen + extraLen
        guard dataOffset + UInt64(entry.compressedSize) <= fileSize else {
            throw NSError(domain: "WeChatZip", code: 13)
        }
        try handle.seek(toOffset: dataOffset)
        let compressedData: Data
        if entry.compressedSize == 0 {
            compressedData = Data()
        } else {
            guard let chunk = try handle.read(upToCount: Int(entry.compressedSize)),
                  chunk.count == Int(entry.compressedSize) else {
                throw NSError(domain: "WeChatZip", code: 14)
            }
            compressedData = chunk
        }

        let outputData: Data
        switch entry.compressionMethod {
        case 0:
            guard compressedData.count == Int(entry.uncompressedSize) else {
                throw NSError(domain: "WeChatZip", code: 15)
            }
            outputData = compressedData
        case 8:
            let expected = Int(entry.uncompressedSize)
            if expected == 0 {
                outputData = Data()
            } else {
                var dst = Data(count: expected + 1)
                let decodedCount: Int = dst.withUnsafeMutableBytes { dstBuf in
                    compressedData.withUnsafeBytes { srcBuf in
                        guard let dstPtr = dstBuf.bindMemory(to: UInt8.self).baseAddress,
                              let srcPtr = srcBuf.bindMemory(to: UInt8.self).baseAddress else {
                            return 0
                        }
                        return compression_decode_buffer(
                            dstPtr,
                            expected + 1,
                            srcPtr,
                            compressedData.count,
                            nil,
                            COMPRESSION_ZLIB
                        )
                    }
                }
                guard decodedCount == expected else {
                    throw NSError(domain: "WeChatZip", code: 16)
                }
                dst.count = decodedCount
                outputData = dst
            }
        default:
            throw NSError(domain: "WeChatZip", code: 17)
        }

        let safeName = (entry.fileName as NSString).lastPathComponent
        let dest = directory.appendingPathComponent("\(UUID().uuidString)-\(safeName)", isDirectory: false)
        try outputData.write(to: dest, options: .atomic)
        return dest
    }

    private static func readUInt16(_ data: Data, _ offset: Int) -> UInt16 {
        UInt16(data[offset]) | (UInt16(data[offset + 1]) << 8)
    }

    private static func readUInt32(_ data: Data, _ offset: Int) -> UInt32 {
        UInt32(data[offset])
            | (UInt32(data[offset + 1]) << 8)
            | (UInt32(data[offset + 2]) << 16)
            | (UInt32(data[offset + 3]) << 24)
    }
}

@MainActor
private struct WeChatZipArchiveBrowserView: View {
    let fileURL: URL
    let fileName: String
    let onOpenExternal: () -> Void

    private struct ExtractedPreview: Identifiable {
        let id = UUID()
        let url: URL
        let name: String
        let bytes: UInt64
    }

    @State private var entries: [WeChatZipEntry] = []
    @State private var loading = true
    @State private var loadError = false
    @State private var query = ""
    @State private var extractDir: URL?
    @State private var selectedPreview: ExtractedPreview?
    @State private var extractError: String?

    private var filteredEntries: [WeChatZipEntry] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return entries }
        return entries.filter { $0.fullPath.localizedCaseInsensitiveContains(trimmed) }
    }

    var body: some View {
        Group {
            if loading {
                ProgressView(AppLanguage.text("正在解析压缩包…"))
            } else if loadError {
                WeChatUnsupportedFileView(
                    fileName: fileName,
                    byteCount: nil,
                    onOpenExternal: onOpenExternal,
                    onSaveToFiles: nil
                )
            } else if entries.isEmpty {
                ContentUnavailableView(AppLanguage.text("压缩包内暂无可预览文件"), systemImage: "doc.zipper")
            } else {
                VStack(spacing: 0) {
                    HStack(spacing: 8) {
                        Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                        TextField(AppLanguage.text("搜索压缩包内文件"), text: $query)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Text("\(filteredEntries.count) 项")
                            .font(.caption.monospacedDigit())
                            .foregroundStyle(.secondary)
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(.bar)
                    Divider()

                    List(filteredEntries) { entry in
                        Button {
                            openEntry(entry)
                        } label: {
                            HStack(spacing: 12) {
                                WeChatFileIconBadge(
                                    fileName: entry.fileName,
                                    size: CGSize(width: 34, height: 40)
                                )
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(entry.fileName)
                                        .font(.subheadline.weight(.medium))
                                        .foregroundStyle(.primary)
                                        .lineLimit(1)
                                        .truncationMode(.middle)
                                    let sizeStr = ByteCountFormatter.string(
                                        fromByteCount: Int64(entry.uncompressedSize),
                                        countStyle: .file
                                    )
                                    let dirPart = (entry.fullPath as NSString).deletingLastPathComponent
                                    let subtitle = dirPart.isEmpty ? sizeStr : "\(sizeStr) · \(dirPart)"
                                    Text(subtitle)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                        .truncationMode(.middle)
                                }
                                Spacer()
                                Image(systemName: "chevron.right")
                                    .font(.caption)
                                    .foregroundStyle(.tertiary)
                            }
                            .padding(.vertical, 2)
                        }
                        .buttonStyle(.plain)
                    }
                    .listStyle(.plain)
                }
            }
        }
        .task(id: fileURL) {
            loading = true
            loadError = false
            let url = fileURL
            let result: [WeChatZipEntry]? = await Task.detached(priority: .userInitiated) {
                try? WeChatZipArchiveReader.listEntries(at: url)
            }.value
            guard !Task.isCancelled else { return }
            if let result {
                entries = result
            } else {
                loadError = true
            }
            loading = false
        }
        .onDisappear { cleanupTemp() }
        .sheet(item: $selectedPreview) { preview in
            WeChatStandaloneFileViewerSheet(
                fileURL: preview.url,
                displayName: preview.name,
                sizeLabel: ByteCountFormatter.string(fromByteCount: Int64(preview.bytes), countStyle: .file),
                allowMinimize: false
            )
        }
        .alert(
            AppLanguage.text("无法打开压缩包内文件"),
            isPresented: Binding(get: { extractError != nil }, set: { if !$0 { extractError = nil } })
        ) {
            Button(AppLanguage.text("好"), role: .cancel) { extractError = nil }
        } message: {
            Text(extractError ?? "")
        }
    }

    private func openEntry(_ entry: WeChatZipEntry) {
        if entry.compressionMethod != 0 && entry.compressionMethod != 8 {
            extractError = AppLanguage.text("该条目使用了暂不支持的压缩算法，请使用“用其他应用打开”解压查看。")
            return
        }
        if entry.uncompressedSize > WeChatZipArchiveReader.maxExtractBytes {
            extractError = AppLanguage.text("该文件超过 32 MB 解压限制，请使用“用其他应用打开”查看。")
            return
        }
        let dir: URL
        if let extractDir {
            dir = extractDir
        } else {
            let created = FileManager.default.temporaryDirectory
                .appendingPathComponent("WeChatZipExtract-\(UUID().uuidString)", isDirectory: true)
            try? FileManager.default.createDirectory(at: created, withIntermediateDirectories: true)
            extractDir = created
            dir = created
        }
        let archive = fileURL
        Task.detached(priority: .userInitiated) {
            do {
                let extracted = try WeChatZipArchiveReader.extract(entry, from: archive, to: dir)
                await MainActor.run {
                    selectedPreview = ExtractedPreview(
                        url: extracted,
                        name: entry.fileName,
                        bytes: UInt64(entry.uncompressedSize)
                    )
                }
            } catch {
                await MainActor.run {
                    extractError = AppLanguage.text("解压失败，可能是加密压缩包或文件已损坏。")
                }
            }
        }
    }

    private func cleanupTemp() {
        if let extractDir {
            try? FileManager.default.removeItem(at: extractDir)
            self.extractDir = nil
        }
    }
}

// MARK: - 8. 不支持预览占位页（对齐 FileDetailUnsupportedViewController）

@MainActor
private struct WeChatUnsupportedFileView: View {
    let fileName: String
    let byteCount: UInt64?
    let onOpenExternal: () -> Void
    let onSaveToFiles: (() -> Void)?

    var body: some View {
        VStack(spacing: 16) {
            Spacer()
            WeChatFileIconBadge(fileName: fileName, size: CGSize(width: 76, height: 88))
            VStack(spacing: 6) {
                Text(fileName)
                    .font(.headline)
                    .multilineTextAlignment(.center)
                    .lineLimit(3)
                    .padding(.horizontal, 28)
                if let byteCount {
                    Text(ByteCountFormatter.string(fromByteCount: Int64(byteCount), countStyle: .file))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
            }
            Text(AppLanguage.text("暂不支持预览此类型文件"))
                .font(.footnote)
                .foregroundStyle(.secondary)
                .padding(.top, 4)

            VStack(spacing: 12) {
                Button(action: onOpenExternal) {
                    Text(AppLanguage.text("用其他应用打开"))
                        .font(.body.weight(.semibold))
                        .foregroundStyle(.white)
                        .frame(maxWidth: 240, minHeight: 46)
                        .background(Color(red: 0.027, green: 0.757, blue: 0.376), in: RoundedRectangle(cornerRadius: 10))
                }
                .buttonStyle(.plain)

                if let onSaveToFiles {
                    Button(action: onSaveToFiles) {
                        Text(AppLanguage.text("保存到「文件」"))
                            .font(.subheadline.weight(.medium))
                            .frame(maxWidth: 240, minHeight: 40)
                    }
                    .buttonStyle(.bordered)
                }
            }
            .padding(.top, 10)
            Spacer()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

// MARK: - 9. 独立文件预览窗（ZIP 子文件 & 多任务浮窗恢复）

@MainActor
struct WeChatStandaloneFileViewerSheet: View {
    let fileURL: URL
    let displayName: String
    var sizeLabel: String? = nil
    var byteCount: UInt64? = nil
    var allowMinimize: Bool = true

    @Environment(\.dismiss) private var dismiss
    @State private var showShare = false
    @State private var showExport = false
    @State private var showInfo = false

    private var resolvedByteCount: UInt64? {
        if let byteCount, byteCount > 0 { return byteCount }
        return (try? FileManager.default.attributesOfItem(atPath: fileURL.path)[.size] as? NSNumber)?.uint64Value
    }

    var body: some View {
        NavigationStack {
            WeChatFilePreviewContent(
                fileURL: fileURL,
                fileName: displayName,
                byteCount: resolvedByteCount,
                onOpenExternal: { showShare = true },
                onSaveToFiles: { showExport = true }
            )
            .navigationTitle(displayName)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
                if allowMinimize {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button {
                            let staged = WeChatFloatingFileStore.stageCopy(from: fileURL, fileName: displayName) ?? fileURL
                            let subtitle = sizeLabel ?? resolvedByteCount.map {
                                ByteCountFormatter.string(fromByteCount: Int64($0), countStyle: .file)
                            } ?? ""
                            FloatingTaskHub.shared.minimize(
                                kind: .file,
                                title: displayName,
                                subtitle: subtitle,
                                urlString: staged.path
                            )
                            dismiss()
                        } label: {
                            Image(systemName: "rectangle.on.rectangle")
                        }
                        .accessibilityLabel(AppLanguage.text("浮窗"))
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Menu {
                        Button { showShare = true } label: {
                            Label(AppLanguage.text("用其他应用打开"), systemImage: "square.and.arrow.up")
                        }
                        Button { showExport = true } label: {
                            Label(AppLanguage.text("保存到「文件」"), systemImage: "folder")
                        }
                        Button { showInfo = true } label: {
                            Label(AppLanguage.text("文件信息"), systemImage: "info.circle")
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                    }
                }
            }
        }
        .sheet(isPresented: $showShare) {
            WeChatActivityShareSheet(items: [fileURL])
        }
        .sheet(isPresented: $showExport) {
            WeChatStandaloneExporter(exportURL: fileURL) { _ in
                showExport = false
            }
        }
        .alert(AppLanguage.text("文件信息"), isPresented: $showInfo) {
            Button(AppLanguage.text("好"), role: .cancel) {}
        } message: {
            let visual = WeChatFileTypeVisual.resolve(for: displayName)
            let sizeText = sizeLabel ?? resolvedByteCount.map {
                ByteCountFormatter.string(fromByteCount: Int64($0), countStyle: .file)
            } ?? "-"
            Text("\(displayName)\n\(AppLanguage.text("类型")): \(visual.typeDescription)\n\(AppLanguage.text("大小")): \(sizeText)")
        }
    }
}
