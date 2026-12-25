import ChatCore
import SwiftUI

// MARK: - 发现 / 我 —— 复刻微信 4 个主标签的入口与层级归属

private struct TabIconRow: View {
    let symbol: String
    let color: Color
    let title: String
    var badge: Int = 0
    var badgeText: String?
    var showDot: Bool = false

    var body: some View {
        HStack(spacing: 14) {
            Image(systemName: symbol)
                .font(.system(size: 17, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: 30, height: 30)
                .background(color, in: RoundedRectangle(cornerRadius: 7, style: .continuous))
            Text(verbatim: title)
            Spacer()
            if badge > 0 {
                Text("\(badge)").font(.caption.weight(.semibold)).foregroundStyle(.white)
                    .padding(.horizontal, 7).padding(.vertical, 2).background(Color.red, in: Capsule())
            } else if let badgeText {
                Text(verbatim: badgeText).font(.caption.weight(.semibold)).foregroundStyle(.white)
                    .padding(.horizontal, 7).padding(.vertical, 2).background(Color.red, in: Capsule())
            } else if showDot {
                Circle().fill(Color.red).frame(width: 8, height: 8)
            }
        }
    }
}

private enum TabPalette {
    static let green = Color(red: 0.03, green: 0.76, blue: 0.38)
    static let orange = Color(red: 0.98, green: 0.62, blue: 0.23)
    static let blue = Color(red: 0.16, green: 0.51, blue: 0.96)
    static let red = Color(red: 0.93, green: 0.31, blue: 0.27)
    static let yellow = Color(red: 0.96, green: 0.75, blue: 0.13)
    static let purple = Color(red: 0.45, green: 0.36, blue: 0.86)
    static let teal = Color(red: 0.07, green: 0.67, blue: 0.67)
}

// MARK: 发现

@MainActor
struct DiscoverTabView: View {
    let store: DemoStore
    let native: NativeWorkspace?
    private let discover = DiscoverVisibilityStore.shared
    @State private var showScanner = false
    @State private var showRadarFriends = false

    var body: some View {
        List {
            if discover.showMoments, let native {
                Section {
                    NavigationLink {
                        MomentsPanel(workspace: native)
                    } label: {
                        TabIconRow(symbol: "camera.aperture", color: TabPalette.yellow, title: AppLanguage.text("朋友圈"),
                                   badge: native.momentsFeed.interactionsState.unreadIds.count,
                                   showDot: native.momentsFeed.hasUnreadFriendFeed)
                    }
                }
            }
            if discover.showChannels {
                Section {
                    NavigationLink {
                        FinderHubPanel(workspace: native)
                    } label: {
                        TabIconRow(symbol: "play.rectangle.on.rectangle.fill", color: TabPalette.orange,
                                   title: AppLanguage.text("视频号"))
                    }
                }
            }
            Section {
                if discover.showScan {
                    Button {
                        showScanner = true
                    } label: {
                        TabIconRow(symbol: "qrcode.viewfinder", color: TabPalette.blue, title: AppLanguage.text("扫一扫"))
                    }
                    .buttonStyle(.plain)
                }
                if discover.showTing {
                    NavigationLink {
                        TingAudioHubPanel(workspace: native, store: store)
                    } label: {
                        TabIconRow(symbol: "headphones", color: TabPalette.red, title: AppLanguage.text("听一听"))
                    }
                }
            }
            if discover.showWeSee {
                Section {
                    NavigationLink {
                        TopStoryHubPanel(workspace: native, store: store)
                    } label: {
                        TabIconRow(symbol: "sparkles", color: TabPalette.yellow, title: AppLanguage.text("看一看"))
                    }
                }
            }
            if discover.showSearch {
                Section {
                    NavigationLink {
                        GlobalWebSearchPanel(workspace: native, store: store)
                    } label: {
                        TabIconRow(symbol: "magnifyingglass", color: TabPalette.red, title: AppLanguage.text("搜一搜"))
                    }
                }
            }
            if discover.showMiniPrograms {
                Section {
                    NavigationLink {
                        MiniProgramDirectoryPanel(workspace: native)
                    } label: {
                        TabIconRow(symbol: "app.dashed", color: TabPalette.purple, title: AppLanguage.text("小程序"))
                    }
                }
            }
            if let native {
                Section {
                    Button {
                        showRadarFriends = true
                    } label: {
                        TabIconRow(symbol: "dot.radiowaves.left.and.right", color: TabPalette.teal, title: AppLanguage.text("雷达加朋友"))
                    }
                    .buttonStyle(.plain)
                }
            }
        }
        .navigationTitle(AppLanguage.text("发现"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    showScanner = true
                } label: {
                    Image(systemName: "qrcode.viewfinder")
                }
                .accessibilityLabel(AppLanguage.text("扫一扫"))
            }
        }
        .sheet(isPresented: $showScanner) {
            UniversalQRScannerSheet(workspace: native, store: store)
        }
        .sheet(isPresented: $showRadarFriends) {
            if let native {
                RadarSearchFriendsSheet(workspace: native, store: store)
            }
        }
        .task(id: native?.phase) { await syncDiscoverEntrancesFromServer() }
        .onAppear { Task { await syncDiscoverEntrancesFromServer() } }
    }

