import AudioToolbox
import EventKit
import SwiftUI
import UserNotifications

// MARK: - 隐藏会话（不删记录）

@MainActor
@Observable
final class HiddenConversationsStore {
    static let shared = HiddenConversationsStore()

    var hiddenIDs: Set<String> = []

    @ObservationIgnored private let defaultsKey = "xiaomei.hiddenConversations.v1"

    private init() {
        let saved = UserDefaults.standard.stringArray(forKey: defaultsKey) ?? []
        hiddenIDs = Set(saved.filter { !$0.isEmpty })
    }

    func isHidden(_ peer: String) -> Bool {
        hiddenIDs.contains(peer)
    }

    func setHidden(_ peer: String, hidden: Bool) {
        let trimmed = peer.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        if hidden {
            hiddenIDs.insert(trimmed)
        } else {
            hiddenIDs.remove(trimmed)
        }
        persist()
    }

    func unhideIfNeeded(for peer: String) {
        if hiddenIDs.remove(peer) != nil {
            persist()
        }
    }

    private func persist() {
        UserDefaults.standard.set(Array(hiddenIDs).sorted(), forKey: defaultsKey)
    }
}

@MainActor
struct HiddenConversationsManagerSheet: View {
    let workspace: NativeWorkspace
    let store: DemoStore
    @Environment(\.dismiss) private var dismiss
    @State private var hiddenStore = HiddenConversationsStore.shared

    init(workspace: NativeWorkspace, store: DemoStore) {
        self.workspace = workspace
        self.store = store
    }

    private var sortedIDs: [String] {
        hiddenStore.hiddenIDs.sorted()
    }

    private func resolvedChat(for id: String) -> Chat {
        if let existing = store.chats.first(where: { $0.id == id }) {
            return existing
        }
        if let contact = store.snapshot.directory?.contacts[id] {
            return Chat(
                id: id,
                title: contact.displayName,
                symbol: id.hasSuffix("@chatroom") ? "person.2.fill" : "person.crop.circle",
                tint: 0,
                group: id.hasSuffix("@chatroom")
            )
        }
        return Chat(
            id: id,
            title: id,
            symbol: id.hasSuffix("@chatroom") ? "person.2.fill" : "person.crop.circle",
            tint: 0,
            group: id.hasSuffix("@chatroom")
        )
    }

    var body: some View {
        NavigationStack {
            Group {
                if sortedIDs.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("暂无隐藏会话"),
                        systemImage: "eye.slash",
                        description: Text(AppLanguage.text("在聊天设置中开启「隐藏该聊天」后，会话入口会暂时隐藏，所有本地与微信端聊天记录均完整保留。"))
                    )
                } else {
                    List {
                        Section {
                            ForEach(sortedIDs, id: \.self) { id in
                                let chat = resolvedChat(for: id)
                                HStack(spacing: 12) {
                                    Avatar(
                                        chat: chat,
                                        size: 40,
                                        store: store,
                                        workspace: workspace,
                                        room: chat.group ? chat.id : nil
                                    )
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(store.currentTitle(chat))
                                            .font(.body)
                                            .lineLimit(1)
                                        if store.currentTitle(chat) != id {
                                            Text(id)
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                                .lineLimit(1)
                                        }
                                    }
                                    Spacer()
                                    Button(AppLanguage.text("恢复显示")) {
                                        hiddenStore.setHidden(id, hidden: false)
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .controlSize(.small)
                                }
                                .padding(.vertical, 2)
                            }
                        } header: {
                            Text(AppLanguage.text("已隐藏的聊天（\(sortedIDs.count)）"))
                        } footer: {
                            Text(AppLanguage.text("仅隐藏会话入口，不删除任何聊天记录；恢复显示后可立即查看完整历史消息。收到对方新消息时也会自动恢复显示。"))
                        }
                    }
                    .listStyle(.insetGrouped)
                }
            }
            .navigationTitle(AppLanguage.text("隐藏会话管理"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("完成")) { dismiss() }
                }
            }
        }
    }
}

// MARK: - 3 小时强提醒

struct ForcePushAlertBanner: Identifiable, Equatable, Sendable {
    let id: UUID
    let peer: String
    let senderName: String
    let preview: String
    let receivedAt: Date
}

@MainActor
@Observable
final class ForcePushStore {
    static let shared = ForcePushStore()

    var activeDeadlines: [String: Date] = [:]
    var activeAlertBanner: ForcePushAlertBanner?

    @ObservationIgnored private let defaultsKey = "xiaomei.forcePushDeadlines.v1"

    private init() {
        loadFromDefaults()
    }

    func isActive(for peer: String) -> Bool {
        guard let deadline = activeDeadlines[peer] else { return false }
        return deadline > Date()
    }

