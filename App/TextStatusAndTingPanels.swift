import AVFoundation
import CryptoKit
import SwiftUI

extension Notification.Name {
    static let xmOwnTextStatusDidChange = Notification.Name("xm.ownTextStatusDidChange")
}

@MainActor
struct TextStatusPanel: View {
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil

    private static var cachedIcons: [TextStatusIconPayload] = []

    @State private var currentOwnStatus: TextStatusSnapshotPayload?
    @State private var friendStatuses: [FriendTextStatusPayload] = []
    @State private var selectedFriendStatus: FriendTextStatusPayload?
    @State private var likedFriendStatusIds: Set<String> = []
    @State private var friendDetailNotice: String?

    @State private var icons: [TextStatusIconPayload] = []
    @State private var histories: [TextStatusRecordPayload] = []
    @State private var selectedIconId = "1010"
    @State private var draftText = ""
    @State private var activeStatusId: String?
    @State private var selectedHistoryItem: TextStatusRecordPayload?
    @State private var loading = false
    @State private var busy = false
    @State private var statusMessage: String?
    @State private var likedUsers: [TextStatusLikedUserPayload] = []
    @State private var loadingLikes = false
    @State private var showLikesDetail = false
    @State private var filterSameStatusOnly = false
    @State private var selectedBackgroundId = "text_state_default_image_2"
    @State private var draftPoiName = ""
    @State private var activePoiName = ""
    @State private var composerSelection: TextStatusIconPayload?
    @State private var showTopicPickerSheet = false
    @State private var pickerComposerSelection: TextStatusIconPayload?

    private static let backgroundPresets: [(id: String, name: String, color: Color)] = [
        ("text_state_default_image_1", "静谧蓝", Color(red: 0.24, green: 0.49, blue: 0.78)),
        ("text_state_default_image_2", "薄荷绿", Color(red: 0.12, green: 0.67, blue: 0.56)),
        ("text_state_default_image_3", "暖暮橙", Color(red: 0.90, green: 0.52, blue: 0.24)),
        ("text_state_default_image_4", "烟霞紫", Color(red: 0.56, green: 0.39, blue: 0.76)),
        ("text_state_default_image_5", "极简灰", Color(red: 0.36, green: 0.40, blue: 0.46)),
    ]

    private static let fallbackIcons: [TextStatusIconPayload] = [
        .init(iconId: "1010", label: "美滋滋", groupName: "心情"),
        .init(iconId: "1011", label: "裂开", groupName: "心情"),
        .init(iconId: "1012", label: "发呆", groupName: "心情"),
        .init(iconId: "1013", label: "数羊", groupName: "日常"),
        .init(iconId: "1021", label: "搬砖中", groupName: "工作"),
        .init(iconId: "1032", label: "喝咖啡", groupName: "活动"),
        .init(iconId: "1045", label: "摸鱼", groupName: "日常"),
        .init(iconId: "1050", label: "听歌", groupName: "休闲"),
        .init(iconId: "1060", label: "学习", groupName: "学习"),
        .init(iconId: "1070", label: "睡觉", groupName: "日常"),
        .init(iconId: "1080", label: "喝奶茶", groupName: "日常"),
        .init(iconId: "1090", label: "换铃声", groupName: "休闲"),
    ]

    private struct MonthBucket: Identifiable {
        var id: String { "\(year)-\(month)" }
        let year: Int
        let month: Int
        let topLabel: String
        let entries: [(day: Int, item: TextStatusRecordPayload)]
    }

    private struct YearBucket: Identifiable {
        var id: Int { year }
        let year: Int
        let months: [MonthBucket]
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                if ownStatusToShow != nil {
                    currentStatusCard
                } else {
                    topicGridCard(onSelect: { icon in
                        selectedIconId = icon.iconId
                        composerSelection = icon
                    })
                }
                friendsStatusSection

                if let statusMessage {
                    Text(statusMessage)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }

                VStack(alignment: .leading, spacing: 12) {
                    Text(AppLanguage.text("我的状态"))
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.secondary)
                        .padding(.horizontal, 4)

