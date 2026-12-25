import AVKit
import ChatCore
import CoreImage
import CoreMotion
import CryptoKit
import HealthKit
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

// MARK: - 1. 视频号浏览与搜索

struct FinderStreamError: Error {
    let message: String
}

final class FinderVideoStreamLoader: NSObject, AVAssetResourceLoaderDelegate, @unchecked Sendable {
    private final class SessionDelegateProxy: NSObject, URLSessionDataDelegate, @unchecked Sendable {
        weak var target: FinderVideoStreamLoader?

        init(target: FinderVideoStreamLoader) {
            self.target = target
        }

        func urlSession(
            _ session: URLSession,
            dataTask: URLSessionDataTask,
            didReceive response: URLResponse,
            completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
        ) {
            guard let target else {
                completionHandler(.cancel)
                return
            }
            target.handleDidReceiveResponse(
                dataTask: dataTask,
                response: response,
                completionHandler: completionHandler
            )
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            guard let target else {
                dataTask.cancel()
                return
            }
            target.handleDidReceiveData(dataTask: dataTask, data: data)
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            target?.handleDidComplete(task: task, error: error)
        }
    }

    private struct ActiveRequest {
        let loadingRequest: AVAssetResourceLoadingRequest
        let targetOffset: Int64
        let maxDeliverBytes: Int64?
        var streamOffset: Int64
        var deliveredBytes: Int64
    }

    let workQueue = DispatchQueue(label: "dev.agentwechat.xiaomei.finder-stream")
    private let opQueue: OperationQueue
    private var _session: URLSession?
    private weak var boundAsset: AVURLAsset?

    private let remoteURL: URL
    private let totalLength: Int64
    private let supportsRanges: Bool
    private let initialChunk: Data
    private let keystream: Data?
    private var activeRequests: [Int: ActiveRequest] = [:]
    private var tasksById: [Int: URLSessionDataTask] = [:]
    private var invalidated = false

    private init(
        remoteURL: URL,
        totalLength: Int64,
        supportsRanges: Bool,
        initialChunk: Data,
        keystream: Data?
    ) {
        self.remoteURL = remoteURL
        self.totalLength = totalLength
        self.supportsRanges = supportsRanges
        self.initialChunk = initialChunk
        self.keystream = keystream
        let q = OperationQueue()
        q.maxConcurrentOperationCount = 1
        q.underlyingQueue = workQueue
        self.opQueue = q
        super.init()
        let proxy = SessionDelegateProxy(target: self)
        self._session = URLSession(configuration: .ephemeral, delegate: proxy, delegateQueue: q)
    }

    deinit {
        boundAsset?.resourceLoader.setDelegate(nil, queue: nil)
        for task in tasksById.values {
            task.cancel()
        }
        for req in activeRequests.values where !req.loadingRequest.isFinished {
            req.loadingRequest.finishLoading(with: URLError(.cancelled))
        }
        _session?.invalidateAndCancel()
    }

    static func prepare(
        workspace: NativeWorkspace,
        mediaUrl: String,
        decodeKey: String
    ) async -> Result<(AVPlayer, FinderVideoStreamLoader), FinderStreamError> {
        guard !Task.isCancelled else {
            return .failure(FinderStreamError(message: AppLanguage.text("视频加载已取消")))
        }
        let keyReply = await workspace.callMobileFeature("finder_prefix_keystream", params: [
            "media_url": mediaUrl,
            "decode_key": decodeKey,
        ])
        guard !Task.isCancelled else {
            return .failure(FinderStreamError(message: AppLanguage.text("视频加载已取消")))
        }
        let remoteURL: URL
        let keystream: Data?
        switch keyReply {
        case .success(let reply):
            guard let raw = reply.finderVideo?.normalizedUrl, let url = URL(string: raw) else {
                return .failure(FinderStreamError(message: AppLanguage.text("视频地址无效")))
            }
            remoteURL = url
            if let b64 = reply.finderVideo?.keystreamBase64, !b64.isEmpty {
                keystream = Data(base64Encoded: b64)
            } else {
                keystream = nil
            }
        case .failure(let err):
            return .failure(FinderStreamError(message: MobileFeatureError.friendly(err.message) ?? err.message))
        }

        var probeReq = URLRequest(url: remoteURL, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
        probeReq.setValue("bytes=0-65535", forHTTPHeaderField: "Range")
        probeReq.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        probeReq.setValue("MicroMessenger/8.0.81 CFNetwork Darwin", forHTTPHeaderField: "User-Agent")
        probeReq.setValue("https://channels.weixin.qq.com/", forHTTPHeaderField: "Referer")

        let probeData: Data
        let httpResp: HTTPURLResponse
        do {
            let (data, response) = try await URLSession.shared.data(for: probeReq)
            guard let resp = response as? HTTPURLResponse else {
                return .failure(FinderStreamError(message: AppLanguage.text("视频下载失败")))
            }
            probeData = data
            httpResp = resp
        } catch is CancellationError {
            return .failure(FinderStreamError(message: AppLanguage.text("视频加载已取消")))
        } catch {
            return .failure(FinderStreamError(message: "\(AppLanguage.text("视频下载失败")): \(error.localizedDescription)"))
        }

        guard (200...299).contains(httpResp.statusCode) else {
            return .failure(FinderStreamError(message: "\(AppLanguage.text("视频下载失败")) (\(httpResp.statusCode))"))
        }
        if let xErrno = httpResp.value(forHTTPHeaderField: "x-errno")?.trimmingCharacters(in: .whitespacesAndNewlines),
           !xErrno.isEmpty, xErrno != "0" {
            return .failure(FinderStreamError(message: "视频下载受限 (x-errno=\(xErrno))"))
        }

        let supportsRanges = httpResp.statusCode == 206
        let totalLength = parseTotalLength(httpResp, fallbackCount: Int64(probeData.count))
        var decryptedProbe = probeData
        var activeKeystream: Data? = nil
        if let ks = keystream, !ks.isEmpty, !looksLikeMp4Header(probeData) {
            let n = min(decryptedProbe.count, ks.count)
            for i in 0..<n {
                decryptedProbe[i] ^= ks[i]
            }
            activeKeystream = ks
        }
        guard decryptedProbe.count >= 16,
              !looksLikeHtmlOrTextError(decryptedProbe),
              looksLikePlayableVideoContainer(decryptedProbe) else {
            return .failure(FinderStreamError(message: AppLanguage.text("视频解密校验失败（链接可能已过期）")))
        }
        guard !Task.isCancelled else {
            return .failure(FinderStreamError(message: AppLanguage.text("视频加载已取消")))
        }

        let loader = FinderVideoStreamLoader(
            remoteURL: remoteURL,
            totalLength: totalLength,
            supportsRanges: supportsRanges,
            initialChunk: decryptedProbe,
            keystream: activeKeystream
        )
        let customURL = URL(string: "xm-finder-stream://video/\(UUID().uuidString).mp4")!
        let asset = AVURLAsset(url: customURL)
        asset.resourceLoader.setDelegate(loader, queue: loader.workQueue)
        loader.boundAsset = asset
        let item = AVPlayerItem(asset: asset)
        item.preferredForwardBufferDuration = 6
        let player = AVPlayer(playerItem: item)
        player.automaticallyWaitsToMinimizeStalling = true
        return .success((player, loader))
    }

    func invalidate() {
        workQueue.async { [weak self] in
            self?.performInvalidateOnWorkQueue()
        }
    }

    private func performInvalidateOnWorkQueue() {
        guard !invalidated else { return }
        invalidated = true
        boundAsset?.resourceLoader.setDelegate(nil, queue: nil)
        boundAsset = nil
        for task in tasksById.values {
            task.cancel()
        }
        tasksById.removeAll()
        for req in activeRequests.values where !req.loadingRequest.isFinished {
            req.loadingRequest.finishLoading(with: URLError(.cancelled))
        }
        activeRequests.removeAll()
        _session?.invalidateAndCancel()
        _session = nil
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest
    ) -> Bool {
        if invalidated { return false }
        if let info = loadingRequest.contentInformationRequest {
            info.contentType = UTType.mpeg4Movie.identifier
            info.contentLength = totalLength
            info.isByteRangeAccessSupported = supportsRanges
        }
        guard let dataRequest = loadingRequest.dataRequest else {
            loadingRequest.finishLoading()
            return true
        }

        let reqOffset = dataRequest.currentOffset >= 0 ? dataRequest.currentOffset : dataRequest.requestedOffset
        let reqLen = dataRequest.requestedLength
        guard reqOffset >= 0, reqLen >= 0 else {
            loadingRequest.finishLoading(with: URLError(.badURL))
            return true
        }
        if !dataRequest.requestsAllDataToEndOfResource && reqLen == 0 {
            loadingRequest.finishLoading()
            return true
        }
        let (reqEnd, endOverflow) = reqOffset.addingReportingOverflow(Int64(reqLen))
        if !dataRequest.requestsAllDataToEndOfResource,
           !endOverflow,
           reqEnd <= Int64(initialChunk.count) {
            let start = Int(reqOffset)
            let end = Int(reqEnd)
            dataRequest.respond(with: initialChunk.subdata(in: start..<end))
            loadingRequest.finishLoading()
            return true
        }
        guard let session = _session else {
            loadingRequest.finishLoading(with: URLError(.cancelled))
            return true
        }

        var req = URLRequest(url: remoteURL, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 30)
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        req.setValue("MicroMessenger/8.0.81 CFNetwork Darwin", forHTTPHeaderField: "User-Agent")
        req.setValue("https://channels.weixin.qq.com/", forHTTPHeaderField: "Referer")
        if supportsRanges {
            if dataRequest.requestsAllDataToEndOfResource {
                req.setValue("bytes=\(reqOffset)-", forHTTPHeaderField: "Range")
            } else {
                let endOffset = endOverflow ? (Int64.max - 1) : (reqEnd - 1)
                req.setValue("bytes=\(reqOffset)-\(endOffset)", forHTTPHeaderField: "Range")
            }
        }

        let task = session.dataTask(with: req)
        let startOffset: Int64 = supportsRanges ? reqOffset : 0
        let maxBytes: Int64? = dataRequest.requestsAllDataToEndOfResource ? nil : Int64(reqLen)
        activeRequests[task.taskIdentifier] = ActiveRequest(
            loadingRequest: loadingRequest,
            targetOffset: reqOffset,
            maxDeliverBytes: maxBytes,
            streamOffset: startOffset,
            deliveredBytes: 0
        )
        tasksById[task.taskIdentifier] = task
        task.resume()
        return true
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        didCancel loadingRequest: AVAssetResourceLoadingRequest
    ) {
        if let match = activeRequests.first(where: { $0.value.loadingRequest === loadingRequest }) {
            let taskId = match.key
            activeRequests.removeValue(forKey: taskId)
            tasksById.removeValue(forKey: taskId)?.cancel()
        }
    }

    fileprivate func handleDidReceiveResponse(
        dataTask: URLSessionDataTask,
        response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard !invalidated, let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            if let req = activeRequests.removeValue(forKey: dataTask.taskIdentifier), !req.loadingRequest.isFinished {
                req.loadingRequest.finishLoading(with: URLError(.badServerResponse))
            }
            tasksById.removeValue(forKey: dataTask.taskIdentifier)
            completionHandler(.cancel)
            return
        }
        if http.statusCode == 200, var req = activeRequests[dataTask.taskIdentifier], req.streamOffset != 0 {
            req.streamOffset = 0
            activeRequests[dataTask.taskIdentifier] = req
        }
        completionHandler(.allow)
    }

    fileprivate func handleDidReceiveData(dataTask: URLSessionDataTask, data: Data) {
        guard !invalidated, !data.isEmpty, var req = activeRequests[dataTask.taskIdentifier] else { return }
        let chunkStart = req.streamOffset
        let chunkEnd = chunkStart + Int64(data.count)

        var decrypted = data
        if let ks = keystream, chunkStart < Int64(ks.count) {
            let ksLen = Int64(ks.count)
            decrypted.withUnsafeMutableBytes { rawBuf in
                guard let base = rawBuf.bindMemory(to: UInt8.self).baseAddress else { return }
                ks.withUnsafeBytes { ksRaw in
                    guard let ksBase = ksRaw.bindMemory(to: UInt8.self).baseAddress else { return }
                    let maxXor = Int(min(Int64(rawBuf.count), ksLen - chunkStart))
                    if maxXor > 0 {
                        let ksStart = Int(chunkStart)
                        for i in 0..<maxXor {
                            base[i] ^= ksBase[ksStart + i]
                        }
                    }
                }
            }
        }
        req.streamOffset = chunkEnd

        if chunkEnd <= req.targetOffset {
            activeRequests[dataTask.taskIdentifier] = req
            return
        }
        var payloadSlice: Data
        if chunkStart < req.targetOffset {
            let skip = Int(req.targetOffset - chunkStart)
            payloadSlice = decrypted.subdata(in: skip..<decrypted.count)
        } else {
            payloadSlice = decrypted
        }

        var reachedLimit = false
        if let maxBytes = req.maxDeliverBytes {
            let remaining = maxBytes - req.deliveredBytes
            if remaining <= 0 {
                payloadSlice = Data()
                reachedLimit = true
            } else if Int64(payloadSlice.count) >= remaining {
                payloadSlice = payloadSlice.prefix(Int(remaining))
                reachedLimit = true
            }
        }

        req.deliveredBytes += Int64(payloadSlice.count)
        if !payloadSlice.isEmpty {
            req.loadingRequest.dataRequest?.respond(with: payloadSlice)
        }

        if reachedLimit {
            activeRequests.removeValue(forKey: dataTask.taskIdentifier)
            tasksById.removeValue(forKey: dataTask.taskIdentifier)
            if !req.loadingRequest.isFinished {
                req.loadingRequest.finishLoading()
            }
            dataTask.cancel()
        } else {
            activeRequests[dataTask.taskIdentifier] = req
        }
    }

    fileprivate func handleDidComplete(task: URLSessionTask, error: Error?) {
        tasksById.removeValue(forKey: task.taskIdentifier)
        guard let req = activeRequests.removeValue(forKey: task.taskIdentifier),
              !req.loadingRequest.isFinished else { return }
        if let error {
            req.loadingRequest.finishLoading(with: error)
        } else {
            req.loadingRequest.finishLoading()
        }
    }

    private static func parseTotalLength(_ response: HTTPURLResponse, fallbackCount: Int64) -> Int64 {
        if let range = response.value(forHTTPHeaderField: "Content-Range"),
           let slash = range.lastIndex(of: "/") {
            let totalStr = range[range.index(after: slash)...].trimmingCharacters(in: .whitespacesAndNewlines)
            if let total = Int64(totalStr), total > 0 {
                return total
            }
        }
        if response.expectedContentLength > 0 {
            return response.expectedContentLength
        }
        return fallbackCount
    }

    private static func looksLikeMp4Header(_ data: Data) -> Bool {
        guard data.count >= 12 else { return false }
        let box = String(bytes: data[4..<8], encoding: .ascii) ?? ""
        return ["ftyp", "moov", "mdat", "wide", "free", "skip", "styp", "pdin", "uuid"].contains(box)
    }

    private static func looksLikePlayableVideoContainer(_ data: Data) -> Bool {
        if looksLikeMp4Header(data) { return true }
        guard data.count >= 16 else { return false }
        if data.starts(with: [0x46, 0x4c, 0x56, 0x01]) { return true }
        if data.starts(with: [0x1a, 0x45, 0xdf, 0xa3]) { return true }
        if data.count > 188 && data[0] == 0x47 && data[188] == 0x47 { return true }
        return false
    }

    private static func looksLikeHtmlOrTextError(_ data: Data) -> Bool {
        let sample = data.prefix(96)
        guard let raw = String(data: sample, encoding: .utf8) else { return false }
        let s = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return s.hasPrefix("<html") || s.hasPrefix("<!doc") || s.hasPrefix("<?xml")
            || s.hasPrefix("{\"err") || s.hasPrefix("error")
    }
}

private let finderGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

private func finderDurationText(_ secs: UInt32) -> String {
    String(format: "%d:%02d", Int(secs) / 60, Int(secs) % 60)
}

private struct FinderCreatorTarget: Identifiable, Equatable {
    let username: String
    var id: String { username }
}

private extension FinderExtFeedPayload {
    var asFeedPayload: FinderFeedPayload {
        FinderFeedPayload(
            objectId: objectId,
            nonceId: nonceId,
            username: username,
            nickname: nickname,
            description: description,
            coverUrl: coverUrl,
            mediaUrl: mediaUrl,
            likeCount: likeCount,
            commentCount: commentCount,
            decodeKey: decodeKey,
            durationSecs: durationSecs,
            favCount: favCount,
            favByMe: favByMe,
            likedByMe: likedByMe,
            avatarUrl: avatarUrl
        )
    }
}

