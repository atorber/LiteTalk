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
        server: String,
        customUserID: String = ""
    ) async throws {
        guard !bvid.isEmpty, endTime > startTime else { throw PiliAPIError.decodeFailed }
        let base = server.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        guard let url = URL(string: "\(base)/api/skipSegments") else { throw PiliAPIError.invalidURL }
        let uid = customUserID.trimmingCharacters(in: .whitespacesAndNewlines)
        let effectiveUser = uid.isEmpty ? "piliplus_ios_\(credentials.dedeUserID.isEmpty ? "guest" : credentials.dedeUserID)" : uid
        let body: [String: Any] = [
            "videoID": bvid,
            "cid": "\(cid)",
            "userID": effectiveUser,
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

    func reportSponsorSegmentViewed(uuid: String, server: String) async {
        guard !uuid.isEmpty else { return }
        let base = server.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        guard let url = URL(string: "\(base)/api/viewedVideoTime") else { return }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: ["UUID": uuid])
        _ = try? await session.data(for: req)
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

    func uploadBiliWebImage(data: Data, bucket: String = "im", dir: String = "im") async throws -> PiliUploadedImageInfo {
        let root = try await multipartUpload(
            "https://api.bilibili.com/x/upload/web/image",
            fileField: "file",
            filename: "upload_\(Int(Date().timeIntervalSince1970)).jpg",
            mimeType: "image/jpeg",
            fileData: data,
            fields: [
                "bucket": bucket,
                "dir": dir,
                "csrf": credentials.biliJct,
            ]
        )
        guard let d = root["data"] as? [String: Any],
              let location = (d["location"] as? String) ?? (d["image_url"] as? String),
              !location.isEmpty else {
            throw PiliAPIError.decodeFailed
        }
        return PiliUploadedImageInfo(
            imageURL: PiliFormat.httpsURL(location),
            imageWidth: d["image_width"] as? Int ?? 0,
            imageHeight: d["image_height"] as? Int ?? 0,
            imageType: (d["image_type"] as? String) ?? "jpeg",
            sizeKB: (d["size"] as? Double) ?? Double(data.count) / 1024.0
        )
    }

    func uploadAndSendWhisperImage(receiverID: Int64, imageData: Data) async throws {
        var obj: [String: Any]
        if let uploaded = try? await uploadBiliWebImage(data: imageData, bucket: "im", dir: "im") {
            obj = [
                "url": uploaded.imageURL,
                "width": uploaded.imageWidth,
                "height": uploaded.imageHeight,
                "imageType": uploaded.imageType,
                "original": 1,
                "size": uploaded.sizeKB,
            ]
        } else {
            let upload = try await uploadDynamicImage(data: imageData)
            obj = [
                "url": upload.imageURL,
                "width": upload.width,
                "height": upload.height,
                "imageType": "jpeg",
                "original": 1,
                "size": upload.sizeKB,
            ]
        }
        guard let jsonData = try? JSONSerialization.data(withJSONObject: obj),
              let jsonStr = String(data: jsonData, encoding: .utf8) else { return }
        try await sendWhisperMessage(receiverID: receiverID, msgType: 2, contentJSONString: jsonStr)
    }

    func fetchAllBlacklistedUIDs() async -> Set<Int> {
        guard credentials.isLoggedIn else { return [] }
        let users = (try? await fetchBlacklist(page: 1)) ?? []
        return Set(users.map(\.mid))
    }

    // MARK: - Live Emote Groups & Live Fav Area Tags

    func fetchLiveEmoteGroups(roomID: Int) async -> [PiliLiveEmoteGroup] {
        guard let raw = try? await getData(
            "https://api.live.bilibili.com/xlive/web-ucenter/v2/emoticon/GetEmoticons",
            query: ["platform": "pc", "room_id": "\(roomID)"],
            includeAuth: true
        ),
        let d = raw as? [String: Any],
        let dataList = d["data"] as? [[String: Any]] else {
            return []
        }
        return dataList.compactMap { pkg in
            let pkgID = pkg["pkg_id"] as? Int ?? UUID().hashValue
            let pkgName = (pkg["pkg_name"] as? String) ?? "表情"
            let pkgPic = PiliFormat.httpsURL((pkg["current_cover"] as? String) ?? "")
            let pkgType = pkg["pkg_type"] as? Int ?? 0
            let emos = (pkg["emoticons"] as? [[String: Any]] ?? []).compactMap { emo -> PiliLiveEmoteEntry? in
                let unique = (emo["emoticon_unique"] as? String) ?? ""
                let emoji = (emo["emoji"] as? String) ?? ""
                let url = PiliFormat.httpsURL((emo["url"] as? String) ?? "")
                guard !url.isEmpty || !emoji.isEmpty else { return nil }
                return PiliLiveEmoteEntry(
                    emoji: emoji,
                    emoticonUnique: unique.isEmpty ? emoji : unique,
                    url: url,
                    isRoomEmote: pkgType != 3
                )
            }
            guard !emos.isEmpty else { return nil }
            return PiliLiveEmoteGroup(pkgID: pkgID, pkgName: pkgName, pkgPic: pkgPic, emotes: emos)
        }
    }

    func fetchLiveFavTags() async throws -> [PiliLiveSubArea] {
        guard credentials.isLoggedIn else { return [] }
        let signed = Self.appSign([
            "access_key": credentials.accessKey,
            "actionKey": "appkey",
            "build": "8430300",
            "channel": "master",
            "version": "8.43.0",
            "c_locale": "zh_CN",
            "device": "android",
            "disable_rcmd": "0",
            "mobi_app": "android",
            "platform": "android",
            "s_locale": "zh_CN",
        ])
        let raw = try await getData(
            "https://api.live.bilibili.com/xlive/app-interface/v2/second/get_fav_tag",
            query: signed,
            includeAuth: true
        )
        guard let d = raw as? [String: Any], let tags = d["tags"] as? [[String: Any]] else { return [] }
        return tags.compactMap { row in
            guard let id = row["id"] as? Int else { return nil }
            return PiliLiveSubArea(
                areaID: id,
                parentID: row["parent_id"] as? Int ?? 0,
                name: (row["name"] as? String) ?? "分区",
                parentName: (row["parent_name"] as? String) ?? "",
                pic: PiliFormat.httpsURL((row["pic"] as? String) ?? "")
            )
        }
    }

    func setLiveFavTags(ids: [Int]) async throws {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let signed = Self.appSign([
            "access_key": credentials.accessKey,
            "ids": ids.map(String.init).joined(separator: ","),
            "actionKey": "appkey",
            "build": "8430300",
            "channel": "master",
            "version": "8.43.0",
            "c_locale": "zh_CN",
            "device": "android",
            "disable_rcmd": "0",
            "mobi_app": "android",
            "platform": "android",
            "s_locale": "zh_CN",
        ])
        _ = try await postForm(
            "https://api.live.bilibili.com/xlive/app-interface/v2/second/set_fav_tag",
            form: signed,
            requireLogin: true
        )
    }

    // MARK: - Dynamic Reserve Update/Info & Vote Update/Followees

    func updateDynamicReserve(sid: Int, title: String, livePlanStartTime: Int, subType: Int = 0) async throws -> Int {
        let root = try await postForm(
            "https://api.bilibili.com/x/new-reserve/up/reserve/update",
            form: [
                "type": "2",
                "sub_type": "\(subType)",
                "from": "1",
                "id": "\(sid)",
                "title": title,
                "live_plan_start_time": "\(livePlanStartTime)",
            ],
            requireLogin: true
        )
        return ((root["data"] as? [String: Any])?["sid"] as? Int) ?? sid
    }

    func fetchDynamicReserveInfo(sid: Int) async throws -> PiliDynamicReserveInfo {
        let raw = try await getData(
            "https://api.bilibili.com/x/new-reserve/up/reserve/info",
            query: ["from": "1", "id": "\(sid)", "web_location": "333.1365"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any] else { throw PiliAPIError.decodeFailed }
        return PiliDynamicReserveInfo(
            sid: d["sid"] as? Int ?? sid,
            title: (d["title"] as? String) ?? "预约活动",
            desc: (d["desc_text_1"] as? String) ?? (d["sub_title"] as? String) ?? "",
            total: d["total"] as? Int ?? 0,
            livePlanStartTime: d["live_plan_start_time"] as? TimeInterval ?? 0,
            isFollow: (d["is_follow"] as? Int ?? 0) == 1
        )
    }

    func updateDynamicVote(voteID: Int, title: String, desc: String = "", type: Int = 0, choiceCnt: Int = 1, duration: Int = 604800, options: [String]) async throws -> Int {
        let opts: [[String: Any]] = options.enumerated().map { idx, text in
            ["opt_idx": idx + 1, "opt_desc": text]
        }
        let voteInfo: [String: Any] = [
            "vote_id": voteID,
            "title": title,
            "desc": desc,
            "type": type,
            "choice_cnt": max(1, choiceCnt),
            "duration": duration,
            "options": opts,
        ]
        let root = try await postJSON(
            "https://api.bilibili.com/x/vote/update",
            body: ["vote_info": voteInfo],
            requireLogin: true
        )
        return ((root["data"] as? [String: Any])?["vote_id"] as? Int) ?? voteID
    }

    func fetchFolloweeVotes(voteID: Int) async throws -> [PiliFolloweeVoteItem] {
        let raw = try await getData(
            "https://api.vc.bilibili.com/vote_svr/v1/vote_svr/followee_votes",
            query: ["vote_id": "\(voteID)"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["votes"] as? [[String: Any]] else { return [] }
        return list.compactMap { row in
            guard let uid = row["uid"] as? Int else { return nil }
            let info = row["user_info"] as? [String: Any]
            return PiliFolloweeVoteItem(
                uid: uid,
                uname: (info?["name"] as? String) ?? "用户 \(uid)",
                face: PiliFormat.httpsURL((info?["face"] as? String) ?? ""),
                optionDesc: (row["vote_desc"] as? String) ?? "第 \((row["vote_idx"] as? Int ?? 0) + 1) 项",
                voteIndex: row["vote_idx"] as? Int ?? 0
            )
        }
    }

    // MARK: - Bilibili Cloud Notes (/x/note/*)

    func fetchArchivePublicNotes(aid: Int, page: Int = 1) async throws -> [PiliCloudNoteItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/note/publish/list/archive",
            query: ["oid": "\(aid)", "oid_type": "0", "pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any], let list = d["list"] as? [[String: Any]] else { return [] }
        return list.map { Self.parseCloudNote($0, defaultAid: aid, published: true) }
    }

    func fetchMyCloudNotes(page: Int = 1) async throws -> [PiliCloudNoteItem] {
        guard credentials.isLoggedIn else { return [] }
        let raw = try await getData(
            "https://api.bilibili.com/x/note/list",
            query: ["pn": "\(page)", "ps": "20", "csrf": credentials.biliJct],
            includeAuth: true
        )
        guard let d = raw as? [String: Any], let list = d["list"] as? [[String: Any]] else { return [] }
        return list.map { Self.parseCloudNote($0, defaultAid: 0, published: false) }
    }

    private static func parseCloudNote(_ row: [String: Any], defaultAid: Int, published: Bool) -> PiliCloudNoteItem {
        let author = row["author"] as? [String: Any]
        let noteID = row["note_id"] as? Int ?? (Int("\(row["note_id"] ?? 0)") ?? 0)
        let cvid = row["cvid"] as? Int ?? 0
        let arc = row["arc"] as? [String: Any]
        let oid = (row["oid"] as? Int) ?? (arc?["aid"] as? Int) ?? defaultAid
        return PiliCloudNoteItem(
            noteID: noteID,
            cvid: cvid,
            aid: oid,
            title: (row["title"] as? String) ?? "视频笔记",
            summary: (row["summary"] as? String) ?? "",
            contentText: (row["summary"] as? String) ?? "",
            authorName: (author?["name"] as? String) ?? "我",
            authorFace: PiliFormat.httpsURL((author?["face"] as? String) ?? ""),
            pubTime: row["pubtime"] as? TimeInterval ?? (row["mtime"] as? TimeInterval ?? 0),
            isPublished: published || cvid > 0
        )
    }

    func saveCloudNote(aid: Int, title: String, content: String, noteID: Int? = nil, publish: Bool = false) async throws -> Int {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let delta: [[String: Any]] = [["insert": content + "\n"]]
        let deltaData = (try? JSONSerialization.data(withJSONObject: delta)) ?? Data("[{\"insert\":\"\"}]".utf8)
        let deltaStr = String(data: deltaData, encoding: .utf8) ?? "[{\"insert\":\"\"}]"
        var form: [String: String] = [
            "oid": "\(aid)",
            "oid_type": "0",
            "title": title,
            "summary": String(content.prefix(120)),
            "content": deltaStr,
            "cls": "1",
            "from": "archive",
            "publish": publish ? "1" : "0",
        ]
        if let noteID, noteID > 0 {
            form["note_id"] = "\(noteID)"
        }
        let root = try await postForm("https://api.bilibili.com/x/note/add", form: form, requireLogin: true)
        return ((root["data"] as? [String: Any])?["note_id"] as? Int) ?? (noteID ?? 0)
    }

    func deleteCloudNote(noteIDs: [Int], isPublish: Bool = false) async throws {
        guard !noteIDs.isEmpty else { return }
        let joined = noteIDs.map(String.init).joined(separator: ",")
        let url = isPublish ? "https://api.bilibili.com/x/note/publish/del" : "https://api.bilibili.com/x/note/del"
        _ = try await postForm(url, form: [isPublish ? "cvids" : "note_ids": joined], requireLogin: true)
    }

    // MARK: - Message Feed Delete, SysMsg Delete & Notice State

    func deleteMsgFeedItem(tp: Int, id: Int64) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/msgfeed/del",
            form: [
                "tp": "\(tp)",
                "id": "\(id)",
                "build": "0",
                "mobi_app": "web",
                "csrf_token": credentials.biliJct,
            ],
            requireLogin: true
        )
    }

    func deleteSystemMessage(id: Int64) async throws {
        _ = try await postJSON(
            "https://message.bilibili.com/x/sys-msg/del_notify_list",
            query: ["mobi_app": "android"],
            body: [
                "csrf": credentials.biliJct,
                "ids": [id],
                "station_ids": [] as [Int],
                "type": 4,
                "mobi_app": "android",
            ],
            requireLogin: true
        )
    }

    func setMsgFeedNotice(id: Int64, noticeState: Int) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/msgfeed/notice",
            form: [
                "mobi_app": "web",
                "platform": "web",
                "tp": "0",
                "id": "\(id)",
                "notice_state": "\(noticeState)",
                "build": "0",
                "csrf_token": credentials.biliJct,
            ],
            requireLogin: true
        )
    }

    // MARK: - Member Space Opus, Reserve & Overview

    func fetchMemberOpus(mid: Int, page: Int = 1, offset: String = "") async throws -> (items: [PiliMemberOpusItem], nextOffset: String, hasMore: Bool) {
        let query = await signWBI([
            "host_mid": "\(mid)",
            "page": "\(page)",
            "offset": offset,
            "type": "all",
            "web_location": "333.1387",
        ])
        let raw = try await getData(
            "https://api.bilibili.com/x/polymer/web-dynamic/v1/opus/feed/space",
            query: query,
            includeAuth: true
        )
        guard let d = raw as? [String: Any] else { return ([], "", false) }
        let itemsRaw = d["items"] as? [[String: Any]] ?? []
        let items = itemsRaw.compactMap { row -> PiliMemberOpusItem? in
            guard let id = row["opus_id"] as? String else { return nil }
            let cover = row["cover"] as? [String: Any]
            let stat = row["stat"] as? [String: Any]
            let likes = stat?["like"] as? Int ?? 0
            return PiliMemberOpusItem(
                opusID: id,
                title: (row["content"] as? String) ?? "图文动态",
                summary: (row["jump_url"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((cover?["url"] as? String) ?? ""),
                statText: "\(likes) 赞",
                pubTimeText: (row["pub_time"] as? String) ?? ""
            )
        }
        let nextOff = (d["offset"] as? String) ?? ""
        let hasMore = d["has_more"] as? Bool ?? false
        return (items, nextOff, hasMore)
    }

    func toggleSpaceReserve(sid: Int, isFollow: Bool) async throws {
        let url = isFollow ? "https://api.bilibili.com/x/space/reserve/cancel" : "https://api.bilibili.com/x/space/reserve"
        _ = try await postForm(url, form: ["sid": "\(sid)"], requireLogin: true)
    }

    func fetchMemberSpaceOverview(mid: Int) async -> PiliMemberSpaceOverview {
        async let topRaw = try? getData("https://api.bilibili.com/x/space/top/arc", query: ["vmid": "\(mid)"], includeAuth: true)
        async let reserveRaw = try? getData("https://api.bilibili.com/x/space/reservation", query: ["vmid": "\(mid)"], includeAuth: true)
        async let liveRaw = try? getData("https://api.live.bilibili.com/room/v1/Room/getRoomInfoOld", query: ["mid": "\(mid)"], includeAuth: true)
        async let vidsRaw = try? fetchUserVideosSorted(mid: mid, order: "pubdate", page: 1)

        var topVideo: PiliVideoItem?
        if let tv = await topRaw as? [String: Any], let parsed = Self.parseArchiveVideo(tv) {
            topVideo = parsed
        }
        var reserves: [PiliSpaceReserveCard] = []
        if let list = await reserveRaw as? [[String: Any]] {
            reserves = list.compactMap { row in
                guard let sid = row["sid"] as? Int else { return nil }
                return PiliSpaceReserveCard(
                    sid: sid,
                    title: (row["name"] as? String) ?? "预约活动",
                    startText: (row["desc_text_1"] as? String) ?? "",
                    total: row["total"] as? Int ?? 0,
                    isFollow: (row["is_follow"] as? Int ?? 0) == 1
                )
            }
        }
        var liveRoomID = 0
        var liveTitle = ""
        if let lr = await liveRaw as? [String: Any], (lr["liveStatus"] as? Int ?? 0) == 1 {
            liveRoomID = lr["roomid"] as? Int ?? 0
            liveTitle = (lr["title"] as? String) ?? "正在直播"
        }
        let featured = (await vidsRaw) ?? []
        let storyCount = featured.filter { $0.durationSeconds > 0 && $0.durationSeconds <= 180 }.count
        return PiliMemberSpaceOverview(
            topVideo: topVideo,
            liveRoomID: liveRoomID,
            liveTitle: liveTitle,
            reserves: reserves,
            featuredVideos: Array(featured.prefix(6)),
            storyCount: storyCount
        )
    }

    // MARK: - Fav Article/Pugv/Topic Actions & PGC Review Actions

    func toggleFavArticle(id: Int, add: Bool) async throws {
        let url = add ? "https://api.bilibili.com/x/article/favorites/add" : "https://api.bilibili.com/x/article/favorites/del"
        _ = try await postForm(url, form: ["id": "\(id)"], requireLogin: true)
    }

    func toggleFavPugv(seasonID: Int, add: Bool) async throws {
        let url = add ? "https://api.bilibili.com/pugv/app/web/favorite/add" : "https://api.bilibili.com/pugv/app/web/favorite/del"
        _ = try await postForm(url, form: ["season_id": "\(seasonID)"], requireLogin: true)
    }

    func toggleFavTopic(topicID: Int, add: Bool) async throws {
        let url = add ? "https://api.bilibili.com/x/topic/fav/sub/add" : "https://api.bilibili.com/x/topic/fav/sub/cancel"
        _ = try await postForm(url, form: ["topic_id": "\(topicID)"], requireLogin: true)
    }

    func toggleLikeTopic(topicID: Int, upMid: Int, like: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/topic/like",
            form: [
                "topic_id": "\(topicID)",
                "up_mid": "\(upMid)",
                "business": "topic",
                "action": like ? "like" : "cancel_like",
            ],
            requireLogin: true
        )
    }

    func dislikePGCReview(mediaID: Int, reviewID: Int) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/pgc/review/action/dislike",
            form: ["media_id": "\(mediaID)", "review_type": "2", "review_id": "\(reviewID)"],
            requireLogin: true
        )
    }

    func modifyPGCReview(mediaID: Int, reviewID: Int, score: Int, content: String) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/pgc/review/short/modify",
            form: ["media_id": "\(mediaID)", "review_id": "\(reviewID)", "score": "\(score)", "content": content],
            requireLogin: true
        )
    }

    func deletePGCReview(mediaID: Int, reviewID: Int) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/pgc/review/short/del",
            form: ["media_id": "\(mediaID)", "review_id": "\(reviewID)"],
            requireLogin: true
        )
    }

    // MARK: - Gaia Vgate, QR Confirm & Upstream Release Check

    func registerGaiaVgate(vVoucher: String) async throws -> PiliGaiaVgateChallenge {
        var form = ["v_voucher": vVoucher]
        var urlStr = "https://api.bilibili.com/x/gaia-vgate/v1/register"
        if credentials.isLoggedIn {
            urlStr += "?csrf=\(credentials.biliJct)"
            form["csrf"] = credentials.biliJct
        }
        let root = try await postForm(urlStr, form: form, requireLogin: false)
        guard let d = root["data"] as? [String: Any] else { throw PiliAPIError.decodeFailed }
        let geetest = d["geetest"] as? [String: Any]
        return PiliGaiaVgateChallenge(
            type: (d["type"] as? String) ?? "geetest",
            token: (d["token"] as? String) ?? "",
            gt: (geetest?["gt"] as? String) ?? "",
            challenge: (geetest?["challenge"] as? String) ?? "",
            vVoucher: vVoucher
        )
    }

    func validateGaiaVgate(token: String, challenge: String, validate: String, seccode: String) async throws -> String {
        var urlStr = "https://api.bilibili.com/x/gaia-vgate/v1/validate"
        if credentials.isLoggedIn { urlStr += "?csrf=\(credentials.biliJct)" }
        let root = try await postForm(
            urlStr,
            form: [
                "token": token,
                "challenge": challenge,
                "validate": validate,
                "seccode": seccode,
            ],
            requireLogin: false
        )
        guard let d = root["data"] as? [String: Any], (d["is_valid"] as? Int ?? 0) == 1 else {
            throw PiliAPIError.server(code: -1, message: "极验验证未通过")
        }
        return (d["grisk_id"] as? String) ?? ""
    }

    func confirmScannedQRCode(authCode: String) async throws {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        var form: [String: String] = [
            "auth_code": authCode,
            "scanning_type": "3",
        ]
        if !credentials.accessKey.isEmpty {
            form["access_key"] = credentials.accessKey
        }
        _ = try await postForm(
            "https://passport.bilibili.com/x/passport-tv-login/h5/qrcode/confirm",
            form: form,
            requireLogin: true
        )
    }

    func fetchUpstreamLatestRelease() async throws -> PiliUpstreamReleaseInfo {
        guard let url = URL(string: "https://api.github.com/repos/bggRGjQaUbCoE/PiliPlus/releases/latest") else {
            throw PiliAPIError.invalidURL
        }
        var req = URLRequest(url: url)
        req.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        let (data, _) = try await session.data(for: req)
        guard let d = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let tag = d["tag_name"] as? String else {
            throw PiliAPIError.decodeFailed
        }
        return PiliUpstreamReleaseInfo(
            tagName: tag,
            name: (d["name"] as? String) ?? tag,
            publishedAt: (d["published_at"] as? String) ?? "",
            htmlURL: (d["html_url"] as? String) ?? "https://github.com/bggRGjQaUbCoE/PiliPlus/releases",
            body: (d["body"] as? String) ?? ""
        )
    }
}
