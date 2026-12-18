import Security
import SwiftUI

enum PaymentRPCError: Error {
    case signingKeyNotConfigured
    case serviceError(String)
}

enum WCPaySignKeyStore {
    static let defaultKey = "3ECA2F6FFA6D4952ABBACA5A7B067D23"
    private static let service = "dev.agentwechat.xiaomei.wcpaysign"
    private static let account = "default"

    static func readOrInitialize() -> String {
        if let existing = read() {
            return existing
        }
        _ = save(defaultKey)
        return defaultKey
    }

    static func read() -> String? {
        let query: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: service,
            kSecAttrAccount: account,
            kSecReturnData: true,
            kSecMatchLimit: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data,
              let value = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines),
              value.count == 32 else { return nil }
        return value
    }

    static func save(_ key: String) -> Bool {
        let trimmed = key.trimmingCharacters(in: .whitespacesAndNewlines)
        delete()
        guard !trimmed.isEmpty else { return true }
        guard trimmed.count == 32,
              trimmed.utf8.allSatisfy({ (48...57).contains($0) || (65...70).contains($0) || (97...102).contains($0) }),
              let data = trimmed.data(using: .utf8) else { return false }
        let attrs: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: service,
            kSecAttrAccount: account,
            kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            kSecValueData: data,
        ]
        return SecItemAdd(attrs as CFDictionary, nil) == errSecSuccess
    }

    static func delete() {
        let query: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: service,
            kSecAttrAccount: account,
        ]
        SecItemDelete(query as CFDictionary)
    }
}

@MainActor
struct PendingTransfersPanel: View {
    let store: DemoStore
    let workspace: NativeWorkspace
    @Environment(\.scenePhase) private var scene
    @State private var selection = 0
    @State private var rows: [PendingTransfer]?
    @State private var failed = false
    @State private var requestID = UUID()
    private struct LoadScope: Equatable {
        let scene: ScenePhase
        let recalls: Set<MessageKey>
    }

    var body: some View {
        TimelineView(.periodic(from: .now, by: 30)) { context in
            transferList(at: context.date)
        }
        .navigationTitle("待处理转账").navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .refreshable { await load() }
        .task(id: LoadScope(scene: scene, recalls: store.effectiveRecalls)) { await load() }
    }

    private func transferList(at now: Date) -> some View {
        List {
            Section {
                Picker("方向", selection: $selection) {
                    Text("全部").tag(0)
                    Text("收到").tag(1)
                    Text("发出").tag(2)
                }.pickerStyle(.segmented)
            } footer: {
                Text("按本机已同步的消息列出最近 200 笔。仅查看，不会发起收款、退款或状态查询。点按可定位到原消息。")
            }
            if scene == .active, workspace.inbox === store {
                if failed {
                    Button("读取失败，点按重试") { Task { await load() } }
                } else if let rows {
                    let visible = rows.filter { row in
                        !store.isRecalled(row.id) && (selection == 0 || row.sent == (selection == 2)) &&
                            (row.expires.map { $0 > now } ?? true)
                    }.prefix(200)
                    if visible.isEmpty {
                        ContentUnavailableView("暂无待处理转账", systemImage: "checkmark.circle")
                    } else {
                        ForEach(visible) { row in
                            if let chat = store.chatSummary(for: row.id.threadID) {
                                NavigationLink {
                                    Conversation(chat: chat, store: store, native: workspace, initialSearchTarget: row.id)
                                } label: {
                                    HStack(spacing: 12) {
                                        Image(systemName: row.sent ? "arrow.up.right.circle.fill" : "arrow.down.left.circle.fill")
                                            .font(.title).foregroundStyle(row.sent ? Color.orange : .teal)
                                        VStack(alignment: .leading, spacing: 5) {
                                            HStack {
                                                Text(store.currentTitle(chat)).font(.headline).lineLimit(1)
                                                Spacer()
                                                if let amount = row.amount { Text(verbatim: amount).monospacedDigit() }
                                            }
                                            if let note = row.note { Text(verbatim: note).lineLimit(2) }
                                            Text(row.sent ? "已发出 · 待对方处理" : "已收到 · 待核对")
                                            Text(row.date, format: .dateTime.year().month().day().hour().minute())
                                                .font(.caption).foregroundStyle(.secondary)
                                        }.font(.subheadline)
                                    }.padding(.vertical, 4)
                                }
                            }
                        }
                    }
                } else { ProgressView("正在读取本机消息…") }
            }
        }
    }

    private func load() async {
        let token = UUID()
        requestID = token
        rows = nil
        failed = false
        guard scene == .active, workspace.inbox === store else { return }
        do {
            let loaded = try await store.pendingTransfers()
            guard requestID == token, scene == .active, workspace.inbox === store, !Task.isCancelled else { return }
            rows = loaded
        } catch {
            if token == requestID && !Task.isCancelled { failed = true }
        }
    }
}

