import AVFoundation
import AVKit
import SwiftUI
import UniformTypeIdentifiers
import WeChatTransport

/// No remotely supplied URL or playlist is ever passed to AVFoundation.
@MainActor
private final class PreviewLoader: NSObject, @preconcurrency AVAssetResourceLoaderDelegate {
    private struct Read {
        let request: AVAssetResourceLoadingRequest
        var range: VideoReadRange
    }
    private struct Flight {
        let task: Task<Void, Never>
        var waiting: Set<ObjectIdentifier>
        var eviction: Task<Void, Never>?
    }
    private let url: URL
    private let stream: RustVideoStream
    private var allowed: (() -> Bool)?
    private var pending: [ObjectIdentifier: Read] = [:]
    private var flights: [Int64: Flight] = [:]
    private var pages: [Int64: Data] = [:]
    private var recent: [Int64] = []
    private(set) var failed = false
    private(set) var lastErrorDetail: String?
    let asset: AVURLAsset
    let player: AVPlayer

    init(stream: RustVideoStream, allowed: @escaping () -> Bool) throws {
        let ext = stream.format == .mov ? "mov" : "mp4"
        guard let url = URL(string: "litetalk-video://asset/\(UUID().uuidString).\(ext)") else {
            throw NativeIssue.unavailable
        }
        self.url = url
        self.stream = stream
        self.allowed = allowed
        asset = AVURLAsset(url: url, options: [
            AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
        ])
        player = AVPlayer()
        super.init()
        asset.resourceLoader.setDelegate(self, queue: .main)
        player.allowsExternalPlayback = false
        player.audiovisualBackgroundPlaybackPolicy = .pauses
        let item = AVPlayerItem(asset: asset)
        item.preferredForwardBufferDuration = 6
        player.replaceCurrentItem(with: item)
    }

    private var current: Bool { allowed?() == true && stream.isCurrent }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader,
                        shouldWaitForLoadingOfRequestedResource request: AVAssetResourceLoadingRequest) -> Bool {
        guard request.request.url == url, current, !request.isCancelled, !failed else { return false }
        if let info = request.contentInformationRequest {
            info.contentType = stream.format == .mov
                ? UTType.quickTimeMovie.identifier
                : UTType.mpeg4Movie.identifier
            info.contentLength = stream.length
            info.isByteRangeAccessSupported = true
        }
        guard let data = request.dataRequest else {
            guard request.contentInformationRequest != nil else { return false }
            request.finishLoading()
            return true
        }
        guard let range = VideoReadRange(start: data.requestedOffset, current: data.currentOffset,
                                         count: data.requestedLength, toEnd: data.requestsAllDataToEndOfResource,
                                         total: stream.length), pending.count < 16 else {
            request.finishLoading(with: NativeIssue.unavailable)
            return true
        }
        let id = ObjectIdentifier(request)
        pending[id] = Read(request: request, range: range)
        serve(id)
        return true
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader, didCancel request: AVAssetResourceLoadingRequest) {
        let id = ObjectIdentifier(request)
        guard let read = pending.removeValue(forKey: id) else { return }
        let page = read.range.page(size: RustVideoStream.window)
        flights[page]?.waiting.remove(id)
        guard flights[page]?.waiting.isEmpty == true else { return }
        // AVFoundation frequently replaces a metadata probe with a request for
        // the same page. Share it for one short handoff, but revoke immediately
        // on explicit stop, background, or an account/selection change.
        flights[page]?.eviction = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(60)) } catch { return }
            guard let self, flights[page]?.waiting.isEmpty == true else { return }
            flights.removeValue(forKey: page)?.task.cancel()
        }
    }

    private func serve(_ id: ObjectIdentifier) {
        guard var read = pending[id] else { return }
        let request = read.request
        while read.range.next < read.range.end {
            guard current, !request.isCancelled, !failed else { finish(id, error: CancellationError()); return }
            let page = read.range.page(size: RustVideoStream.window)
            guard let data = pages[page] else {
                if flights[page] != nil {
                    flights[page]?.eviction?.cancel()
                    flights[page]?.eviction = nil
                    flights[page]?.waiting.insert(id)
                } else {
                    if flights.count >= 16, let unused = flights.first(where: { $0.value.waiting.isEmpty })?.key,
                       let flight = flights.removeValue(forKey: unused) {
                        flight.eviction?.cancel()
                        flight.task.cancel()
                    }
                    let count = min(RustVideoStream.window, Int(stream.length - page))
                    let task = Task { [weak self, stream] in
                        do {
                            let bytes = try await stream.read(offset: page, count: count)
                            guard !Task.isCancelled else { return }
                            self?.complete(page, bytes: bytes, errorDetail: nil)
                        } catch {
                            guard !Task.isCancelled else { return }
                            self?.complete(page, bytes: nil, errorDetail: "read(\(page)/\(count)): \(error.localizedDescription)")
                        }
                    }
                    flights[page] = Flight(task: task, waiting: [id])
                }
                return
            }
            touch(page)
            guard let part = read.range.consume(data, at: page) else {
                failed = true
                finish(id, error: NativeIssue.invalidReply)
                return
            }
            pending[id] = read
            request.dataRequest?.respond(with: part)
            guard pending[id] != nil else { return }
        }
        finish(id, error: nil)
    }

    private func touch(_ page: Int64) {
        recent.removeAll { $0 == page }
        recent.append(page)
        // One player's LRU is bounded to 4 MiB, and is never exported to disk.
        if recent.count > 8 { pages.removeValue(forKey: recent.removeFirst()) }
    }

    private func complete(_ page: Int64, bytes: Data?, errorDetail: String?) {
        guard let flight = flights.removeValue(forKey: page) else { return }
        flight.eviction?.cancel()
        let waiters = flight.waiting
        guard current, let bytes else {
            guard !waiters.isEmpty else { return }
            failed = true
            if let errorDetail { lastErrorDetail = errorDetail }
            for id in waiters { finish(id, error: NativeIssue.unavailable) }
            return
        }
        pages[page] = bytes
        touch(page)
        for id in waiters { serve(id) }
    }

    private func finish(_ id: ObjectIdentifier, error: Error?) {
        guard let request = pending.removeValue(forKey: id)?.request, !request.isCancelled else { return }
        if let error { request.finishLoading(with: error) } else { request.finishLoading() }
    }

    func stop() {
        allowed = nil
        player.pause()
        player.replaceCurrentItem(with: nil)
        asset.cancelLoading()
        asset.resourceLoader.setDelegate(nil, queue: nil)
        for flight in flights.values { flight.eviction?.cancel(); flight.task.cancel() }
        flights.removeAll()
        for id in Array(pending.keys) { finish(id, error: CancellationError()) }
        pages.removeAll()
        recent.removeAll()
    }
}