    private func syncDiscoverEntrancesFromServer() async {
        guard let native, native.phase == .connected else { return }
        if case .success(let reply) = await native.callMobileFeature("get_own_profile"),
           let p = reply.ownProfile {
            discover.apply(profile: p)
        }
    }
}

// MARK: 我

@MainActor
struct MeTabView<Settings: View>: View {
    let store: DemoStore
    let native: NativeWorkspace?
    let liveInbox: DemoStore?
    let settings: Settings
    @State private var profile: OwnProfilePayload?
    @State private var optimisticTextStatus: TextStatusSnapshotPayload? = nil
    @State private var hasOptimisticStatus = false
    @State private var optimisticStatusSetAt: Date? = nil
    @State private var showQR = false
    @State private var showProfile = false
    @State private var showStatus = false

    private var name: String { native?.accountDisplayName ?? AppLanguage.text("小而美演示账号") }
    private var wechatID: String {
        if let alias = profile?.alias, !alias.isEmpty { return alias }
        return profile?.username ?? native?.account ?? ""
    }

    var body: some View {
        NavigationStack {
            List {
                Section { header }
                if let native {
                    Section {
                        NavigationLink {
                            MeServicesPanel(native: native, store: liveInbox ?? store)
                        } label: {
                            TabIconRow(symbol: "creditcard.fill", color: TabPalette.green, title: AppLanguage.text("服务"))
                        }
                    }
                    Section {
                        if let inbox = liveInbox {
                            NavigationLink {
                                CloudFavoritesPanel(workspace: native, inbox: inbox)
                            } label: {
                                TabIconRow(symbol: "shippingbox.fill", color: TabPalette.red, title: AppLanguage.text("收藏"),
                                           badgeText: native.cloudFavoritesHint == nil ? nil : AppLanguage.text("新"))
                            }
                        }
                        NavigationLink {
                            CardAndWeRunPanel(store: liveInbox ?? store, workspace: native, initialSection: .cardPack, lockSection: true)
                        } label: {
                            TabIconRow(symbol: "wallet.pass.fill", color: TabPalette.blue, title: AppLanguage.text("卡包"))
                        }
                        NavigationLink {
                            EmojiStoreAndRecommendPanel(workspace: native)
                        } label: {
                            TabIconRow(symbol: "face.smiling.inverse", color: TabPalette.yellow, title: AppLanguage.text("表情"))
                        }
                    }
                }
                Section {
                    NavigationLink {
                        settings
                    } label: {
                        TabIconRow(symbol: "gearshape.fill", color: TabPalette.teal, title: AppLanguage.text("设置"))
                    }
                }
            }
            .navigationTitle(AppLanguage.text("我"))
            .navigationBarTitleDisplayMode(.inline)
            .sheet(isPresented: $showQR) { PersonalQRCodeSheet(workspace: native) }
            .navigationDestination(isPresented: $showProfile) {
                OwnProfileSettingsPanel(workspace: native, store: liveInbox ?? store)
            }
            .navigationDestination(isPresented: $showStatus) {
                if let native {
                    TextStatusPanel(workspace: native, store: liveInbox ?? store)
                }
            }
            .onChange(of: showProfile) { _, shown in
                if !shown { Task { await refreshProfile() } }
            }
            .onChange(of: showStatus) { _, shown in
                if !shown { Task { await refreshProfile() } }
            }
            .task(id: native?.phase) { await refreshProfile() }
            .onAppear { Task { await refreshProfile() } }
            .onReceive(NotificationCenter.default.publisher(for: .xmOwnProfileDidSync)) { note in
                guard let syncedAccount = note.object as? String,
                      syncedAccount == native?.account else { return }
                Task { await refreshProfile() }
            }
            .onReceive(NotificationCenter.default.publisher(for: .xmOwnTextStatusDidChange)) { note in
                guard let changedAccount = note.object as? String,
                      changedAccount == native?.account else { return }
                let updated = note.userInfo?["status"] as? TextStatusSnapshotPayload
                optimisticTextStatus = updated
                hasOptimisticStatus = true
                optimisticStatusSetAt = Date()
                profile?.textStatus = updated
            }
        }
    }

