import Foundation

// MARK: - Complete Port Additional Endpoints

extension PiliPlusAPIClient {
    // MARK: - Cheese (Classroom) Playback

    func fetchCheesePlayStream(epID: Int, cid: Int, qn: Int = 80) async throws -> PiliPlayStream {
        let raw = try await getData(
            "https://api.bilibili.com/pugv/player/web/playurl",
            query: ["ep_id": "\(epID)", "cid": "\(cid)", "qn": "\(qn)", "fnval": "1"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let durl = (d["durl"] as? [[String: Any]])?.first,
              let urlStr = durl["url"] as? String,
              let url = URL(string: PiliFormat.httpsURL(urlStr)) else {
            throw PiliAPIError.noPlayableStream
        }
        return PiliPlayStream(
            url: url,
            quality: d["quality"] as? Int ?? qn,
            qualityLabel: "\(d["quality"] as? Int ?? qn)P",
            availableQualities: [PiliQualityOption(qn: qn, label: "\(qn)P")],
            headers: ["Referer": Self.referer, "User-Agent": Self.browserUserAgent],
            isLiveHLS: false
        )
    }

    // MARK: - Article List / BGM / Matches / Bubble

    func fetchArticleList(rlID: Int) async throws -> (name: String, articles: [PiliArticleListItem]) {
        let raw = try await getData(
            "https://api.bilibili.com/x/article/list/web/articles",
            query: ["id": "\(rlID)"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any] else { throw PiliAPIError.decodeFailed }
        let listInfo = d["list"] as? [String: Any]
        let author = d["author"] as? [String: Any]
        let items = (d["articles"] as? [[String: Any]] ?? []).compactMap { a -> PiliArticleListItem? in
            guard let id = a["id"] as? Int else { return nil }
            let imgs = a["image_urls"] as? [String] ?? []
            let stats = a["stats"] as? [String: Any]
            return PiliArticleListItem(
                cvID: id,
                title: (a["title"] as? String) ?? "",
                summary: (a["summary"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL(imgs.first ?? ""),
                authorName: (author?["name"] as? String) ?? "",
                viewCount: stats?["view"] as? Int ?? 0,
                likeCount: stats?["like"] as? Int ?? 0
            )
        }
        return ((listInfo?["name"] as? String) ?? "专栏文集", items)
    }

    func fetchBGMDetail(musicID: String) async throws -> PiliBGMDetail {
        let raw = try await getData(
            "https://api.bilibili.com/x/copyright-music-publicity/bgm/detail",
            query: ["music_id": musicID],
            includeAuth: true
        )
        guard let d = raw as? [String: Any] else { throw PiliAPIError.decodeFailed }
        return PiliBGMDetail(
            musicID: musicID,
            title: (d["music_title"] as? String) ?? musicID,
            musicians: (d["musicians"] as? String) ?? "",
            coverURL: PiliFormat.httpsURL((d["mv_cover"] as? String) ?? ""),
            musicRank: (d["music_rank"] as? String) ?? "",
            jumpURL: PiliFormat.httpsURL((d["mv_url"] as? String) ?? ""),
            wishCount: d["wish_count"] as? Int ?? 0,
            wished: (d["wish_status"] as? Int ?? 0) == 1
        )
    }

    func fetchBGMRecommendVideos(musicID: String) async throws -> [PiliVideoItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/copyright-music-publicity/bgm/recommend_list",
            query: ["music_id": musicID],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else { return [] }
        return list.compactMap(Self.parseArchiveVideo)
    }

    func updateBGMWish(musicID: String, wish: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/copyright-music-publicity/bgm/wish/update",
            form: ["music_id": musicID, "state": wish ? "1" : "2"],
            requireLogin: true
        )
    }

    func fetchEsportsMatches(page: Int = 1) async throws -> [PiliMatchItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/esports/collection/home",
            query: ["pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else { return [] }
        return list.compactMap { row in
            guard let id = row["id"] as? Int else { return nil }
            let season = row["season"] as? [String: Any]
            let home = row["home_team"] as? [String: Any]
            let away = row["away_team"] as? [String: Any]
            let status = row["contest_status"] as? Int ?? 0
            return PiliMatchItem(
                contestID: id,
                gameName: (row["game_name"] as? String) ?? "电竞赛事",
                seasonTitle: (season?["title"] as? String) ?? (row["game_stage"] as? String) ?? "",
                homeTeam: (home?["title"] as? String) ?? "主队",
                homeLogo: PiliFormat.httpsURL((home?["logo"] as? String) ?? ""),
                homeScore: row["home_score"] as? Int ?? 0,
                awayTeam: (away?["title"] as? String) ?? "客队",
                awayLogo: PiliFormat.httpsURL((away?["logo"] as? String) ?? ""),
                awayScore: row["away_score"] as? Int ?? 0,
                statusText: status == 2 ? "进行中" : (status == 3 ? "已结束" : "未开始"),
                liveRoomID: row["live_room"] as? Int ?? 0,
                startTime: row["stime"] as? TimeInterval ?? 0
            )
        }
    }

    func fetchBubbleFeed(page: Int = 1) async throws -> [PiliBubbleItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/tribee/v1/dyn/all",
            query: ["page_num": "\(page)", "page_size": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else { return [] }
        return list.compactMap { row in
            let id = (row["id_str"] as? String) ?? "\(row["id"] as? Int ?? UUID().hashValue)"
            let author = row["author"] as? [String: Any]
            let tribee = row["tribee"] as? [String: Any]
            let imgs = (row["pics"] as? [[String: Any]] ?? []).compactMap { ($0["url"] as? String).map { PiliFormat.httpsURL($0) } }
            return PiliBubbleItem(
                id: id,
                tribeeName: (tribee?["name"] as? String) ?? "圈子",
                authorName: (author?["name"] as? String) ?? "成员",
                authorFace: PiliFormat.httpsURL((author?["face"] as? String) ?? ""),
                title: (row["title"] as? String) ?? "",
                content: (row["content"] as? String) ?? "",
                images: imgs,
                likeCount: row["like_count"] as? Int ?? 0,
                commentCount: row["reply_count"] as? Int ?? 0
            )
        }
    }

    // MARK: - SponsorBlock Submit

    func submitSponsorSegment(
        bvid: String,
        cid: Int,
        startTime: Double,
        endTime: Double,
        category: PiliSponsorCategory,
        server: String
    ) async throws {
        guard !bvid.isEmpty, endTime > startTime else { throw PiliAPIError.decodeFailed }
        let base = server.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        guard let url = URL(string: "\(base)/api/skipSegments") else { throw PiliAPIError.invalidURL }
        let body: [String: Any] = [
            "videoID": bvid,
            "cid": "\(cid)",
            "userID": "piliplus_ios_\(credentials.dedeUserID.isEmpty ? "guest" : credentials.dedeUserID)",
            "segments": [[
                "segment": [startTime, endTime],
                "category": category.rawValue,
                "actionType": "skip",
            ]],
        ]
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (_, resp) = try await session.data(for: req)
        if let http = resp as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
            throw PiliAPIError.server(code: http.statusCode, message: "SponsorBlock 提交失败 (HTTP \(http.statusCode))")
        }
    }

    // MARK: - Reply Images, Dialog Chain & Anti-Fraud Shadow-Ban Check

    func uploadReplyImage(data: Data) async throws -> PiliReplyPicture {
        let root = try await multipartUpload(
            "https://api.bilibili.com/x/dynamic/feed/draw/upload_bfs",
            fileField: "file_up",
            filename: "reply_\(Int(Date().timeIntervalSince1970)).jpg",
            mimeType: "image/jpeg",
            fileData: data,
            fields: ["biz": "reply", "category": "daily", "csrf": credentials.biliJct]
        )
        guard let d = root["data"] as? [String: Any],
              let url = d["image_url"] as? String else {
            throw PiliAPIError.decodeFailed
        }
        return PiliReplyPicture(
            imgSrc: PiliFormat.httpsURL(url),
            imgWidth: d["image_width"] as? Int ?? 0,
            imgHeight: d["image_height"] as? Int ?? 0
        )
    }

    func postReplyWithPictures(
        oid: Int64,
        type: Int = 1,
        message: String,
        pictures: [PiliReplyPicture] = [],
        root: Int64? = nil,
        parent: Int64? = nil
    ) async throws -> Int64 {
        var form: [String: String] = ["type": "\(type)", "oid": "\(oid)", "message": message]
        if let root { form["root"] = "\(root)" }
        if let parent { form["parent"] = "\(parent)" }
        if !pictures.isEmpty {
            let arr = pictures.map { ["img_src": $0.imgSrc, "img_width": $0.imgWidth, "img_height": $0.imgHeight] as [String: Any] }
            if let data = try? JSONSerialization.data(withJSONObject: arr),
               let jsonStr = String(data: data, encoding: .utf8) {
                form["pictures"] = jsonStr
            }
        }
        let resp = try await postForm("https://api.bilibili.com/x/v2/reply/add", form: form, requireLogin: true)
        let d = resp["data"] as? [String: Any]
        return (d?["rpid"] as? Int64) ?? Int64(d?["rpid"] as? Int ?? 0)
    }

    func fetchReplyDialog(oid: Int64, type: Int = 1, root: Int64, dialog: Int64) async throws -> [PiliReplyItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/v2/reply/dialog/cursor",
            query: ["oid": "\(oid)", "type": "\(type)", "root": "\(root)", "dialog": "\(dialog)", "size": "30"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let replies = d["replies"] as? [[String: Any]] else { return [] }
        return replies.compactMap(Self.parseReply)
    }

    func checkReplyShadowBan(oid: Int64, type: Int = 1, rpid: Int64) async -> String {
        do {
            let raw = try await getData(
                "https://api.bilibili.com/x/v2/reply/reply",
                query: ["oid": "\(oid)", "type": "\(type)", "root": "\(rpid)", "pn": "1", "ps": "5"],
                includeAuth: false
            )
            if let d = raw as? [String: Any], d["root"] != nil {
                return "正常可见（未拦截）"
            }
            // Fallback check in top pages without auth
            for pn in 1...3 {
                let pageRaw = try await getData(
                    "https://api.bilibili.com/x/v2/reply",
                    query: ["oid": "\(oid)", "type": "\(type)", "pn": "\(pn)", "ps": "20", "sort": "0"],
                    includeAuth: false
                )
                if let pageDict = pageRaw as? [String: Any],
                   let replies = pageDict["replies"] as? [[String: Any]],
                   replies.contains(where: { (($0["rpid"] as? Int64) ?? Int64($0["rpid"] as? Int ?? 0)) == rpid }) {
                    return "正常可见（已公开展示）"
                }
            }
            return "可能被阿瓦隆折叠或仅自己可见"
        } catch {
            return "评论可能已被屏蔽或删除（\(error.localizedDescription)）"
        }
    }

    // MARK: - Complete UP Space Tabs (Audio / Cheese / Comic / Guard / Shop / Public Favs)

    func fetchUserSpaceAudio(mid: Int, page: Int = 1) async throws -> [PiliAudioTrack] {
        let raw = try await getData(
            "https://api.bilibili.com/audio/music-service/web/song/upper",
            query: ["uid": "\(mid)", "pn": "\(page)", "ps": "20", "order": "1"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let data = d["data"] as? [[String: Any]] else { return [] }
        return data.compactMap { s in
            guard let id = s["id"] as? Int else { return nil }
            return PiliAudioTrack(
                sid: id,
                title: (s["title"] as? String) ?? "",
                author: (s["author"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((s["cover"] as? String) ?? ""),
                streamURL: "",
                duration: s["duration"] as? Int ?? 0,
                intro: (s["intro"] as? String) ?? ""
            )
        }
    }

    func fetchUserSpaceCheese(mid: Int, page: Int = 1) async throws -> [PiliSubscriptionItem] {
        let raw = try await getData(
            "https://api.bilibili.com/pugv/app/web/season/page",
            query: ["mid": "\(mid)", "pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let items = d["items"] as? [[String: Any]] else { return [] }
        return items.compactMap { s in
            guard let sid = s["season_id"] as? Int else { return nil }
            return PiliSubscriptionItem(
                seasonID: sid,
                title: (s["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((s["cover"] as? String) ?? ""),
                upperName: (s["subtitle"] as? String) ?? "",
                upperMid: mid,
                mediaCount: s["ep_count"] as? Int ?? 0
            )
        }
    }

    func fetchUserSpaceComic(mid: Int, page: Int = 1) async throws -> [PiliComicItem] {
        let raw = try await getData(
            "https://app.bilibili.com/x/v2/space/comic",
            query: ["vmid": "\(mid)", "pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["item"] as? [[String: Any]] else { return [] }
        return list.compactMap { c in
            let id = Int((c["param"] as? String) ?? "") ?? (c["id"] as? Int ?? 0)
            guard id > 0 else { return nil }
            return PiliComicItem(
                comicID: id,
                title: (c["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((c["cover"] as? String) ?? ""),
                styles: (c["styles"] as? String) ?? "",
                lastShortTitle: (c["last_short_title"] as? String) ?? ""
            )
        }
    }

    func fetchUserSpaceGuard(mid: Int) async throws -> [PiliGuardMember] {
        let raw = try await getData(
            "https://api.live.bilibili.com/xlive/app-ucenter/v1/guard/MainGuardCardAll",
            query: ["ruid": "\(mid)"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else { return [] }
        return list.compactMap { g in
            guard let uid = g["uid"] as? Int else { return nil }
            let medal = g["medal_info"] as? [String: Any]
            return PiliGuardMember(
                uid: uid,
                username: (g["username"] as? String) ?? "",
                face: PiliFormat.httpsURL((g["face"] as? String) ?? ""),
                guardLevel: g["guard_level"] as? Int ?? 3,
                medalName: (medal?["medal_name"] as? String) ?? "",
                medalLevel: medal?["medal_level"] as? Int ?? 0
            )
        }
    }

    func fetchUserSpaceShop(mid: Int, page: Int = 1) async throws -> [PiliShopItem] {
        let raw = try await getData(
            "https://mall.bilibili.com/community-hub/small_shop/feed/tab/item",
            query: ["up_mid": "\(mid)", "pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["items"] as? [[String: Any]] else { return [] }
        return list.compactMap { row in
            guard let id = row["item_id"] as? Int else { return nil }
            return PiliShopItem(
                itemID: id,
                title: (row["title"] as? String) ?? "",
                priceDesc: (row["price_desc"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((row["cover"] as? String) ?? ""),
                jumpURL: PiliFormat.httpsURL((row["jump_url"] as? String) ?? "")
            )
        }
    }

    // MARK: - Profile Avatar, Space Privacy & Whisper Complete

    func uploadUserAvatar(data: Data) async throws {
        _ = try await multipartUpload(
            "https://api.bilibili.com/x/member/web/face/update",
            fileField: "dopost",
            filename: "avatar.jpg",
            mimeType: "image/jpeg",
            fileData: data,
            fields: ["csrf": credentials.biliJct]
        )
    }

    func fetchSpacePrivacySettings() async throws -> PiliSpacePrivacyConfig {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let raw = try await getData(
            "https://space.bilibili.com/ajax/settings/getSettings",
            query: ["mid": credentials.dedeUserID],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let privacy = d["privacy"] as? [String: Any] else {
            return PiliSpacePrivacyConfig()
        }
        return PiliSpacePrivacyConfig(
            disableShowSchool: (privacy["show_nft_switch"] as? Int ?? 1) == 0,
            disableShowFollowList: (privacy["groups_privacy"] as? Int ?? 1) == 0,
            disableShowFavInfo: (privacy["fav_video"] as? Int ?? 1) == 0,
            disableShowBangumi: (privacy["bangumi"] as? Int ?? 1) == 0,
            disableShowRecentCoins: (privacy["coins_video"] as? Int ?? 1) == 0,
            disableShowRecentThumbs: (privacy["likes_video"] as? Int ?? 1) == 0,
            disableShowPlayedGame: (privacy["played_game"] as? Int ?? 1) == 0
        )
    }

    func updateSpacePrivacySetting(field: String, visible: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/space/privacy/modify",
            form: ["field": field, "value": visible ? "1" : "0"],
            requireLogin: true
        )
    }

    func fetchUnfollowedWhisperSessions() async throws -> [PiliWhisperSession] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let raw = try await getData(
            "https://api.vc.bilibili.com/session_svr/v1/session_svr/get_sessions",
            query: ["session_type": "1", "unfollow_fold": "1", "sort_rule": "2", "build": "0", "mobi_app": "web"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["session_list"] as? [[String: Any]] else { return [] }
        return list.compactMap { s in
            guard let tid = s["talker_id"] as? Int64 ?? (s["talker_id"] as? Int).map(Int64.init) else { return nil }
            let lastMsg = s["last_msg"] as? [String: Any]
            let accountInfo = s["account_info"] as? [String: Any]
            return PiliWhisperSession(
                talkerID: tid,
                sessionType: s["session_type"] as? Int ?? 1,
                talkerName: (accountInfo?["name"] as? String) ?? "陌生人 UID \(tid)",
                talkerAvatar: PiliFormat.httpsURL((accountInfo?["pic_url"] as? String) ?? ""),
                lastMessagePreview: "[未关注人消息]",
                lastTimeSeconds: Double((lastMsg?["timestamp"] as? Int64) ?? 0),
                unreadCount: s["unread_count"] as? Int ?? 0,
                isTop: false,
                isDoNotDisturb: (s["is_dnd"] as? Int ?? 0) == 1
            )
        }
    }

    func uploadAndSendWhisperImage(receiverID: Int64, imageData: Data) async throws {
        let upload = try await uploadDynamicImage(data: imageData)
        let obj: [String: Any] = [
            "url": upload.imageURL,
            "width": upload.width,
            "height": upload.height,
            "imageType": "jpeg",
            "original": 1,
            "size": upload.sizeKB,
        ]
        guard let jsonData = try? JSONSerialization.data(withJSONObject: obj),
              let jsonStr = String(data: jsonData, encoding: .utf8) else { return }
        try await sendWhisperMessage(receiverID: receiverID, msgType: 2, contentJSONString: jsonStr)
    }

    func fetchAllBlacklistedUIDs() async -> Set<Int> {
        guard credentials.isLoggedIn else { return [] }
        let users = (try? await fetchBlacklist(page: 1)) ?? []
        return Set(users.map(\.mid))
    }
}