struct PaymentSelection: Identifiable {
    var id: MessageKey { message.key }
    let message: ChatMessage
    let card: PaymentCardProjection
}

struct PaymentCardBubbleView: View {
    let message: ChatMessage
    let card: PaymentCardProjection
    let state: PaymentUpdate?

    private var effectiveTransferStatus: UInt8 { card.transferStatus(state) }

    private var isSettledOrExpired: Bool {
        switch card.kind {
        case "transfer":
            return [2, 3, 4, 5, 6].contains(effectiveTransferStatus)
        case "redPacket":
            return state?.label(outgoing: message.outgoing) != nil
        case "groupAA":
            if let s = state?.status, [2, 3, 4].contains(s) { return true }
            return state?.receive == 2
        default:
            return false
        }
    }

    private var accentColor: Color {
        let base = Color(red: 0.98, green: 0.616, blue: 0.231)
        return isSettledOrExpired ? base.opacity(0.55) : base
    }

    @ViewBuilder
    private var cardIcon: some View {
        switch card.kind {
        case "redPacket":
            ZStack {
                RoundedRectangle(cornerRadius: 4, style: .continuous)
                    .fill(Color(red: 0.898, green: 0.302, blue: 0.259))
                VStack(spacing: 0) {
                    Rectangle()
                        .fill(Color.black.opacity(0.08))
                        .frame(height: 12)
                    Spacer()
                }
                Circle()
                    .fill(Color(red: 0.96, green: 0.80, blue: 0.44))
                    .frame(width: 14, height: 14)
                    .overlay {
                        Text("¥")
                            .font(.system(size: 8, weight: .bold))
                            .foregroundStyle(Color(red: 0.72, green: 0.45, blue: 0.10))
                    }
                    .offset(y: -4)
            }
            .frame(width: 34, height: 40)
            .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
            .opacity(isSettledOrExpired ? 0.72 : 1.0)
        case "groupAA":
            Circle()
                .strokeBorder(.white.opacity(0.92), lineWidth: 1.8)
                .frame(width: 38, height: 38)
                .overlay {
                    Image(systemName: "person.3.fill")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(.white)
                }
        default:
            let symbol = switch effectiveTransferStatus {
            case 2: "clock"
            case 3, 5: "checkmark"
            case 4: "arrow.uturn.left"
            default: "arrow.left.arrow.right"
            }
            Circle()
                .strokeBorder(.white.opacity(0.92), lineWidth: 1.8)
                .frame(width: 38, height: 38)
                .overlay {
                    Image(systemName: symbol)
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(.white)
                }
        }
    }

    private var statusBadge: String {
        switch card.kind {
        case "transfer":
            switch effectiveTransferStatus {
            case 2: return AppLanguage.text("已过期")
            case 3: return message.outgoing ? AppLanguage.text("已被接收") : AppLanguage.text("已收款")
            case 4: return AppLanguage.text("已退还")
            case 5: return AppLanguage.text("已收款（延迟到账）")
            case 6: return AppLanguage.text("已关闭")
            default: return message.outgoing ? AppLanguage.text("你发起了一笔转账") : AppLanguage.text("请收款")
            }
        case "redPacket":
            return state?.label(outgoing: message.outgoing) ?? ""
        case "groupAA":
            if let label = state?.label(outgoing: message.outgoing), !label.isEmpty {
                return label
            }
            switch card.groupAARole {
            case "creator": return "我发起的群收款"
            case "payer": return "待我付款"
            case "notInvolved": return "未涉及本账号"
            default: return ""
            }
        default:
            return ""
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 11) {
                cardIcon
                VStack(alignment: .leading, spacing: 2) {
                    if card.kind == "transfer", let amount = card.amountText, !amount.isEmpty {
                        Text(verbatim: amount)
                            .font(.headline.weight(.semibold).monospacedDigit())
                            .foregroundStyle(.white)
                        let sub: String = {
                            if !isSettledOrExpired, let memo = card.title, !memo.isEmpty, memo != statusBadge {
                                return "\(statusBadge) · \(memo)"
                            }
                            return statusBadge
                        }()
                        Text(verbatim: sub)
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.92))
                            .lineLimit(1)
                    } else {
                        Text(verbatim: card.title ?? defaultTitle)
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(.white)
                            .lineLimit(2)
                        if !statusBadge.isEmpty {
                            Text(verbatim: statusBadge)
                                .font(.caption2)
                                .foregroundStyle(.white.opacity(0.90))
                                .lineLimit(1)
                        }
                    }
                }
                Spacer(minLength: 4)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 12)

            Divider().overlay(.white.opacity(0.22))

            Text(verbatim: footerText)
                .font(.caption2)
                .foregroundStyle(.white.opacity(0.88))
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
        }
        .frame(width: 236, alignment: .leading)
        .background(accentColor, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
    }

    private var defaultTitle: String {
        switch card.kind {
        case "redPacket": return "恭喜发财，大吉大利"
        case "groupAA": return "群收款"
        default: return message.outgoing ? AppLanguage.text("你发起了一笔转账") : AppLanguage.text("请收款")
        }
    }

    private var footerText: String {
        switch card.kind {
        case "redPacket":
            if let excl = card.exclusiveReceiver, !excl.isEmpty { return "专属红包" }
            return "红包"
        case "groupAA":
            if let count = card.payerCount, count > 0 { return "群收款 · \(count) 人参与" }
            return "群收款"
        default: return "转账"
        }
    }
}

