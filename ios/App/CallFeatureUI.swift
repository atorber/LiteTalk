import ChatCore
import SwiftUI
import UIKit
import PhotosUI
import AVKit
import AVFoundation
import CallKit
import ImageIO
import QuickLook
import UniformTypeIdentifiers
import UserNotifications

@MainActor
@Observable
final class LocalCallKitCoordinator: NSObject, CXProviderDelegate {
    static let shared = LocalCallKitCoordinator()

    private static let enabledDefaultsKey = "xm.callkit.enabled"

    var enabled: Bool = UserDefaults.standard.object(forKey: enabledDefaultsKey) as? Bool ?? false {
        didSet {
            UserDefaults.standard.set(enabled, forKey: Self.enabledDefaultsKey)
            if !enabled, let active = activeCallUUID {
                reportEnded(uuid: active)
            }
        }
    }

    @ObservationIgnored var onAnswerCall: ((UUID) -> Void)?
    @ObservationIgnored var onEndCall: ((UUID) -> Void)?
    @ObservationIgnored var onSetMuted: ((UUID, Bool) -> Void)?
    @ObservationIgnored var onAudioSessionActivated: ((AVAudioSession) -> Void)?

    @ObservationIgnored private let provider: CXProvider
    @ObservationIgnored private let callController = CXCallController()
    @ObservationIgnored private(set) var activeCallUUID: UUID?
    @ObservationIgnored private var outgoingCallUUIDs: Set<UUID> = []
    @ObservationIgnored private var pendingAppAnswerUUIDs: Set<UUID> = []
    @ObservationIgnored private var pendingAppEndUUIDs: Set<UUID> = []
    @ObservationIgnored private var pendingAppMuteUUIDs: Set<UUID> = []

    private override init() {
        let config = CXProviderConfiguration()
        config.supportsVideo = true
        config.maximumCallGroups = 1
        config.maximumCallsPerCallGroup = 1
        config.supportedHandleTypes = [.generic]
        config.includesCallsInRecents = false
        self.provider = CXProvider(configuration: config)
        super.init()
        self.provider.setDelegate(self, queue: .main)
    }

    func reportIncomingCall(uuid: UUID, handle: String, displayName: String, hasVideo: Bool) {
        guard enabled else { return }
        if activeCallUUID == uuid { return }
        if let existing = activeCallUUID {
            reportEnded(uuid: existing)
        }
        let update = CXCallUpdate()
        let safeHandle = handle.trimmingCharacters(in: .whitespacesAndNewlines)
        update.remoteHandle = CXHandle(type: .generic, value: safeHandle.isEmpty ? "wechat" : safeHandle)
        let safeName = displayName.trimmingCharacters(in: .whitespacesAndNewlines)
        update.localizedCallerName = safeName.isEmpty ? AppLanguage.text("微信来电") : safeName
        update.hasVideo = hasVideo
        update.supportsGrouping = false
        update.supportsUngrouping = false
        update.supportsHolding = false
        update.supportsDTMF = false
        activeCallUUID = uuid
        outgoingCallUUIDs.remove(uuid)
        provider.reportNewIncomingCall(with: uuid, update: update) { [weak self] error in
            guard error != nil else { return }
            Task { @MainActor in
                guard let self, self.activeCallUUID == uuid else { return }
                self.activeCallUUID = nil
            }
        }
    }

    func reportOutgoingCall(uuid: UUID, handle: String, displayName: String, hasVideo: Bool) {
        guard enabled else { return }
        if activeCallUUID == uuid { return }
        if let existing = activeCallUUID {
            reportEnded(uuid: existing)
        }
        let safeHandle = handle.trimmingCharacters(in: .whitespacesAndNewlines)
        let handleValue = safeHandle.isEmpty ? "wechat" : safeHandle
        let cxHandle = CXHandle(type: .generic, value: handleValue)
        let safeName = displayName.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedName = safeName.isEmpty ? handleValue : safeName
        let startAction = CXStartCallAction(call: uuid, handle: cxHandle)
        startAction.isVideo = hasVideo
        startAction.contactIdentifier = resolvedName
        activeCallUUID = uuid
        outgoingCallUUIDs.insert(uuid)
        callController.request(CXTransaction(action: startAction)) { [weak self] error in
            Task { @MainActor in
                guard let self else { return }
                if error != nil {
                    if self.activeCallUUID == uuid {
                        self.activeCallUUID = nil
                    }
                    self.outgoingCallUUIDs.remove(uuid)
                    return
                }
                let update = CXCallUpdate()
                update.remoteHandle = CXHandle(type: .generic, value: handleValue)
                update.localizedCallerName = resolvedName
                update.hasVideo = hasVideo
                update.supportsGrouping = false
                update.supportsUngrouping = false
                update.supportsHolding = false
                update.supportsDTMF = false
                self.provider.reportCall(with: uuid, updated: update)
                self.provider.reportOutgoingCall(with: uuid, startedConnectingAt: Date())
            }
        }
    }

    func reportConnected(uuid: UUID) {
        guard enabled, activeCallUUID == uuid else { return }
        if outgoingCallUUIDs.contains(uuid) {
            provider.reportOutgoingCall(with: uuid, connectedAt: Date())
        }
    }

    func reportEnded(uuid: UUID) {
        outgoingCallUUIDs.remove(uuid)
        pendingAppAnswerUUIDs.remove(uuid)
        pendingAppEndUUIDs.remove(uuid)
        pendingAppMuteUUIDs.remove(uuid)
        guard activeCallUUID == uuid else { return }
        activeCallUUID = nil
        provider.reportCall(with: uuid, endedAt: Date(), reason: .remoteEnded)
    }

    func requestAnswerCall(uuid: UUID) {
        guard enabled, activeCallUUID == uuid, !outgoingCallUUIDs.contains(uuid) else { return }
        pendingAppAnswerUUIDs.insert(uuid)
        let answerAction = CXAnswerCallAction(call: uuid)
        callController.request(CXTransaction(action: answerAction)) { [weak self] error in
            if error != nil {
                Task { @MainActor in
                    self?.pendingAppAnswerUUIDs.remove(uuid)
                }
            }
        }
    }

    func requestEndCall(uuid: UUID) {
        guard activeCallUUID == uuid else { return }
        pendingAppEndUUIDs.insert(uuid)
        let endAction = CXEndCallAction(call: uuid)
        callController.request(CXTransaction(action: endAction)) { [weak self] error in
            Task { @MainActor in
                guard let self else { return }
                if error != nil {
                    self.pendingAppEndUUIDs.remove(uuid)
                    self.reportEnded(uuid: uuid)
                }
            }
        }
    }

    func reportMuted(_ muted: Bool, uuid: UUID) {
        guard enabled, activeCallUUID == uuid else { return }
        pendingAppMuteUUIDs.insert(uuid)
        let muteAction = CXSetMutedCallAction(call: uuid, muted: muted)
        callController.request(CXTransaction(action: muteAction)) { [weak self] error in
            if error != nil {
                Task { @MainActor in
                    self?.pendingAppMuteUUIDs.remove(uuid)
                }
            }
        }
    }

    // MARK: - CXProviderDelegate

    nonisolated private static func configureCallKitAudioSession() {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetooth, .allowBluetoothA2DP])
    }

    nonisolated func providerDidReset(_ provider: CXProvider) {
        Task { @MainActor in
            self.activeCallUUID = nil
            self.outgoingCallUUIDs.removeAll()
            self.pendingAppAnswerUUIDs.removeAll()
            self.pendingAppEndUUIDs.removeAll()
            self.pendingAppMuteUUIDs.removeAll()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        Self.configureCallKitAudioSession()
        action.fulfill()
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        Self.configureCallKitAudioSession()
        let uuid = action.callUUID
        Task { @MainActor in
            let fromApp = self.pendingAppAnswerUUIDs.remove(uuid) != nil
            if !fromApp {
                self.onAnswerCall?(uuid)
            }
        }
        action.fulfill()
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        let uuid = action.callUUID
        Task { @MainActor in
            let fromApp = self.pendingAppEndUUIDs.remove(uuid) != nil
            self.outgoingCallUUIDs.remove(uuid)
            self.pendingAppAnswerUUIDs.remove(uuid)
            self.pendingAppMuteUUIDs.remove(uuid)
            if self.activeCallUUID == uuid {
                self.activeCallUUID = nil
            }
            if !fromApp {
                self.onEndCall?(uuid)
            }
        }
        action.fulfill()
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        let uuid = action.callUUID
        let muted = action.isMuted
        Task { @MainActor in
            let fromApp = self.pendingAppMuteUUIDs.remove(uuid) != nil
            if !fromApp {
                self.onSetMuted?(uuid, muted)
            }
        }
        action.fulfill()
    }

    nonisolated func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        Task { @MainActor in
            self.onAudioSessionActivated?(audioSession)
        }
    }

    nonisolated func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        // No-op: CallDeviceAudio stops when the call ends.
    }

    nonisolated func provider(_ provider: CXProvider, timedOutPerforming action: CXAction) {
        action.fail()
    }
}

struct IncomingCallBanner: View {
    let name: String
    let video: Bool
    var ringtoneTitle: String? = nil
    var expand: (() -> Void)? = nil
    let answer: (() -> Void)?
    let decline: (() -> Void)?
    let hide: () -> Void