                    if loading && histories.isEmpty {
                        HStack {
                            Spacer()
                            ProgressView(AppLanguage.text("正在读取状态历史…"))
                            Spacer()
                        }
                        .padding(.vertical, 24)
                    } else if histories.isEmpty {
                        Text(AppLanguage.text("暂无历史状态记录"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, alignment: .center)
                            .padding(.vertical, 28)
                            .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    } else {
                        let currentYear = Calendar.current.component(.year, from: Date())
                        ForEach(groupedHistories) { yBucket in
                            if yBucket.year != currentYear {
                                Text("\(yBucket.year)年")
                                    .font(.subheadline)
                                    .foregroundStyle(.secondary)
                                    .frame(maxWidth: .infinity, alignment: .center)
                                    .padding(.top, 6)
                            }
                            ForEach(yBucket.months) { mBucket in
                                monthCard(mBucket)
                            }
                        }
                    }
                }
            }
            .padding()
        }
        .background(Color(.systemGroupedBackground))
        .navigationTitle(AppLanguage.text("微信状态"))
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await load() }
        .task { await load() }
        .sheet(item: $selectedFriendStatus) { item in
            friendStatusDetail(item)
        }
        .sheet(item: $composerSelection) { icon in
            TextStatePublishComposerSheet(
                icon: icon,
                initialText: draftText,
                initialBackgroundId: selectedBackgroundId,
                initialPoiName: draftPoiName,
                busy: $busy,
                backgroundPresets: Self.backgroundPresets,
                symbolAndColor: symbolAndColor(for:iconId:)
            ) { text, bgId, poi in
                await publish(iconId: icon.iconId, label: icon.label, description: text, backgroundId: bgId, poiName: poi)
            }
        }
        .sheet(isPresented: $showTopicPickerSheet) {
            NavigationStack {
                ScrollView {
                    topicGridCard(onSelect: { icon in
                        selectedIconId = icon.iconId
                        pickerComposerSelection = icon
                    })
                    .padding()
                }
                .background(Color(.systemGroupedBackground))
                .navigationTitle(AppLanguage.text("设个状态"))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(AppLanguage.text("取消")) { showTopicPickerSheet = false }
                    }
                }
                .navigationDestination(isPresented: Binding(
                    get: { pickerComposerSelection != nil },
                    set: { if !$0 { pickerComposerSelection = nil } }
                )) {
                    if let icon = pickerComposerSelection {
                        TextStatePublishComposerView(
                            icon: icon,
                            initialText: draftText,
                            initialBackgroundId: selectedBackgroundId,
                            initialPoiName: draftPoiName,
                            busy: $busy,
                            backgroundPresets: Self.backgroundPresets,
                            symbolAndColor: symbolAndColor(for:iconId:)
                        ) { text, bgId, poi in
                            await publish(iconId: icon.iconId, label: icon.label, description: text, backgroundId: bgId, poiName: poi)
                        }
                    }
                }
            }
        }
        .sheet(item: $selectedHistoryItem) { item in
            NavigationStack {
                let label = resolvedIconLabel(for: item)
                let style = symbolAndColor(for: label, iconId: item.iconId)
                VStack(spacing: 16) {
                    Image(systemName: style.0)
                        .font(.system(size: 32, weight: .semibold))
                        .foregroundStyle(.white)
                        .frame(width: 72, height: 72)
                        .background(style.1, in: Circle())
                        .padding(.top, 24)

                    Text(label)
                        .font(.title3.bold())

                    if !item.description.isEmpty && !looksLikeBase64(item.description) {
                        Text(item.description)
                            .font(.body)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal)
                    }

                    if item.createTime > 0 {
                        Text(Date(timeIntervalSince1970: TimeInterval(item.createTime)), format: .dateTime.year().month().day().hour().minute())
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }

                    if (item.likedCount ?? 0) > 0 {
                        Label("\(item.likedCount ?? 0) 次点赞", systemImage: "heart.fill")
                            .font(.subheadline)
                            .foregroundStyle(.pink)
                    }

                    if let workspace, workspace.phase == .connected, !item.statusId.isEmpty {
                        HStack(spacing: 12) {
                            Button {
                                Task {
                                    _ = await workspace.callMobileFeature("text_status_social", params: [
                                        "op": "like",
                                        "status_id": item.statusId,
                                        "topic_id": item.iconId,
                                    ])
                                    statusMessage = AppLanguage.text("已点赞状态")
                                }
                            } label: {
                                Label(AppLanguage.text("点赞"), systemImage: "heart")
                            }
                            .buttonStyle(.bordered)

                            Button {
                                Task {
                                    loadingLikes = true
                                    defer { loadingLikes = false }
                                    if case .success(let reply) = await workspace.callMobileFeature("text_status_social", params: [
                                        "op": "likeds",
                                        "status_id": item.statusId,
                                    ]) {
                                        likedUsers = reply.textStatusSocial?.likeds ?? []
                                    }
                                }
                            } label: {
                                Label(AppLanguage.text("谁赞了我"), systemImage: "person.2")
                            }
                            .buttonStyle(.bordered)
                        }
                        if loadingLikes {
                            ProgressView()
                        } else if !likedUsers.isEmpty {
                            VStack(alignment: .leading, spacing: 6) {
                                ForEach(Array(likedUsers.enumerated()), id: \.offset) { _, u in
                                    Text("♥ \(u.nickname)")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .padding(.top, 4)
                        }
                    }

                    Spacer()
                }
                .navigationTitle(AppLanguage.text("状态详情"))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(AppLanguage.text("关闭")) { selectedHistoryItem = nil }
                    }
                }
            }
            .presentationDetents([.medium])
        }
    }

    private var ownStatusToShow: TextStatusSnapshotPayload? {
        if let current = currentOwnStatus, current.isActive { return current }
        if let latest = histories.first,
           latest.createTime > 0,
           Date().timeIntervalSince1970 - Double(latest.createTime) < 86_400,
           activeStatusId != nil {
            return TextStatusSnapshotPayload(
                statusId: latest.statusId, iconId: latest.iconId, topicTitle: latest.topicTitle,
                description: latest.description, createTime: latest.createTime,
                expireTime: latest.createTime + 86_400)
        }
        return nil
    }

    private var selectedBackgroundColor: Color {
        Self.backgroundPresets.first(where: { $0.id == selectedBackgroundId })?.color ?? Color(red: 0.12, green: 0.67, blue: 0.56)
    }

    @ViewBuilder
    private var currentStatusCard: some View {
        if let status = ownStatusToShow {
            let label = status.topicTitle?.isEmpty == false ? (status.topicTitle ?? "") : resolvedIconLabel(forIconId: status.iconId)
            let style = symbolAndColor(for: label, iconId: status.iconId)
            let cardTint = Self.backgroundPresets.first(where: { $0.id == selectedBackgroundId })?.color ?? style.1
            VStack(alignment: .leading, spacing: 16) {
                HStack(alignment: .center, spacing: 14) {
                    Image(systemName: style.0)
                        .font(.system(size: 28, weight: .semibold))
                        .foregroundStyle(.white)
                        .frame(width: 58, height: 58)
                        .background(.white.opacity(0.22), in: Circle())
                    VStack(alignment: .leading, spacing: 4) {
                        Text(label)
                            .font(.title3.bold())
                            .foregroundStyle(.white)
                        if !status.description.isEmpty && status.description != label {
                            Text(status.description)
                                .font(.subheadline)
                                .foregroundStyle(.white.opacity(0.92))
                                .lineLimit(3)
                        }
                        HStack(spacing: 8) {
                            if !activePoiName.isEmpty {
                                Label(activePoiName, systemImage: "mappin.and.ellipse")
                                    .font(.caption2)
                                    .foregroundStyle(.white.opacity(0.9))
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 3)
                                    .background(.white.opacity(0.16), in: Capsule())
                            }
                            if status.createTime > 0 {
                                Text(Date(timeIntervalSince1970: TimeInterval(status.createTime)), format: .dateTime.month().day().hour().minute())
                                    .font(.caption)
                                    .foregroundStyle(.white.opacity(0.75))
                            }
                        }
                    }
                    Spacer(minLength: 0)
                }

                if let workspace, workspace.phase == .connected, !status.statusId.isEmpty {
                    Button {
                        withAnimation(.easeInOut(duration: 0.2)) { showLikesDetail.toggle() }
                        if showLikesDetail && likedUsers.isEmpty {
                            Task {
                                loadingLikes = true
                                defer { loadingLikes = false }
                                if case .success(let reply) = await workspace.callMobileFeature("text_status_social", params: [
                                    "op": "likeds", "status_id": status.statusId,
                                ]) {
                                    likedUsers = reply.textStatusSocial?.likeds ?? []
                                }
                            }
                        }
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "heart.fill")
                                .font(.caption)
                            Text(likedUsers.isEmpty ? AppLanguage.text("谁赞了我") : AppLanguage.text("\(likedUsers.count) 人赞过"))
                                .font(.caption.weight(.medium))
                            Image(systemName: showLikesDetail ? "chevron.up" : "chevron.down")
                                .font(.caption2)
                        }
                        .foregroundStyle(.white.opacity(0.92))
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(.white.opacity(0.16), in: Capsule())
                    }
                    .buttonStyle(.plain)

                    if showLikesDetail {
                        if loadingLikes {
                            ProgressView().tint(.white)
                        } else if likedUsers.isEmpty {
                            Text(AppLanguage.text("还没有人赞过这个状态"))
                                .font(.caption)
                                .foregroundStyle(.white.opacity(0.8))
                        } else {
                            VStack(alignment: .leading, spacing: 4) {
                                ForEach(Array(likedUsers.enumerated()), id: \.offset) { _, u in
                                    Text("♥ \(u.nickname)")
                                        .font(.caption)
                                        .foregroundStyle(.white.opacity(0.92))
                                }
                            }
                        }
                    }
                }

                HStack(spacing: 12) {
                    Button {
                        showTopicPickerSheet = true
                    } label: {
                        Text(AppLanguage.text("换个状态"))
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(.white)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 10)
                            .background(.white.opacity(0.24), in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .disabled(busy)

                    Button {
                        Task { await clearStatus() }
                    } label: {
                        HStack(spacing: 6) {
                            if busy { ProgressView().tint(.white).scaleEffect(0.8) }
                            Text(AppLanguage.text("结束状态"))
                                .font(.subheadline.weight(.semibold))
                        }
                        .foregroundStyle(.white)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(Color.black.opacity(0.24), in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .disabled(busy)
                }
            }
            .padding(18)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(
                LinearGradient(
                    colors: [cardTint, cardTint.opacity(0.76)],
                    startPoint: .topLeading,
                    endPoint: .bottomTrailing
                ),
                in: RoundedRectangle(cornerRadius: 18, style: .continuous)
            )
        }
    }

    private var directChatsById: [String: Chat] {
        guard let store else { return [:] }
        var map: [String: Chat] = [:]
        for chat in store.categorizedDirectory("")[.direct] ?? [] { map[chat.id] = chat }
        return map
    }

    @ViewBuilder
    private var friendsStatusSection: some View {
        let items = friendStatuses.filter(\.isActive)
        if !items.isEmpty {
            let chats = directChatsById
            let ownIconId = ownStatusToShow?.iconId
            let sameStatusItems = ownIconId.map { oid in items.filter { $0.iconId == oid } } ?? []
            let displayedItems = (filterSameStatusOnly && !sameStatusItems.isEmpty) ? sameStatusItems : items
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    Text(AppLanguage.text("朋友的状态"))
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.secondary)
                    Spacer()
                    if !sameStatusItems.isEmpty {
                        Button {
                            withAnimation(.easeInOut(duration: 0.2)) {
                                filterSameStatusOnly.toggle()
                            }
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: filterSameStatusOnly ? "sparkles" : "person.2.fill")
                                    .font(.caption2)
                                Text(AppLanguage.text("\(sameStatusItems.count) 位好友与你同状态"))
                                    .font(.caption.weight(.medium))
                            }
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(
                                filterSameStatusOnly ? Color.teal : Color.teal.opacity(0.14),
                                in: Capsule()
                            )
                            .foregroundStyle(filterSameStatusOnly ? .white : .teal)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 4)

                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 12) {
                        ForEach(displayedItems) { item in
                            let profile = store?.snapshot.directory?.contacts[item.username]
                            let name = profile?.displayName ?? item.username
                            let style = symbolAndColor(for: item.label, iconId: item.iconId)
                            let isSame = ownIconId != nil && item.iconId == ownIconId
                            Button {
                                selectedFriendStatus = item
                            } label: {
                                VStack(spacing: 8) {
                                    ZStack(alignment: .bottomTrailing) {
                                        if let chat = chats[item.username], let store {
                                            Avatar(chat: chat, size: 48, store: store, workspace: workspace)
                                        } else {
                                            Circle().fill(Color(.tertiarySystemFill)).frame(width: 48, height: 48)
                                        }
                                        Image(systemName: style.0)
                                            .font(.system(size: 10, weight: .bold))
                                            .foregroundStyle(.white)
                                            .frame(width: 20, height: 20)
                                            .background(style.1, in: Circle())
                                            .overlay(Circle().stroke(Color(.systemGroupedBackground), lineWidth: 2))
                                    }
                                    .overlay {
                                        if isSame {
                                            Circle()
                                                .stroke(Color.teal, lineWidth: 2)
                                                .frame(width: 52, height: 52)
                                        }
                                    }
                                    Text(name).font(.caption).lineLimit(1).foregroundStyle(.primary)
                                    Text(item.label)
                                        .font(.caption2)
                                        .lineLimit(1)
                                        .foregroundStyle(isSame ? Color.teal : .secondary)
                                }
                                .frame(width: 76)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 4)
                }
            }
            .padding(.vertical, 12)
            .padding(.horizontal, 10)
            .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        }
    }

    @ViewBuilder
    private func friendStatusDetail(_ item: FriendTextStatusPayload) -> some View {
        let profile = store?.snapshot.directory?.contacts[item.username]
        let name = profile?.displayName ?? item.username
        let style = symbolAndColor(for: item.label, iconId: item.iconId)
        let liked = likedFriendStatusIds.contains(item.id)
        NavigationStack {
            VStack(spacing: 16) {
                Image(systemName: style.0)
                    .font(.system(size: 32, weight: .semibold))
                    .foregroundStyle(.white)
                    .frame(width: 72, height: 72)
                    .background(style.1, in: Circle())
                    .padding(.top, 24)
                Text(name).font(.headline)
                Text(item.label).font(.title3.bold())
                if !item.description.isEmpty && item.description != item.label {
                    Text(item.description).multilineTextAlignment(.center).padding(.horizontal)
                }
                if item.createTime > 0 {
                    Text(Date(timeIntervalSince1970: TimeInterval(item.createTime)), format: .dateTime.year().month().day().hour().minute())
                        .font(.caption).foregroundStyle(.secondary)
                }
                if let workspace, workspace.phase == .connected, !item.statusId.isEmpty {
                    Button {
                        Task {
                            let res = await workspace.callMobileFeature("text_status_social", params: [
                                "op": "like",
                                "status_id": item.statusId,
                                "topic_id": item.iconId,
                                "username": item.username,
                                "cancel": liked,
                            ])
                            switch res {
                            case .success:
                                if liked { likedFriendStatusIds.remove(item.id) } else { likedFriendStatusIds.insert(item.id) }
                                friendDetailNotice = nil
                            case .failure(let err):
                                friendDetailNotice = err.message
                            }
                        }
                    } label: {
                        Label(AppLanguage.text(liked ? "取消点赞" : "点赞"), systemImage: liked ? "heart.fill" : "heart")
                    }
                    .buttonStyle(.bordered)
                    .tint(liked ? .pink : .accentColor)
                }
                if let friendDetailNotice {
                    Text(friendDetailNotice).font(.footnote).foregroundStyle(.red)
                }
                Spacer()
            }
            .navigationTitle(AppLanguage.text("朋友的状态"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { selectedFriendStatus = nil }
                }
            }
        }
        .presentationDetents([.medium])
    }

    private func loadFriendStatuses() async {
        guard let store else { return }
        let cached: [FriendTextStatusPayload] = (store.snapshot.directory?.contacts ?? [:]).compactMap { id, profile in
            guard let ts = profile.textStatus, ts.isActive else { return nil }
            return FriendTextStatusPayload(username: id, statusId: ts.statusId, iconId: ts.iconId,
                                           topicTitle: ts.topicTitle, description: ts.description,
                                           createTime: ts.createTime, expireTime: ts.expireTime)
        }
        if friendStatuses.isEmpty { friendStatuses = cached }
        guard let workspace, workspace.phase == .connected else { return }
        let ids = (store.categorizedDirectory("")[.direct] ?? [])
            .filter { !$0.isKefuContact && !$0.id.hasSuffix("@openim") && !$0.id.hasPrefix("gh_") }
            .prefix(120).map(\.id)
        guard !ids.isEmpty else { return }
        if case .success(let reply) = await workspace.callMobileFeature("text_status_friends_get", params: ["usernames": Array(ids)]) {
            friendStatuses = (reply.friendTextStatuses ?? []).filter(\.isActive)
        }
    }

    private var groupedTopicSections: [(group: String, items: [TextStatusIconPayload])] {
        let source = icons.isEmpty ? Self.fallbackIcons : icons
        let order = ["心情想法", "心情", "工作学习", "工作", "学习", "活动", "休闲", "休息", "日常", "其他"]
        var dict: [String: [TextStatusIconPayload]] = [:]
        for item in source {
            let g = item.groupName.trimmingCharacters(in: .whitespacesAndNewlines)
            let normalized: String = {
                switch g {
                case "心情": return "心情想法"
                case "工作", "学习": return "工作学习"
                case "日常", "休闲": return "休息"
                case "": return "其他"
                default: return g
                }
            }()
            dict[normalized, default: []].append(item)
        }
        return dict.keys.sorted { a, b in
            let ia = order.firstIndex(of: a) ?? 999
            let ib = order.firstIndex(of: b) ?? 999
            if ia != ib { return ia < ib }
            return a < b
        }.map { ($0, dict[$0] ?? []) }
    }

    private func topicGridCard(onSelect: @escaping (TextStatusIconPayload) -> Void) -> some View {
        let columns = Array(repeating: GridItem(.flexible(), spacing: 12), count: 4)
        return VStack(alignment: .leading, spacing: 18) {
            VStack(alignment: .leading, spacing: 4) {
                Text(AppLanguage.text("设个状态"))
                    .font(.title3.bold())
                Text(AppLanguage.text("选一个此刻的状态，24 小时内对朋友可见"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            ForEach(groupedTopicSections, id: \.group) { section in
                VStack(alignment: .leading, spacing: 10) {
                    Text(section.group)
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.secondary)
                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(section.items) { icon in
                            let style = symbolAndColor(for: icon.label, iconId: icon.iconId)
                            Button {
                                onSelect(icon)
                            } label: {
                                VStack(spacing: 7) {
                                    Image(systemName: style.0)
                                        .font(.system(size: 18, weight: .semibold))
                                        .foregroundStyle(.white)
                                        .frame(width: 46, height: 46)
                                        .background(style.1, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                                    Text(icon.label)
                                        .font(.caption)
                                        .foregroundStyle(.primary)
                                        .lineLimit(1)
                                }
                                .frame(maxWidth: .infinity)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
    }

    private func monthCard(_ bucket: MonthBucket) -> some View {
        HStack(alignment: .top, spacing: 14) {
            VStack(alignment: .leading, spacing: 6) {
                Text("\(bucket.month)月")
                    .font(.title3.weight(.semibold))
                Text("最多\(bucket.topLabel)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            .frame(width: 86, alignment: .leading)

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(alignment: .top, spacing: 16) {
                    ForEach(bucket.entries, id: \.item.id) { entry in
                        let label = resolvedIconLabel(for: entry.item)
                        let style = symbolAndColor(for: label, iconId: entry.item.iconId)
                        Button {
                            selectedHistoryItem = entry.item
                        } label: {
                            VStack(spacing: 6) {
                                Text("\(entry.day)")
                                    .font(.caption.monospacedDigit())
                                    .foregroundStyle(.primary)
                                Image(systemName: style.0)
                                    .font(.system(size: 16, weight: .semibold))
                                    .foregroundStyle(.white)
                                    .frame(width: 40, height: 40)
                                    .background(style.1, in: Circle())
                                Text(label)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                                    .frame(maxWidth: 48)
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private var iconLookup: [String: TextStatusIconPayload] {
        var map: [String: TextStatusIconPayload] = [:]
        for item in Self.fallbackIcons {
            map[item.iconId] = item
        }
        for item in icons {
            map[item.iconId] = item
        }
        return map
    }

    private func resolvedIconLabel(for item: TextStatusRecordPayload) -> String {
        if let hit = iconLookup[item.iconId], !hit.label.isEmpty {
            return hit.label
        }
        if let title = item.topicTitle?.trimmingCharacters(in: .whitespacesAndNewlines), !title.isEmpty {
            return title
        }
        let desc = item.description.trimmingCharacters(in: .whitespacesAndNewlines)
        if !desc.isEmpty && !looksLikeBase64(desc) {
            return desc
        }
        return AppLanguage.text("状态")
    }

    private func resolvedIconLabel(forIconId iconId: String) -> String {
        iconLookup[iconId]?.label ?? AppLanguage.text("状态")
    }

    private func looksLikeBase64(_ s: String) -> Bool {
        s.count > 48 && !s.contains(" ") && s.allSatisfy { $0.isASCII }
    }

    private func symbolAndColor(for label: String, iconId: String) -> (String, Color) {
        let key = label + iconId
        if key.contains("听歌") || key.contains("音乐") {
            return ("headphones", Color(red: 0.24, green: 0.26, blue: 0.28))
        }
        if key.contains("铃声") {
            return ("music.note", Color(red: 0.54, green: 0.36, blue: 0.26))
        }
        if key.contains("睡") || key.contains("数羊") || key.contains("困") {
            return ("moon.zzz.fill", Color(red: 0.42, green: 0.50, blue: 0.58))
        }
        if key.contains("咖啡") || key.contains("奶茶") || key.contains("茶") {
            return ("cup.and.saucer.fill", Color(red: 0.52, green: 0.51, blue: 0.46))
        }
        if key.contains("搬砖") || key.contains("忙") || key.contains("工作") {
            return ("briefcase.fill", Color(red: 0.35, green: 0.48, blue: 0.56))
        }
        if key.contains("摸鱼") || key.contains("游戏") || key.contains("原神") {
            return ("gamecontroller.fill", Color(red: 0.46, green: 0.52, blue: 0.36))
        }
        if key.contains("学习") || key.contains("看书") {
            return ("book.fill", Color(red: 0.32, green: 0.46, blue: 0.62))
        }
        if key.contains("美滋滋") || key.contains("开心") {
            return ("face.smiling.fill", Color(red: 0.85, green: 0.58, blue: 0.24))
        }
        return ("sparkles", Color(red: 0.36, green: 0.52, blue: 0.48))
    }

    private var groupedHistories: [YearBucket] {
        let cal = Calendar.current
        var byYear: [Int: [Int: [(Int, TextStatusRecordPayload)]]] = [:]
        for item in histories {
            let date = item.createTime > 0
                ? Date(timeIntervalSince1970: TimeInterval(item.createTime))
                : Date()
            let comps = cal.dateComponents([.year, .month, .day], from: date)
            let y = comps.year ?? 2026
            let m = comps.month ?? 1
            let d = comps.day ?? 1
            byYear[y, default: [:]][m, default: []].append((d, item))
        }
        return byYear.keys.sorted(by: >).map { year in
            let monthsMap = byYear[year] ?? [:]
            let months: [MonthBucket] = monthsMap.keys.sorted(by: >).map { month in
                let rawEntries = (monthsMap[month] ?? []).sorted {
                    if $0.0 != $1.0 { return $0.0 > $1.0 }
                    return $0.1.createTime > $1.1.createTime
                }
                var counts: [String: Int] = [:]
                for (_, it) in rawEntries {
                    counts[resolvedIconLabel(for: it), default: 0] += 1
                }
                let top = counts.max(by: { $0.value < $1.value })?.key ?? AppLanguage.text("状态")
                return MonthBucket(year: year, month: month, topLabel: top, entries: rawEntries)
            }
            return YearBucket(year: year, months: months)
        }
    }

    private func load() async {
        guard let workspace, workspace.phase == .connected else {
            icons = Self.cachedIcons.isEmpty ? Self.fallbackIcons : Self.cachedIcons
            return
        }
        if !Self.cachedIcons.isEmpty && icons.isEmpty {
            icons = Self.cachedIcons
        }
        loading = true
        statusMessage = nil
        defer { loading = false }

        async let iconsTask: Result<MobileFeatureReply, MobileFeatureError>? = Self.cachedIcons.isEmpty
            ? workspace.callMobileFeature("text_status_icons")
            : nil
        async let historiesTask = workspace.callMobileFeature("text_status_histories")
        async let profileTask = workspace.callMobileFeature("get_own_profile")

        let (iconRes, histRes, profRes) = await (iconsTask, historiesTask, profileTask)
        if let iconRes {
            switch iconRes {
            case .success(let iconReply):
                let loaded = iconReply.textStatus?.icons ?? []
                let resolved = loaded.isEmpty ? Self.fallbackIcons : loaded
                if !loaded.isEmpty { Self.cachedIcons = loaded }
                icons = resolved
            case .failure(let err):
                icons = Self.fallbackIcons
                statusMessage = err.message
            }
        }
        switch histRes {
        case .success(let histReply):
            histories = histReply.textStatus?.histories ?? []
        case .failure(let err):
            if statusMessage == nil { statusMessage = err.message }
        }
        if case .success(let profReply) = profRes {
            currentOwnStatus = profReply.ownProfile?.textStatus
            if let sid = profReply.ownProfile?.textStatusId, !sid.isEmpty { activeStatusId = sid }
        }
        if activeStatusId == nil, let latest = histories.first,
           Date().timeIntervalSince1970 - Double(latest.createTime) < 86_400 {
            activeStatusId = latest.statusId
        }
        Task { await loadFriendStatuses() }
    }

    private func publish(
        iconId: String,
        label: String,
        description: String,
        backgroundId: String,
        poiName: String
    ) async {
        let desc = description.trimmingCharacters(in: .whitespacesAndNewlines)
        let poi = poiName.trimmingCharacters(in: .whitespacesAndNewlines)
        selectedIconId = iconId
        selectedBackgroundId = backgroundId
        guard let workspace, workspace.phase == .connected else {
            let now = UInt32(Date().timeIntervalSince1970)
            let localId = UUID().uuidString
            histories.insert(
                TextStatusRecordPayload(
                    statusId: localId,
                    iconId: iconId,
                    topicTitle: label,
                    description: desc,
                    createTime: now,
                    likedCount: 0
                ),
                at: 0
            )
            currentOwnStatus = TextStatusSnapshotPayload(
                statusId: localId,
                iconId: iconId,
                topicTitle: label,
                description: desc,
                createTime: now,
                expireTime: now + 86_400
            )
            activeStatusId = localId
            activePoiName = poi
            draftText = ""
            draftPoiName = ""
            composerSelection = nil
            pickerComposerSelection = nil
            showTopicPickerSheet = false
            statusMessage = AppLanguage.text("离线演示：已添加到本地状态预览")
            return
        }
        busy = true
        defer { busy = false }
        var params: [String: Any] = [
            "icon_id": iconId,
            "icon_label": label,
            "description": desc,
            "background_id": backgroundId,
        ]
        if !poi.isEmpty {
            params["poi_name"] = poi
        }
        let res = await workspace.callMobileFeature("text_status_publish", params: params)
        switch res {
        case .success(let reply):
            let now = UInt32(Date().timeIntervalSince1970)
            let sid = reply.textStatus?.publishedStatusId?.trimmingCharacters(in: .whitespacesAndNewlines)
            let resolvedSid = (sid?.isEmpty == false ? sid! : UUID().uuidString)
            let optimistic = TextStatusSnapshotPayload(
                statusId: resolvedSid,
                iconId: iconId,
                topicTitle: label,
                description: desc,
                createTime: now,
                expireTime: now + 86_400
            )
            activeStatusId = resolvedSid
            currentOwnStatus = optimistic
            activePoiName = poi
            likedUsers = []
            showLikesDetail = false
            histories.insert(
                TextStatusRecordPayload(
                    statusId: resolvedSid,
                    iconId: iconId,
                    topicTitle: label,
                    description: desc,
                    createTime: now,
                    likedCount: 0
                ),
                at: 0
            )
            draftText = ""
            draftPoiName = ""
            composerSelection = nil
            pickerComposerSelection = nil
            showTopicPickerSheet = false
            statusMessage = AppLanguage.text("微信状态已更新")
            NotificationCenter.default.post(
                name: .xmOwnTextStatusDidChange,
                object: workspace.account,
                userInfo: ["status": optimistic]
            )
            NotificationCenter.default.post(name: .xmOwnProfileDidSync, object: workspace.account)
            Task {
                if case .success(let histReply) = await workspace.callMobileFeature("text_status_histories") {
                    let fetched = histReply.textStatus?.histories ?? []
                    if !fetched.isEmpty { histories = fetched }
                }
            }
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func clearStatus() async {
        guard let workspace, workspace.phase == .connected else {
            statusMessage = AppLanguage.text("连接微信账号后可结束当前状态")
            return
        }
        busy = true
        defer { busy = false }
        let existing = (activeStatusId?.isEmpty == false ? activeStatusId : ownStatusToShow?.statusId)
        let params: [String: Any] = existing.map { ["existing_id": $0] } ?? [:]
        let res = await workspace.callMobileFeature("text_status_clear", params: params)
        switch res {
        case .success:
            activeStatusId = nil
            currentOwnStatus = nil
            activePoiName = ""
            likedUsers = []
            showLikesDetail = false
            statusMessage = AppLanguage.text("已结束当前状态")
            NotificationCenter.default.post(
                name: .xmOwnTextStatusDidChange,
                object: workspace.account,
                userInfo: [:]
            )
            NotificationCenter.default.post(name: .xmOwnProfileDidSync, object: workspace.account)
        case .failure(let err):
            statusMessage = err.message
        }
    }
}

@MainActor
private struct TextStatePublishComposerSheet: View {
    let icon: TextStatusIconPayload
    let initialText: String
    let initialBackgroundId: String
    let initialPoiName: String
    @Binding var busy: Bool
    let backgroundPresets: [(id: String, name: String, color: Color)]
    let symbolAndColor: (String, String) -> (String, Color)
    let onPublish: (String, String, String) async -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            TextStatePublishComposerView(
                icon: icon,
                initialText: initialText,
                initialBackgroundId: initialBackgroundId,
                initialPoiName: initialPoiName,
                busy: $busy,
                backgroundPresets: backgroundPresets,
                symbolAndColor: symbolAndColor,
                onPublish: onPublish
            )
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
            }
        }
    }
}

@MainActor
private struct TextStatePublishComposerView: View {
    let icon: TextStatusIconPayload
    @Binding var busy: Bool
    let backgroundPresets: [(id: String, name: String, color: Color)]
    let symbolAndColor: (String, String) -> (String, Color)
    let onPublish: (String, String, String) async -> Void

    @State private var text: String
    @State private var backgroundId: String
    @State private var poiName: String

    init(
        icon: TextStatusIconPayload,
        initialText: String,
        initialBackgroundId: String,
        initialPoiName: String,
        busy: Binding<Bool>,
        backgroundPresets: [(id: String, name: String, color: Color)],
        symbolAndColor: @escaping (String, String) -> (String, Color),
        onPublish: @escaping (String, String, String) async -> Void
    ) {
        self.icon = icon
        _busy = busy
        self.backgroundPresets = backgroundPresets
        self.symbolAndColor = symbolAndColor
        self.onPublish = onPublish
        _text = State(initialValue: initialText)
        _backgroundId = State(initialValue: initialBackgroundId)
        _poiName = State(initialValue: initialPoiName)
    }

    private var activeBgColor: Color {
        backgroundPresets.first(where: { $0.id == backgroundId })?.color ?? Color(red: 0.12, green: 0.67, blue: 0.56)
    }

    var body: some View {
        let style = symbolAndColor(icon.label, icon.iconId)
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                VStack(alignment: .leading, spacing: 14) {
                    HStack(spacing: 12) {
                        Image(systemName: style.0)
                            .font(.system(size: 26, weight: .semibold))
                            .foregroundStyle(.white)
                            .frame(width: 54, height: 54)
                            .background(.white.opacity(0.22), in: Circle())
                        Text(icon.label)
                            .font(.title3.bold())
                            .foregroundStyle(.white)
                        Spacer()
                    }

                    TextField(AppLanguage.text("写下此刻的想法…（可选，最多 140 字）"), text: $text, axis: .vertical)
                        .lineLimit(3...6)
                        .foregroundStyle(.white)
                        .tint(.white)
                        .padding(12)
                        .background(.white.opacity(0.16), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        .onChange(of: text) { _, next in
                            if next.count > 140 { text = String(next.prefix(140)) }
                        }

                    if !poiName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        Label(poiName, systemImage: "mappin.and.ellipse")
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.92))
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(.white.opacity(0.16), in: Capsule())
                    }
                }
                .padding(18)
                .background(
                    LinearGradient(
                        colors: [activeBgColor, activeBgColor.opacity(0.75)],
                        startPoint: .topLeading,
                        endPoint: .bottomTrailing
                    ),
                    in: RoundedRectangle(cornerRadius: 18, style: .continuous)
                )

                VStack(alignment: .leading, spacing: 8) {
                    Text(AppLanguage.text("背景颜色"))
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.secondary)
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            ForEach(backgroundPresets, id: \.id) { preset in
                                let selected = backgroundId == preset.id
                                Button {
                                    backgroundId = preset.id
                                } label: {
                                    HStack(spacing: 6) {
                                        Circle().fill(preset.color).frame(width: 14, height: 14)
                                        Text(preset.name).font(.caption)
                                    }
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 6)
                                    .background(selected ? preset.color.opacity(0.18) : Color(.secondarySystemGroupedBackground), in: Capsule())
                                    .overlay(Capsule().stroke(selected ? preset.color : .clear, lineWidth: 1.2))
                                    .foregroundStyle(selected ? preset.color : .primary)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }

                HStack(spacing: 8) {
                    Image(systemName: "mappin.and.ellipse")
                        .foregroundStyle(.secondary)
                    TextField(AppLanguage.text("所在位置（可选，如：咖啡馆 / 外滩）"), text: $poiName)
                        .textFieldStyle(.roundedBorder)
                }

                Button {
                    Task { await onPublish(icon.label.isEmpty ? text : text, backgroundId, poiName) }
                } label: {
                    HStack(spacing: 8) {
                        if busy { ProgressView().tint(.white) }
                        Text(AppLanguage.text("就这样"))
                            .font(.body.weight(.semibold))
                    }
                    .foregroundStyle(.white)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 13)
                    .background(Color(red: 0.03, green: 0.76, blue: 0.38), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
                .disabled(busy)
            }
            .padding()
        }
        .background(Color(.systemGroupedBackground))
        .navigationTitle(icon.label)
        .navigationBarTitleDisplayMode(.inline)
    }
}

struct TingLyricLine: Identifiable, Equatable {
    let id: Int
    let time: Double?
    let text: String
}

private func parseTingLyrics(_ raw: String?) -> [TingLyricLine] {
    guard let raw, !raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
        return []
    }
    let pattern = #"\[(\d{1,2}):(\d{2})(?:[\.:](\d{1,3}))?\]"#
    let regex = try? NSRegularExpression(pattern: pattern)
    var parsed: [TingLyricLine] = []
    var idx = 0

    for line in raw.components(separatedBy: .newlines) {
        let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty { continue }
        if let regex {
            let ns = trimmed as NSString
            let matches = regex.matches(in: trimmed, range: NSRange(location: 0, length: ns.length))
            if !matches.isEmpty {
                let textOnly = regex.stringByReplacingMatches(
                    in: trimmed,
                    range: NSRange(location: 0, length: ns.length),
                    withTemplate: ""
                ).trimmingCharacters(in: .whitespacesAndNewlines)
                if textOnly.isEmpty { continue }
                for m in matches {
                    let minStr = ns.substring(with: m.range(at: 1))
                    let secStr = ns.substring(with: m.range(at: 2))
                    let msRange = m.range(at: 3)
                    let fracStr = msRange.location != NSNotFound ? ns.substring(with: msRange) : "0"
                    let mins = Double(minStr) ?? 0
                    let secs = Double(secStr) ?? 0
                    let fracVal = Double(fracStr) ?? 0
                    let fracSecs = fracStr.count == 3 ? fracVal / 1000.0 : fracVal / 100.0
                    let t = mins * 60.0 + secs + fracSecs
                    parsed.append(TingLyricLine(id: idx, time: t, text: textOnly))
                    idx += 1
                }
                continue
            }
        }
        // Skip LRC metadata tags like [ti:...] [ar:...]
        if trimmed.hasPrefix("[") && trimmed.hasSuffix("]") && trimmed.contains(":") {
            continue
        }
        parsed.append(TingLyricLine(id: idx, time: nil, text: trimmed))
        idx += 1
    }

    if parsed.contains(where: { $0.time != nil }) {
        return parsed.sorted { ($0.time ?? 0) < ($1.time ?? 0) }
    }
    return parsed
}

private func formatTingTime(_ seconds: Double) -> String {
    guard seconds.isFinite && seconds > 0 else { return "00:00" }
    let total = Int(seconds)
    return String(format: "%02d:%02d", total / 60, total % 60)
}

enum TingPlayMode: CaseIterable {
    case sequence, singleLoop, shuffle

    var title: String {
        switch self {
        case .sequence: return AppLanguage.text("顺序播放")
        case .singleLoop: return AppLanguage.text("单曲循环")
        case .shuffle: return AppLanguage.text("随机播放")
        }
    }
    var symbol: String {
        switch self {
        case .sequence: return "repeat"
        case .singleLoop: return "repeat.1"
        case .shuffle: return "shuffle"
        }
    }
    var next: TingPlayMode {
        let all = Self.allCases
        return all[(all.firstIndex(of: self)! + 1) % all.count]
    }
}

enum TingSleepTimerOption: Equatable, Hashable, Identifiable {
    case off
    case minutes(Int)
    case endOfTrack

    static let allOptions: [TingSleepTimerOption] = [
        .off,
        .minutes(10),
        .minutes(15),
        .minutes(30),
        .minutes(60),
        .endOfTrack,
    ]

    var id: String {
        switch self {
        case .off: return "off"
        case .minutes(let m): return "m_\(m)"
        case .endOfTrack: return "end_of_track"
        }
    }

    var title: String {
        switch self {
        case .off: return AppLanguage.text("关闭")
        case .minutes(let m): return AppLanguage.text("\(m) 分钟")
        case .endOfTrack: return AppLanguage.text("播完当前")
        }
    }
}

@MainActor
final class TingOfflineCacheManager: ObservableObject {
    static let shared = TingOfflineCacheManager()
    static let maxCacheBytes: Int64 = 512 * 1024 * 1024
    static let maxCachedTracks: Int = 200

    struct CachedTrackEntry: Codable, Identifiable, Equatable {
        var id: String { listenId }
        let listenId: String
        let title: String
        let author: String
        let coverUrl: String?
        let durationMs: UInt32
        let fileName: String
        let fileSizeBytes: Int64
        let cachedAt: TimeInterval

        var asTrackPayload: TingTrackPayload {
            TingTrackPayload(
                listenId: listenId,
                title: title,
                author: author,
                coverUrl: coverUrl,
                audioUrl: nil,
                durationMs: durationMs,
                categoryId: nil
            )
        }
    }

    @Published private(set) var entries: [CachedTrackEntry] = []
    @Published private(set) var downloadingIds: Set<String> = []
    @Published var statusNotice: String?

    private let cacheDirectory: URL
    private let indexURL: URL

    private init() {
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        let dir = base.appendingPathComponent("TingOffline", isDirectory: true)
        self.cacheDirectory = dir
        self.indexURL = dir.appendingPathComponent("index.json")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        loadIndex()
    }

    func isCached(_ listenId: String) -> Bool {
        localFileURL(for: listenId) != nil
    }

    func localFileURL(for listenId: String) -> URL? {
        guard !listenId.isEmpty,
              let entry = entries.first(where: { $0.listenId == listenId }) else { return nil }
        let url = cacheDirectory.appendingPathComponent(entry.fileName)
        return FileManager.default.fileExists(atPath: url.path) ? url : nil
    }

    var totalCachedBytes: Int64 {
        entries.reduce(0) { $0 + $1.fileSizeBytes }
    }

    func download(track: TingTrackPayload, workspace: NativeWorkspace?) async {
        guard !track.listenId.isEmpty, !downloadingIds.contains(track.listenId) else { return }
        if isCached(track.listenId) {
            statusNotice = AppLanguage.text("该曲目已离线缓存")
            return
        }
        downloadingIds.insert(track.listenId)
        defer { downloadingIds.remove(track.listenId) }

        var remoteURLString = track.audioUrl?.trimmingCharacters(in: .whitespacesAndNewlines)
        if (remoteURLString == nil || remoteURLString?.isEmpty == true),
           let workspace, workspace.phase == .connected {
            if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: [
                "op": "play",
                "listen_id": track.listenId,
                "item_type": track.itemType ?? 0,
                "title": track.title,
                "author": track.author,
                "web_url": track.webUrl ?? "",
            ]) {
                remoteURLString = reply.ting?.playInfo?.playUrl
            }
        }

        guard let urlStr = remoteURLString, !urlStr.isEmpty, let remoteURL = URL(string: urlStr) else {
            statusNotice = AppLanguage.text("未获取到可下载的音频地址")
            return
        }

        do {
            try FileManager.default.createDirectory(at: cacheDirectory, withIntermediateDirectories: true)
            let (tmpURL, response) = try await URLSession.shared.download(from: remoteURL)
            if let http = response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
                statusNotice = AppLanguage.text("离线缓存失败（HTTP \(http.statusCode)）")
                return
            }
            let ext = Self.resolvedExtension(from: remoteURL, mimeType: response.mimeType)
            let fileName = "\(Self.safeId(track.listenId)).\(ext)"
            let destURL = cacheDirectory.appendingPathComponent(fileName)
            if FileManager.default.fileExists(atPath: destURL.path) {
                try? FileManager.default.removeItem(at: destURL)
            }
            try FileManager.default.moveItem(at: tmpURL, to: destURL)
            let attrs = try? FileManager.default.attributesOfItem(atPath: destURL.path)
            let size = (attrs?[.size] as? NSNumber)?.int64Value ?? 0

            entries.removeAll { $0.listenId == track.listenId }
            entries.insert(
                CachedTrackEntry(
                    listenId: track.listenId,
                    title: track.title,
                    author: track.author,
                    coverUrl: track.coverUrl,
                    durationMs: track.durationMs,
                    fileName: fileName,
                    fileSizeBytes: size,
                    cachedAt: Date().timeIntervalSince1970
                ),
                at: 0
            )
            enforceCacheQuota(preserving: track.listenId)
            saveIndex()
            statusNotice = AppLanguage.text("已离线缓存：\(track.title)")
        } catch {
            statusNotice = AppLanguage.text("离线缓存失败：\(error.localizedDescription)")
        }
    }

    func remove(listenId: String) {
        if let entry = entries.first(where: { $0.listenId == listenId }) {
            let fileURL = cacheDirectory.appendingPathComponent(entry.fileName)
            try? FileManager.default.removeItem(at: fileURL)
        }
        entries.removeAll { $0.listenId == listenId }
        saveIndex()
    }

    func clearAll() {
        for entry in entries {
            let fileURL = cacheDirectory.appendingPathComponent(entry.fileName)
            try? FileManager.default.removeItem(at: fileURL)
        }
        entries.removeAll()
        saveIndex()
    }

    private func enforceCacheQuota(preserving protectedId: String? = nil) {
        while entries.count > Self.maxCachedTracks || totalCachedBytes > Self.maxCacheBytes {
            guard let victimIndex = entries.enumerated()
                .filter({ $0.element.listenId != protectedId })
                .min(by: { $0.element.cachedAt < $1.element.cachedAt })?
                .offset else {
                break
            }
            let victim = entries.remove(at: victimIndex)
            let fileURL = cacheDirectory.appendingPathComponent(victim.fileName)
            try? FileManager.default.removeItem(at: fileURL)
        }
    }

    private func loadIndex() {
        guard let data = try? Data(contentsOf: indexURL),
              let decoded = try? JSONDecoder().decode([CachedTrackEntry].self, from: data) else {
            return
        }
        entries = decoded.filter {
            FileManager.default.fileExists(atPath: cacheDirectory.appendingPathComponent($0.fileName).path)
        }
        let beforeCount = entries.count
        enforceCacheQuota()
        let validFiles = Set(entries.map(\.fileName)).union(["index.json"])
        if let diskItems = try? FileManager.default.contentsOfDirectory(at: cacheDirectory, includingPropertiesForKeys: nil) {
            for item in diskItems where !validFiles.contains(item.lastPathComponent) {
                try? FileManager.default.removeItem(at: item)
            }
        }
        if entries.count != beforeCount {
            saveIndex()
        }
    }

    private func saveIndex() {
        if let data = try? JSONEncoder().encode(entries) {
            try? data.write(to: indexURL, options: .atomic)
        }
    }

    private static func safeId(_ raw: String) -> String {
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-_"))
        let cleaned = raw.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" }
        let prefix = String(cleaned.prefix(32))
        let digest = SHA256.hash(data: Data(raw.utf8)).prefix(6).map { String(format: "%02x", $0) }.joined()
        return prefix.isEmpty ? digest : "\(prefix)_\(digest)"
    }

    private static func resolvedExtension(from url: URL, mimeType: String?) -> String {
        let pathExt = url.pathExtension.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if ["m4a", "mp3", "aac", "wav", "flac", "ogg", "mp4"].contains(pathExt) {
            return pathExt
        }
        if let mime = mimeType?.lowercased() {
            if mime.contains("mpeg") { return "mp3" }
            if mime.contains("aac") { return "aac" }
            if mime.contains("wav") { return "wav" }
            if mime.contains("flac") { return "flac" }
        }
        return "m4a"
    }
}

@MainActor
final class TingAudioPlayerController: ObservableObject {
    static let shared = TingAudioPlayerController()
    @Published var currentTrack: TingTrackPayload?
    @Published var queue: [TingTrackPayload] = []
    @Published var currentIndex: Int = 0
    @Published var isPlaying: Bool = false
    @Published var isResolvingUrl: Bool = false
    @Published var currentTime: Double = 0
    @Published var duration: Double = 0
    @Published var lyricText: String?
    @Published var lyricLines: [TingLyricLine] = []
    @Published var translateLyricText: String?
    @Published var translateLyricLines: [TingLyricLine] = []
    @Published var statusNotice: String?
    @Published var tryWording: String?
    @Published var likedListenIds: Set<String> = []
    @Published var playlistListenIds: Set<String> = []
    @Published var starredListenIds: Set<String>
    @Published var showFullPlayer: Bool = false
    @Published var playMode: TingPlayMode = .sequence
    @Published var sleepTimerOption: TingSleepTimerOption = .off
    @Published var sleepRemainingSeconds: Int = 0
    @Published var playbackRate: Float = 1.0
    @Published var autoPlayRecommend: Bool = true
    @Published var userConfig: TingUserConfigPayload?
    @Published var syncItems: [TingSyncItemPayload] = []
    @Published var syncBufferBase64: String?
    @Published var isMiniOverlayHidden: Bool = false
    @Published var lastResolvedAudioURL: String?
    @Published private(set) var activeFixedMiniBarTokens: Set<UUID> = []

    var hasVisibleFixedMiniBar: Bool {
        !activeFixedMiniBarTokens.isEmpty
    }

    func registerFixedMiniBar(_ token: UUID) {
        activeFixedMiniBarTokens.insert(token)
    }

    func unregisterFixedMiniBar(_ token: UUID) {
        activeFixedMiniBarTokens.remove(token)
    }

    private static let starredDefaultsKey = "litetalk.ting.starredListenIds"
    private var player: AVPlayer?
    private var timeObserver: Any?
    private var endObserver: NSObjectProtocol?
    private var sleepTimerTask: Task<Void, Never>?
    private var playRequestToken = UUID()
    private weak var activeWorkspace: NativeWorkspace?
    private var activeAccount: String?

    init() {
        let saved = UserDefaults.standard.stringArray(forKey: Self.starredDefaultsKey) ?? []
        self.starredListenIds = Set(saved)
    }

    var sleepTimerStatusText: String? {
        switch sleepTimerOption {
        case .off:
            return nil
        case .endOfTrack:
            return AppLanguage.text("播完本首")
        case .minutes:
            let mins = sleepRemainingSeconds / 60
            let secs = sleepRemainingSeconds % 60
            return String(format: "%02d:%02d", mins, secs)
        }
    }

    func setSleepTimer(_ option: TingSleepTimerOption) {
        sleepTimerTask?.cancel()
        sleepTimerTask = nil
        sleepTimerOption = option
        switch option {
        case .off, .endOfTrack:
            sleepRemainingSeconds = 0
        case .minutes(let minutes):
            sleepRemainingSeconds = max(1, minutes * 60)
            sleepTimerTask = Task { [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(for: .seconds(1))
                    guard !Task.isCancelled, let self else { return }
                    if self.sleepRemainingSeconds > 1 {
                        self.sleepRemainingSeconds -= 1
                    } else {
                        self.sleepRemainingSeconds = 0
                        self.sleepTimerOption = .off
                        self.player?.pause()
                        self.isPlaying = false
                        self.statusNotice = AppLanguage.text("睡眠定时已到，已暂停播放")
                        return
                    }
                }
            }
        }
    }

    func isStarred(_ track: TingTrackPayload) -> Bool {
        !track.listenId.isEmpty && starredListenIds.contains(track.listenId)
    }

    func toggleStar(track: TingTrackPayload, workspace: NativeWorkspace?) async {
        guard !track.listenId.isEmpty else { return }
        let nextStar = !starredListenIds.contains(track.listenId)
        if let workspace, workspace.phase == .connected {
            switch await workspace.callMobileFeature("ting_advanced_action", params: [
                "op": "star",
                "listen_id": track.listenId,
                "cancel": !nextStar,
            ]) {
            case .success:
                updateStarredState(listenId: track.listenId, starred: nextStar)
            case .failure(let err):
                statusNotice = err.message
            }
        } else {
            updateStarredState(listenId: track.listenId, starred: nextStar)
        }
    }

    func updateStarredState(listenId: String, starred: Bool) {
        guard !listenId.isEmpty else { return }
        if starred {
            starredListenIds.insert(listenId)
        } else {
            starredListenIds.remove(listenId)
        }
        UserDefaults.standard.set(Array(starredListenIds), forKey: Self.starredDefaultsKey)
    }

    var activeLyricIndex: Int? {
        guard !lyricLines.isEmpty else { return nil }
        var match: Int?
        for (idx, line) in lyricLines.enumerated() {
            guard let t = line.time else { continue }
            if t <= currentTime + 0.25 {
                match = idx
            } else {
                break
            }
        }
        return match
    }

    func play(track: TingTrackPayload, in newQueue: [TingTrackPayload], workspace: NativeWorkspace?) {
        let effectiveQueue = newQueue.isEmpty ? [track] : newQueue
        queue = effectiveQueue
        if let idx = effectiveQueue.firstIndex(where: { $0.listenId == track.listenId && $0.title == track.title }) {
            currentIndex = idx
        } else {
            queue.insert(track, at: 0)
            currentIndex = 0
        }
        if track.isLiked == true {
            likedListenIds.insert(track.listenId)
        }
        startPlayback(for: track, workspace: workspace)
    }

    private func bindWorkspace(_ workspace: NativeWorkspace?) {
        guard let workspace else { return }
        if let activeAccount, activeAccount != workspace.account {
            likedListenIds.removeAll()
            playlistListenIds.removeAll()
            userConfig = nil
            syncItems.removeAll()
            syncBufferBase64 = nil
        }
        activeWorkspace = workspace
        activeAccount = workspace.account
    }

    private func startPlayback(for track: TingTrackPayload, workspace: NativeWorkspace?) {
        bindWorkspace(workspace)
        let token = UUID()
        playRequestToken = token
        cleanupPlayerOnly()
        currentTrack = track
        currentTime = 0
        duration = Double(track.durationMs) / 1000.0
        lyricText = nil
        lyricLines = []
        translateLyricText = nil
        translateLyricLines = []
        statusNotice = nil
        tryWording = nil
        isResolvingUrl = true

        Task { [weak self, weak workspace] in
            guard let self else { return }
            let cachedURL = TingOfflineCacheManager.shared.localFileURL(for: track.listenId)
            var resolvedUrlStr: String? = cachedURL?.absoluteString
            var resolvedTryWording: String?
            var resolvedUnplayable: String?
            var resolvedDurationMs = track.durationMs
            var resolvedTtsText: String?

            if cachedURL == nil, let workspace, workspace.phase == .connected, !track.listenId.isEmpty {
                let res = await workspace.callMobileFeature("ting_action", params: [
                    "op": "play",
                    "listen_id": track.listenId,
                    "item_type": track.itemType ?? 0,
                    "title": track.title,
                    "author": track.author,
                    "web_url": track.webUrl ?? "",
                ])
                if case .success(let reply) = res, let info = reply.ting?.playInfo {
                    resolvedUrlStr = info.playUrl
                    resolvedTryWording = info.tryWording
                    resolvedUnplayable = info.unplayableMsg
                    if info.durationMs > 0 {
                        resolvedDurationMs = info.durationMs
                    }
                    resolvedTtsText = info.ttsText ?? reply.ting?.lyric
                    if info.isNoCopyright && (resolvedUrlStr == nil || resolvedUrlStr?.isEmpty == true) {
                        resolvedUnplayable = resolvedUnplayable ?? AppLanguage.text("暂无版权或当前不可播放")
                    }
                } else if case .failure(let err) = res {
                    resolvedUnplayable = err.message
                }
            }

            if resolvedUrlStr == nil, let fallback = track.audioUrl, !fallback.isEmpty {
                resolvedUrlStr = fallback
            }

            guard playRequestToken == token else { return }
            isResolvingUrl = false
            tryWording = resolvedTryWording
            if resolvedDurationMs > 0 {
                duration = Double(resolvedDurationMs) / 1000.0
            }

            if let tts = resolvedTtsText, !tts.isEmpty {
                lyricText = tts
                lyricLines = parseTingLyrics(tts)
            } else {
                Task { [weak self, weak workspace] in
                    await self?.loadLyrics(for: track, token: token, workspace: workspace)
                }
            }

            let playbackURL = cachedURL ?? resolvedUrlStr.flatMap(URL.init(string:))
            guard let url = playbackURL else {
                isPlaying = false
                statusNotice = resolvedUnplayable ?? AppLanguage.text("未能获取到可播放音频地址")
                return
            }

            statusNotice = cachedURL != nil ? AppLanguage.text("离线缓存播放中") : resolvedUnplayable
            lastResolvedAudioURL = url.absoluteString
            isMiniOverlayHidden = false
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .default)
            try? AVAudioSession.sharedInstance().setActive(true)

            let item = AVPlayerItem(url: url)
            let avPlayer = AVPlayer(playerItem: item)
            player = avPlayer

            timeObserver = avPlayer.addPeriodicTimeObserver(
                forInterval: CMTime(seconds: 0.5, preferredTimescale: 600),
                queue: .main
            ) { [weak self] time in
                guard let self else { return }
                Task { @MainActor in
                    self.currentTime = max(0, time.seconds)
                    if let itemDur = self.player?.currentItem?.duration.seconds,
                       itemDur.isFinite && itemDur > 0 {
                        self.duration = itemDur
                    }
                }
            }

            endObserver = NotificationCenter.default.addObserver(
                forName: .AVPlayerItemDidPlayToEndTime,
                object: item,
                queue: .main
            ) { [weak self, weak workspace] _ in
                guard let self else { return }
                Task { @MainActor [weak self, weak workspace] in
                    guard let self else { return }
                    let ws = workspace ?? self.activeWorkspace
                    if self.sleepTimerOption == .endOfTrack {
                        self.sleepTimerOption = .off
                        self.sleepRemainingSeconds = 0
                        self.player?.pause()
                        self.isPlaying = false
                        self.statusNotice = AppLanguage.text("播完当前曲目，已自动暂停")
                    } else if self.playMode == .singleLoop, let current = self.currentTrack {
                        self.startPlayback(for: current, workspace: ws)
                    } else if self.playMode == .sequence,
                              self.autoPlayRecommend,
                              self.currentIndex + 1 >= self.queue.count {
                        await self.fetchRecommendedNextAndPlay(workspace: ws)
                    } else {
                        self.playNext(workspace: ws)
                    }
                }
            }

            avPlayer.play()
            if abs(playbackRate - 1.0) > 0.01 {
                avPlayer.rate = playbackRate
            }
            isPlaying = true
        }
    }

    private func loadLyrics(for track: TingTrackPayload, token: UUID, workspace: NativeWorkspace?) async {
        guard let workspace, workspace.phase == .connected, !track.listenId.isEmpty else { return }
        if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: [
            "op": "lyric",
            "listen_id": track.listenId,
        ]) {
            guard playRequestToken == token else { return }
            if let text = reply.ting?.lyric, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                lyricText = text
                lyricLines = parseTingLyrics(text)
            }
            if let trans = reply.ting?.translateLyric, !trans.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                translateLyricText = trans
                translateLyricLines = parseTingLyrics(trans)
            }
        }
    }

    func togglePlayPause(workspace: NativeWorkspace?) {
        guard let track = currentTrack else { return }
        isMiniOverlayHidden = false
        if player == nil {
            startPlayback(for: track, workspace: workspace)
        } else if isPlaying {
            player?.pause()
            isPlaying = false
        } else {
            player?.play()
            if abs(playbackRate - 1.0) > 0.01 {
                player?.rate = playbackRate
            }
            isPlaying = true
        }
    }

    func seek(to seconds: Double) {
        guard let player else { return }
        let clamped = duration > 0 ? min(max(0, seconds), duration) : max(0, seconds)
        let target = CMTime(seconds: clamped, preferredTimescale: 600)
        player.seek(to: target)
        currentTime = clamped
    }

    func setPlaybackRate(_ rate: Float) {
        let clamped = min(max(rate, 0.5), 2.0)
        playbackRate = clamped
        if isPlaying {
            player?.rate = clamped
        }
    }

    func skip(by seconds: Double) {
        seek(to: currentTime + seconds)
    }

    func seekToLyric(_ line: TingLyricLine) {
        guard let t = line.time else { return }
        seek(to: max(0, t))
        if !isPlaying {
            player?.play()
            if abs(playbackRate - 1.0) > 0.01 {
                player?.rate = playbackRate
            }
            isPlaying = true
        }
    }

    func fetchRecommendedNextAndPlay(workspace: NativeWorkspace?) async {
        guard let workspace, workspace.phase == .connected, let cur = currentTrack else {
            playNext(workspace: workspace)
            return
        }
        var params: [String: Any] = [
            "op": "recommend_next",
            "listen_id": cur.listenId,
        ]
        if let cid = cur.categoryId, !cid.isEmpty {
            params["category_id"] = cid
        }
        if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: params),
           let more = reply.ting?.tracks,
           !more.isEmpty {
            let existing = Set(queue.map(\.listenId))
            let fresh = more.filter { !$0.listenId.isEmpty && !existing.contains($0.listenId) }
            if let nextTrack = fresh.first ?? more.first {
                queue.append(contentsOf: fresh.isEmpty ? [nextTrack] : fresh)
                if let idx = queue.firstIndex(where: { $0.id == nextTrack.id }) {
                    currentIndex = idx
                    startPlayback(for: queue[idx], workspace: workspace)
                    return
                }
            }
        }
        playNext(workspace: workspace)
    }

    func syncFromServer(workspace: NativeWorkspace?) async {
        guard let workspace, workspace.phase == .connected else { return }
        bindWorkspace(workspace)
        var params: [String: Any] = ["op": "sync"]
        if let syncBufferBase64, !syncBufferBase64.isEmpty {
            params["session_buffer_base64"] = syncBufferBase64
        }
        if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: params),
           let ting = reply.ting {
            if let items = ting.syncItems, !items.isEmpty {
                syncItems = items
            }
            if let buf = ting.syncBufferBase64, !buf.isEmpty {
                syncBufferBase64 = buf
            }
        }
    }

    func loadUserConfig(workspace: NativeWorkspace?) async {
        guard let workspace, workspace.phase == .connected else { return }
        bindWorkspace(workspace)
        if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: ["op": "get_user_config"]),
           let cfg = reply.ting?.userConfig {
            userConfig = cfg
        }
    }

    func saveUserConfig(_ cfg: TingUserConfigPayload, workspace: NativeWorkspace?) async {
        bindWorkspace(workspace)
        userConfig = cfg
        guard let workspace, workspace.phase == .connected else { return }
        let dict: [String: Any] = [
            "isPersonalizedRecommend": cfg.isPersonalizedRecommend,
            "isAutoPlayRelateVideo": cfg.isAutoPlayRelateVideo,
            "isShowInDropdown": cfg.isShowInDropdown,
            "useSqUrlInMobileNetwork": cfg.useSqUrlInMobileNetwork,
            "isSharedListenRadioVisibleToFriend": cfg.isSharedListenRadioVisibleToFriend,
        ]
        if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: [
            "op": "set_user_config",
            "user_config": dict,
        ]) {
            if let msg = reply.ting?.toastMessage {
                statusNotice = msg
            }
        }
    }

    func playNext(workspace: NativeWorkspace?) {
        guard !queue.isEmpty else {
            isPlaying = false
            return
        }
        var nextIdx = (currentIndex + 1) % queue.count
        if playMode == .shuffle, queue.count > 1 {
            repeat { nextIdx = Int.random(in: 0..<queue.count) } while nextIdx == currentIndex
        }
        currentIndex = nextIdx
        startPlayback(for: queue[nextIdx], workspace: workspace)
    }

    func playShuffled(_ tracks: [TingTrackPayload], workspace: NativeWorkspace?) {
        guard let first = tracks.randomElement() else { return }
        playMode = .shuffle
        play(track: first, in: tracks, workspace: workspace)
    }

    func playPrevious(workspace: NativeWorkspace?) {
        guard !queue.isEmpty else { return }
        if currentTime > 5 {
            seek(to: 0)
            return
        }
        let prevIdx = (currentIndex - 1 + queue.count) % queue.count
        currentIndex = prevIdx
        startPlayback(for: queue[prevIdx], workspace: workspace)
    }

    func toggleLike(track: TingTrackPayload, workspace: NativeWorkspace?) async {
        guard let workspace, workspace.phase == .connected, !track.listenId.isEmpty else { return }
        bindWorkspace(workspace)
        let currentlyLiked = likedListenIds.contains(track.listenId) || (track.isLiked == true)
        let cancel = currentlyLiked
        switch await workspace.callMobileFeature("ting_action", params: [
            "op": "like",
            "listen_id": track.listenId,
            "cancel_like": cancel,
        ]) {
        case .success:
            if cancel {
                likedListenIds.remove(track.listenId)
            } else {
                likedListenIds.insert(track.listenId)
            }
        case .failure(let err):
            statusNotice = err.message
        }
    }

    func addToLaterPlaylist(track: TingTrackPayload, workspace: NativeWorkspace?) async {
        guard let workspace, workspace.phase == .connected, !track.listenId.isEmpty else { return }
        bindWorkspace(workspace)
        let added = playlistListenIds.contains(track.listenId)
        var params: [String: Any] = [
            "op": "modify_listen_later",
            "listen_id": track.listenId,
            "cancel_like": added,
            "item_type": track.itemType ?? 0,
            "title": track.title,
            "author": track.author,
        ]
        if let web = track.webUrl, !web.isEmpty {
            params["web_url"] = web
        }
        switch await workspace.callMobileFeature("ting_action", params: params) {
        case .success:
            if added {
                playlistListenIds.remove(track.listenId)
                statusNotice = AppLanguage.text("已从稍后听移除")
            } else {
                playlistListenIds.insert(track.listenId)
                statusNotice = AppLanguage.text("已加入稍后听")
            }
        case .failure(let err):
            statusNotice = err.message
        }
    }

    func isLiked(_ track: TingTrackPayload) -> Bool {
        likedListenIds.contains(track.listenId) || (track.isLiked == true && !likedListenIds.contains("__unliked_\(track.listenId)"))
    }

    func handleWorkspaceRetired(_ workspace: NativeWorkspace) {
        let matchesInstance = (activeWorkspace === workspace)
        let matchesAccount = (activeAccount != nil && activeAccount == workspace.account)
        guard matchesInstance || matchesAccount else { return }
        stopAndCleanup()
        activeWorkspace = nil
        activeAccount = nil
        currentTrack = nil
        queue.removeAll()
        currentIndex = 0
        currentTime = 0
        duration = 0
        lyricText = nil
        lyricLines.removeAll()
        translateLyricText = nil
        translateLyricLines.removeAll()
        statusNotice = nil
        tryWording = nil
        likedListenIds.removeAll()
        playlistListenIds.removeAll()
        userConfig = nil
        syncItems.removeAll()
        syncBufferBase64 = nil
        lastResolvedAudioURL = nil
        isResolvingUrl = false
        showFullPlayer = false
    }

    func stopAndCleanup() {
        playRequestToken = UUID()
        sleepTimerTask?.cancel()
        sleepTimerTask = nil
        sleepTimerOption = .off
        sleepRemainingSeconds = 0
        cleanupPlayerOnly()
        isPlaying = false
    }

    private func cleanupPlayerOnly() {
        if let obs = timeObserver, let p = player {
            p.removeTimeObserver(obs)
        }
        timeObserver = nil
        if let endObs = endObserver {
            NotificationCenter.default.removeObserver(endObs)
        }
        endObserver = nil
        player?.pause()
        player = nil
    }
}