    private func refreshProfile() async {
        guard let native, native.phase == .connected else { return }
        if case .success(let reply) = await native.callMobileFeature("get_own_profile"),
           var fetched = reply.ownProfile {
            if hasOptimisticStatus,
               Date().timeIntervalSince(optimisticStatusSetAt ?? .distantPast) < 8,
               fetched.textStatus?.statusId != optimisticTextStatus?.statusId {
                fetched.textStatus = optimisticTextStatus
            } else {
                hasOptimisticStatus = false
            }
            profile = fetched
        }
    }

    @ViewBuilder
    private var header: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 14) {
                Button { showProfile = true } label: {
                    HStack(spacing: 14) {
                        AsyncImage(url: (profile?.bigHeadImgUrl ?? profile?.smallHeadImgUrl).flatMap(URL.init(string:))) { phase in
                            if let image = phase.image { image.resizable().scaledToFill() }
                            else { Image(systemName: "person.crop.square.fill").resizable().foregroundStyle(.secondary) }
                        }
                        .frame(width: 64, height: 64)
                        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                        VStack(alignment: .leading, spacing: 6) {
                            Text(verbatim: (native?.ownNickname?.isEmpty == false ? native?.ownNickname : nil)
                                 ?? (profile?.nickname.isEmpty == false ? profile?.nickname : nil)
                                 ?? name)
                                .font(.title3.weight(.semibold))
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                            Text("\(AppLanguage.text("微信号："))\(wechatID)")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                        Spacer(minLength: 0)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)

                Button { showQR = true } label: {
                    Image(systemName: "qrcode")
                        .font(.system(size: 18))
                        .foregroundStyle(.secondary)
                        .padding(6)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(AppLanguage.text("我的二维码"))

                Button { showProfile = true } label: {
                    Image(systemName: "chevron.right")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.tertiary)
                        .padding(.vertical, 6)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(AppLanguage.text("个人信息"))
            }

            if native != nil {
                let activeStatus = hasOptimisticStatus ? optimisticTextStatus : profile?.textStatus
                HStack(spacing: 10) {
                    Spacer().frame(width: 68)
                    Button { showStatus = true } label: {
                        if let active = activeStatus, active.isActive {
                            HStack(spacing: 5) {
                                Label(active.label, systemImage: "face.smiling")
                                    .font(.caption.weight(.medium))
                                    .lineLimit(1)
                                Image(systemName: "chevron.right")
                                    .font(.caption2.weight(.semibold))
                                    .foregroundStyle(.secondary)
                            }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .foregroundStyle(TabPalette.teal)
                            .background(TabPalette.teal.opacity(0.12), in: Capsule())
                            .contentShape(Capsule())
                        } else {
                            HStack(spacing: 4) {
                                Image(systemName: "plus")
                                    .font(.caption.weight(.semibold))
                                Text(AppLanguage.text("状态"))
                                    .font(.caption.weight(.medium))
                            }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .foregroundStyle(.primary)
                            .overlay(Capsule().stroke(Color.secondary.opacity(0.4)))
                            .contentShape(Capsule())
                        }
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(AppLanguage.text("微信状态"))
                    Spacer(minLength: 0)
                }
            }
        }
        .padding(.vertical, 8)
    }
}

@MainActor
struct MeServicesPanel: View {
    let native: NativeWorkspace
    let store: DemoStore
    @State private var showServiceManage = false
    @State private var showCareQuickCall = false

    var body: some View {
        List {
            Section {
                NavigationLink {
                    CardAndWeRunPanel(store: store, workspace: native, initialSection: .werun, lockSection: true)
                } label: {
                    TabIconRow(symbol: "figure.walk", color: TabPalette.green, title: AppLanguage.text("微信运动"))
                }
                NavigationLink {
                    MyRedPacketCoversPanel(workspace: native)
                } label: {
                    TabIconRow(symbol: "envelope.open.fill", color: TabPalette.red, title: AppLanguage.text("我的红包封面"))
                }
                NavigationLink {
                    MyInvoiceTitlesPanel(workspace: native)
                } label: {
                    TabIconRow(symbol: "doc.text.fill", color: TabPalette.blue, title: AppLanguage.text("发票抬头"))
                }
            }
            Section {
                Button {
                    showServiceManage = true
                } label: {
                    TabIconRow(symbol: "bell.badge.fill", color: TabPalette.orange, title: AppLanguage.text("服务通知管理"))
                }
                .buttonStyle(.plain)
                Button {
                    showCareQuickCall = true
                } label: {
                    TabIconRow(symbol: "phone.circle.fill", color: TabPalette.teal, title: AppLanguage.text("关怀一键通话"))
                }
                .buttonStyle(.plain)
            }
        }
        .navigationTitle(AppLanguage.text("服务"))
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showServiceManage) {
            ServiceNotificationManageSheet(workspace: native, store: store)
        }
        .sheet(isPresented: $showCareQuickCall) {
            CareQuickCallSheet(workspace: native, store: store)
        }
    }
}