    var body: some View {
        IncomingInvitationCard(symbol: video ? "video.fill" : "phone.fill",
                               hideLabel: "隐藏来电提示", hideHint: "不会拒接或结束微信通话",
                               hide: hide, hasActions: answer != nil || decline != nil) {
            Text(video ? AppLanguage.text("视频通话邀请") : AppLanguage.text("语音通话邀请"))
                .font(.subheadline.weight(.semibold))
            Text(verbatim: name).font(.footnote).foregroundStyle(.secondary).lineLimit(2)
            if let ringtoneTitle, !ringtoneTitle.isEmpty {
                Label(ringtoneTitle, systemImage: "music.note")
                    .font(.caption2)
                    .foregroundStyle(Color(red: 0.03, green: 0.76, blue: 0.38))
                    .lineLimit(1)
            }
            if answer == nil {
                Text("当前不能接听").font(.footnote).foregroundStyle(.secondary)
            }
        } actions: { expanded in
            if let decline {
                IncomingInvitationAction(title: "拒接", symbol: "phone.down",
                                         hint: "拒接当前来电", emphasis: .destructive,
                                         expanded: expanded, action: decline)
            }
            if let answer {
                IncomingInvitationAction(title: "接听", symbol: video ? "video" : "phone",
                                         hint: "接听当前来电", emphasis: .primary,
                                         expanded: expanded, action: answer)
            }
        }
        .contentShape(Rectangle())
        .onTapGesture {
            expand?()
        }
    }
}

struct IncomingConferenceBanner: View {
    let group: String?
    let caller: String?
    let join: (() -> Void)?
    let openGroup: (() -> Void)?
    let hide: () -> Void

    var body: some View {
        IncomingInvitationCard(symbol: "person.2.wave.2.fill",
                               hideLabel: "隐藏群通话邀请", hideHint: "不会拒绝邀请或结束群通话",
                               hide: hide, hasActions: openGroup != nil || join != nil) {
            Text("群通话邀请").font(.subheadline.weight(.semibold))
            if let group { Text(verbatim: group).font(.footnote.weight(.semibold)).lineLimit(2) }
            Text(caller.map {
                AppLanguage.text("call.incoming.invited", defaultValue: "\($0) 发起邀请")
            } ?? AppLanguage.text("收到群成员的邀请"))
                .font(.footnote).foregroundStyle(.secondary).lineLimit(2)
        } actions: { expanded in
            if let openGroup {
                IncomingInvitationAction(title: "查看群聊", symbol: "bubble.left",
                                         hint: "打开群聊，不会加入通话", emphasis: .secondary,
                                         expanded: expanded, action: openGroup)
            }
            if let join {
                IncomingInvitationAction(title: "加入通话", symbol: "phone",
                                         hint: "确认后加入，麦克风默认静音", emphasis: .primary,
                                         expanded: expanded, action: join)
            }
        }
    }
}

struct IncomingMobileMigrationBanner: View {
    let subtitle: String
    let phoneIP: String?
    let accept: () -> Void
    let decline: () -> Void
    let hide: () -> Void

    var body: some View {
        IncomingInvitationCard(symbol: "iphone.and.arrow.right.inward",
                               hideLabel: "隐藏迁移提示", hideHint: "稍后处理，不会拒绝手机端请求",
                               hide: hide, hasActions: true) {
            Text(AppLanguage.text("手机请求导出聊天记录")).font(.subheadline.weight(.semibold))
            Text(verbatim: subtitle).font(.footnote).foregroundStyle(.secondary).lineLimit(2)
            if let ip = phoneIP, !ip.isEmpty {
                Text(AppLanguage.text("来源局域网：\(ip)")).font(.caption2).foregroundStyle(.tertiary)
            }
        } actions: { expanded in
            IncomingInvitationAction(title: "拒绝", symbol: "xmark",
                                     hint: "拒绝本次手机导出请求", emphasis: .destructive,
                                     expanded: expanded, action: decline)
            IncomingInvitationAction(title: "接收", symbol: "arrow.down.circle",
                                     hint: "开始从手机接收聊天记录", emphasis: .primary,
                                     expanded: expanded, action: accept)
        }
    }
}

private struct IncomingInvitationCard<Details: View, Actions: View>: View {
    let symbol: String
    let hideLabel: LocalizedStringKey
    let hideHint: LocalizedStringKey
    let hide: () -> Void
    let hasActions: Bool
    @ViewBuilder let details: () -> Details
    @ViewBuilder let actions: (Bool) -> Actions
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 10) {
                if !typeSize.isAccessibilitySize {
                    Image(systemName: symbol)
                        .font(.body.weight(.semibold))
                        .foregroundStyle(.teal)
                        .padding(9)
                        .background(.teal.opacity(0.12), in: Circle())
                        .accessibilityHidden(true)
                }
                VStack(alignment: .leading, spacing: 3, content: details)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                    .accessibilityElement(children: .combine)
                Button(action: hide) {
                    Image(systemName: "xmark")
                        .font(.footnote.weight(.semibold))
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(hideLabel)
                .accessibilityHint(hideHint)
            }

            if hasActions {
                if typeSize.isAccessibilitySize {
                    stackedActions
                } else {
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 8) { actions(false) }
                            .fixedSize(horizontal: true, vertical: false)
                        stackedActions
                    }
                    .frame(maxWidth: .infinity, alignment: .trailing)
                }
            }
        }
        .padding(10)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16))
        .overlay {
            RoundedRectangle(cornerRadius: 16).strokeBorder(.secondary.opacity(0.15))
                .allowsHitTesting(false)
                .accessibilityHidden(true)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 4)
    }

    private var stackedActions: some View {
        VStack(alignment: .leading, spacing: 6) { actions(true) }
            .frame(maxWidth: .infinity, alignment: .leading)
    }
}

private struct IncomingInvitationAction: View {
    enum Emphasis: Equatable { case primary, secondary, destructive }

    let title: LocalizedStringKey
    let symbol: String
    let hint: LocalizedStringKey
    let emphasis: Emphasis
    let expanded: Bool
    let action: () -> Void

    private var tint: Color {
        switch emphasis {
        case .primary: AppPalette.accent
        case .secondary: .secondary
        case .destructive: .red
        }
    }

    var body: some View {
        Button(role: emphasis == .destructive ? .destructive : nil, action: action) {
            Label(title, systemImage: symbol)
                .font(.subheadline.weight(.semibold))
                .multilineTextAlignment(.leading)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .frame(minWidth: 44, maxWidth: expanded ? .infinity : nil, minHeight: 44,
                       alignment: expanded ? .leading : .center)
                .foregroundStyle(emphasis == .secondary ? Color.primary : tint)
                .background(tint.opacity(emphasis == .primary ? 0.16 : 0.09), in: RoundedRectangle(cornerRadius: 12))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityHint(hint)
    }
}

struct LiveVoiceBar: View {
    let call: VoiceCallDisplay
    let mute: () -> Void
    let end: () -> Void
    let playback: () -> Void
    let roster: (() -> Void)?
    let invite: (() -> Void)?
    var speaker: (() -> Void)? = nil

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Image(systemName: call.conference ? "person.2.circle.fill" : call.video ? "video.circle.fill" : "phone.circle.fill")
                    .font(.title2).foregroundStyle(.teal).accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(call.name).font(.subheadline.weight(.semibold)).lineLimit(1)
                    if call.phase == .ready, let connectedAt = call.connectedAt {
                        TimelineView(.periodic(from: connectedAt, by: 1)) { ctx in
                            let secs = max(UInt32(ctx.date.timeIntervalSince(connectedAt).rounded(.down)), 0)
                            let timer = CallHistorySummary.formatDuration(secs)
                            Text(call.muted ? "\(timer) · \(AppLanguage.text("已静音"))" : timer)
                                .font(.caption.monospacedDigit())
                                .foregroundStyle(.secondary)
                        }
                    } else {
                        Text(call.statusTitle)
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    if let summary = call.invitationSummary, summary.rejected > 0 || summary.unknown > 0 || summary.verificationRequired {
                        Text(summary.text).font(.caption2).foregroundStyle(.secondary)
                    }
                }
                Spacer(minLength: 0)
                if let roster {
                    Menu {
                        Button(action: roster) { Label("通话成员", systemImage: "person.2") }
                        if let invite {
                            Button(action: invite) { Label("邀请群成员", systemImage: "person.badge.plus") }
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                            .frame(width: 44, height: 44).contentShape(Rectangle())
                    }
                    .accessibilityLabel("通话选项")
                }
                if call.pendingInvite != nil {
                    ProgressView().accessibilityLabel("正在核对邀请结果")
                }
                if call.phase == .ready {
                    if let speaker {
                        Button(action: speaker) {
                            Image(systemName: call.speakerSymbol).frame(width: 44, height: 44)
                        }
                        .accessibilityLabel(call.speakerTitle)
                        .accessibilityHint(call.speakerHint)
                    }
                    Button(action: playback) {
                        Image(systemName: call.playbackSymbol).frame(width: 44, height: 44)
                    }
                    .accessibilityLabel(call.playbackAction)
                    Button(action: mute) {
                        Image(systemName: call.muted ? "mic.slash.fill" : "mic.fill")
                            .frame(width: 44, height: 44)
                    }
                    .accessibilityLabel(call.muted ? AppLanguage.text("打开麦克风") : AppLanguage.text("静音麦克风"))
                }
                Button(role: .destructive, action: end) {
                    Image(systemName: "phone.down.fill")
                        .frame(width: 44, height: 44)
                }
                .disabled(call.phase == .ending)
                .accessibilityLabel(call.outgoing && (call.phase == .connecting || call.phase == .ringing) ? AppLanguage.text("取消呼叫") :
                    call.conference ? AppLanguage.text("离开群通话") : AppLanguage.text("结束通话"))
            }
        }
        .buttonStyle(.borderless)
        .padding(.leading, 12)
        .padding(.trailing, 4)
        .padding(.vertical, 4)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16))
        .padding(.horizontal, 14)
        .padding(.vertical, 4)
    }
}