    func remainingText(for peer: String) -> String? {
        guard let deadline = activeDeadlines[peer] else { return nil }
        let remaining = Int(deadline.timeIntervalSinceNow)
        guard remaining > 0 else { return nil }
        let hours = remaining / 3600
        let minutes = (remaining % 3600) / 60
        let seconds = remaining % 60
        if hours > 0 {
            return AppLanguage.text("剩余 \(hours) 小时 \(minutes) 分钟")
        }
        if minutes > 0 {
            return AppLanguage.text("剩余 \(minutes) 分钟 \(seconds) 秒")
        }
        return AppLanguage.text("剩余 \(seconds) 秒")
    }

    func refreshFromServer(workspace: NativeWorkspace) async {
        pruneExpired()
        switch await workspace.callForcePushAction("list") {
        case .success(let reply):
            let now = Date()
            var next: [String: Date] = [:]
            for item in reply.items where !item.username.isEmpty {
                let deadline = Date(timeIntervalSince1970: TimeInterval(item.expiredTime))
                if deadline > now {
                    next[item.username] = deadline
                }
            }
            activeDeadlines = next
            persist()
        case .failure:
            break
        }
    }

    func toggle(peer: String, workspace: NativeWorkspace, enable: Bool, desc: String? = nil) async -> Result<Void, MobileFeatureError> {
        pruneExpired()
        let action = enable ? "add" : "remove"
        switch await workspace.callForcePushAction(
            action,
            username: peer,
            durationSecs: enable ? 10800 : nil,
            desc: desc
        ) {
        case .success(let reply):
            if enable {
                if let matched = reply.items.first(where: { $0.username == peer }),
                   matched.expiredTime > 0 {
                    let serverDate = Date(timeIntervalSince1970: TimeInterval(matched.expiredTime))
                    activeDeadlines[peer] = serverDate > Date() ? serverDate : Date().addingTimeInterval(10800)
                } else {
                    activeDeadlines[peer] = Date().addingTimeInterval(10800)
                }
            } else {
                activeDeadlines.removeValue(forKey: peer)
            }
            pruneExpired()
            persist()
            return .success(())
        case .failure(let err):
            return .failure(err)
        }
    }

    func triggerIfActive(for peer: String, senderName: String, preview: String) {
        pruneExpired()
        guard isActive(for: peer) else { return }
        activeAlertBanner = ForcePushAlertBanner(
            id: UUID(),
            peer: peer,
            senderName: senderName.isEmpty ? peer : senderName,
            preview: preview.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                ? AppLanguage.text("发来一条新消息")
                : preview,
            receivedAt: Date()
        )
        AudioServicesPlaySystemSound(1005)
        AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
    }

    func dismissAlert() {
        activeAlertBanner = nil
    }

    private func pruneExpired() {
        let now = Date()
        let filtered = activeDeadlines.filter { $0.value > now }
        if filtered.count != activeDeadlines.count {
            activeDeadlines = filtered
            persist()
        }
    }

    private func loadFromDefaults() {
        guard let raw = UserDefaults.standard.dictionary(forKey: defaultsKey) as? [String: Double] else {
            activeDeadlines = [:]
            return
        }
        let now = Date()
        var loaded: [String: Date] = [:]
        for (peer, ts) in raw {
            let date = Date(timeIntervalSince1970: ts)
            if date > now {
                loaded[peer] = date
            }
        }
        activeDeadlines = loaded
        if loaded.count != raw.count {
            persist()
        }
    }

    private func persist() {
        let raw = activeDeadlines.mapValues { $0.timeIntervalSince1970 }
        UserDefaults.standard.set(raw, forKey: defaultsKey)
    }
}

@MainActor
struct ForcePushBannerOverlay: View {
    var onOpenPeer: (String) -> Void
    @State private var store = ForcePushStore.shared

    var body: some View {
        if let banner = store.activeAlertBanner {
            ZStack {
                Color.black.opacity(0.65)
                    .ignoresSafeArea()
                    .onTapGesture {
                        store.dismissAlert()
                    }

                VStack(spacing: 18) {
                    VStack(spacing: 10) {
                        ZStack {
                            Circle()
                                .fill(Color.orange.opacity(0.18))
                                .frame(width: 68, height: 68)
                            Image(systemName: "bell.and.waves.left.and.right.fill")
                                .font(.system(size: 30, weight: .bold))
                                .foregroundStyle(.orange)
                        }

                        Text(AppLanguage.text("强提醒来信"))
                            .font(.caption.weight(.bold))
                            .foregroundStyle(.orange)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(Color.orange.opacity(0.14), in: Capsule())

                        Text(banner.senderName)
                            .font(.title2.bold())
                            .foregroundStyle(.primary)
                            .multilineTextAlignment(.center)

                        Text(banner.receivedAt.formatted(date: .omitted, time: .shortened))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }

                    Text(banner.preview)
                        .font(.body)
                        .foregroundStyle(.primary)
                        .multilineTextAlignment(.center)
                        .lineLimit(4)
                        .padding(14)
                        .frame(maxWidth: .infinity)
                        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))

                    if let remaining = store.remainingText(for: banner.peer) {
                        Label(
                            AppLanguage.text("3 小时强提醒生效中（\(remaining)）"),
                            systemImage: "clock.badge.checkmark"
                        )
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    }

                    VStack(spacing: 10) {
                        Button {
                            let peer = banner.peer
                            store.dismissAlert()
                            onOpenPeer(peer)
                        } label: {
                            Label(AppLanguage.text("立即查看"), systemImage: "bubble.left.and.text.bubble.right.fill")
                                .font(.headline)
                                .frame(maxWidth: .infinity, minHeight: 46)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(.green)

                        Button {
                            store.dismissAlert()
                        } label: {
                            Text(AppLanguage.text("我知道了"))
                                .font(.subheadline.weight(.medium))
                                .frame(maxWidth: .infinity, minHeight: 42)
                        }
                        .buttonStyle(.bordered)
                    }
                }
                .padding(22)
                .frame(maxWidth: 360)
                .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 24, style: .continuous)
                        .strokeBorder(Color.orange.opacity(0.45), lineWidth: 1.5)
                )
                .shadow(color: .black.opacity(0.3), radius: 24, y: 12)
                .padding(.horizontal, 24)
            }
            .transition(.opacity.combined(with: .scale(scale: 0.96)))
            .zIndex(999)
        }
    }
}