@MainActor
struct PaymentDetailSheet: View {
    let selection: PaymentSelection
    let store: DemoStore
    let workspace: NativeWorkspace?

    @Environment(\.dismiss) private var dismiss
    @State private var loading = false
    @State private var acting = false
    @State private var reply: PaymentServiceReply?
    @State private var cover: RedPacketReply?
    @State private var packetProblem: RedPacketProblem?
    @State private var detail: RedPacketReply?
    @State private var aaDetail: GroupAADetailPayload?
    @State private var errorMessage: String?
    @State private var needsSigningKey = false
    @State private var inlineSigningKey = ""
    @State private var confirmRefuse = false

    private var card: PaymentCardProjection { selection.card }
    private var message: ChatMessage { selection.message }

    var body: some View {
        NavigationStack {
            List {
                summarySection
                if card.kind == "redPacket" {
                    redPacketSection
                } else if card.kind == "transfer" {
                    transferSection
                } else {
                    groupAASection
                }
                if let errorMessage {
                    Section {
                        Text(verbatim: errorMessage).font(.footnote).foregroundStyle(.orange)
                    }
                }
                if needsSigningKey {
                    Section("配置转账签名密钥 (本机 Keychain)") {
                        SecureField("输入 32 位十六进制 WCPaySign 密钥", text: $inlineSigningKey)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .font(.caption.monospaced())
                        Button("保存密钥并查询") {
                            if WCPaySignKeyStore.save(inlineSigningKey) {
                                needsSigningKey = false
                                errorMessage = nil
                                Task { await loadLiveStatus() }
                            } else {
                                errorMessage = "密钥格式无效：需要 32 位十六进制字符。"
                            }
                        }
                    }
                }
            }
            .navigationTitle(navigationTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
            }
            .task { await loadLiveStatus() }
            .alert("退还转账？", isPresented: $confirmRefuse) {
                Button("确认退还", role: .destructive) { Task { await performTransfer("refuse") } }
                Button("取消", role: .cancel) {}
            } message: {
                Text("退还后资金将原路退回给对方。")
            }
        }
    }

    private var navigationTitle: String {
        switch card.kind {
        case "redPacket": return "微信红包"
        case "groupAA": return "群收款详情"
        default: return "微信转账"
        }
    }

