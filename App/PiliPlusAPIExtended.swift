import Foundation
import Security

// MARK: - Extended Bilibili Endpoints on PiliPlusAPIClient

extension PiliPlusAPIClient {
    // MARK: - Helper Request Methods

    func rawJSONRequest(
        _ baseURL: String,
        method: String = "GET",
        query: [String: String] = [:],
        jsonBody: Any? = nil,
        referer: String = PiliPlusAPIClient.referer,
        includeAuth: Bool = true
    ) async throws -> [String: Any] {
        await ensureBuvidIfNeeded()
        guard var comps = URLComponents(string: baseURL) else { throw PiliAPIError.invalidURL }
        if !query.isEmpty {
            var existing = comps.queryItems ?? []
            existing.append(contentsOf: query.keys.sorted().map { URLQueryItem(name: $0, value: query[$0]) })
            comps.queryItems = existing
        }
        guard let url = comps.url else { throw PiliAPIError.invalidURL }
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(referer, forHTTPHeaderField: "Referer")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        let effectiveAuth = includeAuth && !PiliPlusCredentialStore.shared.guestMode
        let cookie = credentials.cookieHeader(includeAuth: effectiveAuth)
        if !cookie.isEmpty { req.setValue(cookie, forHTTPHeaderField: "Cookie") }
        if let jsonBody {
            req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
            req.httpBody = try JSONSerialization.data(withJSONObject: jsonBody)
        }
        let (data, _) = try await session.data(for: req)
        guard let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw PiliAPIError.decodeFailed
        }
        return obj
    }

    func postJSON(
        _ baseURL: String,
        query: [String: String] = [:],
        body: Any,
        referer: String = PiliPlusAPIClient.referer,
        requireLogin: Bool = true
    ) async throws -> [String: Any] {
        if requireLogin, !credentials.isLoggedIn { throw PiliAPIError.loginRequired }
        var q = query
        if requireLogin, q["csrf"] == nil {
            q["csrf"] = credentials.biliJct
        }
        let root = try await rawJSONRequest(baseURL, method: "POST", query: q, jsonBody: body, referer: referer, includeAuth: true)
        let code = root["code"] as? Int ?? -1
        if code != 0 {
            throw PiliAPIError.server(code: code, message: (root["message"] as? String) ?? "")
        }
        return root
    }

    func multipartUpload(
        _ baseURL: String,
        fileField: String,
        filename: String,
        mimeType: String,
        fileData: Data,
        fields: [String: String]
    ) async throws -> [String: Any] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        await ensureBuvidIfNeeded()
        guard let url = URL(string: baseURL) else { throw PiliAPIError.invalidURL }
        let boundary = "----PiliPlusBoundary\(UUID().uuidString.replacingOccurrences(of: "-", with: ""))"
        var body = Data()
        for (k, v) in fields {
            body.append(Data("--\(boundary)\r\n".utf8))
            body.append(Data("Content-Disposition: form-data; name=\"\(k)\"\r\n\r\n".utf8))
            body.append(Data("\(v)\r\n".utf8))
        }
        body.append(Data("--\(boundary)\r\n".utf8))
        body.append(Data("Content-Disposition: form-data; name=\"\(fileField)\"; filename=\"\(filename)\"\r\n".utf8))
        body.append(Data("Content-Type: \(mimeType)\r\n\r\n".utf8))
        body.append(fileData)
        body.append(Data("\r\n--\(boundary)--\r\n".utf8))

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(Self.referer, forHTTPHeaderField: "Referer")
        req.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        req.setValue(credentials.cookieHeader(includeAuth: true), forHTTPHeaderField: "Cookie")
        req.httpBody = body

        let (data, _) = try await session.data(for: req)
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw PiliAPIError.decodeFailed
        }
        let code = root["code"] as? Int ?? -1
        if code != 0 {
            throw PiliAPIError.server(code: code, message: (root["message"] as? String) ?? "")
        }
        return root
    }

    // MARK: - DASH Play Stream, Subtitles, Chapters, Videoshot, AI Summary

    func fetchDashPlayStream(
        bvid: String,
        aid: Int = 0,
        cid: Int,
        qn: Int = 80,
        preferredCodec: PiliVideoCodec = .hevc,
        preferredAudioQn: PiliAudioQualityOption = .k192
    ) async throws -> PiliDashBundle {
        let includeAuth = !PiliPlusCredentialStore.shared.incognitoPlay
        let noLogin1080 = !credentials.isLoggedIn && PiliRuntimeConfigCache.shared.noLogin1080P
        let effectiveQn = noLogin1080 ? max(qn, 80) : qn
        var query: [String: String] = [
            "cid": "\(cid)",
            "qn": "\(effectiveQn)",
            "fnval": "4048",
            "fnver": "0",
            "fourk": "1",
        ]
        if noLogin1080 { query["try_look"] = "1" }
        if !bvid.isEmpty {
            query["bvid"] = bvid
        } else if aid > 0 {
            query["avid"] = "\(aid)"
        }
        let raw = try await getData(
            "https://api.bilibili.com/x/player/wbi/playurl",
            query: query,
            wbi: true,
            includeAuth: includeAuth
        )
        guard let dict = raw as? [String: Any],
              let dash = dict["dash"] as? [String: Any] else {
            throw PiliAPIError.noPlayableStream
        }
        return try parseDashBundle(dict: dict, dash: dash, qn: effectiveQn, preferredCodec: preferredCodec, preferredAudioQn: preferredAudioQn)
    }

    func fetchPGCDashPlayStream(
        epID: Int,
        cid: Int,
        qn: Int = 80,
        preferredCodec: PiliVideoCodec = .hevc,
        preferredAudioQn: PiliAudioQualityOption = .k192
    ) async throws -> PiliDashBundle {
        let includeAuth = !PiliPlusCredentialStore.shared.incognitoPlay
        let raw = try await getData(
            "https://api.bilibili.com/pgc/player/web/v2/playurl",
            query: [
                "ep_id": "\(epID)",
                "cid": "\(cid)",
                "qn": "\(qn)",
                "fnval": "4048",
                "fnver": "0",
                "fourk": "1",
            ],
            wbi: false,
            includeAuth: includeAuth
        )
        let rootDict = raw as? [String: Any] ?? [:]
        let videoInfo = (rootDict["video_info"] as? [String: Any]) ?? rootDict
        guard let dash = videoInfo["dash"] as? [String: Any] else {
            throw PiliAPIError.noPlayableStream
        }
        return try parseDashBundle(dict: videoInfo, dash: dash, qn: qn, preferredCodec: preferredCodec, preferredAudioQn: preferredAudioQn)
    }

    private func parseDashBundle(
        dict: [String: Any],
        dash: [String: Any],
        qn: Int,
        preferredCodec: PiliVideoCodec,
        preferredAudioQn: PiliAudioQualityOption
    ) throws -> PiliDashBundle {
        let acceptQns = dict["accept_quality"] as? [Int] ?? []
        let acceptDesc = dict["accept_description"] as? [String] ?? []
        var qualities: [PiliQualityOption] = []
        for (idx, q) in acceptQns.enumerated() {
            let label = idx < acceptDesc.count ? acceptDesc[idx] : "画质 \(q)"
            qualities.append(PiliQualityOption(qn: q, label: label))
        }
        let videoTracks = (dash["video"] as? [[String: Any]] ?? []).compactMap(Self.parseDashTrack)
        let audioTracks = (dash["audio"] as? [[String: Any]] ?? []).compactMap(Self.parseDashTrack)
        let dolbyRaw = (dash["dolby"] as? [String: Any])?["audio"] as? [[String: Any]] ?? []
        let dolbyTrack = dolbyRaw.compactMap(Self.parseDashTrack).first
        let flacTrack = ((dash["flac"] as? [String: Any])?["audio"] as? [String: Any]).flatMap(Self.parseDashTrack)

        guard !videoTracks.isEmpty else {
            throw PiliAPIError.noPlayableStream
        }

        let currentQn = dict["quality"] as? Int ?? qn
        let sameQn = videoTracks.filter { $0.trackID == currentQn }
        let pool = sameQn.isEmpty ? videoTracks : sameQn
        let selectedVideo = pool.first { $0.codecID == preferredCodec.rawValue }
            ?? pool.first { $0.codecID == PiliVideoCodec.avc.rawValue }
            ?? pool.first!

        var selectedAudio: PiliDashTrack?
        if preferredAudioQn == .dolby, let dolbyTrack {
            selectedAudio = dolbyTrack
        } else if preferredAudioQn == .hiRes, let flacTrack {
            selectedAudio = flacTrack
        } else {
            selectedAudio = audioTracks.first { $0.trackID == preferredAudioQn.rawValue }
                ?? audioTracks.max { $0.bandwidth < $1.bandwidth }
        }

        let curLabel = qualities.first { $0.qn == currentQn }?.label ?? "\(currentQn)P"
        return PiliDashBundle(
            quality: currentQn,
            qualityLabel: curLabel,
            availableQualities: qualities.isEmpty ? [PiliQualityOption(qn: currentQn, label: curLabel)] : qualities,
            videoTracks: videoTracks,
            audioTracks: audioTracks,
            dolbyAudioTrack: dolbyTrack,
            flacAudioTrack: flacTrack,
            selectedVideo: selectedVideo,
            selectedAudio: selectedAudio,
            headers: [
                "Referer": Self.referer,
                "User-Agent": Self.browserUserAgent,
            ]
        )
    }

    private static func parseDashTrack(_ raw: [String: Any]) -> PiliDashTrack? {
        let baseURL = PiliFormat.httpsURL((raw["baseUrl"] as? String) ?? (raw["base_url"] as? String) ?? "")
        guard !baseURL.isEmpty else { return nil }
        let seg = raw["SegmentBase"] as? [String: Any] ?? raw["segment_base"] as? [String: Any] ?? [:]
        let backups = ((raw["backupUrl"] as? [String]) ?? (raw["backup_url"] as? [String]) ?? []).map { PiliFormat.httpsURL($0) }
        return PiliDashTrack(
            trackID: raw["id"] as? Int ?? 0,
            baseURL: baseURL,
            backupURLs: backups.filter { !$0.isEmpty },
            bandwidth: raw["bandwidth"] as? Int ?? 0,
            codecs: (raw["codecs"] as? String) ?? "",
            codecID: raw["codecid"] as? Int ?? 7,
            mimeType: (raw["mimeType"] as? String) ?? (raw["mime_type"] as? String) ?? "video/mp4",
            width: raw["width"] as? Int ?? 0,
            height: raw["height"] as? Int ?? 0,
            frameRate: (raw["frameRate"] as? String) ?? (raw["frame_rate"] as? String) ?? "",
            initRange: (seg["Initialization"] as? String) ?? (seg["initialization"] as? String) ?? "",
            indexRange: (seg["indexRange"] as? String) ?? (seg["index_range"] as? String) ?? ""
        )
    }

    func fetchPlayerV2Info(
        aid: Int,
        bvid: String,
        cid: Int
    ) async -> (subtitles: [PiliSubtitleTrack], chapters: [PiliVideoChapter], lastPlaySeconds: Double, onlineCount: String) {
        var query: [String: String] = ["cid": "\(cid)"]
        if aid > 0 { query["aid"] = "\(aid)" }
        if !bvid.isEmpty { query["bvid"] = bvid }
        guard let raw = try? await getData("https://api.bilibili.com/x/player/wbi/v2", query: query, wbi: true, includeAuth: true),
              let dict = raw as? [String: Any] else {
            return ([], [], 0, "")
        }

        let subtitleContainer = dict["subtitle"] as? [String: Any]
        let rawSubs = subtitleContainer?["subtitles"] as? [[String: Any]] ?? []
        let subtitles = rawSubs.compactMap { item -> PiliSubtitleTrack? in
            let url = PiliFormat.httpsURL((item["subtitle_url"] as? String) ?? "")
            guard !url.isEmpty else { return nil }
            let lan = (item["lan"] as? String) ?? "zh"
            return PiliSubtitleTrack(
                id: "\(item["id_str"] as? String ?? lan)_\(lan)",
                lan: lan,
                lanDoc: (item["lan_doc"] as? String) ?? lan,
                subtitleURL: url,
                isAI: lan.hasPrefix("ai-") || ((item["type"] as? Int ?? 0) == 1)
            )
        }

        let rawViewPoints = dict["view_points"] as? [[String: Any]] ?? []
        let chapters = rawViewPoints.compactMap { vp -> PiliVideoChapter? in
            let content = (vp["content"] as? String) ?? ""
            guard !content.isEmpty else { return nil }
            return PiliVideoChapter(
                title: content,
                from: Double(vp["from"] as? Int ?? 0),
                to: Double(vp["to"] as? Int ?? 0),
                imgURL: PiliFormat.httpsURL((vp["imgUrl"] as? String) ?? "")
            )
        }

        let lastPlayMs = dict["last_play_time"] as? Int ?? 0
        let online = ((dict["online_switch"] as? [String: Any])?["enable_gray_dash_playback"] as? String) ?? ""
        return (subtitles, chapters, Double(lastPlayMs) / 1000.0, online)
    }

    func fetchSubtitleCues(url rawURL: String) async throws -> [PiliSubtitleCue] {
        let normalized = PiliFormat.httpsURL(rawURL)
        guard let url = URL(string: normalized) else { throw PiliAPIError.invalidURL }
        var req = URLRequest(url: url)
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        let (data, _) = try await session.data(for: req)
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let body = obj["body"] as? [[String: Any]] else {
            return []
        }
        return body.compactMap { row in
            let from = (row["from"] as? Double) ?? Double(row["from"] as? Int ?? 0)
            let to = (row["to"] as? Double) ?? Double(row["to"] as? Int ?? 0)
            let content = (row["content"] as? String) ?? ""
            guard !content.isEmpty else { return nil }
            return PiliSubtitleCue(from: from, to: to, content: content)
        }
    }

    func fetchVideoshot(aid: Int, bvid: String, cid: Int) async -> PiliVideoshotData? {
        var query: [String: String] = ["cid": "\(cid)", "index": "1"]
        if !bvid.isEmpty { query["bvid"] = bvid } else if aid > 0 { query["aid"] = "\(aid)" }
        guard let raw = try? await getData("https://api.bilibili.com/x/player/videoshot", query: query, includeAuth: false),
              let d = raw as? [String: Any] else {
            return nil
        }
        let images = (d["image"] as? [String] ?? []).map { PiliFormat.httpsURL($0) }.filter { !$0.isEmpty }
        guard !images.isEmpty else { return nil }
        let pv = PiliFormat.httpsURL((d["pvdata"] as? String) ?? "")
        let indices = d["index"] as? [Int] ?? []
        return PiliVideoshotData(
            pvDataURL: pv,
            imgXLen: d["img_x_len"] as? Int ?? 10,
            imgYLen: d["img_y_len"] as? Int ?? 10,
            imgXSize: d["img_x_size"] as? Int ?? 160,
            imgYSize: d["img_y_size"] as? Int ?? 90,
            images: images,
            indices: indices
        )
    }

    func fetchAISummary(bvid: String, cid: Int, upMid: Int) async -> PiliAISummary? {
        guard !bvid.isEmpty, cid > 0, upMid > 0 else { return nil }
        guard let raw = try? await getData(
            "https://api.bilibili.com/x/web-interface/view/conclusion/get",
            query: ["bvid": bvid, "cid": "\(cid)", "up_mid": "\(upMid)"],
            wbi: true,
            includeAuth: true
        ),
        let d = raw as? [String: Any],
        let modelResult = d["model_result"] as? [String: Any] else {
            return nil
        }
        let summary = (modelResult["summary"] as? String) ?? ""
        let rawOutlines = modelResult["outline"] as? [[String: Any]] ?? []
        let outlines = rawOutlines.map { o in
            let parts = (o["part_outline"] as? [[String: Any]] ?? []).map { p in
                PiliAISummarySection(
                    timestamp: Double(p["timestamp"] as? Int ?? 0),
                    content: (p["content"] as? String) ?? ""
                )
            }
            return PiliAISummaryOutline(
                title: (o["title"] as? String) ?? "",
                timestamp: Double(o["timestamp"] as? Int ?? 0),
                partOutline: parts
            )
        }
        if summary.isEmpty && outlines.isEmpty { return nil }
        return PiliAISummary(summary: summary, outlines: outlines)
    }

    func reportHeartbeat(aid: Int, cid: Int, playedSeconds: Int) async {
        guard credentials.isLoggedIn, !PiliPlusCredentialStore.shared.incognitoPlay, aid > 0, cid > 0 else { return }
        _ = try? await postForm(
            "https://api.bilibili.com/x/click-interface/web/heartbeat",
            form: [
                "aid": "\(aid)",
                "cid": "\(cid)",
                "played_time": "\(max(0, playedSeconds))",
            ],
            requireLogin: true
        )
    }

    func dislikeFeedVideo(aid: Int, cancel: Bool = false) async throws {
        guard aid > 0 else { return }
        let endpoint = cancel
            ? "https://app.bilibili.com/x/feed/dislike/cancel"
            : "https://app.bilibili.com/x/feed/dislike"
        _ = try await postForm(endpoint, form: ["id": "\(aid)", "goto": "av"], requireLogin: true)
    }

    func fetchVideoSeasonAndStaff(bvid: String) async -> (season: PiliUGCSeason?, staff: [PiliVideoStaff], graphVersion: Int) {
        guard !bvid.isEmpty,
              let raw = try? await getData("https://api.bilibili.com/x/web-interface/view", query: ["bvid": bvid], includeAuth: true),
              let d = raw as? [String: Any] else {
            return (nil, [], 0)
        }
        let staffRaw = d["staff"] as? [[String: Any]] ?? []
        let staff = staffRaw.compactMap { s -> PiliVideoStaff? in
            guard let mid = s["mid"] as? Int else { return nil }
            return PiliVideoStaff(
                mid: mid,
                title: (s["title"] as? String) ?? "成员",
                name: (s["name"] as? String) ?? "",
                face: PiliFormat.httpsURL((s["face"] as? String) ?? ""),
                follower: s["follower"] as? Int ?? 0
            )
        }
        let rights = d["rights"] as? [String: Any]
        let isSteinGate = (rights?["is_stein_gate"] as? Int ?? 0) == 1
        let graphVersion = isSteinGate ? (d["stein_guide_cid"] as? Int ?? 1) : 0

        var season: PiliUGCSeason?
        if let ugc = d["ugc_season"] as? [String: Any], let id = ugc["id"] as? Int {
            let sections = ugc["sections"] as? [[String: Any]] ?? []
            var eps: [PiliUGCSeasonEpisode] = []
            for sec in sections {
                let rawEps = sec["episodes"] as? [[String: Any]] ?? []
                for ep in rawEps {
                    let arc = ep["arc"] as? [String: Any] ?? [:]
                    let aid = ep["aid"] as? Int ?? arc["aid"] as? Int ?? 0
                    let cid = ep["cid"] as? Int ?? 0
                    let epBvid = (ep["bvid"] as? String) ?? (arc["bvid"] as? String) ?? ""
                    let title = (ep["title"] as? String) ?? (arc["title"] as? String) ?? ""
                    eps.append(PiliUGCSeasonEpisode(
                        aid: aid,
                        cid: cid,
                        bvid: epBvid,
                        title: title,
                        duration: arc["duration"] as? Int ?? 0,
                        coverURL: PiliFormat.httpsURL((arc["pic"] as? String) ?? "")
                    ))
                }
            }
            season = PiliUGCSeason(
                id: id,
                title: (ugc["title"] as? String) ?? "合集",
                mid: ugc["mid"] as? Int ?? 0,
                coverURL: PiliFormat.httpsURL((ugc["cover"] as? String) ?? ""),
                intro: (ugc["intro"] as? String) ?? "",
                epCount: ugc["ep_count"] as? Int ?? eps.count,
                isSubscribed: false,
                episodes: eps
            )
        }
        return (season, staff, graphVersion)
    }

    func fetchInteractiveNode(aid: Int, graphVersion: Int, edgeID: Int64 = 0) async throws -> PiliInteractiveNode {
        var query: [String: String] = ["aid": "\(aid)", "graph_version": "\(graphVersion)"]
        if edgeID > 0 { query["edge_id"] = "\(edgeID)" }
        let raw = try await getData("https://api.bilibili.com/x/stein/edgeinfo_v2", query: query, includeAuth: true)
        guard let d = raw as? [String: Any] else { throw PiliAPIError.decodeFailed }
        let edges = d["edges"] as? [String: Any]
        let questions = edges?["questions"] as? [[String: Any]] ?? []
        let rawChoices = (questions.first?["choices"] as? [[String: Any]]) ?? []
        let choices = rawChoices.compactMap { c -> PiliInteractiveChoice? in
            let id = c["id"] as? Int64 ?? (c["id"] as? Int).map(Int64.init) ?? 0
            let cid = c["cid"] as? Int ?? 0
            guard cid > 0 else { return nil }
            return PiliInteractiveChoice(
                id: id,
                cid: cid,
                option: (c["option"] as? String) ?? "选项",
                isDefault: (c["is_default"] as? Int ?? 0) == 1
            )
        }
        let storyList = d["story_list"] as? [[String: Any]] ?? []
        let currentCid = storyList.last?["cid"] as? Int ?? choices.first?.cid ?? 0
        return PiliInteractiveNode(
            nodeID: d["edge_id"] as? Int64 ?? Int64(d["edge_id"] as? Int ?? 0),
            title: (d["title"] as? String) ?? "剧情分支",
            cid: currentCid,
            choices: choices
        )
    }

    // MARK: - Danmaku Actions & Cloud Filter Rules

    func likeDanmaku(cid: Int, dmid: Int64, like: Bool = true) async throws {
        guard cid > 0, dmid > 0 else { return }
        _ = try await postForm(
            "https://api.bilibili.com/x/v2/dm/thumbup/add",
            form: ["cid": "\(cid)", "dmid": "\(dmid)", "op": like ? "1" : "2"],
            requireLogin: true
        )
    }

    func reportDanmaku(cid: Int, dmid: Int64, reason: Int = 1, content: String = "") async throws {
        guard cid > 0, dmid > 0 else { return }
        _ = try await postForm(
            "https://api.bilibili.com/x/dm/report/add",
            form: ["cid": "\(cid)", "dmid": "\(dmid)", "reason": "\(reason)", "content": content],
            requireLogin: true
        )
    }

    func fetchCloudDanmakuFilters() async throws -> [PiliDanmakuBlockRule] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let raw = try await getData("https://api.bilibili.com/x/dm/filter/user", includeAuth: true)
        guard let d = raw as? [String: Any],
              let rules = d["rule"] as? [[String: Any]] else {
            return []
        }
        return rules.compactMap { r in
            let typeVal = r["type"] as? Int ?? 0
            let filter = (r["filter"] as? String) ?? ""
            guard !filter.isEmpty else { return nil }
            let idVal = (r["id"] as? Int).map(String.init) ?? filter
            let kind = PiliDanmakuBlockRule.Kind(rawValue: typeVal) ?? .keyword
            return PiliDanmakuBlockRule(
                id: idVal,
                kind: kind,
                filter: filter,
                comment: (r["comment"] as? String) ?? ""
            )
        }
    }

    func addCloudDanmakuFilter(kind: PiliDanmakuBlockRule.Kind, filter: String) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/dm/filter/user/add",
            form: ["type": "\(kind.rawValue)", "filter": filter],
            requireLogin: true
        )
    }

    func deleteCloudDanmakuFilter(ids: [String]) async throws {
        guard !ids.isEmpty else { return }
        _ = try await postForm(
            "https://api.bilibili.com/x/dm/filter/user/del",
            form: ["ids": ids.joined(separator: ",")],
            requireLogin: true
        )
    }

    // MARK: - SponsorBlock (BilibiliSponsorBlock)

    func fetchSponsorSegments(
        bvid: String,
        cid: Int,
        server: String,
        categories: [PiliSponsorCategory]
    ) async -> [PiliSponsorSegment] {
        guard !bvid.isEmpty, !categories.isEmpty else { return [] }
        let base = server.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        guard !base.isEmpty else { return [] }
        let catJSON = "[" + categories.map { "\"\($0.rawValue)\"" }.joined(separator: ",") + "]"
        var comps = URLComponents(string: "\(base)/api/skipSegments")
        var items = [
            URLQueryItem(name: "videoID", value: bvid),
            URLQueryItem(name: "categories", value: catJSON),
        ]
        if cid > 0 {
            items.append(URLQueryItem(name: "cid", value: "\(cid)"))
        }
        comps?.queryItems = items
        guard let url = comps?.url else { return [] }
        var req = URLRequest(url: url)
        req.timeoutInterval = 8
        req.setValue("PiliPlus-iOS/1.0", forHTTPHeaderField: "User-Agent")
        guard let (data, resp) = try? await session.data(for: req),
              let http = resp as? HTTPURLResponse,
              http.statusCode == 200,
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return []
        }
        return arr.compactMap { row -> PiliSponsorSegment? in
            guard let catRaw = row["category"] as? String,
                  let category = PiliSponsorCategory(rawValue: catRaw),
                  let seg = row["segment"] as? [Double], seg.count >= 2 else {
                return nil
            }
            return PiliSponsorSegment(
                uuid: (row["UUID"] as? String) ?? UUID().uuidString,
                category: category,
                startTime: seg[0],
                endTime: seg[1],
                actionType: (row["actionType"] as? String) ?? "skip",
                description: (row["description"] as? String) ?? ""
            )
        }
    }

    func voteSponsorSegment(uuid: String, server: String, type: Int) async throws {
        let base = server.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        guard var comps = URLComponents(string: "\(base)/api/voteOnSponsorTime") else { throw PiliAPIError.invalidURL }
        comps.queryItems = [
            URLQueryItem(name: "UUID", value: uuid),
            URLQueryItem(name: "type", value: "\(type)"),
        ]
        guard let url = comps.url else { throw PiliAPIError.invalidURL }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        let (_, _) = try await session.data(for: req)
    }

    // MARK: - Live Discovery, Danmaku Token, Emotes, SuperChat, Medals, Shield

    func fetchLiveAreas() async throws -> [PiliLiveArea] {
        let raw = try await getData(
            "https://api.live.bilibili.com/xlive/app-interface/v2/index/getAreaList",
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { group in
            let parentID = group["id"] as? Int ?? 0
            let name = (group["name"] as? String) ?? ""
            let subRaw = group["list"] as? [[String: Any]] ?? []
            let subs = subRaw.compactMap { sub -> PiliLiveSubArea? in
                guard let aid = Int((sub["id"] as? String) ?? "") ?? (sub["id"] as? Int) else { return nil }
                return PiliLiveSubArea(
                    areaID: aid,
                    parentID: parentID,
                    name: (sub["name"] as? String) ?? "",
                    parentName: name,
                    pic: PiliFormat.httpsURL((sub["pic"] as? String) ?? "")
                )
            }
            return PiliLiveArea(parentID: parentID, name: name, list: subs)
        }
    }

    func fetchLiveAreaRooms(parentAreaID: Int, areaID: Int, page: Int = 1) async throws -> [PiliLiveRoomItem] {
        let raw = try await getData(
            "https://api.live.bilibili.com/xlive/web-interface/v1/second/getList",
            query: [
                "platform": "web",
                "parent_area_id": "\(parentAreaID)",
                "area_id": "\(areaID)",
                "sort_type": "online",
                "page": "\(page)",
            ],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { Self.parseLiveRoom($0) }
    }

    func fetchLiveFollow(page: Int = 1) async throws -> [PiliLiveRoomItem] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let raw = try await getData(
            "https://api.live.bilibili.com/xlive/web-ucenter/user/following",
            query: ["page": "\(page)", "page_size": "20", "ignoreRecord": "1", "hit_ab": "true"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { item -> PiliLiveRoomItem? in
            let status = item["live_status"] as? Int ?? 1
            guard status == 1 else { return nil }
            let roomid = item["roomid"] as? Int ?? 0
            guard roomid > 0 else { return nil }
            return PiliLiveRoomItem(
                roomid: roomid,
                uid: item["uid"] as? Int ?? 0,
                title: (item["title"] as? String) ?? "",
                uname: (item["uname"] as? String) ?? "",
                face: PiliFormat.httpsURL((item["face"] as? String) ?? ""),
                coverURL: PiliFormat.httpsURL((item["room_cover"] as? String) ?? (item["cover"] as? String) ?? ""),
                areaName: (item["area_name"] as? String) ?? "",
                parentAreaName: (item["parent_area_name"] as? String) ?? "",
                online: item["online"] as? Int ?? 0
            )
        }
    }

    static func parseLiveRoom(_ item: [String: Any]) -> PiliLiveRoomItem? {
        let roomid = item["roomid"] as? Int ?? 0
        guard roomid > 0 else { return nil }
        return PiliLiveRoomItem(
            roomid: roomid,
            uid: item["uid"] as? Int ?? 0,
            title: PiliFormat.stripHTMLTags((item["title"] as? String) ?? ""),
            uname: (item["uname"] as? String) ?? "",
            face: PiliFormat.httpsURL((item["face"] as? String) ?? ""),
            coverURL: PiliFormat.httpsURL((item["cover"] as? String) ?? (item["user_cover"] as? String) ?? ""),
            areaName: (item["area_name"] as? String) ?? "",
            parentAreaName: (item["parent_area_name"] as? String) ?? "",
            online: item["online"] as? Int ?? (item["watched_show"] as? [String: Any])?["num"] as? Int ?? 0
        )
    }

    func fetchLiveDanmuToken(roomID: Int) async throws -> (token: String, host: String, wssPort: Int) {
        let raw = try await getData(
            "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo",
            query: ["id": "\(roomID)", "type": "0"],
            wbi: true,
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let token = d["token"] as? String else {
            throw PiliAPIError.decodeFailed
        }
        let hosts = d["host_list"] as? [[String: Any]] ?? []
        let first = hosts.first
        let host = (first?["host"] as? String) ?? "broadcastlv.chat.bilibili.com"
        let wssPort = first?["wss_port"] as? Int ?? 443
        return (token, host, wssPort)
    }

    func fetchLiveDanmakuHistory(roomID: Int) async -> [PiliLiveDanmakuEvent] {
        guard let raw = try? await getData(
            "https://api.live.bilibili.com/xlive/web-room/v1/dM/gethistory",
            query: ["roomid": "\(roomID)"],
            includeAuth: true
        ),
        let d = raw as? [String: Any],
        let room = d["room"] as? [[String: Any]] else {
            return []
        }
        return room.enumerated().compactMap { idx, item in
            let text = (item["text"] as? String) ?? ""
            guard !text.isEmpty else { return nil }
            let medal = item["medal"] as? [Any]
            let medalLevel = (medal?.first as? Int) ?? 0
            let medalName = (medal?.count ?? 0) > 1 ? ((medal?[1] as? String) ?? "") : ""
            return PiliLiveDanmakuEvent(
                id: "hist_\(idx)_\(text.hashValue)",
                kind: .danmaku,
                uid: item["uid"] as? Int ?? 0,
                senderName: (item["nickname"] as? String) ?? "",
                text: text,
                colorHex: 0xFFFFFF,
                medalName: medalName,
                medalLevel: medalLevel,
                price: 0,
                timestamp: Date()
            )
        }
    }

    func sendLiveDanmaku(roomID: Int, message: String, emoticonUnique: String? = nil) async throws {
        var form: [String: String] = [
            "bubble": "0",
            "msg": message,
            "color": "16777215",
            "mode": "1",
            "fontsize": "25",
            "rnd": "\(Int(Date().timeIntervalSince1970))",
            "roomid": "\(roomID)",
        ]
        if let emoticonUnique, !emoticonUnique.isEmpty {
            form["dm_type"] = "1"
            form["msg"] = emoticonUnique
        }
        _ = try await postForm("https://api.live.bilibili.com/msg/send", form: form, requireLogin: true)
    }

    func fetchLiveSuperChats(roomID: Int) async -> [PiliLiveSuperChat] {
        guard let raw = try? await getData(
            "https://api.live.bilibili.com/av/v1/SuperChat/getMessageList",
            query: ["room_id": "\(roomID)"],
            includeAuth: true
        ),
        let d = raw as? [String: Any],
        let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { sc in
            let user = sc["user_info"] as? [String: Any]
            return PiliLiveSuperChat(
                id: sc["id"] as? Int64 ?? Int64(sc["id"] as? Int ?? 0),
                uid: sc["uid"] as? Int ?? 0,
                uname: (user?["uname"] as? String) ?? "用户",
                face: PiliFormat.httpsURL((user?["face"] as? String) ?? ""),
                message: (sc["message"] as? String) ?? "",
                price: sc["price"] as? Int ?? 0,
                backgroundColor: (sc["background_color"] as? String) ?? "#2A60B2",
                startTime: sc["start_time"] as? TimeInterval ?? 0,
                endTime: sc["end_time"] as? TimeInterval ?? 0
            )
        }
    }

    func fetchLiveContributionRank(roomID: Int, ruid: Int) async -> [PiliLiveContributionUser] {
        guard let raw = try? await getData(
            "https://api.live.bilibili.com/xlive/general-interface/v1/rank/queryContributionRank",
            query: ["ruid": "\(ruid)", "room_id": "\(roomID)", "page": "1", "page_size": "30", "type": "online_rank", "switch": "contribution_rank"],
            includeAuth: true
        ),
        let d = raw as? [String: Any],
        let list = d["item"] as? [[String: Any]] else {
            return []
        }
        return list.enumerated().compactMap { idx, item in
            let uid = item["uid"] as? Int ?? 0
            guard uid > 0 else { return nil }
            return PiliLiveContributionUser(
                uid: uid,
                rank: item["rank"] as? Int ?? (idx + 1),
                name: (item["name"] as? String) ?? "",
                face: PiliFormat.httpsURL((item["face"] as? String) ?? ""),
                score: item["score"] as? Int ?? 0,
                guardLevel: item["guard_level"] as? Int ?? 0
            )
        }
    }

    func reportLiveLike(roomID: Int, anchorID: Int, count: Int = 3) async {
        guard credentials.isLoggedIn, roomID > 0, anchorID > 0 else { return }
        _ = try? await postForm(
            "https://api.live.bilibili.com/xlive/app-ucenter/v1/like_info_v3/like/likeReportV3",
            form: [
                "click_time": "\(count)",
                "room_id": "\(roomID)",
                "uid": credentials.dedeUserID,
                "anchor_id": "\(anchorID)",
            ],
            requireLogin: true
        )
    }

    func addLiveShieldKeyword(roomID: Int, keyword: String) async throws {
        _ = try await postForm(
            "https://api.live.bilibili.com/xlive/web-room/v1/dm/addShieldKeyword",
            form: ["room_id": "\(roomID)", "keyword": keyword],
            requireLogin: true
        )
    }

    func delLiveShieldKeyword(roomID: Int, keyword: String) async throws {
        _ = try await postForm(
            "https://api.live.bilibili.com/xlive/web-room/v1/dm/delShieldKeyword",
            form: ["room_id": "\(roomID)", "keyword": keyword],
            requireLogin: true
        )
    }

    func shieldLiveUser(roomID: Int, uid: Int, type: Int = 1) async throws {
        _ = try await postForm(
            "https://api.live.bilibili.com/liveact/shield_user",
            form: ["roomid": "\(roomID)", "uid": "\(uid)", "type": "\(type)"],
            requireLogin: true
        )
    }

    func fetchFansMedals(page: Int = 1) async throws -> [PiliFansMedalItem] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let raw = try await getData(
            "https://api.live.bilibili.com/xlive/app-ucenter/v1/fansMedal/panel",
            query: ["page": "\(page)", "page_size": "50"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any] else { return [] }
        let list = (d["list"] as? [[String: Any]] ?? []) + (d["special_list"] as? [[String: Any]] ?? [])
        return list.compactMap { row in
            let medal = row["medal"] as? [String: Any] ?? [:]
            let anchor = row["anchor_info"] as? [String: Any] ?? [:]
            guard let medalID = medal["medal_id"] as? Int else { return nil }
            return PiliFansMedalItem(
                medalID: medalID,
                medalName: (medal["medal_name"] as? String) ?? "",
                level: medal["level"] as? Int ?? 0,
                targetID: medal["target_id"] as? Int ?? 0,
                targetName: (anchor["nick_name"] as? String) ?? "",
                targetFace: PiliFormat.httpsURL((anchor["avatar"] as? String) ?? ""),
                isLighted: (medal["is_lighted"] as? Int ?? 0) == 1,
                isWearing: (medal["wearing_status"] as? Int ?? 0) == 1
            )
        }
    }

    func wearFansMedal(medalID: Int, wear: Bool) async throws {
        let url = wear
            ? "https://api.live.bilibili.com/xlive/app-ucenter/v1/fansMedal/wear"
            : "https://api.live.bilibili.com/xlive/app-ucenter/v1/fansMedal/take_off"
        _ = try await postForm(url, form: wear ? ["medal_id": "\(medalID)"] : [:], requireLogin: true)
    }

    func deleteFansMedal(medalID: Int) async throws {
        _ = try await postForm(
            "https://api.live.bilibili.com/xlive/app-ucenter/v1/fansMedal/web_room/del_medal",
            form: ["medal_id": "\(medalID)"],
            requireLogin: true
        )
    }

    // MARK: - PGC / Bangumi / Index / Reviews / Cheese

    func fetchPGCSeasonDetail(seasonID: Int = 0, epID: Int = 0) async throws -> PiliPGCSeasonDetail {
        var query: [String: String] = [:]
        if seasonID > 0 { query["season_id"] = "\(seasonID)" }
        if epID > 0 { query["ep_id"] = "\(epID)" }
        let raw = try await getData("https://api.bilibili.com/pgc/view/web/season", query: query, includeAuth: true)
        guard let d = raw as? [String: Any] else { throw PiliAPIError.decodeFailed }
        let rating = d["rating"] as? [String: Any]
        let stat = d["stat"] as? [String: Any]
        let userStatus = d["user_status"] as? [String: Any]
        let newEp = d["new_ep"] as? [String: Any]
        let episodes = (d["episodes"] as? [[String: Any]] ?? []).compactMap(Self.parsePGCEpisode)
        let seasons = (d["seasons"] as? [[String: Any]] ?? []).compactMap { s -> PiliPGCSeasonBrief? in
            guard let sid = s["season_id"] as? Int else { return nil }
            return PiliPGCSeasonBrief(seasonID: sid, title: (s["season_title"] as? String) ?? "第\(sid)季")
        }
        let sections = (d["section"] as? [[String: Any]] ?? []).map { sec in
            let title = (sec["title"] as? String) ?? "相关内容"
            let eps = (sec["episodes"] as? [[String: Any]] ?? []).compactMap(Self.parsePGCEpisode)
            return (title: title, episodes: eps)
        }
        let scoreVal = (rating?["score"] as? Double).map { String(format: "%.1f分", $0) } ?? ""
        return PiliPGCSeasonDetail(
            seasonID: d["season_id"] as? Int ?? seasonID,
            mediaID: d["media_id"] as? Int ?? 0,
            title: (d["title"] as? String) ?? "",
            subtitle: (d["subtitle"] as? String) ?? "",
            coverURL: PiliFormat.httpsURL((d["cover"] as? String) ?? ""),
            evaluate: (d["evaluate"] as? String) ?? "",
            score: scoreVal,
            scoreCount: rating?["count"] as? Int ?? 0,
            viewsDesc: PiliFormat.count(stat?["views"] as? Int ?? 0) + "播放",
            newEpDesc: (newEp?["desc"] as? String) ?? "",
            styles: (d["styles"] as? [String]) ?? [],
            isFollowed: (userStatus?["follow"] as? Int ?? 0) == 1,
            followStatus: userStatus?["follow_status"] as? Int ?? 2,
            episodes: episodes,
            seasons: seasons,
            sections: sections
        )
    }

    private static func parsePGCEpisode(_ ep: [String: Any]) -> PiliPGCEpisode? {
        let epID = ep["id"] as? Int ?? ep["ep_id"] as? Int ?? 0
        guard epID > 0 else { return nil }
        return PiliPGCEpisode(
            epID: epID,
            aid: ep["aid"] as? Int ?? 0,
            cid: ep["cid"] as? Int ?? 0,
            bvid: (ep["bvid"] as? String) ?? "",
            title: (ep["title"] as? String) ?? "正片",
            longTitle: (ep["long_title"] as? String) ?? "",
            coverURL: PiliFormat.httpsURL((ep["cover"] as? String) ?? ""),
            badge: (ep["badge"] as? String) ?? "",
            duration: (ep["duration"] as? Int ?? 0) / 1000
        )
    }

    func followPGCSeason(seasonID: Int, follow: Bool) async throws {
        let url = follow
            ? "https://api.bilibili.com/pgc/web/follow/add"
            : "https://api.bilibili.com/pgc/web/follow/del"
        _ = try await postForm(url, form: ["season_id": "\(seasonID)"], requireLogin: true)
    }

    func updatePGCWatchStatus(seasonID: Int, status: Int) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/pgc/web/follow/status/update",
            form: ["season_id": "\(seasonID)", "status": "\(status)"],
            requireLogin: true
        )
    }

    func triplePGCEpisode(epID: Int) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/pgc/season/episode/like/triple",
            form: ["ep_id": "\(epID)"],
            requireLogin: true
        )
    }

    func fetchPGCIndexConditions(seasonType: Int = 1) async throws -> [PiliPGCFilterGroup] {
        let raw = try await getData(
            "https://api.bilibili.com/pgc/season/index/condition",
            query: ["season_type": "\(seasonType)", "type": "0"],
            includeAuth: false
        )
        guard let d = raw as? [String: Any],
              let filter = d["filter"] as? [[String: Any]] else {
            return []
        }
        return filter.compactMap { grp in
            let field = (grp["field"] as? String) ?? ""
            let name = (grp["name"] as? String) ?? field
            let values = grp["values"] as? [[String: Any]] ?? []
            let opts = values.map { v in
                PiliPGCFilterOption(
                    name: (v["name"] as? String) ?? "全部",
                    value: (v["keyword"] as? String) ?? "-1"
                )
            }
            guard !field.isEmpty, !opts.isEmpty else { return nil }
            return PiliPGCFilterGroup(field: field, title: name, options: opts)
        }
    }

    func fetchPGCIndexResults(seasonType: Int = 1, filters: [String: String], page: Int = 1) async throws -> [PiliBangumiItem] {
        var query: [String: String] = [
            "season_type": "\(seasonType)",
            "type": "1",
            "page": "\(page)",
            "pagesize": "20",
        ]
        for (k, v) in filters {
            query[k] = v
        }
        let raw = try await getData("https://api.bilibili.com/pgc/season/index/result", query: query, includeAuth: true)
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { item in
            let seasonID = item["season_id"] as? Int ?? 0
            guard seasonID > 0 else { return nil }
            let firstEp = item["first_ep"] as? [String: Any]
            return PiliBangumiItem(
                seasonId: seasonID,
                title: (item["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((item["cover"] as? String) ?? ""),
                badge: (item["badge"] as? String) ?? "",
                newEpDesc: (item["index_show"] as? String) ?? "",
                score: (item["score"] as? String) ?? "",
                viewCount: 0,
                firstAid: 0,
                firstBvid: "",
                firstCid: firstEp?["ep_id"] as? Int ?? 0
            )
        }
    }

    func fetchPGCReviews(mediaID: Int, isLong: Bool = false) async throws -> [PiliPGCReviewItem] {
        let path = isLong
            ? "https://api.bilibili.com/pgc/review/long/list"
            : "https://api.bilibili.com/pgc/review/short/list"
        let raw = try await getData(path, query: ["media_id": "\(mediaID)", "ps": "20", "sort": "0"], includeAuth: true)
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { row in
            guard let rid = row["review_id"] as? Int else { return nil }
            let author = row["author"] as? [String: Any]
            let stat = row["stat"] as? [String: Any]
            return PiliPGCReviewItem(
                reviewID: rid,
                authorName: (author?["uname"] as? String) ?? "用户",
                authorAvatar: PiliFormat.httpsURL((author?["avatar"] as? String) ?? ""),
                score: row["score"] as? Int ?? 0,
                content: PiliFormat.stripHTMLTags((row["content"] as? String) ?? ""),
                ctime: row["ctime"] as? TimeInterval ?? 0,
                likes: stat?["likes"] as? Int ?? 0,
                liked: (stat?["liked"] as? Int ?? 0) == 1,
                isLong: isLong
            )
        }
    }

    func postPGCShortReview(mediaID: Int, score: Int, content: String) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/pgc/review/short/post",
            form: ["media_id": "\(mediaID)", "score": "\(max(2, min(10, score)))", "content": content],
            requireLogin: true
        )
    }

    func likePGCReview(mediaID: Int, reviewID: Int, isLong: Bool) async throws {
        let path = isLong
            ? "https://api.bilibili.com/pgc/review/long/like"
            : "https://api.bilibili.com/pgc/review/short/like"
        _ = try await postForm(path, form: ["media_id": "\(mediaID)", "review_id": "\(reviewID)"], requireLogin: true)
    }

    func fetchCheeseDetail(seasonID: Int = 0, epID: Int = 0) async throws -> PiliCheeseSeasonDetail {
        var query: [String: String] = [:]
        if seasonID > 0 { query["season_id"] = "\(seasonID)" }
        if epID > 0 { query["ep_id"] = "\(epID)" }
        let raw = try await getData("https://api.bilibili.com/pugv/view/web/season", query: query, includeAuth: true)
        guard let d = raw as? [String: Any] else { throw PiliAPIError.decodeFailed }
        let upInfo = d["up_info"] as? [String: Any]
        let episodes = (d["episodes"] as? [[String: Any]] ?? []).compactMap { ep -> PiliPGCEpisode? in
            let id = ep["id"] as? Int ?? 0
            guard id > 0 else { return nil }
            return PiliPGCEpisode(
                epID: id,
                aid: ep["aid"] as? Int ?? 0,
                cid: ep["cid"] as? Int ?? 0,
                bvid: "",
                title: (ep["title"] as? String) ?? "",
                longTitle: (ep["subtitle"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((ep["cover"] as? String) ?? ""),
                badge: (ep["status"] as? Int ?? 0) == 1 ? "试看" : "",
                duration: ep["duration"] as? Int ?? 0
            )
        }
        return PiliCheeseSeasonDetail(
            seasonID: d["season_id"] as? Int ?? seasonID,
            title: (d["title"] as? String) ?? "课堂课程",
            subtitle: (d["subtitle"] as? String) ?? "",
            coverURL: PiliFormat.httpsURL((d["cover"] as? String) ?? ""),
            upName: (upInfo?["uname"] as? String) ?? "",
            upMid: upInfo?["mid"] as? Int ?? 0,
            priceDesc: ((d["payment"] as? [String: Any])?["price_format"] as? String) ?? "",
            episodes: episodes
        )
    }

    // MARK: - Popular Series / Precious / Advanced Search

    func fetchPopularPrecious() async throws -> [PiliVideoItem] {
        let raw = try await getData("https://api.bilibili.com/x/web-interface/popular/precious", includeAuth: true)
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap(Self.parseArchiveVideo)
    }

    func fetchPopularSeriesList() async throws -> [PiliPopularSeriesItem] {
        let raw = try await getData("https://api.bilibili.com/x/web-interface/popular/series/list", includeAuth: false)
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { row in
            guard let num = row["number"] as? Int else { return nil }
            return PiliPopularSeriesItem(
                number: num,
                name: (row["name"] as? String) ?? "第\(num)期",
                subject: (row["subject"] as? String) ?? ""
            )
        }
    }

    func fetchPopularSeriesOne(number: Int) async throws -> [PiliVideoItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/web-interface/popular/series/one",
            query: ["number": "\(number)"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap(Self.parseArchiveVideo)
    }

    func fetchSearchTrending() async throws -> [PiliSearchHotItem] {
        let root = try await rawGetJSON(
            "https://api.bilibili.com/x/web-interface/wbi/search/square",
            query: ["limit": "30"],
            includeAuth: false
        )
        let d = root["data"] as? [String: Any]
        let list = ((d?["trending"] as? [String: Any])?["list"] as? [[String: Any]]) ?? []
        return list.compactMap { row in
            let kw = (row["keyword"] as? String) ?? ""
            guard !kw.isEmpty else { return nil }
            return PiliSearchHotItem(
                keyword: kw,
                showName: (row["show_name"] as? String) ?? kw,
                iconURL: (row["icon"] as? String).map { PiliFormat.httpsURL($0) }
            )
        }
    }

    func searchVideosFiltered(
        keyword: String,
        order: PiliSearchOrder,
        duration: PiliSearchDuration,
        tids: Int,
        page: Int
    ) async throws -> [PiliVideoItem] {
        var query: [String: String] = [
            "search_type": "video",
            "keyword": keyword,
            "order": order.rawValue,
            "duration": "\(duration.rawValue)",
            "page": "\(page)",
            "page_size": "20",
        ]
        if tids > 0 { query["tids"] = "\(tids)" }
        let raw = try await getData("https://api.bilibili.com/x/web-interface/wbi/search/type", query: query, wbi: true, includeAuth: true)
        guard let d = raw as? [String: Any],
              let result = d["result"] as? [[String: Any]] else {
            return []
        }
        return result.compactMap { item in
            let bvid = (item["bvid"] as? String) ?? ""
            let aid = item["aid"] as? Int ?? 0
            guard !bvid.isEmpty || aid > 0 else { return nil }
            return PiliVideoItem(
                aid: aid,
                bvid: bvid,
                title: PiliFormat.stripHTMLTags((item["title"] as? String) ?? ""),
                desc: (item["description"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((item["pic"] as? String) ?? ""),
                authorName: (item["author"] as? String) ?? "",
                authorMid: item["mid"] as? Int ?? 0,
                authorFace: PiliFormat.httpsURL((item["upic"] as? String) ?? ""),
                durationSeconds: Self.parseDurationString((item["duration"] as? String) ?? ""),
                viewCount: item["play"] as? Int ?? 0,
                danmakuCount: item["danmaku"] as? Int ?? 0,
                likeCount: item["like"] as? Int ?? 0,
                favCount: item["favorites"] as? Int ?? 0,
                pubDate: item["pubdate"] as? TimeInterval ?? 0,
                tname: (item["typename"] as? String) ?? ""
            )
        }
    }

    func searchArticles(keyword: String, page: Int = 1) async throws -> [PiliArticleListItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/web-interface/wbi/search/type",
            query: ["search_type": "article", "keyword": keyword, "page": "\(page)", "page_size": "20"],
            wbi: true,
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["result"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { row in
            guard let cvID = row["id"] as? Int else { return nil }
            let images = row["image_urls"] as? [String] ?? []
            return PiliArticleListItem(
                cvID: cvID,
                title: PiliFormat.stripHTMLTags((row["title"] as? String) ?? ""),
                summary: PiliFormat.stripHTMLTags((row["desc"] as? String) ?? ""),
                coverURL: PiliFormat.httpsURL(images.first ?? ""),
                authorName: (row["author"] as? String) ?? "",
                viewCount: row["view"] as? Int ?? 0,
                likeCount: row["like"] as? Int ?? 0
            )
        }
    }

    // MARK: - Articles / Opus / Audio

    func fetchArticleDetail(cvID: Int) async throws -> PiliArticleDetail {
        let raw = try await getData("https://api.bilibili.com/x/article/viewinfo", query: ["id": "\(cvID)"], includeAuth: true)
        let d = raw as? [String: Any] ?? [:]
        let author = d["author"] as? [String: Any]
        let stats = d["stats"] as? [String: Any]
        let originImages = (d["origin_image_urls"] as? [String] ?? []).map { PiliFormat.httpsURL($0) }

        var paragraphs: [String] = []
        if let webURL = URL(string: "https://www.bilibili.com/read/cv\(cvID)/") {
            var req = URLRequest(url: webURL)
            req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
            req.setValue(Self.referer, forHTTPHeaderField: "Referer")
            if let (htmlData, _) = try? await session.data(for: req),
               let html = String(data: htmlData, encoding: .utf8) {
                let extracted = Self.extractArticleParagraphs(from: html)
                if !extracted.isEmpty { paragraphs = extracted }
            }
        }
        if paragraphs.isEmpty {
            let summary = (d["summary"] as? String) ?? ""
            if !summary.isEmpty { paragraphs = [summary] }
        }
        return PiliArticleDetail(
            cvID: cvID,
            title: (d["title"] as? String) ?? "专栏 cv\(cvID)",
            summary: (d["summary"] as? String) ?? "",
            bannerURL: PiliFormat.httpsURL((d["banner_url"] as? String) ?? originImages.first ?? ""),
            authorName: (author?["name"] as? String) ?? "",
            authorMid: author?["mid"] as? Int ?? 0,
            authorFace: PiliFormat.httpsURL((author?["face"] as? String) ?? ""),
            publishTime: d["publish_time"] as? TimeInterval ?? 0,
            viewCount: stats?["view"] as? Int ?? 0,
            likeCount: stats?["like"] as? Int ?? 0,
            replyCount: stats?["reply"] as? Int ?? 0,
            paragraphs: paragraphs,
            imageURLs: originImages
        )
    }

    private static func extractArticleParagraphs(from html: String) -> [String] {
        guard let regex = try? NSRegularExpression(pattern: "<p[^>]*>(.*?)</p>", options: [.caseInsensitive, .dotMatchesLineSeparators]) else {
            return []
        }
        let ns = html as NSString
        let matches = regex.matches(in: html, range: NSRange(location: 0, length: ns.length))
        return matches.prefix(80).compactMap { m in
            let inner = ns.substring(with: m.range(at: 1))
            let cleaned = PiliFormat.stripHTMLTags(inner).trimmingCharacters(in: .whitespacesAndNewlines)
            return cleaned.isEmpty ? nil : cleaned
        }
    }

    func fetchOpusDetail(opusID: String) async throws -> PiliOpusDetail {
        let raw = try await getData(
            "https://api.bilibili.com/x/polymer/web-dynamic/v1/opus/detail",
            query: ["id": opusID, "features": "itemOpusStyle,onlyfansVote"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let item = d["item"] as? [String: Any] else {
            throw PiliAPIError.decodeFailed
        }
        let modules = item["modules"] as? [[String: Any]] ?? []
        var title = ""
        var authorName = ""
        var authorMid = 0
        var authorFace = ""
        var pubTime = ""
        var paragraphs: [String] = []
        var images: [String] = []
        var hasLivePhoto = false
        var likeCount = 0
        var commentCount = 0

        for m in modules {
            if let auth = m["module_author"] as? [String: Any] {
                authorName = (auth["name"] as? String) ?? ""
                authorMid = auth["mid"] as? Int ?? 0
                authorFace = PiliFormat.httpsURL((auth["face"] as? String) ?? "")
                pubTime = (auth["pub_time"] as? String) ?? ""
            }
            if let t = (m["module_title"] as? [String: Any])?["text"] as? String {
                title = t
            }
            if let content = m["module_content"] as? [String: Any],
               let paras = content["paragraphs"] as? [[String: Any]] {
                for p in paras {
                    if let nodes = (p["text"] as? [String: Any])?["nodes"] as? [[String: Any]] {
                        let line = nodes.compactMap { ($0["word"] as? [String: Any])?["words"] as? String }.joined()
                        if !line.isEmpty { paragraphs.append(line) }
                    }
                    if let pics = (p["pic"] as? [String: Any])?["pics"] as? [[String: Any]] {
                        for pic in pics {
                            let url = PiliFormat.httpsURL((pic["url"] as? String) ?? "")
                            if !url.isEmpty { images.append(url) }
                            if !((pic["live_url"] as? String) ?? "").isEmpty { hasLivePhoto = true }
                        }
                    }
                }
            }
            if let stat = m["module_stat"] as? [String: Any] {
                likeCount = (stat["like"] as? [String: Any])?["count"] as? Int ?? 0
                commentCount = (stat["comment"] as? [String: Any])?["count"] as? Int ?? 0
            }
        }
        return PiliOpusDetail(
            opusID: opusID,
            title: title,
            authorName: authorName,
            authorMid: authorMid,
            authorFace: authorFace,
            pubTime: pubTime,
            textParagraphs: paragraphs,
            imageURLs: images,
            hasLivePhoto: hasLivePhoto,
            likeCount: likeCount,
            commentCount: commentCount
        )
    }

    func fetchAudioTrack(sid: Int) async throws -> PiliAudioTrack {
        let infoRaw = try await getData(
            "https://www.bilibili.com/audio/music-service-c/web/song/info",
            query: ["sid": "\(sid)"],
            includeAuth: true
        )
        guard let d = infoRaw as? [String: Any] else { throw PiliAPIError.decodeFailed }
        let urlRaw = try? await getData(
            "https://www.bilibili.com/audio/music-service-c/web/url",
            query: ["sid": "\(sid)", "privilege": "2", "quality": "2"],
            includeAuth: true
        )
        let cdns = ((urlRaw as? [String: Any])?["cdns"] as? [String]) ?? []
        let streamURL = PiliFormat.httpsURL(cdns.first ?? "")
        return PiliAudioTrack(
            sid: sid,
            title: (d["title"] as? String) ?? "音频 au\(sid)",
            author: (d["author"] as? String) ?? "",
            coverURL: PiliFormat.httpsURL((d["cover"] as? String) ?? ""),
            streamURL: streamURL,
            duration: d["duration"] as? Int ?? 0,
            intro: (d["intro"] as? String) ?? ""
        )
    }

    // MARK: - Dynamics Create / Edit / Delete / Pin / Thumb / Mention / Topics / Search

    func uploadDynamicImage(data: Data) async throws -> (imageURL: String, width: Int, height: Int, sizeKB: Int) {
        let root = try await multipartUpload(
            "https://api.bilibili.com/x/dynamic/feed/draw/upload_bfs",
            fileField: "file_up",
            filename: "upload_\(Int(Date().timeIntervalSince1970)).jpg",
            mimeType: "image/jpeg",
            fileData: data,
            fields: [
                "biz": "new_dyn",
                "category": "daily",
                "csrf": credentials.biliJct,
            ]
        )
        guard let d = root["data"] as? [String: Any],
              let url = d["image_url"] as? String else {
            throw PiliAPIError.decodeFailed
        }
        return (
            PiliFormat.httpsURL(url),
            d["image_width"] as? Int ?? 0,
            d["image_height"] as? Int ?? 0,
            max(1, data.count / 1024)
        )
    }

    func publishDynamic(
        content: String,
        uploadedImages: [(imageURL: String, width: Int, height: Int, sizeKB: Int)] = [],
        topicID: Int? = nil,
        repostDynID: String? = nil
    ) async throws {
        var reqBody: [String: Any] = [
            "dyn_req": [
                "content": [
                    "contents": [
                        [
                            "raw_text": content,
                            "type": 1,
                            "biz_id": "",
                        ]
                    ]
                ],
                "scene": repostDynID != nil ? 4 : (uploadedImages.isEmpty ? 1 : 2),
                "upload_id": "\(credentials.dedeUserID)_\(Int(Date().timeIntervalSince1970))_\(Int.random(in: 100...999))",
                "meta": ["app_meta": ["from": "create.dynamic.web", "mobi_app": "web"]],
            ] as [String: Any]
        ]
        var dynReq = reqBody["dyn_req"] as! [String: Any]
        if let topicID, topicID > 0 {
            dynReq["topic"] = ["id": topicID]
        }
        if !uploadedImages.isEmpty {
            dynReq["pics"] = uploadedImages.map {
                [
                    "img_src": $0.imageURL,
                    "img_width": $0.width,
                    "img_height": $0.height,
                    "img_size": $0.sizeKB,
                ] as [String: Any]
            }
        }
        if let repostDynID, !repostDynID.isEmpty {
            reqBody["web_repost_src"] = ["dyn_id_str": repostDynID]
        }
        reqBody["dyn_req"] = dynReq
        _ = try await postJSON("https://api.bilibili.com/x/dynamic/feed/create/dyn", body: reqBody, requireLogin: true)
    }

    func editDynamic(dynID: String, content: String) async throws {
        _ = try await postJSON(
            "https://api.bilibili.com/x/dynamic/feed/edit/dyn",
            body: [
                "dyn_id_str": dynID,
                "content": [
                    "contents": [["raw_text": content, "type": 1, "biz_id": ""]]
                ],
            ],
            requireLogin: true
        )
    }

    func deleteDynamic(dynID: String) async throws {
        _ = try await postJSON(
            "https://api.bilibili.com/x/dynamic/feed/operate/remove",
            body: ["dyn_id_str": dynID],
            requireLogin: true
        )
    }

    func thumbDynamic(dynID: String, like: Bool) async throws {
        _ = try await postJSON(
            "https://api.bilibili.com/x/dynamic/feed/dyn/thumb",
            body: ["dyn_id_str": dynID, "up": like ? 1 : 2],
            requireLogin: true
        )
    }

    func togglePinDynamic(dynID: String, pin: Bool) async throws {
        let url = pin
            ? "https://api.bilibili.com/x/dynamic/feed/space/set_top"
            : "https://api.bilibili.com/x/dynamic/feed/space/rm_top"
        _ = try await postForm(url, form: ["dyn_id_str": dynID], requireLogin: true)
    }

    func searchDynamicMention(keyword: String) async throws -> [PiliMentionUser] {
        guard credentials.isLoggedIn else { return [] }
        let raw = try await getData(
            "https://api.bilibili.com/x/polymer/web-dynamic/v1/mention/search",
            query: ["keyword": keyword],
            includeAuth: true
        )
        guard let d = raw as? [String: Any] else { return [] }
        let groups = d["groups"] as? [[String: Any]] ?? []
        var list: [PiliMentionUser] = []
        for g in groups {
            let items = g["items"] as? [[String: Any]] ?? []
            for item in items {
                guard let uid = item["uid"] as? Int else { continue }
                list.append(PiliMentionUser(
                    uid: uid,
                    name: (item["name"] as? String) ?? "",
                    face: PiliFormat.httpsURL((item["face"] as? String) ?? ""),
                    fans: item["fans"] as? Int ?? 0
                ))
            }
        }
        return list
    }

    func fetchDynamicTopics() async throws -> [PiliDynamicTopic] {
        let raw = try await getData(
            "https://api.bilibili.com/x/topic/web/dynamic/rcmd",
            query: ["source": "Web", "page_size": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["topic_items"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { t in
            guard let id = t["id"] as? Int else { return nil }
            return PiliDynamicTopic(
                topicID: id,
                name: (t["name"] as? String) ?? "",
                viewCount: t["view"] as? Int ?? 0,
                discussCount: t["discuss"] as? Int ?? 0
            )
        }
    }

    func fetchTopicDynamics(topicID: Int, offset: String = "") async throws -> (items: [PiliDynamicItem], nextOffset: String) {
        var query: [String: String] = ["topic_id": "\(topicID)", "sort_by": "1", "page_size": "20", "source": "Web"]
        if !offset.isEmpty { query["offset"] = offset }
        let raw = try await getData("https://api.bilibili.com/x/topic/web/details/cards", query: query, includeAuth: true)
        guard let d = raw as? [String: Any],
              let cards = d["topic_card_list"] as? [String: Any] else {
            return ([], "")
        }
        let rawItems = cards["items"] as? [[String: Any]] ?? []
        let mapped = rawItems.compactMap { card -> PiliDynamicItem? in
            guard let dyn = card["dynamic_card_item"] as? [String: Any] else { return nil }
            return parseDynamicObject(dyn)
        }
        return (mapped, (cards["offset"] as? String) ?? "")
    }

    func fetchUserSpaceDynamics(mid: Int, offset: String = "") async throws -> [PiliDynamicItem] {
        var query: [String: String] = ["host_mid": "\(mid)", "features": "itemOpusStyle"]
        if !offset.isEmpty { query["offset"] = offset }
        let raw = try await getData(
            "https://api.bilibili.com/x/polymer/web-dynamic/v1/feed/space",
            query: query,
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let items = d["items"] as? [[String: Any]] else {
            return []
        }
        return items.compactMap { parseDynamicObject($0) }
    }

    func searchUserDynamics(mid: Int, keyword: String, page: Int = 1) async throws -> [PiliDynamicItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/polymer/web-dynamic/v1/feed/space/search",
            query: ["host_mid": "\(mid)", "keyword": keyword, "page": "\(page)", "features": "itemOpusStyle"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let items = d["items"] as? [[String: Any]] else {
            return []
        }
        return items.compactMap { parseDynamicObject($0) }
    }

    func createDynamicVote(title: String, options: [String], durationDays: Int = 7, maxChoice: Int = 1) async throws -> Int {
        let optsJSON = try JSONSerialization.data(withJSONObject: options.map { ["desc": $0] })
        let optsStr = String(data: optsJSON, encoding: .utf8) ?? "[]"
        let endTime = Int(Date().timeIntervalSince1970) + max(1, durationDays) * 86400
        let root = try await postForm(
            "https://api.bilibili.com/x/vote/create",
            form: [
                "title": title,
                "type": "0",
                "choice_cnt": "\(max(1, maxChoice))",
                "end_time": "\(endTime)",
                "options": optsStr,
            ],
            requireLogin: true
        )
        return ((root["data"] as? [String: Any])?["vote_id"] as? Int) ?? 0
    }

    func createDynamicReserve(title: String, livePlanStartSeconds: Int) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/new-reserve/up/reserve/create",
            form: [
                "title": title,
                "type": "2",
                "live_plan_start_time": "\(livePlanStartSeconds)",
            ],
            requireLogin: true
        )
    }

    func parseDynamicObject(_ item: [String: Any], allowOrig: Bool = true) -> PiliDynamicItem? {
        guard let idStr = item["id_str"] as? String else { return nil }
        let modules = item["modules"] as? [String: Any]
        let author = modules?["module_author"] as? [String: Any]
        let dyn = modules?["module_dynamic"] as? [String: Any]
        let stat = modules?["module_stat"] as? [String: Any]
        let desc = (dyn?["desc"] as? [String: Any])?["text"] as? String ?? ""
        let major = dyn?["major"] as? [String: Any]

        var video: PiliVideoItem?
        if let archive = major?["archive"] as? [String: Any] {
            let aid = Int((archive["aid"] as? String) ?? "") ?? (archive["aid"] as? Int ?? 0)
            let bvid = (archive["bvid"] as? String) ?? ""
            if aid > 0 || !bvid.isEmpty {
                video = PiliVideoItem(
                    aid: aid,
                    bvid: bvid,
                    title: (archive["title"] as? String) ?? "",
                    desc: (archive["desc"] as? String) ?? "",
                    coverURL: PiliFormat.httpsURL((archive["cover"] as? String) ?? ""),
                    authorName: (author?["name"] as? String) ?? "",
                    authorMid: author?["mid"] as? Int ?? 0,
                    authorFace: PiliFormat.httpsURL((author?["face"] as? String) ?? ""),
                    durationSeconds: Self.parseDurationString((archive["duration_text"] as? String) ?? ""),
                    viewCount: Self.parsePlayText(((archive["stat"] as? [String: Any])?["play"] as? String) ?? "0")
                )
            }
        }
        var images: [String] = []
        var hasLivePhoto = false
        if let draw = major?["draw"] as? [String: Any],
           let rawPics = draw["items"] as? [[String: Any]] {
            images = rawPics.compactMap { ($0["src"] as? String).map { PiliFormat.httpsURL($0) } }
        } else if let opus = major?["opus"] as? [String: Any],
                  let rawPics = opus["pics"] as? [[String: Any]] {
            images = rawPics.compactMap { p in
                if !((p["live_url"] as? String) ?? "").isEmpty { hasLivePhoto = true }
                return (p["url"] as? String).map { PiliFormat.httpsURL($0) }
            }
        }
        let opusText = ((major?["opus"] as? [String: Any])?["summary"] as? [String: Any])?["text"] as? String ?? ""
        let additional = dyn?["additional"] as? [String: Any]
        let addType = additional?["type"] as? String ?? ""
        let isGoods = addType == "ADDITIONAL_TYPE_GOODS"
        let isOpus = (major?["type"] as? String) == "MAJOR_TYPE_OPUS"
        let disputeText = (modules?["module_dispute"] as? [String: Any])?["title"] as? String ?? ""
        let voteObj = additional?["vote"] as? [String: Any]
        let voteID = voteObj?["vote_id"] as? Int ?? 0
        let voteTitle = (voteObj?["desc"] as? String) ?? ""
        let reserveObj = additional?["reserve"] as? [String: Any]
        let reserveSID = reserveObj?["rid"] as? Int ?? 0
        let reserveTitle = (reserveObj?["title"] as? String) ?? ""
        let reserveCount = reserveObj?["reserve_total"] as? Int ?? 0
        let reserveBtn = (reserveObj?["button"] as? [String: Any])?["status"] as? Int ?? 0

        var liveRoomID = 0
        var liveTitle = ""
        if let liveRcmd = major?["live_rcmd"] as? [String: Any],
           let contentStr = liveRcmd["content"] as? String,
           let cData = contentStr.data(using: .utf8),
           let cJSON = try? JSONSerialization.jsonObject(with: cData) as? [String: Any],
           let playInfo = cJSON["live_play_info"] as? [String: Any] {
            liveRoomID = playInfo["room_id"] as? Int ?? 0
            liveTitle = (playInfo["title"] as? String) ?? ""
        } else if let liveObj = major?["live"] as? [String: Any] {
            liveRoomID = liveObj["id"] as? Int ?? 0
            liveTitle = (liveObj["title"] as? String) ?? ""
        }

        var origSummary: PiliDynamicOrigSummary?
        if allowOrig, let origRaw = item["orig"] as? [String: Any], let parsedOrig = parseDynamicObject(origRaw, allowOrig: false) {
            origSummary = PiliDynamicOrigSummary(
                idStr: parsedOrig.idStr,
                authorName: parsedOrig.authorName,
                authorMid: parsedOrig.authorMid,
                authorFace: parsedOrig.authorFace,
                text: parsedOrig.text,
                images: parsedOrig.images,
                video: parsedOrig.video
            )
        }

        return PiliDynamicItem(
            idStr: idStr,
            authorName: (author?["name"] as? String) ?? "",
            authorMid: author?["mid"] as? Int ?? 0,
            authorFace: PiliFormat.httpsURL((author?["face"] as? String) ?? ""),
            pubAction: (author?["pub_action"] as? String) ?? "",
            pubTime: (author?["pub_time"] as? String) ?? "",
            text: desc.isEmpty ? opusText : desc,
            video: video,
            images: images,
            commentCount: (stat?["comment"] as? [String: Any])?["count"] as? Int ?? 0,
            likeCount: (stat?["like"] as? [String: Any])?["count"] as? Int ?? 0,
            isGoods: isGoods,
            opusID: isOpus ? idStr : "",
            hasLivePhoto: hasLivePhoto,
            argueMsg: disputeText,
            voteID: voteID,
            voteTitle: voteTitle,
            reserveSID: reserveSID,
            reserveTitle: reserveTitle,
            reserveCount: reserveCount,
            isReserved: reserveBtn == 1,
            liveRoomID: liveRoomID,
            liveTitle: liveTitle,
            origDynamic: origSummary
        )
    }

    // MARK: - Replies Extended (Emotes / Hate / Delete / Top / Report / Sort / Dialog)

    func fetchEmotePanel(business: String = "reply") async -> [PiliEmotePackage] {
        guard let raw = try? await getData(
            "https://api.bilibili.com/x/emote/user/panel/web",
            query: ["business": business],
            includeAuth: true
        ),
        let d = raw as? [String: Any],
        let packages = d["packages"] as? [[String: Any]] else {
            return []
        }
        return packages.compactMap { pkg in
            guard let id = pkg["id"] as? Int else { return nil }
            let emotes = (pkg["emote"] as? [[String: Any]] ?? []).compactMap { e -> PiliEmoteItem? in
                let text = (e["text"] as? String) ?? ""
                let url = PiliFormat.httpsURL((e["url"] as? String) ?? "")
                guard !text.isEmpty, !url.isEmpty else { return nil }
                return PiliEmoteItem(text: text, url: url)
            }
            guard !emotes.isEmpty else { return nil }
            return PiliEmotePackage(
                packageID: id,
                text: (pkg["text"] as? String) ?? "表情",
                url: PiliFormat.httpsURL((pkg["url"] as? String) ?? ""),
                emotes: emotes
            )
        }
    }

    func fetchRepliesOrdered(oid: Int64, type: Int = 1, page: Int = 1, sort: Int = 2) async throws -> [PiliReplyItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/v2/reply",
            query: ["oid": "\(oid)", "type": "\(type)", "pn": "\(page)", "ps": "20", "sort": "\(sort)"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any] else { return [] }
        let topUpper = (d["upper"] as? [String: Any])?["top"] as? [String: Any]
        var list = (d["replies"] as? [[String: Any]] ?? []).compactMap(Self.parseReply)
        if page == 1, let topUpper, let topItem = Self.parseReply(topUpper), !list.contains(where: { $0.rpid == topItem.rpid }) {
            list.insert(topItem, at: 0)
        }
        return list
    }

    func fetchSubRepliesOrdered(oid: Int64, type: Int = 1, root: Int64, page: Int = 1) async throws -> [PiliReplyItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/v2/reply/reply",
            query: ["oid": "\(oid)", "type": "\(type)", "root": "\(root)", "pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let replies = d["replies"] as? [[String: Any]] else {
            return []
        }
        return replies.compactMap(Self.parseReply)
    }

    func hateReply(oid: Int64, type: Int = 1, rpid: Int64, hate: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v2/reply/hate",
            form: ["oid": "\(oid)", "type": "\(type)", "rpid": "\(rpid)", "action": hate ? "1" : "0"],
            requireLogin: true
        )
    }

    func deleteReply(oid: Int64, type: Int = 1, rpid: Int64) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v2/reply/del",
            form: ["oid": "\(oid)", "type": "\(type)", "rpid": "\(rpid)"],
            requireLogin: true
        )
    }

    func topReply(oid: Int64, type: Int = 1, rpid: Int64, top: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v2/reply/top",
            form: ["oid": "\(oid)", "type": "\(type)", "rpid": "\(rpid)", "action": top ? "1" : "0"],
            requireLogin: true
        )
    }

    func reportReply(oid: Int64, type: Int = 1, rpid: Int64, reason: Int = 0, content: String = "") async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v2/reply/report",
            form: ["oid": "\(oid)", "type": "\(type)", "rpid": "\(rpid)", "reason": "\(reason)", "content": content, "add_blacklist": "false"],
            requireLogin: true
        )
    }

    // MARK: - Messages & Whisper (Private Chat)

    func fetchMessageUnread() async -> PiliMsgUnreadSummary {
        guard credentials.isLoggedIn else { return PiliMsgUnreadSummary() }
        var summary = PiliMsgUnreadSummary()
        if let feed = try? await getData("https://api.bilibili.com/x/msgfeed/unread", query: ["build": "0", "mobi_app": "web"], includeAuth: true) as? [String: Any] {
            summary.reply = feed["reply"] as? Int ?? 0
            summary.at = feed["at"] as? Int ?? 0
            summary.like = feed["like"] as? Int ?? 0
            summary.sysMsg = feed["sys_msg"] as? Int ?? 0
        }
        if let im = try? await getData("https://api.vc.bilibili.com/session_svr/v1/session_svr/single_unread", query: ["unread_type": "0", "show_unfollow_list": "1", "build": "0", "mobi_app": "web"], includeAuth: true) as? [String: Any] {
            summary.unfollowWhisper = im["unfollow_unread"] as? Int ?? 0
            summary.followWhisper = im["follow_unread"] as? Int ?? 0
        }
        return summary
    }

    func fetchMsgFeed(kind: PiliMsgFeedKind) async throws -> [PiliMsgFeedItem] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        switch kind {
        case .reply:
            let raw = try await getData("https://api.bilibili.com/x/msgfeed/reply", query: ["platform": "web", "build": "0", "mobi_app": "web"], includeAuth: true)
            let items = ((raw as? [String: Any])?["items"] as? [[String: Any]]) ?? []
            return items.compactMap { row in
                let user = row["user"] as? [String: Any]
                let item = row["item"] as? [String: Any]
                return PiliMsgFeedItem(
                    id: "\(row["id"] as? Int64 ?? Int64(row["id"] as? Int ?? UUID().hashValue))",
                    kind: .reply,
                    title: (user?["nickname"] as? String) ?? "用户",
                    subtitle: (item?["title"] as? String) ?? (item?["business"] as? String) ?? "",
                    detailText: (item?["source_content"] as? String) ?? "",
                    avatarURL: PiliFormat.httpsURL((user?["avatar"] as? String) ?? ""),
                    timeSeconds: row["reply_time"] as? TimeInterval ?? 0,
                    targetURI: (item?["uri"] as? String) ?? ""
                )
            }
        case .at:
            let raw = try await getData("https://api.bilibili.com/x/msgfeed/at", query: ["build": "0", "mobi_app": "web"], includeAuth: true)
            let items = ((raw as? [String: Any])?["items"] as? [[String: Any]]) ?? []
            return items.compactMap { row in
                let user = row["user"] as? [String: Any]
                let item = row["item"] as? [String: Any]
                return PiliMsgFeedItem(
                    id: "\(row["id"] as? Int64 ?? Int64(row["id"] as? Int ?? UUID().hashValue))",
                    kind: .at,
                    title: (user?["nickname"] as? String) ?? "用户",
                    subtitle: "@了我",
                    detailText: (item?["source_content"] as? String) ?? (item?["title"] as? String) ?? "",
                    avatarURL: PiliFormat.httpsURL((user?["avatar"] as? String) ?? ""),
                    timeSeconds: row["at_time"] as? TimeInterval ?? 0,
                    targetURI: (item?["uri"] as? String) ?? ""
                )
            }
        case .like:
            let raw = try await getData("https://api.bilibili.com/x/msgfeed/like", query: ["platform": "web", "build": "0", "mobi_app": "web"], includeAuth: true)
            let total = ((raw as? [String: Any])?["total"] as? [String: Any])?["items"] as? [[String: Any]] ?? []
            return total.compactMap { row in
                let users = row["users"] as? [[String: Any]] ?? []
                let firstUser = users.first
                let item = row["item"] as? [String: Any]
                let count = row["counts"] as? Int ?? users.count
                let firstNick = (firstUser?["nickname"] as? String) ?? "用户"
                return PiliMsgFeedItem(
                    id: "\(row["id"] as? Int64 ?? Int64(row["id"] as? Int ?? UUID().hashValue))",
                    kind: .like,
                    title: count > 1 ? "\(firstNick) 等 \(count) 人赞了我" : "\(firstNick) 赞了我",
                    subtitle: (item?["business"] as? String) ?? "",
                    detailText: (item?["title"] as? String) ?? (item?["desc"] as? String) ?? "",
                    avatarURL: PiliFormat.httpsURL((firstUser?["avatar"] as? String) ?? ""),
                    timeSeconds: row["like_time"] as? TimeInterval ?? 0,
                    targetURI: (item?["uri"] as? String) ?? ""
                )
            }
        case .system:
            let raw = try await getData("https://message.bilibili.com/x/sys-msg/query_user_notify", query: ["page_size": "20", "build": "0", "mobi_app": "web"], includeAuth: true)
            let list = ((raw as? [String: Any])?["system_notify_list"] as? [[String: Any]]) ?? []
            return list.compactMap { row in
                PiliMsgFeedItem(
                    id: "\(row["id"] as? Int ?? UUID().hashValue)",
                    kind: .system,
                    title: (row["title"] as? String) ?? "系统通知",
                    subtitle: (row["time_at"] as? String) ?? "",
                    detailText: PiliFormat.stripHTMLTags((row["content"] as? String) ?? ""),
                    avatarURL: "",
                    timeSeconds: 0,
                    targetURI: ""
                )
            }
        }
    }

    func fetchWhisperSessions() async throws -> [PiliWhisperSession] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let raw = try await getData(
            "https://api.vc.bilibili.com/session_svr/v1/session_svr/get_sessions",
            query: ["session_type": "1", "group_fold": "1", "unfollow_fold": "0", "sort_rule": "2", "build": "0", "mobi_app": "web"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["session_list"] as? [[String: Any]] else {
            return []
        }
        var sessions: [PiliWhisperSession] = list.compactMap { s in
            guard let tid = s["talker_id"] as? Int64 ?? (s["talker_id"] as? Int).map(Int64.init) else { return nil }
            let lastMsg = s["last_msg"] as? [String: Any]
            let contentRaw = (lastMsg?["content"] as? String) ?? ""
            let preview = Self.decodeWhisperPreview(msgType: lastMsg?["msg_type"] as? Int ?? 1, content: contentRaw)
            let accountInfo = s["account_info"] as? [String: Any]
            return PiliWhisperSession(
                talkerID: tid,
                sessionType: s["session_type"] as? Int ?? 1,
                talkerName: (accountInfo?["name"] as? String) ?? "UID \(tid)",
                talkerAvatar: PiliFormat.httpsURL((accountInfo?["pic_url"] as? String) ?? ""),
                lastMessagePreview: preview,
                lastTimeSeconds: Double((lastMsg?["timestamp"] as? Int64) ?? 0),
                unreadCount: s["unread_count"] as? Int ?? 0,
                isTop: (s["top_ts"] as? Int64 ?? 0) > 0,
                isDoNotDisturb: (s["is_dnd"] as? Int ?? 0) == 1
            )
        }
        let missingUIDs = sessions.filter { $0.talkerAvatar.isEmpty }.map { "\($0.talkerID)" }
        if !missingUIDs.isEmpty,
           let cards = try? await fetchIMUserInfos(uids: Array(missingUIDs.prefix(20))) {
            for i in sessions.indices {
                if let info = cards[sessions[i].talkerID] {
                    sessions[i].talkerName = info.name
                    sessions[i].talkerAvatar = info.face
                }
            }
        }
        return sessions
    }

    private func fetchIMUserInfos(uids: [String]) async throws -> [Int64: (name: String, face: String)] {
        let raw = try await getData(
            "https://api.bilibili.com/x/polymer/pc-electron/v1/user/cards",
            query: ["uids": uids.joined(separator: ",")],
            includeAuth: true
        )
        guard let list = raw as? [[String: Any]] else { return [:] }
        var map: [Int64: (name: String, face: String)] = [:]
        for item in list {
            if let mid = item["mid"] as? Int64 ?? (item["mid"] as? Int).map(Int64.init) {
                map[mid] = ((item["name"] as? String) ?? "", PiliFormat.httpsURL((item["face"] as? String) ?? ""))
            }
        }
        return map
    }

    private static func decodeWhisperPreview(msgType: Int, content: String) -> String {
        guard let data = content.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return content
        }
        switch msgType {
        case 1: return (json["content"] as? String) ?? content
        case 2: return "[图片]"
        case 5: return "[消息已撤回]"
        case 7: return "[分享] \((json["title"] as? String) ?? "内容卡片")"
        case 10, 11, 12, 13, 14: return (json["title"] as? String) ?? "[通知消息]"
        default: return (json["content"] as? String) ?? "[消息]"
        }
    }

    func fetchWhisperMessages(talkerID: Int64, sessionType: Int = 1) async throws -> [PiliWhisperMessage] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let raw = try await getData(
            "https://api.vc.bilibili.com/svr_sync/v1/svr_sync/fetch_session_msgs",
            query: ["talker_id": "\(talkerID)", "session_type": "\(sessionType)", "size": "30", "build": "0", "mobi_app": "web"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let msgs = d["messages"] as? [[String: Any]] else {
            return []
        }
        return msgs.reversed().compactMap { m in
            let msgKey = m["msg_key"] as? Int64 ?? Int64(m["msg_key"] as? Int ?? 0)
            let msgType = m["msg_type"] as? Int ?? 1
            let rawContent = (m["content"] as? String) ?? ""
            var text = rawContent
            var img = ""
            var cardTitle = ""
            var cardURL = ""
            var cardCover = ""
            if let data = rawContent.data(using: .utf8),
               let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                text = (obj["content"] as? String) ?? ""
                img = PiliFormat.httpsURL((obj["url"] as? String) ?? "")
                cardTitle = (obj["title"] as? String) ?? ""
                cardURL = (obj["bvid"] as? String).map { "https://www.bilibili.com/video/\($0)" } ?? ""
                cardCover = PiliFormat.httpsURL((obj["thumb"] as? String) ?? "")
            }
            return PiliWhisperMessage(
                id: msgKey > 0 ? msgKey : Int64(UUID().hashValue),
                senderUID: m["sender_uid"] as? Int64 ?? Int64(m["sender_uid"] as? Int ?? 0),
                receiverUID: m["receiver_id"] as? Int64 ?? Int64(m["receiver_id"] as? Int ?? 0),
                msgType: msgType,
                contentText: msgType == 5 ? "消息已撤回" : text,
                imageURL: img,
                cardTitle: cardTitle,
                cardURL: cardURL,
                cardCover: cardCover,
                timestamp: Double((m["timestamp"] as? Int64) ?? 0),
                isRecalled: msgType == 5
            )
        }
    }

    func sendWhisperMessage(
        receiverID: Int64,
        msgType: Int = 1,
        contentJSONString: String
    ) async throws {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let devID = UUID().uuidString.uppercased()
        _ = try await postForm(
            "https://api.vc.bilibili.com/web_im/v1/web_im/send_msg",
            form: [
                "msg[sender_uid]": credentials.dedeUserID,
                "msg[receiver_id]": "\(receiverID)",
                "msg[receiver_type]": "1",
                "msg[msg_type]": "\(msgType)",
                "msg[msg_status]": "0",
                "msg[content]": contentJSONString,
                "msg[timestamp]": "\(Int(Date().timeIntervalSince1970))",
                "msg[new_face_version]": "0",
                "msg[dev_id]": devID,
                "build": "0",
                "mobi_app": "web",
            ],
            requireLogin: true
        )
    }

    func recallWhisperMessage(receiverID: Int64, msgKey: Int64) async throws {
        let content = "{\"msg_key\":\(msgKey)}"
        try await sendWhisperMessage(receiverID: receiverID, msgType: 5, contentJSONString: content)
    }

    func setWhisperTop(talkerID: Int64, sessionType: Int, top: Bool) async throws {
        _ = try await postForm(
            "https://api.vc.bilibili.com/session_svr/v1/session_svr/set_top",
            form: ["talker_id": "\(talkerID)", "session_type": "\(sessionType)", "op_type": top ? "0" : "1", "build": "0", "mobi_app": "web"],
            requireLogin: true
        )
    }

    func removeWhisperSession(talkerID: Int64, sessionType: Int) async throws {
        _ = try await postForm(
            "https://api.vc.bilibili.com/session_svr/v1/session_svr/remove_session",
            form: ["talker_id": "\(talkerID)", "session_type": "\(sessionType)", "build": "0", "mobi_app": "web"],
            requireLogin: true
        )
    }

    func ackWhisperSession(talkerID: Int64, sessionType: Int, ackSeq: Int64) async {
        _ = try? await getData(
            "https://api.vc.bilibili.com/session_svr/v1/session_svr/update_ack",
            query: ["talker_id": "\(talkerID)", "session_type": "\(sessionType)", "ack_seqno": "\(ackSeq)", "build": "0", "mobi_app": "web"],
            includeAuth: true
        )
    }

    func setWhisperDND(uid: Int64, dnd: Bool) async throws {
        _ = try await postForm(
            "https://api.vc.bilibili.com/link_setting/v1/link_setting/set_msg_dnd",
            form: ["uid": credentials.dedeUserID, "dnd_uid": "\(uid)", "setting": dnd ? "1" : "0", "build": "0", "mobi_app": "web"],
            requireLogin: true
        )
    }

    // MARK: - Favorites / Subscriptions / Watch Later / History Management

    func createFavFolder(title: String, intro: String, privacy: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v3/fav/folder/add",
            form: ["title": title, "intro": intro, "privacy": privacy ? "1" : "0"],
            requireLogin: true
        )
    }

    func editFavFolder(mediaID: Int64, title: String, intro: String, privacy: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v3/fav/folder/edit",
            form: ["media_id": "\(mediaID)", "title": title, "intro": intro, "privacy": privacy ? "1" : "0"],
            requireLogin: true
        )
    }

    func deleteFavFolder(mediaID: Int64) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v3/fav/folder/del",
            form: ["media_ids": "\(mediaID)"],
            requireLogin: true
        )
    }

    func sortFavFolders(sortedMediaIDs: [Int64]) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v3/fav/folder/sort",
            form: ["sort": sortedMediaIDs.map(String.init).joined(separator: ",")],
            requireLogin: true
        )
    }

    func searchFavResources(mediaID: Int64, keyword: String, type: Int = 0, page: Int = 1) async throws -> [PiliVideoItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/v3/fav/resource/list",
            query: ["media_id": "\(mediaID)", "pn": "\(page)", "ps": "20", "keyword": keyword, "order": "mtime", "type": "\(type)", "tid": "0", "platform": "web"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let medias = d["medias"] as? [[String: Any]] else {
            return []
        }
        return medias.compactMap { m in
            let aid = m["id"] as? Int ?? 0
            let bvid = (m["bvid"] as? String) ?? ""
            guard aid > 0 || !bvid.isEmpty else { return nil }
            let upper = m["upper"] as? [String: Any]
            let cnt = m["cnt_info"] as? [String: Any]
            return PiliVideoItem(
                aid: aid,
                bvid: bvid,
                title: (m["title"] as? String) ?? "",
                desc: (m["intro"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((m["cover"] as? String) ?? ""),
                authorName: (upper?["name"] as? String) ?? "",
                authorMid: upper?["mid"] as? Int ?? 0,
                durationSeconds: m["duration"] as? Int ?? 0,
                viewCount: cnt?["play"] as? Int ?? 0,
                danmakuCount: cnt?["danmaku"] as? Int ?? 0
            )
        }
    }

    func batchDeleteFavResources(mediaID: Int64, aids: [Int]) async throws {
        let resources = aids.map { "\($0):2" }.joined(separator: ",")
        _ = try await postForm(
            "https://api.bilibili.com/x/v3/fav/resource/batch-del",
            form: ["resources": resources, "media_id": "\(mediaID)", "platform": "web"],
            requireLogin: true
        )
    }

    func copyOrMoveFavResources(srcMediaID: Int64, tarMediaID: Int64, aids: [Int], move: Bool) async throws {
        let url = move
            ? "https://api.bilibili.com/x/v3/fav/resource/move"
            : "https://api.bilibili.com/x/v3/fav/resource/copy"
        let resources = aids.map { "\($0):2" }.joined(separator: ",")
        _ = try await postForm(
            url,
            form: ["src_media_id": "\(srcMediaID)", "tar_media_id": "\(tarMediaID)", "resources": resources, "platform": "web"],
            requireLogin: true
        )
    }

    func fetchSubscriptions(mid: Int, page: Int = 1) async throws -> [PiliSubscriptionItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/v3/fav/folder/collected/list",
            query: ["pn": "\(page)", "ps": "20", "up_mid": "\(mid)", "platform": "web"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { row in
            guard let id = row["id"] as? Int else { return nil }
            let upper = row["upper"] as? [String: Any]
            return PiliSubscriptionItem(
                seasonID: id,
                title: (row["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((row["cover"] as? String) ?? ""),
                upperName: (upper?["name"] as? String) ?? "",
                upperMid: upper?["mid"] as? Int ?? 0,
                mediaCount: row["media_count"] as? Int ?? 0
            )
        }
    }

    func fetchSubscriptionDetail(seasonID: Int, page: Int = 1) async throws -> [PiliVideoItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/space/fav/season/list",
            query: ["season_id": "\(seasonID)", "pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let medias = d["medias"] as? [[String: Any]] else {
            return []
        }
        return medias.compactMap { m in
            let aid = m["id"] as? Int ?? 0
            let bvid = (m["bvid"] as? String) ?? ""
            guard aid > 0 || !bvid.isEmpty else { return nil }
            let upper = m["upper"] as? [String: Any]
            let cnt = m["cnt_info"] as? [String: Any]
            return PiliVideoItem(
                aid: aid,
                bvid: bvid,
                title: (m["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((m["cover"] as? String) ?? ""),
                authorName: (upper?["name"] as? String) ?? "",
                authorMid: upper?["mid"] as? Int ?? 0,
                durationSeconds: m["duration"] as? Int ?? 0,
                viewCount: cnt?["play"] as? Int ?? 0
            )
        }
    }

    func fetchWatchLaterFiltered(filter: PiliWatchLaterFilter, keyword: String = "", page: Int = 1) async throws -> [PiliVideoItem] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        var query: [String: String] = ["pn": "\(page)", "ps": "20", "viewed": "\(filter.rawValue)", "asc": "false"]
        if !keyword.isEmpty { query["key"] = keyword }
        let raw = try await getData("https://api.bilibili.com/x/v2/history/toview/web", query: query, includeAuth: true)
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap(Self.parseArchiveVideo)
    }

    func deleteWatchLater(aids: [Int]) async throws {
        guard !aids.isEmpty else { return }
        _ = try await postForm(
            "https://api.bilibili.com/x/v2/history/toview/v2/dels",
            form: ["resources": aids.map(String.init).joined(separator: ",")],
            requireLogin: true
        )
    }

    func clearWatchLater() async throws {
        _ = try await postForm("https://api.bilibili.com/x/v2/history/toview/clear", form: [:], requireLogin: true)
    }

    func searchHistory(keyword: String, page: Int = 1) async throws -> [PiliHistoryItem] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let raw = try await getData(
            "https://api.bilibili.com/x/web-interface/history/search",
            query: ["pn": "\(page)", "keyword": keyword, "business": "all"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { row in
            let history = row["history"] as? [String: Any]
            let aid = history?["oid"] as? Int ?? 0
            let bvid = (history?["bvid"] as? String) ?? ""
            guard aid > 0 || !bvid.isEmpty else { return nil }
            let video = PiliVideoItem(
                aid: aid,
                bvid: bvid,
                cid: history?["cid"] as? Int ?? 0,
                title: PiliFormat.stripHTMLTags((row["title"] as? String) ?? ""),
                coverURL: PiliFormat.httpsURL((row["cover"] as? String) ?? ""),
                authorName: (row["author_name"] as? String) ?? "",
                authorMid: row["author_mid"] as? Int ?? 0,
                durationSeconds: row["duration"] as? Int ?? 0
            )
            return PiliHistoryItem(
                video: video,
                progressSeconds: row["progress"] as? Int ?? 0,
                viewAt: row["view_at"] as? TimeInterval ?? 0,
                deviceType: history?["dt"] as? Int ?? 2
            )
        }
    }

    func deleteHistory(aid: Int) async throws {
        _ = try await postForm("https://api.bilibili.com/x/v2/history/delete", form: ["kid": "archive_\(aid)"], requireLogin: true)
    }

    func clearHistory() async throws {
        _ = try await postForm("https://api.bilibili.com/x/v2/history/clear", form: [:], requireLogin: true)
    }

    func fetchHistoryPauseStatus() async -> Bool {
        guard let val = try? await getData("https://api.bilibili.com/x/v2/history/shadow", query: ["jsonp": "jsonp"], includeAuth: true) as? Bool else {
            return false
        }
        return val
    }

    func setHistoryPause(_ paused: Bool) async throws {
        _ = try await postForm("https://api.bilibili.com/x/v2/history/shadow/set", form: ["switch": paused ? "true" : "false"], requireLogin: true)
    }

    // MARK: - Followings / Tags / Fans / Blacklist / User Profile / Account Logs

    func fetchFollowings(mid: Int, page: Int = 1, orderType: String = "") async throws -> [PiliRelationUser] {
        let raw = try await getData(
            "https://api.bilibili.com/x/relation/followings",
            query: ["vmid": "\(mid)", "pn": "\(page)", "ps": "30", "order": "desc", "order_type": orderType],
            includeAuth: true
        )
        return parseRelationUsers(raw, defaultFollowing: true)
    }

    func searchFollowings(mid: Int, keyword: String, page: Int = 1) async throws -> [PiliRelationUser] {
        let raw = try await getData(
            "https://api.bilibili.com/x/relation/followings/search",
            query: ["vmid": "\(mid)", "pn": "\(page)", "ps": "30", "name": keyword],
            includeAuth: true
        )
        return parseRelationUsers(raw, defaultFollowing: true)
    }

    func fetchFans(mid: Int, page: Int = 1) async throws -> [PiliRelationUser] {
        let raw = try await getData(
            "https://api.bilibili.com/x/relation/fans",
            query: ["vmid": "\(mid)", "pn": "\(page)", "ps": "30", "order": "desc"],
            includeAuth: true
        )
        return parseRelationUsers(raw, defaultFollowing: false)
    }

    func fetchBlacklist(page: Int = 1) async throws -> [PiliRelationUser] {
        let raw = try await getData(
            "https://api.bilibili.com/x/relation/blacks",
            query: ["pn": "\(page)", "ps": "30"],
            includeAuth: true
        )
        return parseRelationUsers(raw, defaultFollowing: false)
    }

    private func parseRelationUsers(_ raw: Any, defaultFollowing: Bool) -> [PiliRelationUser] {
        let list: [[String: Any]]
        if let d = raw as? [String: Any], let l = d["list"] as? [[String: Any]] {
            list = l
        } else if let l = raw as? [[String: Any]] {
            list = l
        } else {
            return []
        }
        return list.compactMap { u in
            guard let mid = u["mid"] as? Int else { return nil }
            let attr = u["attribute"] as? Int ?? 0
            return PiliRelationUser(
                mid: mid,
                uname: (u["uname"] as? String) ?? "",
                face: PiliFormat.httpsURL((u["face"] as? String) ?? ""),
                sign: (u["sign"] as? String) ?? "",
                isFollowing: defaultFollowing || attr == 2 || attr == 6,
                tagIDs: u["tag"] as? [Int] ?? []
            )
        }
    }

    func removeFan(mid: Int) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/relation/modify",
            form: ["fid": "\(mid)", "act": "7", "re_src": "11"],
            requireLogin: true
        )
    }

    func modifyBlacklist(mid: Int, block: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/relation/modify",
            form: ["fid": "\(mid)", "act": block ? "5" : "6", "re_src": "11"],
            requireLogin: true
        )
    }

    func fetchFollowTags() async throws -> [PiliFollowTag] {
        let raw = try await getData("https://api.bilibili.com/x/relation/tags", includeAuth: true)
        guard let list = raw as? [[String: Any]] else { return [] }
        return list.compactMap { t in
            guard let id = t["tagid"] as? Int else { return nil }
            return PiliFollowTag(tagID: id, name: (t["name"] as? String) ?? "", count: t["count"] as? Int ?? 0)
        }
    }

    func createFollowTag(name: String) async throws {
        _ = try await postForm("https://api.bilibili.com/x/relation/tag/create", form: ["tag": name], requireLogin: true)
    }

    func renameFollowTag(tagID: Int, name: String) async throws {
        _ = try await postForm("https://api.bilibili.com/x/relation/tag/update", form: ["tagid": "\(tagID)", "name": name], requireLogin: true)
    }

    func deleteFollowTag(tagID: Int) async throws {
        _ = try await postForm("https://api.bilibili.com/x/relation/tag/del", form: ["tagid": "\(tagID)"], requireLogin: true)
    }

    func sortFollowTags(tagIDs: [Int]) async throws {
        _ = try await postForm("https://api.bilibili.com/x/relation/tags/update_sort", form: ["tagids": tagIDs.map(String.init).joined(separator: ",")], requireLogin: true)
    }

    func assignFollowTags(mid: Int, tagIDs: [Int]) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/relation/tags/addUsers",
            form: ["fids": "\(mid)", "tagids": tagIDs.map(String.init).joined(separator: ",")],
            requireLogin: true
        )
    }

    func fetchTagFollowings(tagID: Int, page: Int = 1) async throws -> [PiliRelationUser] {
        let raw = try await getData(
            "https://api.bilibili.com/x/relation/tag",
            query: ["tagid": "\(tagID)", "pn": "\(page)", "ps": "30"],
            includeAuth: true
        )
        return parseRelationUsers(raw, defaultFollowing: true)
    }

    func updateUserProfile(uname: String, sign: String, sex: String, birthday: String) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/member/web/update",
            form: [
                "uname": uname,
                "usersign": sign,
                "sex": sex,
                "birthday": birthday,
            ],
            requireLogin: true
        )
    }

    func fetchCoinLogs() async throws -> [PiliAccountLogEntry] {
        let raw = try await getData("https://api.bilibili.com/x/member/web/coin/log", includeAuth: true)
        let list = ((raw as? [String: Any])?["list"] as? [[String: Any]]) ?? []
        return list.enumerated().map { idx, row in
            PiliAccountLogEntry(
                id: "coin_\(idx)",
                timeText: (row["time"] as? String) ?? "",
                action: (row["reason"] as? String) ?? "硬币变动",
                deltaText: String(format: "%+.1f", row["delta"] as? Double ?? 0),
                detail: ""
            )
        }
    }

    func fetchExpLogs() async throws -> [PiliAccountLogEntry] {
        let raw = try await getData("https://api.bilibili.com/x/member/web/exp/log", includeAuth: true)
        let list = ((raw as? [String: Any])?["list"] as? [[String: Any]]) ?? []
        return list.enumerated().map { idx, row in
            PiliAccountLogEntry(
                id: "exp_\(idx)",
                timeText: (row["time"] as? String) ?? "",
                action: (row["reason"] as? String) ?? "经验变动",
                deltaText: "+\(row["delta"] as? Int ?? 0)",
                detail: ""
            )
        }
    }

    func fetchLoginLogs() async throws -> [PiliAccountLogEntry] {
        let raw = try await getData("https://api.bilibili.com/x/member/web/login/log", includeAuth: true)
        let list = ((raw as? [String: Any])?["list"] as? [[String: Any]]) ?? []
        return list.enumerated().map { idx, row in
            PiliAccountLogEntry(
                id: "login_\(idx)",
                timeText: (row["time_at"] as? String) ?? "",
                action: (row["location"] as? String) ?? "未知地点",
                deltaText: (row["status"] as? Bool == true) ? "成功" : "异常",
                detail: "IP: \((row["ip"] as? String) ?? "")"
            )
        }
    }

    func fetchLoginDevices() async throws -> [PiliLoginDeviceItem] {
        let raw = try await getData("https://passport.bilibili.com/x/safecenter/user_login_devices", includeAuth: true)
        let list = ((raw as? [String: Any])?["devices"] as? [[String: Any]]) ?? []
        return list.enumerated().map { idx, row in
            PiliLoginDeviceItem(
                id: "\(idx)_\(row["device_name"] as? String ?? "")",
                deviceName: (row["device_name"] as? String) ?? "未知设备",
                loginTime: (row["latest_login_at"] as? String) ?? "",
                location: (row["latest_login_location"] as? String) ?? "",
                isCurrent: (row["is_current_device"] as? Bool) ?? false
            )
        }
    }

    func fetchUserSpaceSeasonsSeries(mid: Int, page: Int = 1) async throws -> [PiliUGCSeason] {
        let raw = try await getData(
            "https://api.bilibili.com/x/polymer/web-space/seasons_series_list",
            query: ["mid": "\(mid)", "page_num": "\(page)", "page_size": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let lists = d["items_lists"] as? [String: Any] else {
            return []
        }
        let seasons = lists["seasons_list"] as? [[String: Any]] ?? []
        return seasons.compactMap { s in
            let meta = s["meta"] as? [String: Any] ?? [:]
            guard let id = meta["season_id"] as? Int else { return nil }
            let archives = (s["archives"] as? [[String: Any]] ?? []).compactMap { a -> PiliUGCSeasonEpisode? in
                guard let aid = a["aid"] as? Int else { return nil }
                return PiliUGCSeasonEpisode(
                    aid: aid,
                    cid: 0,
                    bvid: (a["bvid"] as? String) ?? "",
                    title: (a["title"] as? String) ?? "",
                    duration: a["duration"] as? Int ?? 0,
                    coverURL: PiliFormat.httpsURL((a["pic"] as? String) ?? "")
                )
            }
            return PiliUGCSeason(
                id: id,
                title: (meta["name"] as? String) ?? "",
                mid: mid,
                coverURL: PiliFormat.httpsURL((meta["cover"] as? String) ?? ""),
                intro: (meta["description"] as? String) ?? "",
                epCount: meta["total"] as? Int ?? archives.count,
                isSubscribed: false,
                episodes: archives
            )
        }
    }

    func fetchUserSpaceBangumi(mid: Int, page: Int = 1) async throws -> [PiliBangumiItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/space/bangumi/follow/list",
            query: ["vmid": "\(mid)", "type": "1", "pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { b in
            guard let sid = b["season_id"] as? Int else { return nil }
            return PiliBangumiItem(
                seasonId: sid,
                title: (b["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((b["cover"] as? String) ?? ""),
                badge: (b["badge"] as? String) ?? "",
                newEpDesc: ((b["new_ep"] as? [String: Any])?["index_show"] as? String) ?? "",
                score: "",
                viewCount: 0,
                firstAid: 0,
                firstBvid: "",
                firstCid: 0
            )
        }
    }

    func fetchUserSpaceCoinOrLikeVideos(mid: Int, liked: Bool) async throws -> [PiliVideoItem] {
        let url = liked
            ? "https://api.bilibili.com/x/space/like/video"
            : "https://api.bilibili.com/x/space/coin/video"
        let raw = try await getData(url, query: ["vmid": "\(mid)"], includeAuth: true)
        guard let arr = raw as? [[String: Any]] else { return [] }
        return arr.compactMap(Self.parseArchiveVideo)
    }

    func fetchUserSpaceArticles(mid: Int, page: Int = 1) async throws -> [PiliArticleListItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/space/article",
            query: ["mid": "\(mid)", "pn": "\(page)", "ps": "20", "sort": "publish_time"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let articles = d["articles"] as? [[String: Any]] else {
            return []
        }
        return articles.compactMap { a in
            guard let id = a["id"] as? Int else { return nil }
            let images = a["image_urls"] as? [String] ?? []
            let stats = a["stats"] as? [String: Any]
            return PiliArticleListItem(
                cvID: id,
                title: (a["title"] as? String) ?? "",
                summary: (a["summary"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL(images.first ?? ""),
                authorName: "",
                viewCount: stats?["view"] as? Int ?? 0,
                likeCount: stats?["like"] as? Int ?? 0
            )
        }
    }

    // MARK: - SMS Login Support

    struct SMSCaptchaToken: Sendable {
        let recaptchaToken: String
        let geetestGT: String
        let geetestChallenge: String
    }

    func requestSMSLoginCaptcha() async throws -> SMSCaptchaToken {
        let raw = try await getData("https://passport.bilibili.com/x/passport-login/captcha", query: ["source": "main_web"], includeAuth: false)
        guard let d = raw as? [String: Any],
              let geetest = d["geetest"] as? [String: Any],
              let token = d["token"] as? String else {
            throw PiliAPIError.decodeFailed
        }
        return SMSCaptchaToken(
            recaptchaToken: token,
            geetestGT: (geetest["gt"] as? String) ?? "",
            geetestChallenge: (geetest["challenge"] as? String) ?? ""
        )
    }

    func sendSMSLoginCode(cid: Int = 86, tel: String, token: String, challenge: String, validate: String, seccode: String) async throws -> String {
        let root = try await postForm(
            "https://passport.bilibili.com/x/passport-login/web/sms/send",
            form: [
                "cid": "\(cid)",
                "tel": tel,
                "source": "main_web",
                "token": token,
                "challenge": challenge,
                "validate": validate,
                "seccode": seccode,
            ],
            requireLogin: false
        )
        guard let d = root["data"] as? [String: Any],
              let captchaKey = d["captcha_key"] as? String else {
            throw PiliAPIError.decodeFailed
        }
        return captchaKey
    }

    func loginWithSMSCode(cid: Int = 86, tel: String, code: String, captchaKey: String) async throws -> PiliAccountSession {
        await ensureBuvidIfNeeded()
        guard let url = URL(string: "https://passport.bilibili.com/x/passport-login/web/login/sms") else {
            throw PiliAPIError.invalidURL
        }
        let body = [
            "cid": "\(cid)",
            "tel": tel,
            "code": code,
            "source": "main_web",
            "captcha_key": captchaKey,
        ]
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(Self.referer, forHTTPHeaderField: "Referer")
        req.setValue("application/x-www-form-urlencoded; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.httpBody = Data(body.map { "\($0.key)=\(Self.wbiEncodeComponent($0.value))" }.joined(separator: "&").utf8)

        let (data, response) = try await session.data(for: req)
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw PiliAPIError.decodeFailed
        }
        let resCode = root["code"] as? Int ?? -1
        guard resCode == 0 else {
            throw PiliAPIError.server(code: resCode, message: (root["message"] as? String) ?? "短信登录失败")
        }
        var next = credentials
        if let http = response as? HTTPURLResponse,
           let url = http.url,
           let fields = http.allHeaderFields as? [String: String] {
            let cookies = HTTPCookie.cookies(withResponseHeaderFields: fields, for: url)
            for c in cookies {
                switch c.name {
                case "SESSDATA": next.sessdata = c.value
                case "bili_jct": next.biliJct = c.value
                case "DedeUserID": next.dedeUserID = c.value
                default: break
                }
            }
        }
        guard next.isLoggedIn else {
            throw PiliAPIError.server(code: -1, message: "未能从响应中获取完整登录 Cookie")
        }
        return try await switchCredentials(next)
    }
}

// MARK: - WebDAV Backup / Restore Service

enum PiliWebDAVService {
    static func uploadBackup(data: Data, settings: PiliSettingsSnapshot) async throws {
        guard let targetURL = resolvedURL(settings: settings) else {
            throw PiliAPIError.invalidURL
        }
        var req = URLRequest(url: targetURL)
        req.httpMethod = "PUT"
        req.httpBody = data
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        applyAuth(to: &req, user: settings.webdavUser, password: settings.webdavPassword)
        let (_, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            let code = (resp as? HTTPURLResponse)?.statusCode ?? -1
            throw PiliAPIError.server(code: code, message: "WebDAV 上传失败 (HTTP \(code))")
        }
    }

    static func downloadBackup(settings: PiliSettingsSnapshot) async throws -> Data {
        guard let targetURL = resolvedURL(settings: settings) else {
            throw PiliAPIError.invalidURL
        }
        var req = URLRequest(url: targetURL)
        req.httpMethod = "GET"
        applyAuth(to: &req, user: settings.webdavUser, password: settings.webdavPassword)
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            let code = (resp as? HTTPURLResponse)?.statusCode ?? -1
            throw PiliAPIError.server(code: code, message: "WebDAV 下载失败 (HTTP \(code))")
        }
        return data
    }

    private static func resolvedURL(settings: PiliSettingsSnapshot) -> URL? {
        let base = settings.webdavURL.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        let path = settings.webdavPath.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        guard !base.isEmpty, !path.isEmpty else { return nil }
        return URL(string: "\(base)/\(path)")
    }

    private static func applyAuth(to req: inout URLRequest, user: String, password: String) {
        guard !user.isEmpty || !password.isEmpty else { return }
        let raw = "\(user):\(password)"
        let encoded = Data(raw.utf8).base64EncodedString()
        req.setValue("Basic \(encoded)", forHTTPHeaderField: "Authorization")
    }
}
