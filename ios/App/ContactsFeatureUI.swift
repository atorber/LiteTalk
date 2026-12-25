import ChatCore
import Contacts
import CoreLocation
import CryptoKit
import SwiftUI
import UIKit
import PhotosUI
import AVKit
import AVFoundation
import ImageIO
import QuickLook
import UniformTypeIdentifiers
import UserNotifications

private enum DirectoryCategory: String, CaseIterable, Identifiable {
    case group, direct, wecom, service, official
    var id: Self { self }

    var title: String {
        switch self {
        case .group: AppLanguage.text("群聊")
        case .direct: AppLanguage.text("联系人")
        case .wecom: AppLanguage.text("企业微信")
        case .service: AppLanguage.text("服务号")
        case .official: AppLanguage.text("公众号")
        }
    }
}

@MainActor
struct LegacyContactsDirectory: View {
    let store: DemoStore
    var workspace: NativeWorkspace? = nil
    @State private var query = ""
    @State private var category: DirectoryCategory = .direct
    @State private var showRadarSheet = false
    @State private var showMobileContactsSheet = false
    private let categories: [DirectoryCategory] = [.group, .direct, .wecom, .service, .official]

    private func title(for category: DirectoryCategory) -> String { category.title }

    private func rowsForSelectedCategory() -> [Chat] {
        switch category {
        case .group:
            return store.categorizedDirectory(query)[.group] ?? []
        case .direct:
            return (store.categorizedDirectory(query)[.direct] ?? []).filter { row in
                !row.isKefuContact && !row.id.hasSuffix("@openim") && store.snapshot.directory?.contacts[row.id]?.isWeComContact != true
            }
        case .wecom:
            return store.wecomDirectory(query)
        case .service:
            return store.categorizedDirectory(query)[.service] ?? []
        case .official:
            return store.categorizedDirectory(query)[.official] ?? []
        }
    }

    private func prioritizeCategory() {
        if category == .service || category == .official {
            workspace?.prioritizeDirectoryBusinessTypes(in: store)
        } else if category == .wecom {
            Task { await workspace?.syncOpenIMContacts() }
        }
    }

    private var visible: Bool { workspace.map { $0.phase == .connected && $0.inbox === store } ?? true }