enum VideoPreviewSource {
    case message(MessageKey, AttachedVideo, VideoCopy)
    case channels(ChannelsVideoSource)
    case moments(MomentPost, MomentMedia)
    case favorite(String, CloudFavoriteVersion, Int)

    @MainActor
    func matches(_ workspace: NativeWorkspace) -> Bool {
        guard let store = workspace.messageInboxForDisplay, workspace.inbox === store else { return false }
        switch self {
        case let .favorite(account, version, index):
            return account == workspace.account && version.valid && (0..<256).contains(index) &&
                workspace.displayedFavoritesInbox === store
        case let .message(key, video, copy):
            return video.isValid && video.copies.contains(copy) && store.video(for: key) == video
        case let .channels(source):
            return source.matches(account: workspace.account, key: source.key, card: store.channelsCard(for: source.key))
        case let .moments(post, media):
            return post.valid && post.remoteDeleted != true && post.deleteAccepted != true &&
                media.mediaType == 6 && media.originalAvailable &&
                post.media.contains { $0.index == media.index && $0.cacheKey == media.cacheKey }
        }
    }

    var control: [String: Any]? {
        switch self {
        case let .favorite(_, version, index):
            return ["kind": "favorite", "selection": version.selection(index, thumbnail: false)]
        case let .message(key, video, copy):
            guard let packet = video.protectedPacket else { return nil }
            return ["kind": "chat", "thread": key.threadID, "server_id": key.serverOrLocalID,
                    "packet": packet.base64EncodedString(), "copy": copy.kind.rawValue]
        case let .channels(source):
            return ["kind": "channels", "thread": source.key.threadID, "server_id": source.key.serverOrLocalID,
                    "packet": source.packet.base64EncodedString()]
        case let .moments(post, media):
            return ["kind": "moments", "post": post.id, "version": post.version, "index": media.index]
        }
    }
}