private let tingWeChatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

private struct TingArtworkView: View {
    let urlString: String?
    let size: CGFloat
    var cornerRadius: CGFloat = 10
    var fallbackIcon: String = "music.note"

    var body: some View {
        Group {
            if let urlString, let url = URL(string: urlString) {
                AsyncImage(url: url) { phase in
                    switch phase {
                    case .success(let image):
                        image.resizable().scaledToFill()
                    default:
                        placeholder
                    }
                }
            } else {
                placeholder
            }
        }
        .frame(width: size, height: size)
        .clipShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
    }

    private var placeholder: some View {
        ZStack {
            LinearGradient(
                colors: [Color.teal.opacity(0.45), tingWeChatGreen.opacity(0.28)],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
            Image(systemName: fallbackIcon)
                .font(.system(size: size * 0.34, weight: .medium))
                .foregroundStyle(.white.opacity(0.85))
        }
    }
}

private struct TingFriendAvatarStack: View {
    let avatarUrls: [String]
    var avatarSize: CGFloat = 20

    var body: some View {
        if !avatarUrls.isEmpty {
            HStack(spacing: -(avatarSize * 0.3)) {
                ForEach(Array(avatarUrls.prefix(3).enumerated()), id: \.offset) { idx, raw in
                    if let url = URL(string: raw) {
                        AsyncImage(url: url) { phase in
                            if case .success(let image) = phase {
                                image.resizable().scaledToFill()
                            } else {
                                Circle().fill(Color(.systemGray4))
                            }
                        }
                        .frame(width: avatarSize, height: avatarSize)
                        .clipShape(Circle())
                        .overlay(Circle().stroke(Color(.systemBackground), lineWidth: 1.5))
                        .zIndex(Double(3 - idx))
                    }
                }
            }
        }
    }
}

private struct TingCardCoverView: View {
    let card: TingCardPayload
    let size: CGFloat
    var cornerRadius: CGFloat = 12
    var fallbackIcon: String = "music.note.list"

    private var effectiveCover: String? {
        card.coverUrl ?? card.previewTracks.compactMap(\.coverUrl).first
    }

    private var collageUrls: [String] {
        if let others = card.otherCovers, others.count >= 2 {
            return Array(others.prefix(4))
        }
        let preview = card.previewTracks.compactMap(\.coverUrl)
        return preview.count >= 2 ? Array(preview.prefix(4)) : []
    }

    var body: some View {
        if let cover = effectiveCover {
            TingArtworkView(urlString: cover, size: size, cornerRadius: cornerRadius, fallbackIcon: fallbackIcon)
        } else if collageUrls.count >= 2 {
            let half = size / 2
            VStack(spacing: 0) {
                HStack(spacing: 0) {
                    TingArtworkView(urlString: collageUrls[0], size: half, cornerRadius: 0, fallbackIcon: fallbackIcon)
                    TingArtworkView(urlString: collageUrls[1], size: half, cornerRadius: 0, fallbackIcon: fallbackIcon)
                }
                HStack(spacing: 0) {
                    TingArtworkView(urlString: collageUrls.count > 2 ? collageUrls[2] : collageUrls[1], size: half, cornerRadius: 0, fallbackIcon: fallbackIcon)
                    TingArtworkView(urlString: collageUrls.count > 3 ? collageUrls[3] : collageUrls[0], size: half, cornerRadius: 0, fallbackIcon: fallbackIcon)
                }
            }
            .frame(width: size, height: size)
            .clipShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
        } else {
            TingArtworkView(urlString: nil, size: size, cornerRadius: cornerRadius, fallbackIcon: fallbackIcon)
        }
    }
}

private struct TingHeroCardView: View {
    let card: TingCardPayload
    let isAudioTab: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 7) {
                ZStack(alignment: .bottomLeading) {
                    TingCardCoverView(
                        card: card,
                        size: 154,
                        cornerRadius: 14,
                        fallbackIcon: isAudioTab ? "waveform" : "music.note.list"
                    )

                    LinearGradient(
                        colors: [.clear, Color.black.opacity(0.45)],
                        startPoint: .center,
                        endPoint: .bottom
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))

                    if let avatars = card.friendAvatars, !avatars.isEmpty {
                        VStack {
                            HStack {
                                TingFriendAvatarStack(avatarUrls: avatars, avatarSize: 22)
                                    .padding(8)
                                Spacer()
                            }
                            Spacer()
                        }
                    }

                    HStack {
                        if card.itemCount > 0 {
                            Text("\(card.itemCount)\(AppLanguage.text("首"))")
                                .font(.caption2.weight(.medium))
                                .foregroundStyle(.white.opacity(0.92))
                                .padding(.horizontal, 7)
                                .padding(.vertical, 3)
                                .background(Color.black.opacity(0.35), in: Capsule())
                        }
                        Spacer()
                        Image(systemName: "play.fill")
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(.white)
                            .frame(width: 28, height: 28)
                            .background(.ultraThinMaterial, in: Circle())
                    }
                    .padding(9)
                }
                .frame(width: 154, height: 154)

                Text(card.title)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.primary)
                    .lineLimit(2)
                    .multilineTextAlignment(.leading)

                let sub = !card.subTitle.isEmpty ? card.subTitle : (card.recommendDesc ?? "")
                if !sub.isEmpty && sub != card.title {
                    Text(sub)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
            }
            .frame(width: 154, alignment: .leading)
        }
        .buttonStyle(.plain)
    }
}

private struct TingSquareCardView: View {
    let card: TingCardPayload
    let isAudioTab: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 6) {
                ZStack(alignment: .bottomTrailing) {
                    TingCardCoverView(
                        card: card,
                        size: 120,
                        cornerRadius: 12,
                        fallbackIcon: isAudioTab ? "waveform" : "music.note.list"
                    )
                    if let avatars = card.friendAvatars, !avatars.isEmpty {
                        VStack {
                            HStack {
                                TingFriendAvatarStack(avatarUrls: avatars, avatarSize: 18)
                                    .padding(6)
                                Spacer()
                            }
                            Spacer()
                        }
                    }
                    Image(systemName: "play.fill")
                        .font(.system(size: 10, weight: .bold))
                        .foregroundStyle(.white)
                        .frame(width: 24, height: 24)
                        .background(Color.black.opacity(0.45), in: Circle())
                        .padding(7)
                }
                .frame(width: 120, height: 120)

                Text(card.title)
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.primary)
                    .lineLimit(2)
                    .multilineTextAlignment(.leading)

                let sub = !card.subTitle.isEmpty ? card.subTitle : (card.recommendDesc ?? "")
                if !sub.isEmpty && sub != card.title {
                    Text(sub)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                } else if card.itemCount > 0 {
                    Text("\(card.itemCount)\(AppLanguage.text("首"))")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            .frame(width: 120, alignment: .leading)
        }
        .buttonStyle(.plain)
    }
}

@MainActor
private enum TingChannelTab: Int, CaseIterable, Identifiable {
    case music = 0
    case audio = 1
    case mine = 2
    case search = 3
    var id: Int { rawValue }
}

private struct TingIndexedRow<Value>: Identifiable {
    let id: String
    let index: Int
    let value: Value
}

struct TingAudioHubPanel: View {
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil

    @ObservedObject private var player = TingAudioPlayerController.shared
    @State private var tab: TingChannelTab = .music
    @State private var prevNonSearchTab: TingChannelTab = .music
    @State private var showSettingsSheet = false
    @State private var suggestions: [String] = []
    @State private var suggestTask: Task<Void, Never>? = nil
    @State private var tingSearchHistory: [String] = UserDefaults.standard.stringArray(forKey: "xm.ting.searchHistory") ?? []
    @State private var musicSections: [TingSectionPayload] = []
    @State private var musicTracks: [TingTrackPayload] = []
    @State private var audioSections: [TingSectionPayload] = []
    @State private var audioTracks: [TingTrackPayload] = []
    @State private var userSections: [TingSectionPayload] = []
    @State private var searchQuery = ""
    @State private var searchType = 1
    @State private var searchSections: [TingSectionPayload] = []
    @State private var searchTracks: [TingTrackPayload] = []
    @State private var loadingTabs: Set<TingChannelTab> = []
    @State private var errorByTab: [TingChannelTab: String] = [:]
    @State private var activeCard: TingCardPayload?
    @State private var showCreateAlbum = false
    @State private var newAlbumName = ""
    @State private var musicHasMore = false
    @State private var musicBuf: String?
    @State private var audioHasMore = false
    @State private var audioBuf: String?
    @State private var searchHasMore = false
    @State private var searchBuf: String?
    @State private var loadingMore = false
    @State private var showOfflineCacheSheet = false
    @ObservedObject private var offlineCache = TingOfflineCacheManager.shared