    var body: some View {
        Group {
            if !visible {
                ContentUnavailableView(AppLanguage.text("账户已断开"), systemImage: "lock", description: Text(AppLanguage.text("重新连接后可查看通讯录。")))
            } else {
                let rows = rowsForSelectedCategory()
                List {
                    Section {
                        Picker("通讯录分类", selection: $category) {
                            ForEach(categories) { item in
                                Text(title(for: item)).tag(item)
                            }
                        }
                        .pickerStyle(.segmented)
                    } footer: {
                        if category == .official {
                            Text("这里显示已识别的公众号和订阅类账号。")
                        } else if category == .wecom {
                            Text(AppLanguage.text("这里显示已添加的企业微信联系人（@openim）。"))
                        }
                    }
                    if let workspace {
                        Section {
                            NavigationLink {
                                IncomingFriendsPanel(workspace: workspace, store: store)
                            } label: {
                                HStack {
                                    Label(AppLanguage.text("新的朋友"), systemImage: "person.crop.circle.badge.plus")
                                    Spacer()
                                    let unreadCount = store.unreadFriendRequestCount
                                    if unreadCount > 0 {
                                        Text("\(unreadCount)")
                                            .font(.caption.weight(.semibold))
                                            .foregroundStyle(.white)
                                            .padding(.horizontal, 7)
                                            .padding(.vertical, 2)
                                            .background(Color.red, in: Capsule())
                                    }
                                }
                            }
                            NavigationLink {
                                FriendRequestPanel(workspace: workspace, store: store)
                            } label: {
                                Label(AppLanguage.text("添加好友"), systemImage: "person.badge.plus")
                            }
                            Button {
                                showRadarSheet = true
                            } label: {
                                Label(AppLanguage.text("雷达加朋友"), systemImage: "dot.radiowaves.left.and.right")
                            }
                            Button {
                                showMobileContactsSheet = true
                            } label: {
                                Label(AppLanguage.text("手机联系人"), systemImage: "phone.badge.plus")
                            }
                            NavigationLink {
                                GroupCreationPanel(store: store, workspace: workspace) { room in
                                    Conversation(chat: room, store: store, native: workspace)
                                }
                            } label: {
                                Label(AppLanguage.text("新建群聊"), systemImage: "person.2.badge.plus")
                            }
                            NavigationLink {
                                ContactLabelsPanel(store: store, workspace: workspace)
                            } label: {
                                HStack {
                                    Label(AppLanguage.text("标签"), systemImage: "tag")
                                    Spacer()
                                    let labelCount = store.contactLabels().count
                                    if labelCount > 0 {
                                        Text("\(labelCount)")
                                            .font(.footnote)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                            NavigationLink {
                                FriendPermissionDirectoryPanel(store: store, workspace: workspace)
                            } label: {
                                HStack {
                                    Label(AppLanguage.text("朋友权限"), systemImage: "person.2.badge.gearshape")
                                    Spacer()
                                    let restricted = (store.snapshot.directory?.contacts.values.filter { p in
                                        p.blocked != true && (p.friendPrivacy?.chatsOnly == true || p.friendPrivacy?.hideMyPosts == true || p.friendPrivacy?.hideTheirPosts == true)
                                    }.count) ?? 0
                                    if restricted > 0 {
                                        Text("\(restricted)")
                                            .font(.footnote)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                            NavigationLink {
                                ContactBlacklistPanel(store: store, workspace: workspace)
                            } label: {
                                HStack {
                                    Label(AppLanguage.text("黑名单"), systemImage: "nosign")
                                    Spacer()
                                    let blockedCount = (store.snapshot.directory?.contacts.values.filter { $0.blocked == true }.count) ?? 0
                                    if blockedCount > 0 {
                                        Text("\(blockedCount)")
                                            .font(.footnote)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                            Button {
                                Task {
                                    if category == .wecom {
                                        await workspace.syncOpenIMContacts(force: true)
                                    } else {
                                        await workspace.refreshDirectory()
                                    }
                                }
                            } label: {
                                if (category == .wecom && workspace.updatingOpenIMContacts) ||
                                   (category != .wecom && store.directoryStatus == .loading) {
                                    ProgressView(category == .wecom
                                        ? AppLanguage.text("正在同步企业微信联系人")
                                        : store.directoryStatus.title)
                                } else {
                                    Label(category == .wecom
                                        ? AppLanguage.text("同步企业微信联系人")
                                        : store.directoryStatus.title,
                                          systemImage: "arrow.clockwise")
                                }
                            }
                            .disabled((category == .wecom && workspace.updatingOpenIMContacts) ||
                                      (category != .wecom && store.directoryStatus == .loading))
                        } footer: {
                            if category == .wecom {
                                if workspace.updatingOpenIMContacts {
                                    Text(AppLanguage.text("正在同步企业微信联系人。"))
                                } else if let err = workspace.openIMSyncError {
                                    Text(AppLanguage.text("企业微信同步失败：") + err)
                                        .foregroundStyle(.red)
                                }
                            } else if workspace.updatingContactChanges {
                                Text(AppLanguage.text("正在同步联系人变更。"))
                            } else if workspace.updatingDirectoryNames {
                                Text(AppLanguage.text("正在补齐联系人与群聊名称。"))
                            } else if store.directoryStatus == .partial {
                                Text(AppLanguage.text("已保存当前页，可以继续同步。"))
                            }
                        }
                    }
                    if rows.isEmpty {
                        ContentUnavailableView(query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                            ? AppLanguage.text("此分类暂无记录") : AppLanguage.text("没有匹配结果"),
                            systemImage: query.isEmpty ? "person.2" : "magnifyingglass")
                    } else if category == .direct || category == .wecom {
                        let blocked = rows.filter { store.snapshot.directory?.contacts[$0.id]?.blocked == true }
                        let friends = rows.filter { store.snapshot.directory?.contacts[$0.id]?.blocked != true }
                        section(AppLanguage.text("星标朋友"), friends.filter { store.snapshot.directory?.contacts[$0.id]?.starred == true })
                        section(title(for: category), friends.filter { store.snapshot.directory?.contacts[$0.id]?.starred != true })
                        section(AppLanguage.text("黑名单"), blocked)
                    } else {
                        section(title(for: category), rows)
                    }
                }
                .listStyle(.insetGrouped)
                .searchable(text: $query, prompt: AppLanguage.text("名称、拼音、账号、标签或描述"))
                .onAppear {
                    prioritizeCategory()
                    Task { await workspace?.syncOpenIMContacts() }
                }
                .onChange(of: category) { _, _ in prioritizeCategory() }
            }
        }
        .navigationTitle(AppLanguage.text("通讯录"))
        .sheet(isPresented: $showRadarSheet) {
            if let workspace {
                RadarSearchFriendsSheet(workspace: workspace, store: store)
            }
        }
        .sheet(isPresented: $showMobileContactsSheet) {
            if let workspace {
                MobileContactsMatchSheet(workspace: workspace, store: store)
            }
        }
    }

    @ViewBuilder
    private func section(_ title: String, _ rows: [Chat]) -> some View {
        if !rows.isEmpty {
            Section(title) {
                ForEach(rows) { chat in
                    NavigationLink {
                        DirectoryDetail(chat: chat, store: store, workspace: workspace)
                    } label: {
                        HStack(spacing: 11) {
                            Avatar(chat: chat, size: 36, store: store, workspace: workspace)
                            Text(store.currentTitle(chat)).lineLimit(2)
                            if store.snapshot.directory?.contacts[chat.id]?.blocked == true {
                                Image(systemName: "nosign").font(.caption).foregroundStyle(.secondary).accessibilityLabel("已加入黑名单")
                            } else if store.snapshot.directory?.contacts[chat.id]?.starred == true {
                                Image(systemName: "star.fill").font(.caption).foregroundStyle(.orange).accessibilityLabel("已星标")
                            }
                            if chat.id.hasSuffix("@openim") {
                                WeComBadge(corpName: store.snapshot.directory?.contacts[chat.id]?.corpName)
                            }
                            if category == .group, store.isGroupSavedToContacts(chat.id) == false {
                                Spacer(minLength: 6)
                                Text(AppLanguage.text("未保存到通讯录"))
                                    .font(.caption2.weight(.medium))
                                    .foregroundStyle(.orange)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Color.orange.opacity(0.12), in: Capsule())
                            }
                        }
                    }
                    .onAppear { workspace?.prioritizeContactName(chat, in: store) }
                }
            }
        }
    }
}

@MainActor
struct DirectoryDetail: View {
    let chat: Chat
    let store: DemoStore
    var workspace: NativeWorkspace? = nil
    @State private var privacyEnabled = false
    @State private var memberQuery = ""
    @State private var fetching = false
    @State private var failed = false
    @State private var pendingCall: (selection: VoiceDialSelection, video: Bool)?
    @State private var liveFriendStatus: FriendTextStatusPayload?
    @State private var likedFriendStatus = false
    @State private var statusLikeNotice: String?
    @State private var contactFinderCreator: FinderCreatorProfilePayload?
    @State private var contactFinderFeeds: [FinderFeedPayload] = []
    @State private var showContactFinderSheet = false
    @State private var showReportSheet = false

    private var visible: Bool { workspace.map { $0.phase == .connected && $0.inbox === store } ?? true }

    private var supportsFriendStatus: Bool {
        guard let workspace, !chat.group, !chat.id.hasSuffix("@openim"), !chat.id.hasPrefix("gh_"),
              !chat.id.contains("@"), workspace.phase == .connected else { return false }
        return chat.id.caseInsensitiveCompare(workspace.account) != .orderedSame
    }

    @ViewBuilder
    private func friendStatusRow(_ ts: TextStatusSnapshotPayload) -> some View {
        Section(AppLanguage.text("朋友的状态")) {
            HStack(spacing: 12) {
                Image(systemName: "face.smiling")
                    .foregroundStyle(.white)
                    .frame(width: 32, height: 32)
                    .background(Color.teal, in: Circle())
                VStack(alignment: .leading, spacing: 2) {
                    Text(ts.label).font(.subheadline.weight(.medium))
                    if !ts.description.isEmpty && ts.description != ts.label {
                        Text(ts.description).font(.footnote).foregroundStyle(.secondary).lineLimit(3)
                    }
                }
                Spacer()
                if !ts.statusId.isEmpty, let workspace {
                    Button {
                        Task {
                            let res = await workspace.callMobileFeature("text_status_social", params: [
                                "op": "like", "status_id": ts.statusId, "topic_id": ts.iconId,
                                "username": chat.id, "cancel": likedFriendStatus,
                            ])
                            switch res {
                            case .success: likedFriendStatus.toggle(); statusLikeNotice = nil
                            case .failure(let err): statusLikeNotice = err.message
                            }
                        }
                    } label: {
                        Label(AppLanguage.text(likedFriendStatus ? "已赞" : "点赞"),
                              systemImage: likedFriendStatus ? "heart.fill" : "heart")
                            .font(.footnote)
                    }
                    .buttonStyle(.bordered)
                    .tint(likedFriendStatus ? .pink : .accentColor)
                }
            }
            if let statusLikeNotice {
                Text(statusLikeNotice).font(.footnote).foregroundStyle(.red)
            }
        }
    }

    var body: some View {
        Group {
            if !visible {
                ContentUnavailableView(AppLanguage.text("账户已断开"), systemImage: "lock", description: Text(AppLanguage.text("重新连接后可查看资料。")))
            } else {
                let profile = store.snapshot.directory?.contacts[chat.id]
                let isSelf = workspace.map { !$0.account.isEmpty && chat.id.caseInsensitiveCompare($0.account) == .orderedSame } ?? false
                let contactLabels = store.labels(forContact: chat.id)
                let isOrdinaryPeer = !chat.group && !isSelf && ContactRemarkSnapshot.validPeer(chat.id)
                let mutualGroups = (chat.group || isSelf) ? [] : store.mutualGroups(with: chat.id)
                let headerTitle: String = {
                    if isSelf, let nick = profile?.nickname, !nick.isEmpty { return nick }
                    if isSelf, let ownNick = workspace?.accountDisplayName, !ownNick.isEmpty { return ownNick }
                    return store.currentTitle(chat)
                }()

                List {
                    Section {
                        HStack(alignment: .top, spacing: 14) {
                            Avatar(chat: chat, size: 64, store: store, workspace: workspace)
                            VStack(alignment: .leading, spacing: 4) {
                                HStack(spacing: 6) {
                                    Text(headerTitle).font(.headline)
                                    if !chat.group, let sex = profile?.sex, sex == 1 || sex == 2 {
                                        Image(systemName: "person.fill")
                                            .font(.subheadline)
                                            .foregroundStyle(sex == 1 ? Color.blue : Color.pink)
                                            .accessibilityLabel(sex == 1 ? AppLanguage.text("男") : AppLanguage.text("女"))
                                    }
                                }
                                if chat.id.hasSuffix("@openim") {
                                    Text("@\(profile?.corpName ?? AppLanguage.text("企业微信"))")
                                        .font(.subheadline.weight(.medium))
                                        .foregroundStyle(.orange)
                                }
                                if !chat.group, let nick = profile?.nickname, !nick.isEmpty,
                                   (chat.id.hasSuffix("@openim") || nick != store.currentTitle(chat)) {
                                    Text("昵称: \(nick)")
                                        .font(.footnote)
                                        .foregroundStyle(.secondary)
                                }
                                if let alias = profile?.alias, !alias.isEmpty {
                                    Text("微信号: \(alias)")
                                        .font(.footnote)
                                        .foregroundStyle(.secondary)
                                        .textSelection(.enabled)
                                } else if !chat.id.hasSuffix("@openim") {
                                    Text(chat.id)
                                        .font(.footnote)
                                        .foregroundStyle(.secondary)
                                        .textSelection(.enabled)
                                }
                                if !chat.group, let region = profile?.regionText {
                                    Text("地区: \(region)")
                                        .font(.footnote)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                        .padding(.vertical, 6)
                    }

                    if chat.group, store.isGroupDeparted(chat.id) {
                        Section {
                            Label(AppLanguage.text("你已退出该群聊，仍可查看本机聊天记录"), systemImage: "rectangle.portrait.and.arrow.right")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    } else if !chat.group, store.isContactRemoved(chat.id) {
                        Section {
                            Label(AppLanguage.text("该联系人已删除，仍可查看本机聊天记录"), systemImage: "person.crop.circle.badge.minus")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }

                    if supportsFriendStatus, let ts = liveFriendStatus?.snapshot ?? profile?.textStatus, ts.isActive {
                        friendStatusRow(ts)
                    }

                    if chat.group {
                        Section {
                            NavigationLink {
                                Conversation(chat: chat, store: store, native: workspace)
                            } label: {
                                Label(!store.canMessageIdentity(chat.id) ? AppLanguage.text("查看聊天记录") :
                                      AppLanguage.text("发消息"), systemImage: "bubble.left")
                            }
                            if store.canReadLocalThread(chat.id) {
                                NavigationLink {
                                    ConversationMediaShelf(chat: chat, store: store, workspace: workspace) { thread, key in
                                        Conversation(chat: thread, store: store, native: workspace, initialSearchTarget: key)
                                    }
                                } label: {
                                    Label(AppLanguage.text("聊天文件与媒体"), systemImage: "photo.on.rectangle")
                                }
                            }
                            if let workspace {
                                VoiceDialButton(workspace: workspace, store: store, chat: chat)
                            }
                            if let workspace, ThreadPreferences.validThread(chat.id), store.canMessageIdentity(chat.id) {
                                NavigationLink {
                                    ThreadPreferencesPanel(chat: chat, store: store, workspace: workspace)
                                } label: { Label(AppLanguage.text("聊天设置"), systemImage: "bell.badge") }
                            }
                            if let workspace, GroupCreationDraft.validRoom(chat.id) {
                                NavigationLink {
                                    GroupManagementPanel(chat: chat, store: store, workspace: workspace)
                                } label: { Label(AppLanguage.text("群管理"), systemImage: "person.2.badge.gearshape") }
                            }
                            if let workspace, chat.id.hasSuffix("@chatroom") {
                                Button {
                                    fetching = true
                                    failed = false
                                    Task {
                                        let ok = await workspace.refreshRoster(chat.id)
                                        fetching = false
                                        failed = !ok
                                    }
                                } label: {
                                    if fetching { ProgressView(AppLanguage.text("正在更新")) }
                                    else { Label(AppLanguage.text("更新群成员"), systemImage: "arrow.clockwise") }
                                }
                                .disabled(fetching)
                                if failed { Text(AppLanguage.text("暂时无法更新，已保留原资料")).font(.footnote).foregroundStyle(.secondary) }
                            }
                        }
                    } else {
                        if let workspace, DirectoryCache.validOpenIM(chat.id), !isSelf,
                           store.canOpenDirectoryTools(chat.id) {
                            Section {
                                NavigationLink {
                                    DirectoryToolsPanel(peer: chat.id, store: store, workspace: workspace)
                                } label: {
                                    Label("企业微信联系人设置", systemImage: "person.crop.circle.badge.gearshape")
                                }
                            }
                        }
                        if chat.id.hasSuffix("@openim") {
                            let hasRemark = (profile?.remark?.isEmpty == false)
                            if hasRemark || !contactLabels.isEmpty {
                                Section(AppLanguage.text("朋友资料")) {
                                    if let remark = profile?.remark, !remark.isEmpty {
                                        LabeledContent(AppLanguage.text("备注")) {
                                            Text(remark)
                                        }
                                    }
                                    if !contactLabels.isEmpty {
                                        LabeledContent(AppLanguage.text("标签")) {
                                            Text(contactLabels.map(\.name).joined(separator: "、"))
                                                .foregroundStyle(.secondary)
                                        }
                                    }
                                }
                            }
                            Section(AppLanguage.text("企业信息")) {
                                LabeledContent(AppLanguage.text("来自")) {
                                    HStack(spacing: 5) {
                                        Text(AppLanguage.text("企业微信"))
                                        Image(systemName: "bubble.left.and.text.bubble.right.fill")
                                            .font(.footnote)
                                            .foregroundStyle(.blue)
                                    }
                                }
                                if let corp = profile?.corpName, !corp.isEmpty {
                                    LabeledContent(AppLanguage.text("企业")) {
                                        HStack(spacing: 5) {
                                            Text(corp)
                                            Image(systemName: "checkmark.shield.fill")
                                                .font(.footnote)
                                                .foregroundStyle(.green)
                                        }
                                    }
                                }
                                if let fields = profile?.customInfo {
                                    ForEach(Array(fields.enumerated()), id: \.offset) { _, field in
                                        LabeledContent(field.title) {
                                            HStack(spacing: 5) {
                                                Text(field.value).textSelection(.enabled)
                                                if field.title.contains("实名") || field.title.localizedCaseInsensitiveContains("real name") {
                                                    Image(systemName: "person.text.rectangle.fill")
                                                        .font(.footnote)
                                                        .foregroundStyle(.blue)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if let workspace, isOrdinaryPeer {
                            Section(AppLanguage.text("朋友资料")) {
                                NavigationLink {
                                    ContactRemarkPanel(peer: chat.id, store: store, workspace: workspace)
                                } label: {
                                    LabeledContent(AppLanguage.text("备注")) {
                                        Text(profile?.remark ?? AppLanguage.text("添加备注名"))
                                            .foregroundStyle(profile?.remark == nil ? .secondary : .primary)
                                    }
                                }
                                .disabled(store.pendingDirectoryTool(chat.id) != nil)
                                NavigationLink {
                                    DirectoryToolsPanel(peer: chat.id, store: store, workspace: workspace)
                                } label: {
                                    LabeledContent(AppLanguage.text("标签、星标与黑名单")) {
                                        if store.pendingDirectoryTool(chat.id) != nil {
                                            Label("更改结果待核对", systemImage: "clock").foregroundStyle(.orange)
                                        } else {
                                            Text(contactLabels.isEmpty ? AppLanguage.text("未设置") : contactLabels.map(\.name).joined(separator: "、"))
                                                .foregroundStyle(contactLabels.isEmpty ? .secondary : .primary)
                                                .lineLimit(2)
                                        }
                                    }
                                }
                                if let note = profile?.contactDescription, !note.isEmpty {
                                    LabeledContent(AppLanguage.text("联系人描述")) {
                                        Text(verbatim: note).foregroundStyle(.secondary)
                                            .multilineTextAlignment(.trailing).textSelection(.enabled)
                                    }
                                }
                                NavigationLink {
                                    ContactPrivacyPanel(chat: chat, store: store, workspace: workspace)
                                } label: {
                                    LabeledContent(AppLanguage.text("朋友权限")) {
                                        Text(profile?.friendPrivacySummary ?? "")
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                .disabled(store.pendingDirectoryTool(chat.id) != nil)
                            }
                        } else if !chat.id.hasSuffix("@openim"), !contactLabels.isEmpty {
                            Section(AppLanguage.text("朋友资料")) {
                                LabeledContent(AppLanguage.text("标签")) {
                                    Text(contactLabels.map(\.name).joined(separator: "、"))
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }

                        if let workspace, (isOrdinaryPeer || isSelf), !chat.id.contains("@"), profile?.businessKind == nil {
                            Section {
                                NavigationLink {
                                    UserMomentsPanel(workspace: workspace, username: chat.id, displayTitle: headerTitle)
                                } label: {
                                    Label(AppLanguage.text("朋友圈"), systemImage: "photo.on.rectangle.angled")
                                }
                            }
                        }

                        if workspace != nil, let creator = contactFinderCreator {
                            Section {
                                Button {
                                    showContactFinderSheet = true
                                } label: {
                                    HStack(spacing: 12) {
                                        Label(AppLanguage.text("视频号"), systemImage: "play.rectangle.on.rectangle")
                                            .foregroundStyle(.primary)
                                        Spacer()
                                        if contactFinderFeeds.isEmpty {
                                            HStack(spacing: 6) {
                                                if let avatar = creator.avatarUrl, let url = URL(string: avatar) {
                                                    AsyncImage(url: url) { phase in
                                                        if case .success(let image) = phase {
                                                            image.resizable().scaledToFill()
                                                        } else {
                                                            Color.secondary.opacity(0.15)
                                                        }
                                                    }
                                                    .frame(width: 24, height: 24)
                                                    .clipShape(Circle())
                                                }
                                                if !creator.nickname.isEmpty {
                                                    Text(creator.nickname)
                                                        .font(.subheadline)
                                                        .foregroundStyle(.secondary)
                                                        .lineLimit(1)
                                                }
                                            }
                                        } else {
                                            HStack(spacing: 4) {
                                                ForEach(Array(contactFinderFeeds.prefix(3))) { feed in
                                                    if let coverUrl = feed.coverUrl, let url = URL(string: coverUrl) {
                                                        AsyncImage(url: url) { phase in
                                                            if case .success(let image) = phase {
                                                                image.resizable().scaledToFill()
                                                            } else {
                                                                Color.secondary.opacity(0.15)
                                                            }
                                                        }
                                                        .frame(width: 38, height: 38)
                                                        .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
                                                    }
                                                }
                                            }
                                        }
                                        Image(systemName: "chevron.right")
                                            .font(.caption.weight(.semibold))
                                            .foregroundStyle(.tertiary)
                                    }
                                }
                                .buttonStyle(.plain)
                            }
                        }

                        if (!isSelf && (isOrdinaryPeer || !mutualGroups.isEmpty)) || profile?.signature != nil || profile?.sourceDescription != nil || profile?.contactCreateTimeText != nil {
                            Section(AppLanguage.text("更多信息")) {
                                if !isSelf && (isOrdinaryPeer || !mutualGroups.isEmpty) {
                                    NavigationLink {
                                        MutualGroupsPanel(peerName: headerTitle, groups: mutualGroups, store: store, workspace: workspace)
                                    } label: {
                                        LabeledContent(AppLanguage.text("共同群聊"), value: "\(mutualGroups.count)个")
                                    }
                                }
                                if let signature = profile?.signature, !signature.isEmpty {
                                    LabeledContent(AppLanguage.text("个性签名")) {
                                        Text(signature).textSelection(.enabled)
                                    }
                                }
                                if let source = profile?.sourceDescription {
                                    LabeledContent(AppLanguage.text("来源"), value: source)
                                }
                                if let addedDate = profile?.contactCreateTimeText {
                                    LabeledContent(AppLanguage.text("添加时间"), value: addedDate)
                                }
                            }
                        }

                        if !isSelf {
                        Section {
                            let dialTarget = workspace?.voiceDialSelection(for: chat, in: store)
                            HStack(spacing: 0) {
                                NavigationLink {
                                    Conversation(chat: chat, store: store, native: workspace)
                                } label: {
                                    VStack(spacing: 6) {
                                        Image(systemName: privacyEnabled ? "lock.bubble" : "bubble.left")
                                            .font(.title3)
                                        Text(privacyEnabled ? AppLanguage.text("私密会话") : AppLanguage.text("发消息"))
                                            .font(.footnote.weight(.medium))
                                    }
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 8)
                                }
                                .buttonStyle(.plain)
                                .foregroundStyle(Color.accentColor)

                                if let dialTarget {
                                    Divider().frame(height: 32)
                                    Button {
                                        pendingCall = (dialTarget, false)
                                    } label: {
                                        VStack(spacing: 6) {
                                            Image(systemName: "phone")
                                                .font(.title3)
                                            Text(AppLanguage.text("语音聊天"))
                                                .font(.footnote.weight(.medium))
                                        }
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 8)
                                    }
                                    .buttonStyle(.plain)
                                    .foregroundStyle(Color.accentColor)

                                    Divider().frame(height: 32)
                                    Button {
                                        pendingCall = (dialTarget, true)
                                    } label: {
                                        VStack(spacing: 6) {
                                            Image(systemName: "video")
                                                .font(.title3)
                                            Text(AppLanguage.text("视频聊天"))
                                                .font(.footnote.weight(.medium))
                                        }
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 8)
                                    }
                                    .buttonStyle(.plain)
                                    .foregroundStyle(Color.accentColor)
                                }
                            }
                        }
                        }

                        Section {
                            if let workspace, store.isCachedOrdinaryContact(chat.id) {
                                let thread = PrivateThread(account: workspace.account, peer: chat.id)
                                Picker("会话模式", selection: Binding(get: { privacyEnabled }, set: {
                                    thread.setEnabled($0)
                                    privacyEnabled = $0
                                })) {
                                    Text("普通").tag(false)
                                    Text("隐私").tag(true)
                                }
                                .pickerStyle(.segmented)
                                .onAppear { privacyEnabled = thread.enabled }
                            }
                            if store.canReadLocalThread(chat.id) {
                                NavigationLink {
                                    ConversationMediaShelf(chat: chat, store: store, workspace: workspace) { thread, key in
                                        Conversation(chat: thread, store: store, native: workspace, initialSearchTarget: key)
                                    }
                                } label: {
                                    Label(AppLanguage.text("聊天文件与媒体"), systemImage: "photo.on.rectangle")
                                }
                            }
                            if let workspace, ThreadPreferences.validThread(chat.id), store.canMessageIdentity(chat.id) {
                                NavigationLink {
                                    ThreadPreferencesPanel(chat: chat, store: store, workspace: workspace)
                                } label: { Label(AppLanguage.text("聊天设置"), systemImage: "bell.badge") }
                            }
                            if let workspace {
                                Button {
                                    fetching = true
                                    failed = false
                                    Task {
                                        let ok = await workspace.refreshContact(chat.id)
                                        fetching = false
                                        failed = !ok
                                    }
                                } label: {
                                    if fetching { ProgressView(AppLanguage.text("正在更新")) }
                                    else { Label(isSelf ? AppLanguage.text("更新个人资料") : AppLanguage.text("更新联系人资料"), systemImage: "arrow.clockwise") }
                                }
                                .disabled(fetching)
                                if failed { Text(AppLanguage.text("暂时无法更新，已保留原资料")).font(.footnote).foregroundStyle(.secondary) }
                            }
                            if let workspace, isOrdinaryPeer {
                                NavigationLink {
                                    ContactRemovalPanel(chat: chat, store: store, workspace: workspace)
                                } label: {
                                    Label(AppLanguage.text("删除联系人"), systemImage: "person.crop.circle.badge.minus")
                                        .foregroundStyle(.red)
                                }
                                .disabled(store.pendingDirectoryTool(chat.id) != nil)
                            }
                            if !isSelf {
                                Button {
                                    showReportSheet = true
                                } label: {
                                    Label(AppLanguage.text("投诉"), systemImage: "exclamationmark.bubble")
                                        .foregroundStyle(.red)
                                }
                            }
                        }
                    }
                    if chat.group {
                        if let roster = store.roster(for: chat.id) {
                            let rows = store.matchingGroupMembers(roster.members, query: memberQuery)
                            Section(roster.complete ? AppLanguage.text("chat.roster.count", defaultValue: "群成员 · \(roster.members.count) 人") : AppLanguage.text("群成员缓存（名单不完整）")) {
                                TextField(AppLanguage.text("搜索群成员"), text: $memberQuery)
                                    .accessibilityLabel(AppLanguage.text("搜索群成员"))
                                if rows.isEmpty { Text(AppLanguage.text("未找到成员")).foregroundStyle(.secondary) }
                                ForEach(rows) { member in
                                    let memberRow = HStack {
                                        Avatar(chat: .init(id: member.id, title: member.displayName,
                                                           symbol: "person.fill", tint: 0, group: false),
                                               size: 28, store: store, workspace: workspace, room: chat.id)
                                        VStack(alignment: .leading, spacing: 3) {
                                            HStack(spacing: 5) {
                                                Text(member.displayName).lineLimit(2)
                                                if member.id.hasSuffix("@openim") {
                                                    WeComBadge(corpName: store.snapshot.directory?.contacts[member.id]?.corpName)
                                                }
                                            }
                                            let details = store.memberSearchDetails(member)
                                            if !details.isEmpty {
                                                Text(verbatim: details.joined(separator: " · "))
                                                    .font(.caption).foregroundStyle(.secondary).lineLimit(2)
                                            }
                                        }
                                        Spacer()
                                        if let role = member.role {
                                            Text(role.title).font(.caption.weight(.semibold))
                                                .padding(.horizontal, 7).padding(.vertical, 4)
                                                .background(Color.teal.opacity(0.14), in: Capsule())
                                        }
                                    }
                                    .accessibilityElement(children: .combine)
                                    if let peer = store.profileForMember(member.id, in: chat.id) {
                                        NavigationLink { DirectoryDetail(chat: peer, store: store, workspace: workspace) }
                                            label: { memberRow }
                                    } else { memberRow }
                                }
                            }
                        } else {
                            Section(AppLanguage.text("群成员")) { Text(AppLanguage.text("暂无可用成员资料")).foregroundStyle(.secondary) }
                        }
                    }
                }
                .listStyle(.insetGrouped)
                .sheet(isPresented: $showReportSheet) {
                    ReportViolationSheet(
                        workspace: workspace,
                        targetTitle: store.currentTitle(chat),
                        targetID: chat.id
                    )
                }
                .confirmationDialog(
                    pendingCall?.video == true ? AppLanguage.text("发起视频通话？") : AppLanguage.text("发起语音通话？"),
                    isPresented: Binding(get: { pendingCall != nil }, set: { if !$0 { pendingCall = nil } }),
                    titleVisibility: .visible
                ) {
                    if let call = pendingCall, let workspace {
                        Button(call.video ? AppLanguage.text("视频通话") : AppLanguage.text("语音通话")) {
                            pendingCall = nil
                            workspace.dialVoice(call.selection, for: chat, in: store, video: call.video)
                        }
                    }
                    Button(AppLanguage.text("取消"), role: .cancel) { pendingCall = nil }
                } message: {
                    if let call = pendingCall {
                        Text(AppLanguage.text("call.dial.confirm", defaultValue: "呼叫\(call.selection.name)（\(call.selection.peer)）。麦克风和本机镜头默认关闭。"))
                    }
                }
                .task(id: chat.id) {
                    guard let workspace else { return }
                    if workspace.phase == .connected,
                       !chat.isFileTransfer,
                       chat.id.caseInsensitiveCompare(workspace.account) != .orderedSame,
                       Chat.builtinFallback(for: chat.id) == nil,
                       !Chat.isServerAvatarBuiltinPeer(chat.id) {
                        workspace.schedulePeerStatusCheck([chat.id])
                    }
                    if chat.group {
                        if chat.id.hasSuffix("@chatroom") {
                            let roster = store.roster(for: chat.id)
                            let dirty = store.snapshot.directory?.rosterRefreshVersions?[chat.id] != nil
                            if roster == nil || roster?.complete == false || dirty {
                                _ = await workspace.refreshRoster(chat.id)
                            }
                        }
                        return
                    }
                    let current = store.snapshot.directory?.contacts[chat.id]
                    let isSelfAccount = !workspace.account.isEmpty && chat.id.caseInsensitiveCompare(workspace.account) == .orderedSame
                    let needsRefresh: Bool
                    if isSelfAccount {
                        needsRefresh = current == nil || (current?.alias == nil && current?.signature == nil && current?.province == nil && current?.sex == nil)
                    } else if chat.id.hasSuffix("@openim") {
                        needsRefresh = (current?.corpName == nil || current?.customInfo == nil)
                    } else {
                        needsRefresh = (current?.source == nil || current?.contactCreateTime == nil || (current?.sex == nil && current?.province == nil && current?.signature == nil && current?.friendPrivacy == nil))
                    }
                    if needsRefresh {
                        _ = await workspace.refreshContact(chat.id)
                    }
                }
            }
        }
        .navigationTitle(chat.group ? AppLanguage.text("群聊详情") : (workspace.map { !$0.account.isEmpty && chat.id.caseInsensitiveCompare($0.account) == .orderedSame } ?? false ? AppLanguage.text("个人资料") : AppLanguage.text("联系人")))
        .task(id: chat.id) {
            guard supportsFriendStatus, let workspace else { return }
            if case .success(let reply) = await workspace.callMobileFeature("text_status_friends_get", params: ["usernames": [chat.id]]) {
                liveFriendStatus = reply.friendTextStatuses?.first(where: \.isActive)
            }
        }
        .task(id: "\(chat.id)-\(store.snapshot.directory?.contacts[chat.id]?.finderUsername ?? "")-\(workspace?.phase == .connected)") {
            contactFinderCreator = nil
            contactFinderFeeds = []
            guard let workspace, workspace.phase == .connected,
                  !chat.group, !chat.isFileTransfer,
                  !chat.id.hasPrefix("gh_"),
                  Chat.builtinFallback(for: chat.id) == nil,
                  !Chat.isServerAvatarBuiltinPeer(chat.id) else { return }
            let direct = store.snapshot.directory?.contacts[chat.id]?.finderUsername
            if let direct, !direct.isEmpty {
                if case .success(let reply) = await workspace.callMobileFeature("finder_action", params: ["op": "user_page", "username": direct]) {
                    contactFinderCreator = reply.finder?.creator ?? FinderCreatorProfilePayload(
                        username: direct,
                        nickname: store.currentTitle(chat),
                        avatarUrl: nil,
                        signature: "",
                        followed: false,
                        fansCount: 0,
                        feedCount: 0
                    )
                    contactFinderFeeds = Array((reply.finder?.feeds ?? []).prefix(3))
                } else {
                    contactFinderCreator = FinderCreatorProfilePayload(
                        username: direct,
                        nickname: store.currentTitle(chat),
                        avatarUrl: nil,
                        signature: "",
                        followed: false,
                        fansCount: 0,
                        feedCount: 0
                    )
                }
            } else if case .success(let reply) = await workspace.callMobileFeature("finder_action", params: ["op": "contact_preview", "username": chat.id]),
                      let creator = reply.finder?.creator,
                      (!creator.username.isEmpty || !creator.nickname.isEmpty) {
                contactFinderCreator = creator
                contactFinderFeeds = Array((reply.finder?.feeds ?? []).prefix(3))
            }
        }
        .sheet(isPresented: $showContactFinderSheet) {
            if let creator = contactFinderCreator {
                FinderCreatorProfileSheet(
                    username: creator.username.isEmpty ? chat.id : creator.username,
                    workspace: workspace,
                    initialCreator: creator,
                    initialFeeds: contactFinderFeeds
                )
            }
        }
        .navigationBarTitleDisplayMode(.inline)
    }
}

@MainActor
private struct MutualGroupsPanel: View {
    let peerName: String
    let groups: [Chat]
    let store: DemoStore
    var workspace: NativeWorkspace? = nil

    var body: some View {
        List {
            if groups.isEmpty {
                ContentUnavailableView(
                    AppLanguage.text("暂无共同群聊"),
                    systemImage: "person.2",
                    description: Text(AppLanguage.text("打开群聊或更新群成员后，会自动统计共同群聊。"))
                )
            } else {
                Section(AppLanguage.text("共 \(groups.count) 个群聊")) {
                    ForEach(groups) { group in
                        NavigationLink {
                            Conversation(chat: group, store: store, native: workspace)
                        } label: {
                            HStack(spacing: 11) {
                                Avatar(chat: group, size: 36, store: store, workspace: workspace)
                                Text(store.currentTitle(group)).lineLimit(2)
                            }
                        }
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle(AppLanguage.text("共同群聊"))
        .navigationBarTitleDisplayMode(.inline)
    }
}


@MainActor
struct NewConversationPanel: View {
    let store: DemoStore
    let workspace: NativeWorkspace
    @Environment(\.scenePhase) private var scene
    @State private var query = ""
    @State private var limit = 48
    @State private var showRadarSheet = false
    @State private var showMobileContactsSheet = false

    private var available: Bool {
        scene == .active && workspace.phase == .connected && workspace.inbox === store && store.hasOpenLiveInbox
    }

    var body: some View {
        Group {
            if available {
                List {
                    Section {
                        NavigationLink {
                            GroupCreationPanel(store: store, workspace: workspace) { chat in
                                Conversation(chat: chat, store: store, native: workspace)
                            }
                        } label: {
                            Label(AppLanguage.text("新建群聊"), systemImage: "person.2.badge.plus")
                        }
                        NavigationLink {
                            FriendRequestPanel(workspace: workspace, store: store)
                        } label: {
                            Label(AppLanguage.text("添加好友"), systemImage: "person.badge.plus")
                        }
                        Button {
                            showRadarSheet = true
                        } label: {
                            Label(AppLanguage.text("雷达加朋友"), systemImage: "dot.radiowaves.left.and.right")
                        }
                        Button {
                            showMobileContactsSheet = true
                        } label: {
                            Label(AppLanguage.text("手机联系人"), systemImage: "phone.badge.plus")
                        }
                    }
                    Section(AppLanguage.text("发起私聊")) {
                        let matches = store.newDirectChatCandidates(query)
                        if matches.isEmpty {
                            if PeerSearchQuery(query).isEmpty {
                                ContentUnavailableView(AppLanguage.text("暂无可选联系人"), systemImage: "person.crop.circle",
                                                       description: Text(AppLanguage.text("同步通讯录后即可选择联系人。")))
                                Button {
                                    guard available else { return }
                                    Task { await workspace.refreshDirectory() }
                                } label: {
                                    if store.directoryStatus == .loading { ProgressView(AppLanguage.text("正在同步通讯录")) }
                                    else { Label(AppLanguage.text("同步通讯录"), systemImage: "arrow.clockwise") }
                                }
                                .disabled(store.directoryStatus == .loading)
                            } else {
                                ContentUnavailableView(AppLanguage.text("没有匹配联系人"), systemImage: "magnifyingglass",
                                                       description: Text(AppLanguage.text("试试备注、昵称、拼音或账号标识。")))
                            }
                        }
                        ForEach(matches.prefix(limit)) { row in
                            NavigationLink {
                                if available, let chat = store.newDirectChat(row.id) {
                                    Conversation(chat: chat, store: store, native: workspace)
                                } else {
                                    ContentUnavailableView(AppLanguage.text("联系人已不可打开"), systemImage: "lock")
                                }
                            } label: {
                                HStack(spacing: 12) {
                                    Avatar(chat: row, size: 38, store: store, workspace: workspace)
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(verbatim: row.title).font(.subheadline.weight(.semibold)).lineLimit(2)
                                        let details = store.pickerSecondaryNames(for: row)
                                        if row.title != row.id || !details.isEmpty {
                                            Text(verbatim: (details + [row.id]).joined(separator: " · "))
                                                .font(.caption).foregroundStyle(.secondary).lineLimit(2)
                                        }
                                    }
                                }
                                .frame(minHeight: 44)
                            }
                        }
                        if matches.count > limit { Button(AppLanguage.text("显示更多联系人")) { limit += 48 } }
                    }
                }
                .listStyle(.insetGrouped)
                .searchable(text: $query, prompt: AppLanguage.text("备注、昵称、拼音或账号"))
            } else {
                ContentUnavailableView(AppLanguage.text("账户已断开"), systemImage: "lock",
                                       description: Text(AppLanguage.text("重新连接当前账号后可新建聊天。")))
            }
        }
        .navigationTitle(AppLanguage.text("新建聊天"))
        .navigationBarTitleDisplayMode(.inline)
        .onChange(of: query) { limit = 48 }
        .onChange(of: scene) { if scene == .background { query = ""; limit = 48 } }
        .sheet(isPresented: $showRadarSheet) {
            RadarSearchFriendsSheet(workspace: workspace, store: store)
        }
        .sheet(isPresented: $showMobileContactsSheet) {
            MobileContactsMatchSheet(workspace: workspace, store: store)
        }
    }
}

@MainActor
struct LegacyContactLabelsPanel: View {
    let store: DemoStore
    let workspace: NativeWorkspace
    @Environment(\.scenePhase) private var scene
    @State private var query = ""
    @State private var refreshing = false
    @State private var statusMessage: String?

    private var visible: Bool { workspace.phase == .connected && workspace.appInForeground && workspace.inbox === store }
    private var filteredLabels: [ContactLabel] {
        let all = store.contactLabels()
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return all }
        return all.filter { $0.name.localizedStandardContains(trimmed) }
    }

    var body: some View {
        Group {
            if !visible {
                ContentUnavailableView(AppLanguage.text("账户已断开"), systemImage: "lock",
                                       description: Text(AppLanguage.text("重新连接后可查看联系人标签。")))
            } else {
                List {
                    if let statusMessage {
                        Section {
                            Text(verbatim: statusMessage).font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                    if filteredLabels.isEmpty {
                        ContentUnavailableView(query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                            ? "暂无联系人标签" : "没有匹配的标签",
                            systemImage: "tag",
                            description: Text("通过右上角的标签按钮新建或管理标签，也可以刷新微信上的列表。"))
                        if query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            Button {
                                Task { await reloadLabels(forceContacts: true) }
                            } label: {
                                if refreshing { ProgressView("正在同步标签…") }
                                else { Label("同步标签", systemImage: "arrow.clockwise") }
                            }
                            .disabled(refreshing)
                        }
                    } else {
                        Section("所有标签（\(filteredLabels.count)）") {
                            ForEach(filteredLabels) { label in
                                let members = store.contacts(inLabel: label.id)
                                NavigationLink {
                                    ContactLabelMembersPanel(label: label, store: store, workspace: workspace)
                                } label: {
                                    HStack {
                                        Label(label.name, systemImage: "tag")
                                        Spacer()
                                        Text("\(members.count) 人")
                                            .font(.footnote)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                        let pending = store.pendingContactLabelPeers().count
                        if pending > 0 {
                            Section {
                                if refreshing {
                                    ProgressView("正在同步联系人标签归属（剩余 \(pending) 位）…")
                                } else {
                                    Button("补全其余联系人标签归属（\(pending) 位）") {
                                        Task { await reloadLabels(forceContacts: true) }
                                    }
                                }
                            }
                        }
                    }
                }
                .listStyle(.insetGrouped)
                .searchable(text: $query, prompt: "搜索标签名称")
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) {
                        NavigationLink {
                            DirectoryToolsPanel(peer: "", store: store, workspace: workspace)
                        } label: { Label("管理标签", systemImage: "tag.circle") }
                        .disabled(refreshing || scene != .active)
                    }
                    ToolbarItem(placement: .topBarTrailing) {
                        Button {
                            Task { await reloadLabels(forceContacts: true) }
                        } label: {
                            Image(systemName: "arrow.clockwise")
                        }
                        .disabled(refreshing || scene != .active)
                        .accessibilityLabel("刷新标签")
                    }
                }
                .refreshable {
                    await reloadLabels(forceContacts: true)
                }
                .task(id: workspace.lease) {
                    if store.contactLabels().isEmpty || !store.pendingContactLabelPeers().isEmpty {
                        await reloadLabels(forceContacts: !store.pendingContactLabelPeers().isEmpty)
                    }
                }
            }
        }
        .navigationTitle("标签")
        .navigationBarTitleDisplayMode(.inline)
    }

    private func reloadLabels(forceContacts: Bool) async {
        guard !refreshing, visible else { return }
        refreshing = true
        statusMessage = nil
        defer { refreshing = false }
        let ok = await workspace.refreshContactLabels()
        if !ok {
            statusMessage = "暂时未能刷新标签列表，已保留本机缓存。"
        }
        if forceContacts {
            await workspace.refreshMissingContactLabels(in: store)
        }
    }
}

@MainActor
private struct ContactLabelMembersPanel: View {
    let label: ContactLabel
    let store: DemoStore
    let workspace: NativeWorkspace
    @State private var query = ""

    var body: some View {
        let members = store.contacts(inLabel: label.id, query: query)
        List {
            if members.isEmpty {
                ContentUnavailableView(
                    query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                        ? "此标签下暂无联系人" : "没有匹配联系人",
                    systemImage: "person.2",
                    description: Text("若该标签最近调整过成员，可返回上一页下拉刷新同步。")
                )
            } else {
                Section("\(label.name) · \(members.count) 人") {
                    ForEach(members) { chat in
                        NavigationLink {
                            DirectoryDetail(chat: chat, store: store, workspace: workspace)
                        } label: {
                            HStack(spacing: 11) {
                                Avatar(chat: chat, size: 36, store: store, workspace: workspace)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(store.currentTitle(chat)).lineLimit(2)
                                    let details = store.pickerSecondaryNames(for: chat)
                                    if !details.isEmpty {
                                        Text(verbatim: details.joined(separator: " · "))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .searchable(text: $query, prompt: "搜索标签内联系人")
        .navigationTitle(label.name)
        .navigationBarTitleDisplayMode(.inline)
    }
}

// MARK: - 雷达加朋友

@MainActor
@Observable
final class RadarLocationProvider: NSObject, CLLocationManagerDelegate {
    @ObservationIgnored private var manager: CLLocationManager?
    @ObservationIgnored private var isActive = false

    var coordinate: CLLocationCoordinate2D?
    var authorizationStatus: CLAuthorizationStatus = .notDetermined
    var usingDefaultFallback = false
    var statusText: String?

    @ObservationIgnored private var timeoutTask: Task<Void, Never>?
    static let defaultCoordinate = CLLocationCoordinate2D(latitude: 31.2304, longitude: 121.4737)

    override init() {
        super.init()
    }

    private func ensureManager() -> CLLocationManager {
        if let manager {
            if manager.delegate == nil {
                manager.delegate = self
            }
            return manager
        }
        let created = CLLocationManager()
        created.desiredAccuracy = kCLLocationAccuracyHundredMeters
        created.delegate = self
        manager = created
        return created
    }

    var effectiveCoordinate: (longitude: Float, latitude: Float) {
        let coord = coordinate ?? Self.defaultCoordinate
        return (Float(coord.longitude), Float(coord.latitude))
    }

    var isPermissionDenied: Bool {
        authorizationStatus == .denied || authorizationStatus == .restricted
    }

    func start() {
        isActive = true
        timeoutTask?.cancel()
        let mgr = ensureManager()
        authorizationStatus = mgr.authorizationStatus
        if isPermissionDenied {
            usingDefaultFallback = true
            statusText = AppLanguage.text("未获得定位权限，可前往系统设置开启或使用默认位置雷达扫描。")
            return
        }
        if authorizationStatus == .notDetermined {
            mgr.requestWhenInUseAuthorization()
        } else {
            mgr.requestLocation()
        }
        timeoutTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(4))
            guard let self, self.isActive, !Task.isCancelled else { return }
            if self.coordinate == nil {
                self.usingDefaultFallback = true
                if self.statusText == nil {
                    self.statusText = AppLanguage.text("定位超时，已使用参考坐标继续雷达扫描。")
                }
            }
        }
    }

    func stop() {
        isActive = false
        timeoutTask?.cancel()
        timeoutTask = nil
        manager?.stopUpdatingLocation()
        manager?.delegate = nil
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        Task { @MainActor [weak self] in
            guard let self, self.isActive, self.manager === manager else { return }
            self.authorizationStatus = status
            switch status {
            case .authorizedWhenInUse, .authorizedAlways:
                self.statusText = nil
                manager.requestLocation()
            case .denied, .restricted:
                self.usingDefaultFallback = true
                self.statusText = AppLanguage.text("定位权限已关闭，将使用参考坐标扫描。")
            default:
                break
            }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last else { return }
        Task { @MainActor [weak self] in
            guard let self, self.isActive, self.manager === manager else { return }
            self.coordinate = loc.coordinate
            self.usingDefaultFallback = false
            self.statusText = nil
            self.timeoutTask?.cancel()
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        let nsErr = error as NSError
        if nsErr.domain == kCLErrorDomain && nsErr.code == CLError.locationUnknown.rawValue {
            return
        }
        Task { @MainActor [weak self] in
            guard let self, self.isActive, self.manager === manager else { return }
            if self.coordinate == nil {
                self.usingDefaultFallback = true
                self.statusText = AppLanguage.text("定位失败（\(error.localizedDescription)），已回退参考坐标。")
            }
        }
    }
}

@MainActor
struct RadarSearchFriendsSheet: View {
    let workspace: NativeWorkspace
    let store: DemoStore

    init(workspace: NativeWorkspace, store: DemoStore) {
        self.workspace = workspace
        self.store = store
    }

    @Environment(\.dismiss) private var dismiss
    @State private var locationProvider = RadarLocationProvider()
    @State private var pulseAnimate = false
    @State private var members: [RadarMemberPayload] = []
    @State private var searching = false
    @State private var errorMessage: String?
    @State private var statusNotice: String?
    @State private var selectedMemberForDetail: RadarMemberPayload?
    @State private var pendingAddMember: RadarMemberPayload?
    @State private var greetingDraft = ""
    @State private var addingFriend = false
    @State private var requestedPeers: Set<String> = []
    @State private var scanLoopTask: Task<Void, Never>?
    @State private var didStartRadar = false

    private let radarColor = Color(red: 0.03, green: 0.76, blue: 0.38)

    private var defaultGreeting: String {
        let nick = workspace.ownNickname?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return nick.isEmpty ? AppLanguage.text("你好，我在雷达加朋友中看到你") : AppLanguage.text("我是\(nick)")
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    radarPulseHeader
                        .listRowInsets(EdgeInsets())
                        .listRowBackground(Color.clear)
                }

                if let statusNotice {
                    Section {
                        Text(statusNotice)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }

                if let errorMessage {
                    Section {
                        Label(errorMessage, systemImage: "exclamationmark.triangle")
                            .font(.footnote)
                            .foregroundStyle(.orange)
                    }
                }

                Section {
                    if members.isEmpty {
                        HStack(spacing: 10) {
                            if searching { ProgressView().controlSize(.small) }
                            Text(searching
                                 ? AppLanguage.text("正在搜索附近同时使用雷达的朋友…")
                                 : AppLanguage.text("暂未发现附近使用雷达的朋友"))
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                        .frame(maxWidth: .infinity, alignment: .center)
                        .padding(.vertical, 16)
                    } else {
                        ForEach(members) { member in
                            radarMemberRow(member)
                        }
                    }
                } header: {
                    HStack {
                        Text(AppLanguage.text("附近的人（\(members.count)）"))
                        Spacer()
                        Button {
                            Task { await performRadarScanOnce() }
                        } label: {
                            Label(AppLanguage.text("刷新"), systemImage: "arrow.clockwise")
                                .font(.caption)
                        }
                        .disabled(searching || workspace.phase != .connected)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle(AppLanguage.text("雷达加朋友"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("退出")) {
                        exitAndDismiss()
                    }
                }
            }
            .onAppear {
                pulseAnimate = true
                locationProvider.start()
                startScanLoop()
            }
            .onDisappear {
                stopAndCleanupRadar()
            }
            .sheet(item: $selectedMemberForDetail) { member in
                radarMemberDetailSheet(member)
            }
            .sheet(item: $pendingAddMember) { member in
                radarAddConfirmSheet(member)
            }
        }
    }

    private var radarPulseHeader: some View {
        VStack(spacing: 12) {
            ZStack {
                ForEach(0..<3, id: \.self) { ring in
                    Circle()
                        .stroke(radarColor.opacity(pulseAnimate ? 0.0 : 0.45), lineWidth: 2)
                        .frame(width: 64, height: 64)
                        .scaleEffect(pulseAnimate ? 2.6 : 0.8)
                        .animation(
                            .easeOut(duration: 2.2)
                                .repeatForever(autoreverses: false)
                                .delay(Double(ring) * 0.72),
                            value: pulseAnimate
                        )
                }
                Circle()
                    .fill(radarColor.opacity(0.14))
                    .frame(width: 112, height: 112)
                Image(systemName: "dot.radiowaves.left.and.right")
                    .font(.system(size: 32, weight: .semibold))
                    .foregroundStyle(radarColor)
            }
            .frame(height: 170)

            if let locStatus = locationProvider.statusText {
                HStack(spacing: 8) {
                    Text(locStatus)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                    if locationProvider.isPermissionDenied {
                        Button(AppLanguage.text("前往设置")) {
                            if let url = URL(string: UIApplication.openSettingsURLString) {
                                UIApplication.shared.open(url)
                            }
                        }
                        .font(.caption.weight(.semibold))
                    }
                }
                .padding(.horizontal, 16)
            } else {
                Text(AppLanguage.text("和身边的朋友一起打开「雷达加朋友」即可互相发现"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 12)
    }

    private func isMemberFriend(_ member: RadarMemberPayload) -> Bool {
        (!member.username.isEmpty && store.isExistingFriend(member.username))
            || (!member.encodeUsername.isEmpty && store.isExistingFriend(member.encodeUsername))
    }

    @ViewBuilder
    private func radarMemberRow(_ member: RadarMemberPayload) -> some View {
        let alreadyFriend = isMemberFriend(member)
        let targetKey = member.username.isEmpty ? member.encodeUsername : member.username
        let alreadyRequested = requestedPeers.contains(targetKey)
        HStack(spacing: 12) {
            radarAvatar(urlString: member.smallImgUrl, fallbackName: member.nickname.isEmpty ? targetKey : member.nickname, size: 46)
            VStack(alignment: .leading, spacing: 3) {
                Text(member.nickname.isEmpty ? targetKey : member.nickname)
                    .font(.body.weight(.semibold))
                    .lineLimit(1)
                Text(AppLanguage.text("距离约 \(member.distance) 米"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            if alreadyFriend {
                Text(AppLanguage.text("已添加"))
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.green)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(Color.green.opacity(0.12), in: Capsule())
            } else if alreadyRequested {
                Text(AppLanguage.text("已发送"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                Button(AppLanguage.text("加为好友")) {
                    greetingDraft = defaultGreeting
                    pendingAddMember = member
                }
                .buttonStyle(.borderedProminent)
                .tint(radarColor)
                .controlSize(.small)
            }
        }
        .contentShape(Rectangle())
        .onTapGesture {
            selectedMemberForDetail = member
        }
    }

    @ViewBuilder
    private func radarMemberDetailSheet(_ member: RadarMemberPayload) -> some View {
        let targetKey = member.username.isEmpty ? member.encodeUsername : member.username
        let alreadyFriend = isMemberFriend(member)
        NavigationStack {
            List {
                Section {
                    HStack(spacing: 14) {
                        radarAvatar(urlString: member.smallImgUrl, fallbackName: member.nickname.isEmpty ? targetKey : member.nickname, size: 60)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(member.nickname.isEmpty ? targetKey : member.nickname)
                                .font(.title3.weight(.semibold))
                            Text(AppLanguage.text("距离约 \(member.distance) 米"))
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 4)
                }
                Section(AppLanguage.text("雷达名片信息")) {
                    if !member.username.isEmpty {
                        LabeledContent(AppLanguage.text("账号"), value: member.username)
                    }
                    if !member.encodeUsername.isEmpty {
                        LabeledContent(AppLanguage.text("临时标识")) {
                            Text(member.encodeUsername)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                    }
                }
                Section {
                    if alreadyFriend {
                        NavigationLink {
                            Conversation(chat: store.chatForFriend(targetKey, fallbackTitle: member.nickname), store: store, native: workspace)
                        } label: {
                            Text(AppLanguage.text("发消息"))
                                .fontWeight(.semibold)
                                .frame(maxWidth: .infinity, alignment: .center)
                        }
                    } else {
                        Button {
                            selectedMemberForDetail = nil
                            greetingDraft = defaultGreeting
                            pendingAddMember = member
                        } label: {
                            Text(AppLanguage.text("加为好友"))
                                .fontWeight(.semibold)
                                .foregroundStyle(radarColor)
                                .frame(maxWidth: .infinity, alignment: .center)
                        }
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle(AppLanguage.text("详细资料"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { selectedMemberForDetail = nil }
                }
            }
        }
    }

    @ViewBuilder
    private func radarAddConfirmSheet(_ member: RadarMemberPayload) -> some View {
        let name = member.nickname.isEmpty ? (member.username.isEmpty ? member.encodeUsername : member.username) : member.nickname
        NavigationStack {
            Form {
                Section {
                    Text(name).font(.headline)
                    Text(AppLanguage.text("距离约 \(member.distance) 米"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Section(AppLanguage.text("验证附言")) {
                    TextEditor(text: $greetingDraft)
                        .frame(minHeight: 80)
                }
            }
            .navigationTitle(AppLanguage.text("发送好友申请"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { pendingAddMember = nil }
                        .disabled(addingFriend)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(addingFriend ? AppLanguage.text("发送中…") : AppLanguage.text("发送")) {
                        Task { await sendFriendRequest(to: member) }
                    }
                    .disabled(addingFriend || !FriendDiscovery.validGreeting(greetingDraft))
                }
            }
        }
    }

    @ViewBuilder
    private func radarAvatar(urlString: String, fallbackName: String, size: CGFloat) -> some View {
        let fallback = ZStack {
            RoundedRectangle(cornerRadius: size * 0.16, style: .continuous)
                .fill(radarColor.opacity(0.16))
            Text(String(fallbackName.prefix(1)))
                .font(.system(size: size * 0.4, weight: .semibold))
                .foregroundStyle(radarColor)
        }
        if let url = URL(string: urlString), !urlString.isEmpty {
            AsyncImage(url: url) { phase in
                if case .success(let image) = phase {
                    image.resizable().scaledToFill()
                } else {
                    fallback
                }
            }
            .frame(width: size, height: size)
            .clipShape(RoundedRectangle(cornerRadius: size * 0.16, style: .continuous))
        } else {
            fallback.frame(width: size, height: size)
        }
    }

    private func startScanLoop() {
        scanLoopTask?.cancel()
        scanLoopTask = Task {
            try? await Task.sleep(for: .milliseconds(350))
            while !Task.isCancelled {
                await performRadarScanOnce()
                try? await Task.sleep(for: .seconds(4))
            }
        }
    }

    private func performRadarScanOnce() async {
        guard !searching, workspace.phase == .connected else { return }
        searching = true
        defer { searching = false }
        let coord = locationProvider.effectiveCoordinate
        let res = await workspace.callRadarSearch(opCode: 1, longitude: coord.longitude, latitude: coord.latitude)
        switch res {
        case .success(let reply):
            didStartRadar = true
            errorMessage = nil
            let own = workspace.account
            members = reply.members.filter {
                $0.username.caseInsensitiveCompare(own) != .orderedSame
            }
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func sendFriendRequest(to member: RadarMemberPayload) async {
        guard !addingFriend else { return }
        addingFriend = true
        defer { addingFriend = false }

        let targetKey = member.username.isEmpty ? member.encodeUsername : member.username
        let queries = [member.username, member.encodeUsername]
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty && FriendDiscovery.validQuery($0) }

        var lastFailure: String?
        for query in queries {
            do {
                let discovery = try await workspace.discoverFriend(query)
                if let candidate = discovery.allCandidates.first(where: { $0.reference != nil }) ?? discovery.allCandidates.first {
                    if candidate.reference == nil {
                        lastFailure = AppLanguage.text("对方隐私设置暂不支持当前方式直接添加。")
                        continue
                    }
                    let outcome = await workspace.submitFriend(candidate, greeting: greetingDraft, privacy: FriendPrivacy())
                    if outcome == .added {
                        store.materializeFriendGreetingConversation(for: candidate.peer, acceptedByMe: false)
                        await workspace.refreshAfterFriendAccepted(peer: candidate.peer, remark: nil)
                    }
                    if outcome == .added || outcome == .accepted || outcome == .needsReview {
                        requestedPeers.insert(targetKey)
                        statusNotice = "\(member.nickname.isEmpty ? targetKey : member.nickname)：\(outcome.title)"
                        pendingAddMember = nil
                        return
                    }
                    lastFailure = outcome.title
                }
            } catch {
                lastFailure = AppLanguage.text("未能通过账号搜索到该雷达用户（\(error.localizedDescription)）。")
            }
        }

        pendingAddMember = nil
        statusNotice = lastFailure ?? AppLanguage.text("雷达临时票据仅支持服务端直连验证或对方未开启搜索添加。")
    }

    private func stopAndCleanupRadar() {
        scanLoopTask?.cancel()
        scanLoopTask = nil
        locationProvider.stop()
        if didStartRadar {
            didStartRadar = false
            let coord = locationProvider.effectiveCoordinate
            Task {
                _ = await workspace.callRadarSearch(opCode: 2, longitude: coord.longitude, latitude: coord.latitude)
            }
        }
    }

    private func exitAndDismiss() {
        stopAndCleanupRadar()
        dismiss()
    }
}

// MARK: - 手机通讯录匹配好友

@MainActor
struct MobileContactsMatchSheet: View {
    let workspace: NativeWorkspace
    let store: DemoStore

    init(workspace: NativeWorkspace, store: DemoStore) {
        self.workspace = workspace
        self.store = store
    }

    @Environment(\.dismiss) private var dismiss
    @State private var authStatus: CNAuthorizationStatus = CNContactStore.authorizationStatus(for: .contacts)
    @State private var loading = false
    @State private var contactCount = 0
    @State private var phoneCount = 0
    @State private var localNameByMD5: [String: String] = [:]
    @State private var matches: [MobileFriendPayload] = []
    @State private var query = ""
    @State private var errorMessage: String?
    @State private var statusNotice: String?

    @State private var pendingAddFriend: MobileFriendPayload?
    @State private var greetingDraft = ""
    @State private var submittingAdd = false
    @State private var sentUsernames: Set<String> = []

    private let green = Color(red: 0.03, green: 0.76, blue: 0.38)

    private var defaultGreeting: String {
        let nick = workspace.ownNickname?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return nick.isEmpty ? AppLanguage.text("你好，我是手机通讯录好友") : AppLanguage.text("我是\(nick)")
    }

    private var filteredMatches: [MobileFriendPayload] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return matches }
        return matches.filter { item in
            let phoneName = localNameByMD5[item.mobileMd5.lowercased()] ?? ""
            return item.nickname.localizedStandardContains(trimmed)
                || item.alias.localizedStandardContains(trimmed)
                || item.username.localizedStandardContains(trimmed)
                || phoneName.localizedStandardContains(trimmed)
        }
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack(spacing: 12) {
                        Image(systemName: "person.crop.rectangle.stack.fill")
                            .font(.title2)
                            .foregroundStyle(green)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(AppLanguage.text("通讯录读取状态：\(authorizationSummary)"))
                                .font(.subheadline.weight(.medium))
                            Text(AppLanguage.text("已读取 \(contactCount) 位手机联系人，规范化 \(phoneCount) 个手机号"))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 2)

                    if authStatus == .denied || authStatus == .restricted {
                        Button(AppLanguage.text("前往系统设置开启通讯录权限")) {
                            if let url = URL(string: UIApplication.openSettingsURLString) {
                                UIApplication.shared.open(url)
                            }
                        }
                        .font(.subheadline.weight(.semibold))
                    } else {
                        Button {
                            Task { await loadAndMatchContacts() }
                        } label: {
                            if loading {
                                HStack(spacing: 8) {
                                    ProgressView().controlSize(.small)
                                    Text(AppLanguage.text("正在读取并匹配手机联系人…"))
                                }
                            } else {
                                Label(AppLanguage.text("读取并匹配手机联系人"), systemImage: "arrow.triangle.2.circlepath")
                            }
                        }
                        .disabled(loading || workspace.phase != .connected)
                    }
                }

                if let statusNotice {
                    Section {
                        Text(statusNotice)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }

                if let errorMessage {
                    Section {
                        Label(errorMessage, systemImage: "exclamationmark.triangle")
                            .font(.footnote)
                            .foregroundStyle(.orange)
                    }
                }

                Section {
                    if !loading && filteredMatches.isEmpty {
                        ContentUnavailableView(
                            matches.isEmpty ? AppLanguage.text("暂无可匹配的手机好友") : AppLanguage.text("没有匹配结果"),
                            systemImage: "phone.badge.plus",
                            description: Text(matches.isEmpty
                                              ? AppLanguage.text("授权通讯录权限后，将自动匹配已开通微信的手机联系人。")
                                              : AppLanguage.text("试试其他姓名或微信号关键词。"))
                        )
                    } else {
                        ForEach(filteredMatches) { friend in
                            mobileFriendRow(friend)
                        }
                    }
                } header: {
                    Text(AppLanguage.text("匹配到的微信好友（\(filteredMatches.count)）"))
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle(AppLanguage.text("手机联系人"))
            .navigationBarTitleDisplayMode(.inline)
            .searchable(text: $query, prompt: AppLanguage.text("搜索昵称、通讯录备注或微信号"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .task {
                await loadAndMatchContacts()
            }
            .sheet(item: $pendingAddFriend) { friend in
                addFriendConfirmSheet(friend)
            }
        }
    }

    private var authorizationSummary: String {
        switch authStatus {
        case .authorized: return AppLanguage.text("已授权")
        case .limited: return AppLanguage.text("部分授权")
        case .denied: return AppLanguage.text("已拒绝")
        case .restricted: return AppLanguage.text("受限制")
        case .notDetermined: return AppLanguage.text("未授权")
        @unknown default: return AppLanguage.text("未知")
        }
    }

    @ViewBuilder
    private func mobileFriendRow(_ friend: MobileFriendPayload) -> some View {
        let isAdded = store.isExistingFriend(friend.username)
        let isSent = sentUsernames.contains(friend.username)
        let localName = localNameByMD5[friend.mobileMd5.lowercased()]
        HStack(spacing: 12) {
            mobileAvatar(friend)
            VStack(alignment: .leading, spacing: 3) {
                Text(friend.nickname.isEmpty ? (localName ?? friend.username) : friend.nickname)
                    .font(.body.weight(.semibold))
                    .lineLimit(1)
                if let localName, !localName.isEmpty {
                    Text(AppLanguage.text("手机通讯录：\(localName)"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                } else if !friend.signature.isEmpty {
                    Text(friend.signature)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                if !friend.alias.isEmpty {
                    Text(AppLanguage.text("微信号：\(friend.alias)"))
                        .font(.caption2)
                        .foregroundStyle(.tertiary)
                        .lineLimit(1)
                }
            }
            Spacer()
            if isAdded {
                Text(AppLanguage.text("已添加"))
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.green)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(Color.green.opacity(0.12), in: Capsule())
            } else if isSent {
                Text(AppLanguage.text("已申请"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                Button(AppLanguage.text("添加")) {
                    greetingDraft = defaultGreeting
                    pendingAddFriend = friend
                }
                .buttonStyle(.borderedProminent)
                .tint(green)
                .controlSize(.small)
            }
        }
        .padding(.vertical, 2)
    }

    @ViewBuilder
    private func mobileAvatar(_ friend: MobileFriendPayload) -> some View {
        let imgUrl = !friend.smallHeadImgUrl.isEmpty ? friend.smallHeadImgUrl : friend.bigHeadImgUrl
        let title = friend.nickname.isEmpty ? friend.username : friend.nickname
        let fallback = ZStack {
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .fill(green.opacity(0.16))
            Text(String(title.prefix(1)))
                .font(.headline)
                .foregroundStyle(green)
        }
        if let url = URL(string: imgUrl), !imgUrl.isEmpty {
            AsyncImage(url: url) { phase in
                if case .success(let image) = phase {
                    image.resizable().scaledToFill()
                } else {
                    fallback
                }
            }
            .frame(width: 44, height: 44)
            .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
        } else {
            fallback.frame(width: 44, height: 44)
        }
    }

    @ViewBuilder
    private func addFriendConfirmSheet(_ friend: MobileFriendPayload) -> some View {
        let title = friend.nickname.isEmpty ? friend.username : friend.nickname
        NavigationStack {
            Form {
                Section {
                    HStack(spacing: 12) {
                        mobileAvatar(friend)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(title).font(.headline)
                            if let localName = localNameByMD5[friend.mobileMd5.lowercased()], !localName.isEmpty {
                                Text(AppLanguage.text("手机联系人：\(localName)"))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            if !friend.antispamTicket.isEmpty {
                                Text(AppLanguage.text("已携带通讯录验证票据"))
                                    .font(.caption2)
                                    .foregroundStyle(.tertiary)
                            }
                        }
                    }
                }
                Section(AppLanguage.text("验证附言")) {
                    TextEditor(text: $greetingDraft)
                        .frame(minHeight: 80)
                }
            }
            .navigationTitle(AppLanguage.text("添加手机联系人"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { pendingAddFriend = nil }
                        .disabled(submittingAdd)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(submittingAdd ? AppLanguage.text("发送中…") : AppLanguage.text("发送申请")) {
                        Task { await submitAddFriend(friend) }
                    }
                    .disabled(submittingAdd || !FriendDiscovery.validGreeting(greetingDraft))
                }
            }
        }
    }

    private func loadAndMatchContacts() async {
        guard !loading else { return }
        loading = true
        errorMessage = nil
        statusNotice = nil
        defer { loading = false }

        let contactStore = CNContactStore()
        authStatus = CNContactStore.authorizationStatus(for: .contacts)
        if authStatus == .notDetermined {
            do {
                let granted = try await contactStore.requestAccess(for: .contacts)
                authStatus = CNContactStore.authorizationStatus(for: .contacts)
                if !granted {
                    errorMessage = AppLanguage.text("未授予通讯录访问权限，无法读取手机联系人。")
                    return
                }
            } catch {
                authStatus = CNContactStore.authorizationStatus(for: .contacts)
                errorMessage = AppLanguage.text("请求通讯录权限失败：\(error.localizedDescription)")
                return
            }
        } else if authStatus == .denied || authStatus == .restricted {
            errorMessage = AppLanguage.text("通讯录权限被拒绝，请前往系统设置允许访问通讯录。")
            return
        }

        let extracted: (contacts: Int, numbers: [String], md5Names: [String: String]) = await Task.detached(priority: .userInitiated) {
            let reader = CNContactStore()
            let keys: [CNKeyDescriptor] = [
                CNContactGivenNameKey as CNKeyDescriptor,
                CNContactFamilyNameKey as CNKeyDescriptor,
                CNContactPhoneNumbersKey as CNKeyDescriptor,
            ]
            let request = CNContactFetchRequest(keysToFetch: keys)
            var totalContacts = 0
            var seenPhones = Set<String>()
            var normalizedList: [String] = []
            var md5Map: [String: String] = [:]

            try? reader.enumerateContacts(with: request) { contact, _ in
                totalContacts += 1
                let fullName = [contact.familyName, contact.givenName]
                    .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
                    .filter { !$0.isEmpty }
                    .joined()
                for phone in contact.phoneNumbers {
                    if let normalized = Self.normalizePhoneNumber(phone.value.stringValue) {
                        if seenPhones.insert(normalized).inserted {
                            normalizedList.append(normalized)
                        }
                        if !fullName.isEmpty {
                            let digest = Insecure.MD5.hash(data: Data(normalized.utf8))
                            let hex = digest.map { String(format: "%02x", $0) }.joined()
                            if md5Map[hex] == nil {
                                md5Map[hex] = fullName
                            }
                        }
                    }
                }
            }
            return (totalContacts, Array(normalizedList.prefix(500)), md5Map)
        }.value

        contactCount = extracted.contacts
        phoneCount = extracted.numbers.count
        localNameByMD5 = extracted.md5Names

        guard !extracted.numbers.isEmpty else {
            matches = []
            statusNotice = AppLanguage.text("未在手机通讯录中读取到有效手机号。")
            return
        }

        let res = await workspace.callMobileContacts(action: "match", mobiles: extracted.numbers)
        switch res {
        case .success(let reply):
            let own = workspace.account
            matches = reply.friends.filter {
                $0.username.caseInsensitiveCompare(own) != .orderedSame
            }
            if matches.isEmpty {
                statusNotice = AppLanguage.text("已核对 \(extracted.numbers.count) 个手机号，暂未发现新的可添加好友。")
            }
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    nonisolated private static func normalizePhoneNumber(_ raw: String) -> String? {
        var cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        for token in [" ", "-", "(", ")", "（", "）", ".", "\u{00A0}"] {
            cleaned = cleaned.replacingOccurrences(of: token, with: "")
        }
        if cleaned.hasPrefix("+86") {
            cleaned.removeFirst(3)
        } else if cleaned.hasPrefix("0086") {
            cleaned.removeFirst(4)
        }
        let digits = cleaned.filter(\.isNumber)
        let finalDigits: String
        if digits.hasPrefix("86") && digits.count == 13 {
            finalDigits = String(digits.dropFirst(2))
        } else {
            finalDigits = digits
        }
        guard finalDigits.count >= 7 else { return nil }
        return finalDigits
    }

    private func submitAddFriend(_ friend: MobileFriendPayload) async {
        guard !submittingAdd else { return }
        submittingAdd = true
        defer { submittingAdd = false }

        let queries = [friend.alias, friend.username]
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty && FriendDiscovery.validQuery($0) }

        var lastFailure: String?
        for query in queries {
            do {
                let discovery = try await workspace.discoverFriend(query)
                if let candidate = discovery.allCandidates.first(where: { $0.reference != nil }) ?? discovery.allCandidates.first {
                    if candidate.reference == nil {
                        lastFailure = AppLanguage.text("对方设置了隐私限制，暂不支持直接添加。")
                        continue
                    }
                    let outcome = await workspace.submitFriend(candidate, greeting: greetingDraft, privacy: FriendPrivacy())
                    if outcome == .added {
                        store.materializeFriendGreetingConversation(for: candidate.peer, acceptedByMe: false)
                        await workspace.refreshAfterFriendAccepted(peer: candidate.peer, remark: localNameByMD5[friend.mobileMd5.lowercased()])
                    }
                    if outcome == .added || outcome == .accepted || outcome == .needsReview {
                        sentUsernames.insert(friend.username)
                        let display = friend.nickname.isEmpty ? friend.username : friend.nickname
                        statusNotice = "\(display)：\(outcome.title)"
                        pendingAddFriend = nil
                        return
                    }
                    lastFailure = outcome.title
                }
            } catch {
                lastFailure = AppLanguage.text("未能搜索到该联系人（\(error.localizedDescription)）。")
            }
        }

        pendingAddFriend = nil
        statusNotice = lastFailure ?? AppLanguage.text("对方未开启搜索添加，无法发送好友申请。")
    }
}