@MainActor
private enum FinderActions {
    /// Returns an error message on failure, nil on success.
    static func like(workspace: NativeWorkspace?, objectId: String, nonceId: String, cancel: Bool) async -> String? {
        guard let workspace, workspace.phase == .connected, let oid = UInt64(objectId) else {
            return AppLanguage.text("当前视频缺少对象 ID 或未连接账号。")
        }
        switch await workspace.callMobileFeature("finder_ext_action", params: [
            "op": "like",
            "object_id": oid,
            "nonce_id": nonceId,
            "cancel": cancel,
        ]) {
        case .success: return nil
        case .failure(let err): return MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    static func fav(workspace: NativeWorkspace?, objectId: String, nonceId: String, cancel: Bool) async -> String? {
        guard let workspace, workspace.phase == .connected, let oid = UInt64(objectId) else {
            return AppLanguage.text("当前视频缺少对象 ID 或未连接账号。")
        }
        switch await workspace.callMobileFeature("finder_action", params: [
            "op": cancel ? "unfav" : "fav",
            "object_id": oid,
            "nonce_id": nonceId,
        ]) {
        case .success: return nil
        case .failure(let err): return MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}

private struct FinderCoverThumb: View {
    let coverUrl: String?
    let durationSecs: UInt32?

    var body: some View {
        ZStack {
            Color.black.opacity(0.85)
            if let coverUrl, let url = URL(string: coverUrl) {
                AsyncImage(url: url) { phase in
                    if case .success(let img) = phase {
                        img.resizable().scaledToFill()
                    } else {
                        Color.black.opacity(0.85)
                    }
                }
            }
            Image(systemName: "play.circle.fill")
                .font(.system(size: 40))
                .foregroundStyle(.white.opacity(0.9))
                .shadow(radius: 3)
        }
        .aspectRatio(16.0 / 9.0, contentMode: .fit)
        .frame(maxWidth: .infinity)
        .clipShape(RoundedRectangle(cornerRadius: 10))
        .overlay(alignment: .bottomTrailing) {
            if let d = durationSecs, d > 0 {
                Text(finderDurationText(d))
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(.white)
                    .padding(.horizontal, 6)
                    .padding(.vertical, 2)
                    .background(.black.opacity(0.6), in: Capsule())
                    .padding(6)
            }
        }
        .contentShape(Rectangle())
    }
}

private struct FinderAvatar: View {
    let urlString: String?
    var size: CGFloat = 32

    var body: some View {
        Group {
            if let urlString, let url = URL(string: urlString) {
                AsyncImage(url: url) { phase in
                    if case .success(let img) = phase {
                        img.resizable().scaledToFill()
                    } else {
                        Color.gray.opacity(0.25)
                    }
                }
            } else {
                Image(systemName: "person.crop.circle.fill")
                    .resizable()
                    .foregroundStyle(.gray.opacity(0.5))
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
    }
}

@MainActor
struct FinderHubPanel: View {
    let workspace: NativeWorkspace?

    @State private var tab = 0 // 0=推荐, 1=关注, 2=搜索, 3=我的
    @State private var query = ""
    @State private var feeds: [FinderFeedPayload] = []
    @State private var extFeeds: [FinderExtFeedPayload] = []
    @State private var myAuthors: [FinderExtAuthorPayload] = []
    @State private var mySubTab = 0 // 0=我的关注, 1=赞过, 2=历史
    @State private var likeOverride: [String: Bool] = [:]
    @State private var favOverride: [String: Bool] = [:]
    @State private var followedUsers: Set<String> = []
    @State private var searching = false
    @State private var loadingMore = false
    @State private var extHasMore = false
    @State private var extBuffer: String?
    @State private var searchHasMore = false
    @State private var searchLastBuffer: String?
    @State private var searchOffset: UInt32 = 0
    @State private var loadingMoreSearch = false
    @State private var errorMessage: String?
    @State private var selectedFeedForComments: FinderFeedPayload?
    @State private var playingFeed: FinderFeedPayload?
    @State private var creatorTarget: FinderCreatorTarget?
    @State private var statusMessage: String?
    @State private var showTopicExplorer = false

    var body: some View {
        VStack(spacing: 0) {
            Picker(AppLanguage.text("视频号频道"), selection: $tab) {
                Text(AppLanguage.text("推荐")).tag(0)
                Text(AppLanguage.text("关注")).tag(1)
                Text(AppLanguage.text("搜索")).tag(2)
                Text(AppLanguage.text("我的")).tag(3)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal)
            .padding(.vertical, 8)

            if tab == 3 {
                Picker(AppLanguage.text("个人记录"), selection: $mySubTab) {
                    Text(AppLanguage.text("关注列表")).tag(0)
                    Text(AppLanguage.text("赞过的")).tag(1)
                    Text(AppLanguage.text("观看历史")).tag(2)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal)
                .padding(.bottom, 6)
            }

            List {
                if searching {
                    HStack { ProgressView(); Text(AppLanguage.text("正在加载视频号…")) }
                } else if tab == 3 && mySubTab == 0 {
                    if myAuthors.isEmpty {
                        ContentUnavailableView(AppLanguage.text("暂无关注创作者"), systemImage: "person.2")
                    } else {
                        ForEach(Array(myAuthors.enumerated()), id: \.offset) { _, author in
                            HStack(spacing: 10) {
                                Button {
                                    if !author.username.isEmpty { creatorTarget = FinderCreatorTarget(username: author.username) }
                                } label: {
                                    HStack(spacing: 10) {
                                        FinderAvatar(urlString: author.headUrl, size: 40)
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(author.nickname.isEmpty ? author.username : author.nickname).font(.headline)
                                            if !author.signature.isEmpty {
                                                Text(author.signature).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                                            }
                                        }
                                    }
                                }
                                .buttonStyle(.plain)
                                Spacer()
                                let isFollowed = !followedUsers.contains("__unfollow_\(author.username)") && (author.followed || followedUsers.contains(author.username))
                                Button(AppLanguage.text(isFollowed ? "已关注" : "关注")) {
                                    Task { await toggleFollow(username: author.username, objectId: nil, nonceId: nil, currentlyFollowed: isFollowed) }
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                        if extHasMore {
                            HStack {
                                Spacer()
                                if loadingMore {
                                    ProgressView()
                                } else {
                                    Button(AppLanguage.text("加载更多")) {
                                        Task { await loadMore() }
                                    }
                                    .foregroundStyle(finderGreen)
                                }
                                Spacer()
                            }
                        }
                    }
                } else if tab == 2 {
                    if feeds.isEmpty {
                        let connected = workspace?.phase == .connected
                        ContentUnavailableView(
                            AppLanguage.text("视频号浏览"),
                            systemImage: "play.rectangle.on.rectangle",
                            description: Text(errorMessage ?? AppLanguage.text(connected ? "输入关键词搜索视频号作品与创作者。" : "连接微信账号后可搜索视频号。"))
                        )
                    } else {
                        ForEach(feeds) { feed in
                            finderFeedRow(feed)
                        }
                        if searchHasMore {
                            HStack {
                                Spacer()
                                if loadingMoreSearch {
                                    ProgressView()
                                } else {
                                    Button(AppLanguage.text("加载更多")) {
                                        Task { await loadMoreSearch() }
                                    }
                                    .foregroundStyle(finderGreen)
                                }
                                Spacer()
                            }
                        }
                    }
                } else {
                    if extFeeds.isEmpty {
                        let connected = workspace?.phase == .connected
                        ContentUnavailableView(
                            AppLanguage.text("暂无视频号内容"),
                            systemImage: "play.rectangle.on.rectangle",
                            description: Text(errorMessage ?? AppLanguage.text(connected ? "下拉刷新加载视频号内容。" : "连接微信账号后可浏览视频号。"))
                        )
                    } else {
                        ForEach(extFeeds) { feed in
                            finderFeedRow(feed.asFeedPayload)
                        }
                        if extHasMore {
                            HStack {
                                Spacer()
                                if loadingMore {
                                    ProgressView()
                                } else {
                                    Button(AppLanguage.text("加载更多")) {
                                        Task { await loadMore() }
                                    }
                                    .foregroundStyle(finderGreen)
                                }
                                Spacer()
                            }
                        }
                    }
                }
            }
            .refreshable { await loadCurrentTab() }
        }
        .searchable(text: $query, prompt: AppLanguage.text("搜索视频号内容、话题或账号"))
        .onSubmit(of: .search) {
            tab = 2
            Task { await search() }
        }
        .navigationTitle(AppLanguage.text("视频号"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button {
                    showTopicExplorer = true
                } label: {
                    Label(AppLanguage.text("话题"), systemImage: "number")
                }
            }
        }
        .onChange(of: tab) { _, _ in Task { await loadCurrentTab() } }
        .onChange(of: mySubTab) { _, _ in if tab == 3 { Task { await loadCurrentTab() } } }
        .task { await loadCurrentTab() }
        .alert(AppLanguage.text("提示"), isPresented: Binding(get: { statusMessage != nil }, set: { if !$0 { statusMessage = nil } })) {
            Button(AppLanguage.text("好"), role: .cancel) { statusMessage = nil }
        } message: {
            Text(statusMessage ?? "")
        }
        .sheet(item: $selectedFeedForComments) { feed in
            FinderCommentsSheet(feed: feed, workspace: workspace)
        }
        .sheet(item: $playingFeed) { feed in
            FinderVideoDetailSheet(
                feed: feed,
                workspace: workspace,
                initialLiked: isLiked(feed),
                initialFaved: isFaved(feed),
                onLikeChanged: { likeOverride[feed.objectId] = $0 },
                onFavChanged: { favOverride[feed.objectId] = $0 }
            )
        }
        .sheet(item: $creatorTarget) { target in
            FinderCreatorProfileSheet(username: target.username, workspace: workspace)
        }
        .sheet(isPresented: $showTopicExplorer) {
            FinderTopicFeedSheet(workspace: workspace)
        }
    }

    private func isLiked(_ feed: FinderFeedPayload) -> Bool {
        likeOverride[feed.objectId] ?? (feed.likedByMe ?? false)
    }

    private func isFaved(_ feed: FinderFeedPayload) -> Bool {
        favOverride[feed.objectId] ?? (feed.favByMe ?? false)
    }

    private func finderFeedRow(_ feed: FinderFeedPayload) -> some View {
        let liked = isLiked(feed)
        let faved = isFaved(feed)
        let baseLiked = feed.likedByMe ?? false
        let baseFaved = feed.favByMe ?? false
        let likeCount = Int(feed.likeCount) + (liked == baseLiked ? 0 : (liked ? 1 : -1))
        let favCount = Int(feed.favCount ?? 0) + (faved == baseFaved ? 0 : (faved ? 1 : -1))
        let isFollowed = followedUsers.contains(feed.username)
        return VStack(alignment: .leading, spacing: 8) {
            HStack {
                Button {
                    if !feed.username.isEmpty { creatorTarget = FinderCreatorTarget(username: feed.username) }
                } label: {
                    HStack(spacing: 8) {
                        FinderAvatar(urlString: feed.avatarUrl, size: 30)
                        Text(feed.nickname.isEmpty ? feed.username : feed.nickname)
                            .font(.headline)
                    }
                }
                .buttonStyle(.plain)
                Spacer()
                if !feed.username.isEmpty {
                    Button(AppLanguage.text(isFollowed ? "已关注" : "关注")) {
                        Task { await toggleFollow(username: feed.username, objectId: UInt64(feed.objectId), nonceId: feed.nonceId, currentlyFollowed: isFollowed) }
                    }
                    .buttonStyle(.bordered)
                    .font(.caption)
                }
            }
            Button {
                playingFeed = feed
            } label: {
                FinderCoverThumb(coverUrl: feed.coverUrl, durationSecs: feed.durationSecs)
            }
            .buttonStyle(.plain)
            if !feed.description.isEmpty {
                Text(feed.description).font(.subheadline).lineLimit(2)
            }
            HStack(spacing: 18) {
                Button {
                    Task { await toggleLike(objectId: feed.objectId, nonceId: feed.nonceId, currentlyLiked: liked) }
                } label: {
                    Label("\(likeCount)", systemImage: liked ? "heart.fill" : "heart")
                        .foregroundStyle(liked ? .pink : .secondary)
                }
                .buttonStyle(.borderless)
                Button {
                    selectedFeedForComments = feed
                } label: {
                    Label("\(feed.commentCount)", systemImage: "bubble.right")
                }
                .buttonStyle(.borderless)
                Button {
                    Task { await toggleFav(feed: feed, currentlyFaved: faved) }
                } label: {
                    Label("\(favCount)", systemImage: faved ? "star.fill" : "star")
                        .foregroundStyle(faved ? Color.yellow : Color.secondary)
                }
                .buttonStyle(.borderless)
                Spacer()
            }
            .font(.caption)
            .foregroundStyle(.secondary)
        }
        .padding(.vertical, 4)
    }

    private func currentParams() -> [String: Any]? {
        switch tab {
        case 0: return ["op": "stream", "tab_type": 0]
        case 1: return ["op": "stream", "tab_type": 3]
        case 3:
            switch mySubTab {
            case 0: return ["op": "follow_list"]
            case 1: return ["op": "liked_list"]
            default: return ["op": "history"]
            }
        default: return nil
        }
    }

    private func loadCurrentTab() async {
        guard let workspace, workspace.phase == .connected else { return }
        guard let params = currentParams() else { return }
        searching = true
        errorMessage = nil
        defer { searching = false }
        switch await workspace.callMobileFeature("finder_ext_action", params: params) {
        case .success(let reply):
            if tab == 3 && mySubTab == 0 {
                myAuthors = reply.finderExt?.authors ?? []
                extHasMore = reply.finderExt?.hasMore ?? false
                extBuffer = reply.finderExt?.lastBufferBase64
            } else {
                extFeeds = reply.finderExt?.feeds ?? []
                extHasMore = reply.finderExt?.hasMore ?? false
                extBuffer = reply.finderExt?.lastBufferBase64
            }
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func loadMore() async {
        guard let workspace, workspace.phase == .connected, !loadingMore,
              var params = currentParams(), let buffer = extBuffer, !buffer.isEmpty else { return }
        params["last_buffer_base64"] = buffer
        loadingMore = true
        defer { loadingMore = false }
        switch await workspace.callMobileFeature("finder_ext_action", params: params) {
        case .success(let reply):
            if tab == 3 && mySubTab == 0 {
                let incoming = reply.finderExt?.authors ?? []
                var seen = Set(myAuthors.map(\.id))
                for author in incoming where !seen.contains(author.id) {
                    myAuthors.append(author)
                    seen.insert(author.id)
                }
            } else {
                let incoming = reply.finderExt?.feeds ?? []
                var seen = Set(extFeeds.map { $0.id })
                for f in incoming where !seen.contains(f.id) {
                    extFeeds.append(f)
                    seen.insert(f.id)
                }
            }
            extHasMore = reply.finderExt?.hasMore ?? false
            extBuffer = reply.finderExt?.lastBufferBase64
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func search() async {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可搜索视频号。")
            return
        }
        searching = true
        errorMessage = nil
        searchHasMore = false
        searchLastBuffer = nil
        searchOffset = 0
        let res = await workspace.callMobileFeature("finder_action", params: [
            "op": "search",
            "query": q,
            "offset": 0,
        ])
        searching = false
        switch res {
        case .success(let reply):
            feeds = reply.finder?.feeds ?? []
            searchHasMore = reply.finder?.hasMore ?? false
            searchLastBuffer = reply.finder?.lastBufferBase64
            searchOffset = reply.finder?.offset ?? 0
            if feeds.isEmpty { errorMessage = AppLanguage.text("未找到相关视频号内容") }
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func loadMoreSearch() async {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty, let workspace, workspace.phase == .connected,
              searchHasMore, !loadingMoreSearch else { return }
        loadingMoreSearch = true
        defer { loadingMoreSearch = false }
        var params: [String: Any] = [
            "op": "search",
            "query": q,
            "offset": searchOffset,
        ]
        if let buf = searchLastBuffer, !buf.isEmpty {
            params["last_buffer_base64"] = buf
        }
        switch await workspace.callMobileFeature("finder_action", params: params) {
        case .success(let reply):
            let incoming = reply.finder?.feeds ?? []
            var seen = Set(feeds.map { $0.id })
            for f in incoming where !seen.contains(f.id) {
                feeds.append(f)
                seen.insert(f.id)
            }
            searchHasMore = reply.finder?.hasMore ?? false
            searchLastBuffer = reply.finder?.lastBufferBase64
            searchOffset = reply.finder?.offset ?? searchOffset
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func toggleLike(objectId: String, nonceId: String, currentlyLiked: Bool) async {
        if let msg = await FinderActions.like(workspace: workspace, objectId: objectId, nonceId: nonceId, cancel: currentlyLiked) {
            statusMessage = msg
        } else {
            likeOverride[objectId] = !currentlyLiked
        }
    }

    private func toggleFav(feed: FinderFeedPayload, currentlyFaved: Bool) async {
        if let msg = await FinderActions.fav(workspace: workspace, objectId: feed.objectId, nonceId: feed.nonceId, cancel: currentlyFaved) {
            statusMessage = msg
        } else {
            favOverride[feed.objectId] = !currentlyFaved
        }
    }

    private func toggleFollow(username: String, objectId: UInt64?, nonceId: String?, currentlyFollowed: Bool) async {
        guard let workspace, workspace.phase == .connected, !username.isEmpty else { return }
        var params: [String: Any] = [
            "op": "follow",
            "username": username,
            "cancel": currentlyFollowed,
        ]
        if let objectId { params["object_id"] = objectId }
        if let nonceId { params["nonce_id"] = nonceId }
        switch await workspace.callMobileFeature("finder_ext_action", params: params) {
        case .success:
            if currentlyFollowed {
                followedUsers.remove(username)
                followedUsers.insert("__unfollow_\(username)")
            } else {
                followedUsers.remove("__unfollow_\(username)")
                followedUsers.insert(username)
            }
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}

@MainActor
struct FinderCreatorProfileSheet: View {
    let username: String
    let workspace: NativeWorkspace?
    var initialCreator: FinderCreatorProfilePayload? = nil
    var initialFeeds: [FinderFeedPayload] = []
    @Environment(\.dismiss) private var dismiss

    @State private var loading = true
    @State private var creator: FinderCreatorProfilePayload?
    @State private var feeds: [FinderFeedPayload] = []
    @State private var errorMessage: String?
    @State private var playingFeed: FinderFeedPayload?
    @State private var hasMore = false
    @State private var lastBuffer: String?
    @State private var loadingMore = false

    init(
        username: String,
        workspace: NativeWorkspace?,
        initialCreator: FinderCreatorProfilePayload? = nil,
        initialFeeds: [FinderFeedPayload] = []
    ) {
        self.username = username
        self.workspace = workspace
        self.initialCreator = initialCreator
        self.initialFeeds = initialFeeds
        _creator = State(initialValue: initialCreator)
        _feeds = State(initialValue: initialFeeds)
    }

    var body: some View {
        NavigationStack {
            List {
                if loading && creator == nil && feeds.isEmpty {
                    HStack { ProgressView(); Text(AppLanguage.text("正在加载创作者主页…")) }
                } else if let errorMessage, creator == nil && feeds.isEmpty {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(errorMessage).foregroundStyle(.red).font(.footnote)
                        Button(AppLanguage.text("重试")) { Task { await load() } }
                            .buttonStyle(.bordered)
                    }
                } else {
                    if let creator {
                        Section {
                            HStack(spacing: 12) {
                                FinderAvatar(urlString: creator.avatarUrl, size: 64)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(creator.nickname.isEmpty ? creator.username : creator.nickname).font(.title3.bold())
                                    if !creator.signature.isEmpty {
                                        Text(creator.signature).font(.footnote).foregroundStyle(.secondary).lineLimit(3)
                                    }
                                    HStack(spacing: 14) {
                                        Text(AppLanguage.text("粉丝 \(creator.fansCount)"))
                                        Text(AppLanguage.text("作品 \(creator.feedCount)"))
                                    }
                                    .font(.caption)
                                    .foregroundStyle(finderGreen)
                                }
                            }
                        }
                    }
                    Section(AppLanguage.text("作品")) {
                        if feeds.isEmpty {
                            Text(AppLanguage.text("暂无作品")).foregroundStyle(.secondary)
                        }
                        ForEach(feeds) { feed in
                            Button {
                                playingFeed = feed
                            } label: {
                                VStack(alignment: .leading, spacing: 6) {
                                    FinderCoverThumb(coverUrl: feed.coverUrl, durationSecs: feed.durationSecs)
                                    if !feed.description.isEmpty {
                                        Text(feed.description).font(.subheadline).lineLimit(2).foregroundStyle(.primary)
                                    }
                                    HStack(spacing: 14) {
                                        Label("\(feed.likeCount)", systemImage: "heart")
                                        Label("\(feed.commentCount)", systemImage: "bubble.right")
                                        Label("\(feed.favCount ?? 0)", systemImage: "star")
                                    }
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                }
                            }
                            .buttonStyle(.plain)
                        }
                        if hasMore, (lastBuffer != nil || !feeds.isEmpty) {
                            HStack {
                                Spacer()
                                if loadingMore {
                                    ProgressView()
                                } else {
                                    Button(AppLanguage.text("加载更多")) {
                                        Task { await loadMore() }
                                    }
                                    .foregroundStyle(finderGreen)
                                }
                                Spacer()
                            }
                        }
                    }
                }
            }
            .navigationTitle(AppLanguage.text("创作者主页"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .task { await load() }
            .sheet(item: $playingFeed) { feed in
                FinderVideoDetailSheet(
                    feed: feed,
                    workspace: workspace,
                    initialLiked: feed.likedByMe ?? false,
                    initialFaved: feed.favByMe ?? false,
                    onLikeChanged: { _ in },
                    onFavChanged: { _ in }
                )
            }
        }
    }

    private func load() async {
        guard let workspace, workspace.phase == .connected else {
            loading = false
            errorMessage = AppLanguage.text("连接微信账号后可查看创作者主页。")
            return
        }
        loading = true
        errorMessage = nil
        hasMore = false
        lastBuffer = nil
        defer { loading = false }
        switch await workspace.callMobileFeature("finder_action", params: ["op": "user_page", "username": username]) {
        case .success(let reply):
            creator = reply.finder?.creator ?? initialCreator
            let fetched = reply.finder?.feeds ?? []
            feeds = fetched.isEmpty ? initialFeeds : fetched
            hasMore = reply.finder?.hasMore ?? false
            lastBuffer = reply.finder?.lastBufferBase64
        case .failure(let err):
            if creator == nil {
                creator = initialCreator
            }
            if feeds.isEmpty {
                feeds = initialFeeds
            }
            if creator == nil && feeds.isEmpty {
                errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
            }
        }
    }

    private func loadMore() async {
        guard let workspace, workspace.phase == .connected, hasMore, !loadingMore else { return }
        loadingMore = true
        defer { loadingMore = false }
        var params: [String: Any] = ["op": "user_page", "username": username]
        if let buf = lastBuffer, !buf.isEmpty {
            params["last_buffer_base64"] = buf
        }
        if let lastIdStr = feeds.last?.objectId, let oid = UInt64(lastIdStr), oid > 0 {
            params["object_id"] = oid
        }
        switch await workspace.callMobileFeature("finder_action", params: params) {
        case .success(let reply):
            let incoming = reply.finder?.feeds ?? []
            var seen = Set(feeds.map { $0.id })
            for f in incoming where !seen.contains(f.id) {
                feeds.append(f)
                seen.insert(f.id)
            }
            hasMore = reply.finder?.hasMore ?? false
            lastBuffer = reply.finder?.lastBufferBase64
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}

@MainActor
struct FinderVideoDetailSheet: View {
    let feed: FinderFeedPayload
    let workspace: NativeWorkspace?
    let onLikeChanged: (Bool) -> Void
    let onFavChanged: (Bool) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var liked: Bool
    @State private var faved: Bool
    @State private var likeDelta = 0
    @State private var favDelta = 0
    @State private var loading = true
    @State private var player: AVPlayer?
    @State private var streamLoader: FinderVideoStreamLoader?
    @State private var isSheetActive = false
    @State private var prepareGeneration = UUID()
    @State private var errorMessage: String?
    @State private var statusMessage: String?
    @State private var showComments = false

    init(
        feed: FinderFeedPayload,
        workspace: NativeWorkspace?,
        initialLiked: Bool,
        initialFaved: Bool,
        onLikeChanged: @escaping (Bool) -> Void,
        onFavChanged: @escaping (Bool) -> Void
    ) {
        self.feed = feed
        self.workspace = workspace
        self.onLikeChanged = onLikeChanged
        self.onFavChanged = onFavChanged
        _liked = State(initialValue: initialLiked)
        _faved = State(initialValue: initialFaved)
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    ZStack {
                        Color.black
                        if let player {
                            VideoPlayer(player: player)
                        } else if loading {
                            VStack(spacing: 8) {
                                ProgressView().tint(.white)
                                Text(AppLanguage.text("正在准备视频…")).font(.caption).foregroundStyle(.white.opacity(0.8))
                            }
                        } else if let errorMessage {
                            VStack(spacing: 8) {
                                Text(errorMessage).font(.footnote).foregroundStyle(.white).multilineTextAlignment(.center)
                                Button(AppLanguage.text("重试")) { Task { await prepare() } }
                                    .buttonStyle(.borderedProminent)
                                    .tint(finderGreen)
                            }
                            .padding()
                        }
                    }
                    .aspectRatio(9.0 / 16.0, contentMode: .fit)
                    .frame(maxHeight: 460)
                    .frame(maxWidth: .infinity)

                    HStack(spacing: 8) {
                        FinderAvatar(urlString: feed.avatarUrl, size: 32)
                        Text(feed.nickname.isEmpty ? feed.username : feed.nickname).font(.headline)
                    }
                    .padding(.horizontal)
                    if !feed.description.isEmpty {
                        Text(feed.description).font(.subheadline).padding(.horizontal)
                    }
                    HStack(spacing: 24) {
                        Button {
                            Task { await toggleLike() }
                        } label: {
                            Label("\(Int(feed.likeCount) + likeDelta)", systemImage: liked ? "heart.fill" : "heart")
                                .foregroundStyle(liked ? .pink : finderGreen)
                        }
                        Button {
                            Task { await toggleFav() }
                        } label: {
                            Label("\(Int(feed.favCount ?? 0) + favDelta)", systemImage: faved ? "star.fill" : "star")
                                .foregroundStyle(faved ? Color.yellow : finderGreen)
                        }
                        Button {
                            showComments = true
                        } label: {
                            Label("\(feed.commentCount)", systemImage: "bubble.right")
                                .foregroundStyle(finderGreen)
                        }
                        Spacer()
                    }
                    .buttonStyle(.borderless)
                    .padding(.horizontal)
                    if let statusMessage {
                        Text(statusMessage).font(.footnote).foregroundStyle(.red).padding(.horizontal)
                    }
                }
                .padding(.vertical)
            }
            .navigationTitle(AppLanguage.text("视频"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .task {
                isSheetActive = true
                await prepare()
            }
            .onDisappear {
                isSheetActive = false
                prepareGeneration = UUID()
                player?.pause()
                player = nil
                streamLoader?.invalidate()
                streamLoader = nil
            }
            .sheet(isPresented: $showComments) {
                FinderCommentsSheet(feed: feed, workspace: workspace)
            }
        }
    }

    private func prepare() async {
        let generation = UUID()
        prepareGeneration = generation
        loading = true
        errorMessage = nil
        player?.pause()
        player = nil
        streamLoader?.invalidate()
        streamLoader = nil
        defer {
            if prepareGeneration == generation {
                loading = false
            }
        }
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可播放视频号视频。")
            return
        }
        var firstErr: String?
        if let mediaUrl = feed.mediaUrl, !mediaUrl.isEmpty {
            switch await FinderVideoStreamLoader.prepare(
                workspace: workspace,
                mediaUrl: mediaUrl,
                decodeKey: feed.decodeKey ?? ""
            ) {
            case .success(let (p, loader)):
                guard !Task.isCancelled, isSheetActive, prepareGeneration == generation else {
                    p.pause()
                    loader.invalidate()
                    return
                }
                streamLoader = loader
                player = p
                p.play()
                return
            case .failure(let err):
                guard !Task.isCancelled, isSheetActive, prepareGeneration == generation else { return }
                firstErr = err.message
            }
        }
        guard !Task.isCancelled, isSheetActive, prepareGeneration == generation else { return }
        if let oid = UInt64(feed.objectId), oid != 0 {
            var detailParams: [String: Any] = [
                "op": "detail",
                "object_id": oid,
                "nonce_id": feed.nonceId,
            ]
            if !feed.username.isEmpty {
                detailParams["username"] = feed.username
            }
            let detailOutcome = await workspace.callMobileFeature("finder_action", params: detailParams)
            guard !Task.isCancelled, isSheetActive, prepareGeneration == generation else { return }
            if case .success(let detailReply) = detailOutcome,
               let refreshed = detailReply.finder?.feeds.first,
               let freshUrl = refreshed.mediaUrl, !freshUrl.isEmpty {
                switch await FinderVideoStreamLoader.prepare(
                    workspace: workspace,
                    mediaUrl: freshUrl,
                    decodeKey: refreshed.decodeKey ?? ""
                ) {
                case .success(let (p, loader)):
                    guard !Task.isCancelled, isSheetActive, prepareGeneration == generation else {
                        p.pause()
                        loader.invalidate()
                        return
                    }
                    streamLoader = loader
                    player = p
                    p.play()
                    return
                case .failure(let err):
                    guard !Task.isCancelled, isSheetActive, prepareGeneration == generation else { return }
                    errorMessage = err.message
                    return
                }
            }
        }
        guard !Task.isCancelled, isSheetActive, prepareGeneration == generation else { return }
        errorMessage = firstErr ?? (feed.mediaUrl?.isEmpty != false ? AppLanguage.text("该视频暂无可播放地址") : AppLanguage.text("视频准备失败，请重试"))
    }

    private func toggleLike() async {
        let cancel = liked
        if let msg = await FinderActions.like(workspace: workspace, objectId: feed.objectId, nonceId: feed.nonceId, cancel: cancel) {
            statusMessage = msg
        } else {
            statusMessage = nil
            liked = !cancel
            likeDelta += cancel ? -1 : 1
            onLikeChanged(liked)
        }
    }

    private func toggleFav() async {
        let cancel = faved
        if let msg = await FinderActions.fav(workspace: workspace, objectId: feed.objectId, nonceId: feed.nonceId, cancel: cancel) {
            statusMessage = msg
        } else {
            statusMessage = nil
            faved = !cancel
            favDelta += cancel ? -1 : 1
            onFavChanged(faved)
        }
    }
}

@MainActor
private struct FinderCommentsSheet: View {
    let feed: FinderFeedPayload
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    @State private var comments: [FinderCommentPayload] = []
    @State private var draftComment = ""
    @State private var posting = false
    @State private var loading = true
    @State private var loadingMore = false
    @State private var hasMore = false
    @State private var lastBuffer: String?
    @State private var errorMessage: String?

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                List {
                    if loading {
                        ProgressView(AppLanguage.text("正在加载评论…"))
                    } else if comments.isEmpty {
                        Text(errorMessage ?? AppLanguage.text("暂无评论"))
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(Array(comments.enumerated()), id: \.offset) { _, c in
                            VStack(alignment: .leading, spacing: 4) {
                                HStack {
                                    Text(c.nickname).font(.subheadline.bold())
                                    Spacer()
                                    Label("\(c.likeCount)", systemImage: "heart")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                                Text(c.content).font(.subheadline)
                            }
                            .padding(.vertical, 3)
                        }
                        if hasMore {
                            HStack {
                                Spacer()
                                if loadingMore {
                                    ProgressView()
                                } else {
                                    Button(AppLanguage.text("加载更多评论")) {
                                        Task { await loadMore() }
                                    }
                                    .foregroundStyle(finderGreen)
                                }
                                Spacer()
                            }
                        }
                    }
                }

                HStack(spacing: 8) {
                    TextField(AppLanguage.text("发表评论…"), text: $draftComment)
                        .textFieldStyle(.roundedBorder)
                    Button(AppLanguage.text("发送")) {
                        Task { await postComment() }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(posting || draftComment.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
                .padding()
                .background(.bar)
            }
            .navigationTitle(AppLanguage.text("评论区"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .task { await load() }
        }
    }

    private func load() async {
        guard let workspace, workspace.phase == .connected, let oid = UInt64(feed.objectId) else {
            loading = false
            errorMessage = AppLanguage.text("连接微信账号后可读取评论区")
            return
        }
        loading = true
        errorMessage = nil
        let res = await workspace.callMobileFeature("finder_action", params: [
            "op": "comments",
            "object_id": oid,
            "username": feed.username,
            "nonce_id": feed.nonceId,
        ])
        loading = false
        switch res {
        case .success(let reply):
            comments = reply.finder?.comments ?? []
            hasMore = reply.finder?.hasMore ?? false
            lastBuffer = reply.finder?.lastBufferBase64
        case .failure(let err):
            errorMessage = err.message
        }
    }

    private func loadMore() async {
        guard let workspace, workspace.phase == .connected,
              let oid = UInt64(feed.objectId),
              hasMore, !loadingMore,
              let buffer = lastBuffer, !buffer.isEmpty else { return }
        loadingMore = true
        defer { loadingMore = false }
        let res = await workspace.callMobileFeature("finder_action", params: [
            "op": "comments",
            "object_id": oid,
            "username": feed.username,
            "nonce_id": feed.nonceId,
            "last_buffer_base64": buffer,
        ])
        switch res {
        case .success(let reply):
            let incoming = reply.finder?.comments ?? []
            var seen = Set(comments.map(\.id))
            for item in incoming where !seen.contains(item.id) {
                comments.append(item)
                seen.insert(item.id)
            }
            hasMore = reply.finder?.hasMore ?? false
            lastBuffer = reply.finder?.lastBufferBase64
        case .failure(let err):
            errorMessage = err.message
        }
    }

    private func postComment() async {
        let text = draftComment.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, let workspace, workspace.phase == .connected, let oid = UInt64(feed.objectId) else { return }
        posting = true
        defer { posting = false }
        switch await workspace.callMobileFeature("finder_ext_action", params: [
            "op": "comment_post",
            "object_id": oid,
            "nonce_id": feed.nonceId,
            "content": text,
        ]) {
        case .success:
            draftComment = ""
            await load()
        case .failure(let err):
            errorMessage = err.message
        }
    }
}

@MainActor
private struct FinderTopicFeedSheet: View {
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    @State private var topicInput = ""
    @State private var activeTopic = ""
    @State private var feeds: [FinderExtFeedPayload] = []
    @State private var loading = false
    @State private var loadingMore = false
    @State private var hasMore = false
    @State private var lastBuffer: String?
    @State private var errorMessage: String?
    @State private var playingFeed: FinderFeedPayload?
    @State private var commentsFeed: FinderFeedPayload?
    @State private var creatorTarget: FinderCreatorTarget?
    @State private var likeOverride: [String: Bool] = [:]
    @State private var favOverride: [String: Bool] = [:]

    private static let suggestedTopics = ["日常", "旅行", "美食", "音乐", "运动", "科技", "摄影"]

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 8) {
                        TextField(AppLanguage.text("输入话题关键词，例如：旅行"), text: $topicInput)
                            .textFieldStyle(.roundedBorder)
                            .submitLabel(.search)
                            .onSubmit {
                                Task { await loadTopic(topicInput) }
                            }
                        Button(AppLanguage.text("浏览")) {
                            Task { await loadTopic(topicInput) }
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(finderGreen)
                        .disabled(topicInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || loading)
                    }

                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(Self.suggestedTopics, id: \.self) { tag in
                                let selected = activeTopic == tag
                                Button("# \(tag)") {
                                    topicInput = tag
                                    Task { await loadTopic(tag) }
                                }
                                .font(.caption.weight(.medium))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .background(selected ? finderGreen.opacity(0.18) : Color(.tertiarySystemFill), in: Capsule())
                                .foregroundStyle(selected ? finderGreen : .primary)
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
                .padding()
                .background(Color(.secondarySystemGroupedBackground))

                List {
                    if loading && feeds.isEmpty {
                        HStack(spacing: 10) {
                            ProgressView()
                            Text(AppLanguage.text("正在加载话题内容…")).foregroundStyle(.secondary)
                        }
                    } else if feeds.isEmpty {
                        ContentUnavailableView(
                            AppLanguage.text("视频号话题广场"),
                            systemImage: "number.square",
                            description: Text(errorMessage ?? AppLanguage.text("选择或输入话题名称，浏览该话题下的热门视频。"))
                        )
                    } else {
                        if let errorMessage {
                            Text(errorMessage).font(.footnote).foregroundStyle(.orange)
                        }
                        ForEach(feeds) { extFeed in
                            let feed = extFeed.asFeedPayload
                            let liked = likeOverride[feed.objectId] ?? (feed.likedByMe ?? false)
                            let faved = favOverride[feed.objectId] ?? (feed.favByMe ?? false)
                            VStack(alignment: .leading, spacing: 8) {
                                Button {
                                    if !feed.username.isEmpty { creatorTarget = FinderCreatorTarget(username: feed.username) }
                                } label: {
                                    HStack(spacing: 8) {
                                        FinderAvatar(urlString: feed.avatarUrl, size: 28)
                                        Text(feed.nickname.isEmpty ? feed.username : feed.nickname).font(.headline)
                                    }
                                }
                                .buttonStyle(.plain)
                                Button {
                                    playingFeed = feed
                                } label: {
                                    FinderCoverThumb(coverUrl: feed.coverUrl, durationSecs: feed.durationSecs)
                                }
                                .buttonStyle(.plain)
                                if !feed.description.isEmpty {
                                    Text(feed.description).font(.subheadline).lineLimit(2)
                                }
                                HStack(spacing: 18) {
                                    Button {
                                        Task {
                                            if let err = await FinderActions.like(workspace: workspace, objectId: feed.objectId, nonceId: feed.nonceId, cancel: liked) {
                                                errorMessage = err
                                            } else {
                                                likeOverride[feed.objectId] = !liked
                                            }
                                        }
                                    } label: {
                                        Label("\(feed.likeCount)", systemImage: liked ? "heart.fill" : "heart")
                                            .foregroundStyle(liked ? .pink : .secondary)
                                    }
                                    .buttonStyle(.borderless)
                                    Button {
                                        commentsFeed = feed
                                    } label: {
                                        Label("\(feed.commentCount)", systemImage: "bubble.right")
                                    }
                                    .buttonStyle(.borderless)
                                    Button {
                                        Task {
                                            if let err = await FinderActions.fav(workspace: workspace, objectId: feed.objectId, nonceId: feed.nonceId, cancel: faved) {
                                                errorMessage = err
                                            } else {
                                                favOverride[feed.objectId] = !faved
                                            }
                                        }
                                    } label: {
                                        Label("\(feed.favCount ?? 0)", systemImage: faved ? "star.fill" : "star")
                                            .foregroundStyle(faved ? .yellow : .secondary)
                                    }
                                    .buttonStyle(.borderless)
                                    Spacer()
                                }
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            }
                            .padding(.vertical, 4)
                        }
                        if hasMore {
                            HStack {
                                Spacer()
                                if loadingMore {
                                    ProgressView()
                                } else {
                                    Button(AppLanguage.text("加载更多")) {
                                        Task { await loadMore() }
                                    }
                                    .foregroundStyle(finderGreen)
                                }
                                Spacer()
                            }
                        }
                    }
                }
                .listStyle(.plain)
            }
            .navigationTitle(activeTopic.isEmpty ? AppLanguage.text("话题探索") : "# \(activeTopic)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .sheet(item: $playingFeed) { feed in
                FinderVideoDetailSheet(
                    feed: feed,
                    workspace: workspace,
                    initialLiked: likeOverride[feed.objectId] ?? (feed.likedByMe ?? false),
                    initialFaved: favOverride[feed.objectId] ?? (feed.favByMe ?? false),
                    onLikeChanged: { likeOverride[feed.objectId] = $0 },
                    onFavChanged: { favOverride[feed.objectId] = $0 }
                )
            }
            .sheet(item: $commentsFeed) { feed in
                FinderCommentsSheet(feed: feed, workspace: workspace)
            }
            .sheet(item: $creatorTarget) { target in
                FinderCreatorProfileSheet(username: target.username, workspace: workspace)
            }
        }
    }

    private func loadTopic(_ raw: String) async {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可浏览视频号话题。")
            return
        }
        activeTopic = trimmed
        loading = true
        errorMessage = nil
        hasMore = false
        lastBuffer = nil
        defer { loading = false }
        switch await workspace.callMobileFeature("finder_ext_action", params: [
            "op": "topic",
            "topic": trimmed,
        ]) {
        case .success(let reply):
            feeds = reply.finderExt?.feeds ?? []
            hasMore = reply.finderExt?.hasMore ?? false
            lastBuffer = reply.finderExt?.lastBufferBase64
            if feeds.isEmpty {
                errorMessage = AppLanguage.text("该话题下暂无视频内容")
            }
        case .failure(let err):
            feeds = []
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func loadMore() async {
        guard let workspace, workspace.phase == .connected,
              !activeTopic.isEmpty, hasMore, !loadingMore,
              let buffer = lastBuffer, !buffer.isEmpty else { return }
        loadingMore = true
        defer { loadingMore = false }
        switch await workspace.callMobileFeature("finder_ext_action", params: [
            "op": "topic",
            "topic": activeTopic,
            "last_buffer_base64": buffer,
        ]) {
        case .success(let reply):
            let incoming = reply.finderExt?.feeds ?? []
            var seen = Set(feeds.map(\.id))
            for f in incoming where !seen.contains(f.id) {
                feeds.append(f)
                seen.insert(f.id)
            }
            hasMore = reply.finderExt?.hasMore ?? false
            lastBuffer = reply.finderExt?.lastBufferBase64
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}

// MARK: - 2. 卡包（只读）与微信运动

@MainActor
struct CardAndWeRunPanel: View {
    enum InitialSection: Int { case werun = 0, cardPack = 1 }

    let store: DemoStore?
    let workspace: NativeWorkspace?
    private let lockSection: Bool

    init(store: DemoStore? = nil, workspace: NativeWorkspace?,
         initialSection: InitialSection = .werun, lockSection: Bool = false) {
        self.store = store
        self.workspace = workspace
        self.lockSection = lockSection
        _section = State(initialValue: initialSection.rawValue)
    }

    @State private var section: Int
    @State private var ranks: [WeRunRankItem] = []
    @State private var rankMeta: WeRunRankMetaPayload?
    @State private var cards: [CardPackItem] = []
    @State private var loading = false
    @State private var likingUsers: Set<String> = []
    @State private var showWeRunTools = false
    @State private var selectedHomeTarget: WeRunHomeNavTarget?
    @State private var errorMessage: String?

    var body: some View {
        let isConnected = workspace?.phase == .connected
        VStack(spacing: 0) {
            if !lockSection {
                Picker(AppLanguage.text("模块"), selection: $section) {
                    Text(AppLanguage.text("微信运动")).tag(0)
                    Text(AppLanguage.text("卡包（只读）")).tag(1)
                }
                .pickerStyle(.segmented)
                .padding()
            }

            List {
                if loading {
                    ProgressView(AppLanguage.text("正在读取…"))
                } else if section == 0 {
                    if let errorMessage, !ranks.isEmpty {
                        Section {
                            Text(errorMessage)
                                .font(.footnote)
                                .foregroundStyle(.orange)
                        }
                    }
                    if ranks.isEmpty {
                        ContentUnavailableView(
                            AppLanguage.text("微信运动排行榜"),
                            systemImage: "figure.walk",
                            description: Text(
                                errorMessage ?? AppLanguage.text(
                                    isConnected
                                        ? "暂无今日步数排行数据（请确认手机微信已开启「微信运动」并同步步数）。"
                                        : "连接微信账号后可查看步数排行榜。"
                                )
                            )
                        )
                    } else {
                        if let champion = ranks.first {
                            Section {
                                championHeroBanner(champion)
                            }
                            .listRowInsets(EdgeInsets())
                            .listRowBackground(Color.clear)
                        }
                        if let summary = summaryEntry {
                            Section {
                                summaryHeaderCard(summary)
                            }
                            .listRowInsets(EdgeInsets())
                            .listRowBackground(Color.clear)
                        }
                        Section(AppLanguage.text("今日好友步数排行")) {
                            ForEach(ranks) { item in
                                weRunRow(item)
                            }
                        }
                    }
                    WeRunHealthKitSyncSection(workspace: workspace) {
                        await load()
                    }
                } else {
                    if cards.isEmpty {
                        ContentUnavailableView(
                            AppLanguage.text("卡包"),
                            systemImage: "creditcard",
                            description: Text(
                                errorMessage ?? AppLanguage.text(
                                    isConnected
                                        ? "当前卡包暂无可展示卡券。"
                                        : "连接微信账号后可查看卡包。"
                                )
                            )
                        )
                    } else {
                        ForEach(cards) { card in
                            VStack(alignment: .leading, spacing: 4) {
                                HStack {
                                    Text(card.title).font(.headline)
                                    Spacer()
                                    Text(card.cardType).font(.caption).foregroundStyle(.secondary)
                                }
                                if !card.brandName.isEmpty || !card.subtitle.isEmpty {
                                    Text("\(card.brandName) · \(card.subtitle)")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .padding(.vertical, 3)
                        }
                    }
                }
            }
        }
        .navigationTitle(AppLanguage.text(lockSection ? (section == 1 ? "卡包" : "微信运动") : "卡包与微信运动"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .primaryAction) {
                if section == 0 {
                    Button {
                        showWeRunTools = true
                    } label: {
                        Image(systemName: "chart.bar.xaxis")
                    }
                }
                Button {
                    Task { await load() }
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
                .disabled(loading)
            }
        }
        .sheet(isPresented: $showWeRunTools) {
            WeRunHistoryAndSettingsSheet(
                store: store,
                workspace: workspace,
                initialCoverUrl: rankMeta?.myCoverUrl,
                championCoverUrl: rankMeta?.championCoverUrl
            )
        }
        .navigationDestination(item: $selectedHomeTarget) { target in
            WeRunUserHomeView(
                target: target,
                store: store,
                workspace: workspace
            )
        }
        .refreshable { await load() }
        .onChange(of: section) { _, _ in Task { await load() } }
        .task { await load() }
    }

    private var summaryEntry: WeRunRankItem? {
        if let account = workspace?.account,
           let me = ranks.first(where: { $0.username == account }) {
            return me
        }
        return ranks.first
    }

    private func makeHomeTarget(for item: WeRunRankItem) -> WeRunHomeNavTarget {
        WeRunHomeNavTarget(
            username: item.username,
            displayName: displayName(for: item),
            initialSteps: item.steps,
            initialRank: item.rank,
            initialLikeCount: item.likeCount,
            initialIsLiked: item.likedByMe ?? false,
            initialCoverUrl: item.rank == 1 ? rankMeta?.championCoverUrl : (item.username == workspace?.account ? rankMeta?.myCoverUrl : nil),
            rankId: rankMeta?.rankId,
            initialDonationUrl: rankMeta?.donationUrl
        )
    }

    private func championHeroBanner(_ champion: WeRunRankItem) -> some View {
        let coverStr = (rankMeta?.championCoverUrl ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let coverURL = URL(string: coverStr)
        return Button {
            selectedHomeTarget = makeHomeTarget(for: champion)
        } label: {
            ZStack(alignment: .bottomLeading) {
                Group {
                    if let coverURL, !coverStr.isEmpty {
                        AsyncImage(url: coverURL) { phase in
                            switch phase {
                            case .success(let image):
                                image.resizable().scaledToFill()
                            default:
                                championFallbackGradient
                            }
                        }
                    } else {
                        championFallbackGradient
                    }
                }
                .frame(maxWidth: .infinity)
                .frame(height: 205)
                .clipped()

                LinearGradient(
                    colors: [.clear, .black.opacity(0.25), .black.opacity(0.72)],
                    startPoint: .top,
                    endPoint: .bottom
                )
                .frame(height: 205)

                HStack(alignment: .center, spacing: 10) {
                    Avatar(chat: chatProxy(for: champion), size: 36, store: store, workspace: workspace)
                        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                        .overlay(
                            RoundedRectangle(cornerRadius: 6, style: .continuous)
                                .stroke(Color.white.opacity(0.85), lineWidth: 1.5)
                        )
                    VStack(alignment: .leading, spacing: 2) {
                        Text("\(displayName(for: champion)) \(AppLanguage.text("占领了封面"))")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(.white)
                            .lineLimit(1)
                        if let motto = rankMeta?.championMotto, !motto.isEmpty {
                            Text(motto)
                                .font(.caption2)
                                .foregroundStyle(.white.opacity(0.82))
                                .lineLimit(1)
                        }
                    }
                    Spacer()
                    Text("\(champion.steps) \(AppLanguage.text("步"))")
                        .font(.subheadline.weight(.semibold).monospacedDigit())
                        .foregroundStyle(.white)
                }
                .padding(.horizontal, 14)
                .padding(.bottom, 12)
            }
            .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        }
        .buttonStyle(.plain)
    }

    private var championFallbackGradient: some View {
        LinearGradient(
            colors: [
                Color(red: 0.10, green: 0.24, blue: 0.22),
                Color(red: 0.05, green: 0.14, blue: 0.16),
            ],
            startPoint: .topLeading,
            endPoint: .bottomTrailing
        )
    }

    private func summaryHeaderCard(_ entry: WeRunRankItem) -> some View {
        let isMe = entry.username == workspace?.account
        return Button {
            selectedHomeTarget = makeHomeTarget(for: entry)
        } label: {
            HStack(spacing: 12) {
                Avatar(chat: chatProxy(for: entry), size: 48, store: store, workspace: workspace)
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 6) {
                        Text(displayName(for: entry))
                            .font(.headline)
                            .foregroundStyle(.primary)
                        if isMe {
                            Text(AppLanguage.text("我"))
                                .font(.caption2.weight(.semibold))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Color.teal.opacity(0.16), in: Capsule())
                                .foregroundStyle(.teal)
                        }
                    }
                    Text(AppLanguage.text("第 \(entry.rank) 名 · 收到 \(entry.likeCount) 个赞 · 点击查看主页"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Text("\(entry.steps)")
                    .font(.title2.bold().monospacedDigit())
                    .foregroundStyle(entry.steps >= 10_000 ? .orange : Color(red: 0.03, green: 0.76, blue: 0.38))
            }
            .padding(14)
            .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        }
        .buttonStyle(.plain)
    }

    private func weRunRow(_ item: WeRunRankItem) -> some View {
        let isMe = item.username == workspace?.account
        let liked = item.likedByMe ?? false
        return HStack(spacing: 12) {
            Button {
                selectedHomeTarget = makeHomeTarget(for: item)
            } label: {
                HStack(spacing: 12) {
                    Text("\(item.rank)")
                        .font(.headline.monospacedDigit())
                        .foregroundStyle(rankColor(for: item.rank))
                        .frame(width: 26, alignment: .center)

                    Avatar(chat: chatProxy(for: item), size: 42, store: store, workspace: workspace)

                    VStack(alignment: .leading, spacing: 2) {
                        HStack(spacing: 5) {
                            Text(displayName(for: item))
                                .font(.body.weight(isMe ? .semibold : .regular))
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                            if isMe {
                                Text(AppLanguage.text("我"))
                                    .font(.caption2.weight(.semibold))
                                    .padding(.horizontal, 5)
                                    .padding(.vertical, 1)
                                    .background(Color.teal.opacity(0.16), in: Capsule())
                                    .foregroundStyle(.teal)
                            }
                        }
                        if let motto = rankMeta?.championMotto, item.rank == 1, !motto.isEmpty {
                            Text(motto)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                    }

                    Spacer(minLength: 8)

                    Text("\(item.steps)")
                        .font(.title3.weight(.semibold).monospacedDigit())
                        .foregroundStyle(item.steps >= 10_000 ? .orange : Color(red: 0.03, green: 0.76, blue: 0.38))
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            Button {
                Task { await toggleLike(item) }
            } label: {
                VStack(spacing: 2) {
                    Image(systemName: liked ? "heart.fill" : "heart")
                        .font(.subheadline)
                        .foregroundStyle(liked ? .pink : .secondary)
                    if item.likeCount > 0 {
                        Text("\(item.likeCount)")
                            .font(.caption2.monospacedDigit())
                            .foregroundStyle(liked ? .pink : .secondary)
                    }
                }
                .frame(minWidth: 30)
            }
            .buttonStyle(.borderless)
            .disabled(isMe || likingUsers.contains(item.username))
        }
        .padding(.vertical, 3)
    }

    private func rankColor(for rank: UInt32) -> Color {
        switch rank {
        case 1: return .orange
        case 2: return .teal
        case 3: return .brown
        default: return .secondary
        }
    }

    private func chatProxy(for item: WeRunRankItem) -> Chat {
        if let store, let existing = store.chats.first(where: { $0.id == item.username }) {
            return existing
        }
        return Chat(
            id: item.username,
            title: displayName(for: item),
            symbol: "person.fill",
            tint: 0,
            group: false
        )
    }

    private func displayName(for item: WeRunRankItem) -> String {
        if let workspace, workspace.account == item.username, !workspace.accountDisplayName.isEmpty {
            return workspace.accountDisplayName
        }
        if let contact = store?.snapshot.directory?.contacts[item.username] {
            if let remark = contact.remark?.trimmingCharacters(in: .whitespacesAndNewlines), !remark.isEmpty {
                return remark
            }
            if let nick = contact.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !nick.isEmpty {
                return nick
            }
            if !contact.displayName.isEmpty, contact.displayName != item.username {
                return contact.displayName
            }
        }
        if let store, let chat = store.chats.first(where: { $0.id == item.username }) {
            let title = store.currentTitle(chat)
            if !title.isEmpty && title != item.username { return title }
        }
        return item.nickname.isEmpty ? item.username : item.nickname
    }

    private func toggleLike(_ item: WeRunRankItem) async {
        guard let workspace, workspace.phase == .connected,
              let idx = ranks.firstIndex(where: { $0.username == item.username }) else { return }
        let wasLiked = ranks[idx].likedByMe ?? false
        let nextLiked = !wasLiked
        let prevCount = ranks[idx].likeCount
        ranks[idx].likedByMe = nextLiked
        ranks[idx].likeCount = nextLiked ? prevCount + 1 : (prevCount > 0 ? prevCount - 1 : 0)
        likingUsers.insert(item.username)
        defer { likingUsers.remove(item.username) }

        let res = await workspace.callMobileFeature("werun_like", params: [
            "username": item.username,
            "rank_id": rankMeta?.rankId ?? "",
            "like": nextLiked,
        ])
        if case .failure(let err) = res {
            if let rollbackIdx = ranks.firstIndex(where: { $0.username == item.username }) {
                ranks[rollbackIdx].likedByMe = wasLiked
                ranks[rollbackIdx].likeCount = prevCount
            }
            errorMessage = err.message
        }
    }

    private func load() async {
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可读取数据。")
            return
        }
        loading = true
        errorMessage = nil
        if section == 0 {
            await WeRunHealthKitManager.shared.autoSyncIfNeeded(workspace: workspace)
            let res = await workspace.callMobileFeature("werun_rank")
            loading = false
            switch res {
            case .success(let reply):
                ranks = reply.werunRank ?? []
                rankMeta = reply.werunMeta
                if let store {
                    for item in ranks.prefix(25) {
                        if displayName(for: item) == item.username && item.username != workspace.account {
                            workspace.prioritizeContactName(chatProxy(for: item), in: store)
                        }
                    }
                }
            case .failure(let err): errorMessage = err.message
            }
        } else {
            let res = await workspace.callMobileFeature("card_pack_list")
            loading = false
            switch res {
            case .success(let reply): cards = reply.cardPack ?? []
            case .failure(let err): errorMessage = err.message
            }
        }
    }
}

// MARK: - 3. 从手机导入聊天记录与本地归档

@MainActor
struct ChatMigrationPanel: View {
    let store: DemoStore?
    let workspace: NativeWorkspace?
    var initialQR: String? = nil
    var incomingMobileEvent: IncomingMobileMigrationEvent? = nil

    @State private var qrInput = ""
    @State private var resolving = false
    @State private var connectInfo: MigrationConnectInfoPayload?
    @State private var progress: MigrationProgressPayload?
    @State private var isImporting = false
    @State private var initiatedFromMobile = false
    @State private var activeMobileServerId: String? = nil
    @State private var totalCommittedMessages: Int = 0
    @State private var totalCachedMedia: Int = 0
    @State private var pollTask: Task<Void, Never>?
    @State private var showScanner = false
    @State private var selectedPhoto: PhotosPickerItem?
    @State private var showManualInput = false
    @State private var errorMessage: String?

    @State private var activeStagingDir: URL?
    @State private var exportURL: URL?
    @State private var showImporter = false
    @State private var archiveStatusMessage: String?
    @State private var exportAllChats = true
    @State private var selectedBackupChatIDs: Set<String> = []
    @State private var showBackupChatPicker = false
    @State private var isExportingBackup = false
    @State private var showFileExporter = false
    @State private var backupDocument: LocalBackupJSONDocument?
    @State private var restorePreview: LocalBackupRestorePreview?
    @State private var isRestoringBackup = false

    var body: some View {
        Form {
            if !isImporting && !initiatedFromMobile, let pendingMobile = workspace?.incomingMobileMigration {
                incomingMobilePromptSection(pendingMobile)
            }
            guideSection
            if !initiatedFromMobile {
                scanSection
            }
            if let connectInfo {
                connectInfoSection(connectInfo)
            }
            if let progress {
                progressSection(progress)
            }
            if let errorMessage {
                errorSection(errorMessage)
            }
            localArchiveSection
        }
        .navigationTitle(AppLanguage.text("从手机导入聊天记录"))
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showScanner) {
            MigrationQRScannerSheet { code in
                showScanner = false
                qrInput = code
                Task { await resolveQR(code) }
            }
        }
        .onChange(of: selectedPhoto) { _, item in
            guard let item else { return }
            selectedPhoto = nil
            Task { await decodePhotoQR(item) }
        }
        .fileImporter(isPresented: $showImporter, allowedContentTypes: [.json]) { result in
            verifyImportedArchive(result)
        }
        .fileExporter(
            isPresented: $showFileExporter,
            document: backupDocument,
            contentType: .json,
            defaultFilename: exportURL?.lastPathComponent ?? "litetalk-full-backup-v2.json"
        ) { result in
            if case .failure(let err) = result {
                archiveStatusMessage = err.localizedDescription
            } else if case .success(let savedURL) = result {
                archiveStatusMessage = AppLanguage.text("已保存备份文件：\(savedURL.lastPathComponent)")
            }
        }
        .sheet(isPresented: $showBackupChatPicker) {
            BackupConversationPickerSheet(
                store: store,
                selectedChatIDs: $selectedBackupChatIDs
            )
        }
        .sheet(item: $restorePreview) { preview in
            LocalBackupRestoreSheet(
                preview: preview,
                isRestoring: isRestoringBackup,
                onConfirm: {
                    Task { await restoreFromBackupPreview(preview) }
                }
            )
        }
        .task {
            Self.pruneStaleMigrationTempItems()
            if let workspace, workspace.phase == .connected,
               case .success(let p) = await workspace.pollPhoneMigration(),
               p.active || !(p.messages ?? []).isEmpty || !(p.mediaImports ?? []).isEmpty {
                let shouldContinue = await applyMigrationPoll(p, workspace: workspace)
                if shouldContinue {
                    isImporting = true
                    UIApplication.shared.isIdleTimerDisabled = true
                    startPolling()
                }
                return
            }
            if let event = incomingMobileEvent, connectInfo == nil, !isImporting {
                await acceptMobileExport(event)
                return
            }
            if let initialQR, !initialQR.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
               qrInput.isEmpty, connectInfo == nil {
                qrInput = initialQR
                await resolveQR(initialQR)
            }
        }
        .onDisappear {
            pollTask?.cancel()
            pollTask = nil
            UIApplication.shared.isIdleTimerDisabled = false
            if !isImporting {
                cleanupActiveStagingDir()
            }
            if !showFileExporter {
                Self.cleanupMigrationTempItem(exportURL)
                exportURL = nil
            }
        }
    }

    @ViewBuilder
    private func incomingMobilePromptSection(_ event: IncomingMobileMigrationEvent) -> some View {
        Section(AppLanguage.text("收到手机导出请求")) {
            Text(workspace?.incomingMobileMigrationTargetLabel(event) ?? AppLanguage.text("手机正在请求迁移聊天记录到本机"))
                .font(.subheadline)
            HStack(spacing: 12) {
                Button {
                    workspace?.hideIncomingMobileMigrationNotice(event.id)
                    Task { await acceptMobileExport(event) }
                } label: {
                    Label(AppLanguage.text("开始接收"), systemImage: "arrow.down.circle.fill")
                        .fontWeight(.semibold)
                }
                .buttonStyle(.borderedProminent)
                .tint(.green)
                .disabled(resolving || isImporting || workspace?.phase != .connected)

                Button(role: .cancel) {
                    Task { await workspace?.declineIncomingMobileMigration(event) }
                } label: {
                    Text(AppLanguage.text("忽略"))
                }
                .buttonStyle(.bordered)
                .disabled(resolving || isImporting)
            }
        }
    }

    private var guideSection: some View {
        Section {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 12) {
                    Image(systemName: "iphone.and.arrow.right.inward")
                        .font(.system(size: 28, weight: .semibold))
                        .foregroundStyle(.green)
                        .frame(width: 44, height: 44)
                        .background(Color.green.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
                    VStack(alignment: .leading, spacing: 2) {
                        Text(AppLanguage.text("从原手机微信导入聊天记录"))
                            .font(.headline)
                        Text(AppLanguage.text("通过同一 Wi-Fi 局域网高速加密接收历史消息与媒体"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                VStack(alignment: .leading, spacing: 6) {
                    guideStep("1", AppLanguage.text("确保本机与原手机连接同一 Wi-Fi 局域网，并登录同一微信账号。"))
                    guideStep("2", AppLanguage.text("在原手机微信打开：我 → 设置 → 通用 → 聊天记录迁移与备份 → 迁移 → 迁移到另一台手机或平板。"))
                    guideStep("3", AppLanguage.text("选择要迁移的聊天记录后生成二维码，使用下方按钮扫码开始导入。"))
                    guideStep("4", AppLanguage.text("若在手机端点击「导出到电脑 / 迁移到电脑」，App 顶部会自动弹出确认横幅，点击接收即可直接建立局域网连接并导入。"))
                }
                .padding(.top, 2)
            }
            .padding(.vertical, 4)
        }
    }

    private func guideStep(_ index: String, _ text: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Text(index)
                .font(.caption2.bold())
                .foregroundStyle(.white)
                .frame(width: 16, height: 16)
                .background(Color.green, in: Circle())
                .padding(.top, 2)
            Text(text)
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
    }

    private var scanSection: some View {
        Section(AppLanguage.text("扫描迁移二维码")) {
            Button {
                errorMessage = nil
                showScanner = true
            } label: {
                HStack {
                    Spacer()
                    if resolving {
                        ProgressView().padding(.trailing, 6)
                    } else {
                        Image(systemName: "qrcode.viewfinder")
                    }
                    Text(AppLanguage.text(resolving ? "正在解析连接信息…" : "扫描原手机迁移二维码"))
                        .fontWeight(.semibold)
                    Spacer()
                }
            }
            .buttonStyle(.borderedProminent)
            .tint(.green)
            .disabled(resolving || isImporting || workspace?.phase != .connected)

            PhotosPicker(selection: $selectedPhoto, matching: .images) {
                Label(AppLanguage.text("从相册选择二维码截图"), systemImage: "photo.on.rectangle")
            }
            .disabled(resolving || isImporting || workspace?.phase != .connected)

            DisclosureGroup(AppLanguage.text("手动输入二维码链接"), isExpanded: $showManualInput) {
                TextField("https://weixin.qq.com/g/... 或 weixin://dl/chatmigrate?...", text: $qrInput)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Button(AppLanguage.text("解析连接信息")) {
                    Task { await resolveQR(qrInput) }
                }
                .disabled(resolving || isImporting || qrInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }

            if workspace?.phase != .connected {
                Text(AppLanguage.text("请先连接微信账号后再进行聊天记录迁移。"))
                    .font(.caption)
                    .foregroundStyle(.orange)
            }
        }
    }

    @ViewBuilder
    private func connectInfoSection(_ info: MigrationConnectInfoPayload) -> some View {
        Section(AppLanguage.text("原设备连接信息")) {
            LabeledContent(AppLanguage.text("来源设备"), value: info.sourceDeviceName)
            if !info.wifiName.isEmpty {
                LabeledContent(AppLanguage.text("原手机 Wi-Fi"), value: info.wifiName)
            }
            if info.estimatedBytes > 0 {
                LabeledContent(
                    AppLanguage.text("预计数据大小"),
                    value: ByteCountFormatter.string(fromByteCount: Int64(info.estimatedBytes), countStyle: .file)
                )
            }
            if let endpoint = info.endpoints.first {
                LabeledContent(AppLanguage.text("局域网地址"), value: endpoint)
            }
            HStack {
                Text(AppLanguage.text("账号校验"))
                Spacer()
                if info.accountMatches {
                    Label(AppLanguage.text("当前账号一致"), systemImage: "checkmark.seal.fill")
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(.green)
                } else {
                    Label(AppLanguage.text("账号不一致（\(info.sourceAccount)）"), systemImage: "exclamationmark.triangle.fill")
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(.red)
                }
            }

            if !isImporting {
                Button {
                    Task { await startImport(info) }
                } label: {
                    HStack {
                        Spacer()
                        Label(AppLanguage.text("开始从手机导入"), systemImage: "arrow.down.circle.fill")
                            .fontWeight(.semibold)
                        Spacer()
                    }
                }
                .buttonStyle(.borderedProminent)
                .tint(.green)
                .disabled(!info.accountMatches || workspace?.phase != .connected)
            }
        }
    }

    @ViewBuilder
    private func progressSection(_ p: MigrationProgressPayload) -> some View {
        let activelyRunning = p.active && isImporting
        Section(AppLanguage.text("导入进度")) {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    if activelyRunning {
                        ProgressView().scaleEffect(0.85)
                    } else if p.finished {
                        Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
                    } else if p.cancelled {
                        Image(systemName: "stop.circle.fill").foregroundStyle(.orange)
                    }
                    Text(p.phaseLabel)
                        .font(.subheadline.weight(.semibold))
                    Spacer()
                    if p.speedBytesPerSec > 0 && activelyRunning {
                        Text("\(ByteCountFormatter.string(fromByteCount: Int64(p.speedBytesPerSec), countStyle: .file))/s")
                            .font(.caption.monospacedDigit())
                            .foregroundStyle(.secondary)
                    }
                }

                if p.totalBytes > 0 {
                    let ratio = min(1.0, Double(p.receivedBytes) / Double(p.totalBytes))
                    ProgressView(value: ratio)
                        .tint(p.finished ? .green : .accentColor)
                    HStack {
                        Text("\(ByteCountFormatter.string(fromByteCount: Int64(p.receivedBytes), countStyle: .file)) / \(ByteCountFormatter.string(fromByteCount: Int64(p.totalBytes), countStyle: .file))")
                        Spacer()
                        Text("\(Int(ratio * 100))%")
                    }
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.secondary)
                } else if activelyRunning {
                    ProgressView()
                }

                HStack(spacing: 16) {
                    if p.totalSessions > 0 {
                        Label("\(p.completedSessions)/\(p.totalSessions) \(AppLanguage.text("会话"))", systemImage: "bubble.left.and.bubble.right")
                    }
                    Label("\(totalCommittedMessages) \(AppLanguage.text("条新消息"))", systemImage: "tray.and.arrow.down")
                    if totalCachedMedia > 0 {
                        Label("\(totalCachedMedia) \(AppLanguage.text("媒体"))", systemImage: "photo")
                    }
                }
                .font(.caption)
                .foregroundStyle(.secondary)

                if !p.currentSessionName.isEmpty && activelyRunning {
                    Text(AppLanguage.text("当前会话：\(p.currentSessionName)"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
            }
            .padding(.vertical, 4)

            if activelyRunning {
                Button(role: .destructive) {
                    Task { await cancelImport() }
                } label: {
                    HStack {
                        Spacer()
                        Text(AppLanguage.text("停止导入"))
                        Spacer()
                    }
                }
            } else if p.finished {
                Text(AppLanguage.text("导入完成！共写入 \(totalCommittedMessages) 条历史消息（自动去重并保留原有时间顺序）。"))
                    .font(.footnote)
                    .foregroundStyle(.green)
            }
        }
    }

    @ViewBuilder
    private func errorSection(_ message: String) -> some View {
        Section(AppLanguage.text("提示与排查")) {
            Text(message)
                .font(.footnote)
                .foregroundStyle(.red)
            Button {
                if let url = URL(string: UIApplication.openSettingsURLString) {
                    UIApplication.shared.open(url)
                }
            } label: {
                Label(AppLanguage.text("前往系统设置检查「本地网络」权限"), systemImage: "gearshape")
            }
        }
    }

    private var localArchiveSection: some View {
        Section(AppLanguage.text("本机完整聊天备份与还原")) {
            Picker(AppLanguage.text("备份范围"), selection: $exportAllChats) {
                Text(AppLanguage.text("全部会话")).tag(true)
                Text(AppLanguage.text("选择特定会话")).tag(false)
            }

            if !exportAllChats {
                Button {
                    showBackupChatPicker = true
                } label: {
                    HStack {
                        Label(AppLanguage.text("选择导出会话"), systemImage: "checklist")
                        Spacer()
                        Text("\(selectedBackupChatIDs.count) \(AppLanguage.text("个"))")
                            .foregroundStyle(.secondary)
                    }
                }
            }

            Button {
                exportLocalArchive()
            } label: {
                HStack {
                    if isExportingBackup {
                        ProgressView().padding(.trailing, 4)
                    }
                    Label(AppLanguage.text("生成完整本地备份 (v2 JSON)"), systemImage: "square.and.arrow.up")
                }
            }
            .disabled(isExportingBackup || (!exportAllChats && selectedBackupChatIDs.isEmpty))

            if let backupDocument {
                Button {
                    showFileExporter = true
                } label: {
                    Label(AppLanguage.text("导出保存到「文件」"), systemImage: "folder.badge.plus")
                }
                if let exportURL {
                    ShareLink(item: exportURL) {
                        Label(AppLanguage.text("分享备份文件"), systemImage: "doc.badge.arrow.up")
                    }
                }
            }

            Button {
                showImporter = true
            } label: {
                Label(AppLanguage.text("从本地备份还原 / 校验 (.json)"), systemImage: "arrow.down.doc")
            }

            if let archiveStatusMessage {
                Text(archiveStatusMessage).font(.footnote).foregroundStyle(.secondary)
            }
        }
    }

    private func resolveQR(_ raw: String) async {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        guard let workspace else {
            errorMessage = AppLanguage.text("当前未连接微信账号")
            return
        }
        resolving = true
        errorMessage = nil
        connectInfo = nil
        defer { resolving = false }
        switch await workspace.resolveMigrationQR(trimmed) {
        case .success(let info):
            connectInfo = info
        case .failure(let err):
            errorMessage = err.message
        }
    }

    private func acceptMobileExport(_ event: IncomingMobileMigrationEvent) async {
        guard let workspace else {
            errorMessage = AppLanguage.text("当前未连接微信账号")
            return
        }
        initiatedFromMobile = true
        resolving = true
        errorMessage = nil
        progress = nil
        totalCommittedMessages = 0
        totalCachedMedia = 0
        cleanupActiveStagingDir()
        let stagingDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("litetalk-migration-pc-\(Int(Date().timeIntervalSince1970))", isDirectory: true)
        activeStagingDir = stagingDir
        let result = await workspace.acceptMobileMigration(event: event, stagingDir: stagingDir.path)
        resolving = false
        switch result {
        case .success(let info):
            connectInfo = info
            activeMobileServerId = info.sessionId
            isImporting = true
            UIApplication.shared.isIdleTimerDisabled = true
            startPolling()
        case .failure(let err):
            cleanupActiveStagingDir()
            errorMessage = err.message
        }
    }

    private func startImport(_ info: MigrationConnectInfoPayload) async {
        guard let workspace else { return }
        errorMessage = nil
        progress = nil
        totalCommittedMessages = 0
        totalCachedMedia = 0
        cleanupActiveStagingDir()
        let stagingDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("litetalk-migration-\(info.ticketId)", isDirectory: true)
        activeStagingDir = stagingDir
        switch await workspace.startPhoneMigration(ticketId: info.ticketId, stagingDir: stagingDir.path) {
        case .success:
            isImporting = true
            UIApplication.shared.isIdleTimerDisabled = true
            startPolling()
        case .failure(let err):
            cleanupActiveStagingDir()
            errorMessage = err.message
        }
    }

    @MainActor
    private func applyMigrationPoll(_ p: MigrationProgressPayload, workspace: NativeWorkspace) async -> Bool {
        progress = p
        let batch = p.messages ?? []
        let titles = p.sessionTitles ?? [:]
        let media = p.mediaImports ?? []
        if !batch.isEmpty || !titles.isEmpty {
            if let store {
                do {
                    let inserted = try await store.importMigratedBatch(batch, sessionTitles: titles)
                    totalCommittedMessages += inserted
                } catch {
                    errorMessage = error.localizedDescription
                    isImporting = false
                    UIApplication.shared.isIdleTimerDisabled = false
                    await workspace.cancelPhoneMigration()
                    cleanupActiveStagingDir()
                    return false
                }
            }
        }
        if !media.isEmpty {
            let cached = await workspace.cacheMigratedMedia(media, messages: batch, store: store)
            totalCachedMedia += cached
        }
        if let err = p.errorMessage, !err.isEmpty {
            errorMessage = err
            isImporting = false
            UIApplication.shared.isIdleTimerDisabled = false
            cleanupActiveStagingDir()
            return false
        }
        let drainedAll = batch.isEmpty && media.isEmpty
        if p.finished || p.cancelled || (!p.active && drainedAll) {
            isImporting = false
            UIApplication.shared.isIdleTimerDisabled = false
            cleanupActiveStagingDir()
            return false
        }
        return true
    }

    private func startPolling() {
        pollTask?.cancel()
        pollTask = Task { @MainActor in
            while !Task.isCancelled {
                guard let workspace else { break }
                switch await workspace.pollPhoneMigration() {
                case .success(let p):
                    let drainedAll = (p.messages ?? []).isEmpty && (p.mediaImports ?? []).isEmpty
                    guard await applyMigrationPoll(p, workspace: workspace) else { return }
                    try? await Task.sleep(for: .milliseconds(drainedAll ? 300 : 50))
                case .failure(let err):
                    errorMessage = err.message
                    isImporting = false
                    if progress?.active == true {
                        progress = nil
                    }
                    UIApplication.shared.isIdleTimerDisabled = false
                    cleanupActiveStagingDir()
                    return
                }
            }
        }
    }

    private func cancelImport() async {
        pollTask?.cancel()
        pollTask = nil
        if initiatedFromMobile {
            await workspace?.notifyMobileMigrationStop(code: 19, serverId: activeMobileServerId)
        } else {
            await workspace?.cancelPhoneMigration()
        }
        isImporting = false
        UIApplication.shared.isIdleTimerDisabled = false
        if let workspace, case .success(let p) = await workspace.pollPhoneMigration() {
            progress = p
        }
        cleanupActiveStagingDir()
    }

    private func cleanupActiveStagingDir() {
        if let dir = activeStagingDir {
            Self.cleanupMigrationTempItem(dir)
            activeStagingDir = nil
        }
    }

    private static func cleanupMigrationTempItem(_ url: URL?) {
        guard let url else { return }
        let fm = FileManager.default
        let tmpRoot = fm.temporaryDirectory.standardizedFileURL.path
        let target = url.standardizedFileURL
        let targetPath = target.path
        let prefix = tmpRoot.hasSuffix("/") ? tmpRoot : tmpRoot + "/"
        guard targetPath.hasPrefix(prefix) else { return }
        let name = target.lastPathComponent
        guard name.hasPrefix("litetalk-migration-") || name.hasPrefix("litetalk-full-backup-") else { return }
        try? fm.removeItem(at: target)
    }

    private static func pruneStaleMigrationTempItems(maxAge: TimeInterval = 24 * 3600) {
        let fm = FileManager.default
        let tmpDir = fm.temporaryDirectory
        guard let items = try? fm.contentsOfDirectory(
            at: tmpDir,
            includingPropertiesForKeys: [.contentModificationDateKey, .creationDateKey],
            options: [.skipsHiddenFiles]
        ) else { return }
        let now = Date()
        for item in items {
            let name = item.lastPathComponent
            guard name.hasPrefix("litetalk-migration-") || name.hasPrefix("litetalk-full-backup-") else { continue }
            let vals = try? item.resourceValues(forKeys: [.contentModificationDateKey, .creationDateKey])
            let stamp = vals?.contentModificationDate ?? vals?.creationDate
            if let stamp, now.timeIntervalSince(stamp) > maxAge {
                cleanupMigrationTempItem(item)
            }
        }
    }

    private func decodePhotoQR(_ item: PhotosPickerItem) async {
        do {
            guard let data = try await item.loadTransferable(type: Data.self),
                  let ciImage = CIImage(data: data),
                  let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]) else {
                errorMessage = AppLanguage.text("未能读取图片中的二维码")
                return
            }
            let features = detector.features(in: ciImage).compactMap { ($0 as? CIQRCodeFeature)?.messageString }
            if let first = features.first, !first.isEmpty {
                qrInput = first
                await resolveQR(first)
            } else {
                errorMessage = AppLanguage.text("图片中未检测到有效二维码")
            }
        } catch {
            errorMessage = AppLanguage.text("读取相册图片失败")
        }
    }

    private func exportLocalArchive() {
        guard let store else {
            archiveStatusMessage = AppLanguage.text("当前未打开本地消息库")
            return
        }
        isExportingBackup = true
        defer { isExportingBackup = false }

        let targetChats: [Chat]
        if exportAllChats {
            targetChats = store.chats
        } else {
            targetChats = store.chats.filter { selectedBackupChatIDs.contains($0.id) }
        }
        guard !targetChats.isEmpty else {
            archiveStatusMessage = AppLanguage.text("请至少选择一个会话进行备份")
            return
        }

        let listing = store.conversationListing("", categories: [])
        var chatRecords: [LocalBackupChatRecord] = []
        var allMessages: [ChatMessage] = []
        var globalSeen = Set<MessageKey>()

        for chat in targetChats {
            var threadMessages: [ChatMessage] = []
            if store.usesIndexedHistory {
                var oldest: ChatMessage? = nil
                var threadSeen = Set<MessageKey>()
                while true {
                    guard let page = try? store.timelinePage(chat.id, before: oldest), !page.rows.isEmpty else {
                        break
                    }
                    var addedInPage = 0
                    for row in page.rows where threadSeen.insert(row.key).inserted {
                        threadMessages.append(row)
                        addedInPage += 1
                    }
                    guard page.hasOlder, addedInPage > 0, let first = page.rows.first else {
                        break
                    }
                    oldest = first
                }
            } else {
                threadMessages = store.snapshot.messages.filter { $0.threadID == chat.id }
            }

            let exportable = threadMessages
                .filter { !$0.isLocal }
                .sorted { $0.timestamp < $1.timestamp }
            for msg in exportable where globalSeen.insert(msg.key).inserted {
                allMessages.append(msg)
            }
            let latest = exportable.last ?? listing.latest[chat.id]
            chatRecords.append(LocalBackupChatRecord(
                id: chat.id,
                title: store.currentTitle(chat),
                messageCount: exportable.count,
                lastMessage: latest?.body,
                timestamp: Int(latest?.timestamp ?? 0)
            ))
        }

        let payload = LocalChatBackupPayloadV2(chats: chatRecords, messages: allMessages)
        let canonicalEncoder = JSONEncoder()
        canonicalEncoder.outputFormatting = [.sortedKeys]
        guard let payloadData = try? canonicalEncoder.encode(payload) else {
            archiveStatusMessage = AppLanguage.text("生成备份校验摘要失败")
            return
        }
        let payloadSha256 = SHA256.hash(data: payloadData).map { String(format: "%02x", $0) }.joined()
        let archive = LocalChatBackupArchiveV2(
            format: "litetalk-full-backup-v2",
            exportedAt: Int(Date().timeIntervalSince1970),
            account: workspace?.account ?? store.snapshot.account,
            chatCount: chatRecords.count,
            messageCount: allMessages.count,
            payloadSha256: payloadSha256,
            chats: chatRecords,
            messages: allMessages
        )
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        guard let data = try? encoder.encode(archive) else {
            archiveStatusMessage = AppLanguage.text("编码备份文件失败")
            return
        }
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("litetalk-full-backup-\(payloadSha256.prefix(8)).json")
        do {
            if let prev = exportURL, prev.standardizedFileURL != url.standardizedFileURL {
                Self.cleanupMigrationTempItem(prev)
            }
            try data.write(to: url, options: .atomic)
            exportURL = url
            backupDocument = LocalBackupJSONDocument(data: data)
            archiveStatusMessage = AppLanguage.text("已生成完整备份：\(chatRecords.count) 个会话，\(allMessages.count) 条消息（SHA-256 \(payloadSha256.prefix(12))…）")
        } catch {
            archiveStatusMessage = error.localizedDescription
        }
    }

    private func verifyImportedArchive(_ result: Result<URL, Error>) {
        guard case .success(let url) = result else {
            archiveStatusMessage = AppLanguage.text("未选择归档文件")
            return
        }
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let maxBackupArchiveBytes = 256 * 1024 * 1024
        if let vals = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]) {
            if vals.isRegularFile == false {
                archiveStatusMessage = AppLanguage.text("所选路径不是有效的备份文件")
                return
            }
            if let fileSize = vals.fileSize, fileSize > maxBackupArchiveBytes {
                archiveStatusMessage = AppLanguage.text("备份文件超过 256 MB 安全读取上限")
                return
            }
        }
        guard let data = try? Data(contentsOf: url, options: .mappedIfSafe),
              data.count <= maxBackupArchiveBytes else {
            archiveStatusMessage = AppLanguage.text("无法读取所选备份文件或文件过大")
            return
        }

        let decoder = JSONDecoder()
        if let v2 = try? decoder.decode(LocalChatBackupArchiveV2.self, from: data),
           v2.format == "litetalk-full-backup-v2" {
            let payload = LocalChatBackupPayloadV2(chats: v2.chats, messages: v2.messages)
            let canonicalEncoder = JSONEncoder()
            canonicalEncoder.outputFormatting = [.sortedKeys]
            let computed = (try? canonicalEncoder.encode(payload))
                .map { SHA256.hash(data: $0).map { String(format: "%02x", $0) }.joined() } ?? ""
            let verified = !computed.isEmpty && computed == v2.payloadSha256
            restorePreview = LocalBackupRestorePreview(
                fileName: url.lastPathComponent,
                format: v2.format,
                exportedAt: v2.exportedAt,
                account: v2.account,
                sha256: computed.isEmpty ? v2.payloadSha256 : computed,
                shaVerified: verified,
                chats: v2.chats,
                messages: v2.messages,
                isV1SummaryOnly: false
            )
            archiveStatusMessage = verified
                ? AppLanguage.text("备份校验通过：\(v2.chats.count) 个会话，\(v2.messages.count) 条消息")
                : AppLanguage.text("备份 SHA-256 校验未通过，请确认文件未被修改")
            return
        }

        if let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let format = obj["format"] as? String, format == "litetalk-archive-v1",
           let count = obj["chatCount"] as? Int {
            let hash = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
            let rawChats = (obj["chats"] as? [[String: Any]]) ?? []
            let chats = rawChats.compactMap { item -> LocalBackupChatRecord? in
                guard let id = item["id"] as? String else { return nil }
                return LocalBackupChatRecord(
                    id: id,
                    title: (item["title"] as? String) ?? id,
                    messageCount: 0,
                    lastMessage: item["lastMessage"] as? String,
                    timestamp: (item["timestamp"] as? Int) ?? 0
                )
            }
            restorePreview = LocalBackupRestorePreview(
                fileName: url.lastPathComponent,
                format: format,
                exportedAt: (obj["exportedAt"] as? Int) ?? 0,
                account: nil,
                sha256: hash,
                shaVerified: true,
                chats: chats.isEmpty ? [LocalBackupChatRecord](repeating: .init(id: "", title: "", messageCount: 0, lastMessage: nil, timestamp: 0), count: 0) : chats,
                messages: [],
                isV1SummaryOnly: true
            )
            archiveStatusMessage = AppLanguage.text("v1 摘要归档校验通过：\(count) 个会话（仅含摘要，无完整消息记录）")
            return
        }

        archiveStatusMessage = AppLanguage.text("归档格式无效或已损坏")
    }

    private func restoreFromBackupPreview(_ preview: LocalBackupRestorePreview) async {
        guard let store else {
            archiveStatusMessage = AppLanguage.text("当前未打开本地消息库")
            return
        }
        guard preview.shaVerified, !preview.isV1SummaryOnly else { return }
        isRestoringBackup = true
        defer { isRestoringBackup = false }

        var seen = Set<MessageKey>()
        var deduplicated: [ChatMessage] = []
        deduplicated.reserveCapacity(preview.messages.count)
        for msg in preview.messages where !msg.isLocal && !msg.id.isEmpty && !msg.threadID.isEmpty {
            if seen.insert(msg.key).inserted {
                deduplicated.append(msg)
            }
        }
        var titles: [String: String] = [:]
        for chat in preview.chats where !chat.id.isEmpty && !chat.title.isEmpty {
            titles[chat.id] = chat.title
        }

        do {
            var totalInserted = 0
            let batchSize = 500
            if deduplicated.isEmpty && !titles.isEmpty {
                totalInserted += try await store.importMigratedBatch([], sessionTitles: titles)
            } else {
                var offset = 0
                while offset < deduplicated.count {
                    let end = min(offset + batchSize, deduplicated.count)
                    let chunk = Array(deduplicated[offset..<end])
                    let chunkTitles = offset == 0 ? titles : [:]
                    totalInserted += try await store.importMigratedBatch(chunk, sessionTitles: chunkTitles)
                    offset = end
                }
            }
            let skipped = max(0, deduplicated.count - totalInserted)
            restorePreview = nil
            archiveStatusMessage = AppLanguage.text("还原完成：新增写入 \(totalInserted) 条消息，自动跳过重复 \(skipped) 条。")
        } catch {
            archiveStatusMessage = AppLanguage.text("还原失败：\(error.localizedDescription)")
        }
    }
}

private struct LocalBackupChatRecord: Codable, Hashable {
    let id: String
    let title: String
    let messageCount: Int
    let lastMessage: String?
    let timestamp: Int
}

private struct LocalChatBackupPayloadV2: Codable {
    let chats: [LocalBackupChatRecord]
    let messages: [ChatMessage]
}

private struct LocalChatBackupArchiveV2: Codable {
    let format: String
    let exportedAt: Int
    let account: String?
    let chatCount: Int
    let messageCount: Int
    let payloadSha256: String
    let chats: [LocalBackupChatRecord]
    let messages: [ChatMessage]
}

private struct LocalBackupRestorePreview: Identifiable {
    let id = UUID()
    let fileName: String
    let format: String
    let exportedAt: Int
    let account: String?
    let sha256: String
    let shaVerified: Bool
    let chats: [LocalBackupChatRecord]
    let messages: [ChatMessage]
    let isV1SummaryOnly: Bool
}

private struct LocalBackupJSONDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.json] }
    let data: Data

    init(data: Data) {
        self.data = data
    }

    init(configuration: ReadConfiguration) throws {
        self.data = configuration.file.regularFileContents ?? Data()
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

@MainActor
private struct BackupConversationPickerSheet: View {
    let store: DemoStore?
    @Binding var selectedChatIDs: Set<String>
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                let chats = store?.chats ?? []
                if chats.isEmpty {
                    Text(AppLanguage.text("暂无本地会话")).foregroundStyle(.secondary)
                } else {
                    ForEach(chats, id: \.id) { chat in
                        let selected = selectedChatIDs.contains(chat.id)
                        Button {
                            if selected {
                                selectedChatIDs.remove(chat.id)
                            } else {
                                selectedChatIDs.insert(chat.id)
                            }
                        } label: {
                            HStack {
                                Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(selected ? .green : .secondary)
                                Text(store?.currentTitle(chat) ?? chat.title)
                                    .foregroundStyle(.primary)
                                Spacer()
                            }
                        }
                    }
                }
            }
            .navigationTitle(AppLanguage.text("选择导出会话"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("完成")) { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    let allIDs = Set((store?.chats ?? []).map(\.id))
                    Button(selectedChatIDs.count == allIDs.count ? AppLanguage.text("全不选") : AppLanguage.text("全选")) {
                        if selectedChatIDs.count == allIDs.count {
                            selectedChatIDs.removeAll()
                        } else {
                            selectedChatIDs = allIDs
                        }
                    }
                }
            }
        }
    }
}

@MainActor
private struct LocalBackupRestoreSheet: View {
    let preview: LocalBackupRestorePreview
    let isRestoring: Bool
    let onConfirm: () -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                Section(AppLanguage.text("备份文件校验结果")) {
                    LabeledContent(AppLanguage.text("文件名"), value: preview.fileName)
                    LabeledContent(AppLanguage.text("格式版本"), value: preview.format)
                    if let account = preview.account, !account.isEmpty {
                        LabeledContent(AppLanguage.text("来源账号"), value: account)
                    }
                    if preview.exportedAt > 0 {
                        LabeledContent(AppLanguage.text("导出时间")) {
                            Text(Date(timeIntervalSince1970: TimeInterval(preview.exportedAt)), format: .dateTime.year().month().day().hour().minute())
                        }
                    }
                    LabeledContent(AppLanguage.text("SHA-256")) {
                        HStack(spacing: 4) {
                            Image(systemName: preview.shaVerified ? "checkmark.seal.fill" : "xmark.octagon.fill")
                                .foregroundStyle(preview.shaVerified ? .green : .red)
                            Text(String(preview.sha256.prefix(16)) + "…")
                                .font(.caption.monospaced())
                        }
                    }
                }

                Section(AppLanguage.text("备份内容统计")) {
                    LabeledContent(AppLanguage.text("包含会话数"), value: "\(preview.chats.count)")
                    LabeledContent(AppLanguage.text("包含消息数"), value: "\(preview.messages.count)")
                    if preview.isV1SummaryOnly {
                        Text(AppLanguage.text("v1 归档仅包含会话摘要，不包含完整消息记录，无法导入消息。"))
                            .font(.footnote)
                            .foregroundStyle(.orange)
                    } else if !preview.shaVerified {
                        Text(AppLanguage.text("SHA-256 摘要不匹配，文件可能已损坏或被篡改，已禁止还原。"))
                            .font(.footnote)
                            .foregroundStyle(.red)
                    }
                }

                if !preview.isV1SummaryOnly {
                    Section {
                        Button {
                            onConfirm()
                        } label: {
                            HStack {
                                Spacer()
                                if isRestoring {
                                    ProgressView().padding(.trailing, 6)
                                    Text(AppLanguage.text("正在还原并去重…"))
                                } else {
                                    Label(AppLanguage.text("确认还原并合并到本地"), systemImage: "arrow.down.circle.fill")
                                        .fontWeight(.semibold)
                                }
                                Spacer()
                            }
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(.green)
                        .disabled(isRestoring || !preview.shaVerified || preview.messages.isEmpty)
                    }
                }
            }
            .navigationTitle(AppLanguage.text("还原本地备份"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
        }
    }
}

@MainActor
private struct MigrationQRScannerSheet: View {
    let onDetect: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var torchOn = false
    @State private var selectedPhoto: PhotosPickerItem?
    @State private var scanError: String?
    @State private var detected = false

    var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()
                #if targetEnvironment(simulator)
                VStack(spacing: 14) {
                    Image(systemName: "qrcode.viewfinder")
                        .font(.system(size: 64))
                        .foregroundStyle(.white.opacity(0.85))
                    Text(AppLanguage.text("模拟器不支持相机取景，可从相册选择迁移二维码截图。"))
                        .font(.subheadline)
                        .foregroundStyle(.white.opacity(0.8))
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 28)
                }
                #else
                QRScannerCameraPreview(torchOn: $torchOn) { code in
                    guard !detected else { return }
                    detected = true
                    onDetect(code)
                }
                .ignoresSafeArea()
                #endif

                VStack {
                    Spacer()
                    RoundedRectangle(cornerRadius: 18, style: .continuous)
                        .strokeBorder(.green.opacity(0.9), lineWidth: 2)
                        .frame(width: 240, height: 240)
                    Text(AppLanguage.text("请对准原手机微信「迁移到另一台手机或平板」的二维码"))
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.9))
                        .padding(.top, 12)
                    Spacer()
                    HStack(spacing: 28) {
                        Button {
                            torchOn.toggle()
                        } label: {
                            VStack(spacing: 6) {
                                Image(systemName: torchOn ? "flashlight.on.fill" : "flashlight.off.fill")
                                    .font(.title2)
                                Text(AppLanguage.text("手电筒")).font(.caption)
                            }
                            .foregroundStyle(.white)
                            .padding(12)
                            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                        }
                        PhotosPicker(selection: $selectedPhoto, matching: .images) {
                            VStack(spacing: 6) {
                                Image(systemName: "photo.on.rectangle")
                                    .font(.title2)
                                Text(AppLanguage.text("相册")).font(.caption)
                            }
                            .foregroundStyle(.white)
                            .padding(12)
                            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                        }
                    }
                    .padding(.bottom, 28)
                }
            }
            .navigationTitle(AppLanguage.text("扫描迁移二维码"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(.visible, for: .navigationBar)
            .toolbarColorScheme(.dark, for: .navigationBar)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
            }
            .onChange(of: selectedPhoto) { _, item in
                guard let item else { return }
                selectedPhoto = nil
                Task {
                    guard let data = try? await item.loadTransferable(type: Data.self),
                          let ciImage = CIImage(data: data),
                          let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]),
                          let code = detector.features(in: ciImage).compactMap({ ($0 as? CIQRCodeFeature)?.messageString }).first,
                          !code.isEmpty else {
                        scanError = AppLanguage.text("图片中未检测到有效二维码")
                        return
                    }
                    onDetect(code)
                }
            }
            .alert(AppLanguage.text("扫码提示"), isPresented: Binding(get: { scanError != nil }, set: { if !$0 { scanError = nil } })) {
                Button(AppLanguage.text("好"), role: .cancel) { scanError = nil }
            } message: {
                Text(scanError ?? "")
            }
        }
    }
}

// MARK: - 微信运动个人主页、运动记录、封面与关注

private let weRunGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

struct WeRunHomeNavTarget: Identifiable, Hashable {
    var id: String { username }
    let username: String
    let displayName: String
    let initialSteps: UInt32
    let initialRank: UInt32
    let initialLikeCount: UInt32
    let initialIsLiked: Bool
    let initialCoverUrl: String?
    let rankId: String?
    let initialDonationUrl: String?
}

@MainActor
struct WeRunUserHomeView: View {
    let target: WeRunHomeNavTarget
    let store: DemoStore?
    let workspace: NativeWorkspace?

    @State private var profile: WeRunUserProfilePayload?
    @State private var todaySteps: UInt32
    @State private var likeCount: UInt32
    @State private var isLiked: Bool
    @State private var isFollower = false
    @State private var loading = false
    @State private var liking = false
    @State private var followBusy = false
    @State private var showHistory = false
    @State private var showFollowersSheet = false
    @State private var showLikeListSheet = false
    @State private var showToolsSheet = false
    @State private var donateMiniProgram: MiniProgramLaunchInfo?
    @State private var webURL: URL?
    @State private var noticeMessage: String?

    init(target: WeRunHomeNavTarget, store: DemoStore?, workspace: NativeWorkspace?) {
        self.target = target
        self.store = store
        self.workspace = workspace
        _todaySteps = State(initialValue: target.initialSteps)
        _likeCount = State(initialValue: target.initialLikeCount)
        _isLiked = State(initialValue: target.initialIsLiked)
    }

    private var isSelf: Bool {
        guard let acc = workspace?.account, !acc.isEmpty else { return false }
        return acc == target.username
    }

    private var resolvedDisplayName: String {
        if isSelf, let nick = workspace?.accountDisplayName, !nick.isEmpty {
            return nick
        }
        if let contact = store?.snapshot.directory?.contacts[target.username] {
            if let r = contact.remark?.trimmingCharacters(in: .whitespacesAndNewlines), !r.isEmpty {
                return r
            }
            if let n = contact.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !n.isEmpty {
                return n
            }
            if !contact.displayName.isEmpty, contact.displayName != target.username {
                return contact.displayName
            }
        }
        return target.displayName.isEmpty ? target.username : target.displayName
    }

    private var coverURL: URL? {
        let raw = (profile?.coverUrl ?? target.initialCoverUrl ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return raw.isEmpty ? nil : URL(string: raw)
    }

    private var todayLabel: String {
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "zh_CN")
        fmt.dateFormat = "M月d日"
        return fmt.string(from: Date())
    }

    private var chatProxy: Chat {
        if let store, let existing = store.chats.first(where: { $0.id == target.username }) {
            return existing
        }
        return Chat(
            id: target.username,
            title: resolvedDisplayName,
            symbol: "person.fill",
            tint: 0,
            group: false
        )
    }

    private var donationURL: URL {
        if let u = profile?.donationUrl, let parsed = URL(string: u) { return parsed }
        if let u = target.initialDonationUrl, let parsed = URL(string: u) { return parsed }
        return URL(string: "https://gongyi.qq.com")!
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                coverHeader

                VStack(alignment: .leading, spacing: 14) {
                    if let motto = profile?.motto, !motto.isEmpty {
                        Text(motto)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .padding(.top, 2)
                    }

                    Button {
                        showHistory = true
                    } label: {
                        HStack {
                            Text(AppLanguage.text("今日运动"))
                                .font(.headline)
                                .foregroundStyle(.primary)
                            Spacer()
                            HStack(spacing: 4) {
                                Text(todayLabel)
                                Image(systemName: "chevron.right")
                                    .font(.caption.weight(.semibold))
                            }
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                        }
                    }
                    .buttonStyle(.plain)

                    todayStepsCard

                    actionsCard
                }
                .padding(.horizontal, 16)
                .padding(.top, 24)
                .padding(.bottom, 32)
            }
        }
        .background(Color(.systemGroupedBackground))
        .navigationTitle(AppLanguage.text("微信运动"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Menu {
                    if isSelf {
                        Button { showToolsSheet = true } label: {
                            Label(AppLanguage.text("更换封面与设置"), systemImage: "photo")
                        }
                    } else {
                        Button {
                            Task { await toggleFollow() }
                        } label: {
                            Label(
                                isFollower ? AppLanguage.text("取消关注") : AppLanguage.text("关注"),
                                systemImage: isFollower ? "person.badge.minus" : "person.badge.plus"
                            )
                        }
                    }
                    Button { showHistory = true } label: {
                        Label(AppLanguage.text("运动记录"), systemImage: "figure.walk")
                    }
                    Button { Task { await loadProfile() } } label: {
                        Label(AppLanguage.text("刷新"), systemImage: "arrow.clockwise")
                    }
                } label: {
                    Image(systemName: "ellipsis")
                }
            }
        }
        .navigationDestination(isPresented: $showHistory) {
            WeRunSportHistoryView(
                username: target.username,
                displayName: resolvedDisplayName,
                rankId: target.rankId,
                fallbackRecentSteps: profile?.recentSteps ?? [],
                store: store,
                workspace: workspace
            )
        }
        .sheet(isPresented: $showToolsSheet, onDismiss: { Task { await loadProfile() } }) {
            WeRunHistoryAndSettingsSheet(
                store: store,
                workspace: workspace,
                initialCoverUrl: profile?.coverUrl
            )
        }
        .sheet(isPresented: $showFollowersSheet) {
            WeRunFollowersListSheet(
                initialFollows: profile?.follows ?? [],
                store: store,
                workspace: workspace
            )
        }
        .sheet(isPresented: $showLikeListSheet) {
            WeRunLikeListSheet(
                likeUsers: profile?.likeList ?? [],
                store: store,
                workspace: workspace
            )
        }
        .fullScreenCover(item: $donateMiniProgram) { launch in
            MiniProgramLaunchSheet(launch: launch, workspace: workspace) { url in
                webURL = url
            }
        }
        .sheet(item: $webURL) { url in
            WeChatWebViewerSheet(initialURL: url, workspace: workspace)
        }
        .alert(
            AppLanguage.text("微信运动"),
            isPresented: Binding(get: { noticeMessage != nil }, set: { if !$0 { noticeMessage = nil } })
        ) {
            Button(AppLanguage.text("好"), role: .cancel) { noticeMessage = nil }
        } message: {
            Text(noticeMessage ?? "")
        }
        .task { await loadProfile() }
    }

    private var coverHeader: some View {
        ZStack(alignment: .bottomLeading) {
            Group {
                if let coverURL {
                    AsyncImage(url: coverURL) { phase in
                        switch phase {
                        case .success(let img):
                            img.resizable().scaledToFill()
                        default:
                            defaultCoverBackground
                        }
                    }
                } else {
                    defaultCoverBackground
                }
            }
            .frame(maxWidth: .infinity)
            .frame(height: 245)
            .clipped()

            LinearGradient(
                colors: [.black.opacity(0.25), .clear, .black.opacity(0.65)],
                startPoint: .top,
                endPoint: .bottom
            )
            .frame(height: 245)

            HStack(alignment: .bottom, spacing: 12) {
                Avatar(chat: chatProxy, size: 64, store: store, workspace: workspace)
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .stroke(Color.white, lineWidth: 2)
                    )
                    .shadow(color: .black.opacity(0.2), radius: 4, y: 2)

                VStack(alignment: .leading, spacing: 2) {
                    Text(resolvedDisplayName)
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(.white)
                        .shadow(color: .black.opacity(0.4), radius: 2, y: 1)
                        .lineLimit(1)
                    if let r = profile?.rank ?? (target.initialRank > 0 ? target.initialRank : nil), r > 0 {
                        Text(AppLanguage.text("当前第 \(r) 名"))
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.85))
                    }
                }
                .padding(.bottom, 18)

                Spacer()
            }
            .padding(.horizontal, 16)
            .offset(y: 16)
        }
    }

    private var defaultCoverBackground: some View {
        LinearGradient(
            colors: [
                Color(red: 0.11, green: 0.15, blue: 0.20),
                Color(red: 0.06, green: 0.08, blue: 0.12),
            ],
            startPoint: .top,
            endPoint: .bottom
        )
    }

    private var todayStepsCard: some View {
        HStack(alignment: .center) {
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                Text(AppLanguage.text("步数"))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                Text("\(todaySteps)")
                    .font(.system(size: 34, weight: .regular, design: .rounded).monospacedDigit())
                    .foregroundStyle(weRunGreen)
                Text(AppLanguage.text("步"))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }

            Spacer()

            if loading && profile == nil {
                ProgressView()
                    .padding(.trailing, 4)
            }

            Button {
                if isSelf {
                    showLikeListSheet = true
                } else {
                    Task { await toggleLike() }
                }
            } label: {
                HStack(spacing: 6) {
                    Text("\(likeCount)")
                        .font(.subheadline.monospacedDigit())
                        .foregroundStyle(isLiked ? .red : .secondary)
                    Image(systemName: "heart.fill")
                        .font(.title3)
                        .foregroundStyle((isLiked || (isSelf && likeCount > 0)) ? Color.red : Color(.tertiaryLabel))
                }
                .padding(.vertical, 6)
                .padding(.leading, 8)
            }
            .buttonStyle(.plain)
            .disabled(!isSelf && liking)
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 20)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    private var actionsCard: some View {
        VStack(spacing: 0) {
            if isSelf {
                Button {
                    showFollowersSheet = true
                } label: {
                    HStack {
                        Text(AppLanguage.text("关注的人"))
                            .foregroundStyle(.primary)
                        Spacer()
                        if let follows = profile?.follows, !follows.isEmpty {
                            Text("\(follows.count)")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                        Image(systemName: "chevron.right")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.tertiary)
                    }
                    .padding(.horizontal, 18)
                    .padding(.vertical, 15)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)

                Divider().padding(.leading, 18)

                Button {
                    donateMiniProgram = MiniProgramLaunchInfo(
                        appId: "",
                        username: "gh_713a18875797@app",
                        pagePath: "pages/whole/match/main.html?spmet=59.2486.2570",
                        scene: 1035,
                        title: AppLanguage.text("微信运动捐步"),
                        sourceDisplayName: AppLanguage.text("腾讯公益"),
                        webUrl: donationURL.absoluteString,
                        chatPeerId: "gh_43f2581f6fd6",
                        accountUsername: workspace?.account,
                        accountDisplayName: workspace?.accountDisplayName
                    )
                } label: {
                    HStack {
                        Text(AppLanguage.text("捐赠步数"))
                            .foregroundStyle(.primary)
                        Spacer()
                        Image(systemName: "chevron.right")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.tertiary)
                    }
                    .padding(.horizontal, 18)
                    .padding(.vertical, 15)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            } else {
                Button {
                    Task { await toggleFollow() }
                } label: {
                    HStack {
                        Text(isFollower ? AppLanguage.text("已关注") : AppLanguage.text("关注此好友"))
                            .foregroundStyle(isFollower ? Color.secondary : weRunGreen)
                        Spacer()
                        if followBusy {
                            ProgressView().scaleEffect(0.8)
                        } else {
                            Image(systemName: isFollower ? "checkmark.circle.fill" : "plus.circle")
                                .foregroundStyle(isFollower ? weRunGreen : weRunGreen)
                        }
                    }
                    .padding(.horizontal, 18)
                    .padding(.vertical, 15)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(followBusy)

                Divider().padding(.leading, 18)

                Button {
                    showHistory = true
                } label: {
                    HStack {
                        Text(AppLanguage.text("查看历史运动记录"))
                            .foregroundStyle(.primary)
                        Spacer()
                        Image(systemName: "chevron.right")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.tertiary)
                    }
                    .padding(.horizontal, 18)
                    .padding(.vertical, 15)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
        }
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    private func loadProfile() async {
        guard let workspace, workspace.phase == .connected else { return }
        loading = true
        defer { loading = false }
        switch await workspace.callMobileFeature("werun_profile", params: ["username": target.username]) {
        case .success(let reply):
            if let p = reply.werunProfile {
                profile = p
                if p.todaySteps > 0 { todaySteps = p.todaySteps }
                likeCount = p.likeCount
                isLiked = p.isLiked
                isFollower = p.isFollower
            }
        case .failure(let err):
            if profile == nil && todaySteps == 0 {
                noticeMessage = err.message
            }
        }
    }

    private func toggleLike() async {
        guard let workspace, workspace.phase == .connected, !isSelf else { return }
        let nextLiked = !isLiked
        let prevCount = likeCount
        isLiked = nextLiked
        likeCount = nextLiked ? prevCount + 1 : (prevCount > 0 ? prevCount - 1 : 0)
        liking = true
        defer { liking = false }
        let res = await workspace.callMobileFeature("werun_like", params: [
            "username": target.username,
            "rank_id": target.rankId ?? "",
            "like": nextLiked,
        ])
        if case .failure(let err) = res {
            isLiked = !nextLiked
            likeCount = prevCount
            noticeMessage = err.message
        }
    }

    private func toggleFollow() async {
        guard let workspace, workspace.phase == .connected else { return }
        let next = !isFollower
        followBusy = true
        defer { followBusy = false }
        switch await workspace.callMobileFeature("werun_ext_action", params: [
            "op": "follow",
            "username": target.username,
            "follow": next,
        ]) {
        case .success:
            isFollower = next
        case .failure(let err):
            noticeMessage = err.message
        }
    }
}

@MainActor
struct WeRunSportHistoryView: View {
    let username: String
    let displayName: String
    let rankId: String?
    let fallbackRecentSteps: [WeRunStepDayPayload]
    let store: DemoStore?
    let workspace: NativeWorkspace?

    @State private var days: [WeRunHistoryDayPayload] = []
    @State private var loading = false
    @State private var likingDayIds: Set<UInt32> = []
    @State private var selectedLikeDay: WeRunHistoryDayPayload?
    @State private var errorMessage: String?

    private var isSelf: Bool {
        guard let acc = workspace?.account, !acc.isEmpty else { return false }
        return acc == username
    }

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 18) {
                if loading && days.isEmpty {
                    HStack {
                        Spacer()
                        ProgressView(AppLanguage.text("正在加载运动记录…"))
                        Spacer()
                    }
                    .padding(.top, 40)
                } else if days.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("暂无运动记录"),
                        systemImage: "figure.walk",
                        description: Text(errorMessage ?? AppLanguage.text("对方可能未开启或暂无近期步数记录。"))
                    )
                    .padding(.top, 32)
                } else {
                    if let errorMessage {
                        Text(errorMessage)
                            .font(.footnote)
                            .foregroundStyle(.orange)
                    }
                    ForEach(days) { day in
                        VStack(alignment: .leading, spacing: 8) {
                            Text(dateHeader(for: day.timestamp))
                                .font(.headline)
                                .foregroundStyle(.primary)

                            HStack {
                                HStack(alignment: .firstTextBaseline, spacing: 8) {
                                    Text(AppLanguage.text("步数"))
                                        .font(.subheadline)
                                        .foregroundStyle(.secondary)
                                    Text("\(day.steps)")
                                        .font(.system(size: 32, weight: .regular, design: .rounded).monospacedDigit())
                                        .foregroundStyle(weRunGreen)
                                    Text(AppLanguage.text("步"))
                                        .font(.subheadline)
                                        .foregroundStyle(.secondary)
                                }

                                Spacer()

                                Button {
                                    if isSelf {
                                        selectedLikeDay = day
                                    } else {
                                        Task { await toggleLike(day) }
                                    }
                                } label: {
                                    let liked = day.isLike == true
                                    HStack(spacing: 6) {
                                        Text("\(day.likeCount)")
                                            .font(.subheadline.monospacedDigit())
                                            .foregroundStyle((liked || (isSelf && day.likeCount > 0)) ? .red : .secondary)
                                        Image(systemName: "heart.fill")
                                            .font(.title3)
                                            .foregroundStyle((liked || (isSelf && day.likeCount > 0)) ? Color.red : Color(.tertiaryLabel))
                                    }
                                    .padding(.vertical, 6)
                                    .padding(.leading, 8)
                                }
                                .buttonStyle(.plain)
                                .disabled(!isSelf && likingDayIds.contains(day.timestamp))
                            }
                            .padding(.horizontal, 18)
                            .padding(.vertical, 18)
                            .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        }
                    }
                }
            }
            .padding(16)
        }
        .background(Color(.systemGroupedBackground))
        .navigationTitle(AppLanguage.text("运动记录"))
        .navigationBarTitleDisplayMode(.inline)
        .sheet(item: $selectedLikeDay) { day in
            WeRunLikeListSheet(
                likeUsers: day.likeList ?? [],
                store: store,
                workspace: workspace
            )
        }
        .refreshable { await loadHistory() }
        .task { await loadHistory() }
    }

    private func dateHeader(for ts: UInt32) -> String {
        guard ts > 0 else { return "" }
        let date = Date(timeIntervalSince1970: TimeInterval(ts))
        let cal = Calendar.current
        if cal.isDateInToday(date) { return AppLanguage.text("今日") }
        if cal.isDateInYesterday(date) { return AppLanguage.text("昨日") }
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "zh_CN")
        fmt.dateFormat = cal.isDate(date, equalTo: Date(), toGranularity: .year) ? "M月d日" : "yyyy年M月d日"
        return fmt.string(from: date)
    }

    private func loadHistory() async {
        guard let workspace, workspace.phase == .connected else { return }
        loading = true
        errorMessage = nil
        defer { loading = false }

        switch await workspace.callMobileFeature("werun_ext_action", params: [
            "op": "history",
            "username": username,
        ]) {
        case .success(let reply):
            let fetched = reply.werunExt?.history ?? []
            if !fetched.isEmpty {
                days = fetched.sorted { $0.timestamp > $1.timestamp }
            } else if !fallbackRecentSteps.isEmpty {
                days = fallbackRecentSteps.sorted { $0.timestamp > $1.timestamp }.map {
                    WeRunHistoryDayPayload(timestamp: $0.timestamp, steps: $0.steps, rankDesc: "", likeCount: 0, sportGoal: 0, isLike: false)
                }
            } else {
                days = []
            }
        case .failure(let err):
            if !fallbackRecentSteps.isEmpty {
                days = fallbackRecentSteps.sorted { $0.timestamp > $1.timestamp }.map {
                    WeRunHistoryDayPayload(timestamp: $0.timestamp, steps: $0.steps, rankDesc: "", likeCount: 0, sportGoal: 0, isLike: false)
                }
            } else {
                errorMessage = err.message
            }
        }
    }

    private func toggleLike(_ day: WeRunHistoryDayPayload) async {
        guard let workspace, workspace.phase == .connected, !isSelf,
              let idx = days.firstIndex(where: { $0.timestamp == day.timestamp }) else { return }
        let wasLiked = days[idx].isLike == true
        let nextLiked = !wasLiked
        let prevCount = days[idx].likeCount
        days[idx].isLike = nextLiked
        days[idx].likeCount = nextLiked ? prevCount + 1 : (prevCount > 0 ? prevCount - 1 : 0)
        likingDayIds.insert(day.timestamp)
        defer { likingDayIds.remove(day.timestamp) }

        let res = await workspace.callMobileFeature("werun_like", params: [
            "username": username,
            "rank_id": rankId ?? "",
            "like": nextLiked,
        ])
        if case .failure(let err) = res {
            if let rollbackIdx = days.firstIndex(where: { $0.timestamp == day.timestamp }) {
                days[rollbackIdx].isLike = wasLiked
                days[rollbackIdx].likeCount = prevCount
            }
            let isToday = Calendar.current.isDateInToday(Date(timeIntervalSince1970: TimeInterval(day.timestamp)))
            errorMessage = isToday ? err.message : AppLanguage.text("历史日期暂不支持再次点赞（\(err.message)）")
        }
    }
}

@MainActor
private struct WeRunLikeListSheet: View {
    let likeUsers: [WeRunLikeUserPayload]
    let store: DemoStore?
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    private var sortedUsers: [WeRunLikeUserPayload] {
        likeUsers.sorted { $0.timestamp > $1.timestamp }
    }

    var body: some View {
        NavigationStack {
            List {
                if sortedUsers.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("暂无好友点赞"),
                        systemImage: "heart",
                        description: Text(AppLanguage.text("当天收到的好友点赞会在此展示。"))
                    )
                } else {
                    ForEach(sortedUsers) { item in
                        NavigationLink {
                            WeRunUserHomeView(
                                target: WeRunHomeNavTarget(
                                    username: item.username,
                                    displayName: resolveName(item.username),
                                    initialSteps: 0,
                                    initialRank: 0,
                                    initialLikeCount: 0,
                                    initialIsLiked: false,
                                    initialCoverUrl: nil,
                                    rankId: nil,
                                    initialDonationUrl: nil
                                ),
                                store: store,
                                workspace: workspace
                            )
                        } label: {
                            HStack(spacing: 12) {
                                Avatar(chat: proxyChat(item.username), size: 38, store: store, workspace: workspace)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(resolveName(item.username))
                                        .font(.body)
                                    if item.timestamp > 0 {
                                        Text(Date(timeIntervalSince1970: TimeInterval(item.timestamp)), format: .dateTime.month().day().hour().minute())
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(AppLanguage.text("收到的赞"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
        }
    }

    private func resolveName(_ uname: String) -> String {
        if let c = store?.snapshot.directory?.contacts[uname] {
            if let r = c.remark?.trimmingCharacters(in: .whitespacesAndNewlines), !r.isEmpty { return r }
            if let n = c.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !n.isEmpty { return n }
            if !c.displayName.isEmpty { return c.displayName }
        }
        return uname
    }

    private func proxyChat(_ uname: String) -> Chat {
        if let store, let c = store.chats.first(where: { $0.id == uname }) { return c }
        return Chat(id: uname, title: resolveName(uname), symbol: "person.fill", tint: 0, group: false)
    }
}

@MainActor
private struct WeRunFollowersListSheet: View {
    let initialFollows: [String]
    let store: DemoStore?
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    @State private var follows: [String]
    @State private var loading = false

    init(initialFollows: [String], store: DemoStore?, workspace: NativeWorkspace?) {
        self.initialFollows = initialFollows
        self.store = store
        self.workspace = workspace
        _follows = State(initialValue: initialFollows)
    }

    var body: some View {
        NavigationStack {
            List {
                if loading && follows.isEmpty {
                    ProgressView(AppLanguage.text("正在加载关注列表…"))
                } else if follows.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("暂无关注的好友"),
                        systemImage: "person.2"
                    )
                } else {
                    ForEach(Array(follows.enumerated()), id: \.offset) { _, uname in
                        NavigationLink {
                            WeRunUserHomeView(
                                target: WeRunHomeNavTarget(
                                    username: uname,
                                    displayName: resolveName(uname),
                                    initialSteps: 0,
                                    initialRank: 0,
                                    initialLikeCount: 0,
                                    initialIsLiked: false,
                                    initialCoverUrl: nil,
                                    rankId: nil,
                                    initialDonationUrl: nil
                                ),
                                store: store,
                                workspace: workspace
                            )
                        } label: {
                            HStack(spacing: 12) {
                                Avatar(chat: proxyChat(uname), size: 38, store: store, workspace: workspace)
                                Text(resolveName(uname))
                                    .font(.body)
                            }
                        }
                    }
                }
            }
            .navigationTitle(AppLanguage.text("关注的人"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .task {
                guard let workspace, workspace.phase == .connected else { return }
                loading = true
                defer { loading = false }
                if case .success(let reply) = await workspace.callMobileFeature("werun_ext_action", params: ["op": "followers"]) {
                    let list = reply.werunExt?.followers ?? []
                    if !list.isEmpty { follows = list }
                }
            }
        }
    }

    private func resolveName(_ uname: String) -> String {
        if let c = store?.snapshot.directory?.contacts[uname] {
            if let r = c.remark?.trimmingCharacters(in: .whitespacesAndNewlines), !r.isEmpty { return r }
            if let n = c.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !n.isEmpty { return n }
            if !c.displayName.isEmpty { return c.displayName }
        }
        return uname
    }

    private func proxyChat(_ uname: String) -> Chat {
        if let store, let c = store.chats.first(where: { $0.id == uname }) { return c }
        return Chat(id: uname, title: resolveName(uname), symbol: "person.fill", tint: 0, group: false)
    }
}

@MainActor
@Observable
final class WeRunHealthKitManager {
    static let shared = WeRunHealthKitManager()

    private static let autoSyncDefaultsKey = "xm.werun.healthkit.autosync"
    private static let throttleInterval: TimeInterval = 5 * 60

    var autoSyncEnabled: Bool = UserDefaults.standard.bool(forKey: autoSyncDefaultsKey) {
        didSet {
            UserDefaults.standard.set(autoSyncEnabled, forKey: Self.autoSyncDefaultsKey)
        }
    }
    var todaySteps: UInt32 = 0
    var statusText: String = ""
    var healthKitAvailable: Bool = HKHealthStore.isHealthDataAvailable()
    var isSyncing: Bool = false

    @ObservationIgnored private let healthStore = HKHealthStore()
    @ObservationIgnored private var lastAutoSyncByAccount: [String: Date] = [:]

    private init() {}

    func requestAuthorizationAndReadTodaySteps() async -> UInt32? {
        healthKitAvailable = HKHealthStore.isHealthDataAvailable()
        let fallbackHint = AppLanguage.text("当前证书未开启 HealthKit 权限，已自动切换为本机运动传感器")
        let hasUsageDescription = (Bundle.main.object(forInfoDictionaryKey: "NSHealthShareUsageDescription") as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false

        guard healthKitAvailable,
              hasUsageDescription,
              let stepType = HKQuantityType.quantityType(forIdentifier: .stepCount) else {
            return await readTodayStepsFromCoreMotionFallback(reasonPrefix: fallbackHint)
        }

        do {
            try await healthStore.requestAuthorization(toShare: [], read: [stepType])
            let now = Date()
            let startOfDay = Calendar.current.startOfDay(for: now)
            let predicate = HKQuery.predicateForSamples(withStart: startOfDay, end: now, options: .strictStartDate)
            final class StepsQueryGate: @unchecked Sendable {
                private let lock = NSLock()
                private var cont: CheckedContinuation<UInt32, Error>?
                private var activeQuery: HKStatisticsQuery?
                private let store: HKHealthStore

                init(store: HKHealthStore) { self.store = store }

                func start(query: HKStatisticsQuery, continuation: CheckedContinuation<UInt32, Error>) {
                    lock.lock()
                    self.cont = continuation
                    self.activeQuery = query
                    lock.unlock()
                    store.execute(query)
                }

                func finish(_ result: Result<UInt32, Error>, cancelQuery: Bool = false) {
                    lock.lock()
                    let pending = cont
                    let running = cancelQuery ? activeQuery : nil
                    cont = nil
                    activeQuery = nil
                    lock.unlock()
                    if let running { store.stop(running) }
                    pending?.resume(with: result)
                }
            }
            let gate = StepsQueryGate(store: self.healthStore)
            let steps: UInt32 = try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { continuation in
                    let query = HKStatisticsQuery(
                        quantityType: stepType,
                        quantitySamplePredicate: predicate,
                        options: .cumulativeSum
                    ) { _, statistics, error in
                        if let error {
                            gate.finish(.failure(error))
                            return
                        }
                        let count = statistics?.sumQuantity()?.doubleValue(for: .count()) ?? 0
                        let clamped = UInt32(max(0, min(Double(UInt32.max), count.rounded(.down))))
                        gate.finish(.success(clamped))
                    }
                    gate.start(query: query, continuation: continuation)
                }
            } onCancel: {
                gate.finish(.failure(CancellationError()), cancelQuery: true)
            }
            todaySteps = steps
            statusText = AppLanguage.text("HealthKit 今日步数：\(steps) 步")
            return steps
        } catch {
            return await readTodayStepsFromCoreMotionFallback(reasonPrefix: fallbackHint)
        }
    }

    func autoSyncIfNeeded(workspace: NativeWorkspace) async {
        guard autoSyncEnabled, workspace.phase == .connected, !isSyncing else { return }
        let account = workspace.account
        if let last = lastAutoSyncByAccount[account],
           Date().timeIntervalSince(last) < Self.throttleInterval {
            return
        }
        _ = await performSync(workspace: workspace, recordAutoSyncTimestamp: true)
    }

    @discardableResult
    func syncTodayStepsNow(workspace: NativeWorkspace) async -> Result<UInt32, MobileFeatureError> {
        guard workspace.phase == .connected else {
            let msg = AppLanguage.text("请先连接微信账号后再同步步数。")
            statusText = msg
            return .failure(.init(message: msg))
        }
        guard !isSyncing else {
            return .failure(.init(message: AppLanguage.text("正在同步步数，请稍候…")))
        }
        return await performSync(workspace: workspace, recordAutoSyncTimestamp: true)
    }

    private func performSync(workspace: NativeWorkspace, recordAutoSyncTimestamp: Bool) async -> Result<UInt32, MobileFeatureError> {
        isSyncing = true
        defer { isSyncing = false }

        guard let steps = await requestAuthorizationAndReadTodaySteps() else {
            let msg = statusText.isEmpty ? AppLanguage.text("未能读取到今日手机步数。") : statusText
            return .failure(.init(message: msg))
        }

        let now = Date()
        let startOfDay = Calendar.current.startOfDay(for: now)
        let beginTs = UInt32(startOfDay.timeIntervalSince1970)
        let endTs = UInt32(now.timeIntervalSince1970)
        switch await workspace.callMobileFeature("werun_ext_action", params: [
            "op": "upload_step",
            "step_count": steps,
            "begin_time": beginTs,
            "end_time": endTs,
        ]) {
        case .success:
            todaySteps = steps
            if recordAutoSyncTimestamp {
                lastAutoSyncByAccount[workspace.account] = Date()
            }
            if statusText.contains("本机运动传感器") {
                statusText = AppLanguage.text("当前证书未开启 HealthKit 权限，已自动切换为本机运动传感器 · 已同步 \(steps) 步")
            } else {
                statusText = AppLanguage.text("已同步今日 HealthKit 步数：\(steps) 步")
            }
            return .success(steps)
        case .failure(let err):
            let msg = MobileFeatureError.friendly(err.message) ?? err.message
            statusText = msg
            return .failure(.init(message: msg))
        }
    }

    private func readTodayStepsFromCoreMotionFallback(reasonPrefix: String) async -> UInt32? {
        guard CMPedometer.isStepCountingAvailable() else {
            statusText = "\(reasonPrefix)；\(AppLanguage.text("当前设备或模拟器不支持计步器（CoreMotion）"))"
            return nil
        }
        let authStatus = CMPedometer.authorizationStatus()
        if authStatus == .denied || authStatus == .restricted {
            statusText = "\(reasonPrefix)；\(AppLanguage.text("未获得「运动与健身」权限"))"
            return nil
        }
        let now = Date()
        let startOfDay = Calendar.current.startOfDay(for: now)
        final class PedometerQueryGate: @unchecked Sendable {
            private let lock = NSLock()
            private var pedometer: CMPedometer?
            private var continuation: CheckedContinuation<Result<UInt32, Error>, Never>?

            func query(from start: Date, to end: Date, continuation: CheckedContinuation<Result<UInt32, Error>, Never>) {
                let instance = CMPedometer()
                lock.lock()
                self.pedometer = instance
                self.continuation = continuation
                lock.unlock()

                DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 10) { [weak self] in
                    self?.finish(.failure(NSError(
                        domain: "WeRunCoreMotion",
                        code: -1,
                        userInfo: [NSLocalizedDescriptionKey: "运动传感器计步读取超时"]
                    )))
                }

                instance.queryPedometerData(from: start, to: end) { [self] data, error in
                    if let error {
                        self.finish(.failure(error))
                    } else {
                        self.finish(.success(data?.numberOfSteps.uint32Value ?? 0))
                    }
                }
            }

            func finish(_ outcome: Result<UInt32, Error>) {
                lock.lock()
                let waiter = continuation
                continuation = nil
                pedometer = nil
                lock.unlock()
                waiter?.resume(returning: outcome)
            }
        }

        let gate = PedometerQueryGate()
        let result: Result<UInt32, Error> = await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                gate.query(from: startOfDay, to: now, continuation: continuation)
            }
        } onCancel: {
            gate.finish(.failure(CancellationError()))
        }
        switch result {
        case .success(let steps):
            todaySteps = steps
            statusText = "\(reasonPrefix)（\(AppLanguage.text("今日")) \(steps) \(AppLanguage.text("步"))）"
            return steps
        case .failure(let err):
            statusText = "\(reasonPrefix)；\(err.localizedDescription)"
            return nil
        }
    }
}

@MainActor
private struct WeRunHealthKitSyncSection: View {
    let workspace: NativeWorkspace?
    var onSynced: (() async -> Void)? = nil

    @State private var manager = WeRunHealthKitManager.shared

    var body: some View {
        Section {
            HStack {
                Label(AppLanguage.text("HealthKit 今日步数"), systemImage: "heart.text.square")
                    .foregroundStyle(.primary)
                Spacer()
                Text("\(manager.todaySteps) \(AppLanguage.text("步"))")
                    .font(.subheadline.monospacedDigit().weight(.semibold))
                    .foregroundStyle(Color(red: 0.03, green: 0.76, blue: 0.38))
            }

            if !manager.statusText.isEmpty {
                Text(manager.statusText)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Toggle(AppLanguage.text("开启 HealthKit 自动同步"), isOn: $manager.autoSyncEnabled)
                .onChange(of: manager.autoSyncEnabled) { _, enabled in
                    guard enabled, let workspace, workspace.phase == .connected else { return }
                    Task {
                        await manager.autoSyncIfNeeded(workspace: workspace)
                        await onSynced?()
                    }
                }

            Button {
                guard let workspace else { return }
                Task {
                    if case .success = await manager.syncTodayStepsNow(workspace: workspace) {
                        await onSynced?()
                    }
                }
            } label: {
                HStack {
                    if manager.isSyncing {
                        ProgressView().padding(.trailing, 4)
                    } else {
                        Image(systemName: "arrow.triangle.2.circlepath")
                            .foregroundStyle(Color(red: 0.03, green: 0.76, blue: 0.38))
                    }
                    Text(AppLanguage.text("立即同步今日步数"))
                        .fontWeight(.medium)
                    Spacer()
                }
            }
            .disabled(manager.isSyncing || workspace?.phase != .connected)
        } header: {
            Text(AppLanguage.text("HealthKit 步数同步"))
        }
    }
}

@MainActor
private struct WeRunHistoryAndSettingsSheet: View {
    var store: DemoStore? = nil
    let workspace: NativeWorkspace?
    var initialCoverUrl: String? = nil
    var championCoverUrl: String? = nil
    @Environment(\.dismiss) private var dismiss

    @State private var history: [WeRunHistoryDayPayload] = []
    @State private var stepItems: [WeRunStepItemPayload] = []
    @State private var followers: [String] = []
    @State private var coverURL = ""
    @State private var motto = ""
    @State private var followInput = ""
    @State private var selectedFriendUsername = ""
    @State private var selectedCoverPhoto: PhotosPickerItem?
    @State private var localCoverPreviewImage: UIImage?
    @State private var showManualCoverURL = false
    @State private var showManualFollowInput = false
    @State private var rankPublic = true
    @State private var loading = false
    @State private var notice: String?

    private var availableFriends: [(id: String, name: String)] {
        guard let contacts = store?.snapshot.directory?.contacts else { return [] }
        let own = workspace?.account
        let followedSet = Set(followers)
        return contacts.values
            .filter { c in
                !c.id.isEmpty
                    && c.id != own
                    && !c.id.hasSuffix("@chatroom")
                    && !c.id.hasSuffix("@openim")
                    && !c.id.hasPrefix("gh_")
                    && c.businessKind == nil
                    && c.isOpenIM != true
                    && !followedSet.contains(c.id)
            }
            .map { (id: $0.id, name: resolvedFriendName($0.id)) }
            .sorted { $0.name.localizedCompare($1.name) == .orderedAscending }
    }

    private var coverPresetURLs: [(label: String, url: String)] {
        var presets: [(String, String)] = []
        if let mine = initialCoverUrl?.trimmingCharacters(in: .whitespacesAndNewlines), !mine.isEmpty {
            presets.append((AppLanguage.text("当前个人封面"), mine))
        }
        if let champ = championCoverUrl?.trimmingCharacters(in: .whitespacesAndNewlines),
           !champ.isEmpty, champ != initialCoverUrl {
            presets.append((AppLanguage.text("今日冠军封面"), champ))
        }
        return presets
    }

    var body: some View {
        NavigationStack {
            Form {
                if let notice {
                    Section { Text(notice).font(.footnote).foregroundStyle(.secondary) }
                }

                WeRunHealthKitSyncSection(workspace: workspace) {
                    await loadAll()
                }

                Section(AppLanguage.text("近期每日步数趋势")) {
                    if loading && stepItems.isEmpty {
                        ProgressView(AppLanguage.text("正在加载步数趋势…"))
                    } else if stepItems.isEmpty {
                        Text(AppLanguage.text("暂无步数趋势数据")).foregroundStyle(.secondary)
                    } else {
                        let recent = Array(stepItems.sorted { $0.timestamp > $1.timestamp }.prefix(14))
                        let maxStep = max(recent.map(\.step).max() ?? 1, 1)
                        ForEach(recent) { item in
                            let ratio = min(1.0, Double(item.step) / Double(maxStep))
                            VStack(alignment: .leading, spacing: 4) {
                                HStack {
                                    Text(Date(timeIntervalSince1970: TimeInterval(item.timestamp)), format: .dateTime.month().day())
                                        .font(.caption.weight(.medium))
                                        .foregroundStyle(.secondary)
                                    Spacer()
                                    Text("\(item.step) \(AppLanguage.text("步"))")
                                        .font(.subheadline.monospacedDigit().weight(.semibold))
                                        .foregroundStyle(weRunGreen)
                                }
                                GeometryReader { geo in
                                    ZStack(alignment: .leading) {
                                        Capsule().fill(Color(.tertiarySystemFill))
                                        Capsule()
                                            .fill(weRunGreen.opacity(0.85))
                                            .frame(width: max(6, geo.size.width * ratio))
                                    }
                                }
                                .frame(height: 6)
                            }
                            .padding(.vertical, 2)
                        }
                    }
                }

                Section(AppLanguage.text("历史步数记录")) {
                    if loading && history.isEmpty {
                        ProgressView(AppLanguage.text("正在加载…"))
                    } else if history.isEmpty {
                        Text(AppLanguage.text("暂无历史记录")).foregroundStyle(.secondary)
                    } else {
                        ForEach(history) { day in
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(Date(timeIntervalSince1970: TimeInterval(day.timestamp)), style: .date)
                                        .font(.subheadline.bold())
                                    if !day.rankDesc.isEmpty {
                                        Text(day.rankDesc).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                                Spacer()
                                Text("\(day.steps) \(AppLanguage.text("步"))")
                                    .font(.headline.monospacedDigit())
                                    .foregroundStyle(.teal)
                            }
                        }
                    }
                }

                Section(AppLanguage.text("封面与签名")) {
                    PhotosPicker(selection: $selectedCoverPhoto, matching: .images) {
                        Label(AppLanguage.text("从相册选择封面预览"), systemImage: "photo.on.rectangle")
                    }
                    if let localCoverPreviewImage {
                        VStack(alignment: .leading, spacing: 6) {
                            Image(uiImage: localCoverPreviewImage)
                                .resizable()
                                .scaledToFill()
                                .frame(maxWidth: .infinity, maxHeight: 130)
                                .clipShape(RoundedRectangle(cornerRadius: 10))
                            Text(AppLanguage.text("已选择本地照片预览；微信运动服务端封面更新需提供可访问的图片 URL。"))
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                    if !coverPresetURLs.isEmpty {
                        Picker(AppLanguage.text("使用已有封面"), selection: $coverURL) {
                            Text(AppLanguage.text("不修改 / 手动指定")).tag("")
                            ForEach(coverPresetURLs, id: \.url) { preset in
                                Text(preset.label).tag(preset.url)
                            }
                        }
                    }
                    DisclosureGroup(AppLanguage.text("粘贴封面图片 URL"), isExpanded: $showManualCoverURL) {
                        TextField(AppLanguage.text("封面图片 URL (https://...)"), text: $coverURL)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                    }
                    TextField(AppLanguage.text("运动签名 / 座右铭"), text: $motto)
                    Button(AppLanguage.text("更新封面与签名")) {
                        Task { await updateCover() }
                    }
                    Toggle(AppLanguage.text("参与好友步数排行榜"), isOn: $rankPublic)
                        .onChange(of: rankPublic) { _, val in
                            Task { await updateSetting(val) }
                        }
                }

                Section(AppLanguage.text("运动关注好友")) {
                    if availableFriends.isEmpty {
                        Text(AppLanguage.text("暂无可添加的好友联系人，可通过下方手动输入添加。"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        HStack {
                            Picker(AppLanguage.text("选择好友"), selection: $selectedFriendUsername) {
                                Text(AppLanguage.text("请选择好友")).tag("")
                                ForEach(availableFriends, id: \.id) { friend in
                                    Text(friend.name).tag(friend.id)
                                }
                            }
                            Button(AppLanguage.text("关注")) {
                                Task { await setFollow(username: selectedFriendUsername, follow: true) }
                            }
                            .buttonStyle(.bordered)
                            .disabled(selectedFriendUsername.isEmpty)
                        }
                    }

                    DisclosureGroup(AppLanguage.text("手动输入微信号"), isExpanded: $showManualFollowInput) {
                        HStack {
                            TextField(AppLanguage.text("好友微信号"), text: $followInput)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                            Button(AppLanguage.text("关注")) {
                                Task { await setFollow(username: followInput, follow: true) }
                            }
                            .buttonStyle(.bordered)
                            .disabled(followInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        }
                    }

                    ForEach(Array(followers.enumerated()), id: \.offset) { _, u in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(resolvedFriendName(u))
                                if resolvedFriendName(u) != u {
                                    Text(u).font(.caption2).foregroundStyle(.secondary)
                                }
                            }
                            Spacer()
                            Button(AppLanguage.text("取消关注"), role: .destructive) {
                                Task { await unfollow(u) }
                            }
                            .buttonStyle(.borderless)
                        }
                    }
                }
            }
            .navigationTitle(AppLanguage.text("微信运动管理"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .onChange(of: selectedCoverPhoto) { _, item in
                guard let item else { return }
                Task {
                    if let data = try? await item.loadTransferable(type: Data.self),
                       let image = UIImage(data: data) {
                        localCoverPreviewImage = image
                    }
                }
            }
            .task {
                if coverURL.isEmpty, let initialCoverUrl, !initialCoverUrl.isEmpty {
                    coverURL = initialCoverUrl
                }
                if let workspace {
                    await WeRunHealthKitManager.shared.autoSyncIfNeeded(workspace: workspace)
                }
                await loadAll()
            }
        }
    }

    private func resolvedFriendName(_ uname: String) -> String {
        if let c = store?.snapshot.directory?.contacts[uname] {
            if let r = c.remark?.trimmingCharacters(in: .whitespacesAndNewlines), !r.isEmpty { return r }
            if let n = c.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !n.isEmpty { return n }
            if !c.displayName.isEmpty { return c.displayName }
        }
        return uname
    }

    private func loadAll() async {
        guard let workspace, workspace.phase == .connected else { return }
        loading = true
        defer { loading = false }
        if case .success(let r1) = await workspace.callMobileFeature("werun_ext_action", params: ["op": "history"]) {
            history = r1.werunExt?.history ?? []
        }
        if case .success(let r2) = await workspace.callMobileFeature("werun_ext_action", params: ["op": "followers"]) {
            followers = r2.werunExt?.followers ?? []
        }
        if case .success(let r3) = await workspace.callMobileFeature("werun_ext_action", params: ["op": "step_list"]) {
            stepItems = r3.werunExt?.stepItems ?? []
        }
    }

    private func updateCover() async {
        guard let workspace, workspace.phase == .connected else { return }
        switch await workspace.callMobileFeature("werun_ext_action", params: [
            "op": "update_cover",
            "cover_url": coverURL,
            "motto": motto,
        ]) {
        case .success: notice = AppLanguage.text("已更新运动封面与签名")
        case .failure(let err): notice = err.message
        }
    }

    private func updateSetting(_ on: Bool) async {
        guard let workspace, workspace.phase == .connected else { return }
        _ = await workspace.callMobileFeature("werun_ext_action", params: [
            "op": "rank_setting",
            "flag": on ? 1 : 0,
        ])
    }

    private func setFollow(username raw: String, follow: Bool) async {
        let u = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !u.isEmpty, let workspace, workspace.phase == .connected else { return }
        switch await workspace.callMobileFeature("werun_ext_action", params: [
            "op": "follow",
            "username": u,
            "follow": follow,
        ]) {
        case .success:
            followInput = ""
            selectedFriendUsername = ""
            await loadAll()
        case .failure(let err):
            notice = err.message
        }
    }

    private func unfollow(_ u: String) async {
        guard let workspace, workspace.phase == .connected else { return }
        _ = await workspace.callMobileFeature("werun_ext_action", params: [
            "op": "follow",
            "username": u,
            "follow": false,
        ])
        await loadAll()
    }
}

// MARK: - 收货地址管理 (RcptInfo)

@MainActor
struct ReceiptAddressListPanel: View {
    let workspace: NativeWorkspace?

    @State private var addresses: [RcptAddressNodePayload] = []
    @State private var loading = false
    @State private var showEditor = false
    @State private var editingNode: RcptAddressNodePayload?
    @State private var errorMessage: String?

    var body: some View {
        List {
            if let errorMessage, !addresses.isEmpty {
                Text(errorMessage).font(.footnote).foregroundStyle(.red)
            }
            if loading {
                ProgressView(AppLanguage.text("正在加载收货地址…"))
            } else if addresses.isEmpty {
                ContentUnavailableView(
                    AppLanguage.text("暂无收货地址"),
                    systemImage: "location.square",
                    description: Text(errorMessage ?? AppLanguage.text("点击右上角 + 添加或智能解析收货地址。"))
                )
            } else {
                ForEach(Array(addresses.enumerated()), id: \.offset) { _, addr in
                    Button {
                        editingNode = addr
                        showEditor = true
                    } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Text(addr.name).font(.headline)
                                Text(addr.phone).font(.subheadline).foregroundStyle(.secondary)
                            }
                            Text("\(addr.province)\(addr.city)\(addr.district)\(addr.detail)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .swipeActions {
                        Button(AppLanguage.text("删除"), role: .destructive) {
                            Task { await remove(addr) }
                        }
                    }
                }
            }
        }
        .navigationTitle(AppLanguage.text("我的收货地址"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button {
                    editingNode = nil
                    showEditor = true
                } label: {
                    Image(systemName: "plus")
                }
            }
        }
        .refreshable { await load() }
        .task { await load() }
        .sheet(isPresented: $showEditor) {
            ReceiptAddressEditorSheet(existing: editingNode, workspace: workspace) { next in
                if next.isEmpty {
                    Task { await load() }
                } else {
                    addresses = next
                    errorMessage = nil
                }
            }
        }
    }

    private func load() async {
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可管理收货地址。")
            return
        }
        loading = true
        defer { loading = false }
        switch await workspace.callMobileFeature("rcpt_info_action", params: ["op": "query"]) {
        case .success(let reply):
            addresses = reply.rcptInfo?.addresses ?? []
        case .failure(let err):
            errorMessage = err.message
        }
    }

    private func remove(_ addr: RcptAddressNodePayload) async {
        guard let workspace, workspace.phase == .connected else { return }
        let dict: [String: Any] = ["id": addr.id, "name": addr.name, "phone": addr.phone, "province": addr.province, "city": addr.city, "district": addr.district, "detail": addr.detail, "zipcode": addr.zipcode]
        switch await workspace.callMobileFeature("rcpt_info_action", params: ["op": "remove", "node": dict]) {
        case .success(let reply):
            if let next = reply.rcptInfo?.addresses {
                addresses = next
            } else {
                addresses = addresses.filter { $0.id != addr.id }
            }
            errorMessage = nil
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}

@MainActor
private struct ReceiptAddressEditorSheet: View {
    let existing: RcptAddressNodePayload?
    let workspace: NativeWorkspace?
    let onSaved: ([RcptAddressNodePayload]) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var pasteText = ""
    @State private var name = ""
    @State private var phone = ""
    @State private var province = ""
    @State private var city = ""
    @State private var district = ""
    @State private var detail = ""
    @State private var zipcode = ""
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Form {
                Section(AppLanguage.text("智能解析粘贴地址")) {
                    TextField(AppLanguage.text("粘贴如：张三 13800138000 广东省深圳市南山区..."), text: $pasteText, axis: .vertical)
                        .lineLimit(2...4)
                    Button(AppLanguage.text("智能识别填充")) {
                        Task { await analyse() }
                    }
                    .disabled(pasteText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || busy)
                }

                Section(AppLanguage.text("地址详情")) {
                    TextField(AppLanguage.text("收货人"), text: $name)
                    TextField(AppLanguage.text("手机号"), text: $phone)
                        .keyboardType(.phonePad)
                    TextField(AppLanguage.text("省"), text: $province)
                    TextField(AppLanguage.text("市"), text: $city)
                    TextField(AppLanguage.text("区/县"), text: $district)
                    TextField(AppLanguage.text("详细地址"), text: $detail)
                    TextField(AppLanguage.text("邮编"), text: $zipcode)
                }

                if let error {
                    Section { Text(error).font(.footnote).foregroundStyle(.red) }
                }
            }
            .navigationTitle(AppLanguage.text(existing == nil ? "新增收货地址" : "编辑收货地址"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(AppLanguage.text("保存")) {
                        Task { await save() }
                    }
                    .disabled(busy)
                }
            }
            .task {
                if let existing {
                    name = existing.name
                    phone = existing.phone
                    province = existing.province
                    city = existing.city
                    district = existing.district
                    detail = existing.detail
                    zipcode = existing.zipcode
                }
            }
        }
    }

    private func analyse() async {
        guard let workspace, workspace.phase == .connected else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("rcpt_info_action", params: [
            "op": "analyse",
            "raw_text": pasteText,
        ]) {
        case .success(let reply):
            if let p = reply.rcptInfo?.parsed {
                if !p.name.isEmpty { name = p.name }
                if !p.phone.isEmpty { phone = p.phone }
                if !p.province.isEmpty { province = p.province }
                if !p.city.isEmpty { city = p.city }
                if !p.district.isEmpty { district = p.district }
                if !p.detail.isEmpty { detail = p.detail }
                if !p.zipcode.isEmpty { zipcode = p.zipcode }
            }
        case .failure(let err):
            error = err.message
        }
    }

    private func validationError() -> String? {
        func t(_ s: String) -> String { s.trimmingCharacters(in: .whitespacesAndNewlines) }
        if t(name).isEmpty { return AppLanguage.text("请填写收件人") }
        let p = t(phone)
        if p.isEmpty { return AppLanguage.text("请填写手机号") }
        let digits = p.filter { $0.isNumber || $0 == "+" || $0 == "-" || $0 == " " }
        if digits.count != p.count || p.filter({ $0.isNumber }).count < 6 {
            return AppLanguage.text("手机号格式不正确")
        }
        if t(province).isEmpty { return AppLanguage.text("请填写省") }
        if t(city).isEmpty { return AppLanguage.text("请填写市") }
        if t(detail).isEmpty { return AppLanguage.text("请填写详细地址") }
        return nil
    }

    private func save() async {
        if let msg = validationError() {
            error = msg
            return
        }
        guard let workspace, workspace.phase == .connected else {
            error = AppLanguage.text("当前未连接微信账号")
            return
        }
        error = nil
        busy = true
        defer { busy = false }
        let trim: (String) -> String = { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
        let node: [String: Any] = [
            "id": existing?.id ?? 0,
            "name": trim(name),
            "phone": trim(phone),
            "province": trim(province),
            "city": trim(city),
            "district": trim(district),
            "detail": trim(detail),
            "zipcode": trim(zipcode),
        ]
        switch await workspace.callMobileFeature("rcpt_info_action", params: [
            "op": existing == nil ? "add" : "update",
            "node": node,
        ]) {
        case .success(let reply):
            onSaved(reply.rcptInfo?.addresses ?? [])
            dismiss()
        case .failure(let err):
            error = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}

// MARK: - 我的红包封面

private struct RedPacketStoryTarget: Identifiable, Equatable {
    let id = UUID()
    let packetId: String
    let cover: RedPacketCoverSummaryPayload?
}

@MainActor
struct MyRedPacketCoversPanel: View {
    let workspace: NativeWorkspace?
    @State private var covers: [RedPacketCoverSummaryPayload] = []
    @State private var loading = false
    @State private var errorMessage: String?
    @State private var queryId = ""
    @State private var showManualLookup = false
    @State private var storyTarget: RedPacketStoryTarget?

    private let columns = [GridItem(.flexible(), spacing: 12), GridItem(.flexible(), spacing: 12)]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if loading {
                    ProgressView(AppLanguage.text("正在加载红包封面…")).frame(maxWidth: .infinity)
                } else if covers.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("暂无红包封面"),
                        systemImage: "giftcard",
                        description: Text(errorMessage ?? AppLanguage.text("当前账号暂无可用红包封面。"))
                    )
                } else {
                    LazyVGrid(columns: columns, spacing: 12) {
                        ForEach(covers) { cover in
                            Button {
                                let resolvedId = (cover.packetId?.isEmpty == false) ? (cover.packetId ?? "") : cover.coverId
                                storyTarget = RedPacketStoryTarget(packetId: resolvedId, cover: cover)
                            } label: {
                                coverCard(cover)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal)
                }

                DisclosureGroup(AppLanguage.text("按红包/封面 ID 查询"), isExpanded: $showManualLookup) {
                    HStack(spacing: 8) {
                        TextField(AppLanguage.text("输入封面/红包 ID"), text: $queryId)
                            .textFieldStyle(.roundedBorder)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Button(AppLanguage.text("查询")) {
                            let id = queryId.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !id.isEmpty else { return }
                            storyTarget = RedPacketStoryTarget(packetId: id, cover: nil)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(Color(red: 0.8, green: 0.1, blue: 0.1))
                        .disabled(queryId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    .padding(.top, 6)
                }
                .padding(.horizontal)
            }
            .padding(.vertical)
        }
        .navigationTitle(AppLanguage.text("我的红包封面"))
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await load() }
        .task { await load() }
        .sheet(item: $storyTarget) { target in
            RedPacketCoverDetailSheet(target: target, workspace: workspace)
        }
    }

    private func coverCard(_ cover: RedPacketCoverSummaryPayload) -> some View {
        VStack(spacing: 6) {
            RedPacketCoverArt(thumbUrl: cover.thumbUrl)
                .frame(height: 170)
                .overlay(alignment: .topTrailing) {
                    if let remain = cover.remain, remain > 0 {
                        Text(AppLanguage.text("剩余 \(remain)"))
                            .font(.caption2.weight(.medium))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(.black.opacity(0.55), in: Capsule())
                            .padding(6)
                    }
                }
            Text(cover.title.isEmpty ? AppLanguage.text("红包封面") : cover.title)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(Color(red: 1.0, green: 0.9, blue: 0.6))
                .lineLimit(1)
            if let pid = cover.packetId, !pid.isEmpty {
                Text(pid)
                    .font(.caption2)
                    .foregroundStyle(Color(red: 1.0, green: 0.9, blue: 0.6).opacity(0.7))
                    .lineLimit(1)
            } else if let btn = cover.buttonText, !btn.isEmpty {
                Text(btn)
                    .font(.caption2)
                    .foregroundStyle(Color(red: 1.0, green: 0.9, blue: 0.6).opacity(0.8))
                    .lineLimit(1)
            }
        }
        .padding(10)
        .frame(maxWidth: .infinity)
        .background(
            RoundedRectangle(cornerRadius: 14)
                .fill(LinearGradient(colors: [Color(red: 0.86, green: 0.18, blue: 0.16), Color(red: 0.55, green: 0.05, blue: 0.07)], startPoint: .top, endPoint: .bottom))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(Color(red: 0.95, green: 0.78, blue: 0.4), lineWidth: 1.5)
        )
    }

    private func load() async {
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可查看红包封面。")
            return
        }
        loading = true
        defer { loading = false }
        switch await workspace.callMobileFeature("light_tool_action", params: ["op": "redpacket_covers"]) {
        case .success(let reply):
            covers = reply.lightTool?.covers ?? []
            errorMessage = nil
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}

private struct RedPacketCoverArt: View {
    let thumbUrl: String?

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 10).fill(Color.black.opacity(0.12))
            if let thumbUrl, let url = URL(string: thumbUrl) {
                AsyncImage(url: url) { phase in
                    switch phase {
                    case .success(let img):
                        img.resizable().scaledToFit()
                    case .failure:
                        Image(systemName: "giftcard.fill").font(.largeTitle).foregroundStyle(Color(red: 1.0, green: 0.9, blue: 0.6))
                    default:
                        ProgressView().tint(.white)
                    }
                }
            } else {
                Image(systemName: "giftcard.fill").font(.largeTitle).foregroundStyle(Color(red: 1.0, green: 0.9, blue: 0.6))
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 10))
    }
}

@MainActor
private struct RedPacketCoverDetailSheet: View {
    let target: RedPacketStoryTarget
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    @State private var loading = false
    @State private var story: RedPacketStoryPayload?
    @State private var errorMessage: String?
    @State private var manualPacketId: String
    @State private var showManualLookup = false
    @State private var webURL: URL?

    init(target: RedPacketStoryTarget, workspace: NativeWorkspace?) {
        self.target = target
        self.workspace = workspace
        let prefill = (target.cover?.packetId?.isEmpty == false)
            ? (target.cover?.packetId ?? "")
            : (target.packetId.isEmpty ? (target.cover?.coverId ?? "") : target.packetId)
        _manualPacketId = State(initialValue: prefill)
    }

    private var hasAutoStoryPacketId: Bool {
        if let pid = target.cover?.packetId, !pid.isEmpty { return true }
        return target.cover == nil && !target.packetId.isEmpty
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    if let cover = target.cover {
                        RedPacketCoverArt(thumbUrl: cover.thumbUrl)
                            .frame(height: 320)
                            .padding(10)
                            .background(
                                RoundedRectangle(cornerRadius: 16)
                                    .fill(LinearGradient(colors: [Color(red: 0.86, green: 0.18, blue: 0.16), Color(red: 0.55, green: 0.05, blue: 0.07)], startPoint: .top, endPoint: .bottom))
                            )
                            .overlay(RoundedRectangle(cornerRadius: 16).stroke(Color(red: 0.95, green: 0.78, blue: 0.4), lineWidth: 1.5))
                        Text(cover.title).font(.title3.bold())
                        if let remain = cover.remain, remain > 0 {
                            Text(AppLanguage.text("剩余 \(remain) 个可领取"))
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                        if let claimURL = validLink(cover.receiveUrl) {
                            Button {
                                webURL = claimURL
                            } label: {
                                Label(
                                    (cover.buttonText?.isEmpty == false) ? (cover.buttonText ?? "") : AppLanguage.text("领取封面"),
                                    systemImage: "giftcard.fill"
                                )
                                .frame(maxWidth: .infinity)
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(Color(red: 0.82, green: 0.12, blue: 0.12))
                        }
                    }

                    if hasAutoStoryPacketId {
                        Text(target.cover?.packetId ?? target.packetId)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .textSelection(.enabled)
                    } else {
                        DisclosureGroup(AppLanguage.text("按红包/封面 ID 查询"), isExpanded: $showManualLookup) {
                            VStack(alignment: .leading, spacing: 8) {
                                HStack(spacing: 8) {
                                    TextField(AppLanguage.text("输入封面/红包 ID"), text: $manualPacketId)
                                        .textFieldStyle(.roundedBorder)
                                        .textInputAutocapitalization(.never)
                                        .autocorrectionDisabled()
                                    Button(AppLanguage.text("查询")) {
                                        let pid = manualPacketId.trimmingCharacters(in: .whitespacesAndNewlines)
                                        guard !pid.isEmpty else { return }
                                        Task { await loadStory(packetId: pid) }
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .tint(Color(red: 0.82, green: 0.12, blue: 0.12))
                                    .disabled(manualPacketId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || loading)
                                }
                            }
                            .padding(.top, 6)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }

                    if loading {
                        ProgressView(AppLanguage.text("正在加载封面故事…"))
                    } else if let errorMessage {
                        VStack(spacing: 8) {
                            Text(errorMessage).font(.footnote).foregroundStyle(.red).multilineTextAlignment(.center)
                            let retryId = hasAutoStoryPacketId ? (target.cover?.packetId ?? target.packetId) : manualPacketId.trimmingCharacters(in: .whitespacesAndNewlines)
                            if !retryId.isEmpty {
                                Button(AppLanguage.text("重试")) { Task { await loadStory(packetId: retryId) } }
                                    .buttonStyle(.bordered)
                            }
                        }
                    } else if let story {
                        storyView(story)
                    } else if hasAutoStoryPacketId {
                        Text(AppLanguage.text("该封面暂无故事")).foregroundStyle(.secondary)
                    }
                }
                .padding()
            }
            .navigationTitle(AppLanguage.text("红包封面详情"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .sheet(item: $webURL) { url in
                WeChatWebViewerSheet(initialURL: url, workspace: workspace)
            }
            .task {
                if let pid = target.cover?.packetId, !pid.isEmpty {
                    await loadStory(packetId: pid)
                } else if target.cover == nil && !target.packetId.isEmpty {
                    await loadStory(packetId: target.packetId)
                }
            }
        }
    }

    @ViewBuilder
    private func storyView(_ s: RedPacketStoryPayload) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) {
                if let logo = s.logoUrl, let url = URL(string: logo) {
                    AsyncImage(url: url) { phase in
                        if case .success(let img) = phase {
                            img.resizable().scaledToFill()
                        } else {
                            Color.gray.opacity(0.2)
                        }
                    }
                    .frame(width: 44, height: 44)
                    .clipShape(Circle())
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text(s.title).font(.headline)
                    if !s.corpName.isEmpty {
                        Text(s.corpName).font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            if !s.description.isEmpty {
                Text(s.description).font(.subheadline)
            }
            ForEach(Array(s.mediaUrls.enumerated()), id: \.offset) { _, m in
                if let url = URL(string: m) {
                    AsyncImage(url: url) { phase in
                        if case .success(let img) = phase {
                            img.resizable().scaledToFit()
                        } else {
                            Color.gray.opacity(0.15).frame(height: 120)
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                }
            }
            if let link = validLink(s.sameReceiveLink) ?? validLink(s.actionUrl) {
                let text = (s.actionButtonText?.isEmpty == false) ? (s.actionButtonText ?? "") : AppLanguage.text("查看详情")
                Button(text) {
                    webURL = link
                }
                .buttonStyle(.borderedProminent)
                .tint(Color(red: 0.8, green: 0.1, blue: 0.1))
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func validLink(_ raw: String?) -> URL? {
        guard let raw, !raw.isEmpty, let url = URL(string: raw),
              let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return nil }
        return url
    }

    private func loadStory(packetId: String) async {
        let pid = packetId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !pid.isEmpty else { return }
        guard let workspace, workspace.phase == .connected else {
            loading = false
            errorMessage = AppLanguage.text("连接微信账号后可查看封面故事。")
            return
        }
        loading = true
        errorMessage = nil
        defer { loading = false }
        switch await workspace.callMobileFeature("light_tool_action", params: ["op": "redpacket_story", "text": pid]) {
        case .success(let reply):
            story = reply.lightTool?.story
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}