private extension VoiceCallDisplay {
    var playbackAction: String { playbackMuted ? AppLanguage.text("恢复通话播放") : AppLanguage.text("静音通话播放") }
    var playbackSymbol: String { playbackMuted ? "speaker.slash.fill" : "speaker.wave.2.fill" }
    var speakerTitle: String { speakerEnabled ? AppLanguage.text("免提") : AppLanguage.text("听筒") }
    var speakerHint: String { speakerEnabled ? AppLanguage.text("切换为听筒") : AppLanguage.text("切换为免提") }
    var speakerSymbol: String { speakerEnabled ? "speaker.wave.3.fill" : "ear.fill" }
}

@MainActor
struct CallRosterPanel: View {
    let native: NativeWorkspace
    let id: String
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Group {
                if let call = native.voiceDisplay, call.id == id, call.phase == .ready || call.phase == .ringing {
                    members(call)
                } else {
                    ContentUnavailableView("通话已结束", systemImage: "phone.down")
                }
            }
            .navigationTitle("通话成员")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("完成") { dismiss() }
                }
            }
        }
    }

    private func members(_ call: VoiceCallDisplay) -> some View {
        let group = call.roster?.groupMembers ?? []
        let joined = group.filter { $0.membership == .joined }
        let invited = group.filter { $0.membership == .invited }
        return List {
            Section {
                row(AppLanguage.text("我"), state: call.phase == .ready ? (call.muted ? AppLanguage.text("麦克风静音") : AppLanguage.text("麦克风开启")) : AppLanguage.text("连接中"),
                    camera: call.video ? native.callCameraStatus == .on : nil, local: true)
            }
            if call.conference {
                Section(AppLanguage.text("call.roster.joined", defaultValue: "已加入 · \(joined.count)")) {
                    if joined.isEmpty { Text("暂无其他成员加入").foregroundStyle(.secondary) }
                    ForEach(joined) { member in
                        row(native.callMemberName(member, for: call), state: micLabel(member.microphoneEnabled),
                            camera: call.video ? member.cameraEnabled : nil)
                    }
                }
                if !invited.isEmpty {
                    Section(AppLanguage.text("call.roster.invited", defaultValue: "受邀 · \(invited.count)")) {
                        ForEach(invited) { member in
                            row(native.callMemberName(member, for: call), state: "尚未加入", camera: nil)
                        }
                    }
                }
            } else {
                Section {
                    row(call.name,
                        state: call.phase == .ready ? micLabel(call.roster?.peerMicrophoneMuted.map { !$0 }) : call.statusTitle,
                        camera: call.video ? call.roster?.peerCameraEnabled : nil)
                }
            }
            if call.video && call.phase == .ready {
                CallVideoDiagnosticSection(native: native, id: call.id)
            }
        }
        .listStyle(.insetGrouped)
    }

    private func micLabel(_ enabled: Bool?) -> String {
        guard let enabled else { return AppLanguage.text("已加入 · 麦克风状态未确认") }
        return enabled ? AppLanguage.text("麦克风开启") : AppLanguage.text("麦克风静音")
    }

    private func row(_ name: String, state: String, camera: Bool?, local: Bool = false) -> some View {
        HStack(spacing: 12) {
            Image(systemName: local ? "person.crop.circle.fill" : "person.crop.circle")
                .font(.title2).foregroundStyle(.teal).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text(name).font(.subheadline.weight(.semibold))
                Text(state).font(.caption).foregroundStyle(.secondary)
            }
            Spacer(minLength: 4)
            if let camera {
                Image(systemName: camera ? "video.fill" : "video.slash")
                    .foregroundStyle(camera ? Color.teal : Color.secondary)
                    .accessibilityLabel(camera ? AppLanguage.text("摄像头开启") : AppLanguage.text("摄像头关闭"))
            }
        }
        .frame(minHeight: 48)
        .accessibilityElement(children: .combine)
    }
}

@MainActor
private struct CallVideoDiagnosticSection: View {
    let native: NativeWorkspace
    let id: String
    @Environment(\.scenePhase) private var scene
    @State private var expanded = false
    @State private var copied = false
    @State private var snapshot: CallVideoDiagnostic?

    private var observing: Bool { expanded && scene == .active }

    private func cameraLabel(_ status: CallCameraStatus) -> String {
        switch status {
        case .unavailable: AppLanguage.text("本机镜头不可用")
        case .off: AppLanguage.text("镜头未开启")
        case .waiting: AppLanguage.text("正在开启本机镜头")
        case .on: AppLanguage.text("摄像头开启")
        case .failed: AppLanguage.text("本机镜头启动失败")
        }
    }

    var body: some View {
        Section {
            DisclosureGroup("视频诊断", isExpanded: $expanded) {
                if observing, let snapshot {
                    LabeledContent("本机镜头", value: cameraLabel(snapshot.camera))
                    if let outbound = snapshot.uplink {
                        LabeledContent("采集帧", value: outbound.captured.formatted())
                        LabeledContent("已编码帧", value: outbound.encoded.formatted())
                        LabeledContent("已进入上行队列的帧", value: outbound.queued.formatted())
                        LabeledContent("本机已发送的 UDP 包", value: outbound.packets.formatted())
                    } else {
                        Text("暂无本机视频上行数据").foregroundStyle(.secondary)
                    }
                    if let inbound = snapshot.downlink {
                        if snapshot.downlinkIsSelectedGroupStream {
                            Text("下行仅统计当前选中的视频").foregroundStyle(.secondary)
                        }
                        LabeledContent("已提交渲染的帧", value: inbound.submitted.formatted())
                        LabeledContent("未能提交渲染的帧", value: inbound.rejected.formatted())
                    } else {
                        Text("暂无视频下行数据").foregroundStyle(.secondary)
                    }
                    Button {
                        guard observing, let current = native.videoDiagnostic(for: id) else { return }
                        let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? ""
                        UIPasteboard.general.setItems([[UTType.utf8PlainText.identifier: current.report(build: build)]],
                                                     options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(600)])
                        copied = true
                    } label: {
                        Label(copied ? AppLanguage.text("已复制日志") : AppLanguage.text("复制视频诊断"),
                              systemImage: copied ? "checkmark" : "doc.on.doc")
                    }
                    Text("本机发送或提交渲染，不代表对端已收到或画面已显示。")
                        .font(.footnote).foregroundStyle(.secondary)
                }
            }
        }
        .task(id: observing) {
            copied = false
            guard observing else { snapshot = nil; return }
            while !Task.isCancelled {
                let current = native.videoDiagnostic(for: id)
                if snapshot != current { snapshot = current }
                do { try await Task.sleep(for: .seconds(1)) } catch { return }
            }
        }
    }
}

@MainActor
struct VideoLayoutButton: View {
    let title: String
    let systemImage: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: systemImage)
                .font(.system(size: 15, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: 44, height: 44)
                .background(.black.opacity(0.64), in: Circle())
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
    }
}

@MainActor
private struct CallVideoViewport: View {
    let native: NativeWorkspace
    let call: VoiceCallDisplay
    var compact = false
    var pictureInPictureSource: CallPiPSource? = nil

    private var memberName: String? {
        native.conferenceVideoChoices.first(where: { $0.id == native.conferenceVideoFocus })?.name
    }

    private var status: String {
        if native.callRemoteVideoPaused {
            return call.conference ? AppLanguage.text("已暂停接收群视频") : AppLanguage.text("已暂停接收对方视频")
        }
        guard call.conference else {
            return AppLanguage.text("等待对方视频…")
        }
        if native.conferenceVideoUnavailable { return compact ? AppLanguage.text("视频不可用") : AppLanguage.text("部分视频不可用，仍可语音通话") }
        return native.conferenceVideoChoices.isEmpty ? AppLanguage.text("暂无成员开启摄像头") : AppLanguage.text("正在接收视频…")
    }

    var body: some View {
        ZStack {
            Color.black
            VideoOutputSurface(frameLayer: native.callVideoReceiver?.layer, rotated: native.callVideoRotated,
                               pictureInPictureSource: pictureInPictureSource)
                .accessibilityLabel(memberName.map { AppLanguage.text("call.video.member", defaultValue: "\($0) 的视频") } ?? (call.conference ? AppLanguage.text("群通话视频") : AppLanguage.text("对方的视频")))
            if !native.callHasPicture {
                Label(status, systemImage: "video")
                    .font(compact ? .caption2 : .footnote)
                    .multilineTextAlignment(.center)
                    .foregroundStyle(.white.opacity(0.86))
                    .padding(.horizontal, 8)
            }
        }
    }
}