    private var summarySection: some View {
        Section {
            if let amount = card.amountText {
                HStack {
                    Text("金额")
                    Spacer()
                    Text(verbatim: amount).font(.title3.bold().monospacedDigit())
                }
            }
            if let title = card.title {
                HStack {
                    Text(card.kind == "redPacket" ? "祝福语" : "说明")
                    Spacer()
                    Text(verbatim: title).foregroundStyle(.secondary)
                }
            }
            if let invalid = card.invalidTime, invalid > 0 {
                HStack {
                    Text("过期时间")
                    Spacer()
                    Text(Date(timeIntervalSince1970: TimeInterval(invalid)), format: .dateTime.month().day().hour().minute())
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
            }
        }
    }

    @ViewBuilder
    private var redPacketSection: some View {
        Section("红包状态") {
            if let cover {
                if let sender = packetSender(cover) {
                    LabeledContent("发送人") { Text(verbatim: sender) }
                }
                if let wish = cover.wishing, !wish.isEmpty, wish != card.title {
                    Text(verbatim: wish)
                }
                if let extra = packetNotice(cover.extraMessage), extra != cover.wishing, extra != cover.status {
                    Text(verbatim: extra).font(.footnote).foregroundStyle(.secondary)
                }
                let label = cover.statusLabel(group: message.threadID.hasSuffix("@chatroom"), outgoing: message.outgoing)
                if let label { Text(LocalizedStringKey(label)) }
                if let status = cover.status, !status.isEmpty, status != label { Text(verbatim: status) }
                switch cover.outcome {
                case .available:
                    Button { Task { await openRedPacket() } } label: {
                        Label("拆红包", systemImage: "gift.fill").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent).tint(.red)
                    .disabled(acting || loading || packetProblem != nil || workspace?.phase != .connected)
                case .opened, .settled: EmptyView()
                case .unavailable:
                    if label == nil || label == "未领取" { Text("当前不可领取") }
                case .refused: Text("服务端拒绝了红包请求。")
                case .realName: Text("请在微信中完成实名认证。")
                case .intercepted: Text("红包领取受限，请在微信中核实。")
                case .phone: Text("请在手机微信中继续处理。")
                case .notSubmitted: Text("未能核验红包，未提交领取请求。")
                case .unknown: Text("领取结果待核实，请刷新状态，不要重复领取。").foregroundStyle(.orange)
                case .detail: EmptyView()
                }
                if cover.canViewDetail == true, cover.outcome != .unknown, detail == nil, !loading, !acting {
                    Button("查看领取明细") { Task { await moreClaims(nil) } }
                        .disabled(loading || acting)
                }
                if cover.outcome == .opened, let amount = detail?.amount ?? cover.amount, amount > 0 {
                    LabeledContent("已领取金额", value: yuan(amount)).foregroundStyle(.red)
                }
            }
            if acting { ProgressView("正在拆红包…") }
            if loading {
                if cover == nil { ProgressView("正在核验红包状态…") }
                else { ProgressView("正在加载领取明细…") }
            }
            if card.protectedPacket != nil, workspace != nil, packetProblem?.allowsRefresh != false {
                Button("刷新红包状态") { Task { await loadLiveStatus() } }
                    .disabled(loading || acting)
            }
        }
        if let detail {
            Section("领取明细") {
                if let title = detail.headTitle, !title.isEmpty {
                    Text(verbatim: title).font(.headline)
                }
                if let note = packetNotice(detail.changeWording) {
                    Text(verbatim: note).font(.footnote).foregroundStyle(.secondary)
                }
                if let count = detail.received, let total = detail.total, total > 0 {
                    LabeledContent("领取份数", value: "\(count) / \(total)")
                }
                if let sum = detail.receivedAmount, let total = detail.totalAmount, total > 0 {
                    LabeledContent("已领金额 / 总额", value: "\(yuan(sum)) / \(yuan(total))")
                }
                let claims = detail.records ?? []
                if claims.isEmpty, detail.received == 0, detail.page == nil,
                   cover?.outcome != .opened, cover?.hbStatus != 4 {
                    Text("还没有人领取这个红包。").foregroundStyle(.secondary)
                }
                ForEach(claims.indices, id: \.self) { index in
                    claimRow(claims[index])
                }
                if let page = detail.page {
                    Button("加载更多领取记录") { Task { await moreClaims(page) } }
                        .disabled(loading || acting)
                }
            }
        }
    }

    private func localPaymentName(_ username: String?) -> String? {
        guard let id = username, DirectoryCache.validID(id) else { return nil }
        if id == store.snapshot.account { return AppLanguage.text("我") }
        if let member = store.profileForMember(id, in: message.threadID),
           !member.title.isEmpty, member.title != id { return member.title }
        let name = store.localConversationDisplayName(id)
        return name.isEmpty || name == id ? nil : name
    }

    private func packetSender(_ value: RedPacketReply) -> String? {
        if let sender = value.sender, !sender.isEmpty { return sender }
        if value.isSender == true || message.outgoing { return AppLanguage.text("我") }
        return localPaymentName(value.senderID) ?? localPaymentName(message.groupSenderID)
            ?? (message.threadID.hasSuffix("@chatroom") ? nil : localPaymentName(message.threadID))
    }

    private func packetNotice(_ raw: String?) -> String? {
        guard var text = raw, !text.isEmpty else { return nil }
        if let cover, let name = packetSender(cover) {
            for id in [cover.senderID, message.groupSenderID, message.threadID].compactMap({ $0 })
                where !id.isEmpty && id.utf8.count <= 128 {
                text = text.replacingOccurrences(of: "$\(id)$", with: name)
            }
        }
        return text.contains("wxid_") ? nil : text
    }

    private func claimName(_ item: RedPacketReply.Claim) -> String {
        if !item.name.isEmpty { return item.name }
        return localPaymentName(item.username) ?? AppLanguage.text("好友")
    }

    private func claimRow(_ item: RedPacketReply.Claim) -> some View {
        HStack(alignment: .top) {
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: claimName(item))
                if !item.time.isEmpty {
                    Group {
                        if let raw = Int64(item.time), raw > 0, raw < 100_000_000_000_000 {
                            let seconds = raw >= 100_000_000_000 ? Double(raw) / 1000 : Double(raw)
                            Text(Date(timeIntervalSince1970: seconds), format: .dateTime.month().day().hour().minute().second())
                        } else {
                            Text(verbatim: item.time)
                        }
                    }
                    .font(.caption).foregroundStyle(.secondary)
                }
            }
            Spacer()
            VStack(alignment: .trailing, spacing: 4) {
                Text(verbatim: yuan(item.amount)).monospacedDigit()
                if let tips = item.gameTips, !tips.isEmpty {
                    Label { Text(verbatim: tips) } icon: { Image(systemName: "crown.fill") }
                        .font(.caption).foregroundStyle(.orange)
                }
            }
        }
    }

    private func yuan(_ amount: Int64) -> String {
        String(format: "¥%.2f", Double(amount) / 100)
    }

    private var effectiveTransferStatus: UInt8 {
        card.transferStatus(store.effectivePaymentState(for: message))
    }

    private func transferStatusText(_ status: Int) -> String? {
        switch status {
        case 2000: return message.outgoing ? AppLanguage.text("待对方收款") : AppLanguage.text("待你确认收款")
        case 2001: return message.outgoing ? AppLanguage.text("对方已收款") : AppLanguage.text("已收款")
        case 2002: return AppLanguage.text("已退还")
        case 2003: return AppLanguage.text("已过期")
        case 2004: return AppLanguage.text("已收款（延迟到账）")
        case 2005: return AppLanguage.text("已关闭")
        default: return nil
        }
    }

    @ViewBuilder
    private var transferSection: some View {
        Section("转账操作与状态") {
            if loading {
                ProgressView("正在查询转账状态…")
            } else {
                if let desc = reply?.status_desc, !desc.isEmpty {
                    Text(verbatim: desc).font(.subheadline)
                } else if let status = reply?.trans_status, let mapped = transferStatusText(status) {
                    Text(mapped).font(.subheadline)
                } else if effectiveTransferStatus == 3 {
                    Label(message.outgoing ? "对方已收款" : "已收款", systemImage: "checkmark.circle.fill")
                        .font(.subheadline)
                        .foregroundStyle(.green)
                } else if effectiveTransferStatus == 4 {
                    Text("已退还").font(.subheadline)
                } else if effectiveTransferStatus == 2 {
                    Text("已过期").font(.subheadline)
                }
                if let fee = reply?.fee, fee > 0 {
                    HStack {
                        Text("核验金额")
                        Spacer()
                        Text(String(format: "¥%.2f", Double(fee) / 100.0)).monospacedDigit()
                    }
                }
                let canAct = !message.outgoing && card.protectedPacket != nil && workspace != nil &&
                    reply?.retcode == 0 && reply?.trans_status == 2000 && [0, 1, 7].contains(effectiveTransferStatus)
                if canAct {
                    Button {
                        Task { await performTransfer("confirm") }
                    } label: {
                        if acting { ProgressView("正在确认收款…") }
                        else { Label("确认收款", systemImage: "checkmark.circle.fill").frame(maxWidth: .infinity) }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.orange)
                    .disabled(acting)

                    Button(role: .destructive) {
                        confirmRefuse = true
                    } label: {
                        Label("退还", systemImage: "arrow.uturn.left").frame(maxWidth: .infinity)
                    }
                    .disabled(acting)
                }
                if !needsSigningKey, card.protectedPacket != nil, workspace != nil {
                    Button(reply == nil ? "查询转账状态" : "刷新转账状态") { Task { await loadLiveStatus() } }
                        .font(.footnote)
                        .disabled(loading || acting)
                }
            }
        }
    }

    private var groupAASection: some View {
        Section("群收款详情") {
            if loading {
                ProgressView("正在查询群收款状态…")
            } else if let aa = aaDetail {
                let stateText = switch aa.state {
                case 2: AppLanguage.text("已收齐")
                case 3: AppLanguage.text("已停止收款")
                case 4: AppLanguage.text("已过期")
                default: AppLanguage.text("收款中")
                }
                HStack {
                    Text(AppLanguage.text("收款状态"))
                    Spacer()
                    Text(stateText)
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(aa.state == 2 ? .green : (aa.state == 1 ? .orange : .secondary))
                }
                HStack {
                    Text(AppLanguage.text("收款进度"))
                    Spacer()
                    Text("\(aa.paidNum)/\(aa.planNum) 人 · \(yuan(Int64(aa.paidAmount))) / \(yuan(Int64(aa.planAmount)))")
                        .font(.subheadline.monospacedDigit())
                }
                if aa.roleTotalAmount > 0 {
                    HStack {
                        Text(aa.role == 1 ? AppLanguage.text("我发起总金额") : AppLanguage.text("我需付款"))
                        Spacer()
                        Text(yuan(Int64(aa.roleTotalAmount)))
                            .font(.subheadline.weight(.semibold).monospacedDigit())
                    }
                }
                if !aa.payers.isEmpty {
                    let members = store.roster(for: message.threadID)?.members ?? []
                    ForEach(aa.payers) { payer in
                        let payerLabel: String = {
                            if store.isSelfAccount(payer.payerUsername) { return "我" }
                            if let member = members.first(where: { $0.id == payer.payerUsername }),
                               !member.displayName.isEmpty {
                                return member.displayName
                            }
                            if let chat = store.chats.first(where: { $0.id == payer.payerUsername }),
                               !chat.title.isEmpty {
                                return chat.title
                            }
                            return payer.payerUsername
                        }()
                        HStack {
                            Text(payerLabel)
                                .font(.subheadline)
                            Spacer()
                            VStack(alignment: .trailing, spacing: 2) {
                                Text(yuan(Int64(payer.totalPayAmount)))
                                    .font(.subheadline.monospacedDigit())
                                Text(payer.payState == 2 ? AppLanguage.text("已付款") : (payer.payState == 3 ? AppLanguage.text("已退款") : AppLanguage.text("待付款")))
                                    .font(.caption2)
                                    .foregroundStyle(payer.payState == 2 ? .green : .secondary)
                            }
                        }
                    }
                }
            } else {
                if let role = card.groupAARole {
                    let roleText = switch role {
                    case "creator": "我发起的群收款（成员付款后将自动入账）"
                    case "payer": "我列为本笔群收款的付款人"
                    default: "原消息未将本账号列为付款人"
                    }
                    Text(roleText).font(.subheadline)
                }
                if let count = card.payerCount, count > 0 {
                    Text("参与人数：\(count) 人").font(.caption).foregroundStyle(.secondary)
                }
            }
            if card.protectedPacket != nil, workspace != nil {
                Button(aaDetail == nil ? AppLanguage.text("查询群收款状态") : AppLanguage.text("刷新群收款状态")) {
                    Task { await loadLiveStatus() }
                }
                .font(.footnote)
                .disabled(loading)
            }
            Text("群收款付款需在官方微信客户端使用支付密码/面容确认。")
                .font(.caption)
                .foregroundStyle(.secondary)
        }
    }

    private func showPacketProblem(_ problem: RedPacketProblem) {
        packetProblem = problem
        if problem != .temporary {
            cover = nil
            detail = nil
        }
        switch problem {
        case .unsupported: errorMessage = AppLanguage.text("此消息不是可在这里拆开的普通红包。")
        case .signedOut: errorMessage = AppLanguage.text("登录已失效，请重新登录后查看红包。")
        case .offline: errorMessage = AppLanguage.text("账号已断开，请重新连接后刷新红包状态。")
        case .temporary: errorMessage = AppLanguage.text("暂时无法核验红包，请稍后刷新状态。")
        }
    }

    private func loadLiveStatus() async {
        guard let workspace else {
            if card.kind == "redPacket" { showPacketProblem(.offline) }
            else { errorMessage = "当前账户未连接，暂无法查询状态。" }
            return
        }
        guard let packet = card.protectedPacket else {
            errorMessage = "该历史消息同步于旧版本，缺少原始报文，暂无法查询或操作；新收发的转账/红包/群收款可直接查询。"
            return
        }
        guard !loading, !acting else { return }
        loading = true
        errorMessage = nil
        defer { loading = false }
        do {
            if card.kind == "redPacket" {
                packetProblem = nil
                cover = nil
                detail = nil
                let check = try await workspace.redPacket(.check, message: message, store: store)
                await applyCover(check, workspace: workspace)
            } else if card.kind == "groupAA" {
                switch await workspace.fetchGroupAADetail(peer: message.threadID, messageID: message.id, packet: packet) {
                case .success(let fetched):
                    aaDetail = fetched
                    if fetched.retcode != 0, !fetched.retmsg.isEmpty {
                        errorMessage = fetched.retmsg
                    } else if PaymentUpdate.validKey(fetched.paymentKey) {
                        let update = PaymentUpdate(
                            thread: message.threadID,
                            key: fetched.paymentKey,
                            sourceID: message.id,
                            sequence: nil,
                            stamp: UInt32(max(1, Int(Date().timeIntervalSince1970))),
                            kind: .groupAA,
                            status: UInt8(clamping: max(1, min(4, fetched.state))),
                            receive: (1...3).contains(fetched.roleState) ? UInt8(fetched.roleState) : nil
                        )
                        store.recordLocalPaymentObservation(update)
                    }
                case .failure(let err):
                    errorMessage = err.message
                }
            } else if card.kind == "transfer" {
                let (key, query) = try await workspace.transferQuery(
                    peer: message.threadID,
                    messageID: message.id,
                    packet: packet,
                    signingKey: WCPaySignKeyStore.readOrInitialize()
                )
                reply = query
                syncTransferState(key: key, reply: query)
                if let ret = query.retcode, ret != 0, let msg = query.retmsg, !msg.isEmpty {
                    errorMessage = msg
                }
            }
        } catch PaymentRPCError.signingKeyNotConfigured {
            needsSigningKey = true
            errorMessage = "尚未配置本机 WCPaySign 签名密钥，无法发起转账查询或收款。"
        } catch PaymentRPCError.serviceError(let reason) {
            errorMessage = "服务返回错误：\(reason)"
        } catch {
            if card.kind == "redPacket" { showPacketProblem(error as? RedPacketProblem ?? .temporary) }
            else { errorMessage = "暂时无法获取最新状态，请稍后重试。" }
        }
    }

    private func openRedPacket() async {
        guard let workspace, cover?.outcome == .available, packetProblem == nil, !acting, !loading else { return }
        acting = true
        detail = nil
        cover = nil
        errorMessage = nil
        defer { acting = false }
        do {
            let result = try await workspace.redPacket(.open, message: message, store: store)
            await applyCover(result, workspace: workspace)
        } catch let problem as RedPacketProblem {
            showPacketProblem(problem)
        } catch {
            errorMessage = AppLanguage.text("领取结果待核实，请刷新状态，不要重复领取。")
        }
    }

    private func applyCover(_ result: RedPacketReply, workspace: NativeWorkspace) async {
        cover = result
        guard result.outcome != .unknown else { return }
        syncRedPacketState(result)
        if result.records?.isEmpty == false { detail = result }
        if result.showDetail == true {
            await loadClaims(nil, workspace: workspace)
        }
    }

    private func moreClaims(_ page: RedPacketReply.Page?) async {
        guard let workspace, !acting, !loading, let cover, cover.outcome != .unknown,
              cover.canViewDetail == true || cover.showDetail == true,
              detail?.page == page, page != nil || detail == nil else { return }
        loading = true
        defer { loading = false }
        await loadClaims(page, workspace: workspace)
    }

    private func loadClaims(_ page: RedPacketReply.Page?, workspace: NativeWorkspace) async {
        errorMessage = nil
        do {
            let result = try await workspace.redPacket(.detail(page), message: message, store: store)
            guard result.outcome == .detail, result.records != nil else {
                errorMessage = AppLanguage.text("暂时无法加载领取明细。")
                return
            }
            packetProblem = nil
            cover = cover?.applyingReceipt(result)
            syncRedPacketState(result)
            // An open receipt can contain totals but no rows. Keep those totals
            // without hiding the read-only retry button if the first page fails.
            detail = (detail ?? cover)?.mergingDetail(result, append: page != nil) ?? result
        } catch let problem as RedPacketProblem where problem != .temporary {
            showPacketProblem(problem)
        } catch {
            errorMessage = AppLanguage.text("暂时无法加载领取明细。")
        }
    }

    private func performTransfer(_ op: String) async {
        guard let workspace, let packet = card.protectedPacket, !acting, !loading,
              !message.outgoing, [0, 1, 7].contains(effectiveTransferStatus),
              reply?.retcode == 0, reply?.trans_status == 2000,
              op == "confirm" || op == "refuse" else { return }
        acting = true
        reply = nil // A fresh status check is required after an uncertain handoff.
        errorMessage = nil
        defer { acting = false }
        do {
            let signingKey = WCPaySignKeyStore.readOrInitialize()
            let (key, res) = try await workspace.transferAction(
                peer: message.threadID,
                messageID: message.id,
                packet: packet,
                op: op,
                signingKey: signingKey
            )
            reply = res
            guard let ret = res.retcode else {
                errorMessage = AppLanguage.text("操作结果待确认，请刷新转账状态。")
                return
            }
            if ret != 0 {
                errorMessage = res.retmsg?.isEmpty == false ? res.retmsg! : "转账操作返回错误 (\(ret))"
                return
            }
            syncTransferState(key: key, reply: res, forcedOp: op)
            if let (qKey, latest) = try? await workspace.transferQuery(
                peer: message.threadID,
                messageID: message.id,
                packet: packet,
                signingKey: signingKey
            ) {
                reply = latest
                syncTransferState(key: qKey, reply: latest)
            }
        } catch PaymentRPCError.signingKeyNotConfigured {
            needsSigningKey = true
            errorMessage = "尚未配置本机 WCPaySign 签名密钥。"
        } catch PaymentRPCError.serviceError(let reason) {
            errorMessage = "服务返回错误：\(reason)"
        } catch {
            errorMessage = AppLanguage.text("操作结果待确认，请刷新转账状态。")
        }
    }

    private func syncRedPacketState(_ reply: RedPacketReply) {
        guard let key = message.applicationMessage?.paymentKey else { return }
        let recInt: Int
        if reply.outcome == .opened || reply.receiveStatus == 2 {
            recInt = 2
        } else if let r = reply.receiveStatus, (0...2).contains(r) {
            recInt = r
        } else {
            return
        }
        let statusInt: Int
        if let s = reply.hbStatus, (3...6).contains(s) {
            statusInt = s
        } else if reply.hbStatus == 2 || recInt == 2 {
            statusInt = 3
        } else {
            return
        }
        let update = PaymentUpdate(
            thread: message.threadID,
            key: key,
            sourceID: message.id,
            sequence: nil,
            stamp: UInt32(max(1, Int(Date().timeIntervalSince1970))),
            kind: .redPacket,
            status: UInt8(statusInt),
            receive: UInt8(recInt)
        )
        store.recordLocalPaymentObservation(update)
    }

    private func syncTransferState(key: String, reply: PaymentServiceReply, forcedOp: String? = nil) {
        guard reply.retcode == 0 else { return }
        let status: UInt8
        if let forcedOp {
            guard forcedOp == "confirm" || forcedOp == "refuse" else { return }
            status = forcedOp == "confirm" ? 3 : 4
        } else {
            // A pending or unknown query must not roll back a terminal observation.
            guard let subtype = reply.paySubType, (2...6).contains(subtype) else { return }
            status = UInt8(subtype)
        }
        let update = PaymentUpdate(
            thread: message.threadID,
            key: key,
            sourceID: message.id,
            sequence: nil,
            stamp: UInt32(max(1, Int(Date().timeIntervalSince1970))),
            kind: .transfer,
            status: status,
            receive: nil
        )
        store.recordLocalPaymentObservation(update)
    }
}