/// Full downloads keep the existing private staging, verification, and export
/// controls. Never silently turn a stream failure into a large download.
@MainActor
struct VideoStreamPreview: View {
    let workspace: NativeWorkspace
    let source: VideoPreviewSource
    var autoStart = false
    var poster: CGImage? = nil
    let permits: () -> Bool
    let download: (() -> Void)?
    @Environment(\.scenePhase) private var scene
    @State private var session: PreviewLoader?
    @State private var token: UUID?
    @State private var failed = false
    @State private var errorDetail: String?
    @State private var copiedDiagnostic = false
    @State private var started = false
    @State private var preparing = false

    private var active: Bool {
        scene == .active && workspace.appInForeground && workspace.phase == .connected &&
            !workspace.pausesAutomaticMediaForCall && permits() && source.matches(workspace)
    }

    var body: some View {
        VStack(spacing: 12) {
            if let session {
                VideoPlayer(player: session.player)
                    .frame(minHeight: 220, maxHeight: 440)
                    .background(.black)
                    .clipShape(RoundedRectangle(cornerRadius: 16))
                    .overlay { if preparing { ProgressView().tint(.white) } }
                HStack(spacing: 12) {
                    Label("在线播放 · 未保存", systemImage: "play.circle")
                        .font(.caption).foregroundStyle(.secondary)
                    Button("停止播放") { stop() }.font(.subheadline).frame(minHeight: 44)
                }
            } else if token != nil {
                ZStack {
                    if let poster {
                        Image(decorative: poster, scale: 1)
                            .resizable().scaledToFit()
                            .frame(maxHeight: 220)
                            .clipShape(RoundedRectangle(cornerRadius: 14))
                            .opacity(0.45)
                    }
                    ProgressView("正在准备播放…").frame(minHeight: 84)
                }
                Button("取消", role: .cancel) { stop() }.frame(minHeight: 44)
            } else {
                if let poster, !failed {
                    Image(decorative: poster, scale: 1)
                        .resizable().scaledToFit()
                        .frame(maxHeight: 200)
                        .clipShape(RoundedRectangle(cornerRadius: 14))
                }
                if failed {
                    Text(friendlyStreamFailure(errorDetail))
                        .font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
                    if let errorDetail {
                        Text(errorDetail)
                            .font(.caption2.monospaced())
                            .foregroundStyle(.tertiary)
                            .multilineTextAlignment(.center)
                            .lineLimit(2)
                        Button {
                            ChatClipboard.copy(errorDetail)
                            copiedDiagnostic = true
                        } label: {
                            Label(copiedDiagnostic ? "已复制诊断日志" : "复制诊断日志", systemImage: copiedDiagnostic ? "checkmark" : "doc.on.doc")
                                .font(.caption)
                        }
                        .buttonStyle(.borderless)
                    }
                }
                Button { start() } label: {
                    Label(failed ? AppLanguage.text("重试播放") : AppLanguage.text("在线播放"), systemImage: "play.fill")
                        .frame(minHeight: 32)
                }
                .buttonStyle(.borderedProminent)
                .disabled(!active)
            }
            if let download, token == nil || session != nil {
                Button {
                    stop()
                    download()
                } label: {
                    Label("下载完整视频", systemImage: "arrow.down.circle").frame(minHeight: 44)
                }
                .disabled(scene != .active || !permits())
            }
        }
        .frame(maxWidth: .infinity)
        .onAppear { if autoStart && !started { start() } }
        .task(id: token) { if let token { await open(token) } }
        .onChange(of: active) { _, value in if !value { stop() } }
        .onChange(of: workspace.lease) { _, _ in stop() }
        .onChange(of: workspace.receptionGeneration) { _, _ in stop() }
        .onReceive(NotificationCenter.default.publisher(for: AVPlayerItem.failedToPlayToEndTimeNotification)) { event in
            if let item = event.object as? AVPlayerItem, item === session?.player.currentItem { stop(failure: true) }
        }
        .onDisappear { stop() }
    }

    private func start() {
        guard active, token == nil else { return }
        started = true
        failed = false
        errorDetail = nil
        copiedDiagnostic = false
        token = UUID()
    }

    private func stop(failure: Bool = false, detail: String? = nil) {
        token = nil
        session?.stop()
        session = nil
        failed = failure
        if failure, let detail { errorDetail = detail }
        preparing = false
    }