@MainActor
struct FloatingVideoCall: View {
    let native: NativeWorkspace
    let call: VoiceCallDisplay
    let anchor: VideoCallPresentation.Anchor
    let move: (VideoCallPresentation.Anchor) -> Void
    let expand: () -> Void
    let dock: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @GestureState private var drag = CGSize.zero
    private enum DragSpace { static let name = "floating-video-drag" }

    var body: some View {
        GeometryReader { proxy in
            let placement = FloatingCallLayout(viewport: proxy.size)
            if placement.size.height >= 44, placement.size.width >= 132 {
                card(placement)
                    .frame(width: placement.size.width, height: placement.size.height)
                    .position(placement.center(for: anchor, drag: drag))
                    .animation(reduceMotion ? nil : .easeOut(duration: 0.18), value: anchor)
            }
        }
        .coordinateSpace(name: DragSpace.name)
    }

    private func card(_ placement: FloatingCallLayout) -> some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                grip(placement)
                if !placement.showsVideo {
                    control(AppLanguage.text("全屏观看"), symbol: "arrow.up.left.and.arrow.down.right", action: expand)
                    control(AppLanguage.text("还原顶部视频"), symbol: "arrow.up.to.line", action: dock)
                }
            }
            .frame(height: 44)
            if placement.showsVideo {
                Button(action: expand) {
                    CallVideoViewport(native: native, call: call, compact: true)
                        .frame(width: placement.size.width, height: placement.size.height - 88)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(AppLanguage.text("call.video.full", defaultValue: "全屏观看\(call.name)的视频"))
                HStack {
                    control(call.muted ? AppLanguage.text("打开麦克风") : AppLanguage.text("静音麦克风"),
                            symbol: call.muted ? "mic.slash.fill" : "mic.fill") {
                        if ownsReadyCall { native.toggleVoiceMute() }
                    }
                    Spacer(minLength: 0)
                    control(AppLanguage.text("还原顶部视频"), symbol: "arrow.up.to.line", action: dock)
                    Spacer(minLength: 0)
                    control(call.conference ? AppLanguage.text("离开群通话") : AppLanguage.text("结束通话"), symbol: "phone.down.fill", tint: .red) {
                        if ownsReadyCall { native.endIncomingVoice() }
                    }
                }
                .frame(height: 44)
            }
        }
        .foregroundStyle(.white)
        .background(Color(white: 0.12))
        .clipShape(RoundedRectangle(cornerRadius: 15))
        .overlay {
            RoundedRectangle(cornerRadius: 15).strokeBorder(.white.opacity(0.18))
                .allowsHitTesting(false)
        }
        .shadow(color: .black.opacity(0.36), radius: 12, y: 5)
    }

    private var ownsReadyCall: Bool {
        native.voiceDisplay?.id == call.id && native.voiceDisplay?.phase == .ready
    }

    private func grip(_ placement: FloatingCallLayout) -> some View {
        HStack(spacing: 6) {
            Image(systemName: "line.3.horizontal").font(.caption.weight(.semibold))
                .foregroundStyle(.white.opacity(0.65))
            Text(call.name).lineLimit(1).font(.caption.weight(.semibold))
            if native.callCameraStatus == .on {
                Image(systemName: "video.fill").font(.caption2).foregroundStyle(.teal)
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 9)
        .frame(maxWidth: .infinity, minHeight: 44)
        .contentShape(Rectangle())
        .gesture(DragGesture(minimumDistance: 7, coordinateSpace: .named(DragSpace.name))
            .updating($drag) { value, state, _ in state = value.translation }
            .onEnded { value in
                let location = placement.center(for: anchor, drag: value.translation)
                move(placement.snapped(location, from: anchor))
            })
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(native.callCameraStatus == .on
                            ? AppLanguage.text("call.video.move.camera", defaultValue: "移动视频小窗，\(call.name)，本机镜头已开启")
                            : AppLanguage.text("call.video.move", defaultValue: "移动视频小窗，\(call.name)"))
        .accessibilityAction(named: Text("移到左侧")) { move(.init(side: .leading, vertical: anchor.vertical)) }
        .accessibilityAction(named: Text("移到右侧")) { move(.init(side: .trailing, vertical: anchor.vertical)) }
        .accessibilityAction(named: Text("移到顶部")) { move(.init(side: anchor.side, vertical: 0)) }
        .accessibilityAction(named: Text("移到底部")) { move(.init(side: anchor.side, vertical: 1)) }
    }

    private func control(_ label: String, symbol: String, tint: Color = .white, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(tint)
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }
}

@MainActor
struct FullscreenVideoCall: View {
    let native: NativeWorkspace
    let call: VoiceCallDisplay
    let minimize: () -> Void
    let dock: () -> Void
    let roster: () -> Void
    let invite: (() -> Void)?
    var onSwitchCamera: (() -> Void)? = nil
    @State private var pictureInPictureSource = CallPiPSource()