// MARK: - 消息日程提醒 & 系统日历/提醒事项联动

struct LocalScheduleReminderItem: Codable, Identifiable, Equatable, Sendable {
    let id: String
    var title: String
    var desc: String
    var chatName: String
    var triggerDate: Date
    var isCompleted: Bool
    var isRemote: Bool
}

@MainActor
struct ScheduleRemindersCenterSheet: View {
    let workspace: NativeWorkspace?
    let peer: String?
    let initialTitle: String?

    @Environment(\.dismiss) private var dismiss

    @State private var title: String
    @State private var detailText: String = ""
    @State private var chatName: String
    @State private var triggerDate: Date = Date().addingTimeInterval(3600)
    @State private var items: [LocalScheduleReminderItem] = []
    @State private var loading = false
    @State private var saving = false
    @State private var statusMessage: String?
    @State private var statusIsError = false

    private let localStorageKey = "xiaomei.scheduleReminders.v1"
    private let dismissedRemoteKey = "xiaomei.scheduleReminders.dismissedRemote.v1"

    init(workspace: NativeWorkspace?, peer: String? = nil, initialTitle: String? = nil) {
        self.workspace = workspace
        self.peer = peer
        self.initialTitle = initialTitle
        _title = State(initialValue: initialTitle?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "")
        _chatName = State(initialValue: peer?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "")
    }