    private func open(_ id: UUID) async {
        guard token == id, !Task.isCancelled else { return }
        guard active, let owner = workspace.link, let control = source.control else {
            stop(failure: true, detail: "preview: inactive or missing control")
            return
        }
        let lease = workspace.lease, generation = workspace.receptionGeneration
        let cache = workspace.automaticMediaToken
        func allowed() -> Bool {
            token == id && active && workspace.automaticMediaToken == cache && workspace.receiving(owner, lease, generation)
        }
        await workspace.yieldAutomaticMedia()
        guard allowed() else { if token == id { stop() }; return }
        guard workspace.activeScopedSends == 0 else {
            stop(failure: true, detail: "preview: busy with active transfer (\(workspace.activeScopedSends))")
            return
        }
        do {
            let stream = try await owner.openVideoStream(account: workspace.account, generation: generation, source: control)
            guard allowed() else { throw CancellationError() }
            #if os(iOS)
            if workspace.voiceDisplay == nil {
                try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
                try? AVAudioSession.sharedInstance().setActive(true)
            }
            #endif
            let preview = try PreviewLoader(stream: stream, allowed: allowed)
            session = preview
            preparing = true
            preview.player.play()
            let deadline = ContinuousClock.now + .seconds(60)
            while allowed(), stream.isCurrent, let item = preview.player.currentItem {
                if item.status == .failed || preview.player.status == .failed || preview.failed {
                    let detail = preview.lastErrorDetail
                        ?? item.error?.localizedDescription
                        ?? preview.player.error?.localizedDescription
                        ?? "avplayer failed"
                    throw VideoStreamOpenError(detail: detail)
                }
                if preparing && ContinuousClock.now >= deadline {
                    throw VideoStreamOpenError(detail: "avplayer prepare timeout")
                }
                if preparing && item.status == .readyToPlay { preparing = false }
                try await Task.sleep(for: .milliseconds(250))
            }
            if token == id { stop() }
        } catch let err as VideoStreamOpenError {
            if token == id { stop(failure: allowed() && !Task.isCancelled, detail: err.detail) }
        } catch {
            if token == id { stop(failure: allowed() && !Task.isCancelled, detail: error.localizedDescription) }
        }
    }

    private func friendlyStreamFailure(_ detail: String?) -> String {
        if let detail {
            if detail.contains("range_unsupported") {
                return "当前视频源不支持分段在线播放，请下载完整视频后观看。"
            }
            if detail.contains("session_rejected") {
                return "登录状态已失效，请重新连接微信账号后再试。"
            }
            if detail.contains("cdn_http_403") || detail.contains("cdn_http_404") || detail.contains("cdn_http_410") {
                return "视频文件已过期或访问被拒绝，无法在线播放。"
            }
            if detail.contains("cdn_http_429") {
                return "视频请求过于频繁，请稍后再试。"
            }
            if detail.contains("cdn_http_") {
                return "视频服务器返回异常，请稍后重试或下载完整视频。"
            }
            if detail.contains("cdn_failure_reply_empty") || detail.contains("cdn_failure_reply_unreadable")
                || detail.contains("cdn_failure_empty_payload") || detail.contains("cdn_failure_reply_field_invalid")
                || detail.contains("cdn_failure_reply_too_large") {
                return "视频 CDN 返回空数据或异常响应，可能已过期，请重试或下载完整视频。"
            }
            if detail.contains("cdn_failure_total_size_") || detail.contains("cdn_failure_range_")
                || detail.contains("cdn_failure_sequence_mismatch") || detail.contains("cdn_failure_short_strict_chunk")
                || detail.contains("cdn_failure_transfer_incomplete") {
                return "视频流分段校验不一致，请重试或下载完整视频。"
            }
            if detail.contains("cdn_failure_video_") || detail.contains("cdn_failure_unsupported_video_control")
                || detail.contains("cdn_failure_representation_field_changed")
                || detail.contains("cdn_failure_missing_response_digest")
                || detail.contains("cdn_failure_response_digest_changed")
                || detail.contains("cdn_failure_plaintext_limit_exceeded") {
                return "视频编码或清晰度元数据异常，暂不支持在线播放，请尝试下载完整视频。"
            }
            if detail.contains("service_rejected_") {
                return "微信服务拒绝了该视频请求，请刷新会话后重试。"
            }
            if detail.contains("transport_error") || detail.contains("avplayer prepare timeout") {
                return "网络连接中断或超时，请检查网络后重试。"
            }
            if detail.contains("cdn_failure_") {
                return "视频流获取失败，请稍后重试或尝试下载完整视频。"
            }
        }
        return download == nil ? "暂时无法在线播放，请稍后重试。" : "暂时无法在线播放，可重试或下载完整视频。"
    }
}