    private var canSwitchToVoiceOnly: Bool {
        !call.conference && call.video && !call.switchedToVoiceOnly && call.phase == .ready
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            CallVideoViewport(native: native, call: call, pictureInPictureSource: pictureInPictureSource)
                .ignoresSafeArea()

            VStack(spacing: 0) {
                LinearGradient(colors: [.black.opacity(0.66), .clear], startPoint: .top, endPoint: .bottom)
                    .frame(height: 140)
                Spacer()
                LinearGradient(colors: [.clear, .black.opacity(0.82)], startPoint: .top, endPoint: .bottom)
                    .frame(height: 280)
            }
            .ignoresSafeArea()
            .allowsHitTesting(false)

            VStack(spacing: 12) {
                topBar
                HStack {
                    Spacer()
                    if let preview = native.callCameraPreview, native.callCameraStatus == .on {
                        CameraPreviewSurface(preview: preview)
                            .frame(width: 102, height: 142)
                            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                            .overlay {
                                RoundedRectangle(cornerRadius: 12, style: .continuous)
                                    .strokeBorder(.white.opacity(0.35), lineWidth: 1)
                            }
                            .shadow(color: .black.opacity(0.45), radius: 10, y: 4)
                            .contentShape(Rectangle())
                            .onTapGesture {
                                if let onSwitchCamera {
                                    onSwitchCamera()
                                } else {
                                    native.switchCallCamera()
                                }
                            }
                            .accessibilityLabel("本机镜头预览")
                            .accessibilityHint("轻点翻转前后镜头")
                    }
                }
                .padding(.horizontal, 16)

                Spacer()

                if call.conference {
                    ConferenceVideoTabs(choices: native.conferenceVideoChoices, selected: native.conferenceVideoFocus,
                                        select: native.focusConferenceVideo)
                        .padding(.horizontal, 16)
                }

                videoControls
                    .padding(.bottom, 18)
            }
            .padding(.top, 6)
        }
        .foregroundStyle(.white)
        .environment(\.colorScheme, .dark)
        .overlay(alignment: .top) {
            if let status = native.callActionNotice { CallResultToast(text: status) }
        }
        .accessibilityAction(.escape, minimize)
    }

    private var topBar: some View {
        HStack(spacing: 8) {
            Button(action: minimize) {
                Image(systemName: "arrow.down.right.and.arrow.up.left")
                    .font(.system(size: 16, weight: .semibold))
                    .frame(width: 40, height: 40)
                    .background(.white.opacity(0.16), in: Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(AppLanguage.text("返回聊天并保留小窗"))

            Spacer(minLength: 4)

            VStack(spacing: 2) {
                Text(call.name)
                    .font(.subheadline.weight(.semibold))
                    .lineLimit(1)
                if call.phase == .ready, let connectedAt = call.connectedAt {
                    TimelineView(.periodic(from: connectedAt, by: 1)) { ctx in
                        let secs = max(UInt32(ctx.date.timeIntervalSince(connectedAt).rounded(.down)), 0)
                        Text(CallHistorySummary.formatDuration(secs))
                            .font(.caption.monospacedDigit())
                            .foregroundStyle(.white.opacity(0.84))
                    }
                } else {
                    Text(call.conference ? AppLanguage.text("群视频通话") : AppLanguage.text("视频通话"))
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.75))
                }
            }
            .accessibilityElement(children: .combine)

            Spacer(minLength: 4)

            HStack(spacing: 4) {
                if call.conference {
                    Button(action: roster) {
                        Image(systemName: "person.2")
                            .font(.system(size: 15, weight: .semibold))
                            .frame(width: 36, height: 36)
                            .background(.white.opacity(0.14), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(AppLanguage.text("通话成员"))
                }
                if let invite {
                    Button(action: invite) {
                        Image(systemName: "person.badge.plus")
                            .font(.system(size: 15, weight: .semibold))
                            .frame(width: 36, height: 36)
                            .background(.white.opacity(0.14), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(AppLanguage.text("邀请群成员"))
                }
                if AVPictureInPictureController.isPictureInPictureSupported() {
                    Button {
                        native.startSystemPictureInPicture(for: call.id, source: pictureInPictureSource.view)
                    } label: {
                        Image(systemName: "pip.enter")
                            .font(.system(size: 15, weight: .semibold))
                            .frame(width: 36, height: 36)
                            .background(.white.opacity(0.14), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .disabled(!native.canStartSystemPictureInPicture(for: call.id))
                    .accessibilityLabel(AppLanguage.text("系统画中画"))
                }
                Menu {
                    Button(action: roster) {
                        Label(AppLanguage.text("通话成员"), systemImage: "person.2")
                    }
                    Button(action: dock) {
                        Label(AppLanguage.text("停靠到顶部"), systemImage: "arrow.up.to.line")
                    }
                    Button {
                        native.toggleRemoteVideo(for: call.id)
                    } label: {
                        Label(native.callRemoteVideoPaused ? AppLanguage.text("恢复接收对方视频") : AppLanguage.text("暂停接收对方视频"),
                              systemImage: native.callRemoteVideoPaused ? "play.fill" : "pause.fill")
                    }
                    .disabled(!native.canToggleRemoteVideo(for: call.id))
                    Button(action: { native.toggleCallPlayback(for: call.id) }) {
                        Label(call.playbackAction, systemImage: call.playbackSymbol)
                    }
                } label: {
                    Image(systemName: "ellipsis")
                        .font(.system(size: 15, weight: .semibold))
                        .frame(width: 36, height: 36)
                        .background(.white.opacity(0.14), in: Circle())
                }
                .accessibilityLabel(AppLanguage.text("更多通话选项"))
            }
        }
        .padding(.horizontal, 16)
    }

    private var videoControls: some View {
        VStack(spacing: 18) {
            if canSwitchToVoiceOnly || native.callCameraStatus == .on {
                HStack(spacing: 14) {
                    if canSwitchToVoiceOnly {
                        Button {
                            native.switchCallToVoiceOnly(for: call.id)
                        } label: {
                            Label(AppLanguage.text("切到语音通话"), systemImage: "phone.fill")
                                .font(.caption.weight(.medium))
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                .background(.white.opacity(0.16), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                    if native.callCameraStatus == .on {
                        Button {
                            if let onSwitchCamera {
                                onSwitchCamera()
                            } else if native.voiceDisplay?.id == call.id {
                                native.switchCallCamera()
                            }
                        } label: {
                            Label(AppLanguage.text("翻转镜头"), systemImage: "camera.rotate.fill")
                                .font(.caption.weight(.medium))
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                .background(.white.opacity(0.16), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            HStack(spacing: 34) {
                WeChatCallCircleButton(
                    title: call.muted ? AppLanguage.text("麦克风已关") : AppLanguage.text("麦克风已开"),
                    symbol: call.muted ? "mic.slash.fill" : "mic.fill",
                    style: call.muted ? .inactiveDark : .activeWhite
                ) {
                    if native.voiceDisplay?.id == call.id { native.toggleVoiceMute() }
                }

                WeChatCallCircleButton(
                    title: call.speakerEnabled ? AppLanguage.text("扬声器已开") : AppLanguage.text("扬声器已关"),
                    symbol: call.speakerEnabled ? "speaker.wave.3.fill" : "speaker.slash.fill",
                    style: call.speakerEnabled ? .activeWhite : .inactiveDark
                ) {
                    native.toggleCallSpeaker(for: call.id)
                }

                WeChatCallCircleButton(
                    title: native.callCameraStatus == .on ? AppLanguage.text("摄像头已开") : AppLanguage.text("摄像头已关"),
                    symbol: native.callCameraStatus == .on ? "video.fill" : "video.slash.fill",
                    style: native.callCameraStatus == .on ? .activeWhite : .inactiveDark,
                    disabled: native.callCameraStatus == .unavailable
                ) {
                    if native.voiceDisplay?.id == call.id { native.toggleCallCamera() }
                }
            }

            WeChatCallCircleButton(
                title: call.conference ? AppLanguage.text("离开") : AppLanguage.text("挂断"),
                symbol: "phone.down.fill",
                style: .declineRed,
                size: 68,
                disabled: call.phase == .ending
            ) {
                if native.voiceDisplay?.id == call.id { native.endIncomingVoice() }
            }
        }
        .padding(.horizontal, 20)
    }
}

// MARK: - Native WeChat iOS Call Screens & Floating Voice Pill

@MainActor
private struct WeChatCallBackdrop: View {
    let native: NativeWorkspace
    let peerID: String?
    let fallbackName: String

    var body: some View {
        ZStack {
            Color(red: 0.08, green: 0.09, blue: 0.10)
            if let chat = native.callPeerChat(for: peerID, fallbackName: fallbackName) {
                Avatar(chat: chat, size: 220, store: native.inbox, workspace: native)
                    .scaleEffect(2.4)
                    .blur(radius: 48)
                    .opacity(0.45)
            }
            LinearGradient(
                colors: [.black.opacity(0.45), .black.opacity(0.72), .black.opacity(0.86)],
                startPoint: .top,
                endPoint: .bottom
            )
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
    }
}

@MainActor
private struct WeChatCallRingtonePill: View {
    let info: ActiveCallRingtoneInfo

    private var prefixText: String {
        if info.isOutgoingPeerRing {
            return info.isExclusive ? AppLanguage.text("好友专属彩铃") : AppLanguage.text("对方彩铃")
        }
        return info.isExclusive ? AppLanguage.text("朋友专属铃声") : AppLanguage.text("来电铃声")
    }

    private var detailText: String {
        let song = info.author.isEmpty ? info.title : "\(info.title) - \(info.author)"
        return "\(prefixText) · \(song)"
    }

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: "music.note")
                .font(.caption.weight(.semibold))
                .foregroundStyle(Color(red: 0.03, green: 0.76, blue: 0.38))
            Text(detailText)
                .font(.caption.weight(.medium))
                .foregroundStyle(.white.opacity(0.92))
                .lineLimit(1)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(.white.opacity(0.14), in: Capsule())
        .overlay {
            Capsule().strokeBorder(.white.opacity(0.12), lineWidth: 0.5)
        }
        .padding(.horizontal, 28)
    }
}

private struct WeChatCallCircleButton: View {
    enum Style {
        case activeWhite, inactiveDark, acceptGreen, declineRed
    }

    let title: String
    let symbol: String
    let style: Style
    var size: CGFloat = 64
    var disabled: Bool = false
    var busy: Bool = false
    let action: () -> Void

    private var fillColor: Color {
        switch style {
        case .activeWhite: .white
        case .inactiveDark: .white.opacity(0.18)
        case .acceptGreen: Color(red: 0.03, green: 0.76, blue: 0.38)
        case .declineRed: Color(red: 0.98, green: 0.32, blue: 0.32)
        }
    }

    private var iconColor: Color {
        switch style {
        case .activeWhite: .black
        case .inactiveDark, .acceptGreen, .declineRed: .white
        }
    }

    var body: some View {
        Button(action: action) {
            VStack(spacing: 10) {
                ZStack {
                    Circle()
                        .fill(fillColor)
                        .frame(width: size, height: size)
                    if busy {
                        ProgressView()
                            .tint(iconColor)
                    } else {
                        Image(systemName: symbol)
                            .font(.system(size: size * 0.38, weight: .semibold))
                            .foregroundStyle(iconColor)
                    }
                }
                Text(title)
                    .font(.caption)
                    .foregroundStyle(.white.opacity(0.86))
                    .lineLimit(1)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(disabled || busy)
        .opacity(disabled && !busy ? 0.45 : 1)
        .accessibilityLabel(title)
    }
}

@MainActor
struct WeChatIncomingCallView: View {
    let native: NativeWorkspace
    let notice: ForegroundCallNotices.Notice
    let callerName: String
    let minimize: () -> Void
    let onAnswer: () -> Void
    let onAnswerVoiceOnly: () -> Void
    let onDecline: () -> Void

    var body: some View {
        ZStack {
            WeChatCallBackdrop(native: native, peerID: notice.caller, fallbackName: callerName)

            VStack(spacing: 0) {
                HStack {
                    Button(action: minimize) {
                        Image(systemName: "arrow.down.right.and.arrow.up.left")
                            .font(.system(size: 16, weight: .semibold))
                            .frame(width: 40, height: 40)
                            .background(.white.opacity(0.16), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(AppLanguage.text("收起通话页面"))
                    Spacer()
                }
                .padding(.horizontal, 18)
                .padding(.top, 8)

                Spacer(minLength: 24)

                VStack(spacing: 16) {
                    if let chat = native.callPeerChat(for: notice.caller, fallbackName: callerName) {
                        Avatar(chat: chat, size: 108, store: native.inbox, workspace: native)
                            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
                            .shadow(color: .black.opacity(0.35), radius: 14, y: 6)
                    } else {
                        Image(systemName: "person.crop.square.fill")
                            .font(.system(size: 84))
                            .foregroundStyle(.white.opacity(0.8))
                    }

                    Text(callerName)
                        .font(.system(size: 28, weight: .semibold))
                        .foregroundStyle(.white)
                        .lineLimit(1)

                    Text(notice.video ? AppLanguage.text("邀请你视频通话") : AppLanguage.text("邀请你语音通话"))
                        .font(.subheadline)
                        .foregroundStyle(.white.opacity(0.78))

                    if let ringInfo = native.activeCallRingtone, !ringInfo.isOutgoingPeerRing {
                        WeChatCallRingtonePill(info: ringInfo)
                            .padding(.top, 6)
                    }
                }
                .padding(.horizontal, 24)

                Spacer()

                VStack(spacing: 28) {
                    if notice.video && notice.canAnswer && native.voiceAnswerConfigured {
                        Button(action: onAnswerVoiceOnly) {
                            Label(AppLanguage.text("切到语音接听"), systemImage: "phone.fill")
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 18)
                                .padding(.vertical, 10)
                                .background(.white.opacity(0.16), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }

                    HStack(spacing: 78) {
                        WeChatCallCircleButton(
                            title: AppLanguage.text("挂断"),
                            symbol: "phone.down.fill",
                            style: .declineRed,
                            size: 68,
                            disabled: !notice.canDecline,
                            busy: native.decliningCall == notice.id,
                            action: onDecline
                        )

                        WeChatCallCircleButton(
                            title: AppLanguage.text("接听"),
                            symbol: notice.video ? "video.fill" : "phone.fill",
                            style: .acceptGreen,
                            size: 68,
                            disabled: !(notice.canAnswer && native.voiceAnswerConfigured),
                            action: onAnswer
                        )
                    }
                }
                .padding(.bottom, 42)
            }
        }
        .foregroundStyle(.white)
        .environment(\.colorScheme, .dark)
    }
}

@MainActor
struct WeChatVoiceCallView: View {
    let native: NativeWorkspace
    let call: VoiceCallDisplay
    let minimize: () -> Void
    let roster: (() -> Void)?
    let invite: (() -> Void)?

    private var cancelTitle: String {
        if call.outgoing && (call.phase == .connecting || call.phase == .ringing) {
            return AppLanguage.text("取消")
        }
        return call.conference ? AppLanguage.text("离开") : AppLanguage.text("挂断")
    }

    var body: some View {
        ZStack {
            WeChatCallBackdrop(
                native: native,
                peerID: call.directPeer ?? call.conferenceGroup,
                fallbackName: call.name
            )

            VStack(spacing: 0) {
                HStack(spacing: 8) {
                    Button(action: minimize) {
                        Image(systemName: "arrow.down.right.and.arrow.up.left")
                            .font(.system(size: 16, weight: .semibold))
                            .frame(width: 40, height: 40)
                            .background(.white.opacity(0.16), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(AppLanguage.text("缩小为悬浮窗"))

                    Spacer()

                    if call.phase == .ready, let connectedAt = call.connectedAt {
                        TimelineView(.periodic(from: connectedAt, by: 1)) { ctx in
                            let secs = max(UInt32(ctx.date.timeIntervalSince(connectedAt).rounded(.down)), 0)
                            Text(CallHistorySummary.formatDuration(secs))
                                .font(.subheadline.monospacedDigit().weight(.medium))
                                .foregroundStyle(.white.opacity(0.9))
                        }
                    } else {
                        Text(call.conference ? AppLanguage.text("群语音通话") : AppLanguage.text("语音通话"))
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(.white.opacity(0.84))
                    }

                    Spacer()

                    HStack(spacing: 6) {
                        if call.phase == .ready {
                            Button {
                                native.toggleCallPlayback(for: call.id)
                            } label: {
                                Image(systemName: call.playbackSymbol)
                                    .font(.system(size: 15, weight: .semibold))
                                    .frame(width: 36, height: 36)
                                    .background(.white.opacity(0.14), in: Circle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(call.playbackAction)
                        }
                        if let roster {
                            Button(action: roster) {
                                Image(systemName: "person.2")
                                    .font(.system(size: 15, weight: .semibold))
                                    .frame(width: 36, height: 36)
                                    .background(.white.opacity(0.14), in: Circle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(AppLanguage.text("通话成员"))
                        }
                        if let invite {
                            Button(action: invite) {
                                Image(systemName: "person.badge.plus")
                                    .font(.system(size: 15, weight: .semibold))
                                    .frame(width: 36, height: 36)
                                    .background(.white.opacity(0.14), in: Circle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(AppLanguage.text("邀请群成员"))
                        }
                        if call.phase != .ready && roster == nil && invite == nil {
                            Color.clear.frame(width: 40, height: 40)
                        }
                    }
                }
                .padding(.horizontal, 18)
                .padding(.top, 8)

                Spacer(minLength: 24)

                VStack(spacing: 16) {
                    if let chat = native.callPeerChat(for: call.directPeer ?? call.conferenceGroup, fallbackName: call.name) {
                        Avatar(chat: chat, size: 108, store: native.inbox, workspace: native)
                            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
                            .shadow(color: .black.opacity(0.35), radius: 14, y: 6)
                    } else {
                        Image(systemName: call.conference ? "person.2.circle.fill" : "person.crop.square.fill")
                            .font(.system(size: 84))
                            .foregroundStyle(.white.opacity(0.8))
                    }

                    Text(call.name)
                        .font(.system(size: 28, weight: .semibold))
                        .foregroundStyle(.white)
                        .lineLimit(1)

                    if call.phase == .ready, let connectedAt = call.connectedAt {
                        TimelineView(.periodic(from: connectedAt, by: 1)) { ctx in
                            let secs = max(UInt32(ctx.date.timeIntervalSince(connectedAt).rounded(.down)), 0)
                            let timer = CallHistorySummary.formatDuration(secs)
                            Text(call.muted ? "\(timer) · \(AppLanguage.text("麦克风已关"))" : timer)
                                .font(.subheadline.monospacedDigit())
                                .foregroundStyle(.white.opacity(0.78))
                        }
                    } else {
                        Text(call.statusTitle)
                            .font(.subheadline)
                            .foregroundStyle(.white.opacity(0.78))
                    }

                    if call.outgoing && (call.phase == .connecting || call.phase == .ringing),
                       let ringInfo = native.activeCallRingtone, ringInfo.isOutgoingPeerRing {
                        WeChatCallRingtonePill(info: ringInfo)
                            .padding(.top, 6)
                    }

                    if let summary = call.invitationSummary,
                       summary.rejected > 0 || summary.unknown > 0 || summary.verificationRequired {
                        Text(summary.text)
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.72))
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 24)
                    }

                    if call.conference, let members = call.roster?.groupMembers, !members.isEmpty {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(members.prefix(12)) { member in
                                    Text(native.callMemberName(member, for: call))
                                        .font(.caption)
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 5)
                                        .background(.white.opacity(0.14), in: Capsule())
                                }
                            }
                            .padding(.horizontal, 24)
                        }
                    }
                }
                .padding(.horizontal, 20)

                Spacer()

                HStack(spacing: 34) {
                    WeChatCallCircleButton(
                        title: call.muted ? AppLanguage.text("麦克风已关") : AppLanguage.text("麦克风已开"),
                        symbol: call.muted ? "mic.slash.fill" : "mic.fill",
                        style: call.muted ? .inactiveDark : .activeWhite
                    ) {
                        native.toggleVoiceMute()
                    }

                    WeChatCallCircleButton(
                        title: cancelTitle,
                        symbol: "phone.down.fill",
                        style: .declineRed,
                        size: 68,
                        disabled: call.phase == .ending
                    ) {
                        native.endIncomingVoice()
                    }

                    WeChatCallCircleButton(
                        title: call.speakerEnabled ? AppLanguage.text("扬声器已开") : AppLanguage.text("扬声器已关"),
                        symbol: call.speakerEnabled ? "speaker.wave.3.fill" : "ear.fill",
                        style: call.speakerEnabled ? .activeWhite : .inactiveDark
                    ) {
                        native.toggleCallSpeaker(for: call.id)
                    }
                }
                .padding(.bottom, 42)
            }
        }
        .foregroundStyle(.white)
        .environment(\.colorScheme, .dark)
        .overlay(alignment: .top) {
            if let status = native.callActionNotice { CallResultToast(text: status) }
        }
        .accessibilityAction(.escape, minimize)
    }
}

@MainActor
struct WeChatFloatingVoicePill: View {
    let call: VoiceCallDisplay
    let expand: () -> Void

    @State private var anchor = VideoCallPresentation.Anchor(side: .trailing, vertical: 0.22)
    @GestureState private var drag = CGSize.zero

    var body: some View {
        GeometryReader { proxy in
            let bounds = proxy.size
            let pillSize = CGSize(width: 78, height: 84)
            let minX = 14 + pillSize.width / 2
            let maxX = max(minX, bounds.width - 14 - pillSize.width / 2)
            let minY = 64 + pillSize.height / 2
            let maxY = max(minY, bounds.height - 96 - pillSize.height / 2)
            let baseX = anchor.side == .leading ? minX : maxX
            let baseY = minY + (maxY - minY) * anchor.vertical
            let currentX = min(maxX, max(minX, baseX + drag.width))
            let currentY = min(maxY, max(minY, baseY + drag.height))

            Button(action: expand) {
                VStack(spacing: 6) {
                    Image(systemName: "phone.fill")
                        .font(.system(size: 24, weight: .semibold))
                        .foregroundStyle(Color(red: 0.03, green: 0.76, blue: 0.38))

                    if call.phase == .ready, let connectedAt = call.connectedAt {
                        TimelineView(.periodic(from: connectedAt, by: 1)) { ctx in
                            let secs = max(UInt32(ctx.date.timeIntervalSince(connectedAt).rounded(.down)), 0)
                            Text(CallHistorySummary.formatDuration(secs))
                                .font(.caption.monospacedDigit().weight(.semibold))
                                .foregroundStyle(Color(red: 0.03, green: 0.76, blue: 0.38))
                        }
                    } else {
                        Text(AppLanguage.text("等待接听"))
                            .font(.caption2.weight(.medium))
                            .foregroundStyle(Color(red: 0.03, green: 0.76, blue: 0.38))
                            .lineLimit(1)
                    }
                }
                .frame(width: pillSize.width, height: pillSize.height)
                .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                .overlay {
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .strokeBorder(.primary.opacity(0.08), lineWidth: 0.5)
                }
                .shadow(color: .black.opacity(0.22), radius: 10, y: 4)
            }
            .buttonStyle(.plain)
            .position(x: currentX, y: currentY)
            .gesture(
                DragGesture(minimumDistance: 6)
                    .updating($drag) { value, state, _ in state = value.translation }
                    .onEnded { value in
                        let finalX = min(maxX, max(minX, baseX + value.translation.width))
                        let finalY = min(maxY, max(minY, baseY + value.translation.height))
                        let nextSide: VideoCallPresentation.Anchor.Side = finalX < (minX + maxX) / 2 ? .leading : .trailing
                        let nextVertical = maxY > minY ? (finalY - minY) / (maxY - minY) : anchor.vertical
                        anchor = .init(side: nextSide, vertical: nextVertical)
                    }
            )
            .accessibilityLabel(AppLanguage.text("恢复全屏语音通话"))
        }
    }
}

@MainActor
private final class CallPiPSource {
    weak var view: UIView?
}

@MainActor
private struct ConferenceVideoTabs: View {
    let choices: [ConferenceVideoChoice]
    let selected: UInt32?
    let select: (UInt32) -> Void

    var body: some View {
        if !choices.isEmpty {
            ScrollView(.horizontal) {
                HStack(spacing: 8) {
                    ForEach(choices) { choice in
                        Button { select(choice.id) } label: {
                            Label(choice.name, systemImage: choice.id == selected ? "video.fill" : "video")
                                .lineLimit(1).font(.footnote.weight(.semibold))
                                .padding(.horizontal, 12).frame(minHeight: 44)
                                .background(choice.id == selected ? Color.teal.opacity(0.24) : Color.secondary.opacity(0.13),
                                            in: Capsule())
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(choice.id == selected ? .isSelected : [])
                    }
                }
            }
            .scrollIndicators(.hidden)
        }
    }
}

@MainActor
struct ConferenceVideoStage: View {
    let receiver: CallVideoReceiver?
    let playing: Bool
    let rotated: Bool
    let choices: [ConferenceVideoChoice]
    let selected: UInt32?
    let unavailable: Bool
    let select: (UInt32) -> Void
    let camera: CallCameraStatus
    let preview: AVCaptureVideoPreviewLayer?
    let toggleCamera: () -> Void
    var onSwitchCamera: (() -> Void)? = nil

    var body: some View {
        VStack(spacing: 5) {
            ZStack {
                Color.black
                if let receiver {
                    VideoOutputSurface(frameLayer: receiver.layer, rotated: rotated)
                        .id(ObjectIdentifier(receiver))
                        .accessibilityLabel(choices.first(where: { $0.id == selected }).map { AppLanguage.text("call.video.member", defaultValue: "\($0.name) 的视频") } ?? AppLanguage.text("群通话视频"))
                }
                if !playing {
                    Label(unavailable ? AppLanguage.text("部分视频不可用，仍可语音通话") :
                        choices.isEmpty ? AppLanguage.text("暂无成员开启摄像头") : AppLanguage.text("正在接收视频…"), systemImage: "video")
                        .multilineTextAlignment(.center)
                        .font(.footnote).foregroundStyle(.white)
                        .padding(.horizontal, 12)
                }
            }
            .frame(height: 162)
            .clipShape(RoundedRectangle(cornerRadius: 14))
            .modifier(CallCameraOverlay(camera: camera, preview: preview, toggle: toggleCamera, onSwitchCamera: onSwitchCamera))
            ConferenceVideoTabs(choices: choices, selected: selected, select: select)
        }
        .padding(.horizontal, 14)
    }
}

@MainActor
struct LiveVideoStage: View {
    let receiver: CallVideoReceiver?
    let playing: Bool
    let rotated: Bool
    let camera: CallCameraStatus
    let preview: AVCaptureVideoPreviewLayer?
    let toggleCamera: () -> Void
    var onSwitchCamera: (() -> Void)? = nil

    var body: some View {
        ZStack {
            Color.black
            if let receiver {
                VideoOutputSurface(frameLayer: receiver.layer, rotated: rotated)
                    .id(ObjectIdentifier(receiver))
                    .accessibilityLabel("对方的视频")
            }
            if !playing {
                Label("等待对方视频…", systemImage: "video")
                    .font(.footnote).foregroundStyle(.white)
            }
        }
        .frame(height: 166)
        .clipShape(RoundedRectangle(cornerRadius: 14))
        .modifier(CallCameraOverlay(camera: camera, preview: preview, toggle: toggleCamera, onSwitchCamera: onSwitchCamera))
        .padding(.horizontal, 14)
    }
}

@MainActor
private struct CallCameraOverlay: ViewModifier {
    let camera: CallCameraStatus
    let preview: AVCaptureVideoPreviewLayer?
    let toggle: () -> Void
    var onSwitchCamera: (() -> Void)? = nil

    func body(content: Content) -> some View {
        content
        .overlay(alignment: .topTrailing) {
            if let preview, camera == .on {
                CameraPreviewSurface(preview: preview)
                    .frame(width: 62, height: 81)
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .overlay { RoundedRectangle(cornerRadius: 8).strokeBorder(.white.opacity(0.7)) }
                    .padding(8)
                    .accessibilityLabel("本机镜头预览")
            }
        }
        .overlay(alignment: .bottomTrailing) {
            HStack(spacing: 6) {
                if camera == .on, let onSwitchCamera {
                    Button(action: onSwitchCamera) {
                        Label(AppLanguage.text("翻转镜头"), systemImage: "camera.rotate.fill")
                            .labelStyle(.iconOnly)
                            .font(.caption.weight(.semibold))
                            .frame(width: 44, height: 44)
                            .background(.black.opacity(0.76), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(AppLanguage.text("翻转镜头"))
                    .foregroundStyle(.white)
                }
                Button(action: toggle) {
                    Label(camera.title, systemImage: camera == .on ? "video.fill" : "video.slash")
                        .font(.caption2.weight(.medium))
                        .padding(.horizontal, 10).frame(minHeight: 44)
                        .background(.black.opacity(0.76), in: Capsule())
                }
                .buttonStyle(.plain)
                .accessibilityHint(camera == .on || camera == .waiting ? AppLanguage.text("关闭本机镜头") : AppLanguage.text("开启本机镜头"))
                .disabled(camera == .unavailable)
                .foregroundStyle(.white)
            }
            .padding(8)
        }
    }

}

private extension CallCameraStatus {
    var title: String {
        switch self {
        case .unavailable: AppLanguage.text("本机镜头不可用")
        case .off: AppLanguage.text("开启本机镜头")
        case .waiting: AppLanguage.text("正在开启 · 可取消")
        case .on: AppLanguage.text("关闭本机镜头")
        case .failed: AppLanguage.text("镜头未开启")
        }
    }
}

struct CallResultToast: View {
    let text: String

    private var iconAndTint: (String, Color) {
        if text.contains("中断") || text.contains("失败") || text.contains("未确认") {
            return ("exclamationmark.triangle.fill", .orange)
        }
        if text.contains("忙线") || text.contains("拒绝") || text.contains("无应答") || text.contains("未接听") {
            return ("phone.badge.xmark", .orange)
        }
        if text.contains("其他设备") {
            return ("iphone.and.arrow.forward", .teal)
        }
        if text.contains("已挂断") || text.contains("已结束") || text.contains("已取消") {
            return ("phone.down.fill", .secondary)
        }
        return ("phone.fill", Color(red: 0.03, green: 0.76, blue: 0.38))
    }

    var body: some View {
        let (symbol, tint) = iconAndTint
        HStack(spacing: 8) {
            Image(systemName: symbol)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(tint)
            Text(text)
                .font(.subheadline.weight(.medium))
                .multilineTextAlignment(.leading)
                .foregroundStyle(.white)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(.black.opacity(0.86), in: Capsule())
        .shadow(color: .black.opacity(0.22), radius: 8, y: 4)
        .padding(.horizontal, 20)
        .padding(.top, 8)
        .allowsHitTesting(false)
    }
}

private struct CameraPreviewSurface: UIViewRepresentable {
    let preview: AVCaptureVideoPreviewLayer

    final class Surface: UIView {
        weak var preview: AVCaptureVideoPreviewLayer?

        func mount(_ next: AVCaptureVideoPreviewLayer) {
            guard preview !== next else { return }
            unmount()
            preview = next
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            layer.addSublayer(next)
            next.frame = bounds
            CATransaction.commit()
        }

        func unmount() {
            if let preview, preview.superlayer === layer { preview.removeFromSuperlayer() }
            preview = nil
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            guard let preview, preview.superlayer === layer else { return }
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            preview.frame = bounds
            CATransaction.commit()
        }
    }

    func makeUIView(context: Context) -> Surface {
        let view = Surface()
        view.mount(preview)
        return view
    }
    func updateUIView(_ view: Surface, context: Context) { view.mount(preview) }
    static func dismantleUIView(_ view: Surface, coordinator: ()) { view.unmount() }
}

private struct VideoOutputSurface: UIViewRepresentable {
    let frameLayer: AVSampleBufferDisplayLayer?
    let rotated: Bool
    var pictureInPictureSource: CallPiPSource? = nil

    final class Host: UIView {
        private(set) var frameLayer: AVSampleBufferDisplayLayer?
        var rotated = false

        init(_ frameLayer: AVSampleBufferDisplayLayer?) {
            super.init(frame: .zero)
            isUserInteractionEnabled = false
            clipsToBounds = true
            show(frameLayer)
        }
        required init?(coder: NSCoder) { nil }

        func show(_ frameLayer: AVSampleBufferDisplayLayer?) {
            if self.frameLayer !== frameLayer {
                if self.frameLayer?.superlayer === layer { self.frameLayer?.removeFromSuperlayer() }
                self.frameLayer = frameLayer
            }
            if let frameLayer, frameLayer.superlayer !== layer {
                layer.addSublayer(frameLayer)
                setNeedsLayout()
            }
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            guard let frameLayer, frameLayer.superlayer === layer else { return }
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            frameLayer.bounds = .init(origin: .zero,
                size: rotated ? .init(width: bounds.height, height: bounds.width) : bounds.size)
            frameLayer.position = .init(x: bounds.midX, y: bounds.midY)
            frameLayer.setAffineTransform(rotated ? .init(rotationAngle: .pi / 2) : .identity)
            CATransaction.commit()
        }
    }

    func makeUIView(context: Context) -> Host {
        let view = Host(frameLayer)
        pictureInPictureSource?.view = view
        return view
    }
    func updateUIView(_ view: Host, context: Context) {
        if view.frameLayer !== frameLayer { view.show(frameLayer) }
        if view.rotated != rotated { view.rotated = rotated; view.setNeedsLayout() }
    }
    static func dismantleUIView(_ view: Host, coordinator: ()) {
        // A different surface may already have claimed the same renderer.
        if let frameLayer = view.frameLayer, frameLayer.superlayer === view.layer {
            frameLayer.removeFromSuperlayer()
        }
    }
}

@MainActor
struct VoiceDialButton: View {
    let workspace: NativeWorkspace
    let store: DemoStore
    let chat: Chat
    var iconOnly = false
    @State private var selection: VoiceDialSelection?
    @State private var confirming = false

    var body: some View {
        if let target = workspace.voiceDialSelection(for: chat, in: store) {
            Button {
                selection = target
                confirming = true
            } label: {
                if iconOnly {
                    Image(systemName: "phone").frame(minWidth: 44, minHeight: 44)
                        .accessibilityLabel("发起通话")
                } else {
                    Label("发起通话", systemImage: "phone")
                }
            }
            .confirmationDialog("发起通话？", isPresented: $confirming,
                                titleVisibility: .visible, presenting: selection) { confirmed in
                Button("语音通话") {
                    selection = nil
                    workspace.dialVoice(confirmed, for: chat, in: store)
                }
                Button("视频通话") {
                    selection = nil
                    workspace.dialVoice(confirmed, for: chat, in: store, video: true)
                }
                Button(AppLanguage.text("取消"), role: .cancel) { selection = nil }
            } message: { confirmed in
                Text(AppLanguage.text("call.dial.confirm", defaultValue: "呼叫\(confirmed.name)（\(confirmed.peer)）。麦克风和本机镜头默认关闭。"))
            }
            .onAppear {
                workspace.ensureCallKitObserver()
            }
        }
    }
}

@MainActor
struct GroupVoicePicker: View {
    let workspace: NativeWorkspace
    let store: DemoStore
    let chat: Chat
    var callID: String? = nil
    @Environment(\.dismiss) private var dismiss
    @State private var loading = true
    @State private var refreshed = false
    @State private var query = ""
    @State private var selected: Set<String> = []
    @State private var confirming = false
    @State private var confirmedSelection: GroupVoiceSelection?

    private var members: [GroupMember] {
        guard refreshed else { return [] }
        return store.matchingGroupMembers(workspace.groupVoiceCandidates(for: chat, in: store, callID: callID), query: query)
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Label(store.currentTitle(chat), systemImage: "person.2.fill")
                        .font(.headline)
                        .foregroundStyle(.teal)
                    Text(callID == nil ? AppLanguage.text("只有选中的群成员会收到邀请。加入时默认静音。")
                         : AppLanguage.text("只邀请所选成员，不会新建群通话。"))
                        .font(.footnote).foregroundStyle(.secondary)
                }
                Section {
                    if loading {
                        ProgressView("正在核对群成员…")
                    } else if !refreshed {
                        Button("重新加载群成员") { Task { await refresh() } }
                    } else if members.isEmpty {
                        Text(query.isEmpty ? AppLanguage.text("没有可邀请的群成员") : AppLanguage.text("没有匹配的群成员"))
                            .foregroundStyle(.secondary)
                    }
                    ForEach(members) { member in
                        let checked = selected.contains(member.id)
                        Button {
                            if checked { selected.remove(member.id) }
                            else if selected.count < GroupVoiceSelection.limit { selected.insert(member.id) }
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(member.displayName).foregroundStyle(.primary)
                                    let details = store.memberSearchDetails(member)
                                    if !details.isEmpty {
                                        Text(verbatim: details.joined(separator: " · "))
                                            .font(.caption).foregroundStyle(.secondary).lineLimit(2)
                                    }
                                    if member.displayName != member.id {
                                        Text(member.id).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                                    }
                                }
                                Spacer()
                                Image(systemName: checked ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(checked ? Color.teal : Color.secondary)
                                    .accessibilityHidden(true)
                            }
                            .frame(minHeight: 44)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(checked ? .isSelected : [])
                        .disabled(!checked && selected.count >= GroupVoiceSelection.limit)
                    }
                } header: {
                    Text(AppLanguage.text("call.group.select", defaultValue: "选择群成员 · 已选 \(selected.count) 人"))
                }
            }
            .searchable(text: $query, prompt: "搜索群成员")
            .navigationTitle(callID == nil ? AppLanguage.text("发起群通话") : AppLanguage.text("邀请群成员"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
            }
            .safeAreaInset(edge: .bottom) {
                Button {
                    if let selection = workspace.groupVoiceSelection(selected, for: chat, in: store, callID: callID) {
                        confirmedSelection = selection
                        confirming = true
                    }
                } label: {
                    Label(selected.isEmpty ? AppLanguage.text("选择后继续") : AppLanguage.text("call.group.continue", defaultValue: "继续 · \(selected.count) 人"), systemImage: "phone.fill")
                        .fontWeight(.semibold)
                        .frame(maxWidth: .infinity, minHeight: 44)
                }
                .buttonStyle(.borderedProminent)
                .disabled(!refreshed || selected.isEmpty || !workspace.canPickGroupVoice(chat, in: store, callID: callID))
                .padding(.horizontal, 20).padding(.vertical, 8)
                .background(.bar)
            }
            .alert("向选中的群成员发出邀请？", isPresented: $confirming, presenting: confirmedSelection) { target in
                Button(callID == nil ? AppLanguage.text("发起语音") : AppLanguage.text("call.group.invite", defaultValue: "确认邀请 \(target.members.count) 人")) {
                    guard workspace.groupVoiceSelection(selected, for: chat, in: store, callID: callID) == target else {
                        confirmedSelection = nil
                        Task { await refresh() }
                        return
                    }
                    if callID != nil {
                        Task { await workspace.inviteGroupVoiceMembers(target, for: chat, in: store) }
                    } else {
                        workspace.startGroupVoice(target, for: chat, in: store)
                    }
                    dismiss()
                }
                if callID == nil {
                    Button("发起视频（本机摄像头关闭）") {
                        guard workspace.groupVoiceSelection(selected, for: chat, in: store) == target else {
                            confirmedSelection = nil
                            Task { await refresh() }
                            return
                        }
                        workspace.startGroupVoice(target, for: chat, in: store, video: true)
                        dismiss()
                    }
                }
                Button(AppLanguage.text("返回选择"), role: .cancel) { confirmedSelection = nil }
            } message: { target in
                let names = ListFormatter.localizedString(byJoining: target.members.prefix(4).map(\.displayName))
                Text(target.members.count > 4
                     ? AppLanguage.text("call.group.review.total", defaultValue: "\(target.name) · \(names) 等 \(target.members.count) 人")
                     : AppLanguage.text("call.group.review", defaultValue: "\(target.name) · \(names)"))
            }
        }
        .task { await refresh() }
    }

    private func refresh() async {
        loading = true
        refreshed = false
        let loaded = await workspace.refreshRoster(chat.id)
        guard !Task.isCancelled else { return }
        refreshed = loaded
        selected.formIntersection(workspace.groupVoiceCandidates(for: chat, in: store, callID: callID).map(\.id))
        loading = false
    }
}