    var body: some View {
        let isCurrentLoading = loadingTabs.contains(tab)
        let currentError = errorByTab[tab]
        VStack(spacing: 0) {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 22) {
                    if isCurrentLoading && currentTabIsEmpty {
                        HStack(spacing: 10) {
                            ProgressView()
                            Text(AppLanguage.text("正在加载听一听…"))
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                        .frame(maxWidth: .infinity, alignment: .center)
                        .padding(.vertical, 40)
                    } else if let currentError, currentTabIsEmpty {
                        ContentUnavailableView(
                            AppLanguage.text("加载失败"),
                            systemImage: "exclamationmark.triangle",
                            description: Text(currentError)
                        )
                        .padding(.top, 24)
                    } else {
                        switch tab {
                        case .music:
                            discoverContent(
                                sections: musicSections,
                                tracks: musicTracks,
                                emptyTitle: "暂无音乐推荐",
                                emptyDesc: "连接微信账号后可收听推荐歌单与音乐。"
                            )
                        case .audio:
                            discoverContent(
                                sections: audioSections,
                                tracks: audioTracks,
                                emptyTitle: "暂无音频推荐",
                                emptyDesc: "连接微信账号后可收听播客、有声书与文章朗读。"
                            )
                        case .mine:
                            userPageContent
                        case .search:
                            searchContent
                        }
                        if currentHasMore {
                            Button {
                                Task { await loadMoreCurrent() }
                            } label: {
                                HStack {
                                    Spacer()
                                    if loadingMore { ProgressView() } else { Text(AppLanguage.text("加载更多")) }
                                    Spacer()
                                }
                                .padding(.vertical, 10)
                            }
                            .disabled(loadingMore)
                        }
                    }
                }
                .padding(.vertical, 12)
            }
            .id(tab)
            .clipped()
            .background(Color(.systemGroupedBackground))
            .safeAreaInset(edge: .top, spacing: 0) {
                VStack(spacing: 0) {
                    tingChannelTabBar
                    if tab == .search {
                        tingSearchHeader(isCurrentLoading: isCurrentLoading)
                    }
                    Divider().opacity(0.6)
                }
                .background(Color(.systemBackground))
                .zIndex(10)
            }
            .refreshable {
                let task = Task { @MainActor in
                    await reloadCurrentTab(force: true)
                }
                await task.value
            }

            if let track = player.currentTrack {
                TingMiniPlayerBar(player: player, track: track, workspace: workspace)
            }
        }
        .navigationTitle(AppLanguage.text("听一听"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .toolbar {
            ToolbarItemGroup(placement: .primaryAction) {
                Button {
                    showOfflineCacheSheet = true
                } label: {
                    Image(systemName: offlineCache.entries.isEmpty ? "arrow.down.circle" : "arrow.down.circle.fill")
                }
                .accessibilityLabel(AppLanguage.text("已缓存曲目"))
                Button {
                    showSettingsSheet = true
                } label: {
                    Image(systemName: "gearshape")
                }
                .accessibilityLabel(AppLanguage.text("听一听设置与同步"))
                if tab == .mine {
                    Button {
                        showCreateAlbum = true
                    } label: {
                        Image(systemName: "plus")
                    }
                }
                Button {
                    Task { await reloadCurrentTab(force: true) }
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
                .disabled(isCurrentLoading)
            }
        }
        .sheet(isPresented: $showOfflineCacheSheet) {
            TingOfflineCacheSheet(player: player, workspace: workspace)
        }
        .sheet(isPresented: $showSettingsSheet) {
            TingSettingsAndSyncSheet(player: player, workspace: workspace)
        }
        .alert(AppLanguage.text("新建歌单"), isPresented: $showCreateAlbum) {
            TextField(AppLanguage.text("输入歌单名称"), text: $newAlbumName)
            Button(AppLanguage.text("创建")) {
                let name = newAlbumName.trimmingCharacters(in: .whitespacesAndNewlines)
                newAlbumName = ""
                guard !name.isEmpty, let workspace, workspace.phase == .connected else { return }
                Task {
                    _ = await workspace.callMobileFeature("ting_advanced_action", params: [
                        "op": "create_album",
                        "name": name,
                    ])
                    await loadUserPage()
                }
            }
            Button(AppLanguage.text("取消"), role: .cancel) { newAlbumName = "" }
        }
        .navigationDestination(item: $activeCard) { card in
            TingCategoryDetailView(card: card, workspace: workspace, store: store, player: player)
        }
        .sheet(isPresented: $player.showFullPlayer) {
            TingFullPlayerSheet(player: player, workspace: workspace, store: store)
        }
        .task {
            if musicSections.isEmpty && musicTracks.isEmpty {
                await loadDiscover(audio: false)
            }
            if player.userConfig == nil {
                await player.loadUserConfig(workspace: workspace)
            }
        }
        .onChange(of: tab) { _, next in
            Task {
                switch next {
                case .music where musicSections.isEmpty && musicTracks.isEmpty:
                    await loadDiscover(audio: false)
                case .audio where audioSections.isEmpty && audioTracks.isEmpty:
                    await loadDiscover(audio: true)
                case .mine where userSections.isEmpty:
                    await loadUserPage()
                default:
                    break
                }
            }
        }
        .onDisappear {
            suggestTask?.cancel()
        }
    }

    @ViewBuilder
    private func tingSearchHeader(isCurrentLoading: Bool) -> some View {
        HStack(spacing: 8) {
            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(.secondary)
                TextField(AppLanguage.text("搜索歌曲、歌手、歌单、播客"), text: $searchQuery)
                    .submitLabel(.search)
                    .onSubmit {
                        suggestions = []
                        Task { await runSearch() }
                    }
                    .onChange(of: searchQuery) { _, next in
                        scheduleSuggestions(for: next)
                    }
                if !searchQuery.isEmpty {
                    Button {
                        searchQuery = ""
                        suggestions = []
                        searchSections = []
                        searchTracks = []
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(Color(.secondarySystemGroupedBackground))
            .clipShape(Capsule())

            Button(AppLanguage.text("搜索")) {
                Task { await runSearch() }
            }
            .buttonStyle(.borderedProminent)
            .tint(tingWeChatGreen)
            .clipShape(Capsule())
            .disabled(searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || isCurrentLoading)
        }
        .padding(.horizontal)
        .padding(.top, 10)
        .padding(.bottom, 8)

        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                searchTypePill(1, "综合")
                searchTypePill(2, "单曲")
                searchTypePill(3, "歌手")
                searchTypePill(4, "专辑")
                searchTypePill(7, "歌单")
                searchTypePill(5, "音频")
                searchTypePill(6, "公众号")
            }
            .padding(.horizontal)
            .padding(.bottom, 8)
        }
    }

    private func channelTabButton(_ target: TingChannelTab, _ label: String.LocalizationValue) -> some View {
        let selected = tab == target
        return Button {
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
            prevNonSearchTab = target
            tab = target
        } label: {
            VStack(spacing: 5) {
                Text(AppLanguage.text(label))
                    .font(selected ? .body.weight(.semibold) : .subheadline)
                    .foregroundStyle(selected ? tingWeChatGreen : .secondary)
                Capsule()
                    .fill(selected ? tingWeChatGreen : .clear)
                    .frame(width: 22, height: 3)
            }
            .frame(minWidth: 56, minHeight: 42)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private var tingChannelTabBar: some View {
        HStack(spacing: 4) {
            Color.clear
                .frame(width: 36, height: 36)
                .allowsHitTesting(false)
            Spacer(minLength: 0)
            HStack(spacing: 4) {
                channelTabButton(.music, "音乐")
                channelTabButton(.audio, "音频")
                channelTabButton(.mine, "我的")
            }
            Spacer(minLength: 0)
            Button {
                UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
                if tab == .search {
                    tab = prevNonSearchTab
                } else {
                    if tab != .search { prevNonSearchTab = tab }
                    tab = .search
                }
            } label: {
                Image(systemName: tab == .search ? "xmark.circle.fill" : "magnifyingglass")
                    .font(.body.weight(.medium))
                    .foregroundStyle(tab == .search ? tingWeChatGreen : .primary)
                    .frame(width: 36, height: 36)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(AppLanguage.text(tab == .search ? "退出搜索" : "搜索听一听"))
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 2)
        .background(Color(.systemBackground))
    }

    private var currentHasMore: Bool {
        switch tab {
        case .music: return musicHasMore && musicBuf != nil
        case .audio: return audioHasMore && audioBuf != nil
        case .search: return searchHasMore && searchBuf != nil
        case .mine: return false
        }
    }

    private func loadMoreCurrent() async {
        guard !loadingMore else { return }
        loadingMore = true
        defer { loadingMore = false }
        switch tab {
        case .music: await loadDiscover(audio: false, more: true)
        case .audio: await loadDiscover(audio: true, more: true)
        case .search: await runSearch(more: true)
        case .mine: break
        }
    }

    private func mergedSections(_ old: [TingSectionPayload], _ new: [TingSectionPayload]) -> [TingSectionPayload] {
        var out = old
        for sec in new {
            if let idx = out.firstIndex(where: { $0.sectionId == sec.sectionId }) {
                let prev = out[idx]
                let cards = prev.cards + sec.cards.filter { c in !prev.cards.contains(where: { $0.cardId == c.cardId }) }
                let tracks = prev.tracks + sec.tracks.filter { t in !prev.tracks.contains(where: { $0.listenId == t.listenId }) }
                out[idx] = TingSectionPayload(sectionId: prev.sectionId, title: prev.title, subTitle: prev.subTitle, cards: cards, tracks: tracks)
            } else {
                out.append(sec)
            }
        }
        return out
    }

    private func mergedTracks(_ old: [TingTrackPayload], _ new: [TingTrackPayload]) -> [TingTrackPayload] {
        old + new.filter { t in !old.contains(where: { $0.listenId == t.listenId }) }
    }

    private var currentTabIsEmpty: Bool {
        switch tab {
        case .music: return musicSections.isEmpty && musicTracks.isEmpty
        case .audio: return audioSections.isEmpty && audioTracks.isEmpty
        case .mine: return userSections.isEmpty
        case .search: return searchSections.isEmpty && searchTracks.isEmpty
        }
    }

    @ViewBuilder
    private func discoverContent(
        sections: [TingSectionPayload],
        tracks: [TingTrackPayload],
        emptyTitle: String.LocalizationValue,
        emptyDesc: String.LocalizationValue
    ) -> some View {
        if sections.isEmpty && tracks.isEmpty {
            ContentUnavailableView(
                AppLanguage.text(emptyTitle),
                systemImage: "headphones",
                description: Text(AppLanguage.text(emptyDesc))
            )
            .padding(.top, 28)
        } else {
            let indexedSections = sections.enumerated().map { idx, sec in
                TingIndexedRow(id: "\(tab.rawValue)_sec_\(idx)_\(sec.sectionId)", index: idx, value: sec)
            }
            ForEach(indexedSections) { secRow in
                let sIdx = secRow.index
                let section = secRow.value
                VStack(alignment: .leading, spacing: 12) {
                    sectionHeader(title: section.title, subTitle: section.subTitle)

                    if !section.cards.isEmpty {
                        let indexedCards = section.cards.enumerated().map { cIdx, card in
                            TingIndexedRow(id: "\(secRow.id)_card_\(cIdx)_\(card.cardId)", index: cIdx, value: card)
                        }
                        ScrollView(.horizontal, showsIndicators: false) {
                            LazyHStack(alignment: .top, spacing: 12) {
                                ForEach(indexedCards) { cardRow in
                                    let card = cardRow.value
                                    if sIdx == 0 {
                                        TingHeroCardView(card: card, isAudioTab: tab == .audio) {
                                            activeCard = card
                                        }
                                    } else {
                                        TingSquareCardView(card: card, isAudioTab: tab == .audio) {
                                            activeCard = card
                                        }
                                    }
                                }
                            }
                            .padding(.horizontal)
                        }
                    }

                    if !section.tracks.isEmpty {
                        let indexedTracks = section.tracks.enumerated().map { tIdx, trk in
                            TingIndexedRow(id: "\(secRow.id)_trk_\(tIdx)_\(trk.listenId)", index: tIdx, value: trk)
                        }
                        VStack(spacing: 0) {
                            ForEach(indexedTracks) { trkRow in
                                let idx = trkRow.index
                                let track = trkRow.value
                                TingTrackRowView(
                                    track: track,
                                    queue: section.tracks,
                                    player: player,
                                    workspace: workspace
                                )
                                if idx + 1 < section.tracks.count {
                                    Divider().padding(.leading, 72)
                                }
                            }
                        }
                        .background(Color(.secondarySystemGroupedBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                        .padding(.horizontal)
                    }
                }
            }

            if sections.isEmpty && !tracks.isEmpty {
                let indexedStandalone = tracks.enumerated().map { tIdx, trk in
                    TingIndexedRow(id: "\(tab.rawValue)_solo_\(tIdx)_\(trk.listenId)", index: tIdx, value: trk)
                }
                VStack(spacing: 0) {
                    ForEach(indexedStandalone) { trkRow in
                        let idx = trkRow.index
                        let track = trkRow.value
                        TingTrackRowView(
                            track: track,
                            queue: tracks,
                            player: player,
                            workspace: workspace
                        )
                        if idx + 1 < tracks.count {
                            Divider().padding(.leading, 72)
                        }
                    }
                }
                .background(Color(.secondarySystemGroupedBackground))
                .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                .padding(.horizontal)
            }
        }
    }

    @ViewBuilder
    private var userPageContent: some View {
        if userSections.isEmpty {
            ContentUnavailableView(
                AppLanguage.text("暂无我的音乐"),
                systemImage: "music.note.house",
                description: Text(AppLanguage.text("连接微信账号后可查看我喜欢的音乐、歌单、稍后听与最近播放。"))
            )
            .padding(.top, 28)
        } else {
            let indexedUserSections = userSections.enumerated().map { idx, sec in
                TingIndexedRow(id: "mine_sec_\(idx)_\(sec.sectionId)", index: idx, value: sec)
            }
            ForEach(indexedUserSections) { secRow in
                let sIdx = secRow.index
                let section = secRow.value
                VStack(alignment: .leading, spacing: 10) {
                    sectionHeader(title: section.title, subTitle: section.subTitle)
                    if sIdx == 0 && !section.cards.isEmpty {
                        let gridCards = Array(section.cards.prefix(4)).enumerated().map { cIdx, card in
                            TingIndexedRow(id: "\(secRow.id)_grid_\(cIdx)_\(card.cardId)", index: cIdx, value: card)
                        }
                        let extraCardsRaw = Array(section.cards.dropFirst(4))
                        let extraCards = extraCardsRaw.enumerated().map { cIdx, card in
                            TingIndexedRow(id: "\(secRow.id)_extra_\(cIdx)_\(card.cardId)", index: cIdx, value: card)
                        }
                        LazyVGrid(
                            columns: [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)],
                            spacing: 10
                        ) {
                            ForEach(gridCards) { cardRow in
                                let card = cardRow.value
                                Button {
                                    activeCard = card
                                } label: {
                                    HStack(spacing: 10) {
                                        TingArtworkView(
                                            urlString: card.coverUrl,
                                            size: 46,
                                            cornerRadius: 10,
                                            fallbackIcon: card.title.contains("喜欢") ? "heart.fill" : "music.note.list"
                                        )
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(card.title)
                                                .font(.subheadline.weight(.semibold))
                                                .foregroundStyle(.primary)
                                                .lineLimit(1)
                                            let meta = !card.subTitle.isEmpty
                                                ? card.subTitle
                                                : (card.itemCount > 0 ? "\(card.itemCount)\(AppLanguage.text("首"))" : "")
                                            if !meta.isEmpty {
                                                Text(meta)
                                                    .font(.caption2)
                                                    .foregroundStyle(.secondary)
                                                    .lineLimit(1)
                                            }
                                        }
                                        Spacer(minLength: 0)
                                    }
                                    .padding(10)
                                    .background(Color(.secondarySystemGroupedBackground))
                                    .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal)
                        if !extraCards.isEmpty {
                            VStack(spacing: 0) {
                                ForEach(extraCards) { cardRow in
                                    let idx = cardRow.index
                                    let card = cardRow.value
                                    Button {
                                        activeCard = card
                                    } label: {
                                        HStack(spacing: 12) {
                                            TingArtworkView(
                                                urlString: card.coverUrl,
                                                size: 52,
                                                cornerRadius: 10,
                                                fallbackIcon: card.title.contains("喜欢") ? "heart.fill" : "music.note.list"
                                            )
                                            VStack(alignment: .leading, spacing: 3) {
                                                Text(card.title)
                                                    .font(.body.weight(.medium))
                                                    .foregroundStyle(.primary)
                                                    .lineLimit(1)
                                                let meta = !card.subTitle.isEmpty
                                                    ? card.subTitle
                                                    : (card.itemCount > 0 ? "\(card.itemCount) \(AppLanguage.text("个内容"))" : "")
                                                if !meta.isEmpty {
                                                    Text(meta)
                                                        .font(.caption)
                                                        .foregroundStyle(.secondary)
                                                        .lineLimit(1)
                                                }
                                            }
                                            Spacer()
                                            if card.itemCount > 0 {
                                                Text("\(card.itemCount)")
                                                    .font(.subheadline)
                                                    .foregroundStyle(.secondary)
                                            }
                                            Image(systemName: "chevron.right")
                                                .font(.caption.weight(.semibold))
                                                .foregroundStyle(.tertiary)
                                        }
                                        .padding(.horizontal, 14)
                                        .padding(.vertical, 10)
                                    }
                                    .buttonStyle(.plain)
                                    if idx < extraCardsRaw.count - 1 {
                                        Divider().padding(.leading, 78)
                                    }
                                }
                            }
                            .background(Color(.secondarySystemGroupedBackground))
                            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                            .padding(.horizontal)
                        }
                    } else {
                        let indexedListCards = section.cards.enumerated().map { cIdx, card in
                            TingIndexedRow(id: "\(secRow.id)_list_\(cIdx)_\(card.cardId)", index: cIdx, value: card)
                        }
                        VStack(spacing: 0) {
                            ForEach(indexedListCards) { cardRow in
                                let idx = cardRow.index
                                let card = cardRow.value
                                Button {
                                    activeCard = card
                                } label: {
                                    HStack(spacing: 12) {
                                        TingArtworkView(
                                            urlString: card.coverUrl,
                                            size: 52,
                                            cornerRadius: 10,
                                            fallbackIcon: card.title.contains("喜欢") ? "heart.fill" : "music.note.list"
                                        )
                                        VStack(alignment: .leading, spacing: 3) {
                                            Text(card.title)
                                                .font(.body.weight(.medium))
                                                .foregroundStyle(.primary)
                                                .lineLimit(1)
                                            let meta = !card.subTitle.isEmpty
                                                ? card.subTitle
                                                : (card.itemCount > 0 ? "\(card.itemCount) \(AppLanguage.text("个内容"))" : "")
                                            if !meta.isEmpty {
                                                Text(meta)
                                                    .font(.caption)
                                                    .foregroundStyle(.secondary)
                                                    .lineLimit(1)
                                            }
                                        }
                                        Spacer()
                                        if card.itemCount > 0 {
                                            Text("\(card.itemCount)")
                                                .font(.subheadline)
                                                .foregroundStyle(.secondary)
                                        }
                                        Image(systemName: "chevron.right")
                                            .font(.caption.weight(.semibold))
                                            .foregroundStyle(.tertiary)
                                    }
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 10)
                                }
                                .buttonStyle(.plain)
                                if idx + 1 < section.cards.count {
                                    Divider().padding(.leading, 78)
                                }
                            }
                        }
                        .background(Color(.secondarySystemGroupedBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                        .padding(.horizontal)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var searchContent: some View {
        if !suggestions.isEmpty && searchTracks.isEmpty && searchSections.isEmpty {
            let indexedSuggestions = suggestions.enumerated().map { idx, sug in
                TingIndexedRow(id: "sug_\(idx)_\(sug)", index: idx, value: sug)
            }
            VStack(alignment: .leading, spacing: 0) {
                ForEach(indexedSuggestions) { sugRow in
                    let idx = sugRow.index
                    let sug = sugRow.value
                    Button {
                        searchQuery = sug
                        suggestions = []
                        Task { await runSearch() }
                    } label: {
                        HStack(spacing: 10) {
                            Image(systemName: "magnifyingglass")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            Text(sug)
                                .font(.subheadline)
                                .foregroundStyle(.primary)
                            Spacer()
                            Image(systemName: "arrow.up.left")
                                .font(.caption2)
                                .foregroundStyle(.tertiary)
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 11)
                    }
                    .buttonStyle(.plain)
                    if idx < suggestions.count - 1 {
                        Divider().padding(.leading, 38)
                    }
                }
            }
            .background(Color(.secondarySystemGroupedBackground))
            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
            .padding(.horizontal)
        } else if searchSections.isEmpty && searchTracks.isEmpty {
            VStack(alignment: .leading, spacing: 14) {
                if !tingSearchHistory.isEmpty && searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Text(AppLanguage.text("最近搜索"))
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.secondary)
                            Spacer()
                            Button(AppLanguage.text("清空")) {
                                tingSearchHistory = []
                                UserDefaults.standard.removeObject(forKey: "xm.ting.searchHistory")
                            }
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        }
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(tingSearchHistory, id: \.self) { term in
                                    Button {
                                        searchQuery = term
                                        suggestions = []
                                        Task { await runSearch() }
                                    } label: {
                                        Text(term)
                                            .font(.caption)
                                            .padding(.horizontal, 10)
                                            .padding(.vertical, 5)
                                            .background(Color(.secondarySystemGroupedBackground))
                                            .clipShape(Capsule())
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }
                    .padding(.horizontal)
                }
                ContentUnavailableView(
                    AppLanguage.text("搜索听一听"),
                    systemImage: "magnifyingglass",
                    description: Text(AppLanguage.text("输入歌曲名、歌手、歌单或播客关键词开始搜索。"))
                )
                .padding(.top, 18)
            }
        } else {
            discoverContent(
                sections: searchSections,
                tracks: searchTracks,
                emptyTitle: "未找到相关结果",
                emptyDesc: "换个关键词试试看。"
            )
        }
    }

    private func scheduleSuggestions(for raw: String) {
        suggestTask?.cancel()
        let q = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty, let workspace, workspace.phase == .connected else {
            suggestions = []
            return
        }
        suggestTask = Task {
            try? await Task.sleep(nanoseconds: 280_000_000)
            guard !Task.isCancelled else { return }
            if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: [
                "op": "search_sug",
                "query": q,
                "search_type": searchType,
            ]), !Task.isCancelled {
                suggestions = reply.ting?.suggestions ?? []
            }
        }
    }

    private func searchTypePill(_ id: Int, _ label: String.LocalizationValue) -> some View {
        let selected = searchType == id
        return Button {
            searchType = id
            if !searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Task { await runSearch() }
            }
        } label: {
            Text(AppLanguage.text(label))
                .font(.caption.weight(selected ? .semibold : .regular))
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(selected ? tingWeChatGreen : Color(.secondarySystemGroupedBackground))
                .foregroundStyle(selected ? Color.white : Color.primary)
                .clipShape(Capsule())
        }
        .buttonStyle(.plain)
    }

    private func sectionHeader(title: String, subTitle: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title)
                .font(.title3.bold())
            if !subTitle.isEmpty && subTitle != title {
                Text(subTitle)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(.horizontal)
    }

    private func reloadCurrentTab(force: Bool) async {
        switch tab {
        case .music: await loadDiscover(audio: false)
        case .audio: await loadDiscover(audio: true)
        case .mine: await loadUserPage()
        case .search:
            if force && !searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                await runSearch()
            }
        }
    }

    private func loadDiscover(audio: Bool, more: Bool = false) async {
        let targetTab: TingChannelTab = audio ? .audio : .music
        guard let workspace, workspace.phase == .connected else {
            errorByTab[targetTab] = AppLanguage.text("连接微信账号后可收听推荐歌单与音频。")
            return
        }
        if !more {
            guard !loadingTabs.contains(targetTab) else { return }
            loadingTabs.insert(targetTab)
        }
        errorByTab.removeValue(forKey: targetTab)
        defer { if !more { loadingTabs.remove(targetTab) } }
        let op = audio ? "audio_discover" : "discover"
        var params: [String: Any] = ["op": op]
        if more, let buf = audio ? audioBuf : musicBuf { params["session_buffer_base64"] = buf }
        switch await workspace.callMobileFeature("ting_action", params: params) {
        case .success(let reply):
            let secs = reply.ting?.sections ?? []
            let trks = reply.ting?.tracks ?? []
            if audio {
                audioSections = more ? mergedSections(audioSections, secs) : secs
                audioTracks = more ? mergedTracks(audioTracks, trks) : trks
                audioHasMore = reply.ting?.hasMore ?? false
                audioBuf = reply.ting?.sessionBufferBase64
            } else {
                musicSections = more ? mergedSections(musicSections, secs) : secs
                musicTracks = more ? mergedTracks(musicTracks, trks) : trks
                musicHasMore = reply.ting?.hasMore ?? false
                musicBuf = reply.ting?.sessionBufferBase64
            }
        case .failure(let err):
            errorByTab[targetTab] = err.message
        }
    }

    private func loadUserPage() async {
        guard let workspace, workspace.phase == .connected else {
            errorByTab[.mine] = AppLanguage.text("连接微信账号后可查看我的音乐与歌单。")
            return
        }
        guard !loadingTabs.contains(.mine) else { return }
        loadingTabs.insert(.mine)
        errorByTab.removeValue(forKey: .mine)
        defer { loadingTabs.remove(.mine) }
        switch await workspace.callMobileFeature("ting_action", params: ["op": "user_page"]) {
        case .success(let reply):
            userSections = reply.ting?.sections ?? []
        case .failure(let err):
            errorByTab[.mine] = err.message
        }
    }

    private func runSearch(more: Bool = false) async {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        suggestions = []
        if !more {
            var nextHistory = tingSearchHistory.filter { $0 != q }
            nextHistory.insert(q, at: 0)
            if nextHistory.count > 12 { nextHistory = Array(nextHistory.prefix(12)) }
            tingSearchHistory = nextHistory
            UserDefaults.standard.set(nextHistory, forKey: "xm.ting.searchHistory")
        }
        guard let workspace, workspace.phase == .connected else {
            errorByTab[.search] = AppLanguage.text("连接微信账号后可使用听一听搜索。")
            return
        }
        if !more {
            guard !loadingTabs.contains(.search) else { return }
            loadingTabs.insert(.search)
        }
        errorByTab.removeValue(forKey: .search)
        defer { if !more { loadingTabs.remove(.search) } }
        var params: [String: Any] = ["op": "search", "query": q, "search_type": searchType]
        if more, let buf = searchBuf { params["session_buffer_base64"] = buf }
        switch await workspace.callMobileFeature("ting_action", params: params) {
        case .success(let reply):
            let secs = reply.ting?.sections ?? []
            let trks = reply.ting?.tracks ?? []
            searchSections = more ? mergedSections(searchSections, secs) : secs
            searchTracks = more ? mergedTracks(searchTracks, trks) : trks
            searchHasMore = reply.ting?.hasMore ?? false
            searchBuf = reply.ting?.sessionBufferBase64
        case .failure(let err):
            errorByTab[.search] = err.message
        }
    }
}

@MainActor
struct TingAlbumPickerSheet: View {
    let track: TingTrackPayload
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss
    @State private var albums: [TingCardPayload] = []
    @State private var loading = true
    @State private var message: String?

    var body: some View {
        NavigationStack {
            List {
                if loading {
                    ProgressView()
                } else if albums.isEmpty {
                    ContentUnavailableView(AppLanguage.text("暂无自建歌单"), systemImage: "music.note.list",
                                           description: Text(AppLanguage.text("可在「我的」页右上角新建歌单。")))
                } else {
                    ForEach(albums) { album in
                        Button {
                            Task { await add(to: album) }
                        } label: {
                            HStack {
                                TingArtworkView(urlString: album.coverUrl, size: 44, cornerRadius: 8)
                                Text(album.title).foregroundStyle(.primary)
                                Spacer()
                            }
                        }
                    }
                }
                if let message {
                    Text(message).font(.footnote).foregroundStyle(.secondary)
                }
            }
            .navigationTitle(AppLanguage.text("添加到歌单"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(AppLanguage.text("关闭")) { dismiss() } }
            }
            .task { await load() }
        }
        .presentationDetents([.medium, .large])
    }

    private func load() async {
        defer { loading = false }
        guard let workspace, workspace.phase == .connected else { return }
        if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: ["op": "user_page"]) {
            var seen = Set<String>()
            albums = (reply.ting?.sections ?? [])
                .flatMap(\.cards)
                .filter { ($0.categoryId ?? "").isEmpty == false && seen.insert($0.categoryId ?? "").inserted }
        }
    }

    private func add(to album: TingCardPayload) async {
        guard let workspace, let cid = album.categoryId else { return }
        let res = await workspace.callMobileFeature("ting_advanced_action", params: [
            "op": "update_album", "category_id": cid, "listen_id": track.listenId, "cancel": false,
        ])
        switch res {
        case .success:
            message = AppLanguage.text("已添加到「\(album.title)」")
            do {
                try await Task.sleep(for: .milliseconds(700))
            } catch {
                return
            }
            guard !Task.isCancelled else { return }
            dismiss()
        case .failure(let err):
            message = err.message
        }
    }
}

private struct TingSingerWikiSelection: Identifiable {
    let id = UUID()
    let name: String
}

@MainActor
private struct TingTrackRowView: View {
    let track: TingTrackPayload
    let queue: [TingTrackPayload]
    @ObservedObject var player: TingAudioPlayerController
    let workspace: NativeWorkspace?
    @State private var albumPickerTrack: TingTrackPayload?
    @State private var singerWikiSelection: TingSingerWikiSelection?

    private var friendTagText: String? {
        if let desc = track.sourceDesc, !desc.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return desc
        }
        if let nick = track.friendNickname, !nick.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return "\(nick) \(AppLanguage.text("分享"))"
        }
        return nil
    }

    var body: some View {
        let isCurrent = player.currentTrack?.listenId == track.listenId && !track.listenId.isEmpty
        HStack(spacing: 12) {
            Button {
                player.play(track: track, in: queue, workspace: workspace)
            } label: {
                HStack(spacing: 12) {
                    ZStack {
                        TingArtworkView(urlString: track.coverUrl, size: 48, cornerRadius: 8)
                        if isCurrent {
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .fill(Color.black.opacity(0.42))
                                .frame(width: 48, height: 48)
                            Image(systemName: player.isPlaying ? "waveform" : "play.fill")
                                .font(.caption.bold())
                                .foregroundStyle(tingWeChatGreen)
                        }
                    }

                    VStack(alignment: .leading, spacing: 3) {
                        Text(track.title)
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(isCurrent ? tingWeChatGreen : .primary)
                            .lineLimit(1)
                        HStack(spacing: 6) {
                            if !track.author.isEmpty && track.author != track.title {
                                Text(track.author)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                            if track.durationMs > 0 {
                                Text(formatTingTime(Double(track.durationMs) / 1000.0))
                                    .font(.caption2)
                                    .foregroundStyle(.tertiary)
                            }
                        }
                        if let tagText = friendTagText {
                            HStack(spacing: 5) {
                                if let av = track.friendAvatarUrl, let url = URL(string: av) {
                                    AsyncImage(url: url) { phase in
                                        if case .success(let img) = phase {
                                            img.resizable().scaledToFill()
                                        } else {
                                            Color.secondary.opacity(0.2)
                                        }
                                    }
                                    .frame(width: 16, height: 16)
                                    .clipShape(Circle())
                                }
                                Text(tagText)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                            .padding(.horizontal, 7)
                            .padding(.vertical, 2.5)
                            .background(Color(.tertiarySystemFill), in: Capsule())
                        }
                    }
                    Spacer(minLength: 4)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            Menu {
                Button {
                    Task { await player.toggleLike(track: track, workspace: workspace) }
                } label: {
                    Label(
                        AppLanguage.text(player.isLiked(track) ? "取消喜欢" : "喜欢"),
                        systemImage: player.isLiked(track) ? "heart.slash" : "heart"
                    )
                }
                Button {
                    Task { await player.addToLaterPlaylist(track: track, workspace: workspace) }
                } label: {
                    Label(AppLanguage.text("稍后听"), systemImage: "text.badge.plus")
                }
                if !track.listenId.isEmpty {
                    Button {
                        albumPickerTrack = track
                    } label: {
                        Label(AppLanguage.text("添加到自建歌单"), systemImage: "music.note.list")
                    }
                }
                if !track.author.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    Button {
                        singerWikiSelection = TingSingerWikiSelection(name: track.author)
                    } label: {
                        Label(AppLanguage.text("歌手百科"), systemImage: "person.text.rectangle")
                    }
                }
            } label: {
                Image(systemName: "ellipsis")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(width: 28, height: 28)
            }

            Button {
                Task { await player.toggleLike(track: track, workspace: workspace) }
            } label: {
                Image(systemName: player.isLiked(track) ? "heart.fill" : "heart")
                    .foregroundStyle(player.isLiked(track) ? .pink : .secondary)
            }
            .buttonStyle(.borderless)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 9)
        .sheet(item: $albumPickerTrack) { t in
            TingAlbumPickerSheet(track: t, workspace: workspace)
        }
        .sheet(item: $singerWikiSelection) { selection in
            TingSingerWikiSheet(singerName: selection.name, workspace: workspace) { selectedTrack in
                player.play(track: selectedTrack, in: queue.contains(where: { $0.listenId == selectedTrack.listenId }) ? queue : [selectedTrack], workspace: workspace)
            }
        }
    }
}

@MainActor
struct TingCategoryDetailView: View {
    let card: TingCardPayload
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil
    @ObservedObject var player: TingAudioPlayerController

    @State private var tracks: [TingTrackPayload] = []
    @State private var subCards: [TingCardPayload] = []
    @State private var loading = false
    @State private var loadingMore = false
    @State private var hasMore = false
    @State private var sessionBufferBase64: String?
    @State private var errorMessage: String?
    @State private var serverToast: String?
    @State private var isSubscribed: Bool
    @State private var nestedCard: TingCardPayload?
    @State private var expandedFriendGroups: Set<String> = []
    @State private var friendAlbumPickerTrack: TingTrackPayload?
    @State private var singerWikiSelection: TingSingerWikiSelection?
    @State private var activeRecommendInfoBase64: String?
    @State private var activeCategoryId: String?
    @Environment(\.openURL) private var openURL
    var ancestorCategoryIds: Set<String> = []

    private var effectiveCategoryId: String? {
        if let active = activeCategoryId, !active.isEmpty { return active }
        if let cid = card.categoryId, !cid.isEmpty { return cid }
        if let jump = card.jumpCategoryId, !jump.isEmpty { return jump }
        return nil
    }

    private struct FriendRecommendGroup: Identifiable {
        let id: String
        let groupKey: String?
        let friendName: String?
        let friendAvatarUrl: String?
        let primary: TingTrackPayload
        let extras: [TingTrackPayload]
    }

    private var isFriendRecommendFeed: Bool {
        card.title.contains("朋友推荐")
            || card.title.contains("朋友分享")
            || card.subTitle.contains("朋友最近")
            || tracks.contains {
                ($0.friendNickname?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false)
                    || ($0.musicStoryAbstract?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false)
            }
    }

    private func resolvedFriendName(for track: TingTrackPayload) -> String? {
        if let uname = track.friendUsername?.trimmingCharacters(in: .whitespacesAndNewlines), !uname.isEmpty,
           let contact = store?.snapshot.directory?.contacts[uname] {
            if let r = contact.remark?.trimmingCharacters(in: .whitespacesAndNewlines), !r.isEmpty {
                return r
            }
            if let n = contact.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !n.isEmpty {
                return n
            }
            let p = contact.preferredName.trimmingCharacters(in: .whitespacesAndNewlines)
            if !p.isEmpty, p != uname {
                return p
            }
        }
        if let nick = track.friendNickname?.trimmingCharacters(in: .whitespacesAndNewlines), !nick.isEmpty {
            return nick
        }
        if let uname = track.friendUsername?.trimmingCharacters(in: .whitespacesAndNewlines), !uname.isEmpty {
            return uname
        }
        return nil
    }

    private var friendRecommendGroups: [FriendRecommendGroup] {
        var groups: [FriendRecommendGroup] = []
        var keyToIndex: [String: Int] = [:]
        for (idx, track) in tracks.enumerated() {
            let resolvedName = resolvedFriendName(for: track)
            let key = (track.friendUsername ?? resolvedName ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if key.isEmpty {
                groups.append(FriendRecommendGroup(
                    id: "solo_\(idx)_\(track.listenId)",
                    groupKey: nil,
                    friendName: resolvedName,
                    friendAvatarUrl: track.friendAvatarUrl,
                    primary: track,
                    extras: []
                ))
            } else if let existingIdx = keyToIndex[key] {
                let cur = groups[existingIdx]
                var extras = cur.extras
                extras.append(track)
                groups[existingIdx] = FriendRecommendGroup(
                    id: cur.id,
                    groupKey: cur.groupKey,
                    friendName: cur.friendName ?? resolvedName,
                    friendAvatarUrl: cur.friendAvatarUrl ?? track.friendAvatarUrl,
                    primary: cur.primary,
                    extras: extras
                )
            } else {
                keyToIndex[key] = groups.count
                groups.append(FriendRecommendGroup(
                    id: "friend_\(key)",
                    groupKey: key,
                    friendName: resolvedName ?? key,
                    friendAvatarUrl: track.friendAvatarUrl,
                    primary: track,
                    extras: []
                ))
            }
        }
        return groups
    }

    private var nextAncestors: Set<String> {
        var s = ancestorCategoryIds
        if let cid = effectiveCategoryId, !cid.isEmpty { s.insert(cid) }
        return s
    }

    init(card: TingCardPayload, workspace: NativeWorkspace?, store: DemoStore? = nil, player: TingAudioPlayerController, ancestorCategoryIds: Set<String> = []) {
        self.ancestorCategoryIds = ancestorCategoryIds
        self.card = card
        self.workspace = workspace
        self.store = store
        self.player = player
        _isSubscribed = State(initialValue: card.isLiked)
        _tracks = State(initialValue: card.previewTracks)
        _activeRecommendInfoBase64 = State(initialValue: card.recommendInfoBase64)
        _activeCategoryId = State(initialValue: card.categoryId)
    }

    var body: some View {
        VStack(spacing: 0) {
            List {
                if isFriendRecommendFeed && !tracks.isEmpty {
                    Section {
                        friendRecommendHeader
                            .listRowInsets(EdgeInsets(top: 10, leading: 16, bottom: 8, trailing: 16))
                            .listRowBackground(Color.clear)
                    }

                    ForEach(friendRecommendGroups) { group in
                        Section {
                            friendRecommendSongCard(group.primary, compactFooter: false)
                                .listRowInsets(EdgeInsets())
                                .listRowBackground(Color(.secondarySystemGroupedBackground))
                        }

                        if !group.extras.isEmpty {
                            let isExpanded = expandedFriendGroups.contains(group.id)
                            Section {
                                Button {
                                    withAnimation(.easeInOut(duration: 0.2)) {
                                        if isExpanded {
                                            expandedFriendGroups.remove(group.id)
                                        } else {
                                            expandedFriendGroups.insert(group.id)
                                        }
                                    }
                                } label: {
                                    HStack(spacing: 8) {
                                        friendAvatarCircle(group.friendAvatarUrl, size: 22)
                                        Text("\(group.friendName ?? AppLanguage.text("好友")) \(AppLanguage.text("推荐的其他")) \(group.extras.count) \(AppLanguage.text("首音乐"))")
                                            .font(.subheadline)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                        Spacer()
                                        Image(systemName: isExpanded ? "chevron.up" : "chevron.down")
                                            .font(.caption.weight(.semibold))
                                            .foregroundStyle(.tertiary)
                                    }
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 11)
                                    .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                .listRowInsets(EdgeInsets())
                                .listRowBackground(Color(.secondarySystemGroupedBackground))

                                if isExpanded {
                                    ForEach(Array(group.extras.enumerated()), id: \.offset) { _, extra in
                                        friendRecommendSongCard(extra, compactFooter: true)
                                            .listRowInsets(EdgeInsets())
                                            .listRowBackground(Color(.secondarySystemGroupedBackground))
                                    }
                                }
                            }
                        }
                    }

                    if hasMore, sessionBufferBase64 != nil {
                        Section {
                            Button {
                                Task { await loadMore() }
                            } label: {
                                HStack {
                                    Spacer()
                                    if loadingMore {
                                        ProgressView()
                                    } else {
                                        Text(AppLanguage.text("加载更多"))
                                    }
                                    Spacer()
                                }
                            }
                            .disabled(loadingMore)
                        }
                    }
                } else {
                    Section {
                        if isFriendRecommendFeed {
                            friendRecommendHeader
                                .listRowInsets(EdgeInsets(top: 10, leading: 16, bottom: 8, trailing: 16))
                                .listRowBackground(Color.clear)
                        } else {
                            playlistHeaderCard
                                .listRowInsets(EdgeInsets())
                                .listRowBackground(Color.clear)
                        }
                    }

                    if loading && tracks.isEmpty && subCards.isEmpty {
                        HStack(spacing: 10) {
                            ProgressView()
                            Text(AppLanguage.text("正在加载曲目…"))
                                .foregroundStyle(.secondary)
                        }
                    } else if let errorMessage, tracks.isEmpty && subCards.isEmpty {
                        ContentUnavailableView(
                            AppLanguage.text("无法加载列表"),
                            systemImage: "exclamationmark.triangle",
                            description: Text(errorMessage)
                        )
                    } else {
                        if !subCards.isEmpty, nextAncestors.count < 4 {
                            Section(AppLanguage.text("子分类")) {
                                ForEach(Array(subCards.enumerated()), id: \.offset) { _, sub in
                                    Button {
                                        nestedCard = sub
                                    } label: {
                                        HStack(spacing: 12) {
                                            TingCardCoverView(card: sub, size: 46, cornerRadius: 8)
                                            VStack(alignment: .leading, spacing: 2) {
                                                Text(sub.title).foregroundStyle(.primary)
                                                if !sub.subTitle.isEmpty {
                                                    Text(sub.subTitle).font(.caption).foregroundStyle(.secondary)
                                                }
                                            }
                                            Spacer()
                                            if sub.itemCount > 0 {
                                                Text("\(sub.itemCount)").font(.caption).foregroundStyle(.secondary)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if !tracks.isEmpty {
                            Section("\(AppLanguage.text("曲目")) (\(tracks.count))") {
                                ForEach(Array(tracks.enumerated()), id: \.offset) { _, track in
                                    TingTrackRowView(
                                        track: track,
                                        queue: tracks,
                                        player: player,
                                        workspace: workspace
                                    )
                                    .listRowInsets(EdgeInsets(top: 2, leading: 4, bottom: 2, trailing: 4))
                                }
                                if hasMore, sessionBufferBase64 != nil {
                                    Button {
                                        Task { await loadMore() }
                                    } label: {
                                        HStack {
                                            Spacer()
                                            if loadingMore {
                                                ProgressView()
                                            } else {
                                                Text(AppLanguage.text("加载更多"))
                                            }
                                            Spacer()
                                        }
                                    }
                                    .disabled(loadingMore)
                                }
                            }
                        } else if subCards.isEmpty {
                            VStack(spacing: 12) {
                                ContentUnavailableView(
                                    AppLanguage.text("暂无曲目"),
                                    systemImage: "music.note",
                                    description: Text(serverToast ?? AppLanguage.text("该歌单或分类下暂无可播放内容。"))
                                )
                                Button(AppLanguage.text("重新加载")) {
                                    Task { await loadFeed() }
                                }
                                .buttonStyle(.bordered)
                                .tint(tingWeChatGreen)
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                        }
                    }
                }
            }
            .listStyle(.insetGrouped)
            .listSectionSpacing(12)
            .refreshable {
                let task = Task { @MainActor in
                    await loadFeed()
                }
                await task.value
            }

            if let track = player.currentTrack {
                TingMiniPlayerBar(player: player, track: track, workspace: workspace)
            }
        }
        .sheet(item: $friendAlbumPickerTrack) { t in
            TingAlbumPickerSheet(track: t, workspace: workspace)
        }
        .sheet(item: $singerWikiSelection) { selection in
            TingSingerWikiSheet(singerName: selection.name, workspace: workspace) { selectedTrack in
                player.play(track: selectedTrack, in: [selectedTrack], workspace: workspace)
            }
        }
        .navigationTitle(card.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .navigationDestination(item: $nestedCard) { sub in
            TingCategoryDetailView(card: sub, workspace: workspace, store: store, player: player, ancestorCategoryIds: nextAncestors)
        }
        .task {
            if subCards.isEmpty && (tracks.isEmpty || tracks == card.previewTracks) {
                await loadFeed()
            }
        }
    }

    private var friendRecommendHeader: some View {
        let sub = (!card.subTitle.isEmpty && card.subTitle != card.title)
            ? card.subTitle
            : (card.recommendDesc ?? AppLanguage.text("朋友最近♡、分享到朋友圈和状态的音乐"))
        return HStack(alignment: .bottom, spacing: 12) {
            VStack(alignment: .leading, spacing: 5) {
                Text(card.title == "朋友分享" ? AppLanguage.text("朋友推荐") : card.title)
                    .font(.title2.bold())
                Text(sub)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
            }
            Spacer(minLength: 8)
            if let first = tracks.first {
                Button {
                    player.playMode = .sequence
                    player.play(track: first, in: tracks, workspace: workspace)
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: "play.fill")
                            .font(.caption2)
                        Text(AppLanguage.text("播放全部"))
                            .font(.caption.weight(.semibold))
                    }
                    .foregroundStyle(.white)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(tingWeChatGreen, in: Capsule())
                }
                .buttonStyle(.plain)
            }
        }
    }

    @ViewBuilder
    private func friendAvatarCircle(_ urlString: String?, size: CGFloat) -> some View {
        if let raw = urlString, let url = URL(string: raw) {
            AsyncImage(url: url) { phase in
                if case .success(let image) = phase {
                    image.resizable().scaledToFill()
                } else {
                    RoundedRectangle(cornerRadius: size * 0.22, style: .continuous)
                        .fill(Color(.systemGray5))
                }
            }
            .frame(width: size, height: size)
            .clipShape(RoundedRectangle(cornerRadius: size * 0.22, style: .continuous))
        } else {
            RoundedRectangle(cornerRadius: size * 0.22, style: .continuous)
                .fill(Color(.systemGray5))
                .frame(width: size, height: size)
                .overlay(
                    Image(systemName: "person.fill")
                        .font(.system(size: size * 0.45))
                        .foregroundStyle(.secondary)
                )
        }
    }

    @ViewBuilder
    private func friendRecommendSongCard(_ track: TingTrackPayload, compactFooter: Bool) -> some View {
        let isCurrent = player.currentTrack?.listenId == track.listenId && !track.listenId.isEmpty
        let storyText = track.musicStoryAbstract?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let friendLabel: String? = {
            if let resolved = resolvedFriendName(for: track), !resolved.isEmpty {
                return resolved
            }
            if let desc = track.sourceDesc?.trimmingCharacters(in: .whitespacesAndNewlines), !desc.isEmpty {
                return desc
            }
            return nil
        }()
        VStack(alignment: .leading, spacing: 12) {
            Button {
                player.play(track: track, in: tracks, workspace: workspace)
            } label: {
                HStack(spacing: 12) {
                    TingArtworkView(urlString: track.coverUrl, size: 60, cornerRadius: 8)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(track.title)
                            .font(.body.weight(.semibold))
                            .foregroundStyle(isCurrent ? tingWeChatGreen : .primary)
                            .lineLimit(1)
                        if !track.author.isEmpty && track.author != track.title {
                            Text(track.author)
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                    }
                    Spacer(minLength: 8)
                    Image(systemName: isCurrent && player.isPlaying ? "pause.fill" : "play.fill")
                        .font(.subheadline)
                        .foregroundStyle(isCurrent ? tingWeChatGreen : Color(.secondaryLabel))
                        .padding(6)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            if !storyText.isEmpty {
                Button {
                    if let raw = track.musicStoryUrl, let url = URL(string: raw) {
                        openURL(url)
                    }
                } label: {
                    (Text(AppLanguage.text("音乐故事 ")).foregroundStyle(tingWeChatGreen).fontWeight(.medium)
                     + Text(storyText).foregroundStyle(.secondary))
                    .font(.subheadline)
                    .lineSpacing(2)
                    .lineLimit(2)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)
                .disabled(track.musicStoryUrl == nil)
            }

            if !compactFooter {
                let commentText = track.friendComment?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                if !commentText.isEmpty && commentText != storyText {
                    Text(commentText)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                }
                Divider()
                HStack(spacing: 8) {
                    friendAvatarCircle(track.friendAvatarUrl, size: 22)
                    if let friendLabel {
                        let suffix: String = {
                            if let cnt = track.recommendUsersCount, cnt > 1 {
                                return "\(friendLabel) \(AppLanguage.text("等")) \(cnt) \(AppLanguage.text("位朋友"))"
                            }
                            return friendLabel
                        }()
                        Text(suffix)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    if track.friendIsLike == true {
                        Image(systemName: "heart")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    if let timeWording = track.publicTimeWording, !timeWording.isEmpty {
                        Text(timeWording)
                            .font(.caption)
                            .foregroundStyle(.tertiary)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 8)
                    Menu {
                        Button {
                            player.play(track: track, in: tracks, workspace: workspace)
                        } label: {
                            Label(AppLanguage.text("播放"), systemImage: "play")
                        }
                        Button {
                            Task { await player.toggleLike(track: track, workspace: workspace) }
                        } label: {
                            Label(
                                AppLanguage.text(player.isLiked(track) ? "取消喜欢" : "收藏歌曲"),
                                systemImage: player.isLiked(track) ? "heart.slash" : "heart"
                            )
                        }
                        Button {
                            Task { await player.addToLaterPlaylist(track: track, workspace: workspace) }
                        } label: {
                            Label(AppLanguage.text("稍后听"), systemImage: "text.badge.plus")
                        }
                        if !track.listenId.isEmpty {
                            Button {
                                friendAlbumPickerTrack = track
                            } label: {
                                Label(AppLanguage.text("加入歌单"), systemImage: "music.note.list")
                            }
                        }
                        if let raw = track.musicStoryUrl, let url = URL(string: raw) {
                            Button {
                                openURL(url)
                            } label: {
                                Label(AppLanguage.text("查看音乐故事"), systemImage: "doc.text")
                            }
                        }
                        if !track.author.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            Button {
                                singerWikiSelection = TingSingerWikiSelection(name: track.author)
                            } label: {
                                Label(AppLanguage.text("歌手百科"), systemImage: "person.text.rectangle")
                            }
                        }
                    } label: {
                        Image(systemName: "ellipsis")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                            .background(Color(.tertiarySystemFill), in: Capsule())
                    }
                }
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 14)
    }

    private var playlistHeaderCard: some View {
        let resolvedCover = card.coverUrl ?? tracks.first(where: { $0.coverUrl != nil })?.coverUrl
        let resolvedSub = (!card.subTitle.isEmpty && card.subTitle != card.title)
            ? card.subTitle
            : (card.recommendDesc ?? "")
        let trackAvatars = Array(Set(tracks.compactMap(\.friendAvatarUrl))).prefix(3)
        let friendAvatars = !(card.friendAvatars ?? []).isEmpty ? (card.friendAvatars ?? []) : Array(trackAvatars)
        return ZStack(alignment: .bottomLeading) {
            if let resolvedCover, let url = URL(string: resolvedCover) {
                AsyncImage(url: url) { phase in
                    if case .success(let image) = phase {
                        image.resizable().scaledToFill()
                    } else {
                        tingWeChatGreen.opacity(0.25)
                    }
                }
                .blur(radius: 32)
                .overlay(Color(.systemBackground).opacity(0.68))
                .clipped()
            } else {
                LinearGradient(
                    colors: [tingWeChatGreen.opacity(0.18), Color(.secondarySystemGroupedBackground)],
                    startPoint: .topLeading,
                    endPoint: .bottomTrailing
                )
            }

            VStack(alignment: .leading, spacing: 14) {
                HStack(alignment: .center, spacing: 14) {
                    Group {
                        if let resolvedCover {
                            TingArtworkView(urlString: resolvedCover, size: 100, cornerRadius: 14)
                        } else {
                            TingCardCoverView(card: card, size: 100, cornerRadius: 14)
                        }
                    }
                    .shadow(color: Color.black.opacity(0.12), radius: 8, y: 4)

                    VStack(alignment: .leading, spacing: 6) {
                        Text(card.title)
                            .font(.title3.bold())
                            .lineLimit(2)
                        if !resolvedSub.isEmpty && resolvedSub != card.title {
                            Text(resolvedSub)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(2)
                        }
                        HStack(spacing: 8) {
                            if !friendAvatars.isEmpty {
                                TingFriendAvatarStack(avatarUrls: friendAvatars, avatarSize: 20)
                            }
                            if !tracks.isEmpty || card.itemCount > 0 {
                                let count = !tracks.isEmpty ? tracks.count : Int(card.itemCount)
                                Text("\(count)\(AppLanguage.text("首"))")
                                    .font(.caption.monospacedDigit())
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                    Spacer(minLength: 0)
                }

                if !tracks.isEmpty || effectiveCategoryId != nil {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            if !tracks.isEmpty {
                                Button {
                                    if let first = tracks.first {
                                        player.playMode = .sequence
                                        player.play(track: first, in: tracks, workspace: workspace)
                                    }
                                } label: {
                                    HStack(spacing: 6) {
                                        Image(systemName: "play.fill")
                                        Text(AppLanguage.text("播放全部"))
                                    }
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 16)
                                    .padding(.vertical, 9)
                                    .background(tingWeChatGreen, in: Capsule())
                                    .fixedSize(horizontal: true, vertical: false)
                                }
                                .buttonStyle(.plain)

                                if tracks.count > 1 {
                                    Button {
                                        player.playShuffled(tracks, workspace: workspace)
                                    } label: {
                                        HStack(spacing: 6) {
                                            Image(systemName: "shuffle")
                                            Text(AppLanguage.text("随机播放"))
                                        }
                                        .font(.subheadline.weight(.medium))
                                        .foregroundStyle(.primary)
                                        .padding(.horizontal, 14)
                                        .padding(.vertical, 9)
                                        .background(Color(.tertiarySystemFill), in: Capsule())
                                        .fixedSize(horizontal: true, vertical: false)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }

                            if let cid = effectiveCategoryId {
                                Button {
                                    Task { await toggleSubscribe(cid) }
                                } label: {
                                    HStack(spacing: 5) {
                                        Image(systemName: isSubscribed ? "star.fill" : "star")
                                        Text(AppLanguage.text(isSubscribed ? "已收藏" : "收藏"))
                                    }
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(isSubscribed ? tingWeChatGreen : .primary)
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 9)
                                    .background(Color(.tertiarySystemFill), in: Capsule())
                                    .fixedSize(horizontal: true, vertical: false)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
            }
            .padding(16)
        }
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private func loadFeed() async {
        guard let workspace, workspace.phase == .connected else {
            tracks = card.previewTracks
            return
        }
        loading = true
        errorMessage = nil
        serverToast = nil
        defer { loading = false }

        var params: [String: Any] = [
            "op": "category_feed",
            "category_type": card.cardType,
        ]
        if let listType = card.listType {
            params["list_type"] = listType
        }
        if let cid = effectiveCategoryId {
            params["category_id"] = cid
        }
        if let jump = card.jumpCategoryId, !jump.isEmpty {
            params["jump_category_id"] = jump
        }
        if let dlid = card.discoverLineId, !dlid.isEmpty {
            params["discover_line_id"] = dlid
        }
        if let did = card.discoverId, !did.isEmpty {
            params["discover_id"] = did
        }
        if let lid = card.listenId, !lid.isEmpty {
            params["listen_id"] = lid
        }
        if let rec = activeRecommendInfoBase64 ?? card.recommendInfoBase64, !rec.isEmpty {
            params["recommend_info_base64"] = rec
        }
        if let ids = card.topListenIds, !ids.isEmpty { params["top_listen_ids"] = ids }
        if params["category_id"] == nil && params["listen_id"] == nil && params["top_listen_ids"] == nil && params["discover_id"] == nil {
            tracks = card.previewTracks
            return
        }

        switch await workspace.callMobileFeature("ting_action", params: params) {
        case .success(let reply):
            var fetchedTracks = reply.ting?.tracks ?? []
            if !fetchedTracks.isEmpty && !card.previewTracks.isEmpty {
                let previewById = Dictionary(
                    card.previewTracks.map { ($0.listenId, $0) },
                    uniquingKeysWith: { first, _ in first }
                )
                for idx in fetchedTracks.indices {
                    guard let preview = previewById[fetchedTracks[idx].listenId] else { continue }
                    if (fetchedTracks[idx].friendNickname ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        fetchedTracks[idx].friendNickname = preview.friendNickname
                    }
                    if (fetchedTracks[idx].friendAvatarUrl ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        fetchedTracks[idx].friendAvatarUrl = preview.friendAvatarUrl
                    }
                    if (fetchedTracks[idx].friendUsername ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        fetchedTracks[idx].friendUsername = preview.friendUsername
                    }
                    if fetchedTracks[idx].friendIsLike == nil {
                        fetchedTracks[idx].friendIsLike = preview.friendIsLike
                    }
                    if (fetchedTracks[idx].musicStoryAbstract ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        fetchedTracks[idx].musicStoryAbstract = preview.musicStoryAbstract
                    }
                    if (fetchedTracks[idx].musicStoryUrl ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        fetchedTracks[idx].musicStoryUrl = preview.musicStoryUrl
                    }
                    if (fetchedTracks[idx].friendComment ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        fetchedTracks[idx].friendComment = preview.friendComment
                    }
                    if (fetchedTracks[idx].publicTimeWording ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        fetchedTracks[idx].publicTimeWording = preview.publicTimeWording
                    }
                    if (fetchedTracks[idx].sourceDesc ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        fetchedTracks[idx].sourceDesc = preview.sourceDesc
                    }
                    if fetchedTracks[idx].recommendUsersCount == nil {
                        fetchedTracks[idx].recommendUsersCount = preview.recommendUsersCount
                    }
                }
            }
            tracks = fetchedTracks.isEmpty ? card.previewTracks : fetchedTracks
            serverToast = reply.ting?.toastMessage
            if let repRec = reply.ting?.replaceRecommendInfoBase64, !repRec.isEmpty {
                activeRecommendInfoBase64 = repRec
            }
            if let canCid = reply.ting?.canonicalCategoryId, !canCid.isEmpty {
                activeCategoryId = canCid
            }
            if tracks.isEmpty, (reply.ting?.categories ?? []).isEmpty, (reply.ting?.sections ?? []).isEmpty {
                errorMessage = nil
            }
            let blocked = nextAncestors
            let fetchedCards = (reply.ting?.sections?.flatMap(\.cards) ?? []).filter {
                guard let cid = $0.categoryId, !cid.isEmpty else { return false }
                return !blocked.contains(cid)
            }
            if fetchedCards.isEmpty, let cats = reply.ting?.categories, !cats.isEmpty, tracks.isEmpty {
                subCards = cats.filter { !$0.categoryId.isEmpty && !blocked.contains($0.categoryId) }.enumerated().map { idx, cat in
                    TingCardPayload(
                        cardId: "sub_\(idx)_\(cat.categoryId)",
                        categoryId: cat.categoryId,
                        listenId: nil,
                        title: cat.name,
                        subTitle: cat.subTitle ?? "",
                        coverUrl: cat.coverUrl,
                        cardType: cat.categoryType ?? 0,
                        itemCount: cat.itemCount,
                        isLiked: cat.isLiked ?? false,
                        previewTracks: [],
                        recommendInfoBase64: cat.recommendInfoBase64,
                        topListenIds: cat.topListenIds,
                        listType: cat.listType,
                        recommendDesc: cat.recommendDesc,
                        otherCovers: cat.otherCovers,
                        friendAvatars: cat.friendAvatars,
                        jumpCategoryId: cat.jumpCategoryId
                    )
                }
            } else {
                subCards = fetchedCards
            }
            hasMore = reply.ting?.hasMore ?? false
            sessionBufferBase64 = reply.ting?.sessionBufferBase64
        case .failure(let err):
            if !card.previewTracks.isEmpty {
                tracks = card.previewTracks
            } else {
                errorMessage = err.message
            }
        }
    }

    private func loadMore() async {
        guard let workspace, workspace.phase == .connected,
              let buf = sessionBufferBase64, !loadingMore else { return }
        loadingMore = true
        defer { loadingMore = false }
        var params: [String: Any] = [
            "op": "category_feed",
            "session_buffer_base64": buf,
        ]
        if let cid = effectiveCategoryId {
            params["category_id"] = cid
        }
        if let jump = card.jumpCategoryId, !jump.isEmpty {
            params["jump_category_id"] = jump
        }
        if let listType = card.listType {
            params["list_type"] = listType
        }
        if let rec = activeRecommendInfoBase64 ?? card.recommendInfoBase64, !rec.isEmpty {
            params["recommend_info_base64"] = rec
        }
        if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: params) {
            let more = reply.ting?.tracks ?? []
            for t in more where !tracks.contains(where: { $0.listenId == t.listenId }) {
                tracks.append(t)
            }
            if let repRec = reply.ting?.replaceRecommendInfoBase64, !repRec.isEmpty {
                activeRecommendInfoBase64 = repRec
            }
            if let canCid = reply.ting?.canonicalCategoryId, !canCid.isEmpty {
                activeCategoryId = canCid
            }
            hasMore = reply.ting?.hasMore ?? false
            sessionBufferBase64 = reply.ting?.sessionBufferBase64
        }
    }

    private func toggleSubscribe(_ categoryId: String) async {
        guard let workspace, workspace.phase == .connected else { return }
        let cancel = isSubscribed
        if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: [
            "op": "subscribe",
            "category_id": categoryId,
            "cancel_like": cancel,
        ]) {
            isSubscribed = reply.ting?.subscribed ?? !cancel
        }
    }
}

@MainActor
struct TingMiniPlayerBar: View {
    @ObservedObject var player: TingAudioPlayerController
    let track: TingTrackPayload
    let workspace: NativeWorkspace?
    @State private var fixedBarToken = UUID()

    private var progressRatio: Double {
        guard player.duration > 0 else { return 0 }
        return min(max(player.currentTime / player.duration, 0), 1)
    }

    var body: some View {
        VStack(spacing: 0) {
            GeometryReader { geo in
                Rectangle()
                    .fill(tingWeChatGreen)
                    .frame(width: geo.size.width * progressRatio, height: 2)
            }
            .frame(height: 2)
            .background(Color.primary.opacity(0.08))

            HStack(spacing: 12) {
                Button {
                    player.showFullPlayer = true
                } label: {
                    HStack(spacing: 10) {
                        TingArtworkView(urlString: track.coverUrl, size: 40, cornerRadius: 8)
                        VStack(alignment: .leading, spacing: 2) {
                            HStack(spacing: 6) {
                                Text(track.title)
                                    .font(.subheadline.bold())
                                    .foregroundStyle(.primary)
                                    .lineLimit(1)
                                if let wording = player.tryWording, !wording.isEmpty {
                                    Text(wording)
                                        .font(.caption2)
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 1)
                                        .background(Color.orange.opacity(0.2))
                                        .foregroundStyle(.orange)
                                        .clipShape(Capsule())
                                }
                                if let sleepText = player.sleepTimerStatusText {
                                    Label(sleepText, systemImage: "moon.zzz.fill")
                                        .font(.caption2.monospacedDigit())
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 1)
                                        .background(tingWeChatGreen.opacity(0.16))
                                        .foregroundStyle(tingWeChatGreen)
                                        .clipShape(Capsule())
                                }
                            }
                            if player.isResolvingUrl {
                                Text(AppLanguage.text("正在获取播放地址…"))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            } else if let notice = player.statusNotice, !notice.isEmpty {
                                Text(notice)
                                    .font(.caption)
                                    .foregroundStyle(.orange)
                                    .lineLimit(1)
                            } else if let activeIdx = player.activeLyricIndex, activeIdx < player.lyricLines.count {
                                Text(player.lyricLines[activeIdx].text)
                                    .font(.caption)
                                    .foregroundStyle(tingWeChatGreen)
                                    .lineLimit(1)
                            } else if !track.author.isEmpty && track.author != track.title {
                                Text(track.author)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                        }
                        Spacer()
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)

                if player.isResolvingUrl {
                    ProgressView()
                        .controlSize(.small)
                } else {
                    Button {
                        player.togglePlayPause(workspace: workspace)
                    } label: {
                        Image(systemName: player.isPlaying ? "pause.circle.fill" : "play.circle.fill")
                            .font(.title2)
                            .foregroundStyle(tingWeChatGreen)
                    }
                }

                Button {
                    player.playNext(workspace: workspace)
                } label: {
                    Image(systemName: "forward.end.fill")
                        .font(.subheadline)
                        .foregroundStyle(.primary)
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
        }
        .background(.ultraThinMaterial)
        .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
        .shadow(color: Color.black.opacity(0.1), radius: 8, y: 2)
        .padding(.horizontal, 10)
        .padding(.bottom, 6)
        .onAppear { player.registerFixedMiniBar(fixedBarToken) }
        .onDisappear { player.unregisterFixedMiniBar(fixedBarToken) }
    }
}

@MainActor
struct TingFullPlayerSheet: View {
    @ObservedObject var player: TingAudioPlayerController
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil

    @State private var showLyricsView = false
    @State private var albumPickerTrack: TingTrackPayload?
    @State private var singerWikiSelection: TingSingerWikiSelection?
    @State private var showQueueSheet = false
    @State private var showCommentsSheet = false
    @State private var showSleepTimerSheet = false
    @State private var showOfflineCacheSheet = false
    @State private var showShareActions = false
    @State private var showShareToChat = false
    @State private var showShareToMoments = false
    @State private var replyTargetComment: TingCommentEntryPayload?
    @State private var comments: [TingCommentEntryPayload] = []
    @State private var commentDraft = ""
    @State private var likeCount: UInt32 = 0
    @State private var friendLikeCount: UInt32 = 0
    @State private var commentCount: UInt32 = 0
    @State private var shareCount: UInt32 = 0
    @State private var friendLikeAvatars: [String] = []
    @State private var featuredComments: [String] = []
    @State private var showTranslateLyric = true
    @State private var isDraggingSlider = false
    @State private var dragTime: Double = 0
    @ObservedObject private var offlineCache = TingOfflineCacheManager.shared
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ZStack {
                if let urlString = player.currentTrack?.coverUrl, let url = URL(string: urlString) {
                    AsyncImage(url: url) { phase in
                        if case .success(let image) = phase {
                            image.resizable().scaledToFill()
                        } else {
                            Color(.systemBackground)
                        }
                    }
                    .blur(radius: 44)
                    .overlay(Color(.systemBackground).opacity(0.76))
                    .ignoresSafeArea()
                }

                VStack(spacing: 18) {
                    if let track = player.currentTrack {
                        VStack(spacing: 4) {
                            Text(track.title)
                                .font(.title3.bold())
                                .multilineTextAlignment(.center)
                                .lineLimit(2)
                            if !track.author.isEmpty && track.author != track.title {
                                Button {
                                    singerWikiSelection = TingSingerWikiSelection(name: track.author)
                                } label: {
                                    HStack(spacing: 4) {
                                        Text(track.author)
                                        Image(systemName: "chevron.right")
                                            .font(.caption2.weight(.semibold))
                                    }
                                    .font(.subheadline)
                                    .foregroundStyle(.secondary)
                                }
                                .buttonStyle(.plain)
                            }
                            if let desc = track.sourceDesc, !desc.isEmpty {
                                Text(desc)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                            if let wording = player.tryWording, !wording.isEmpty {
                                Text(wording)
                                    .font(.caption2.weight(.medium))
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 3)
                                    .background(Color.orange.opacity(0.18))
                                    .foregroundStyle(.orange)
                                    .clipShape(Capsule())
                                    .padding(.top, 2)
                            }
                        }
                        .padding(.horizontal)

                        if let notice = player.statusNotice, !notice.isEmpty {
                            Text(notice)
                                .font(.caption)
                                .foregroundStyle(.orange)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(Color.orange.opacity(0.12))
                                .clipShape(RoundedRectangle(cornerRadius: 8))
                                .padding(.horizontal)
                        }

                        Group {
                            if showLyricsView {
                                lyricScrollArea
                            } else {
                                VStack(spacing: 18) {
                                    TingArtworkView(urlString: track.coverUrl, size: 256, cornerRadius: 20)
                                        .shadow(color: Color.black.opacity(0.18), radius: 16, y: 8)

                                    if let activeIdx = player.activeLyricIndex, activeIdx < player.lyricLines.count {
                                        Text(player.lyricLines[activeIdx].text)
                                            .font(.subheadline.weight(.medium))
                                            .foregroundStyle(.secondary)
                                            .multilineTextAlignment(.center)
                                            .lineLimit(2)
                                            .padding(.horizontal, 24)
                                    } else if let raw = player.lyricText, !raw.isEmpty {
                                        Text(raw.components(separatedBy: .newlines).first ?? "")
                                            .font(.subheadline)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(2)
                                            .padding(.horizontal, 24)
                                    }
                                }
                                .frame(maxWidth: .infinity, maxHeight: .infinity)
                            }
                        }
                        .contentShape(Rectangle())
                        .onTapGesture {
                            withAnimation(.easeInOut(duration: 0.2)) {
                                showLyricsView.toggle()
                            }
                        }

                        VStack(spacing: 6) {
                            let maxDur = max(player.duration, 1)
                            Slider(
                                value: Binding(
                                    get: { isDraggingSlider ? dragTime : min(player.currentTime, maxDur) },
                                    set: { dragTime = $0 }
                                ),
                                in: 0...maxDur
                            ) { editing in
                                isDraggingSlider = editing
                                if !editing {
                                    player.seek(to: dragTime)
                                }
                            }
                            .tint(tingWeChatGreen)

                            HStack {
                                Text(formatTingTime(isDraggingSlider ? dragTime : player.currentTime))
                                Spacer()
                                Text(formatTingTime(player.duration))
                            }
                            .font(.caption2.monospacedDigit())
                            .foregroundStyle(.secondary)
                        }
                        .padding(.horizontal, 24)

                        // Centered transport row with ±15s & playback rate strip
                        HStack(spacing: 24) {
                            Button {
                                player.playMode = player.playMode.next
                            } label: {
                                Image(systemName: player.playMode.symbol)
                                    .font(.title3)
                                    .foregroundStyle(player.playMode == .sequence ? Color.secondary : tingWeChatGreen)
                            }
                            .accessibilityLabel(player.playMode.title)

                            Button {
                                player.playPrevious(workspace: workspace)
                            } label: {
                                Image(systemName: "backward.end.fill")
                                    .font(.title2)
                            }

                            Button {
                                player.skip(by: -15)
                            } label: {
                                Image(systemName: "gobackward.15")
                                    .font(.title3)
                                    .foregroundStyle(.secondary)
                            }
                            .accessibilityLabel(AppLanguage.text("快退15秒"))

                            Button {
                                player.togglePlayPause(workspace: workspace)
                            } label: {
                                if player.isResolvingUrl {
                                    ProgressView()
                                        .frame(width: 60, height: 60)
                                } else {
                                    Image(systemName: player.isPlaying ? "pause.circle.fill" : "play.circle.fill")
                                        .font(.system(size: 60))
                                        .foregroundStyle(tingWeChatGreen)
                                }
                            }

                            Button {
                                player.skip(by: 15)
                            } label: {
                                Image(systemName: "goforward.15")
                                    .font(.title3)
                                    .foregroundStyle(.secondary)
                            }
                            .accessibilityLabel(AppLanguage.text("快进15秒"))

                            Button {
                                player.playNext(workspace: workspace)
                            } label: {
                                Image(systemName: "forward.end.fill")
                                    .font(.title2)
                            }

                            Button {
                                showQueueSheet = true
                            } label: {
                                Image(systemName: "list.bullet")
                                    .font(.title3)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .foregroundStyle(.primary)

                        HStack(spacing: 12) {
                            Menu {
                                ForEach([Float(0.5), 0.75, 1.0, 1.25, 1.5, 2.0], id: \.self) { rate in
                                    Button {
                                        player.setPlaybackRate(rate)
                                    } label: {
                                        HStack {
                                            Text(String(format: "%.2gx", rate))
                                            if abs(player.playbackRate - rate) < 0.01 {
                                                Image(systemName: "checkmark")
                                            }
                                        }
                                    }
                                }
                            } label: {
                                HStack(spacing: 4) {
                                    Image(systemName: "gauge.with.dots.needle.33percent")
                                    Text(String(format: "%.2gx", player.playbackRate))
                                        .monospacedDigit()
                                }
                                .font(.caption.weight(.medium))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 4)
                                .background(
                                    abs(player.playbackRate - 1.0) > 0.01
                                        ? tingWeChatGreen.opacity(0.18)
                                        : Color(.secondarySystemGroupedBackground),
                                    in: Capsule()
                                )
                                .foregroundStyle(abs(player.playbackRate - 1.0) > 0.01 ? tingWeChatGreen : .secondary)
                            }

                            Button {
                                player.autoPlayRecommend.toggle()
                                player.statusNotice = AppLanguage.text(player.autoPlayRecommend ? "已开启自动连播推荐" : "已关闭自动连播")
                            } label: {
                                HStack(spacing: 4) {
                                    Image(systemName: "infinity")
                                    Text(AppLanguage.text("自动连播"))
                                }
                                .font(.caption.weight(.medium))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 4)
                                .background(
                                    player.autoPlayRecommend
                                        ? tingWeChatGreen.opacity(0.16)
                                        : Color(.secondarySystemGroupedBackground),
                                    in: Capsule()
                                )
                                .foregroundStyle(player.autoPlayRecommend ? tingWeChatGreen : .secondary)
                            }
                            .buttonStyle(.plain)
                        }

                        // 朋友点赞 / 精选评论条
                        if friendLikeCount > 0 || !friendLikeAvatars.isEmpty || !featuredComments.isEmpty || likeCount > 0 || commentCount > 0 {
                            TingFriendsLikeBar(
                                likeCount: likeCount,
                                friendLikeCount: friendLikeCount,
                                commentCount: commentCount,
                                shareCount: shareCount,
                                friendLikeAvatars: friendLikeAvatars,
                                featuredComments: featuredComments,
                                accentColor: tingWeChatGreen
                            ) {
                                showCommentsSheet = true
                            }
                            .padding(.horizontal)
                        }

                        // Clean bottom action bar
                        HStack(spacing: 24) {
                            Button {
                                Task { await player.toggleLike(track: track, workspace: workspace) }
                            } label: {
                                Image(systemName: player.isLiked(track) ? "heart.fill" : "heart")
                                    .font(.title3)
                                    .foregroundStyle(player.isLiked(track) ? .pink : .secondary)
                            }

                            if !track.listenId.isEmpty {
                                Button {
                                    showCommentsSheet = true
                                    Task {
                                        if let workspace, workspace.phase == .connected,
                                           case .success(let reply) = await workspace.callMobileFeature("ting_advanced_action", params: [
                                               "op": "comment_list",
                                               "listen_id": track.listenId,
                                           ]) {
                                            comments = reply.tingAdvanced?.comments ?? []
                                            if let starred = reply.tingAdvanced?.starred {
                                                player.updateStarredState(listenId: track.listenId, starred: starred)
                                            }
                                        }
                                    }
                                } label: {
                                    Image(systemName: "bubble.right")
                                        .font(.title3)
                                        .foregroundStyle(.secondary)
                                }

                                let starred = player.isStarred(track)
                                Button {
                                    Task { await player.toggleStar(track: track, workspace: workspace) }
                                } label: {
                                    Image(systemName: starred ? "star.fill" : "star")
                                        .font(.title3)
                                        .foregroundStyle(starred ? .orange : .secondary)
                                }

                                let isCached = offlineCache.isCached(track.listenId)
                                let isDownloading = offlineCache.downloadingIds.contains(track.listenId)
                                Button {
                                    if isCached {
                                        showOfflineCacheSheet = true
                                    } else {
                                        Task { await offlineCache.download(track: track, workspace: workspace) }
                                    }
                                } label: {
                                    if isDownloading {
                                        ProgressView().controlSize(.small)
                                    } else {
                                        Image(systemName: isCached ? "checkmark.circle.fill" : "arrow.down.circle")
                                            .font(.title3)
                                            .foregroundStyle(isCached ? tingWeChatGreen : .secondary)
                                    }
                                }
                                .accessibilityLabel(AppLanguage.text(isCached ? "已缓存" : "离线缓存"))
                            }

                            Button {
                                showSleepTimerSheet = true
                            } label: {
                                HStack(spacing: 3) {
                                    Image(systemName: player.sleepTimerOption == .off ? "moon.zzz" : "moon.zzz.fill")
                                        .font(.title3)
                                    if let sleepText = player.sleepTimerStatusText {
                                        Text(sleepText)
                                            .font(.caption2.monospacedDigit())
                                    }
                                }
                                .foregroundStyle(player.sleepTimerOption == .off ? Color.secondary : tingWeChatGreen)
                            }
                            .accessibilityLabel(AppLanguage.text("定时关闭"))

                            Button {
                                Task { await player.addToLaterPlaylist(track: track, workspace: workspace) }
                            } label: {
                                Image(
                                    systemName: player.playlistListenIds.contains(track.listenId)
                                        ? "checkmark.circle.fill"
                                        : "text.badge.plus"
                                )
                                .font(.title3)
                                .foregroundStyle(player.playlistListenIds.contains(track.listenId) ? tingWeChatGreen : .secondary)
                            }

                            if !track.listenId.isEmpty {
                                Button {
                                    albumPickerTrack = track
                                } label: {
                                    Image(systemName: "music.note.list")
                                        .font(.title3)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                        .padding(.bottom, 12)
                    }
                }
                .padding(.top, 10)
            }
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button {
                        dismiss()
                    } label: {
                        Image(systemName: "chevron.down")
                    }
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    if player.currentTrack != nil {
                        Button {
                            showShareActions = true
                        } label: {
                            Image(systemName: "square.and.arrow.up")
                        }
                        .accessibilityLabel(AppLanguage.text("分享或设为状态"))
                    }
                    Button {
                        withAnimation { showLyricsView.toggle() }
                    } label: {
                        Image(systemName: showLyricsView ? "photo" : "text.quote")
                    }
                }
            }
            .confirmationDialog(
                AppLanguage.text("分享这首歌"),
                isPresented: $showShareActions,
                titleVisibility: .visible
            ) {
                if store != nil {
                    Button(AppLanguage.text("转发给朋友")) {
                        showShareToChat = true
                    }
                }
                Button(AppLanguage.text("分享到朋友圈")) {
                    showShareToMoments = true
                }
                if let track = player.currentTrack {
                    Button(AppLanguage.text("设为微信状态（听歌）")) {
                        Task {
                            await publishMusicTextStatus(track: track, workspace: workspace)
                        }
                    }
                }
                Button(AppLanguage.text("取消"), role: .cancel) {}
            }
            .sheet(isPresented: $showShareToChat) {
                if let track = player.currentTrack, let store {
                    TingShareToChatSheet(
                        track: track,
                        resolvedAudioURL: player.lastResolvedAudioURL,
                        workspace: workspace,
                        store: store
                    )
                }
            }
            .sheet(isPresented: $showShareToMoments) {
                if let track = player.currentTrack {
                    TingShareToMomentsSheet(
                        track: track,
                        resolvedAudioURL: player.lastResolvedAudioURL,
                        workspace: workspace
                    )
                }
            }
            .sheet(item: $albumPickerTrack) { t in
                TingAlbumPickerSheet(track: t, workspace: workspace)
            }
            .task(id: player.currentTrack?.listenId) {
                likeCount = 0
                friendLikeCount = 0
                commentCount = 0
                shareCount = 0
                friendLikeAvatars = []
                featuredComments = []
                guard let lid = player.currentTrack?.listenId, !lid.isEmpty,
                      let workspace, workspace.phase == .connected else { return }
                if case .success(let reply) = await workspace.callMobileFeature("ting_action", params: [
                    "op": "comment_info",
                    "listen_id": lid,
                ]), let ting = reply.ting {
                    likeCount = ting.likeCount ?? 0
                    friendLikeCount = ting.friendLikeCount ?? 0
                    commentCount = ting.commentCount ?? 0
                    shareCount = ting.shareCount ?? 0
                    friendLikeAvatars = ting.friendLikeAvatars ?? []
                    featuredComments = ting.featuredComments ?? []
                }
            }
            .sheet(isPresented: $showCommentsSheet) {
                NavigationStack {
                    VStack(spacing: 0) {
                        List {
                            if comments.isEmpty {
                                Text(AppLanguage.text("暂无评论"))
                                    .foregroundStyle(.secondary)
                            } else {
                                ForEach(Array(comments.enumerated()), id: \.offset) { idx, c in
                                    VStack(alignment: .leading, spacing: 6) {
                                        HStack(spacing: 8) {
                                            if let avatar = c.headImg, let u = URL(string: avatar) {
                                                AsyncImage(url: u) { phase in
                                                    if let img = phase.image {
                                                        img.resizable().scaledToFill()
                                                    } else {
                                                        Circle().fill(Color(.tertiarySystemFill))
                                                    }
                                                }
                                                .frame(width: 24, height: 24)
                                                .clipShape(Circle())
                                            }
                                            Text(c.nickname).font(.caption.bold()).foregroundStyle(.secondary)
                                            if let replyTo = c.replyTo, !replyTo.isEmpty {
                                                Text("回复 @\(replyTo)")
                                                    .font(.caption2)
                                                    .foregroundStyle(tingWeChatGreen)
                                            }
                                            Spacer()
                                        }

                                        Text(c.content).font(.subheadline)

                                        HStack(spacing: 14) {
                                            Button {
                                                guard let track = player.currentTrack, !c.commentId.isEmpty,
                                                      let workspace, workspace.phase == .connected else { return }
                                                let nextLiked = !(c.isLiked ?? false)
                                                comments[idx].isLiked = nextLiked
                                                if nextLiked {
                                                    comments[idx].likeNum += 1
                                                } else if comments[idx].likeNum > 0 {
                                                    comments[idx].likeNum -= 1
                                                }
                                                Task {
                                                    _ = await workspace.callMobileFeature("ting_advanced_action", params: [
                                                        "op": "comment_like",
                                                        "listen_id": track.listenId,
                                                        "comment_id": c.commentId,
                                                        "cancel": !nextLiked,
                                                    ])
                                                }
                                            } label: {
                                                HStack(spacing: 3) {
                                                    Image(systemName: (c.isLiked ?? false) ? "heart.fill" : "heart")
                                                        .foregroundStyle((c.isLiked ?? false) ? .pink : .secondary)
                                                    if c.likeNum > 0 {
                                                        Text("\(c.likeNum)").foregroundStyle(.secondary)
                                                    }
                                                }
                                                .font(.caption)
                                            }
                                            .buttonStyle(.plain)

                                            Button {
                                                replyTargetComment = c
                                            } label: {
                                                Label(AppLanguage.text("回复"), systemImage: "arrowshape.turn.up.left")
                                                    .font(.caption)
                                                    .foregroundStyle(.secondary)
                                            }
                                            .buttonStyle(.plain)

                                            if c.isMine == true || (!c.commentId.isEmpty && c.username == workspace?.account) {
                                                Button(role: .destructive) {
                                                    guard let track = player.currentTrack,
                                                          let workspace, workspace.phase == .connected else { return }
                                                    let cid = c.commentId
                                                    comments.removeAll { $0.commentId == cid }
                                                    Task {
                                                        _ = await workspace.callMobileFeature("ting_advanced_action", params: [
                                                            "op": "comment_delete",
                                                            "listen_id": track.listenId,
                                                            "comment_id": cid,
                                                        ])
                                                    }
                                                } label: {
                                                    Text(AppLanguage.text("删除"))
                                                        .font(.caption)
                                                }
                                                .buttonStyle(.plain)
                                            }
                                        }
                                    }
                                    .padding(.vertical, 4)
                                }
                            }
                        }

                        if let replyTargetComment {
                            HStack {
                                Text("回复 @\(replyTargetComment.nickname)")
                                    .font(.caption)
                                    .foregroundStyle(tingWeChatGreen)
                                Spacer()
                                Button {
                                    self.replyTargetComment = nil
                                } label: {
                                    Image(systemName: "xmark.circle.fill")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .padding(.horizontal)
                            .padding(.top, 6)
                            .background(.bar)
                        }

                        HStack(spacing: 8) {
                            TextField(
                                replyTargetComment != nil ? AppLanguage.text("写下回复…") : AppLanguage.text("写下听歌感受…"),
                                text: $commentDraft
                            )
                            .textFieldStyle(.roundedBorder)
                            Button(AppLanguage.text("发送")) {
                                let txt = commentDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                                guard !txt.isEmpty, let track = player.currentTrack, let workspace, workspace.phase == .connected else { return }
                                let target = replyTargetComment
                                Task {
                                    var params: [String: Any] = [
                                        "op": target != nil ? "comment_reply" : "comment_post",
                                        "listen_id": track.listenId,
                                        "content": txt,
                                    ]
                                    if let target {
                                        params["comment_id"] = target.commentId
                                        params["reply_to"] = target.nickname
                                    }
                                    _ = await workspace.callMobileFeature("ting_advanced_action", params: params)
                                    commentDraft = ""
                                    replyTargetComment = nil
                                    if case .success(let r) = await workspace.callMobileFeature("ting_advanced_action", params: [
                                        "op": "comment_list",
                                        "listen_id": track.listenId,
                                    ]) {
                                        comments = r.tingAdvanced?.comments ?? []
                                    }
                                }
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(tingWeChatGreen)
                        }
                        .padding()
                        .background(.bar)
                    }
                    .navigationTitle(AppLanguage.text("歌曲评论"))
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button(AppLanguage.text("关闭")) { showCommentsSheet = false }
                        }
                    }
                }
            }
            .sheet(isPresented: $showQueueSheet) {
                NavigationStack {
                    List {
                        ForEach(Array(player.queue.enumerated()), id: \.offset) { idx, item in
                            Button {
                                player.play(track: item, in: player.queue, workspace: workspace)
                                showQueueSheet = false
                            } label: {
                                HStack {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(item.title)
                                            .foregroundStyle(idx == player.currentIndex ? tingWeChatGreen : .primary)
                                            .fontWeight(idx == player.currentIndex ? .semibold : .regular)
                                        if !item.author.isEmpty {
                                            Text(item.author)
                                                .font(.caption)
                                                .foregroundStyle(.secondary)
                                        }
                                    }
                                    Spacer()
                                    if idx == player.currentIndex {
                                        Image(systemName: "waveform")
                                            .foregroundStyle(tingWeChatGreen)
                                    }
                                }
                            }
                        }
                    }
                    .navigationTitle("\(AppLanguage.text("播放队列")) (\(player.queue.count))")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button(AppLanguage.text("关闭")) { showQueueSheet = false }
                        }
                    }
                }
            }
            .sheet(isPresented: $showSleepTimerSheet) {
                NavigationStack {
                    List {
                        if let sleepText = player.sleepTimerStatusText {
                            Section {
                                LabeledContent(AppLanguage.text("当前定时"), value: sleepText)
                            }
                        }
                        Section(AppLanguage.text("选择睡眠定时")) {
                            ForEach(TingSleepTimerOption.allOptions) { option in
                                Button {
                                    player.setSleepTimer(option)
                                    showSleepTimerSheet = false
                                } label: {
                                    HStack {
                                        Text(option.title).foregroundStyle(.primary)
                                        Spacer()
                                        if player.sleepTimerOption == option {
                                            Image(systemName: "checkmark")
                                                .foregroundStyle(tingWeChatGreen)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    .navigationTitle(AppLanguage.text("定时关闭"))
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button(AppLanguage.text("关闭")) { showSleepTimerSheet = false }
                        }
                    }
                }
                .presentationDetents([.medium])
            }
            .sheet(isPresented: $showOfflineCacheSheet) {
                TingOfflineCacheSheet(player: player, workspace: workspace)
            }
            .sheet(item: $singerWikiSelection) { selection in
                TingSingerWikiSheet(singerName: selection.name, workspace: workspace) { selectedTrack in
                    player.play(track: selectedTrack, in: [selectedTrack], workspace: workspace)
                }
            }
        }
    }

    @ViewBuilder
    private var lyricScrollArea: some View {
        if player.lyricLines.isEmpty {
            ScrollView {
                VStack(spacing: 12) {
                    Text(player.lyricText ?? AppLanguage.text("暂无歌词"))
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                    if showTranslateLyric, let trans = player.translateLyricText, !trans.isEmpty {
                        Divider().padding(.horizontal, 40)
                        Text(trans)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                    }
                }
                .padding()
                .frame(maxWidth: .infinity)
            }
        } else {
            ZStack(alignment: .topTrailing) {
                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(spacing: 14) {
                            ForEach(Array(player.lyricLines.enumerated()), id: \.offset) { idx, line in
                                let isActive = player.activeLyricIndex == idx
                                let transLine = translatedLineText(for: line, index: idx)
                                Button {
                                    player.seekToLyric(line)
                                } label: {
                                    VStack(spacing: 4) {
                                        Text(line.text)
                                            .font(isActive ? .body.bold() : .subheadline)
                                            .foregroundStyle(isActive ? tingWeChatGreen : .secondary)
                                            .multilineTextAlignment(.center)
                                        if showTranslateLyric, let transLine, !transLine.isEmpty {
                                            Text(transLine)
                                                .font(isActive ? .footnote.weight(.medium) : .caption)
                                                .foregroundStyle(isActive ? tingWeChatGreen.opacity(0.85) : Color.secondary.opacity(0.75))
                                                .multilineTextAlignment(.center)
                                        }
                                    }
                                    .frame(maxWidth: .infinity)
                                    .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                .padding(.horizontal, 24)
                                .id(idx)
                            }
                        }
                        .padding(.vertical, 28)
                    }
                    .onChange(of: player.activeLyricIndex) { _, activeIdx in
                        if let activeIdx {
                            withAnimation(.easeInOut(duration: 0.25)) {
                                proxy.scrollTo(activeIdx, anchor: .center)
                            }
                        }
                    }
                }

                if !player.translateLyricLines.isEmpty || (player.translateLyricText?.isEmpty == false) {
                    Button {
                        showTranslateLyric.toggle()
                    } label: {
                        Text(AppLanguage.text("译"))
                            .font(.caption.bold())
                            .padding(.horizontal, 9)
                            .padding(.vertical, 5)
                            .background(showTranslateLyric ? tingWeChatGreen : Color(.secondarySystemFill))
                            .foregroundStyle(showTranslateLyric ? .white : .secondary)
                            .clipShape(Capsule())
                    }
                    .padding(.trailing, 14)
                    .padding(.top, 6)
                }
            }
        }
    }

    private func translatedLineText(for line: TingLyricLine, index: Int) -> String? {
        let transLines = player.translateLyricLines
        guard !transLines.isEmpty else { return nil }
        if let t = line.time {
            if let match = transLines.first(where: { mt in
                if let mtTime = mt.time { return abs(mtTime - t) < 0.35 }
                return false
            }) {
                return match.text
            }
        }
        if index < transLines.count {
            return transLines[index].text
        }
        return nil
    }
}

private struct TingFriendsLikeBar: View {
    let likeCount: UInt32
    let friendLikeCount: UInt32
    let commentCount: UInt32
    let shareCount: UInt32
    let friendLikeAvatars: [String]
    let featuredComments: [String]
    let accentColor: Color
    let onTapComments: () -> Void

    var body: some View {
        Button(action: onTapComments) {
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 8) {
                    if !friendLikeAvatars.isEmpty {
                        HStack(spacing: -6) {
                            ForEach(Array(friendLikeAvatars.prefix(5).enumerated()), id: \.offset) { _, urlStr in
                                AsyncImage(url: URL(string: urlStr)) { phase in
                                    if let img = phase.image {
                                        img.resizable().scaledToFill()
                                    } else {
                                        Circle().fill(accentColor.opacity(0.2))
                                    }
                                }
                                .frame(width: 22, height: 22)
                                .clipShape(Circle())
                                .overlay(Circle().stroke(Color(.systemBackground), lineWidth: 1.5))
                            }
                        }
                    }
                    if friendLikeCount > 0 {
                        Text("\(friendLikeCount) \(AppLanguage.text("位朋友赞过"))")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.primary)
                    } else if likeCount > 0 {
                        Text("\(likeCount) \(AppLanguage.text("人赞过"))")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    HStack(spacing: 10) {
                        if commentCount > 0 {
                            Label("\(commentCount)", systemImage: "bubble.right")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        if shareCount > 0 {
                            Label("\(shareCount)", systemImage: "arrowshape.turn.up.right")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                if let quote = featuredComments.first, !quote.isEmpty {
                    Text("“\(quote)”")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(Color(.secondarySystemGroupedBackground).opacity(0.85))
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        }
        .buttonStyle(.plain)
    }
}

@MainActor
private struct TingOfflineCacheSheet: View {
    @ObservedObject var player: TingAudioPlayerController
    let workspace: NativeWorkspace?
    @ObservedObject private var offlineCache = TingOfflineCacheManager.shared
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if let notice = offlineCache.statusNotice, !notice.isEmpty {
                    Section {
                        Text(notice).font(.footnote).foregroundStyle(.secondary)
                    }
                }
                if offlineCache.entries.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("暂无已缓存曲目"),
                        systemImage: "arrow.down.circle",
                        description: Text(AppLanguage.text("在播放器中点击下载图标，即可离线收听缓存音频。"))
                    )
                } else {
                    Section {
                        LabeledContent(
                            AppLanguage.text("缓存占用"),
                            value: ByteCountFormatter.string(fromByteCount: offlineCache.totalCachedBytes, countStyle: .file)
                        )
                    }
                    Section(AppLanguage.text("已缓存曲目")) {
                        let cachedQueue = offlineCache.entries.map(\.asTrackPayload)
                        ForEach(offlineCache.entries) { entry in
                            Button {
                                player.play(track: entry.asTrackPayload, in: cachedQueue, workspace: workspace)
                                dismiss()
                            } label: {
                                HStack(spacing: 12) {
                                    TingArtworkView(urlString: entry.coverUrl, size: 42, cornerRadius: 8)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(entry.title)
                                            .font(.subheadline.weight(.medium))
                                            .foregroundStyle(.primary)
                                            .lineLimit(1)
                                        HStack(spacing: 6) {
                                            if !entry.author.isEmpty {
                                                Text(entry.author)
                                            }
                                            Text(ByteCountFormatter.string(fromByteCount: entry.fileSizeBytes, countStyle: .file))
                                        }
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                    }
                                    Spacer()
                                    if player.currentTrack?.listenId == entry.listenId && player.isPlaying {
                                        Image(systemName: "waveform")
                                            .foregroundStyle(tingWeChatGreen)
                                    }
                                }
                            }
                            .swipeActions {
                                Button(AppLanguage.text("删除"), role: .destructive) {
                                    offlineCache.remove(listenId: entry.listenId)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(AppLanguage.text("已缓存曲目"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
                if !offlineCache.entries.isEmpty {
                    ToolbarItem(placement: .primaryAction) {
                        Button(AppLanguage.text("清空"), role: .destructive) {
                            offlineCache.clearAll()
                        }
                    }
                }
            }
        }
    }
}

// MARK: - 微信来电铃声 (RingBack)

private func formatRingDuration(_ ms: UInt32) -> String {
    guard ms > 0 else { return "" }
    let totalSecs = Int(ms / 1000)
    let m = totalSecs / 60
    let s = totalSecs % 60
    return String(format: "%d:%02d", m, s)
}

private func formatRingHistoryDate(_ ts: UInt32) -> String {
    guard ts > 0 else { return "" }
    let d = Date(timeIntervalSince1970: TimeInterval(ts))
    let f = DateFormatter()
    f.locale = Locale(identifier: "zh_CN")
    f.dateFormat = "yyyy-MM-dd HH:mm"
    return f.string(from: d)
}

@MainActor
private final class RingBackAuditionPlayer: ObservableObject {
    @Published var playingKey: String?
    @Published var loadingKey: String?
    @Published var errorText: String?

    nonisolated(unsafe) private var player: AVPlayer?
    nonisolated(unsafe) private var endObserver: NSObjectProtocol?

    deinit {
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
        }
        player?.pause()
    }

    func key(for item: RingBackItemPayload, prefix: String) -> String {
        "\(prefix)-\(item.ringType)-\(item.ringId)-\(item.seq ?? 0)"
    }

    func togglePlay(item: RingBackItemPayload, prefix: String, workspace: NativeWorkspace?) async {
        let k = key(for: item, prefix: prefix)
        if playingKey == k {
            stop()
            return
        }
        stop()
        errorText = nil

        if let audioStr = item.audioUrl?.trimmingCharacters(in: .whitespacesAndNewlines),
           !audioStr.isEmpty,
           let url = URL(string: audioStr) {
            playURL(url, key: k, startTs: item.startTs ?? 0)
            return
        }

        if item.ringType == 2, let workspace, workspace.phase == .connected, !item.ringId.isEmpty {
            loadingKey = k
            defer {
                if loadingKey == k { loadingKey = nil }
            }
            var params: [String: Any] = [
                "op": "resolve_finder",
                "ring_id": item.ringId,
                "ring_type": 2,
            ]
            if let nonce = item.finderNonceId, !nonce.isEmpty {
                params["finder_nonce_id"] = nonce
            }
            if let finderUser = item.finderUsername, !finderUser.isEmpty {
                params["username"] = finderUser
            }
            switch await workspace.callMobileFeature("ringback_action", params: params) {
            case .success(let reply):
                if let path = reply.finderVideo?.localPath, !path.isEmpty {
                    playURL(URL(fileURLWithPath: path), key: k, startTs: item.startTs ?? 0)
                } else if let remote = reply.ringBack?.items.first?.audioUrl, let url = URL(string: remote) {
                    playURL(url, key: k, startTs: item.startTs ?? 0)
                } else {
                    errorText = AppLanguage.text("该视频号铃声暂时无法获取音频")
                }
            case .failure(let err):
                errorText = err.message
            }
            return
        }

        errorText = AppLanguage.text("该铃声暂无可试听音频")
    }

    private func playURL(_ url: URL, key: String, startTs: UInt32) {
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .default)
        try? AVAudioSession.sharedInstance().setActive(true)
        let item = AVPlayerItem(url: url)
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                self?.stop()
            }
        }
        let p = AVPlayer(playerItem: item)
        if startTs > 0 {
            p.seek(to: CMTime(seconds: Double(startTs), preferredTimescale: 600))
        }
        player = p
        playingKey = key
        p.play()
    }

    func stop() {
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
        }
        endObserver = nil
        player?.pause()
        player = nil
        playingKey = nil
        loadingKey = nil
    }
}

@MainActor
private struct RingBackAuditionButton: View {
    let item: RingBackItemPayload
    let keyPrefix: String
    @ObservedObject var audition: RingBackAuditionPlayer
    let workspace: NativeWorkspace?

    private var k: String { audition.key(for: item, prefix: keyPrefix) }

    var body: some View {
        Button {
            Task { await audition.togglePlay(item: item, prefix: keyPrefix, workspace: workspace) }
        } label: {
            if audition.loadingKey == k {
                ProgressView()
                    .controlSize(.small)
                    .frame(width: 26, height: 26)
            } else {
                Image(systemName: audition.playingKey == k ? "stop.circle.fill" : "play.circle.fill")
                    .font(.system(size: 24))
                    .foregroundStyle(audition.playingKey == k ? Color.red : Color(red: 0.03, green: 0.76, blue: 0.38))
            }
        }
        .buttonStyle(.borderless)
        .disabled((item.audioUrl ?? "").isEmpty && item.ringType != 2)
        .accessibilityLabel(audition.playingKey == k ? AppLanguage.text("停止试听") : AppLanguage.text("试听铃声"))
    }
}

@MainActor
struct RingBackHubPanel: View {
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil

    private enum ActiveSheet: Identifiable {
        case picker(targetUsername: String?, displayName: String?)
        case pickFriend(ringForAssignment: RingBackItemPayload?)

        var id: String {
            switch self {
            case .picker(let uname, _): return "picker-\(uname ?? "self")"
            case .pickFriend(let ring): return "friend-\(ring?.ringId ?? "choose")"
            }
        }
    }

    @StateObject private var audition = RingBackAuditionPlayer()
    @State private var myRing: RingBackItemPayload?
    @State private var friendRings: [RingBackItemPayload] = []
    @State private var friendsHasMore = false
    @State private var friendsNextSeq: UInt64 = 0
    @State private var recommended: [RingBackItemPayload] = []
    @State private var recHasMore = false
    @State private var recNextOffset: UInt32 = 0
    @State private var loading = false
    @State private var loadingMoreFriends = false
    @State private var loadingMoreRec = false
    @State private var busy = false
    @State private var activeSheet: ActiveSheet?
    @State private var showHistory = false
    @State private var notice: String?

    private let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

    private func regularFriends() -> [Chat] {
        guard let store else { return [] }
        let own = workspace?.account ?? ""
        return (store.categorizedDirectory("")[.direct] ?? []).filter { chat in
            let p = store.snapshot.directory?.contacts[chat.id]
            return !chat.isKefuContact
                && !chat.id.hasSuffix("@openim")
                && p?.isWeComContact != true
                && p?.blocked != true
                && (own.isEmpty || chat.id.caseInsensitiveCompare(own) != .orderedSame)
        }
    }

    private func friendChat(for username: String) -> Chat? {
        regularFriends().first { $0.id.caseInsensitiveCompare(username) == .orderedSame }
    }

    private func friendDisplayName(for username: String) -> String {
        if let chat = friendChat(for: username), let store {
            return store.currentTitle(chat)
        }
        if let p = store?.snapshot.directory?.contacts[username] {
            if let remark = p.remark, !remark.isEmpty { return remark }
            if let nick = p.nickname, !nick.isEmpty { return nick }
        }
        return username
    }

    var body: some View {
        List {
            // 1. 当前来电铃声
            Section {
                if loading && myRing == nil && recommended.isEmpty {
                    HStack(spacing: 10) {
                        ProgressView()
                        Text(AppLanguage.text("正在读取来电铃声配置…"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 6)
                } else if let ring = myRing {
                    VStack(alignment: .leading, spacing: 12) {
                        HStack(spacing: 12) {
                            TingArtworkView(urlString: ring.coverUrl, size: 54, cornerRadius: 10, fallbackIcon: ring.ringType == 2 ? "video.fill" : "music.note")
                            VStack(alignment: .leading, spacing: 4) {
                                Text(ring.title)
                                    .font(.headline)
                                    .lineLimit(1)
                                HStack(spacing: 6) {
                                    Text(ring.ringType == 2 ? AppLanguage.text("视频号") : AppLanguage.text("音乐"))
                                        .font(.caption2.weight(.medium))
                                        .padding(.horizontal, 6)
                                        .padding(.vertical, 1)
                                        .background(wechatGreen.opacity(0.14), in: Capsule())
                                        .foregroundStyle(wechatGreen)
                                    let sub = [ring.author, formatRingDuration(ring.durationMs)].filter { !$0.isEmpty }.joined(separator: " · ")
                                    if !sub.isEmpty {
                                        Text(sub)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                    }
                                }
                            }
                            Spacer(minLength: 4)
                            RingBackAuditionButton(item: ring, keyPrefix: "my", audition: audition, workspace: workspace)
                        }

                        HStack(spacing: 10) {
                            Button {
                                activeSheet = .picker(targetUsername: nil, displayName: nil)
                            } label: {
                                Label(AppLanguage.text("更换铃声"), systemImage: "music.note.list")
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(.white)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 8)
                                    .background(wechatGreen, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                            }
                            .buttonStyle(.borderless)
                            .disabled(busy || workspace?.phase != .connected)

                            Button(role: .destructive) {
                                Task { await resetMyRing(ring) }
                            } label: {
                                Text(AppLanguage.text("恢复默认铃声"))
                                    .font(.subheadline)
                                    .foregroundStyle(.red)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 8)
                                    .background(Color.red.opacity(0.1), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                            }
                            .buttonStyle(.borderless)
                            .disabled(busy || workspace?.phase != .connected)
                        }
                    }
                    .padding(.vertical, 4)
                } else {
                    HStack(spacing: 12) {
                        Image(systemName: "phone.and.waveform.fill")
                            .font(.title2)
                            .foregroundStyle(wechatGreen)
                            .frame(width: 48, height: 48)
                            .background(wechatGreen.opacity(0.12), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        VStack(alignment: .leading, spacing: 3) {
                            Text(AppLanguage.text("微信默认铃声"))
                                .font(.headline)
                            Text(AppLanguage.text("当前未设置自定义来电铃声"))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button {
                            activeSheet = .picker(targetUsername: nil, displayName: nil)
                        } label: {
                            Text(AppLanguage.text("更换铃声"))
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(wechatGreen, in: Capsule())
                        }
                        .buttonStyle(.borderless)
                        .disabled(workspace?.phase != .connected)
                    }
                    .padding(.vertical, 4)
                }
            } header: {
                Text(AppLanguage.text("我的来电铃声"))
            } footer: {
                Text(AppLanguage.text("朋友拨打你的微信语音或视频通话时，将听到你设置的来电铃声。"))
            }

            // 2. 为朋友设置专属铃声
            Section {
                ForEach(Array(friendRings.enumerated()), id: \.offset) { _, item in
                    let uname = item.friendUsername ?? ""
                    let matchedChat = friendChat(for: uname)
                    HStack(spacing: 10) {
                        if let matchedChat, let store {
                            Avatar(chat: matchedChat, size: 40, store: store, workspace: workspace)
                        } else {
                            TingArtworkView(urlString: item.coverUrl, size: 40, cornerRadius: 8, fallbackIcon: "person.fill")
                        }
                        VStack(alignment: .leading, spacing: 3) {
                            Text(friendDisplayName(for: uname))
                                .font(.subheadline.weight(.medium))
                                .lineLimit(1)
                            Text([item.title, item.author].filter { !$0.isEmpty }.joined(separator: " · "))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                        Spacer(minLength: 4)
                        RingBackAuditionButton(item: item, keyPrefix: "fr-\(uname)", audition: audition, workspace: workspace)
                        Button {
                            activeSheet = .picker(targetUsername: uname, displayName: friendDisplayName(for: uname))
                        } label: {
                            Text(AppLanguage.text("更换"))
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.primary)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .background(Color.secondary.opacity(0.14), in: Capsule())
                        }
                        .buttonStyle(.borderless)
                        .disabled(busy || workspace?.phase != .connected)
                    }
                    .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                        if !uname.isEmpty {
                            Button(AppLanguage.text("恢复默认"), role: .destructive) {
                                Task { await resetFriendRing(item, username: uname) }
                            }
                        }
                    }
                }

                if friendsHasMore {
                    Button {
                        Task { await loadMoreFriends() }
                    } label: {
                        HStack {
                            Spacer()
                            if loadingMoreFriends {
                                ProgressView()
                            } else {
                                Text(AppLanguage.text("加载更多专属铃声"))
                                    .font(.subheadline)
                            }
                            Spacer()
                        }
                    }
                    .disabled(loadingMoreFriends)
                }

                Button {
                    activeSheet = .pickFriend(ringForAssignment: nil)
                } label: {
                    Label(AppLanguage.text("为朋友设置专属铃声"), systemImage: "plus.circle.fill")
                        .foregroundStyle(wechatGreen)
                }
                .disabled(workspace?.phase != .connected || regularFriends().isEmpty)
            } header: {
                Text(AppLanguage.text("为朋友设置专属铃声"))
            } footer: {
                if regularFriends().isEmpty {
                    Text(AppLanguage.text("暂未同步到好友列表，连接微信后可选择朋友并设置专属铃声。"))
                } else {
                    Text(AppLanguage.text("指定朋友拨打语音或视频通话时，将优先播放为他设置好的专属来电铃声；左滑可恢复默认。"))
                }
            }

            // 3. 热门铃声推荐
            Section {
                if recommended.isEmpty && !loading {
                    ContentUnavailableView(
                        AppLanguage.text("暂无推荐铃声"),
                        systemImage: "bell.and.waves.left.and.right",
                        description: Text(AppLanguage.text("可点击右上角「更换铃声」搜索歌曲、歌手或视频号。"))
                    )
                } else {
                    ForEach(Array(recommended.enumerated()), id: \.offset) { _, item in
                        HStack(spacing: 12) {
                            TingArtworkView(urlString: item.coverUrl, size: 46, cornerRadius: 8, fallbackIcon: item.ringType == 2 ? "video.fill" : "music.note")
                            VStack(alignment: .leading, spacing: 3) {
                                Text(item.title)
                                    .font(.subheadline.weight(.medium))
                                    .lineLimit(1)
                                let meta = [
                                    item.author,
                                    formatRingDuration(item.durationMs),
                                    item.settingCount > 0 ? "\(item.settingCount)\(AppLanguage.text("人使用"))" : ""
                                ].filter { !$0.isEmpty }.joined(separator: " · ")
                                if !meta.isEmpty {
                                    Text(meta)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                }
                            }
                            Spacer(minLength: 4)
                            RingBackAuditionButton(item: item, keyPrefix: "rec", audition: audition, workspace: workspace)
                            Menu {
                                Button {
                                    Task { await setRingBack(item, username: nil) }
                                } label: {
                                    Label(AppLanguage.text("设为我的来电铃声"), systemImage: "phone.fill")
                                }
                                if !regularFriends().isEmpty {
                                    Button {
                                        activeSheet = .pickFriend(ringForAssignment: item)
                                    } label: {
                                        Label(AppLanguage.text("设为朋友专属铃声"), systemImage: "person.badge.plus")
                                    }
                                }
                            } label: {
                                Text(AppLanguage.text("设为铃声"))
                                    .font(.caption.weight(.medium))
                                    .foregroundStyle(.primary)
                                    .lineLimit(1)
                                    .fixedSize(horizontal: true, vertical: false)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 5)
                                    .background(Color.secondary.opacity(0.14), in: Capsule())
                            }
                            .buttonStyle(.borderless)
                            .disabled(busy || workspace?.phase != .connected)
                        }
                    }
                    if recHasMore {
                        Button {
                            Task { await loadMoreRecommended() }
                        } label: {
                            HStack {
                                Spacer()
                                if loadingMoreRec {
                                    ProgressView()
                                } else {
                                    Text(AppLanguage.text("加载更多推荐"))
                                        .font(.subheadline)
                                }
                                Spacer()
                            }
                        }
                        .disabled(loadingMoreRec)
                    }
                }
            } header: {
                HStack {
                    Text(AppLanguage.text("推荐铃声"))
                    Spacer()
                    Button(AppLanguage.text("搜索更多")) {
                        activeSheet = .picker(targetUsername: nil, displayName: nil)
                    }
                    .font(.caption.weight(.medium))
                    .textCase(nil)
                }
            }
        }
        .refreshable { await loadAll() }
        .navigationTitle(AppLanguage.text("来电铃声"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    showHistory = true
                } label: {
                    Label(AppLanguage.text("历史记录"), systemImage: "clock.arrow.circlepath")
                }
            }
        }
        .navigationDestination(isPresented: $showHistory) {
            RingBackHistoryView(workspace: workspace, store: store) {
                Task { await loadMyAndFriends() }
            }
        }
        .sheet(item: $activeSheet) { sheet in
            switch sheet {
            case .picker(let targetUsername, let displayName):
                RingBackPickerSheet(
                    workspace: workspace,
                    targetUsername: targetUsername,
                    targetDisplayName: displayName
                ) {
                    Task { await loadMyAndFriends() }
                }
            case .pickFriend(let ringForAssignment):
                RingBackFriendPickerSheet(
                    friends: regularFriends(),
                    store: store,
                    workspace: workspace,
                    existingFriendUsernames: Set(friendRings.compactMap(\.friendUsername))
                ) { selectedChat in
                    if let ring = ringForAssignment {
                        activeSheet = nil
                        Task { await setRingBack(ring, username: selectedChat.id) }
                    } else {
                        let name = friendDisplayName(for: selectedChat.id)
                        Task { @MainActor in
                            activeSheet = nil
                            do {
                                try await Task.sleep(for: .milliseconds(150))
                            } catch {
                                return
                            }
                            guard !Task.isCancelled else { return }
                            activeSheet = .picker(targetUsername: selectedChat.id, displayName: name)
                        }
                    }
                }
            }
        }
        .alert(AppLanguage.text("提示"), isPresented: Binding(get: {
            (notice ?? audition.errorText) != nil
        }, set: { if !$0 { notice = nil; audition.errorText = nil } })) {
            Button(AppLanguage.text("好"), role: .cancel) {
                notice = nil
                audition.errorText = nil
            }
        } message: {
            Text(notice ?? audition.errorText ?? "")
        }
        .task { await loadAll() }
        .onDisappear { audition.stop() }
    }

    private func loadAll() async {
        guard let workspace, workspace.phase == .connected else { return }
        loading = true
        defer { loading = false }
        async let myTask = workspace.callMobileFeature("ringback_action", params: ["op": "my"])
        async let friendsTask = workspace.callMobileFeature("ringback_action", params: ["op": "friends"])
        async let recTask = workspace.callMobileFeature("ringback_action", params: ["op": "recommend"])

        if case .success(let myRes) = await myTask {
            myRing = myRes.ringBack?.items.first
        }
        if case .success(let frRes) = await friendsTask {
            friendRings = frRes.ringBack?.items ?? []
            friendsHasMore = frRes.ringBack?.hasMore ?? false
            friendsNextSeq = frRes.ringBack?.nextSeq ?? 0
        }
        switch await recTask {
        case .success(let recRes):
            recommended = recRes.ringBack?.items ?? []
            recHasMore = recRes.ringBack?.hasMore ?? false
            recNextOffset = recRes.ringBack?.nextOffset ?? UInt32(recommended.count)
        case .failure(let err):
            if recommended.isEmpty {
                notice = AppLanguage.text("加载铃声失败：") + err.message
            }
        }
        workspace.updateRingBackCache(myRing: myRing, friendRings: friendRings)
    }

    private func loadMyAndFriends() async {
        guard let workspace, workspace.phase == .connected else { return }
        async let myTask = workspace.callMobileFeature("ringback_action", params: ["op": "my"])
        async let friendsTask = workspace.callMobileFeature("ringback_action", params: ["op": "friends"])
        if case .success(let myRes) = await myTask {
            myRing = myRes.ringBack?.items.first
        }
        if case .success(let frRes) = await friendsTask {
            friendRings = frRes.ringBack?.items ?? []
            friendsHasMore = frRes.ringBack?.hasMore ?? false
            friendsNextSeq = frRes.ringBack?.nextSeq ?? 0
        }
        workspace.updateRingBackCache(myRing: myRing, friendRings: friendRings)
    }

    private func loadMoreFriends() async {
        guard let workspace, workspace.phase == .connected, !loadingMoreFriends, friendsHasMore else { return }
        loadingMoreFriends = true
        defer { loadingMoreFriends = false }
        if case .success(let res) = await workspace.callMobileFeature("ringback_action", params: [
            "op": "friends",
            "cli_min_seq": friendsNextSeq,
        ]) {
            let more = res.ringBack?.items ?? []
            friendRings.append(contentsOf: more)
            friendsHasMore = (res.ringBack?.hasMore ?? false) && !more.isEmpty
            if let ns = res.ringBack?.nextSeq, ns > 0 { friendsNextSeq = ns }
        }
    }

    private func loadMoreRecommended() async {
        guard let workspace, workspace.phase == .connected, !loadingMoreRec, recHasMore else { return }
        loadingMoreRec = true
        defer { loadingMoreRec = false }
        if case .success(let res) = await workspace.callMobileFeature("ringback_action", params: [
            "op": "recommend",
            "offset": recNextOffset,
        ]) {
            let more = res.ringBack?.items ?? []
            recommended.append(contentsOf: more)
            recHasMore = (res.ringBack?.hasMore ?? false) && !more.isEmpty
            recNextOffset = res.ringBack?.nextOffset ?? (recNextOffset + UInt32(more.count))
        }
    }

    private func setRingBack(_ item: RingBackItemPayload, username: String?) async {
        guard let workspace, workspace.phase == .connected else { return }
        busy = true
        defer { busy = false }
        var params: [String: Any] = [
            "op": "set",
            "ring_id": item.ringId,
            "ring_type": item.ringType,
            "start_ts": item.startTs ?? 0,
            "end_ts": item.endTs ?? 0,
        ]
        if let nonce = item.finderNonceId, !nonce.isEmpty {
            params["finder_nonce_id"] = nonce
        }
        if let username, !username.isEmpty {
            params["username"] = username
        }
        switch await workspace.callMobileFeature("ringback_action", params: params) {
        case .success:
            if let username, !username.isEmpty {
                notice = "\(AppLanguage.text("已为")) \(friendDisplayName(for: username)) \(AppLanguage.text("设置专属来电铃声"))"
            } else {
                notice = AppLanguage.text("已设为我的微信来电铃声")
            }
            await loadMyAndFriends()
        case .failure(let err):
            notice = AppLanguage.text("设置铃声失败：") + err.message
        }
    }

    private func resetMyRing(_ item: RingBackItemPayload) async {
        guard let workspace, workspace.phase == .connected else { return }
        busy = true
        defer { busy = false }
        audition.stop()
        var params: [String: Any] = [
            "op": "reset",
            "ring_id": item.ringId,
            "ring_type": item.ringType,
            "start_ts": item.startTs ?? 0,
            "end_ts": item.endTs ?? 0,
        ]
        if let nonce = item.finderNonceId, !nonce.isEmpty {
            params["finder_nonce_id"] = nonce
        }
        switch await workspace.callMobileFeature("ringback_action", params: params) {
        case .success:
            myRing = nil
            notice = AppLanguage.text("已恢复为微信默认来电铃声")
            await loadMyAndFriends()
        case .failure(let err):
            notice = AppLanguage.text("恢复默认铃声失败：") + err.message
        }
    }

    private func resetFriendRing(_ item: RingBackItemPayload, username: String) async {
        guard let workspace, workspace.phase == .connected else { return }
        busy = true
        defer { busy = false }
        var params: [String: Any] = [
            "op": "reset",
            "ring_id": item.ringId,
            "ring_type": item.ringType,
            "username": username,
            "start_ts": item.startTs ?? 0,
            "end_ts": item.endTs ?? 0,
        ]
        if let nonce = item.finderNonceId, !nonce.isEmpty {
            params["finder_nonce_id"] = nonce
        }
        switch await workspace.callMobileFeature("ringback_action", params: params) {
        case .success:
            friendRings.removeAll { ($0.friendUsername ?? "").caseInsensitiveCompare(username) == .orderedSame }
            workspace.updateRingBackCache(myRing: myRing, friendRings: friendRings)
            notice = AppLanguage.text("已恢复该好友为默认来电铃声")
        case .failure(let err):
            notice = AppLanguage.text("恢复失败：") + err.message
        }
    }
}

@MainActor
private struct RingBackPickerSheet: View {
    let workspace: NativeWorkspace?
    let targetUsername: String?
    let targetDisplayName: String?
    var onApplied: () -> Void

    @Environment(\.dismiss) private var dismiss
    @StateObject private var audition = RingBackAuditionPlayer()
    @State private var query = ""
    @State private var items: [RingBackItemPayload] = []
    @State private var hasMore = false
    @State private var nextOffset: UInt32 = 0
    @State private var loading = false
    @State private var loadingMore = false
    @State private var settingId: String?
    @State private var errorNotice: String?

    private var isSearching: Bool { !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        NavigationStack {
            List {
                if loading && items.isEmpty {
                    ProgressView(AppLanguage.text("正在加载铃声…"))
                } else if items.isEmpty {
                    ContentUnavailableView(
                        isSearching ? AppLanguage.text("未找到相关铃声") : AppLanguage.text("暂无推荐铃声"),
                        systemImage: "music.note",
                        description: Text(AppLanguage.text("输入歌名、歌手或关键词搜索微信来电铃声。"))
                    )
                } else {
                    ForEach(Array(items.enumerated()), id: \.offset) { _, item in
                        HStack(spacing: 12) {
                            TingArtworkView(urlString: item.coverUrl, size: 46, cornerRadius: 8, fallbackIcon: item.ringType == 2 ? "video.fill" : "music.note")
                            VStack(alignment: .leading, spacing: 3) {
                                Text(item.title)
                                    .font(.subheadline.weight(.medium))
                                    .lineLimit(1)
                                let meta = [item.author, formatRingDuration(item.durationMs)].filter { !$0.isEmpty }.joined(separator: " · ")
                                if !meta.isEmpty {
                                    Text(meta)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                }
                            }
                            Spacer(minLength: 4)
                            RingBackAuditionButton(item: item, keyPrefix: "pick", audition: audition, workspace: workspace)
                            Button {
                                Task { await applySelection(item) }
                            } label: {
                                if settingId == item.ringId {
                                    ProgressView()
                                        .controlSize(.small)
                                        .padding(.horizontal, 12)
                                        .padding(.vertical, 5)
                                } else {
                                    Text(AppLanguage.text("设为铃声"))
                                        .font(.caption.weight(.medium))
                                        .foregroundStyle(.white)
                                        .lineLimit(1)
                                        .fixedSize(horizontal: true, vertical: false)
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 5)
                                        .background(Color(red: 0.03, green: 0.76, blue: 0.38), in: Capsule())
                                }
                            }
                            .buttonStyle(.borderless)
                            .disabled(settingId != nil || workspace?.phase != .connected)
                        }
                    }

                    if hasMore {
                        Button {
                            Task { await load(reset: false) }
                        } label: {
                            HStack {
                                Spacer()
                                if loadingMore { ProgressView() } else { Text(AppLanguage.text("加载更多")) }
                                Spacer()
                            }
                        }
                        .disabled(loadingMore)
                    }
                }
            }
            .searchable(text: $query, prompt: AppLanguage.text("搜索歌曲、歌手或视频号"))
            .onSubmit(of: .search) { Task { await load(reset: true) } }
            .onChange(of: query) { _, next in
                if next.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    Task { await load(reset: true) }
                }
            }
            .navigationTitle(targetDisplayName.map { "\(AppLanguage.text("为")) \($0) \(AppLanguage.text("设铃声"))" } ?? AppLanguage.text("选择来电铃声"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) {
                        audition.stop()
                        dismiss()
                    }
                }
            }
            .alert(AppLanguage.text("提示"), isPresented: Binding(get: {
                (errorNotice ?? audition.errorText) != nil
            }, set: { if !$0 { errorNotice = nil; audition.errorText = nil } })) {
                Button(AppLanguage.text("好"), role: .cancel) { errorNotice = nil; audition.errorText = nil }
            } message: {
                Text(errorNotice ?? audition.errorText ?? "")
            }
            .task { await load(reset: true) }
            .onDisappear { audition.stop() }
        }
    }

    private func load(reset: Bool) async {
        guard let workspace, workspace.phase == .connected else { return }
        if reset {
            loading = true
            nextOffset = 0
        } else {
            loadingMore = true
        }
        defer {
            loading = false
            loadingMore = false
        }
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        var params: [String: Any] = [
            "op": q.isEmpty ? "recommend" : "search",
            "offset": reset ? 0 : nextOffset,
        ]
        if !q.isEmpty { params["query"] = q }
        switch await workspace.callMobileFeature("ringback_action", params: params) {
        case .success(let reply):
            let newItems = reply.ringBack?.items ?? []
            if reset {
                items = newItems
            } else {
                items.append(contentsOf: newItems)
            }
            hasMore = (reply.ringBack?.hasMore ?? false) && !newItems.isEmpty
            nextOffset = reply.ringBack?.nextOffset ?? UInt32(items.count)
        case .failure(let err):
            errorNotice = err.message
        }
    }

    private func applySelection(_ item: RingBackItemPayload) async {
        guard let workspace, workspace.phase == .connected else { return }
        settingId = item.ringId
        defer { settingId = nil }
        var params: [String: Any] = [
            "op": "set",
            "ring_id": item.ringId,
            "ring_type": item.ringType,
            "start_ts": item.startTs ?? 0,
            "end_ts": item.endTs ?? 0,
        ]
        if let nonce = item.finderNonceId, !nonce.isEmpty {
            params["finder_nonce_id"] = nonce
        }
        if let uname = targetUsername, !uname.isEmpty {
            params["username"] = uname
        }
        switch await workspace.callMobileFeature("ringback_action", params: params) {
        case .success:
            audition.stop()
            onApplied()
            dismiss()
        case .failure(let err):
            errorNotice = AppLanguage.text("设置失败：") + err.message
        }
    }
}

@MainActor
private struct RingBackHistoryView: View {
    let workspace: NativeWorkspace?
    let store: DemoStore?
    var onApplied: () -> Void

    @StateObject private var audition = RingBackAuditionPlayer()
    @State private var items: [RingBackItemPayload] = []
    @State private var hasMore = false
    @State private var nextSeq: UInt64 = 0
    @State private var loading = false
    @State private var loadingMore = false
    @State private var showClearConfirm = false
    @State private var pendingFriendAssignRing: RingBackItemPayload?
    @State private var notice: String?

    private func regularFriends() -> [Chat] {
        guard let store else { return [] }
        let own = workspace?.account ?? ""
        return (store.categorizedDirectory("")[.direct] ?? []).filter { chat in
            let p = store.snapshot.directory?.contacts[chat.id]
            return !chat.isKefuContact
                && !chat.id.hasSuffix("@openim")
                && p?.isWeComContact != true
                && p?.blocked != true
                && (own.isEmpty || chat.id.caseInsensitiveCompare(own) != .orderedSame)
        }
    }

    var body: some View {
        List {
            if loading && items.isEmpty {
                ProgressView(AppLanguage.text("正在加载铃声历史记录…"))
            } else if items.isEmpty {
                ContentUnavailableView(
                    AppLanguage.text("暂无历史记录"),
                    systemImage: "clock",
                    description: Text(AppLanguage.text("你设过的微信来电铃声和朋友专属铃声会记录在这里。"))
                )
            } else {
                ForEach(Array(items.enumerated()), id: \.offset) { idx, item in
                    HStack(spacing: 12) {
                        TingArtworkView(urlString: item.coverUrl, size: 46, cornerRadius: 8, fallbackIcon: item.ringType == 2 ? "video.fill" : "music.note")
                        VStack(alignment: .leading, spacing: 3) {
                            Text(item.title)
                                .font(.subheadline.weight(.medium))
                                .lineLimit(1)
                            let meta = [item.author, formatRingHistoryDate(item.updateTime ?? 0)].filter { !$0.isEmpty }.joined(separator: " · ")
                            if !meta.isEmpty {
                                Text(meta)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                        }
                        Spacer(minLength: 4)
                        RingBackAuditionButton(item: item, keyPrefix: "hist-\(idx)", audition: audition, workspace: workspace)
                        Menu {
                            Button {
                                Task { await setHistoryRing(item, username: nil) }
                            } label: {
                                Label(AppLanguage.text("设为我的来电铃声"), systemImage: "phone.fill")
                            }
                            if !regularFriends().isEmpty {
                                Button {
                                    pendingFriendAssignRing = item
                                } label: {
                                    Label(AppLanguage.text("设为朋友专属铃声"), systemImage: "person.badge.plus")
                                }
                            }
                        } label: {
                            Text(AppLanguage.text("设为铃声"))
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                                .fixedSize(horizontal: true, vertical: false)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .background(Color.secondary.opacity(0.14), in: Capsule())
                        }
                        .buttonStyle(.borderless)
                    }
                    .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                        Button(AppLanguage.text("删除"), role: .destructive) {
                            Task { await deleteHistoryItem(item) }
                        }
                    }
                }

                if hasMore {
                    Button {
                        Task { await loadHistory(reset: false) }
                    } label: {
                        HStack {
                            Spacer()
                            if loadingMore { ProgressView() } else { Text(AppLanguage.text("加载更多记录")) }
                            Spacer()
                        }
                    }
                    .disabled(loadingMore)
                }
            }
        }
        .refreshable { await loadHistory(reset: true) }
        .navigationTitle(AppLanguage.text("铃声历史记录"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if !items.isEmpty {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(AppLanguage.text("清空"), role: .destructive) {
                        showClearConfirm = true
                    }
                }
            }
        }
        .confirmationDialog(AppLanguage.text("清空全部来电铃声历史记录？"), isPresented: $showClearConfirm, titleVisibility: .visible) {
            Button(AppLanguage.text("清空历史记录"), role: .destructive) {
                Task { await clearHistory() }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        }
        .sheet(item: $pendingFriendAssignRing) { ring in
            RingBackFriendPickerSheet(
                friends: regularFriends(),
                store: store,
                workspace: workspace,
                existingFriendUsernames: []
            ) { chat in
                pendingFriendAssignRing = nil
                Task { await setHistoryRing(ring, username: chat.id) }
            }
        }
        .alert(AppLanguage.text("提示"), isPresented: Binding(get: {
            (notice ?? audition.errorText) != nil
        }, set: { if !$0 { notice = nil; audition.errorText = nil } })) {
            Button(AppLanguage.text("好"), role: .cancel) { notice = nil; audition.errorText = nil }
        } message: {
            Text(notice ?? audition.errorText ?? "")
        }
        .task { await loadHistory(reset: true) }
        .onDisappear { audition.stop() }
    }

    private func loadHistory(reset: Bool) async {
        guard let workspace, workspace.phase == .connected else { return }
        if reset {
            loading = true
            nextSeq = 0
        } else {
            loadingMore = true
        }
        defer {
            loading = false
            loadingMore = false
        }
        switch await workspace.callMobileFeature("ringback_action", params: [
            "op": "history",
            "cli_min_seq": reset ? 0 : nextSeq,
        ]) {
        case .success(let reply):
            let newItems = reply.ringBack?.items ?? []
            if reset {
                items = newItems
            } else {
                items.append(contentsOf: newItems)
            }
            hasMore = (reply.ringBack?.hasMore ?? false) && !newItems.isEmpty
            if let ns = reply.ringBack?.nextSeq, ns > 0 { nextSeq = ns }
        case .failure(let err):
            notice = AppLanguage.text("读取历史记录失败：") + err.message
        }
    }

    private func setHistoryRing(_ item: RingBackItemPayload, username: String?) async {
        guard let workspace, workspace.phase == .connected else { return }
        var params: [String: Any] = [
            "op": "set",
            "ring_id": item.ringId,
            "ring_type": item.ringType,
            "start_ts": item.startTs ?? 0,
            "end_ts": item.endTs ?? 0,
        ]
        if let nonce = item.finderNonceId, !nonce.isEmpty {
            params["finder_nonce_id"] = nonce
        }
        if let username, !username.isEmpty {
            params["username"] = username
        }
        switch await workspace.callMobileFeature("ringback_action", params: params) {
        case .success:
            notice = AppLanguage.text("已设置来电铃声")
            onApplied()
        case .failure(let err):
            notice = AppLanguage.text("设置失败：") + err.message
        }
    }

    private func deleteHistoryItem(_ item: RingBackItemPayload) async {
        guard let workspace, workspace.phase == .connected else { return }
        var params: [String: Any] = [
            "op": "delete_history",
            "ring_id": item.ringId,
            "ring_type": item.ringType,
        ]
        if let nonce = item.finderNonceId, !nonce.isEmpty {
            params["finder_nonce_id"] = nonce
        }
        switch await workspace.callMobileFeature("ringback_action", params: params) {
        case .success:
            items.removeAll { $0.id == item.id }
        case .failure(let err):
            notice = AppLanguage.text("删除失败：") + err.message
        }
    }

    private func clearHistory() async {
        guard let workspace, workspace.phase == .connected else { return }
        switch await workspace.callMobileFeature("ringback_action", params: ["op": "clear_history"]) {
        case .success:
            items = []
            hasMore = false
        case .failure(let err):
            notice = AppLanguage.text("清空失败：") + err.message
        }
    }
}

@MainActor
private struct RingBackFriendPickerSheet: View {
    let friends: [Chat]
    let store: DemoStore?
    let workspace: NativeWorkspace?
    let existingFriendUsernames: Set<String>
    var onSelect: (Chat) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var query = ""

    private var filtered: [Chat] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return friends }
        return friends.filter { chat in
            let title = store?.currentTitle(chat) ?? chat.title
            let p = store?.snapshot.directory?.contacts[chat.id]
            return title.localizedStandardContains(q)
                || chat.id.localizedStandardContains(q)
                || (p?.nickname?.localizedStandardContains(q) == true)
                || (p?.alias?.localizedStandardContains(q) == true)
        }
    }

    var body: some View {
        NavigationStack {
            List(filtered) { chat in
                let hasExclusive = existingFriendUsernames.contains { $0.caseInsensitiveCompare(chat.id) == .orderedSame }
                Button {
                    onSelect(chat)
                } label: {
                    HStack(spacing: 12) {
                        if let store {
                            Avatar(chat: chat, size: 38, store: store, workspace: workspace)
                        }
                        VStack(alignment: .leading, spacing: 2) {
                            Text(store?.currentTitle(chat) ?? chat.title)
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                            if let alias = store?.snapshot.directory?.contacts[chat.id]?.alias, !alias.isEmpty {
                                Text(alias)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                        }
                        Spacer()
                        if hasExclusive {
                            Text(AppLanguage.text("已设专属"))
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        Image(systemName: "chevron.right")
                            .font(.caption2)
                            .foregroundStyle(.tertiary)
                    }
                }
            }
            .searchable(text: $query, prompt: AppLanguage.text("搜索朋友备注、昵称或微信号"))
            .navigationTitle(AppLanguage.text("选择朋友"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
            }
        }
    }
}

// MARK: - 听一听歌手百科

@MainActor
struct TingSingerWikiSheet: View {
    let singerName: String
    let workspace: NativeWorkspace?
    var onPlayTrack: ((TingTrackPayload) -> Void)?

    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var player = TingAudioPlayerController.shared
    @State private var tracks: [TingTrackPayload] = []
    @State private var albums: [TingCardPayload] = []
    @State private var sections: [TingSectionPayload] = []
    @State private var loading = true
    @State private var loadingMore = false
    @State private var hasMore = false
    @State private var sessionBufferBase64: String?
    @State private var errorMessage: String?

    init(singerName: String, workspace: NativeWorkspace?, onPlayTrack: ((TingTrackPayload) -> Void)? = nil) {
        self.singerName = singerName
        self.workspace = workspace
        self.onPlayTrack = onPlayTrack
    }

    private var heroCoverUrl: String? {
        tracks.first(where: { ($0.coverUrl ?? "").isEmpty == false })?.coverUrl
            ?? albums.first(where: { ($0.coverUrl ?? "").isEmpty == false })?.coverUrl
    }

    private var styleTags: [String] {
        var tags: [String] = []
        if !tracks.isEmpty {
            tags.append(AppLanguage.text("收录 \(tracks.count) 首曲目"))
        }
        if !albums.isEmpty {
            tags.append(AppLanguage.text("\(albums.count) 张专辑/歌单"))
        }
        for sec in sections {
            let t = sec.title.trimmingCharacters(in: .whitespacesAndNewlines)
            if !t.isEmpty && !tags.contains(t) && tags.count < 5 {
                tags.append(t)
            }
        }
        if tags.isEmpty {
            tags.append(AppLanguage.text("华语流行"))
        }
        return tags
    }

    private var styleSummaryText: String {
        if !tracks.isEmpty || !albums.isEmpty {
            let sampleTitles = tracks.prefix(3).map(\.title).filter { !$0.isEmpty }.joined(separator: "、")
            if !sampleTitles.isEmpty {
                return AppLanguage.text("基于听一听曲库聚合「\(singerName)」的热门单曲与精选歌单，代表作包括《\(sampleTitles)》等。")
            }
            return AppLanguage.text("基于听一听曲库聚合「\(singerName)」的公开曲目、精选歌单与音频专辑。")
        }
        if let errorMessage {
            return errorMessage
        }
        return AppLanguage.text("正在检索「\(singerName)」的曲目与专辑资料…")
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    singerHeaderCard
                        .listRowInsets(EdgeInsets(top: 12, leading: 16, bottom: 12, trailing: 16))
                }

                if loading && tracks.isEmpty && albums.isEmpty {
                    Section {
                        HStack {
                            Spacer()
                            ProgressView(AppLanguage.text("正在检索歌手作品…"))
                            Spacer()
                        }
                        .padding(.vertical, 20)
                    }
                } else {
                    if !albums.isEmpty {
                        Section(AppLanguage.text("专辑与相关歌单")) {
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 12) {
                                    ForEach(albums) { album in
                                        NavigationLink {
                                            TingCategoryDetailView(card: album, workspace: workspace, player: player)
                                        } label: {
                                            VStack(alignment: .leading, spacing: 6) {
                                                TingCardCoverView(card: album, size: 108, cornerRadius: 10)
                                                Text(album.title)
                                                    .font(.caption.weight(.medium))
                                                    .foregroundStyle(.primary)
                                                    .lineLimit(1)
                                                    .frame(width: 108, alignment: .leading)
                                                if !album.subTitle.isEmpty {
                                                    Text(album.subTitle)
                                                        .font(.caption2)
                                                        .foregroundStyle(.secondary)
                                                        .lineLimit(1)
                                                        .frame(width: 108, alignment: .leading)
                                                }
                                            }
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                                .padding(.vertical, 4)
                            }
                            .listRowInsets(EdgeInsets(top: 8, leading: 16, bottom: 8, trailing: 16))
                        }
                    }

                    if !tracks.isEmpty {
                        Section("\(AppLanguage.text("全部曲目")) (\(tracks.count))") {
                            ForEach(tracks) { track in
                                singerTrackRow(track)
                            }
                            if hasMore, sessionBufferBase64 != nil {
                                Button {
                                    Task { await fetchSingerWorks(more: true) }
                                } label: {
                                    HStack {
                                        Spacer()
                                        if loadingMore {
                                            ProgressView()
                                        } else {
                                            Text(AppLanguage.text("加载更多曲目"))
                                                .font(.subheadline.weight(.medium))
                                        }
                                        Spacer()
                                    }
                                }
                                .disabled(loadingMore)
                            }
                        }
                    } else if !loading {
                        Section {
                            ContentUnavailableView(
                                AppLanguage.text("暂未找到「\(singerName)」的曲目"),
                                systemImage: "music.mic",
                                description: Text(errorMessage ?? AppLanguage.text("请确认已连接微信账号或稍后重试。"))
                            )
                            .padding(.vertical, 16)
                        }
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle(AppLanguage.text("歌手百科"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
                if workspace?.phase == .connected {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button {
                            Task { await fetchSingerWorks(more: false) }
                        } label: {
                            Image(systemName: "arrow.clockwise")
                        }
                        .disabled(loading)
                    }
                }
            }
            .task {
                await fetchSingerWorks(more: false)
            }
        }
    }

    private var singerHeaderCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 14) {
                if let heroCoverUrl {
                    TingArtworkView(urlString: heroCoverUrl, size: 78, cornerRadius: 39)
                } else {
                    ZStack {
                        Circle()
                            .fill(tingWeChatGreen.opacity(0.14))
                        Image(systemName: "music.mic")
                            .font(.title)
                            .foregroundStyle(tingWeChatGreen)
                    }
                    .frame(width: 78, height: 78)
                }

                VStack(alignment: .leading, spacing: 6) {
                    Text(singerName)
                        .font(.title2.bold())
                        .lineLimit(2)

                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            ForEach(styleTags, id: \.self) { tag in
                                Text(tag)
                                    .font(.caption2.weight(.medium))
                                    .foregroundStyle(tingWeChatGreen)
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 3)
                                    .background(tingWeChatGreen.opacity(0.12), in: Capsule())
                            }
                        }
                    }
                }
            }

            Text(styleSummaryText)
                .font(.caption)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)

            if !tracks.isEmpty {
                HStack(spacing: 10) {
                    Button {
                        if let first = tracks.first {
                            player.playMode = .sequence
                            triggerPlay(first, queue: tracks)
                        }
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "play.fill")
                            Text(AppLanguage.text("播放全部"))
                        }
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.white)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(tingWeChatGreen, in: Capsule())
                    }
                    .buttonStyle(.plain)

                    Button {
                        if let onPlayTrack, let randomTrack = tracks.randomElement() {
                            player.playMode = .shuffle
                            onPlayTrack(randomTrack)
                        } else {
                            player.playShuffled(tracks, workspace: workspace)
                        }
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "shuffle")
                            Text(AppLanguage.text("随机播放"))
                        }
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.primary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(Color(.tertiarySystemFill), in: Capsule())
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private func singerTrackRow(_ track: TingTrackPayload) -> some View {
        let isCurrent = player.currentTrack?.listenId == track.listenId && !track.listenId.isEmpty
        return HStack(spacing: 12) {
            Button {
                triggerPlay(track, queue: tracks)
            } label: {
                HStack(spacing: 12) {
                    TingArtworkView(urlString: track.coverUrl, size: 46, cornerRadius: 8)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(track.title)
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(isCurrent ? tingWeChatGreen : .primary)
                            .lineLimit(1)
                        HStack(spacing: 6) {
                            if !track.author.isEmpty {
                                Text(track.author)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                            if track.durationMs > 0 {
                                Text(formatTingTime(Double(track.durationMs) / 1000.0))
                                    .font(.caption2)
                                    .foregroundStyle(.tertiary)
                            }
                        }
                    }
                    Spacer()
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            Button {
                Task { await player.toggleLike(track: track, workspace: workspace) }
            } label: {
                Image(systemName: player.isLiked(track) ? "heart.fill" : "heart")
                    .foregroundStyle(player.isLiked(track) ? .pink : .secondary)
            }
            .buttonStyle(.borderless)
        }
        .padding(.vertical, 2)
    }

    private func triggerPlay(_ track: TingTrackPayload, queue: [TingTrackPayload]) {
        if let onPlayTrack {
            onPlayTrack(track)
        } else {
            player.play(track: track, in: queue, workspace: workspace)
        }
    }

    private func fetchSingerWorks(more: Bool) async {
        let query = singerName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else {
            loading = false
            return
        }
        guard let workspace, workspace.phase == .connected else {
            loading = false
            errorMessage = AppLanguage.text("连接微信账号后可加载歌手完整曲库与专辑。")
            return
        }
        if more {
            loadingMore = true
        } else {
            loading = true
            errorMessage = nil
        }
        defer {
            if more { loadingMore = false } else { loading = false }
        }

        var params: [String: Any] = ["op": "search", "query": query, "search_type": 0]
        if more, let buf = sessionBufferBase64 {
            params["session_buffer_base64"] = buf
        }

        switch await workspace.callMobileFeature("ting_action", params: params) {
        case .success(let reply):
            let newSections = reply.ting?.sections ?? []
            let directTracks = reply.ting?.tracks ?? []
            let sectionTracks = newSections.flatMap(\.tracks)
            let incomingTracks = directTracks + sectionTracks
            let incomingCards = newSections.flatMap(\.cards)

            if more {
                sections.append(contentsOf: newSections)
                var seenTrackIDs = Set(tracks.map(\.id))
                for t in incomingTracks where seenTrackIDs.insert(t.id).inserted {
                    tracks.append(t)
                }
                var seenCardIDs = Set(albums.map(\.id))
                for c in incomingCards where seenCardIDs.insert(c.id).inserted {
                    albums.append(c)
                }
            } else {
                sections = newSections
                var seenTrackIDs = Set<String>()
                tracks = incomingTracks.filter { seenTrackIDs.insert($0.id).inserted }
                var seenCardIDs = Set<String>()
                albums = incomingCards.filter { seenCardIDs.insert($0.id).inserted }
            }

            hasMore = reply.ting?.hasMore ?? false
            sessionBufferBase64 = reply.ting?.sessionBufferBase64
        case .failure(let err):
            errorMessage = err.message
        }
    }
}

extension TingFullPlayerSheet {
    fileprivate func publishMusicTextStatus(track: TingTrackPayload, workspace: NativeWorkspace?) async {
        guard let workspace, workspace.phase == .connected else {
            player.statusNotice = AppLanguage.text("请先连接微信账号")
            return
        }
        let desc = track.author.isEmpty ? track.title : "\(track.title) - \(track.author)"
        switch await workspace.callMobileFeature("text_status_publish", params: [
            "icon_id": "1050",
            "icon_label": "听歌",
            "description": String(desc.prefix(120)),
        ]) {
        case .success:
            player.statusNotice = AppLanguage.text("已设为「听歌」微信状态")
        case .failure(let err):
            player.statusNotice = err.message
        }
    }
}

@MainActor
struct GlobalTingMiniPlayerOverlay: View {
    var workspace: NativeWorkspace?
    var store: DemoStore? = nil

    @ObservedObject private var player = TingAudioPlayerController.shared
    @State private var collapsed = false
    @State private var offset = CGSize(width: 0, height: -58)
    @State private var dragDelta = CGSize.zero

    var body: some View {
        if let track = player.currentTrack, !player.isMiniOverlayHidden, !player.showFullPlayer, !player.hasVisibleFixedMiniBar {
            VStack {
                Spacer()
                if collapsed {
                    HStack {
                        Spacer()
                        Button {
                            withAnimation(.spring(response: 0.28)) { collapsed = false }
                        } label: {
                            HStack(spacing: 6) {
                                TingArtworkView(urlString: track.coverUrl, size: 28, cornerRadius: 14)
                                Image(systemName: player.isPlaying ? "waveform" : "play.fill")
                                    .font(.caption.weight(.bold))
                                    .foregroundStyle(tingWeChatGreen)
                            }
                            .padding(7)
                            .background(.ultraThickMaterial, in: Capsule())
                            .shadow(color: .black.opacity(0.18), radius: 8, y: 3)
                        }
                        .buttonStyle(.plain)
                        .padding(.trailing, 14)
                    }
                    .offset(y: offset.height + dragDelta.height)
                    .gesture(
                        DragGesture()
                            .onChanged { dragDelta = $0.translation }
                            .onEnded {
                                offset.height = min(max(offset.height + $0.translation.height, -460), -10)
                                dragDelta = .zero
                            }
                    )
                } else {
                    HStack(spacing: 10) {
                        Button {
                            player.showFullPlayer = true
                        } label: {
                            HStack(spacing: 9) {
                                TingArtworkView(urlString: track.coverUrl, size: 36, cornerRadius: 8)
                                VStack(alignment: .leading, spacing: 1) {
                                    Text(track.title)
                                        .font(.caption.weight(.semibold))
                                        .foregroundStyle(.primary)
                                        .lineLimit(1)
                                    Text(track.author.isEmpty ? AppLanguage.text("微信听一听") : track.author)
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                }
                            }
                        }
                        .buttonStyle(.plain)

                        Spacer(minLength: 4)

                        Button {
                            player.togglePlayPause(workspace: workspace)
                        } label: {
                            Image(systemName: player.isPlaying ? "pause.circle.fill" : "play.circle.fill")
                                .font(.title3)
                                .foregroundStyle(tingWeChatGreen)
                        }
                        .buttonStyle(.plain)

                        Button {
                            player.playNext(workspace: workspace)
                        } label: {
                            Image(systemName: "forward.end.fill")
                                .font(.caption)
                                .foregroundStyle(.primary)
                        }
                        .buttonStyle(.plain)

                        Button {
                            withAnimation(.spring(response: 0.28)) { collapsed = true }
                        } label: {
                            Image(systemName: "chevron.right.2")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        .buttonStyle(.plain)

                        Button {
                            player.isMiniOverlayHidden = true
                        } label: {
                            Image(systemName: "xmark")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(.ultraThickMaterial, in: Capsule())
                    .shadow(color: .black.opacity(0.16), radius: 10, y: 4)
                    .padding(.horizontal, 16)
                    .offset(y: offset.height + dragDelta.height)
                    .gesture(
                        DragGesture()
                            .onChanged { dragDelta = $0.translation }
                            .onEnded {
                                offset.height = min(max(offset.height + $0.translation.height, -460), -10)
                                dragDelta = .zero
                            }
                    )
                }
            }
            .sheet(isPresented: $player.showFullPlayer) {
                TingFullPlayerSheet(player: player, workspace: workspace, store: store)
            }
        }
    }
}

@MainActor
private struct TingSettingsAndSyncSheet: View {
    @ObservedObject var player: TingAudioPlayerController
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss
    @State private var config = TingUserConfigPayload()
    @State private var syncing = false
    @State private var loadingConfig = false

    var body: some View {
        NavigationStack {
            Form {
                Section(AppLanguage.text("听一听偏好设置")) {
                    Toggle(AppLanguage.text("个性化推荐"), isOn: $config.isPersonalizedRecommend)
                        .tint(tingWeChatGreen)
                    Toggle(AppLanguage.text("自动连播下一首推荐"), isOn: Binding(
                        get: { player.autoPlayRecommend },
                        set: { player.autoPlayRecommend = $0 }
                    ))
                    .tint(tingWeChatGreen)
                    Toggle(AppLanguage.text("播放相关视频自动续播"), isOn: $config.isAutoPlayRelateVideo)
                        .tint(tingWeChatGreen)
                    Toggle(AppLanguage.text("移动网络使用高音质"), isOn: $config.useSqUrlInMobileNetwork)
                        .tint(tingWeChatGreen)
                    Toggle(AppLanguage.text("下拉任务栏展示听一听"), isOn: $config.isShowInDropdown)
                        .tint(tingWeChatGreen)
                    Toggle(AppLanguage.text("共享歌单对朋友可见"), isOn: $config.isSharedListenRadioVisibleToFriend)
                        .tint(tingWeChatGreen)
                }

                Section {
                    Button {
                        Task { await player.saveUserConfig(config, workspace: workspace) }
                    } label: {
                        HStack {
                            Spacer()
                            Text(AppLanguage.text("保存设置到微信"))
                                .fontWeight(.semibold)
                            Spacer()
                        }
                    }
                    .foregroundStyle(tingWeChatGreen)
                    .disabled(workspace?.phase != .connected)
                }

                Section(AppLanguage.text("跨端同步")) {
                    Button {
                        Task {
                            syncing = true
                            await player.syncFromServer(workspace: workspace)
                            syncing = false
                        }
                    } label: {
                        HStack {
                            Label(AppLanguage.text("立即从微信同步最近听歌与推荐"), systemImage: "arrow.triangle.2.circlepath")
                            Spacer()
                            if syncing { ProgressView().controlSize(.small) }
                        }
                    }
                    .disabled(syncing || workspace?.phase != .connected)

                    ForEach(player.syncItems) { item in
                        Button {
                            if let lid = item.listenId, !lid.isEmpty {
                                let t = TingTrackPayload(
                                    listenId: lid,
                                    title: item.title,
                                    author: item.subTitle,
                                    coverUrl: nil,
                                    audioUrl: nil,
                                    durationMs: 0,
                                    categoryId: item.categoryId
                                )
                                player.play(track: t, in: [t], workspace: workspace)
                                dismiss()
                            }
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(item.title).font(.subheadline).foregroundStyle(.primary)
                                if !item.desc.isEmpty || !item.subTitle.isEmpty {
                                    Text(item.desc.isEmpty ? item.subTitle : item.desc)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .navigationTitle(AppLanguage.text("听一听设置与同步"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(AppLanguage.text("完成")) { dismiss() }
                }
            }
            .task {
                if let existing = player.userConfig {
                    config = existing
                } else {
                    loadingConfig = true
                    await player.loadUserConfig(workspace: workspace)
                    if let loaded = player.userConfig {
                        config = loaded
                    }
                    loadingConfig = false
                }
            }
        }
    }
}

@MainActor
private struct TingShareToChatSheet: View {
    let track: TingTrackPayload
    let resolvedAudioURL: String?
    let workspace: NativeWorkspace?
    let store: DemoStore
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var sending = false
    @State private var statusMessage: String?

    var body: some View {
        NavigationStack {
            Group {
                if let workspace, workspace.phase == .connected {
                    let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
                    let chats = store.directoryMatches(trimmed).filter { store.canMessageIdentity($0.id) }
                    List {
                        if let statusMessage {
                            Text(statusMessage).font(.footnote).foregroundStyle(.secondary)
                        }
                        ForEach(chats) { target in
                            Button {
                                Task { await send(to: target, workspace: workspace) }
                            } label: {
                                HStack(spacing: 10) {
                                    Avatar(chat: target, size: 36, store: store, workspace: workspace)
                                    Text(store.currentTitle(target)).foregroundStyle(.primary)
                                }
                            }
                            .disabled(sending)
                        }
                    }
                    .searchable(text: $query, prompt: AppLanguage.text("搜索朋友或群聊"))
                } else {
                    ContentUnavailableView(
                        AppLanguage.text("未连接微信账号"),
                        systemImage: "music.note"
                    )
                }
            }
            .navigationTitle(AppLanguage.text("转发歌曲给好友"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
            }
        }
    }

    private func send(to target: Chat, workspace: NativeWorkspace) async {
        guard !sending else { return }
        sending = true
        defer { sending = false }
        let safeWeb = [track.webUrl, track.audioUrl, resolvedAudioURL]
            .compactMap { $0 }
            .first(where: { $0.hasPrefix("http://") || $0.hasPrefix("https://") }) ?? "https://ting.weixin.qq.com"
        let card = LinkCard(
            kind: .music,
            title: track.title,
            summary: track.author,
            url: safeWeb,
            source: "微信听一听",
            durationSeconds: track.durationMs > 0 ? track.durationMs / 1000 : nil,
            thumbnailURL: track.coverUrl,
            music: MusicCardPayload(
                subtype: 3,
                singer: track.author.isEmpty ? nil : track.author,
                coverURL: track.coverUrl,
                dataURL: resolvedAudioURL ?? track.audioUrl,
                appID: "wx5aa333606550dfd5",
                appName: "微信听一听",
                durationMS: track.durationMs > 0 ? track.durationMs : nil
            )
        )
        let ok = await store.sendLink(card, to: target.id, confirmedRecipient: target.id, using: workspace)
        if ok {
            dismiss()
        } else {
            statusMessage = AppLanguage.text("发送失败，请稍后重试")
        }
    }
}

@MainActor
private struct TingShareToMomentsSheet: View {
    let track: TingTrackPayload
    let resolvedAudioURL: String?
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss
    @State private var draft = MomentDraft(visibility: .friends)
    @State private var pending: [MomentsPending]?
    private let ledger = MomentsSubmissionLedger.device

    var body: some View {
        Group {
            if let workspace, workspace.phase == .connected {
                MomentComposer(
                    workspace: workspace,
                    draft: $draft,
                    ledger: ledger,
                    ledgerAvailable: pending != nil,
                    hasPendingPublish: pending?.isEmpty != true,
                    onPublished: { feed, post in
                        let target = workspace.momentsFeed
                        if target.account == workspace.account {
                            if let feed, feed.account == workspace.account, feed.valid {
                                target.snapshot = target.retainingHistory(feed)
                            }
                            if let post, post.valid, post.publisher == workspace.account {
                                let one = MomentsSnapshot(
                                    account: workspace.account,
                                    posts: [post],
                                    canLoadMore: target.snapshot?.canLoadMore ?? false,
                                    limited: target.snapshot?.limited ?? false
                                )
                                target.snapshot = target.retainingHistory(one)
                            }
                        }
                        return false
                    },
                    onPendingChanged: { refreshLedger() },
                    onReconcilePending: {
                        if let record = pending?.first {
                            _ = await workspace.reconcilePendingMoment(record, ledger: ledger)
                        }
                        refreshLedger()
                    },
                    onNotice: { _ in }
                )
                .onAppear {
                    if draft.shareCard == nil {
                        let safeWeb = [track.webUrl, resolvedAudioURL, track.audioUrl]
                            .compactMap { $0 }
                            .first(where: { $0.hasPrefix("http://") || $0.hasPrefix("https://") }) ?? "https://ting.weixin.qq.com"
                        draft.shareCard = .music(
                            title: track.title,
                            singer: track.author,
                            webURL: safeWeb,
                            dataURL: resolvedAudioURL ?? track.audioUrl ?? "",
                            lowBandURL: "",
                            coverURL: track.coverUrl ?? "",
                            appID: "wx5aa333606550dfd5"
                        )
                    }
                    refreshLedger()
                }
            } else {
                NavigationStack {
                    ContentUnavailableView(
                        AppLanguage.text("未连接微信账号"),
                        systemImage: "music.note"
                    )
                    .navigationTitle(AppLanguage.text("分享到朋友圈"))
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button(AppLanguage.text("关闭")) { dismiss() }
                        }
                    }
                }
            }
        }
    }

    private func refreshLedger() {
        guard let account = workspace?.account, !account.isEmpty else {
            pending = nil
            return
        }
        pending = try? ledger.read().filter { $0.account == account && $0.kind == "publish" }
    }
}