    var body: some View {
        NavigationStack {
            List {
                if let statusMessage {
                    Section {
                        Label(statusMessage, systemImage: statusIsError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                            .font(.footnote)
                            .foregroundStyle(statusIsError ? .orange : .green)
                    }
                }

                Section(AppLanguage.text("新建消息日程提醒")) {
                    TextField(AppLanguage.text("提醒标题（必填）"), text: $title)
                    TextField(AppLanguage.text("备注内容（可选）"), text: $detailText)
                    TextField(AppLanguage.text("关联会话 ID（可选）"), text: $chatName)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    DatePicker(AppLanguage.text("提醒时间"), selection: $triggerDate)

                    Button {
                        Task { await createReminder() }
                    } label: {
                        if saving {
                            ProgressView()
                        } else {
                            Label(AppLanguage.text("保存消息日程提醒"), systemImage: "bell.badge.fill")
                        }
                    }
                    .disabled(saving || title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                    HStack(spacing: 10) {
                        Button {
                            let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !trimmed.isEmpty else { return }
                            Task {
                                await addToSystemCalendar(
                                    title: trimmed,
                                    notes: combinedNotes(detail: detailText, chat: chatName),
                                    startDate: triggerDate
                                )
                            }
                        } label: {
                            Label(AppLanguage.text("添加到系统日历"), systemImage: "calendar.badge.plus")
                                .font(.footnote.weight(.medium))
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .disabled(title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                        Button {
                            let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !trimmed.isEmpty else { return }
                            Task {
                                await addToSystemReminders(
                                    title: trimmed,
                                    notes: combinedNotes(detail: detailText, chat: chatName),
                                    dueDate: triggerDate
                                )
                            }
                        } label: {
                            Label(AppLanguage.text("添加到系统提醒事项"), systemImage: "checklist")
                                .font(.footnote.weight(.medium))
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .disabled(title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    .padding(.vertical, 2)
                }

                Section {
                    if loading && items.isEmpty {
                        ProgressView(AppLanguage.text("正在同步微信提醒…"))
                    } else if items.isEmpty {
                        ContentUnavailableView(
                            AppLanguage.text("暂无日程提醒"),
                            systemImage: "calendar.badge.clock",
                            description: Text(AppLanguage.text("可在上方创建提醒，或长按聊天消息选择「提醒/日程」，并一键同步到系统日历与提醒事项。"))
                        )
                    } else {
                        ForEach(items) { item in
                            VStack(alignment: .leading, spacing: 8) {
                                HStack(alignment: .top, spacing: 10) {
                                    Button {
                                        toggleComplete(item)
                                    } label: {
                                        Image(systemName: item.isCompleted ? "checkmark.circle.fill" : "circle")
                                            .font(.title3)
                                            .foregroundStyle(item.isCompleted ? .green : .secondary)
                                    }
                                    .buttonStyle(.plain)

                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(item.title)
                                            .font(.body.weight(.medium))
                                            .strikethrough(item.isCompleted)
                                            .foregroundStyle(item.isCompleted ? .secondary : .primary)
                                        if !item.desc.isEmpty && item.desc != item.title {
                                            Text(item.desc)
                                                .font(.caption)
                                                .foregroundStyle(.secondary)
                                                .lineLimit(2)
                                        }
                                        HStack(spacing: 8) {
                                            Label(
                                                item.triggerDate.formatted(date: .abbreviated, time: .shortened),
                                                systemImage: "clock"
                                            )
                                            if !item.chatName.isEmpty {
                                                Text("· \(item.chatName)")
                                                    .lineLimit(1)
                                            }
                                            if item.isRemote {
                                                Text("· 微信")
                                                    .foregroundStyle(.teal)
                                            }
                                        }
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                    }

                                    Spacer(minLength: 4)

                                    Button(role: .destructive) {
                                        deleteReminder(item)
                                    } label: {
                                        Image(systemName: "trash")
                                            .font(.footnote)
                                    }
                                    .buttonStyle(.plain)
                                }

                                HStack(spacing: 8) {
                                    Button {
                                        Task {
                                            await addToSystemCalendar(
                                                title: item.title,
                                                notes: combinedNotes(detail: item.desc, chat: item.chatName),
                                                startDate: item.triggerDate
                                            )
                                        }
                                    } label: {
                                        Label(AppLanguage.text("添加到系统日历"), systemImage: "calendar.badge.plus")
                                            .font(.caption)
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)

                                    Button {
                                        Task {
                                            await addToSystemReminders(
                                                title: item.title,
                                                notes: combinedNotes(detail: item.desc, chat: item.chatName),
                                                dueDate: item.triggerDate
                                            )
                                        }
                                    } label: {
                                        Label(AppLanguage.text("添加到系统提醒事项"), systemImage: "checklist")
                                            .font(.caption)
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)
                                }
                            }
                            .padding(.vertical, 4)
                        }
                    }
                } header: {
                    Text(AppLanguage.text("已安排提醒（\(items.count)）"))
                }
            }
            .navigationTitle(AppLanguage.text("日程提醒中心"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Button {
                        Task { await loadReminders() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(loading)
                }
            }
            .task { await loadReminders() }
        }
    }

    private func combinedNotes(detail: String, chat: String) -> String? {
        let parts = [
            detail.trimmingCharacters(in: .whitespacesAndNewlines),
            chat.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "" : "关联会话：\(chat)",
        ].filter { !$0.isEmpty }
        return parts.isEmpty ? nil : parts.joined(separator: "\n")
    }

    private func loadLocalItems() -> [LocalScheduleReminderItem] {
        guard let data = UserDefaults.standard.data(forKey: localStorageKey),
              let decoded = try? JSONDecoder().decode([LocalScheduleReminderItem].self, from: data) else {
            return []
        }
        return decoded
    }

    private func saveLocalItems(_ list: [LocalScheduleReminderItem]) {
        if let encoded = try? JSONEncoder().encode(list) {
            UserDefaults.standard.set(encoded, forKey: localStorageKey)
        }
    }

    private func loadDismissedRemoteIDs() -> Set<String> {
        Set(UserDefaults.standard.stringArray(forKey: dismissedRemoteKey) ?? [])
    }

    private func saveDismissedRemoteIDs(_ ids: Set<String>) {
        UserDefaults.standard.set(Array(ids), forKey: dismissedRemoteKey)
    }

    private func loadReminders() async {
        loading = true
        defer { loading = false }

        var mergedById: [String: LocalScheduleReminderItem] = [:]
        for local in loadLocalItems() {
            mergedById[local.id] = local
        }

        if let workspace, workspace.phase == .connected {
            switch await workspace.callMobileFeature("msg_remind_action", params: ["op": "list"]) {
            case .success(let reply):
                let dismissed = loadDismissedRemoteIDs()
                for remote in reply.msgRemind?.items ?? [] {
                    guard !dismissed.contains(remote.id) else { continue }
                    let existingCompleted = mergedById[remote.id]?.isCompleted ?? false
                    let item = LocalScheduleReminderItem(
                        id: remote.id,
                        title: remote.title.isEmpty ? (remote.desc.isEmpty ? AppLanguage.text("消息提醒") : String(remote.desc.prefix(40))) : remote.title,
                        desc: remote.desc,
                        chatName: remote.chatName,
                        triggerDate: Date(timeIntervalSince1970: TimeInterval(remote.triggerTime)),
                        isCompleted: existingCompleted,
                        isRemote: true
                    )
                    mergedById[item.id] = item
                }
            case .failure(let err):
                statusMessage = AppLanguage.text("本地提醒已加载；微信同步提示：\(err.message)")
                statusIsError = true
            }
        }

        let sorted = mergedById.values.sorted {
            if $0.isCompleted != $1.isCompleted { return !$0.isCompleted }
            return $0.triggerDate < $1.triggerDate
        }
        items = sorted
        saveLocalItems(sorted)
    }

    private func createReminder() async {
        let trimmedTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedTitle.isEmpty else { return }
        saving = true
        defer { saving = false }

        let trimmedDesc = detailText.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedChat = chatName.trimmingCharacters(in: .whitespacesAndNewlines)
        var finalID = "local_rem_\(UUID().uuidString)"
        var syncedRemote = false

        if let workspace, workspace.phase == .connected, !trimmedChat.isEmpty {
            let remoteRes = await workspace.callMobileFeature("msg_remind_action", params: [
                "op": "set",
                "chat_name": trimmedChat,
                "title": String(trimmedTitle.prefix(40)),
                "desc": trimmedDesc.isEmpty ? trimmedTitle : trimmedDesc,
                "trigger_time": UInt32(max(0, triggerDate.timeIntervalSince1970)),
                "new_msg_id": 0,
            ])
            if case .success(let reply) = remoteRes {
                syncedRemote = true
                if let rid = reply.msgRemind?.remindId, !rid.isEmpty {
                    finalID = rid
                }
            }
        }

        let newItem = LocalScheduleReminderItem(
            id: finalID,
            title: trimmedTitle,
            desc: trimmedDesc,
            chatName: trimmedChat,
            triggerDate: triggerDate,
            isCompleted: false,
            isRemote: syncedRemote
        )

        var current = items
        current.removeAll { $0.id == newItem.id }
        current.insert(newItem, at: 0)
        items = current.sorted {
            if $0.isCompleted != $1.isCompleted { return !$0.isCompleted }
            return $0.triggerDate < $1.triggerDate
        }
        saveLocalItems(items)

        if triggerDate > Date() {
            let content = UNMutableNotificationContent()
            content.title = AppLanguage.text("日程提醒")
            content.body = trimmedDesc.isEmpty ? trimmedTitle : "\(trimmedTitle)：\(trimmedDesc)"
            content.sound = .default
            let interval = max(5, triggerDate.timeIntervalSinceNow)
            let request = UNNotificationRequest(
                identifier: "xm_schedule_\(newItem.id)",
                content: content,
                trigger: UNTimeIntervalNotificationTrigger(timeInterval: interval, repeats: false)
            )
            try? await UNUserNotificationCenter.current().add(request)
        }

        title = ""
        detailText = ""
        statusMessage = syncedRemote
            ? AppLanguage.text("已保存日程提醒并同步到微信与本地通知。")
            : AppLanguage.text("已保存日程提醒并设置本地通知。")
        statusIsError = false
    }

    private func toggleComplete(_ item: LocalScheduleReminderItem) {
        if let idx = items.firstIndex(where: { $0.id == item.id }) {
            items[idx].isCompleted.toggle()
            saveLocalItems(items)
        }
    }

    private func deleteReminder(_ item: LocalScheduleReminderItem) {
        items.removeAll { $0.id == item.id }
        saveLocalItems(items)
        if item.isRemote {
            var dismissed = loadDismissedRemoteIDs()
            dismissed.insert(item.id)
            saveDismissedRemoteIDs(dismissed)
        }
        UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: ["xm_schedule_\(item.id)"])
        statusMessage = AppLanguage.text("已移除该日程提醒。")
        statusIsError = false
    }

    private func addToSystemCalendar(title: String, notes: String?, startDate: Date) async {
        let eventStore = EKEventStore()
        do {
            let granted: Bool
            if #available(iOS 17.0, *) {
                let authStatus = EKEventStore.authorizationStatus(for: .event)
                switch authStatus {
                case .fullAccess, .writeOnly:
                    granted = true
                case .notDetermined:
                    if Bundle.main.object(forInfoDictionaryKey: "NSCalendarsFullAccessUsageDescription") != nil {
                        granted = try await eventStore.requestFullAccessToEvents()
                    } else if Bundle.main.object(forInfoDictionaryKey: "NSCalendarsWriteOnlyAccessUsageDescription") != nil {
                        granted = try await eventStore.requestWriteOnlyAccessToEvents()
                    } else {
                        statusMessage = AppLanguage.text("应用未配置系统日历访问描述，暂时无法写入系统日历。")
                        statusIsError = true
                        return
                    }
                default:
                    granted = false
                }
            } else {
                granted = try await eventStore.requestAccess(to: .event)
            }

            guard granted else {
                statusMessage = AppLanguage.text("未授予系统日历权限，请在系统设置中允许访问「日历」。")
                statusIsError = true
                return
            }

            guard let calendar = eventStore.defaultCalendarForNewEvents
                    ?? eventStore.calendars(for: .event).first(where: { $0.allowsContentModifications }) else {
                statusMessage = AppLanguage.text("未找到可写入的系统日历账户。")
                statusIsError = true
                return
            }

            let event = EKEvent(eventStore: eventStore)
            event.title = title
            event.notes = notes
            event.startDate = startDate
            event.endDate = startDate.addingTimeInterval(3600)
            event.calendar = calendar
            event.addAlarm(EKAlarm(relativeOffset: -300))

            try eventStore.save(event, span: .thisEvent)
            statusMessage = AppLanguage.text("已添加到系统日历（\(startDate.formatted(date: .abbreviated, time: .shortened))）。")
            statusIsError = false
        } catch {
            statusMessage = AppLanguage.text("添加到系统日历失败：\(error.localizedDescription)")
            statusIsError = true
        }
    }

    private func addToSystemReminders(title: String, notes: String?, dueDate: Date) async {
        let eventStore = EKEventStore()
        do {
            let granted: Bool
            if #available(iOS 17.0, *) {
                let authStatus = EKEventStore.authorizationStatus(for: .reminder)
                switch authStatus {
                case .fullAccess:
                    granted = true
                case .notDetermined:
                    guard Bundle.main.object(forInfoDictionaryKey: "NSRemindersFullAccessUsageDescription") != nil
                            || Bundle.main.object(forInfoDictionaryKey: "NSRemindersUsageDescription") != nil else {
                        statusMessage = AppLanguage.text("应用未配置系统提醒事项访问描述，暂时无法写入「提醒事项」。")
                        statusIsError = true
                        return
                    }
                    granted = try await eventStore.requestFullAccessToReminders()
                default:
                    granted = false
                }
            } else {
                granted = try await eventStore.requestAccess(to: .reminder)
            }

            guard granted else {
                statusMessage = AppLanguage.text("未授予系统提醒事项权限，请在系统设置中允许访问「提醒事项」。")
                statusIsError = true
                return
            }

            guard let list = eventStore.defaultCalendarForNewReminders()
                    ?? eventStore.calendars(for: .reminder).first(where: { $0.allowsContentModifications }) else {
                statusMessage = AppLanguage.text("未找到可写入的系统提醒事项列表。")
                statusIsError = true
                return
            }

            let reminder = EKReminder(eventStore: eventStore)
            reminder.title = title
            reminder.notes = notes
            reminder.calendar = list
            reminder.dueDateComponents = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute], from: dueDate)
            reminder.addAlarm(EKAlarm(absoluteDate: dueDate))

            try eventStore.save(reminder, commit: true)
            statusMessage = AppLanguage.text("已添加到系统「提醒事项」。")
            statusIsError = false
        } catch {
            statusMessage = AppLanguage.text("添加到系统提醒事项失败：\(error.localizedDescription)")
            statusIsError = true
        }
    }
}

@MainActor
struct ThreadPreferencesPanel: View {
    let chat: Chat
    let store: DemoStore
    let workspace: NativeWorkspace

    @Environment(\.scenePhase) private var scene
    @State private var fresh: ThreadPreferences?
    @State private var confirmation = false
    @State private var selection: Choice?
    @State private var busy = false
    @State private var note: String?
    @State private var hiddenStore = HiddenConversationsStore.shared
    @State private var forcePushStore = ForcePushStore.shared
    @State private var forcePushBusy = false
    @State private var forcePushNote: String?
    @State private var showScheduleCenter = false
    @State private var showReportSheet = false

    private struct Choice {
        let kind: ThreadPreferenceKind
        let value: Bool
        let baseline: ThreadPreferences
        var title: String { kind.action(value) }
    }

    private var available: Bool {
        workspace.phase == .connected && workspace.inbox === store && store.canMessageIdentity(chat.id)
    }
    private var pending: ThreadPreferenceAttempt? { store.pendingThreadPreference(chat.id) }
    private var canEdit: Bool {
        available && scene == .active && !busy && pending == nil && store.pendingDirectoryTool(chat.id) == nil
    }

    var body: some View {
        Group {
            if available {
                List {
                    Section {
                        HStack(spacing: 12) {
                            Image(systemName: "bubble.left.and.bubble.right.fill").font(.title2)
                                .foregroundStyle(.tint).accessibilityHidden(true)
                                .frame(width: 48, height: 48)
                                .background(Color.accentColor.opacity(0.12), in: RoundedRectangle(cornerRadius: 13))
                            VStack(alignment: .leading, spacing: 4) {
                                Text(store.currentTitle(chat)).font(.headline)
                                Text("微信端会话设置").font(.subheadline).foregroundStyle(.secondary)
                            }
                        }
                        .padding(.vertical, 4)
                    }
                    if !chat.group, store.isCachedOrdinaryContact(chat.id) {
                        Section {
                            PrivateModePicker(thread: .init(account: workspace.account, peer: chat.id))
                        } header: { Text("本机会话模式") } footer: {
                            Text("仅更改这台 iPhone。切换模式不会删除私密记录或配对。")
                        }
                    }
                    Section {
                        row(.pin)
                        row(.mute)
                        row(.fold)
                    } footer: {
                        if store.pendingDirectoryTool(chat.id) != nil {
                            Text("请先在联系人设置中核对上次更改。").foregroundStyle(.orange)
                        } else if fresh == nil { Text("先读取微信当前设置，再进行更改。") }
                        else if fresh?.muted == false { Text("开启消息免打扰后，才可以折叠会话。") }
                        else if fresh?.folded == true { Text("会话已收进消息页的折叠会话。关闭免打扰也会将它移出。") }
                        else if fresh?.canFold != true { Text("当前资料不足以核对折叠状态，请稍后重新读取。") }
                        else { Text("设置同步到微信。折叠不会删除聊天记录，已置顶的会话会同时取消置顶。") }
                    }
                    if let pending {
                        Section("待核对的更改") {
                            Label(pending.kind.action(pending.value), systemImage: "clock")
                            Text("核对只读取微信端设置，不会重复提交。").font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                    Section {
                        Button {
                            Task { await load() }
                        } label: {
                            if busy { ProgressView("正在操作…") }
                            else { Label(pending == nil ? AppLanguage.text("读取当前设置") : AppLanguage.text("核对更改结果"), systemImage: "arrow.clockwise") }
                        }
                        .disabled(busy || scene != .active)
                        if let note { Text(note).foregroundStyle(.secondary).font(.footnote) }
                    }

                    Section {
                        Toggle(isOn: Binding(
                            get: { hiddenStore.isHidden(chat.id) },
                            set: { hiddenStore.setHidden(chat.id, hidden: $0) }
                        )) {
                            Label(AppLanguage.text("隐藏该聊天"), systemImage: "eye.slash")
                        }
                    } header: {
                        Text(AppLanguage.text("隐藏该聊天"))
                    } footer: {
                        Text(AppLanguage.text("仅隐藏会话入口，不删除任何聊天记录；收到对方新消息后可自动恢复"))
                    }

                    Section {
                        let isForceActive = forcePushStore.isActive(for: chat.id)
                        Toggle(isOn: Binding(
                            get: { isForceActive },
                            set: { enable in
                                guard !forcePushBusy else { return }
                                forcePushBusy = true
                                forcePushNote = nil
                                Task {
                                    defer { forcePushBusy = false }
                                    let res = await forcePushStore.toggle(
                                        peer: chat.id,
                                        workspace: workspace,
                                        enable: enable,
                                        desc: store.currentTitle(chat)
                                    )
                                    switch res {
                                    case .success:
                                        forcePushNote = enable
                                            ? AppLanguage.text("已开启 3 小时强提醒")
                                            : AppLanguage.text("已关闭强提醒")
                                    case .failure(let err):
                                        forcePushNote = err.message
                                    }
                                }
                            }
                        )) {
                            Label(AppLanguage.text("开启 3 小时强提醒"), systemImage: "bell.and.waves.left.and.right")
                        }
                        .disabled(forcePushBusy || scene != .active)

                        if isForceActive {
                            TimelineView(.periodic(from: .now, by: 1)) { _ in
                                if let remaining = forcePushStore.remainingText(for: chat.id) {
                                    LabeledContent(AppLanguage.text("剩余有效时间"), value: remaining)
                                        .font(.subheadline)
                                }
                            }
                        }

                        Button {
                            guard !forcePushBusy else { return }
                            forcePushBusy = true
                            forcePushNote = nil
                            Task {
                                defer { forcePushBusy = false }
                                await forcePushStore.refreshFromServer(workspace: workspace)
                                forcePushNote = forcePushStore.isActive(for: chat.id)
                                    ? AppLanguage.text("已从微信同步：当前强提醒生效中")
                                    : AppLanguage.text("已从微信同步：当前未开启强提醒")
                            }
                        } label: {
                            if forcePushBusy {
                                ProgressView(AppLanguage.text("正在同步强提醒…"))
                            } else {
                                Label(AppLanguage.text("从微信同步状态"), systemImage: "arrow.triangle.2.circlepath")
                            }
                        }
                        .disabled(forcePushBusy || scene != .active)

                        if let forcePushNote {
                            Text(forcePushNote)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    } header: {
                        Text(AppLanguage.text("强提醒（3 小时）"))
                    } footer: {
                        Text(AppLanguage.text("开启后 3 小时内，对方发来新消息将触发全屏高对比度提醒卡片与系统提示音。"))
                    }

                    Section {
                        Button {
                            showScheduleCenter = true
                        } label: {
                            Label(AppLanguage.text("消息日程与提醒中心"), systemImage: "calendar.badge.clock")
                        }
                    } header: {
                        Text(AppLanguage.text("日程与提醒"))
                    } footer: {
                        Text(AppLanguage.text("管理此会话的消息提醒，并支持一键添加到系统「日历」或「提醒事项」。"))
                    }

                    Section {
                        Button {
                            showReportSheet = true
                        } label: {
                            Label(AppLanguage.text("投诉"), systemImage: "exclamationmark.bubble")
                                .foregroundStyle(.red)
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
            } else {
                ContentUnavailableView("会话设置不可用", systemImage: "lock",
                                       description: Text("请连接账户，并确认你仍可使用此会话。"))
            }
        }
        .navigationTitle("聊天设置")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showScheduleCenter) {
            ScheduleRemindersCenterSheet(workspace: workspace, peer: chat.id, initialTitle: nil)
        }
        .task { await load() }
        .alert(selection?.title ?? AppLanguage.text("确认更改"), isPresented: $confirmation, presenting: selection) { choice in
            Button("确认更改") { submit(choice) }
            Button("取消", role: .cancel) {}
        } message: { choice in
            if choice.kind == .fold && choice.value {
                Text(choice.baseline.pinned == true
                    ? AppLanguage.text("折叠后会同时取消这条会话的置顶，聊天记录保留。")
                    : AppLanguage.text("此会话将移入消息页的折叠会话，聊天记录保留。"))
            } else {
                Text(choice.baseline.unfolds(choice.kind, to: choice.value)
                 ? AppLanguage.text("thread.preferences.unfold", defaultValue: "「\(store.currentTitle(chat))」也将移出折叠会话。")
                 : AppLanguage.text("thread.preferences.scope", defaultValue: "仅更改「\(store.currentTitle(chat))」的微信端设置。"))
            }
        }
        .onChange(of: scene) { _, phase in
            if phase != .active {
                confirmation = false; selection = nil; fresh = nil
                workspace.forgetThreadPreferenceSelection()
            }
        }
        .onChange(of: available) { _, connected in
            if !connected { confirmation = false; selection = nil; fresh = nil }
        }
        .onDisappear { workspace.forgetThreadPreferenceSelection() }
    }

    private func row(_ kind: ThreadPreferenceKind) -> some View {
        Button {
            guard canEdit, let fresh, fresh.supports(kind), let value = fresh.value(kind) else { return }
            selection = .init(kind: kind, value: !value, baseline: fresh)
            confirmation = true
        } label: {
            HStack {
                Label(kind.title, systemImage: kind.symbol).foregroundStyle(.primary)
                Spacer()
                if let value = (fresh ?? store.threadPreferences(for: chat.id))?.value(kind) {
                    Image(systemName: value ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(value ? Color.accentColor : Color.secondary).accessibilityHidden(true)
                    Text(value ? AppLanguage.text("已开启") : AppLanguage.text("未开启")).font(.subheadline).foregroundStyle(.secondary)
                } else { Text("未核对").font(.subheadline).foregroundStyle(.secondary) }
            }
        }
        .disabled(!canEdit || fresh?.supports(kind) != true)
    }

    private func load() async {
        guard !Task.isCancelled, available, scene == .active, !busy else { return }
        let wasPending = pending != nil
        busy = true; fresh = nil; note = nil
        defer { busy = false }
        do {
            let read = try await workspace.loadThreadPreferences(chat.id)
            guard available, scene == .active, !Task.isCancelled else { return }
            fresh = read
            if wasPending && pending == nil { note = AppLanguage.text("已核对：更改已生效。") }
        } catch {
            if available && scene == .active && !Task.isCancelled { note = AppLanguage.text("暂时无法读取微信端会话设置。") }
        }
    }

    private func submit(_ choice: Choice) {
        guard canEdit, fresh == choice.baseline else { return }
        busy = true; note = nil; selection = nil
        Task { @MainActor in
            defer { busy = false }
            guard available, scene == .active, fresh == choice.baseline else { return }
            let result = await store.changeThreadPreference(choice.kind, to: choice.value, from: choice.baseline, using: workspace)
            guard available, scene == .active else { return }
            fresh = result.observed
            switch result.status {
            case .confirmed: note = AppLanguage.text("thread.preferences.verified", defaultValue: "已核对：\(choice.title)已生效。")
            case .stale: note = AppLanguage.text("微信端的会话设置已变化，请重新核对再操作。")
            case .rejected: note = AppLanguage.text("微信未接受此次更改。")
            case .notSubmitted: note = AppLanguage.text("未提交更改，请重新读取当前设置。")
            case .needsReview: note = AppLanguage.text("结果待核对，不会自动重试。")
            }
        }
    }
}


@MainActor
struct PrivateModePicker: View {
    let thread: PrivateThread
    @AppStorage private var privateMode: Bool

    init(thread: PrivateThread) {
        self.thread = thread
        _privateMode = AppStorage(wrappedValue: false, thread.modeKey)
    }

    var body: some View {
        Picker("会话模式", selection: Binding(get: { privateMode || thread.destroyCutoff != nil },
                                               set: { thread.setEnabled($0) })) {
            Text("普通").tag(false)
            Text("隐私").tag(true)
        }
        .pickerStyle(.segmented)
        .disabled(thread.destroyCutoff != nil)
    }
}
