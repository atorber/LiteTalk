import ChatCore
import SwiftUI
import UIKit

@MainActor
struct LegacyOfficialAccountsHubPanel: View {
    let store: DemoStore?
    let workspace: NativeWorkspace?
    @State private var section = 0
    @State private var openURL: URL?

    var body: some View {
        VStack(spacing: 0) {
            Picker(AppLanguage.text("视图"), selection: $section) {
                Text(AppLanguage.text("订阅号动态")).tag(0)
                Text(AppLanguage.text("已关注公众号")).tag(1)
            }
            .pickerStyle(.segmented)
            .padding()

            List {
                let accounts = officialAccounts
                let listing = store?.conversationListing("", categories: [])
                if accounts.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("暂无公众号会话"),
                        systemImage: "newspaper",
                        description: Text(AppLanguage.text("收到公众号推送或同步通讯录后将在此聚合展示。"))
                    )
                } else if section == 0 {
                    ForEach(accounts, id: \.id) { chat in
                        let latest = listing?.latest[chat.id]
                        NavigationLink {
                            OfficialAccountProfileView(bizUsername: chat.id, displayTitle: store?.currentTitle(chat) ?? chat.title, workspace: workspace, store: store)
                        } label: {
                            VStack(alignment: .leading, spacing: 5) {
                                HStack {
                                    Text(store?.currentTitle(chat) ?? chat.title).font(.headline)
                                    Spacer()
                                    if let latest {
                                        Text(latest.date, format: .dateTime.month().day().hour().minute())
                                            .font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                                if let body = latest?.body, !body.isEmpty {
                                    Text(body)
                                        .font(.subheadline)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(2)
                                }
                            }
                            .padding(.vertical, 4)
                        }
                    }
                } else {
                    ForEach(accounts, id: \.id) { chat in
                        NavigationLink {
                            OfficialAccountProfileView(bizUsername: chat.id, displayTitle: store?.currentTitle(chat) ?? chat.title, workspace: workspace, store: store)
                        } label: {
                            HStack(spacing: 12) {
                                Image(systemName: "doc.richtext.fill")
                                    .font(.title2)
                                    .foregroundStyle(.blue)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(store?.currentTitle(chat) ?? chat.title).font(.headline)
                                    Text(chat.id).font(.caption2.monospaced()).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle(AppLanguage.text("订阅号与公众号"))
        .navigationBarTitleDisplayMode(.inline)
        .sheet(item: $openURL) { url in
            WeChatWebViewerSheet(initialURL: url, workspace: workspace)
        }
    }

    private var officialAccounts: [Chat] {
        guard let store else { return [] }
        return store.chats.filter { $0.id.hasPrefix("gh_") && !store.isContactRemoved($0.id) }
    }
}

@MainActor
struct OfficialAccountProfileView: View {
    let bizUsername: String
    let displayTitle: String
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil

    @State private var profile: BizProfilePayload?
    @State private var articles: [BizArticlePayload] = []
    @State private var selectedTab = 0
    @State private var loading = false
    @State private var errorMessage: String?
    @State private var selectedURL: URL?
    @State private var miniProgramToOpen: MiniProgramLaunchInfo?
    @State private var showWeRunPanel = false
    @State private var serviceNotice: String?
    @State private var showServicesSheet = false
    @State private var followBusy = false
    @State private var showUnfollowConfirm = false
    @State private var followOverride: Bool? = nil

    private struct PushGroup: Identifiable {
        let id: String
        let createTime: UInt32
        let items: [BizArticlePayload]
    }

    private var directoryContact: ContactProfile? {
        store?.snapshot.directory?.contacts[bizUsername]
    }

    private var isServiceAccount: Bool {
        if let st = profile?.serviceType {
            return st == 1
        }
        return directoryContact?.businessKind == .service
    }

    private var resolvedTitle: String {
        if let nick = profile?.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !nick.isEmpty {
            return nick
        }
        return displayTitle
    }

    private var resolvedRegion: String? {
        if let r = profile?.region?.trimmingCharacters(in: .whitespacesAndNewlines), !r.isEmpty {
            return r
        }
        let p = directoryContact?.province?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let c = directoryContact?.city?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let joined = [p, c].filter { !$0.isEmpty }.joined(separator: " ")
        return joined.isEmpty ? nil : joined
    }

    private func isLikelyBase64Blob(_ s: String) -> Bool {
        let t = s.trimmingCharacters(in: .whitespacesAndNewlines)
        guard t.count >= 24 else { return false }
        let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=_-")
        return t.unicodeScalars.allSatisfy { allowed.contains($0) }
    }

    private var resolvedSignature: String? {
        if let s = profile?.signature?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty, !isLikelyBase64Blob(s) {
            return s
        }
        if let s = directoryContact?.signature?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty, !isLikelyBase64Blob(s) {
            return s
        }
        return nil
    }

    private var resolvedMenuButtons: [BizMenuButtonPayload] {
        profile?.menuButtons ?? []
    }

    private var hasServiceTab: Bool {
        !resolvedMenuButtons.isEmpty || bizUsername == "gh_43f2581f6fd6"
    }

    private var bizChat: Chat {
        if let existing = store?.chats.first(where: { $0.id == bizUsername }) {
            return existing
        }
        return Chat(
            id: bizUsername,
            title: resolvedTitle,
            symbol: "newspaper.fill",
            tint: 2,
            group: false
        )
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                headerSection
                tabBarSection

                if selectedTab == 3 && hasServiceTab {
                    feedSection
                } else {
                    feedSection
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 12)
            .padding(.bottom, 28)
        }
        .background(Color(.systemGroupedBackground))
        .navigationTitle(isServiceAccount ? AppLanguage.text("服务号") : AppLanguage.text("公众号"))
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await load(offsetBase64: nil) }
        .task { await load(offsetBase64: nil) }
        .sheet(isPresented: $showServicesSheet) {
            ServiceAccountFuwuSheet(
                bizUsername: bizUsername,
                menuButtons: resolvedMenuButtons,
                store: store,
                workspace: workspace,
                onSelectButton: { btn in
                    showServicesSheet = false
                    triggerMenuButton(btn)
                }
            )
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.hidden)
        }
        .sheet(item: $selectedURL) { url in
            WeChatWebViewerSheet(initialURL: url, workspace: workspace)
        }
        .sheet(isPresented: $showWeRunPanel) {
            NavigationStack {
                CardAndWeRunPanel(store: store, workspace: workspace)
            }
        }
        .fullScreenCover(item: $miniProgramToOpen) { launch in
            MiniProgramLaunchSheet(launch: launch, workspace: workspace) { url in
                selectedURL = url
            }
        }
        .confirmationDialog(
            AppLanguage.text("确定不再关注「\(resolvedTitle)」吗？"),
            isPresented: $showUnfollowConfirm,
            titleVisibility: .visible
        ) {
            Button(AppLanguage.text("不再关注"), role: .destructive) {
                Task { await toggleFollow(false) }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        }
        .alert(
            AppLanguage.text("服务菜单"),
            isPresented: Binding(
                get: { serviceNotice != nil },
                set: { if !$0 { serviceNotice = nil } }
            )
        ) {
            Button(AppLanguage.text("知道了"), role: .cancel) { serviceNotice = nil }
        } message: {
            Text(serviceNotice ?? "")
        }
    }

    private var headerSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .center, spacing: 14) {
                profileAvatar
                VStack(alignment: .leading, spacing: 4) {
                    Text(resolvedTitle)
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(.primary)

                    if let verify = profile?.verifyInfo, !verify.isEmpty {
                        HStack(spacing: 5) {
                            Text(verify)
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                            Image(systemName: "checkmark.seal.fill")
                                .font(.caption)
                                .foregroundStyle(.blue)
                        }
                    } else if profile?.isVerified == true {
                        HStack(spacing: 5) {
                            Text(isServiceAccount ? AppLanguage.text("微信认证服务号") : AppLanguage.text("微信认证公众号"))
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                            Image(systemName: "checkmark.seal.fill")
                                .font(.caption)
                                .foregroundStyle(.blue)
                        }
                    }

                    if let region = resolvedRegion {
                        Text(region)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                Spacer(minLength: 0)
            }

            if let sig = resolvedSignature {
                Text(sig)
                    .font(.subheadline)
                    .foregroundStyle(.primary.opacity(0.9))
                    .lineSpacing(3)
            }

            if let statsLine = friendAndOriginalStatsLine {
                Text(statsLine)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            HStack(spacing: 12) {
                let subscribed = followOverride ?? profile?.isSubscribed ?? (store != nil)
                Button {
                    if subscribed {
                        showUnfollowConfirm = true
                    } else {
                        Task { await toggleFollow(true) }
                    }
                } label: {
                    HStack(spacing: 6) {
                        if followBusy {
                            ProgressView().scaleEffect(0.75)
                        }
                        Text(
                            subscribed
                                ? (isServiceAccount ? AppLanguage.text("已关注服务号") : AppLanguage.text("已关注公众号"))
                                : (isServiceAccount ? AppLanguage.text("关注服务号") : AppLanguage.text("关注公众号"))
                        )
                    }
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(subscribed ? Color.primary : Color.white)
                    .frame(maxWidth: .infinity, minHeight: 38)
                    .background(
                        subscribed ? Color(.tertiarySystemFill) : Color.green,
                        in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                    )
                }
                .buttonStyle(.plain)
                .disabled(followBusy)

                if let store {
                    NavigationLink {
                        Conversation(chat: bizChat, store: store, native: workspace)
                    } label: {
                        Text(AppLanguage.text("私信"))
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(.primary)
                            .frame(maxWidth: .infinity, minHeight: 38)
                            .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.top, 2)
        }
    }

    private var friendAndOriginalStatsLine: String? {
        var parts: [String] = []
        if let fstr = profile?.friendSubscribeStr, !fstr.isEmpty {
            parts.append(fstr)
        } else if let fcnt = profile?.friendSubscribeCount, fcnt > 0 {
            parts.append("\(fcnt)个朋友关注")
        }
        if let ostr = profile?.originalContentStr, !ostr.isEmpty {
            parts.append(ostr)
        } else if let ocnt = profile?.originalArticleCount, ocnt > 0 {
            parts.append("原创 \(ocnt) 篇")
        }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    @ViewBuilder
    private var profileAvatar: some View {
        if let urlStr = profile?.brandIconUrl, let url = URL(string: urlStr) {
            AsyncImage(url: url) { phase in
                if case .success(let img) = phase {
                    img.resizable().scaledToFill()
                } else {
                    fallbackCircleAvatar
                }
            }
            .frame(width: 64, height: 64)
            .clipShape(Circle())
        } else {
            fallbackCircleAvatar
        }
    }

    @ViewBuilder
    private var fallbackCircleAvatar: some View {
        if let store {
            Avatar(chat: bizChat, size: 64, store: store, workspace: workspace)
                .clipShape(Circle())
        } else {
            Image(systemName: "building.2.crop.circle.fill")
                .font(.system(size: 56))
                .foregroundStyle(.blue)
        }
    }

    private var tabBarSection: some View {
        HStack(spacing: 24) {
            tabButton(title: AppLanguage.text("全部"), tag: 0)
            tabButton(title: AppLanguage.text("贴图"), tag: 1)
            tabButton(title: AppLanguage.text("文章"), tag: 2)
            if hasServiceTab {
                tabButton(title: AppLanguage.text("服务"), tag: 3, showMenuIcon: true)
            }
            Spacer()
        }
        .padding(.top, 4)
    }

    private func tabButton(title: String, tag: Int, showMenuIcon: Bool = false) -> some View {
        let active = selectedTab == tag
        return Button {
            if tag == 3 {
                showServicesSheet = true
            } else {
                selectedTab = tag
            }
        } label: {
            VStack(spacing: 6) {
                HStack(spacing: 4) {
                    Text(title)
                        .font(.subheadline.weight(active ? .semibold : .regular))
                        .foregroundStyle(active ? .primary : .secondary)
                    if showMenuIcon {
                        Image(systemName: "line.3.horizontal")
                            .font(.caption2)
                            .foregroundStyle(active ? .primary : .secondary)
                    }
                }
                Rectangle()
                    .fill(active ? Color.primary : Color.clear)
                    .frame(height: 2)
            }
            .fixedSize()
        }
        .buttonStyle(.plain)
    }

    private var filteredArticles: [BizArticlePayload] {
        switch selectedTab {
        case 1:
            return articles.filter { ($0.itemShowType ?? 0) == 8 }
        case 2:
            return articles.filter { ($0.itemShowType ?? 0) != 8 }
        default:
            return articles
        }
    }

    private var groupedArticles: [PushGroup] {
        var groups: [PushGroup] = []
        var indexMap: [String: Int] = [:]
        for art in filteredArticles {
            let key = (art.groupId ?? 0) != 0 ? "g-\(art.groupId!)" : "t-\(art.createTime / 60)"
            if let idx = indexMap[key] {
                let existing = groups[idx]
                groups[idx] = PushGroup(id: existing.id, createTime: existing.createTime, items: existing.items + [art])
            } else {
                indexMap[key] = groups.count
                groups.append(PushGroup(id: key, createTime: art.createTime, items: [art]))
            }
        }
        return groups
    }

    @ViewBuilder
    private var feedSection: some View {
        if loading && articles.isEmpty {
            HStack {
                Spacer()
                ProgressView(AppLanguage.text("正在加载主页内容…"))
                Spacer()
            }
            .padding(.vertical, 36)
        } else if groupedArticles.isEmpty {
            let connected = workspace?.phase == .connected
            Text(errorMessage ?? AppLanguage.text(connected ? "暂无可展示的内容" : "连接微信账号后可加载历史内容。"))
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.vertical, 36)
                .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        } else {
            LazyVStack(spacing: 14) {
                ForEach(groupedArticles) { group in
                    pushGroupCard(group)
                }
                if profile?.hasMore == true, let offset = profile?.nextOffsetBase64 {
                    Button {
                        Task { await load(offsetBase64: offset) }
                    } label: {
                        HStack {
                            Spacer()
                            if loading { ProgressView().padding(.trailing, 6) }
                            Text(AppLanguage.text("加载更多"))
                                .font(.subheadline.weight(.medium))
                            Spacer()
                        }
                        .padding(.vertical, 12)
                        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .disabled(loading)
                }
            }
        }
    }

    private func pushGroupCard(_ group: PushGroup) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            if group.createTime > 0 {
                Text(formatPushDate(group.createTime))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 10)
            }

            if let first = group.items.first {
                heroArticleRow(first)
                ForEach(Array(group.items.dropFirst())) { art in
                    Divider()
                        .padding(.horizontal, 14)
                    compactArticleRow(art)
                }
            }
        }
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    private func heroArticleRow(_ art: BizArticlePayload) -> some View {
        Button {
            if let url = URL(string: art.contentUrl) {
                selectedURL = url
            }
        } label: {
            if let cover = art.coverUrl, let url = URL(string: cover) {
                ZStack(alignment: .bottomLeading) {
                    AsyncImage(url: url) { phase in
                        switch phase {
                        case .success(let image):
                            image.resizable().scaledToFill()
                        default:
                            Rectangle().fill(Color(.tertiarySystemFill))
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .frame(height: 176)
                    .clipped()

                    LinearGradient(
                        colors: [.clear, .black.opacity(0.45), .black.opacity(0.82)],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .frame(height: 110)

                    VStack(alignment: .leading, spacing: 6) {
                        Text(art.title)
                            .font(.headline)
                            .foregroundStyle(.white)
                            .lineLimit(2)
                            .multilineTextAlignment(.leading)

                        if let stats = articleStatsText(art) {
                            Text(stats)
                                .font(.caption)
                                .foregroundStyle(.white.opacity(0.85))
                        }
                    }
                    .padding(14)
                }
            } else {
                VStack(alignment: .leading, spacing: 6) {
                    Text(art.title)
                        .font(.headline)
                        .foregroundStyle(.primary)
                        .lineLimit(2)
                        .multilineTextAlignment(.leading)
                    if let stats = articleStatsText(art) ?? (!art.digest.isEmpty ? art.digest : nil) {
                        Text(stats)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
                .padding(14)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .buttonStyle(.plain)
    }

    private func compactArticleRow(_ art: BizArticlePayload) -> some View {
        Button {
            if let url = URL(string: art.contentUrl) {
                selectedURL = url
            }
        } label: {
            HStack(alignment: .top, spacing: 12) {
                VStack(alignment: .leading, spacing: 6) {
                    Text(art.title)
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.primary)
                        .lineLimit(2)
                        .multilineTextAlignment(.leading)

                    if let stats = articleStatsText(art) ?? (!art.digest.isEmpty ? art.digest : nil) {
                        Text(stats)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
                Spacer(minLength: 8)
                if let thumbStr = art.coverUrlSquare ?? art.coverUrl, let url = URL(string: thumbStr) {
                    AsyncImage(url: url) { phase in
                        switch phase {
                        case .success(let image):
                            image.resizable().scaledToFill()
                        default:
                            RoundedRectangle(cornerRadius: 6, style: .continuous)
                                .fill(Color(.tertiarySystemFill))
                        }
                    }
                    .frame(width: 58, height: 58)
                    .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 12)
        }
        .buttonStyle(.plain)
    }

    private var serviceTabSection: some View {
        VStack(spacing: 12) {
            if bizUsername == "gh_43f2581f6fd6" {
                NavigationLink {
                    CardAndWeRunPanel(store: store, workspace: workspace)
                } label: {
                    HStack {
                        Label(AppLanguage.text("打开微信运动排行榜"), systemImage: "figure.walk")
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(.teal)
                        Spacer()
                        Image(systemName: "chevron.right")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .padding(14)
                    .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
            }

            if !resolvedMenuButtons.isEmpty {
                VStack(spacing: 0) {
                    ForEach(Array(resolvedMenuButtons.enumerated()), id: \.element.id) { idx, btn in
                        if idx > 0 { Divider().padding(.horizontal, 14) }
                        if btn.subButtons.isEmpty {
                            Button {
                                triggerMenuButton(btn)
                            } label: {
                                HStack {
                                    Text(btn.name)
                                        .font(.subheadline)
                                        .foregroundStyle(.primary)
                                    Spacer()
                                    Image(systemName: "chevron.right")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                                .padding(14)
                            }
                            .buttonStyle(.plain)
                        } else {
                            DisclosureGroup {
                                ForEach(btn.subButtons) { sub in
                                    Button {
                                        triggerMenuButton(sub)
                                    } label: {
                                        HStack {
                                            Text(sub.name)
                                                .font(.subheadline)
                                                .foregroundStyle(.primary)
                                            Spacer()
                                        }
                                        .padding(.vertical, 8)
                                    }
                                    .buttonStyle(.plain)
                                }
                            } label: {
                                Text(btn.name)
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(.primary)
                            }
                            .padding(14)
                        }
                    }
                }
                .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            }
        }
    }

    private func triggerMenuButton(_ button: BizMenuButtonPayload) {
        let lowerNative = (button.nativeUrl ?? "").lowercased()
        let lowerEcsNative = (button.ecsNativeUri ?? "").lowercased()
        if lowerNative.contains("devicerankview")
            || lowerNative.contains("rankmyhomepage")
            || lowerEcsNative.contains("devicerankview")
            || lowerEcsNative.contains("rankmyhomepage") {
            showWeRunPanel = true
            return
        }
        if let launch = button.resolvedMiniProgramLaunch(
            bizUsername: bizUsername,
            accountUsername: store?.snapshot.account,
            accountDisplayName: workspace?.accountDisplayName
        ) {
            miniProgramToOpen = launch
            return
        }
        if let url = button.resolvedFallbackWebURL {
            selectedURL = url
            return
        }
        if button.buttonType == 5 {
            serviceNotice = AppLanguage.text("未能从菜单配置解析到小程序信息（\(button.name)）。")
            return
        }
        guard let workspace, workspace.phase == .connected else {
            serviceNotice = AppLanguage.text("连接微信账号后可触发该服务菜单。")
            return
        }
        Task {
            switch await workspace.callMobileFeature("biz_menu_click", params: [
                "biz_username": bizUsername,
                "button_id": button.id,
                "key": button.key,
                "click_type": 1,
            ]) {
            case .success:
                serviceNotice = AppLanguage.text("已触发「\(button.name)」")
            case .failure(let err):
                serviceNotice = err.message
            }
        }
    }

    private func articleStatsText(_ art: BizArticlePayload) -> String? {
        let r = art.readNum ?? 0
        let l = art.likeNum ?? 0
        if r == 0 && l == 0 { return nil }
        var parts: [String] = []
        if r > 0 { parts.append("阅读 \(formatWeChatCount(r))") }
        if l > 0 { parts.append("赞 \(formatWeChatCount(l))") }
        return parts.joined(separator: "  ")
    }

    private func formatWeChatCount(_ n: UInt32) -> String {
        if n >= 100_000 { return "10万+" }
        if n >= 10_000 {
            let val = Double(n) / 10_000.0
            let s = String(format: "%.1f", val)
            return s.hasSuffix(".0") ? "\(s.dropLast(2))万" : "\(s)万"
        }
        return "\(n)"
    }

    private func formatPushDate(_ ts: UInt32) -> String {
        let date = Date(timeIntervalSince1970: TimeInterval(ts))
        let cal = Calendar.current
        if cal.isDateInToday(date) { return AppLanguage.text("今天") }
        if cal.isDateInYesterday(date) { return AppLanguage.text("昨天") }
        if let days = cal.dateComponents([.day], from: date, to: Date()).day, days < 7 {
            let fmt = DateFormatter()
            fmt.locale = Locale(identifier: "zh_CN")
            fmt.dateFormat = "EEEE"
            return fmt.string(from: date)
        }
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "zh_CN")
        fmt.dateFormat = cal.isDate(date, equalTo: Date(), toGranularity: .year) ? "M月d日" : "yyyy年M月d日"
        return fmt.string(from: date)
    }

    private func load(offsetBase64: String?) async {
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可加载公众号历史文章。")
            return
        }
        loading = true
        errorMessage = nil
        var params: [String: Any] = ["biz_username": bizUsername, "page_size": 10]
        if let offsetBase64 { params["offset_base64"] = offsetBase64 }
        let res = await workspace.callMobileFeature("biz_profile_v2", params: params)
        loading = false
        switch res {
        case .success(let reply):
            if let p = reply.bizProfile {
                if offsetBase64 == nil {
                    profile = p
                    articles = p.articles
                    store?.applyBusinessFollowStatus(bizUsername, subscribed: p.isSubscribed)
                } else {
                    if let existing = profile {
                        profile = BizProfilePayload(
                            username: existing.username,
                            nickname: existing.nickname ?? p.nickname,
                            brandIconUrl: existing.brandIconUrl ?? p.brandIconUrl,
                            serviceType: existing.serviceType ?? p.serviceType,
                            originalArticleCount: existing.originalArticleCount,
                            friendSubscribeCount: existing.friendSubscribeCount,
                            originalContentStr: existing.originalContentStr ?? p.originalContentStr,
                            friendSubscribeStr: existing.friendSubscribeStr ?? p.friendSubscribeStr,
                            signature: existing.signature ?? p.signature,
                            verifyInfo: existing.verifyInfo ?? p.verifyInfo,
                            isVerified: existing.isVerified ?? p.isVerified,
                            region: existing.region ?? p.region,
                            isSubscribed: existing.isSubscribed,
                            articles: articles + p.articles,
                            menuButtons: existing.menuButtons ?? p.menuButtons,
                            nextOffsetBase64: p.nextOffsetBase64,
                            hasMore: p.hasMore
                        )
                    } else {
                        profile = p
                    }
                    articles.append(contentsOf: p.articles)
                }
            }
        case .failure(let err):
            errorMessage = err.message
        }
    }

    private func toggleFollow(_ follow: Bool) async {
        guard let workspace, workspace.phase == .connected else {
            serviceNotice = AppLanguage.text("连接微信账号后可关注或取消关注。")
            return
        }
        followBusy = true
        let res = await workspace.callMobileFeature("biz_follow", params: [
            "biz_username": bizUsername,
            "follow": follow,
        ])
        followBusy = false
        switch res {
        case .success(let reply):
            let now = reply.bizFollow?.isSubscribed ?? follow
            followOverride = now
            store?.applyBusinessFollowStatus(bizUsername, subscribed: now)
            serviceNotice = now ? AppLanguage.text("已关注") : AppLanguage.text("已取消关注")
            await load(offsetBase64: nil)
            followOverride = now
            await workspace.refreshDirectory()
        case .failure(let err):
            serviceNotice = err.message
        }
    }
}

private struct ServiceFuwuFlowLayout: Layout {
    var spacing: CGFloat = 10
    var rowSpacing: CGFloat = 10

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let maxWidth = proposal.width ?? .infinity
        var x: CGFloat = 0
        var y: CGFloat = 0
        var rowHeight: CGFloat = 0
        for subview in subviews {
            let size = subview.sizeThatFits(.unspecified)
            if x > 0 && x + size.width > maxWidth {
                x = 0
                y += rowHeight + rowSpacing
                rowHeight = 0
            }
            rowHeight = max(rowHeight, size.height)
            x += size.width + spacing
        }
        return CGSize(width: proposal.width ?? x, height: y + rowHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX
        var y = bounds.minY
        var rowHeight: CGFloat = 0
        for subview in subviews {
            let size = subview.sizeThatFits(.unspecified)
            if x > bounds.minX && x + size.width > bounds.maxX {
                x = bounds.minX
                y += rowHeight + rowSpacing
                rowHeight = 0
            }
            subview.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            rowHeight = max(rowHeight, size.height)
            x += size.width + spacing
        }
    }
}

@MainActor
private struct ServiceAccountFuwuSheet: View {
    let bizUsername: String
    let menuButtons: [BizMenuButtonPayload]
    let store: DemoStore?
    let workspace: NativeWorkspace?
    let onSelectButton: (BizMenuButtonPayload) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                ZStack {
                    HStack {
                        Button {
                            dismiss()
                        } label: {
                            Image(systemName: "chevron.down")
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(.primary)
                                .frame(width: 32, height: 32)
                                .background(Color(.tertiarySystemFill), in: Circle())
                        }
                        .buttonStyle(.plain)
                        Spacer()
                    }
                    Text(AppLanguage.text("服务号提供的服务"))
                        .font(.headline)
                        .foregroundStyle(.primary)
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 14)

                Divider()

                ScrollView {
                    VStack(alignment: .leading, spacing: 18) {
                        if bizUsername == "gh_43f2581f6fd6" {
                            VStack(alignment: .leading, spacing: 10) {
                                Text(AppLanguage.text("快捷服务"))
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(.secondary)
                                NavigationLink {
                                    CardAndWeRunPanel(store: store, workspace: workspace)
                                } label: {
                                    HStack(spacing: 6) {
                                        Text(AppLanguage.text("微信运动排行榜"))
                                        Image(systemName: "figure.walk")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    .font(.subheadline)
                                    .foregroundStyle(.primary)
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 9)
                                    .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                                }
                                .buttonStyle(.plain)
                            }
                            Divider()
                        }

                        ForEach(Array(menuButtons.enumerated()), id: \.offset) { idx, group in
                            if idx > 0 {
                                Divider()
                            }
                            VStack(alignment: .leading, spacing: 12) {
                                Text(group.name)
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(.secondary)

                                let items = group.subButtons.isEmpty ? [group] : group.subButtons
                                ServiceFuwuFlowLayout(spacing: 10, rowSpacing: 10) {
                                    ForEach(Array(items.enumerated()), id: \.offset) { _, item in
                                        Button {
                                            onSelectButton(item)
                                        } label: {
                                            HStack(spacing: 6) {
                                                Text(item.name)
                                                    .font(.subheadline)
                                                    .foregroundStyle(.primary)
                                                    .lineLimit(1)
                                                if let iconName = iconSystemName(for: item) {
                                                    Image(systemName: iconName)
                                                        .font(.caption2)
                                                        .foregroundStyle(.secondary)
                                                }
                                            }
                                            .padding(.horizontal, 13)
                                            .padding(.vertical, 9)
                                            .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                        }
                    }
                    .padding(16)
                }
            }
            .background(Color(.systemGroupedBackground))
        }
    }

    private func iconSystemName(for item: BizMenuButtonPayload) -> String? {
        switch item.showIconType ?? 0 {
        case 1: return "link"
        case 2: return "circle.grid.2x2"
        case 3: return "doc.plaintext"
        case 4: return "bubble.left"
        case 5: return "qrcode.viewfinder"
        case 6, 7: return "bag"
        case 9: return "person"
        default:
            if item.value.hasPrefix("http://") || item.value.hasPrefix("https://") ||
                (item.nativeUrl?.hasPrefix("http") == true) {
                return "link"
            }
            if item.actType == 1 {
                return "bubble.left"
            }
            return nil
        }
    }
}

private enum WeChatSearchVertical: String, CaseIterable, Identifiable {
    case all
    case moments
    case articles
    case officialAccounts
    case serviceAccounts
    case weapp
    case channels
    case music
    case audio
    case sticker
    case service
    case wiki
    case qa
    case news
    case shop
    case novel
    case web

    var id: String { rawValue }

    var title: String {
        switch self {
        case .all: return AppLanguage.text("综合")
        case .moments: return AppLanguage.text("朋友圈")
        case .articles: return AppLanguage.text("文章")
        case .officialAccounts: return AppLanguage.text("公众号")
        case .serviceAccounts: return AppLanguage.text("服务号")
        case .weapp: return AppLanguage.text("小程序")
        case .channels: return AppLanguage.text("视频号")
        case .music: return AppLanguage.text("音乐")
        case .audio: return AppLanguage.text("听一听")
        case .sticker: return AppLanguage.text("表情")
        case .service: return AppLanguage.text("服务")
        case .wiki: return AppLanguage.text("百科")
        case .qa: return AppLanguage.text("问答")
        case .news: return AppLanguage.text("资讯")
        case .shop: return AppLanguage.text("商品")
        case .novel: return AppLanguage.text("读书")
        case .web: return AppLanguage.text("网页")
        }
    }

    var placeholder: String {
        switch self {
        case .all: return AppLanguage.text("搜索文章、公众号、小程序、视频号…")
        case .moments: return AppLanguage.text("搜索朋友圈")
        case .articles: return AppLanguage.text("搜索文章")
        case .officialAccounts: return AppLanguage.text("搜索公众号")
        case .serviceAccounts: return AppLanguage.text("搜索服务号")
        case .weapp: return AppLanguage.text("搜索小程序")
        case .channels: return AppLanguage.text("搜索视频号")
        case .music: return AppLanguage.text("搜索音乐、歌手")
        case .audio: return AppLanguage.text("搜索音频、播客")
        case .sticker: return AppLanguage.text("搜索表情")
        case .service: return AppLanguage.text("搜索服务")
        case .wiki: return AppLanguage.text("搜索百科")
        case .qa: return AppLanguage.text("搜索问答")
        case .news: return AppLanguage.text("搜索热点资讯")
        case .shop: return AppLanguage.text("搜索商品")
        case .novel: return AppLanguage.text("搜索读书、小说")
        case .web: return AppLanguage.text("搜索网页")
        }
    }

    var systemImage: String {
        switch self {
        case .all: return "magnifyingglass"
        case .moments: return "camera.aperture"
        case .articles: return "doc.text"
        case .officialAccounts: return "newspaper"
        case .serviceAccounts: return "megaphone"
        case .weapp: return "app.dashed"
        case .channels: return "play.rectangle"
        case .music: return "music.note"
        case .audio: return "headphones"
        case .sticker: return "face.smiling"
        case .service: return "wrench.and.screwdriver"
        case .wiki: return "book.closed"
        case .qa: return "questionmark.bubble"
        case .news: return "flame"
        case .shop: return "bag"
        case .novel: return "books.vertical"
        case .web: return "globe"
        }
    }

    var accentColor: Color {
        switch self {
        case .all, .articles: return Color(red: 0.03, green: 0.76, blue: 0.38)
        case .moments: return Color(red: 0.34, green: 0.42, blue: 0.58)
        case .officialAccounts, .serviceAccounts: return .blue
        case .weapp: return .purple
        case .channels, .shop, .news: return .orange
        case .music, .audio: return .pink
        case .sticker: return .yellow
        case .service, .wiki: return .teal
        case .qa: return .indigo
        case .novel: return .brown
        case .web: return .cyan
        }
    }

    /// Verticals featured in the WeChat 8.0.81 "搜索指定内容" landing grid.
    static let specifyGridItems: [WeChatSearchVertical] = [
        .moments, .articles, .officialAccounts,
        .weapp, .channels, .serviceAccounts,
        .music, .audio, .sticker,
        .service, .wiki, .qa,
        .news, .shop, .novel,
    ]
}

private enum SearchActiveSheet: Identifiable {
    case web(URL)
    case miniProgram(MiniProgramLaunchInfo)
    case finderVideo(FinderFeedPayload)
    case finderCreator(username: String)
    case sticker(GlobalSearchResultPayload)
    case tingPlayer

    var id: String {
        switch self {
        case .web(let url): return "web:\(url.absoluteString)"
        case .miniProgram(let info): return "mp:\(info.id)"
        case .finderVideo(let feed): return "finder:\(feed.id)"
        case .finderCreator(let u): return "creator:\(u)"
        case .sticker(let item): return "sticker:\(item.id)"
        case .tingPlayer: return "tingPlayer"
        }
    }
}

@MainActor
struct GlobalWebSearchPanel: View {
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil

    @State private var query = ""
    @State private var selectedVertical: WeChatSearchVertical = .all
    @State private var scopedVertical: WeChatSearchVertical? = nil
    @State private var results: [GlobalSearchResultPayload] = []
    @State private var suggestions: [String] = []
    @State private var relatedQueries: [String] = []
    @State private var hotWords: [String] = []
    @State private var history: [String] = []
    @State private var historyExpanded = false
    @State private var nextOffset: UInt32 = 0
    @State private var hasMore = false
    @State private var searching = false
    @State private var loadingMore = false
    @State private var loadingGuide = false
    @State private var hasSubmitted = false
    @State private var errorMessage: String?
    @State private var activeSheet: SearchActiveSheet?
    @State private var weappInfoNotice: GlobalSearchResultPayload?
    @State private var suggestTask: Task<Void, Never>? = nil
    @FocusState private var searchFocused: Bool
    @StateObject private var tingPlayer = TingAudioPlayerController()

    private static let historyKey = "xiaomei.websearch.history.v1"
    private let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)
    private let wechatLinkBlue = Color(red: 0.34, green: 0.42, blue: 0.58)

    var body: some View {
        VStack(spacing: 0) {
            weChatSearchBar
            if hasSubmitted {
                verticalTabBar
                Divider()
            }
            contentArea
                .scrollDismissesKeyboard(.interactively)
            if let currentTrack = tingPlayer.currentTrack {
                TingMiniPlayerBar(player: tingPlayer, track: currentTrack, workspace: workspace)
            }
        }
        .background(Color(.systemGroupedBackground))
        .onChange(of: query) { _, newVal in
            let trimmed = newVal.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty {
                suggestTask?.cancel()
                hasSubmitted = false
                results = []
                suggestions = []
                relatedQueries = []
                errorMessage = nil
                return
            }
            if hasSubmitted {
                hasSubmitted = false
            }
            scheduleSuggest(query: trimmed)
        }
        .onChange(of: selectedVertical) { _, newVertical in
            if scopedVertical != nil && scopedVertical != newVertical && newVertical != .all {
                scopedVertical = newVertical
            }
            let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
            if hasSubmitted && !trimmed.isEmpty {
                Task { await search(offset: 0) }
            }
        }
        .onChange(of: tingPlayer.showFullPlayer) { _, show in
            if show {
                activeSheet = .tingPlayer
            } else if case .tingPlayer = activeSheet {
                activeSheet = nil
            }
        }
        .task {
            loadHistory()
            await loadGuide()
        }
        .navigationTitle(AppLanguage.text("搜一搜"))
        .navigationBarTitleDisplayMode(.inline)
        .sheet(item: $activeSheet, onDismiss: {
            if tingPlayer.showFullPlayer {
                tingPlayer.showFullPlayer = false
            }
        }) { sheet in
            switch sheet {
            case .web(let url):
                WeChatWebViewerSheet(initialURL: url, workspace: workspace)
            case .miniProgram(let launch):
                MiniProgramLaunchSheet(launch: launch, workspace: workspace) { fallbackURL in
                    activeSheet = .web(fallbackURL)
                }
            case .finderVideo(let feed):
                FinderVideoDetailSheet(
                    feed: feed,
                    workspace: workspace,
                    initialLiked: false,
                    initialFaved: false,
                    onLikeChanged: { _ in },
                    onFavChanged: { _ in }
                )
            case .finderCreator(let username):
                FinderCreatorProfileSheet(username: username, workspace: workspace)
            case .sticker(let item):
                SearchStickerPreviewSheet(item: item)
            case .tingPlayer:
                TingFullPlayerSheet(player: tingPlayer, workspace: workspace)
            }
        }
        .alert(
            AppLanguage.text("小程序信息"),
            isPresented: Binding(
                get: { weappInfoNotice != nil },
                set: { if !$0 { weappInfoNotice = nil } }
            )
        ) {
            if let item = weappInfoNotice, let id = item.weappAppId ?? item.weappUsername {
                Button(AppLanguage.text("复制小程序 ID")) {
                    UIPasteboard.general.string = id
                }
            }
            Button(AppLanguage.text("好"), role: .cancel) { weappInfoNotice = nil }
        } message: {
            if let item = weappInfoNotice {
                Text("\(item.title)\nID: \(item.weappAppId ?? item.weappUsername ?? "")\n\(item.weappPath ?? "")")
            }
        }
    }

    private var weChatSearchBar: some View {
        HStack(spacing: 8) {
            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.secondary)

                if let scoped = scopedVertical {
                    HStack(spacing: 4) {
                        Text(scoped.title)
                            .font(.caption.weight(.semibold))
                        Button {
                            scopedVertical = nil
                            selectedVertical = .all
                        } label: {
                            Image(systemName: "xmark")
                                .font(.system(size: 9, weight: .bold))
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(scoped.accentColor.opacity(0.14), in: Capsule())
                    .foregroundStyle(scoped.accentColor)
                }

                TextField((scopedVertical ?? selectedVertical).placeholder, text: $query)
                    .textFieldStyle(.plain)
                    .font(.subheadline)
                    .submitLabel(.search)
                    .focused($searchFocused)
                    .onSubmit {
                        Task { await search(offset: 0) }
                    }

                if !query.isEmpty {
                    Button {
                        query = ""
                        hasSubmitted = false
                        results = []
                        suggestions = []
                        relatedQueries = []
                        errorMessage = nil
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .font(.subheadline)
                            .foregroundStyle(.tertiary)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))

            if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Button {
                    searchFocused = false
                    Task { await search(offset: 0) }
                } label: {
                    Text(AppLanguage.text("搜索"))
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(wechatGreen)
                }
                .buttonStyle(.plain)
            } else if scopedVertical != nil {
                Button {
                    scopedVertical = nil
                    selectedVertical = .all
                    searchFocused = false
                } label: {
                    Text(AppLanguage.text("取消"))
                        .font(.subheadline)
                        .foregroundStyle(wechatLinkBlue)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
        .background(Color(.systemGroupedBackground))
    }

    private var verticalTabBar: some View {
        ScrollViewReader { proxy in
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 18) {
                    ForEach(WeChatSearchVertical.allCases) { v in
                        let selected = selectedVertical == v
                        Button {
                            selectedVertical = v
                            scopedVertical = (v == .all) ? nil : v
                        } label: {
                            VStack(spacing: 6) {
                                Text(v.title)
                                    .font(.subheadline.weight(selected ? .semibold : .regular))
                                    .foregroundStyle(selected ? wechatGreen : .primary)
                                Capsule()
                                    .fill(selected ? wechatGreen : .clear)
                                    .frame(width: 22, height: 2.5)
                            }
                            .padding(.top, 6)
                        }
                        .buttonStyle(.plain)
                        .id(v.id)
                    }
                }
                .padding(.horizontal, 16)
            }
            .onChange(of: selectedVertical) { _, target in
                withAnimation(.easeInOut(duration: 0.2)) {
                    proxy.scrollTo(target.id, anchor: .center)
                }
            }
        }
        .background(Color(.secondarySystemGroupedBackground))
    }

    @ViewBuilder
    private var contentArea: some View {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty && !hasSubmitted {
            landingGuideScrollView
        } else if !hasSubmitted {
            suggestionListView(trimmed: trimmed)
        } else {
            resultsListView
        }
    }

    private var landingGuideScrollView: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                if let scoped = scopedVertical {
                    HStack(spacing: 10) {
                        Image(systemName: scoped.systemImage)
                            .font(.title3)
                            .foregroundStyle(scoped.accentColor)
                            .frame(width: 38, height: 38)
                            .background(scoped.accentColor.opacity(0.12), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        VStack(alignment: .leading, spacing: 2) {
                            Text("\(AppLanguage.text("正在搜索"))\(scoped.title)")
                                .font(.headline)
                            Text(scoped.placeholder)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                    }
                    .padding()
                    .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                } else {
                    VStack(spacing: 8) {
                        HStack(spacing: 8) {
                            Image(systemName: "sparkle.magnifyingglass")
                                .font(.title2.weight(.semibold))
                                .foregroundStyle(wechatGreen)
                            Text(AppLanguage.text("微信搜一搜"))
                                .font(.title3.weight(.semibold))
                        }
                        Text(AppLanguage.text("搜索指定内容"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 8)

                    LazyVGrid(
                        columns: [
                            GridItem(.flexible(), spacing: 10),
                            GridItem(.flexible(), spacing: 10),
                            GridItem(.flexible(), spacing: 10),
                        ],
                        spacing: 12
                    ) {
                        ForEach(WeChatSearchVertical.specifyGridItems) { v in
                            Button {
                                scopedVertical = v
                                selectedVertical = v
                                searchFocused = true
                            } label: {
                                HStack(spacing: 6) {
                                    Image(systemName: v.systemImage)
                                        .font(.caption.weight(.medium))
                                        .foregroundStyle(v.accentColor)
                                        .frame(width: 18)
                                    Text(v.title)
                                        .font(.subheadline)
                                        .foregroundStyle(wechatLinkBlue)
                                        .lineLimit(1)
                                }
                                .frame(maxWidth: .infinity, minHeight: 36)
                                .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }

                if !history.isEmpty {
                    VStack(alignment: .leading, spacing: 10) {
                        HStack {
                            Text(AppLanguage.text("最近搜索"))
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(.secondary)
                            Spacer()
                            Button(AppLanguage.text("清空")) {
                                history = []
                                UserDefaults.standard.removeObject(forKey: Self.historyKey)
                            }
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        }

                        let visibleHistory = historyExpanded ? history : Array(history.prefix(6))
                        LazyVStack(spacing: 0) {
                            ForEach(visibleHistory, id: \.self) { term in
                                HStack(spacing: 10) {
                                    Button {
                                        submitQuery(term)
                                    } label: {
                                        HStack(spacing: 10) {
                                            Image(systemName: "clock")
                                                .font(.caption)
                                                .foregroundStyle(.secondary)
                                            Text(term)
                                                .font(.subheadline)
                                                .foregroundStyle(.primary)
                                                .lineLimit(1)
                                            Spacer()
                                        }
                                        .contentShape(Rectangle())
                                    }
                                    .buttonStyle(.plain)

                                    Button {
                                        removeHistoryTerm(term)
                                    } label: {
                                        Image(systemName: "xmark")
                                            .font(.caption2)
                                            .foregroundStyle(.tertiary)
                                            .padding(6)
                                    }
                                    .buttonStyle(.plain)
                                }
                                .padding(.horizontal, 12)
                                .padding(.vertical, 10)
                                if term != visibleHistory.last {
                                    Divider().padding(.leading, 34)
                                }
                            }
                        }
                        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))

                        if history.count > 6 {
                            Button {
                                historyExpanded.toggle()
                            } label: {
                                Text(historyExpanded ? AppLanguage.text("收起部分历史") : AppLanguage.text("查看全部历史"))
                                    .font(.caption)
                                    .foregroundStyle(wechatLinkBlue)
                                    .frame(maxWidth: .infinity)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }

                VStack(alignment: .leading, spacing: 10) {
                    HStack {
                        Text(AppLanguage.text("搜索发现"))
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(.secondary)
                        Spacer()
                        if loadingGuide {
                            ProgressView().controlSize(.small)
                        } else {
                            Button {
                                Task { await loadGuide() }
                            } label: {
                                HStack(spacing: 4) {
                                    Image(systemName: "arrow.clockwise")
                                    Text(AppLanguage.text("换一换"))
                                }
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            }
                            .buttonStyle(.plain)
                        }
                    }

                    if !hotWords.isEmpty {
                        LazyVGrid(
                            columns: [
                                GridItem(.flexible(), spacing: 10),
                                GridItem(.flexible(), spacing: 10),
                            ],
                            spacing: 10
                        ) {
                            ForEach(Array(hotWords.enumerated()), id: \.offset) { idx, word in
                                Button {
                                    submitQuery(word)
                                } label: {
                                    HStack(spacing: 8) {
                                        if idx < 3 {
                                            Text("\(idx + 1)")
                                                .font(.caption2.bold())
                                                .foregroundStyle(.white)
                                                .frame(width: 18, height: 18)
                                                .background(
                                                    idx == 0 ? Color.red : (idx == 1 ? Color.orange : Color.yellow.opacity(0.85)),
                                                    in: RoundedRectangle(cornerRadius: 5, style: .continuous)
                                                )
                                        } else {
                                            Circle()
                                                .fill(Color.secondary.opacity(0.35))
                                                .frame(width: 5, height: 5)
                                                .padding(.horizontal, 6)
                                        }
                                        Text(word)
                                            .font(.subheadline)
                                            .foregroundStyle(.primary)
                                            .lineLimit(1)
                                        Spacer(minLength: 0)
                                    }
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 10)
                                    .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    } else if !loadingGuide {
                        Text(AppLanguage.text("输入关键词即可全网搜一搜公众号、文章、视频号、小程序与音乐"))
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 24)
        }
    }

    private func suggestionListView(trimmed: String) -> some View {
        List {
            Section {
                Button {
                    submitQuery(trimmed)
                } label: {
                    HStack(spacing: 10) {
                        Image(systemName: "magnifyingglass")
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(wechatGreen)
                        Text(AppLanguage.text("搜一搜 "))
                            .foregroundStyle(.primary)
                            + Text(trimmed)
                            .foregroundStyle(wechatGreen)
                            .fontWeight(.semibold)
                    }
                }
                .buttonStyle(.plain)
            }

            if !suggestions.isEmpty {
                Section(AppLanguage.text("搜索建议")) {
                    ForEach(suggestions, id: \.self) { sug in
                        Button {
                            submitQuery(sug)
                        } label: {
                            HStack(spacing: 10) {
                                Image(systemName: "magnifyingglass")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                Text(highlightedKeyword(sug, keyword: trimmed, color: wechatGreen))
                                    .font(.subheadline)
                                Spacer()
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            if !results.isEmpty {
                Section(AppLanguage.text("直达结果")) {
                    ForEach(results) { item in
                        resultRow(item)
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
    }

    private var resultsListView: some View {
        List {
            if searching {
                HStack(spacing: 10) {
                    ProgressView()
                    Text(AppLanguage.text("正在搜索…"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                .padding(.vertical, 6)
            } else if let errorMessage {
                VStack(alignment: .leading, spacing: 8) {
                    Text(errorMessage)
                        .foregroundStyle(.secondary)
                        .font(.footnote)
                    Button(AppLanguage.text("重试")) {
                        Task { await search(offset: 0) }
                    }
                    .buttonStyle(.bordered)
                    .tint(wechatGreen)
                }
                .padding(.vertical, 4)
            } else if results.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    Text(AppLanguage.text("未找到相关结果"))
                        .font(.subheadline.weight(.medium))
                    Text(AppLanguage.text("可尝试更换关键词或切换顶部标签分类。"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .padding(.vertical, 6)
            } else if selectedVertical == .sticker || results.allSatisfy({ ($0.itemType ?? $0.category) == "sticker" }) {
                Section(AppLanguage.text("表情结果")) {
                    LazyVGrid(
                        columns: [
                            GridItem(.flexible(), spacing: 10),
                            GridItem(.flexible(), spacing: 10),
                            GridItem(.flexible(), spacing: 10),
                        ],
                        spacing: 12
                    ) {
                        ForEach(results) { item in
                            SearchStickerGridTile(item: item) {
                                activeSheet = .sticker(item)
                            }
                        }
                    }
                    .padding(.vertical, 4)
                }
            } else {
                Section(AppLanguage.text("搜索结果")) {
                    ForEach(results) { item in
                        resultRow(item)
                    }
                }
            }

            if !relatedQueries.isEmpty {
                Section(AppLanguage.text("相关搜索")) {
                    LazyVGrid(
                        columns: [
                            GridItem(.flexible(), spacing: 8),
                            GridItem(.flexible(), spacing: 8),
                        ],
                        spacing: 8
                    ) {
                        ForEach(relatedQueries, id: \.self) { rel in
                            Button {
                                submitQuery(rel)
                            } label: {
                                HStack {
                                    Text(rel)
                                        .font(.caption)
                                        .foregroundStyle(.primary)
                                        .lineLimit(1)
                                    Spacer(minLength: 0)
                                }
                                .padding(.horizontal, 10)
                                .padding(.vertical, 8)
                                .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.vertical, 4)
                }
            }

            if hasMore && !searching {
                Section {
                    Button {
                        Task { await search(offset: nextOffset) }
                    } label: {
                        HStack {
                            Spacer()
                            if loadingMore {
                                ProgressView()
                            } else {
                                Text(AppLanguage.text("加载更多"))
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(wechatGreen)
                            }
                            Spacer()
                        }
                    }
                    .disabled(loadingMore)
                }
            }
        }
        .listStyle(.insetGrouped)
    }

    @ViewBuilder
    private func resultRow(_ item: GlobalSearchResultPayload) -> some View {
        let kind = item.itemType ?? item.category
        if kind == "sticker" || kind == "stickers" {
            Button {
                activeSheet = .sticker(item)
            } label: {
                let urlStr = item.iconUrl ?? item.url
                HStack(spacing: 12) {
                    AsyncImage(url: URL(string: urlStr)) { phase in
                        if let img = phase.image {
                            img.resizable().scaledToFit()
                        } else {
                            Image(systemName: "face.smiling").foregroundStyle(.secondary)
                        }
                    }
                    .frame(width: 78, height: 78)
                    .background(Color(.tertiarySystemFill))
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                    VStack(alignment: .leading, spacing: 4) {
                        Text(highlightedKeyword(item.title, keyword: query, color: wechatGreen))
                            .font(.subheadline.weight(.medium))
                            .lineLimit(2)
                        Text(AppLanguage.text("点击查看大图、保存或复制表情"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer(minLength: 0)
                }
                .padding(.vertical, 4)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        } else if let biz = item.bizUsername, !biz.isEmpty,
                  (item.url.isEmpty || kind == "biz" || kind == "officialAccounts" || kind == "serviceAccount" || kind == "serviceAccounts") {
            NavigationLink {
                OfficialAccountProfileView(
                    bizUsername: biz,
                    displayTitle: item.title,
                    workspace: workspace,
                    store: store
                )
            } label: {
                GlobalSearchResultRowView(item: item, highlightQuery: query)
            }
        } else if kind == "channel" || kind == "channels" || kind == "finder" {
            SearchChannelCardView(
                item: item,
                highlightQuery: query,
                onOpenVideo: { handleTap(item) },
                onOpenCreator: {
                    if let creator = item.finderUsername, !creator.isEmpty {
                        activeSheet = .finderCreator(username: creator)
                    }
                }
            )
        } else if kind == "music" || kind == "audio" || kind == "ting" {
            let isThisTrack = tingPlayer.currentTrack?.title == item.title
                && (tingPlayer.currentTrack?.listenId == (item.listenId ?? item.url) || tingPlayer.currentTrack?.audioUrl == (item.audioUrl ?? item.url))
            Button {
                handleTap(item)
            } label: {
                HStack(spacing: 12) {
                    ZStack {
                        AsyncImage(url: URL(string: item.iconUrl ?? "")) { phase in
                            if let img = phase.image {
                                img.resizable().scaledToFill()
                            } else {
                                Image(systemName: kind == "audio" ? "headphones" : "music.note")
                                    .font(.title3)
                                    .foregroundStyle(.pink)
                            }
                        }
                        .frame(width: 52, height: 52)
                        .background(Color.pink.opacity(0.1), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))

                        Image(systemName: (isThisTrack && tingPlayer.isPlaying) ? "pause.circle.fill" : "play.circle.fill")
                            .font(.title3)
                            .foregroundStyle(.white, wechatGreen)
                            .shadow(radius: 2)
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        Text(highlightedKeyword(item.title, keyword: query, color: wechatGreen))
                            .font(.subheadline.weight(.semibold))
                            .lineLimit(2)
                        HStack(spacing: 6) {
                            Text(item.tagLabel ?? (kind == "audio" ? AppLanguage.text("听一听") : AppLanguage.text("音乐")))
                                .font(.caption2.weight(.medium))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Color.pink.opacity(0.14), in: Capsule())
                                .foregroundStyle(.pink)
                            Text(item.source)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                            if let ms = item.durationMs, ms > 0 {
                                Text(formatDuration(seconds: ms / 1000))
                                    .font(.caption2.monospacedDigit())
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                    Spacer(minLength: 0)
                }
                .padding(.vertical, 4)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        } else {
            Button {
                handleTap(item)
            } label: {
                GlobalSearchResultRowView(item: item, highlightQuery: query)
            }
            .buttonStyle(.plain)
        }
    }

    private func handleTap(_ item: GlobalSearchResultPayload) {
        let kind = item.itemType ?? item.category
        if (item.weappAppId?.isEmpty == false || item.weappUsername?.isEmpty == false)
            && (kind == "weapp" || kind == "miniProgram" || kind == "shop" || kind == "service" || item.url.isEmpty) {
            let launch = MiniProgramLaunchInfo(
                appId: item.weappAppId ?? "",
                username: item.weappUsername,
                pagePath: item.weappPath,
                scene: 1005,
                title: sanitizedSearchText(item.title),
                sourceDisplayName: sanitizedSearchText(item.source),
                description: sanitizedSearchText(item.summary),
                iconUrl: item.iconUrl,
                webUrl: item.url.hasPrefix("http") ? item.url : nil
            )
            activeSheet = .miniProgram(launch)
            return
        }
        if kind == "music" || kind == "audio" || kind == "ting" {
            let lid = (item.listenId?.isEmpty == false ? item.listenId! : item.url)
            let audio = item.audioUrl ?? (item.url.hasPrefix("http") ? item.url : nil)
            if !lid.isEmpty || audio != nil {
                let track = TingTrackPayload(
                    listenId: lid,
                    title: sanitizedSearchText(item.title),
                    author: sanitizedSearchText(item.source),
                    coverUrl: item.iconUrl,
                    audioUrl: audio,
                    webUrl: item.url.hasPrefix("http") ? item.url : nil,
                    durationMs: item.durationMs ?? 0,
                    categoryId: nil,
                    sourceDesc: item.tagLabel
                )
                let queue = results
                    .filter { ($0.itemType ?? $0.category) == "music" || ($0.itemType ?? $0.category) == "audio" }
                    .map {
                        TingTrackPayload(
                            listenId: ($0.listenId?.isEmpty == false ? $0.listenId! : $0.url),
                            title: sanitizedSearchText($0.title),
                            author: sanitizedSearchText($0.source),
                            coverUrl: $0.iconUrl,
                            audioUrl: $0.audioUrl ?? ($0.url.hasPrefix("http") ? $0.url : nil),
                            webUrl: $0.url.hasPrefix("http") ? $0.url : nil,
                            durationMs: $0.durationMs ?? 0,
                            categoryId: nil
                        )
                    }
                tingPlayer.play(track: track, in: queue, workspace: workspace)
                return
            }
        }
        if let oid = item.finderObjectId, !oid.isEmpty {
            let feed = FinderFeedPayload(
                objectId: oid,
                nonceId: item.finderNonceId ?? "",
                username: item.finderUsername ?? "",
                nickname: sanitizedSearchText(item.source),
                description: sanitizedSearchText(item.title),
                coverUrl: item.iconUrl,
                mediaUrl: item.url.hasPrefix("http") ? item.url : nil,
                likeCount: item.likeCount ?? 0,
                commentCount: item.commentCount ?? 0,
                decodeKey: item.finderDecodeKey,
                durationSecs: item.durationSecs,
                avatarUrl: item.avatarUrl
            )
            activeSheet = .finderVideo(feed)
            return
        }
        if let url = URL(string: item.url), item.url.hasPrefix("http") {
            activeSheet = .web(url)
            return
        }
        if item.weappUsername != nil || item.weappAppId != nil || kind == "weapp" {
            weappInfoNotice = item
        }
    }

    private func submitQuery(_ term: String) {
        query = term
        searchFocused = false
        Task { await search(offset: 0) }
    }

    private func scheduleSuggest(query trimmed: String) {
        suggestTask?.cancel()
        let scope = (scopedVertical ?? selectedVertical).rawValue
        suggestTask = Task {
            try? await Task.sleep(nanoseconds: 280_000_000)
            guard !Task.isCancelled else { return }
            guard let workspace, workspace.phase == .connected else { return }
            let res = await workspace.callMobileFeature("global_web_search", params: [
                "query": trimmed,
                "category": scope == "all" ? "suggest" : "suggest:\(scope)",
                "offset": 0,
            ])
            guard !Task.isCancelled, !hasSubmitted else { return }
            if case .success(let reply) = res {
                suggestions = reply.webSearch?.suggestions ?? []
                if results.isEmpty, let instant = reply.webSearch?.items, !instant.isEmpty {
                    results = instant
                }
            }
        }
    }

    private func loadGuide() async {
        guard let workspace, workspace.phase == .connected else { return }
        loadingGuide = true
        defer { loadingGuide = false }
        let res = await workspace.callMobileFeature("global_web_search", params: [
            "query": "",
            "category": "guide",
            "offset": 0,
        ])
        if case .success(let reply) = res {
            let sugs = reply.webSearch?.suggestions ?? []
            if !sugs.isEmpty {
                hotWords = sugs
            }
        }
    }

    private func search(offset: UInt32) async {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可使用微信搜一搜。")
            return
        }
        suggestTask?.cancel()
        hasSubmitted = true
        if offset == 0 {
            searching = true
            saveHistory(trimmed)
        } else {
            loadingMore = true
        }
        errorMessage = nil
        let res = await workspace.callMobileFeature("global_web_search", params: [
            "query": trimmed,
            "category": selectedVertical.rawValue,
            "offset": offset,
        ])
        searching = false
        loadingMore = false
        switch res {
        case .success(let reply):
            let newItems = reply.webSearch?.items ?? []
            if offset == 0 {
                results = newItems
            } else {
                for item in newItems where !results.contains(where: { $0.id == item.id }) {
                    results.append(item)
                }
            }
            suggestions = reply.webSearch?.suggestions ?? []
            relatedQueries = reply.webSearch?.relatedQueries ?? []
            nextOffset = reply.webSearch?.nextOffset ?? (offset + 10)
            hasMore = reply.webSearch?.hasMore ?? false
            if results.isEmpty && suggestions.isEmpty && relatedQueries.isEmpty {
                errorMessage = AppLanguage.text("未找到相关结果")
            }
        case .failure(let err):
            if offset == 0 {
                errorMessage = err.message
            }
        }
    }

    private func loadHistory() {
        history = UserDefaults.standard.stringArray(forKey: Self.historyKey) ?? []
    }

    private func saveHistory(_ term: String) {
        var next = history.filter { $0 != term }
        next.insert(term, at: 0)
        if next.count > 16 {
            next = Array(next.prefix(16))
        }
        history = next
        UserDefaults.standard.set(next, forKey: Self.historyKey)
    }

    private func removeHistoryTerm(_ term: String) {
        history.removeAll { $0 == term }
        UserDefaults.standard.set(history, forKey: Self.historyKey)
    }
}

private func sanitizedSearchText(_ raw: String) -> String {
    raw.replacingOccurrences(of: "<[^>]+>", with: "", options: .regularExpression)
        .replacingOccurrences(of: "&amp;", with: "&")
        .replacingOccurrences(of: "&lt;", with: "<")
        .replacingOccurrences(of: "&gt;", with: ">")
        .replacingOccurrences(of: "&quot;", with: "\"")
        .replacingOccurrences(of: "&#39;", with: "'")
        .replacingOccurrences(of: "&nbsp;", with: " ")
        .trimmingCharacters(in: .whitespacesAndNewlines)
}

private func highlightedKeyword(_ raw: String, keyword: String, color: Color) -> AttributedString {
    let clean = sanitizedSearchText(raw)
    var attributed = AttributedString(clean)
    attributed.foregroundColor = .primary
    let needle = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !needle.isEmpty else { return attributed }
    var searchStart = attributed.startIndex
    while searchStart < attributed.endIndex,
          let range = attributed[searchStart..<attributed.endIndex].range(of: needle, options: [.caseInsensitive]) {
        attributed[range].foregroundColor = color
        searchStart = range.upperBound
    }
    return attributed
}

private func formatDuration(seconds: UInt32) -> String {
    let mins = seconds / 60
    let secs = seconds % 60
    return String(format: "%d:%02d", mins, secs)
}

@MainActor
private struct SearchChannelCardView: View {
    let item: GlobalSearchResultPayload
    let highlightQuery: String
    let onOpenVideo: () -> Void
    let onOpenCreator: () -> Void

    private let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Button(action: onOpenVideo) {
                HStack(alignment: .top, spacing: 12) {
                    ZStack {
                        AsyncImage(url: URL(string: item.iconUrl ?? "")) { phase in
                            if let img = phase.image {
                                img.resizable().scaledToFill()
                            } else {
                                Color.black.opacity(0.08)
                                    .overlay {
                                        Image(systemName: "play.rectangle.fill")
                                            .font(.title2)
                                            .foregroundStyle(.orange)
                                    }
                            }
                        }
                        .frame(width: 92, height: 118)
                        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))

                        Image(systemName: "play.circle.fill")
                            .font(.title2)
                            .foregroundStyle(.white.opacity(0.92), Color.black.opacity(0.45))

                        if let secs = item.durationSecs, secs > 0 {
                            VStack {
                                Spacer()
                                HStack {
                                    Spacer()
                                    Text(formatDuration(seconds: secs))
                                        .font(.caption2.monospacedDigit().weight(.medium))
                                        .foregroundStyle(.white)
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 2)
                                        .background(.black.opacity(0.6), in: RoundedRectangle(cornerRadius: 4, style: .continuous))
                                }
                                .padding(5)
                            }
                        }
                    }
                    .frame(width: 92, height: 118)

                    VStack(alignment: .leading, spacing: 6) {
                        Text(highlightedKeyword(item.title, keyword: highlightQuery, color: wechatGreen))
                            .font(.subheadline.weight(.semibold))
                            .lineLimit(3)

                        HStack(spacing: 5) {
                            Text(AppLanguage.text("视频号"))
                                .font(.caption2.weight(.medium))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Color.orange.opacity(0.14), in: Capsule())
                                .foregroundStyle(.orange)
                            if let likes = item.likeCount {
                                Label("\(likes)", systemImage: "heart")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            if let comments = item.commentCount {
                                Label("\(comments)", systemImage: "bubble.right")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                        }

                        Spacer(minLength: 0)

                        Button(action: onOpenCreator) {
                            HStack(spacing: 6) {
                                if let av = item.avatarUrl, let avURL = URL(string: av) {
                                    AsyncImage(url: avURL) { phase in
                                        if let img = phase.image {
                                            img.resizable().scaledToFill()
                                        } else {
                                            Circle().fill(Color.orange.opacity(0.2))
                                        }
                                    }
                                    .frame(width: 20, height: 20)
                                    .clipShape(Circle())
                                }
                                Text(sanitizedSearchText(item.source))
                                    .font(.caption.weight(.medium))
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
        .padding(.vertical, 4)
    }
}

@MainActor
private struct SearchStickerGridTile: View {
    let item: GlobalSearchResultPayload
    let onTap: () -> Void

    var body: some View {
        Button(action: onTap) {
            VStack(spacing: 4) {
                AsyncImage(url: URL(string: item.iconUrl ?? item.url)) { phase in
                    if let img = phase.image {
                        img.resizable().scaledToFit().padding(6)
                    } else {
                        ProgressView()
                    }
                }
                .frame(maxWidth: .infinity)
                .aspectRatio(1, contentMode: .fit)
                .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                Text(sanitizedSearchText(item.title))
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
        }
        .buttonStyle(.plain)
    }
}

@MainActor
private struct SearchStickerPreviewSheet: View {
    let item: GlobalSearchResultPayload
    @Environment(\.dismiss) private var dismiss
    @State private var statusText: String?

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                Spacer()
                AsyncImage(url: URL(string: item.url.isEmpty ? (item.iconUrl ?? "") : item.url)) { phase in
                    if let img = phase.image {
                        img.resizable().scaledToFit()
                    } else {
                        ProgressView()
                    }
                }
                .frame(maxWidth: 220, maxHeight: 220)
                .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16, style: .continuous))

                Text(sanitizedSearchText(item.title))
                    .font(.headline)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal)

                if let statusText {
                    Text(statusText)
                        .font(.caption)
                        .foregroundStyle(.green)
                }

                HStack(spacing: 12) {
                    Button {
                        Task { await copyOrSaveSticker(saveToAlbum: false) }
                    } label: {
                        Label(AppLanguage.text("复制表情"), systemImage: "doc.on.doc")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)

                    Button {
                        Task { await copyOrSaveSticker(saveToAlbum: true) }
                    } label: {
                        Label(AppLanguage.text("保存到相册"), systemImage: "square.and.arrow.down")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(Color(red: 0.03, green: 0.76, blue: 0.38))
                }
                .padding(.horizontal, 24)
                Spacer()
            }
            .navigationTitle(AppLanguage.text("表情预览"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
        }
    }

    private func copyOrSaveSticker(saveToAlbum: Bool) async {
        let urlStr = item.url.isEmpty ? (item.iconUrl ?? "") : item.url
        guard let url = URL(string: urlStr),
              let (data, _) = try? await URLSession.shared.data(from: url),
              let image = UIImage(data: data) else {
            statusText = AppLanguage.text("加载表情图片失败")
            return
        }
        if saveToAlbum {
            UIImageWriteToSavedPhotosAlbum(image, nil, nil, nil)
            statusText = AppLanguage.text("已保存到系统相册")
        } else {
            UIPasteboard.general.image = image
            statusText = AppLanguage.text("已复制到剪贴板，可在聊天框直接粘贴")
        }
    }
}

@MainActor
private struct GlobalSearchResultRowView: View {
    let item: GlobalSearchResultPayload
    var highlightQuery: String = ""

    private let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

    private var kind: String { item.itemType ?? item.category }

    private var isAccountRow: Bool {
        kind == "biz" || kind == "officialAccounts" || kind == "serviceAccount" || kind == "serviceAccounts" || item.isServiceAccount == true
    }

    private var typeBadge: (label: String, color: Color)? {
        switch kind {
        case "serviceAccount", "serviceAccounts": return ("服务号", .blue)
        case "biz", "officialAccounts": return item.isServiceAccount == true ? ("服务号", .blue) : ("公众号", wechatGreen)
        case "weapp", "miniProgram": return ("小程序", .purple)
        case "channel", "channels", "finder": return ("视频号", .orange)
        case "wiki", "baike": return ("百科", .teal)
        case "qa", "wenda": return ("问答", .indigo)
        case "news": return ("资讯", .orange)
        case "shop", "goods": return ("商品", .orange)
        case "novel", "book": return ("读书", .brown)
        case "service", "services": return ("服务", .teal)
        case "moments": return ("朋友圈", Color(red: 0.34, green: 0.42, blue: 0.58))
        case "music", "audio", "ting": return ("音乐", .pink)
        case "article", "articles": return ("文章", wechatGreen)
        case "web": return ("网页", .cyan)
        default: return nil
        }
    }

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            if isAccountRow || kind == "weapp" {
                accountOrWeappIcon
            }

            VStack(alignment: .leading, spacing: 5) {
                HStack(alignment: .firstTextBaseline, spacing: 6) {
                    Text(highlightedKeyword(item.title, keyword: highlightQuery, color: wechatGreen))
                        .font(.subheadline.weight(.semibold))
                        .lineLimit(2)
                    if let price = item.priceText, !price.isEmpty {
                        Text(price)
                            .font(.subheadline.bold())
                            .foregroundStyle(.orange)
                    }
                }

                let cleanSummary = sanitizedSearchText(item.summary)
                if !cleanSummary.isEmpty {
                    Text(highlightedKeyword(cleanSummary, keyword: highlightQuery, color: wechatGreen))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .lineLimit(isAccountRow ? 2 : 3)
                }

                HStack(spacing: 6) {
                    if let badge = typeBadge {
                        Text(badge.label)
                            .font(.caption2.weight(.medium))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(badge.color.opacity(0.14), in: Capsule())
                            .foregroundStyle(badge.color)
                    }
                    if let verified = item.verifiedInfo, !verified.isEmpty, verified != item.source {
                        Text(verified)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    } else {
                        Text(sanitizedSearchText(item.source))
                            .font(.caption)
                            .foregroundStyle(.teal)
                            .lineLimit(1)
                    }
                    if let pub = item.publishTime, !pub.isEmpty {
                        Text("· \(pub)")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
            }

            if !isAccountRow && kind != "weapp", let iconStr = item.iconUrl, let iconURL = URL(string: iconStr) {
                Spacer(minLength: 4)
                AsyncImage(url: iconURL) { phase in
                    if let img = phase.image {
                        img.resizable().scaledToFill()
                    } else {
                        Image(systemName: "doc.text.magnifyingglass")
                            .foregroundStyle(.secondary)
                    }
                }
                .frame(width: 78, height: 60)
                .background(Color(.tertiarySystemFill))
                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
            } else if kind == "weapp" && (item.weappAppId != nil || item.weappUsername != nil) {
                Spacer(minLength: 4)
                Text(AppLanguage.text("打开"))
                    .font(.caption.weight(.medium))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(Color.purple.opacity(0.12), in: Capsule())
                    .foregroundStyle(.purple)
                    .frame(maxHeight: .infinity, alignment: .center)
            }
        }
        .padding(.vertical, 4)
        .contentShape(Rectangle())
    }

    @ViewBuilder
    private var accountOrWeappIcon: some View {
        if let iconStr = item.iconUrl, let iconURL = URL(string: iconStr) {
            AsyncImage(url: iconURL) { phase in
                if let img = phase.image {
                    img.resizable().scaledToFill()
                } else {
                    Image(systemName: kind == "weapp" ? "app.dashed" : "person.crop.circle")
                        .foregroundStyle(.secondary)
                }
            }
            .frame(width: 46, height: 46)
            .background(Color(.tertiarySystemFill))
            .clipShape(Circle())
        } else {
            Image(systemName: kind == "weapp" ? "app.dashed" : "newspaper.fill")
                .font(.title3)
                .foregroundStyle(kind == "weapp" ? Color.purple : wechatGreen)
                .frame(width: 46, height: 46)
                .background((kind == "weapp" ? Color.purple : wechatGreen).opacity(0.12), in: Circle())
        }
    }
}

@MainActor
struct OfficialAccountBottomMenuBar: View {
    let buttons: [BizMenuButtonPayload]
    let onSelect: (BizMenuButtonPayload) -> Void
    let onShowKeyboard: () -> Void

    var body: some View {
        HStack(spacing: 0) {
            ForEach(Array(buttons.prefix(3).enumerated()), id: \.offset) { index, button in
                if index > 0 {
                    Divider()
                        .frame(height: 24)
                }
                if button.subButtons.isEmpty {
                    Button {
                        onSelect(button)
                    } label: {
                        Text(button.name)
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(.primary)
                            .lineLimit(1)
                            .frame(maxWidth: .infinity, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                } else {
                    Menu {
                        ForEach(Array(button.subButtons.enumerated()), id: \.offset) { _, sub in
                            Button(sub.name) {
                                onSelect(sub)
                            }
                        }
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: "line.3.horizontal")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            Text(button.name)
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                        }
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
            Divider()
                .frame(height: 24)
            Button(action: onShowKeyboard) {
                Image(systemName: "keyboard")
                    .font(.body)
                    .foregroundStyle(.primary)
                    .frame(width: 48, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(AppLanguage.text("切换到输入键盘"))
        }
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 22, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 22, style: .continuous)
                .strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.5)
        )
    }
}