struct WCPaySignKeySettingsRow: View {
    @State private var keyInput = ""
    @State private var storedKey = loadKeyState()
    @State private var feedback: String?
    @State private var confirmClearCustomKey = false

    private static func loadKeyState() -> String? {
        _ = WCPaySignKeyStore.readOrInitialize()
        return WCPaySignKeyStore.read()
    }

    private var isCustomKey: Bool {
        storedKey.map { $0.uppercased() != WCPaySignKeyStore.defaultKey } ?? false
    }

    private var statusText: String {
        guard let storedKey, !storedKey.isEmpty else {
            return AppLanguage.text("未配置（点击恢复默认可重新写入）")
        }
        return isCustomKey
            ? AppLanguage.text("当前使用自定义密钥（已保存至设备钥匙串）")
            : AppLanguage.text("当前使用内置默认密钥（已保存至设备钥匙串）")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(statusText)
                .font(.caption)
                .foregroundStyle(.secondary)
            SecureField(AppLanguage.text("输入自定义 32 位十六进制密钥（可选）"), text: $keyInput)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .font(.caption.monospaced())
            HStack {
                Button(AppLanguage.text("保存")) {
                    let trimmed = keyInput.trimmingCharacters(in: .whitespacesAndNewlines)
                    if trimmed.isEmpty {
                        if isCustomKey {
                            confirmClearCustomKey = true
                        } else if storedKey != nil {
                            feedback = AppLanguage.text("请输入 32 位十六进制自定义密钥。")
                        } else {
                            feedback = AppLanguage.text("当前未保存自定义密钥。")
                        }
                        return
                    }
                    if WCPaySignKeyStore.save(trimmed) {
                        storedKey = WCPaySignKeyStore.read()
                        keyInput = ""
                        feedback = isCustomKey
                            ? AppLanguage.text("已保存自定义密钥到本机钥匙串。")
                            : AppLanguage.text("已保存到本机钥匙串。")
                    } else {
                        feedback = AppLanguage.text("格式无效：需要 32 位十六进制字符。")
                    }
                }
                .buttonStyle(.borderedProminent)
                Button(AppLanguage.text("恢复默认")) {
                    _ = WCPaySignKeyStore.save(WCPaySignKeyStore.defaultKey)
                    storedKey = WCPaySignKeyStore.read()
                    keyInput = ""
                    feedback = AppLanguage.text("已恢复默认密钥并保存到钥匙串。")
                }
                .buttonStyle(.bordered)
                if isCustomKey {
                    Button(AppLanguage.text("清除"), role: .destructive) {
                        confirmClearCustomKey = true
                    }
                    .buttonStyle(.bordered)
                }
            }
            if let feedback, !feedback.isEmpty {
                Text(verbatim: feedback).font(.caption2).foregroundStyle(.secondary)
            }
        }
        .alert(AppLanguage.text("清除自定义支付密钥？"), isPresented: $confirmClearCustomKey) {
            Button(AppLanguage.text("清除密钥"), role: .destructive) {
                if WCPaySignKeyStore.save("") {
                    storedKey = WCPaySignKeyStore.read()
                    keyInput = ""
                    feedback = AppLanguage.text("已清除自定义密钥。")
                }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        } message: {
            Text(AppLanguage.text("清除后将不再保留你保存的自定义 32 位密钥，需要时可重新输入或恢复默认密钥。"))
        }
    }
}
