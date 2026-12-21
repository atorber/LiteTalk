import ChatCore
import Foundation
import LocalAuthentication
import Observation
#if os(iOS)
import AVFoundation
import PhotosUI
import Speech
import SwiftUI
import UIKit
#endif

enum AppLanguage: String, CaseIterable, Identifiable {
    case system, simplifiedChinese, english

    static let storageKey = "xiaomei.language.v1"
    var id: Self { self }

    init(saved: String) { self = Self(rawValue: saved) ?? .system }

    private var languageCode: String? {
        switch self {
        case .system: nil
        case .simplifiedChinese: "zh-Hans"
        case .english: "en"
        }
    }

    var locale: Locale { languageCode.map(Locale.init(identifier:)) ?? .autoupdatingCurrent }

    private static let chineseBundle = loadBundle("zh-Hans")
    private static let englishBundle = loadBundle("en")

    private static func loadBundle(_ language: String) -> Bundle {
        Bundle.main.url(forResource: language, withExtension: "lproj")
            .flatMap(Bundle.init(url:)) ?? .main
    }

    private var bundle: Bundle {
        switch self {
        case .system: .main
        case .simplifiedChinese: Self.chineseBundle
        case .english: Self.englishBundle
        }
    }

    private static var current: Self {
        .init(saved: UserDefaults.standard.string(forKey: storageKey) ?? "")
    }

    // Non-view strings (notifications, model labels, diagnostics) also need
    // the in-app preference; SwiftUI's Locale environment isn't available here.
    static func text(_ value: String.LocalizationValue) -> String {
        let language = current
        return String(localized: value, bundle: language.bundle, locale: language.locale)
    }

    static func text(_ key: StaticString, defaultValue: String.LocalizationValue) -> String {
        let language = current
        return String(localized: key, defaultValue: defaultValue, bundle: language.bundle, locale: language.locale)
    }
}

enum AppAppearance: String, CaseIterable, Identifiable {
    case system, light, dark

    static let storageKey = "xiaomei.appearance.v1"
    var id: Self { self }

    init(saved: String) { self = Self(rawValue: saved) ?? .system }

    var title: String {
        switch self {
        case .system: AppLanguage.text("跟随系统")
        case .light: AppLanguage.text("浅色")
        case .dark: AppLanguage.text("深色")
        }
    }
}

#if os(iOS)
import SwiftUI

extension AppLanguage {
    var label: LocalizedStringKey {
        switch self {
        case .system: "跟随系统"
        case .simplifiedChinese: "简体中文"
        case .english: "English"
        }
    }
}

extension AppAppearance {
    var preferredScheme: ColorScheme? {
        switch self {
        case .system: nil
        case .light: .light
        case .dark: .dark
        }
    }

    var symbol: String {
        switch self {
        case .system: "circle.lefthalf.filled"
        case .light: "sun.max"
        case .dark: "moon"
        }
    }
}

enum AppPalette {
    static let accent = Color("XiaoeAccent")
    static let chatCanvas = Color("ChatCanvas")
    static let incomingBubble = Color("ChatIncoming")
    static let outgoingBubble = Color("ChatOutgoing")

    static func bubble(outgoing: Bool) -> Color {
        outgoing ? outgoingBubble : incomingBubble
    }
}

@MainActor
struct AppAppearancePanel: View {
    @Binding var selection: AppAppearance
    var workspace: NativeWorkspace? = nil
    var store: DemoStore? = nil
    @State private var showCareQuickCall = false
    @State private var showHearingAid = false

    var body: some View {
        Form {
            Section("聊天预览") { preview }
            Section {
                ForEach(AppAppearance.allCases) { option in
                    Button {
                        selection = option
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: option.symbol)
                                .foregroundStyle(AppPalette.accent)
                                .frame(width: 26)
                                .accessibilityHidden(true)
                            Text(option.title).foregroundStyle(.primary)
                            Spacer(minLength: 7)
                            if selection == option {
                                Image(systemName: "checkmark.circle.fill")
                                    .foregroundStyle(AppPalette.accent)
                                    .accessibilityHidden(true)
                            }
                        }
                        .frame(minHeight: 44)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(selection == option ? .isSelected : [])
                }
            } header: {
                Text("界面外观")
            } footer: {
                Text("仅影响这台设备上的小而美。跟随系统会随 iOS 外观设置切换。")
            }

            Section {
                Toggle(AppLanguage.text("关怀模式（超大字体与高对比）"), isOn: Binding(
                    get: { CareModePreferences.shared.careModeEnabled },
                    set: { CareModePreferences.shared.careModeEnabled = $0 }
                ))
                Toggle(AppLanguage.text("点击消息朗读文字"), isOn: Binding(
                    get: { CareModePreferences.shared.tapToSpeakEnabled },
                    set: { CareModePreferences.shared.tapToSpeakEnabled = $0 }
                ))
                Button {
                    showCareQuickCall = true
                } label: {
                    Label(AppLanguage.text("关怀一键通话"), systemImage: "phone.circle.fill")
                }
                Button {
                    showHearingAid = true
                } label: {
                    Label(AppLanguage.text("无障碍：听障助听模式"), systemImage: "ear.and.waveform")
                }
                if !CareModePreferences.shared.careModeEnabled {
                    VStack(alignment: .leading, spacing: 10) {
                        HStack {
                            Text(AppLanguage.text("字体大小：\(CareModePreferences.shared.fontScale.title)"))
                                .font(.subheadline)
                            Spacer()
                            let isDefault = CareModePreferences.shared.fontScale == .standard
                            Button(AppLanguage.text("恢复默认")) {
                                CareModePreferences.shared.fontScale = .standard
                            }
                            .font(.footnote.weight(.medium))
                            .frame(minHeight: 28)
                            .opacity(isDefault ? 0 : 1)
                            .disabled(isDefault)
                        }
                        Slider(
                            value: Binding(
                                get: { Double(CareModePreferences.shared.fontScale.sliderIndex) },
                                set: { CareModePreferences.shared.fontScale = AppFontScale.fromSliderIndex(Int($0.rounded())) }
                            ),
                            in: 0...Double(AppFontScale.allCases.count - 1),
                            step: 1
                        )
                        HStack {
                            Text(AppLanguage.text("A 小"))
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                            Spacer()
                            Text(AppLanguage.text("标准"))
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                            Spacer()
                            Text(AppLanguage.text("大 A"))
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 2)
                }
            } header: {
                Text(AppLanguage.text("关怀与字体模式"))
            }

            Section(header: Text(AppLanguage.text("安全与聊天背景"))) {
                Toggle(AppLanguage.text("Face ID / 系统密码应用锁"), isOn: Binding(
                    get: { AppLockManager.shared.lockEnabled },
                    set: { AppLockManager.shared.setEnabled($0) }
                ))
                NavigationLink {
                    ChatWallpaperPickerView(threadID: nil)
                } label: {
                    Label(AppLanguage.text("全局聊天背景"), systemImage: "photo.on.rectangle.angled")
                }
            }
        }
        .navigationTitle("外观")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showCareQuickCall) {
            CareQuickCallSheet(workspace: workspace, store: store)
        }
        .sheet(isPresented: $showHearingAid) {
            HearingAidAssistantSheet()
        }
    }

    private var preview: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label("小而美", systemImage: "bubble.left.and.bubble.right")
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(AppPalette.accent)
            sample("就这么定了，周末见。", outgoing: false)
            sample("好，到时候见。", outgoing: true)
        }
        .padding(15)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(AppPalette.chatCanvas, in: RoundedRectangle(cornerRadius: 15))
        .overlay { RoundedRectangle(cornerRadius: 15).strokeBorder(.primary.opacity(0.10)) }
        .dynamicTypeSize(CareModePreferences.shared.effectiveDynamicTypeSize ?? .large)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("聊天配色预览")
    }

    private func sample(_ text: LocalizedStringKey, outgoing: Bool) -> some View {
        Text(text)
            .font(.subheadline)
            .padding(.horizontal, 10)
            .padding(.vertical, 8)
            .background(AppPalette.bubble(outgoing: outgoing), in: RoundedRectangle(cornerRadius: 11))
            .frame(maxWidth: .infinity, alignment: outgoing ? .trailing : .leading)
    }
}

// MARK: - 关怀模式与字体缩放

enum AppFontScale: String, CaseIterable, Identifiable {
    case compact, standard, large, extraLarge, huge
    var id: Self { self }

    var title: String {
        switch self {
        case .compact: return AppLanguage.text("紧凑")
        case .standard: return AppLanguage.text("标准")
        case .large: return AppLanguage.text("较大")
        case .extraLarge: return AppLanguage.text("特大")
        case .huge: return AppLanguage.text("超大")
        }
    }

    var dynamicSize: DynamicTypeSize {
        switch self {
        case .compact: return .medium
        case .standard: return .large
        case .large: return .xxLarge
        case .extraLarge: return .accessibility2
        case .huge: return .accessibility3
        }
    }

    var sliderIndex: Int {
        Self.allCases.firstIndex(of: self) ?? 1
    }

    static func fromSliderIndex(_ index: Int) -> AppFontScale {
        let clamped = min(max(index, 0), allCases.count - 1)
        return allCases[clamped]
    }
}

@MainActor
@Observable
final class CareModePreferences {
    static let shared = CareModePreferences()

    private let careKey = "xiaomei.caremode.enabled.v1"
    private let scaleKey = "xiaomei.fontscale.v1"
    private let tapToSpeakKey = "xiaomei.caremode.taptospeak.v1"
    private let quickCallPeersKey = "xiaomei.caremode.quickcall.peers.v1"

    var careModeEnabled: Bool {
        didSet { UserDefaults.standard.set(careModeEnabled, forKey: careKey) }
    }
    var fontScale: AppFontScale {
        didSet { UserDefaults.standard.set(fontScale.rawValue, forKey: scaleKey) }
    }
    var tapToSpeakEnabled: Bool {
        didSet { UserDefaults.standard.set(tapToSpeakEnabled, forKey: tapToSpeakKey) }
    }
    var quickCallPeers: [String] {
        didSet { UserDefaults.standard.set(quickCallPeers, forKey: quickCallPeersKey) }
    }

    var effectiveDynamicTypeSize: DynamicTypeSize? {
        if careModeEnabled { return .accessibility3 }
        if fontScale == .standard { return nil }
        return fontScale.dynamicSize
    }

    private init() {
        self.careModeEnabled = UserDefaults.standard.bool(forKey: careKey)
        let saved = UserDefaults.standard.string(forKey: scaleKey) ?? ""
        self.fontScale = AppFontScale(rawValue: saved) ?? .standard
        self.tapToSpeakEnabled = UserDefaults.standard.bool(forKey: tapToSpeakKey)
        self.quickCallPeers = UserDefaults.standard.stringArray(forKey: quickCallPeersKey) ?? []
    }

    func addQuickCallPeer(_ peerID: String) {
        let trimmed = peerID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !quickCallPeers.contains(trimmed) else { return }
        quickCallPeers.append(trimmed)
    }

    func removeQuickCallPeer(_ peerID: String) {
        quickCallPeers.removeAll { $0 == peerID }
    }
}

// MARK: - 关怀一键通话

@MainActor
struct CareQuickCallSheet: View {
    var workspace: NativeWorkspace? = nil
    var store: DemoStore? = nil

    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var prefs = CareModePreferences.shared
    @State private var showPicker = false
    @State private var editingPeers = false
    @State private var callStatusAlert: String?
    @State private var showSettingsOption = false
    @State private var dialingPeer: String?

    private var resolvedContacts: [Chat] {
        prefs.quickCallPeers.map { peerID in
            if let existing = store?.chats.first(where: { $0.id == peerID }) {
                return existing
            }
            return Chat(id: peerID, title: peerID, symbol: "person.fill", tint: 0, group: false)
        }
    }

    private let columns = [
        GridItem(.flexible(), spacing: 14),
        GridItem(.flexible(), spacing: 14)
    ]

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(AppLanguage.text("常用家人快捷通话"))
                            .font(.title2.bold())
                        Text(AppLanguage.text("点击下方大按钮即可直接向家人发起语音或视频通话"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }

                    if resolvedContacts.isEmpty {
                        VStack(spacing: 16) {
                            Image(systemName: "person.2.circle.fill")
                                .font(.system(size: 54))
                                .foregroundStyle(AppPalette.accent)
                            Text(AppLanguage.text("暂未添加常用联系人"))
                                .font(.title3.bold())
                            Text(AppLanguage.text("可从通讯录添加家人或常用联系人，开启大字高对比度一键呼叫。"))
                                .font(.body)
                                .foregroundStyle(.secondary)
                                .multilineTextAlignment(.center)
                            Button {
                                showPicker = true
                            } label: {
                                Label(AppLanguage.text("从通讯录添加家人"), systemImage: "plus.circle.fill")
                                    .font(.headline)
                                    .frame(maxWidth: .infinity, minHeight: 52)
                            }
                            .buttonStyle(.borderedProminent)
                        }
                        .padding(24)
                        .frame(maxWidth: .infinity)
                        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 18))
                    } else {
                        LazyVGrid(columns: columns, spacing: 14) {
                            ForEach(resolvedContacts) { chat in
                                quickCallCard(chat)
                            }
                        }
                    }
                }
                .padding()
            }
            .background(Color(.systemGroupedBackground))
            .navigationTitle(AppLanguage.text("关怀一键通话"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
                ToolbarItemGroup(placement: .topBarTrailing) {
                    if !resolvedContacts.isEmpty {
                        Button(editingPeers ? AppLanguage.text("完成") : AppLanguage.text("管理")) {
                            editingPeers.toggle()
                        }
                    }
                    Button {
                        showPicker = true
                    } label: {
                        Image(systemName: "person.badge.plus")
                    }
                    .accessibilityLabel(AppLanguage.text("添加联系人"))
                }
            }
            .sheet(isPresented: $showPicker) {
                CareContactPickerSheet(store: store, workspace: workspace) { selected in
                    prefs.addQuickCallPeer(selected.id)
                }
            }
            .alert(AppLanguage.text("无法发起通话"), isPresented: Binding(
                get: { callStatusAlert != nil },
                set: { if !$0 { callStatusAlert = nil; showSettingsOption = false } }
            )) {
                if showSettingsOption {
                    Button(AppLanguage.text("前往系统设置")) {
                        if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                    }
                }
                Button(AppLanguage.text("知道了"), role: .cancel) {
                    callStatusAlert = nil
                    showSettingsOption = false
                }
            } message: {
                Text(callStatusAlert ?? "")
            }
        }
    }

    private func quickCallCard(_ chat: Chat) -> some View {
        let displayName = store?.currentTitle(chat) ?? chat.title
        let busy = dialingPeer == chat.id
        return VStack(spacing: 12) {
            ZStack(alignment: .topTrailing) {
                Avatar(chat: chat, size: 78, store: store, workspace: workspace)
                if editingPeers {
                    Button {
                        prefs.removeQuickCallPeer(chat.id)
                    } label: {
                        Image(systemName: "minus.circle.fill")
                            .font(.title2)
                            .foregroundStyle(.white, .red)
                    }
                    .offset(x: 8, y: -8)
                }
            }
            Text(verbatim: displayName)
                .font(.title3.bold())
                .foregroundStyle(.primary)
                .lineLimit(2)
                .multilineTextAlignment(.center)
                .frame(minHeight: 44)

            VStack(spacing: 8) {
                Button {
                    Task { await initiateCall(chat: chat, video: false) }
                } label: {
                    Label(AppLanguage.text("语音通话"), systemImage: "phone.fill")
                        .font(.headline)
                        .frame(maxWidth: .infinity, minHeight: 46)
                }
                .buttonStyle(.borderedProminent)
                .tint(.green)
                .disabled(busy || editingPeers)

                Button {
                    Task { await initiateCall(chat: chat, video: true) }
                } label: {
                    Label(AppLanguage.text("视频通话"), systemImage: "video.fill")
                        .font(.headline)
                        .frame(maxWidth: .infinity, minHeight: 46)
                }
                .buttonStyle(.borderedProminent)
                .tint(.blue)
                .disabled(busy || editingPeers)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 18))
        .overlay(
            RoundedRectangle(cornerRadius: 18)
                .strokeBorder(Color.primary.opacity(0.14), lineWidth: 1)
        )
    }

    private func initiateCall(chat: Chat, video: Bool) async {
        guard let workspace, let store, workspace.phase == .connected else {
            showSettingsOption = false
            callStatusAlert = AppLanguage.text("请先连接微信账号后再发起通话。")
            return
        }
        dialingPeer = chat.id
        defer { dialingPeer = nil }
        await workspace.prepareCallMicrophone()
        if !workspace.callMicAllowed {
            showSettingsOption = true
            callStatusAlert = AppLanguage.text("未获得麦克风权限，请在系统设置中允许小而美使用麦克风。")
            return
        }
        if video {
            await workspace.prepareCallCamera()
        }
        guard let selection = workspace.voiceDialSelection(for: chat, in: store) else {
            showSettingsOption = false
            callStatusAlert = AppLanguage.text("当前暂无法向「\(store.currentTitle(chat))」发起直连通话，请确认该联系人可发消息且当前没有正在进行的通话。")
            return
        }
        workspace.dialVoice(selection, for: chat, in: store, video: video)
        dismiss()
    }
}

@MainActor
private struct CareContactPickerSheet: View {
    let store: DemoStore?
    let workspace: NativeWorkspace?
    let onSelect: (Chat) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var search = ""

    private var contacts: [Chat] {
        guard let store else { return [] }
        let q = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let base = store.chats.filter { chat in
            !chat.group && !chat.isFileTransfer && !chat.id.hasPrefix("gh_")
                && store.canMessageIdentity(chat.id)
                && !CareModePreferences.shared.quickCallPeers.contains(chat.id)
        }
        guard !q.isEmpty else { return base }
        return base.filter {
            store.currentTitle($0).localizedStandardContains(q) || $0.id.localizedStandardContains(q)
        }
    }

    var body: some View {
        NavigationStack {
            List {
                if contacts.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("没有可选联系人"),
                        systemImage: "person.crop.circle.badge.exclamationmark",
                        description: Text(AppLanguage.text("请先同步通讯录，或所有合适联系人均已添加。"))
                    )
                } else {
                    ForEach(contacts) { contact in
                        Button {
                            onSelect(contact)
                            dismiss()
                        } label: {
                            HStack(spacing: 12) {
                                Avatar(chat: contact, size: 42, store: store, workspace: workspace)
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(verbatim: store?.currentTitle(contact) ?? contact.title)
                                        .font(.headline)
                                    if contact.id != (store?.currentTitle(contact) ?? contact.title) {
                                        Text(verbatim: contact.id)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                Spacer()
                                Image(systemName: "plus.circle.fill")
                                    .foregroundStyle(.tint)
                            }
                            .frame(minHeight: 48)
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .searchable(text: $search, prompt: AppLanguage.text("搜索家人或好友"))
            .navigationTitle(AppLanguage.text("添加常用联系人"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
            }
        }
    }
}

// MARK: - 无障碍：听障助听模式

private final class HearingAidAudioBridge: @unchecked Sendable {
    let audioEngine = AVAudioEngine()
    var recognitionRequest: SFSpeechAudioBufferRecognitionRequest?
    var recognitionTask: SFSpeechRecognitionTask?
    let speechRecognizer = SFSpeechRecognizer(locale: Locale(identifier: "zh-CN")) ?? SFSpeechRecognizer()
    let synthesizer = AVSpeechSynthesizer()
    var hasInputTap = false
    var audioSessionActive = false

    func teardownImmediately() {
        var touchedSession = audioSessionActive
        if synthesizer.isSpeaking {
            synthesizer.stopSpeaking(at: .immediate)
            touchedSession = true
        }
        if audioEngine.isRunning {
            audioEngine.stop()
            touchedSession = true
        }
        if hasInputTap {
            audioEngine.inputNode.removeTap(onBus: 0)
            hasInputTap = false
            touchedSession = true
        }
        if let request = recognitionRequest {
            request.endAudio()
            recognitionRequest = nil
        }
        if let task = recognitionTask {
            task.cancel()
            recognitionTask = nil
        }
        audioSessionActive = false
        if touchedSession {
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        }
    }
}

@MainActor
@Observable
final class HearingAidController {
    var isListening = false
    var transcript = ""
    var levelNormalized: Float = 0
    var levelDecibels: Float = -60
    var statusNotice: String?
    var permissionDenied = false

    @ObservationIgnored private let bridge = HearingAidAudioBridge()
    @ObservationIgnored private var isStarting = false
    @ObservationIgnored private var sessionToken = UUID()

    deinit {
        bridge.teardownImmediately()
    }

    func toggleListening() {
        if isListening || isStarting {
            stopListening()
        } else {
            Task { await startListening() }
        }
    }

    func startListening() async {
        guard !isListening, !isStarting else { return }
        let token = UUID()
        sessionToken = token
        isStarting = true
        defer {
            if sessionToken == token {
                isStarting = false
            }
        }
        statusNotice = nil
        permissionDenied = false

        let micOK = await AVAudioApplication.requestRecordPermission()
        guard sessionToken == token, !Task.isCancelled else { return }
        guard micOK else {
            permissionDenied = true
            statusNotice = AppLanguage.text("未获得麦克风权限，无法实时转录语音。")
            return
        }

        let speechAuth = await withCheckedContinuation { continuation in
            SFSpeechRecognizer.requestAuthorization { status in
                continuation.resume(returning: status)
            }
        }
        guard sessionToken == token, !Task.isCancelled else { return }
        guard speechAuth == .authorized else {
            permissionDenied = true
            statusNotice = AppLanguage.text("未获得语音识别权限，请在系统设置中允许语音识别。")
            return
        }

        guard let recognizer = bridge.speechRecognizer, recognizer.isAvailable else {
            statusNotice = AppLanguage.text("当前设备语音识别服务暂不可用。")
            return
        }

        teardownAudioPipeline(deactivateSession: false)

        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playAndRecord, mode: .measurement, options: [.defaultToSpeaker, .allowBluetoothHFP])
            try session.setActive(true, options: .notifyOthersOnDeactivation)
            bridge.audioSessionActive = true

            let request = SFSpeechAudioBufferRecognitionRequest()
            request.shouldReportPartialResults = true
            if recognizer.supportsOnDeviceRecognition {
                request.requiresOnDeviceRecognition = false
            }
            bridge.recognitionRequest = request

            let inputNode = bridge.audioEngine.inputNode
            let recordingFormat = inputNode.outputFormat(forBus: 0)
            guard recordingFormat.sampleRate > 0, recordingFormat.channelCount > 0 else {
                statusNotice = AppLanguage.text("未检测到可用的音频输入设备。")
                teardownAudioPipeline(deactivateSession: true)
                return
            }
            if bridge.hasInputTap {
                inputNode.removeTap(onBus: 0)
                bridge.hasInputTap = false
            }
            inputNode.installTap(onBus: 0, bufferSize: 1024, format: recordingFormat) { [weak self, weak request] buffer, _ in
                request?.append(buffer)
                guard let channelData = buffer.floatChannelData?[0] else { return }
                let frameCount = Int(buffer.frameLength)
                guard frameCount > 0 else { return }
                var sum: Float = 0
                for i in 0..<frameCount {
                    let s = channelData[i]
                    sum += s * s
                }
                let rms = sqrt(sum / Float(frameCount))
                let db = max(-60, min(0, 20 * log10(max(rms, 1e-6))))
                let normalized = max(0, min(1, (db + 60) / 60))
                Task { @MainActor [weak self] in
                    guard let self, self.sessionToken == token else { return }
                    self.levelDecibels = db
                    self.levelNormalized = normalized
                }
            }

            bridge.hasInputTap = true
            bridge.audioEngine.prepare()
            try bridge.audioEngine.start()
            isListening = true

            bridge.recognitionTask = recognizer.recognitionTask(with: request) { [weak self] result, error in
                let formatted = result?.bestTranscription.formattedString
                let isFinal = result?.isFinal ?? false
                let errText = error?.localizedDescription
                Task { @MainActor [weak self] in
                    guard let self, self.sessionToken == token else { return }
                    if let formatted, !formatted.isEmpty {
                        self.transcript = formatted
                    }
                    if isFinal || errText != nil {
                        if let errText, self.isListening {
                            self.statusNotice = errText
                        }
                        self.stopListening()
                    }
                }
            }
        } catch {
            statusNotice = error.localizedDescription
            stopListening()
        }
    }

    private func teardownAudioPipeline(deactivateSession: Bool, forceDeactivateSession: Bool = false) {
        if bridge.audioEngine.isRunning {
            bridge.audioEngine.stop()
        }
        if bridge.hasInputTap {
            bridge.audioEngine.inputNode.removeTap(onBus: 0)
            bridge.hasInputTap = false
        }
        bridge.recognitionRequest?.endAudio()
        bridge.recognitionRequest = nil
        bridge.recognitionTask?.cancel()
        bridge.recognitionTask = nil
        isListening = false
        levelNormalized = 0
        levelDecibels = -60
        if deactivateSession && (forceDeactivateSession || !bridge.synthesizer.isSpeaking) && bridge.audioSessionActive {
            bridge.audioSessionActive = false
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        }
    }

    func stopListening() {
        sessionToken = UUID()
        isStarting = false
        teardownAudioPipeline(deactivateSession: true)
    }

    func stopSpeaking() {
        if bridge.synthesizer.isSpeaking {
            bridge.synthesizer.stopSpeaking(at: .immediate)
        }
        if !isListening && !isStarting && bridge.audioSessionActive {
            bridge.audioSessionActive = false
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        }
    }

    func stopAll() {
        sessionToken = UUID()
        isStarting = false
        if bridge.synthesizer.isSpeaking {
            bridge.synthesizer.stopSpeaking(at: .immediate)
        }
        teardownAudioPipeline(deactivateSession: true, forceDeactivateSession: true)
    }

    func speak(_ text: String, rate: Float = AVSpeechUtteranceDefaultSpeechRate) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        if isListening || isStarting { stopListening() }
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .spokenAudio, options: [.defaultToSpeaker])
        if (try? session.setActive(true)) != nil {
            bridge.audioSessionActive = true
        }
        if bridge.synthesizer.isSpeaking {
            bridge.synthesizer.stopSpeaking(at: .immediate)
        }
        let utterance = AVSpeechUtterance(string: trimmed)
        utterance.voice = AVSpeechSynthesisVoice(language: "zh-CN") ?? AVSpeechSynthesisVoice(language: Locale.current.identifier)
        utterance.rate = rate
        utterance.volume = 1.0
        bridge.synthesizer.speak(utterance)
    }
}

@MainActor
struct HearingAidAssistantSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var controller = HearingAidController()
    @State private var captionSize: Double = 36
    @State private var cardText = ""
    @State private var showFullScreenCard = false
    @State private var speechRate: Float = AVSpeechUtteranceDefaultSpeechRate

    private let quickPhrases = [
        "你好，我有听力障碍，请尽量面对我说话。",
        "请讲慢一点，谢谢您。",
        "我正在看手机实时字幕。",
        "请把重点写下来或打字给我看。",
        "我已经明白您的意思了，谢谢！"
    ]

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    liveCaptionBox
                    meterCard
                    faceToFaceCardSection
                    quickBroadcastSection
                }
                .padding()
            }
            .background(Color(.systemGroupedBackground))
            .navigationTitle(AppLanguage.text("无障碍 · 听障助听模式"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) {
                        controller.stopAll()
                        dismiss()
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        controller.toggleListening()
                    } label: {
                        Label(
                            controller.isListening ? AppLanguage.text("停止") : AppLanguage.text("开始聆听"),
                            systemImage: controller.isListening ? "stop.circle.fill" : "mic.circle.fill"
                        )
                        .foregroundStyle(controller.isListening ? .red : AppPalette.accent)
                    }
                }
            }
            .onDisappear {
                if !showFullScreenCard {
                    controller.stopAll()
                }
            }
            .fullScreenCover(isPresented: $showFullScreenCard, onDismiss: {
                controller.stopSpeaking()
            }) {
                FullScreenCommunicationCard(text: cardText) {
                    controller.speak(cardText, rate: speechRate)
                }
            }
        }
    }

    private var liveCaptionBox: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Label(AppLanguage.text("实时语音转超大字幕"), systemImage: "captions.bubble.fill")
                    .font(.headline)
                    .foregroundStyle(.white)
                Spacer()
                if !controller.transcript.isEmpty {
                    Button(AppLanguage.text("清空")) {
                        controller.transcript = ""
                    }
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.yellow)
                }
            }

            ScrollViewReader { proxy in
                ScrollView {
                    Text(
                        controller.transcript.isEmpty
                            ? (controller.isListening ? AppLanguage.text("正在聆听对方说话…") : AppLanguage.text("点击“开始实时字幕”，将环境语音转为超大高对比字幕"))
                            : controller.transcript
                    )
                    .font(.system(size: captionSize, weight: .bold))
                    .foregroundStyle(controller.transcript.isEmpty ? Color.white.opacity(0.65) : Color(red: 1.0, green: 0.92, blue: 0.25))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.vertical, 4)
                    .id("bottom")
                }
                .frame(height: 210)
                .onChange(of: controller.transcript) { _, _ in
                    withAnimation(.easeOut(duration: 0.15)) {
                        proxy.scrollTo("bottom", anchor: .bottom)
                    }
                }
            }

            HStack(spacing: 12) {
                Text(AppLanguage.text("字号 \(Int(captionSize))"))
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.white.opacity(0.8))
                Slider(value: $captionSize, in: 24...56, step: 2)
                    .tint(.yellow)
            }

            Button {
                controller.toggleListening()
            } label: {
                Label(
                    controller.isListening ? AppLanguage.text("停止实时字幕") : AppLanguage.text("开始实时字幕"),
                    systemImage: controller.isListening ? "stop.fill" : "waveform.and.mic"
                )
                .font(.headline)
                .frame(maxWidth: .infinity, minHeight: 48)
            }
            .buttonStyle(.borderedProminent)
            .tint(controller.isListening ? .red : .yellow)
            .foregroundStyle(controller.isListening ? .white : .black)

            if let notice = controller.statusNotice {
                HStack {
                    Text(notice)
                        .font(.footnote)
                        .foregroundStyle(.orange)
                    if controller.permissionDenied {
                        Spacer()
                        Button(AppLanguage.text("去设置")) {
                            if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                        }
                        .font(.footnote.bold())
                        .foregroundStyle(.yellow)
                    }
                }
            }
        }
        .padding(16)
        .background(Color.black, in: RoundedRectangle(cornerRadius: 18))
    }

    private var meterCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Label(AppLanguage.text("环境音量分贝"), systemImage: "speaker.wave.3.fill")
                    .font(.subheadline.weight(.semibold))
                Spacer()
                Text(String(format: "%.0f dB", controller.levelDecibels))
                    .font(.subheadline.monospacedDigit().bold())
                    .foregroundStyle(controller.levelNormalized > 0.75 ? .orange : AppPalette.accent)
            }
            HStack(spacing: 4) {
                ForEach(0..<20, id: \.self) { index in
                    let threshold = Float(index + 1) / 20.0
                    let active = controller.levelNormalized >= threshold
                    RoundedRectangle(cornerRadius: 3)
                        .fill(active ? (index >= 15 ? Color.red : (index >= 10 ? Color.orange : Color.green)) : Color.secondary.opacity(0.2))
                        .frame(height: 18)
                }
            }
        }
        .padding(14)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
    }

    private var faceToFaceCardSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label(AppLanguage.text("面对面全屏大字卡片"), systemImage: "rectangle.and.text.magnifyingglass")
                .font(.headline)
            TextField(AppLanguage.text("输入想给对方看的话…"), text: $cardText, axis: .vertical)
                .lineLimit(2...5)
                .padding(10)
                .background(Color(.tertiarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10))
            HStack(spacing: 10) {
                Button {
                    showFullScreenCard = true
                } label: {
                    Label(AppLanguage.text("全屏大字展示"), systemImage: "arrow.up.left.and.arrow.down.right")
                        .font(.subheadline.weight(.semibold))
                        .frame(maxWidth: .infinity, minHeight: 44)
                }
                .buttonStyle(.borderedProminent)
                .disabled(cardText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                Button {
                    controller.speak(cardText, rate: speechRate)
                } label: {
                    Label(AppLanguage.text("语音播报"), systemImage: "speaker.wave.2.fill")
                        .font(.subheadline.weight(.semibold))
                        .frame(maxWidth: .infinity, minHeight: 44)
                }
                .buttonStyle(.bordered)
                .disabled(cardText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
        .padding(14)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
    }

    private var quickBroadcastSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Label(AppLanguage.text("预设快捷语音播报"), systemImage: "megaphone.fill")
                    .font(.headline)
                Spacer()
                Text(speechRate < 0.45 ? AppLanguage.text("慢速") : AppLanguage.text("正常"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            ForEach(quickPhrases, id: \.self) { phrase in
                Button {
                    cardText = phrase
                    controller.speak(phrase, rate: speechRate)
                } label: {
                    HStack {
                        Text(phrase)
                            .font(.body.weight(.medium))
                            .foregroundStyle(.primary)
                            .multilineTextAlignment(.leading)
                        Spacer()
                        Image(systemName: "play.circle.fill")
                            .font(.title3)
                            .foregroundStyle(AppPalette.accent)
                    }
                    .padding(12)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color(.tertiarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12))
                }
                .buttonStyle(.plain)
            }
        }
        .padding(14)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
    }
}

@MainActor
private struct FullScreenCommunicationCard: View {
    let text: String
    let onSpeak: () -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            VStack(spacing: 24) {
                HStack {
                    Spacer()
                    Button {
                        dismiss()
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .font(.system(size: 32))
                            .foregroundStyle(.white.opacity(0.8))
                    }
                }
                Spacer()
                ScrollView {
                    Text(text)
                        .font(.system(size: 46, weight: .heavy))
                        .foregroundStyle(Color(red: 1.0, green: 0.92, blue: 0.25))
                        .multilineTextAlignment(.center)
                        .frame(maxWidth: .infinity)
                        .padding()
                }
                Spacer()
                HStack(spacing: 14) {
                    Button(action: onSpeak) {
                        Label(AppLanguage.text("朗读给对方听"), systemImage: "speaker.wave.2.fill")
                            .font(.title3.bold())
                            .frame(maxWidth: .infinity, minHeight: 54)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.yellow)
                    .foregroundStyle(.black)

                    Button {
                        dismiss()
                    } label: {
                        Text(AppLanguage.text("返回"))
                            .font(.title3.bold())
                            .frame(minWidth: 90, minHeight: 54)
                    }
                    .buttonStyle(.bordered)
                    .tint(.white)
                }
            }
            .padding(22)
        }
    }
}

// MARK: - Face ID / 系统密码应用锁

@MainActor
@Observable
final class AppLockManager {
    static let shared = AppLockManager()
    private let key = "xiaomei.applock.enabled.v1"

    private(set) var lockEnabled: Bool
    var isUnlocked = true
    var lastError: String?

    private init() {
        let enabled = UserDefaults.standard.bool(forKey: key)
        self.lockEnabled = enabled
        self.isUnlocked = !enabled
    }

    func setEnabled(_ enabled: Bool) {
        lockEnabled = enabled
        UserDefaults.standard.set(enabled, forKey: key)
        if !enabled {
            isUnlocked = true
        }
    }

    func lockIfEnabled() {
        if lockEnabled {
            isUnlocked = false
        }
    }

    func authenticate() async {
        guard lockEnabled else {
            isUnlocked = true
            return
        }
        let ctx = LAContext()
        var err: NSError?
        let reason = AppLanguage.text("验证身份以解锁小而美")
        if ctx.canEvaluatePolicy(.deviceOwnerAuthentication, error: &err) {
            do {
                let ok = try await ctx.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason)
                isUnlocked = ok
                lastError = ok ? nil : AppLanguage.text("验证未通过")
            } catch {
                lastError = error.localizedDescription
            }
        } else {
            isUnlocked = true
        }
    }
}

@MainActor
struct AppLockOverlayView: View {
    @State private var manager = AppLockManager.shared

    var body: some View {
        if manager.lockEnabled && !manager.isUnlocked {
            ZStack {
                Rectangle().fill(.ultraThinMaterial).ignoresSafeArea()
                VStack(spacing: 18) {
                    Image(systemName: "lock.shield.fill")
                        .font(.system(size: 52))
                        .foregroundStyle(AppPalette.accent)
                    Text(AppLanguage.text("小而美已锁定"))
                        .font(.title3.bold())
                    if let err = manager.lastError {
                        Text(err)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                    Button {
                        Task { await manager.authenticate() }
                    } label: {
                        Label(AppLanguage.text("面容 / 密码解锁"), systemImage: "faceid")
                            .frame(minWidth: 180, minHeight: 44)
                    }
                    .buttonStyle(.borderedProminent)
                }
                .padding(28)
            }
            .task { await manager.authenticate() }
        }
    }
}

// MARK: - 聊天背景自定义

enum ChatWallpaperPreset: String, CaseIterable, Identifiable {
    case systemDefault, mint, sky, warmPaper, nightSlate
    var id: String { rawValue }

    var title: String {
        switch self {
        case .systemDefault: return AppLanguage.text("默认")
        case .mint: return AppLanguage.text("青柠浅绿")
        case .sky: return AppLanguage.text("晴空浅蓝")
        case .warmPaper: return AppLanguage.text("暖杏护眼")
        case .nightSlate: return AppLanguage.text("深邃夜幕")
        }
    }

    var colors: [Color] {
        switch self {
        case .systemDefault: return [AppPalette.chatCanvas]
        case .mint: return [Color(red: 0.88, green: 0.96, blue: 0.92), Color(red: 0.80, green: 0.92, blue: 0.87)]
        case .sky: return [Color(red: 0.88, green: 0.94, blue: 0.99), Color(red: 0.80, green: 0.89, blue: 0.98)]
        case .warmPaper: return [Color(red: 0.97, green: 0.94, blue: 0.88), Color(red: 0.94, green: 0.89, blue: 0.80)]
        case .nightSlate: return [Color(red: 0.10, green: 0.13, blue: 0.18), Color(red: 0.06, green: 0.08, blue: 0.12)]
        }
    }
}

@MainActor
@Observable
final class ChatWallpaperStore {
    static let shared = ChatWallpaperStore()

    private let globalPresetKey = "xiaomei.wallpaper.preset.v1"
    private let blurKey = "xiaomei.wallpaper.blur.v1"
    private let dimKey = "xiaomei.wallpaper.dim.v1"
    private var revision = 0

    var globalPreset: ChatWallpaperPreset {
        didSet {
            UserDefaults.standard.set(globalPreset.rawValue, forKey: globalPresetKey)
            revision &+= 1
        }
    }
    var blurRadius: Double {
        didSet { UserDefaults.standard.set(blurRadius, forKey: blurKey) }
    }
    var dimOpacity: Double {
        didSet { UserDefaults.standard.set(dimOpacity, forKey: dimKey) }
    }

    private init() {
        let raw = UserDefaults.standard.string(forKey: globalPresetKey) ?? ""
        self.globalPreset = ChatWallpaperPreset(rawValue: raw) ?? .systemDefault
        self.blurRadius = UserDefaults.standard.double(forKey: blurKey)
        self.dimOpacity = UserDefaults.standard.double(forKey: dimKey)
    }

    private func fileURL(for threadID: String?) -> URL? {
        guard let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first else {
            return nil
        }
        let folder = dir.appendingPathComponent("Wallpapers", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let key = (threadID?.isEmpty == false ? threadID! : "__global__")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: ":", with: "_")
        return folder.appendingPathComponent("\(key).jpg")
    }

    func setCustomImage(_ data: Data, for threadID: String?) {
        guard let ui = UIImage(data: data),
              let jpeg = ui.jpegData(compressionQuality: 0.85),
              let url = fileURL(for: threadID) else { return }
        try? jpeg.write(to: url, options: .atomic)
        revision &+= 1
    }

    func clearCustomImage(for threadID: String?) {
        if let url = fileURL(for: threadID) {
            try? FileManager.default.removeItem(at: url)
        }
        if threadID == nil {
            globalPreset = .systemDefault
        }
        revision &+= 1
    }

    func hasCustomImage(for threadID: String?) -> Bool {
        _ = revision
        guard let url = fileURL(for: threadID) else { return false }
        return FileManager.default.fileExists(atPath: url.path)
    }

    func loadUIImage(for threadID: String?) -> UIImage? {
        _ = revision
        if let threadID, let per = fileURL(for: threadID),
           let data = try? Data(contentsOf: per),
           let img = UIImage(data: data) {
            return img
        }
        if let global = fileURL(for: nil),
           let data = try? Data(contentsOf: global),
           let img = UIImage(data: data) {
            return img
        }
        return nil
    }

    @ViewBuilder
    func wallpaperView(for threadID: String?) -> some View {
        let _ = revision
        ZStack {
            if let img = loadUIImage(for: threadID) {
                GeometryReader { geo in
                    Image(uiImage: img)
                        .resizable()
                        .scaledToFill()
                        .frame(width: geo.size.width, height: geo.size.height)
                        .clipped()
                        .blur(radius: self.blurRadius)
                }
            } else if globalPreset == .systemDefault {
                AppPalette.chatCanvas
            } else {
                LinearGradient(
                    colors: globalPreset.colors,
                    startPoint: .topLeading,
                    endPoint: .bottomTrailing
                )
                .blur(radius: blurRadius * 0.4)
            }
            if dimOpacity > 0.01 {
                Color.black.opacity(dimOpacity)
            }
        }
        .ignoresSafeArea()
    }
}

@MainActor
struct ChatWallpaperPickerView: View {
    let threadID: String?
    @State private var store = ChatWallpaperStore.shared
    @State private var selectedPhoto: PhotosPickerItem?

    var body: some View {
        Form {
            Section(AppLanguage.text("预览")) {
                ZStack {
                    store.wallpaperView(for: threadID)
                    VStack(alignment: .leading, spacing: 8) {
                        Text(AppLanguage.text("今天天气不错"))
                            .font(.subheadline)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 8)
                            .background(AppPalette.incomingBubble, in: RoundedRectangle(cornerRadius: 12))
                            .frame(maxWidth: .infinity, alignment: .leading)
                        Text(AppLanguage.text("背景效果已实时预览"))
                            .font(.subheadline)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 8)
                            .background(AppPalette.outgoingBubble, in: RoundedRectangle(cornerRadius: 12))
                            .frame(maxWidth: .infinity, alignment: .trailing)
                    }
                    .padding()
                }
                .frame(height: 150)
                .clipShape(RoundedRectangle(cornerRadius: 14))
            }

            Section(AppLanguage.text("相册图片")) {
                PhotosPicker(selection: $selectedPhoto, matching: .images) {
                    Label(AppLanguage.text("从相册选择聊天背景"), systemImage: "photo")
                }
                if store.hasCustomImage(for: threadID) {
                    Button(AppLanguage.text("清除自定义背景图"), role: .destructive) {
                        store.clearCustomImage(for: threadID)
                    }
                }
            }

            if threadID == nil {
                Section(AppLanguage.text("内置主题底色")) {
                    Picker(AppLanguage.text("预设配色"), selection: $store.globalPreset) {
                        ForEach(ChatWallpaperPreset.allCases) { preset in
                            Text(preset.title).tag(preset)
                        }
                    }
                }
            }

            Section(AppLanguage.text("调节效果")) {
                VStack(alignment: .leading) {
                    Text("\(AppLanguage.text("模糊度"))：\(Int(store.blurRadius))")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Slider(value: $store.blurRadius, in: 0...20, step: 1)
                }
                VStack(alignment: .leading) {
                    Text("\(AppLanguage.text("暗化压暗"))：\(Int(store.dimOpacity * 100))%")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Slider(value: $store.dimOpacity, in: 0...0.6, step: 0.05)
                }
            }
        }
        .navigationTitle(AppLanguage.text(threadID == nil ? "全局聊天背景" : "当前聊天背景"))
        .navigationBarTitleDisplayMode(.inline)
        .onChange(of: selectedPhoto) { _, item in
            guard let item else { return }
            Task {
                if let data = try? await item.loadTransferable(type: Data.self) {
                    store.setCustomImage(data, for: threadID)
                }
                selectedPhoto = nil
            }
        }
    }
}

// MARK: - 多任务浮窗 (MinimizeTask)

enum FloatingTaskKind: String, Codable, Sendable {
    case webPage, article, note, audio, file, miniProgram
    var icon: String {
        switch self {
        case .webPage: return "safari"
        case .article: return "doc.text"
        case .note: return "note.text"
        case .audio: return "headphones"
        case .file: return "doc.fill"
        case .miniProgram: return "app.dashed"
        }
    }
}

struct FloatingTaskItem: Identifiable, Codable, Equatable, Sendable {
    let id: String
    let kind: FloatingTaskKind
    let title: String
    let subtitle: String
    let urlString: String?
    var noteFavID: Int64? = nil
    var miniProgramAppID: String? = nil
    var miniProgramUsername: String? = nil
    var miniProgramPath: String? = nil
}

@MainActor
@Observable
final class FloatingTaskHub {
    static let shared = FloatingTaskHub()
    private(set) var tasks: [FloatingTaskItem] = []
    var activePresentedTask: FloatingTaskItem?
    var showTaskListSheet = false

    private init() {}

    func minimize(
        kind: FloatingTaskKind,
        title: String,
        subtitle: String = "",
        urlString: String? = nil,
        noteFavID: Int64? = nil,
        miniProgramAppID: String? = nil,
        miniProgramUsername: String? = nil,
        miniProgramPath: String? = nil
    ) {
        let cleanTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let keyPart = noteFavID.map(String.init)
            ?? miniProgramAppID.flatMap({ $0.isEmpty ? nil : $0 })
            ?? miniProgramUsername.flatMap({ $0.isEmpty ? nil : $0 })
            ?? urlString
            ?? cleanTitle
        let id = "\(kind.rawValue)-\(keyPart)"
        let replacedItems = tasks.filter { $0.id == id }
        tasks.removeAll { $0.id == id }
        tasks.insert(
            FloatingTaskItem(
                id: id,
                kind: kind,
                title: cleanTitle.isEmpty ? AppLanguage.text("浮窗内容") : cleanTitle,
                subtitle: subtitle,
                urlString: urlString,
                noteFavID: noteFavID,
                miniProgramAppID: miniProgramAppID,
                miniProgramUsername: miniProgramUsername,
                miniProgramPath: miniProgramPath
            ),
            at: 0
        )
        var evictedItems: [FloatingTaskItem] = []
        if tasks.count > 6 {
            evictedItems = Array(tasks.dropFirst(6))
            tasks = Array(tasks.prefix(6))
        }
        let retainedFilePaths = Set(tasks.compactMap { $0.kind == .file ? $0.urlString : nil })
        for old in replacedItems + evictedItems where old.kind == .file {
            if let oldPath = old.urlString, !retainedFilePaths.contains(oldPath) {
                WeChatFloatingFileStore.removeIfManaged(oldPath)
            }
        }
    }

    func remove(_ item: FloatingTaskItem) {
        tasks.removeAll { $0.id == item.id }
        if item.kind == .file, let path = item.urlString {
            let stillReferenced = tasks.contains { $0.kind == .file && $0.urlString == path }
            if !stillReferenced {
                WeChatFloatingFileStore.removeIfManaged(path)
            }
        }
    }
}

@MainActor
struct FloatingTaskOverlayView: View {
    var workspace: NativeWorkspace? = nil
    @State private var hub = FloatingTaskHub.shared
    @State private var offset = CGSize(width: -14, height: -110)
    @State private var dragDelta = CGSize.zero

    var body: some View {
        if !hub.tasks.isEmpty {
            VStack {
                Spacer()
                HStack {
                    Spacer()
                    Button {
                        if hub.tasks.count == 1, let first = hub.tasks.first {
                            hub.activePresentedTask = first
                        } else {
                            hub.showTaskListSheet = true
                        }
                    } label: {
                        HStack(spacing: 8) {
                            Image(systemName: hub.tasks.first?.kind.icon ?? "rectangle.stack")
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(.teal)
                            Text(hub.tasks.count == 1 ? (hub.tasks.first?.title ?? "") : "\(hub.tasks.count)\(AppLanguage.text("个浮窗"))")
                                .font(.caption.weight(.medium))
                                .lineLimit(1)
                                .frame(maxWidth: 110, alignment: .leading)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 9)
                        .background(.ultraThickMaterial, in: Capsule())
                        .shadow(color: .black.opacity(0.18), radius: 8, y: 4)
                    }
                    .buttonStyle(.plain)
                    .offset(x: offset.width + dragDelta.width, y: offset.height + dragDelta.height)
                    .gesture(
                        DragGesture()
                            .onChanged { val in dragDelta = val.translation }
                            .onEnded { val in
                                offset.width += val.translation.width
                                offset.height += val.translation.height
                                dragDelta = .zero
                            }
                    )
                }
            }
            .sheet(isPresented: $hub.showTaskListSheet) {
                NavigationStack {
                    List {
                        ForEach(hub.tasks) { item in
                            HStack {
                                Button {
                                    hub.showTaskListSheet = false
                                    hub.activePresentedTask = item
                                } label: {
                                    Label {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(item.title).lineLimit(1)
                                            if !item.subtitle.isEmpty {
                                                Text(item.subtitle).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                                            }
                                        }
                                    } icon: {
                                        Image(systemName: item.kind.icon).foregroundStyle(.teal)
                                    }
                                }
                                Spacer()
                                Button(role: .destructive) {
                                    hub.remove(item)
                                } label: {
                                    Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
                                }
                                .buttonStyle(.borderless)
                            }
                        }
                    }
                    .navigationTitle(AppLanguage.text("多任务浮窗"))
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button(AppLanguage.text("关闭")) { hub.showTaskListSheet = false }
                        }
                    }
                }
            }
            .sheet(item: $hub.activePresentedTask) { item in
                if (item.kind == .webPage || item.kind == .article),
                   let urlStr = item.urlString,
                   let url = URL(string: urlStr),
                   let scheme = url.scheme?.lowercased(),
                   scheme == "http" || scheme == "https" {
                    WeChatWebViewerSheet(initialURL: url, workspace: workspace)
                } else if item.kind == .file,
                          let path = item.urlString,
                          FileManager.default.fileExists(atPath: path) {
                    WeChatStandaloneFileViewerSheet(
                        fileURL: URL(fileURLWithPath: path),
                        displayName: item.title,
                        sizeLabel: item.subtitle.isEmpty ? nil : item.subtitle,
                        allowMinimize: false
                    )
                } else if item.kind == .note,
                          let ws = workspace,
                          let inbox = ws.inbox {
                    let favID = item.noteFavID ?? item.urlString.flatMap(Int64.init)
                    NavigationStack {
                        CloudFavoritesPanel(workspace: ws, inbox: inbox, initialFavoriteID: favID)
                            .toolbar {
                                ToolbarItem(placement: .cancellationAction) {
                                    Button(AppLanguage.text("关闭")) { hub.activePresentedTask = nil }
                                }
                            }
                    }
                } else if item.kind == .miniProgram {
                    let launch = MiniProgramLaunchInfo(
                        appId: item.miniProgramAppID ?? "",
                        username: item.miniProgramUsername,
                        pagePath: item.miniProgramPath,
                        scene: MiniProgramScene.discoveryRecent.rawValue,
                        title: item.title,
                        webUrl: item.urlString,
                        accountUsername: workspace?.account,
                        accountDisplayName: workspace?.accountDisplayName,
                        shortLink: (item.urlString?.hasPrefix("#小程序://") == true) ? item.urlString : nil
                    )
                    MiniProgramLaunchSheet(launch: launch, workspace: workspace)
                } else {
                    NavigationStack {
                        VStack(spacing: 16) {
                            Image(systemName: item.kind.icon)
                                .font(.system(size: 44))
                                .foregroundStyle(.teal)
                            Text(item.title).font(.headline).multilineTextAlignment(.center)
                            if !item.subtitle.isEmpty {
                                Text(item.subtitle).font(.subheadline).foregroundStyle(.secondary)
                            }
                            if let urlStr = item.urlString, let url = URL(string: urlStr) {
                                Link(AppLanguage.text("在浏览器打开原链接"), destination: url)
                                    .buttonStyle(.borderedProminent)
                            }
                            Button(AppLanguage.text("移除此浮窗"), role: .destructive) {
                                hub.remove(item)
                                hub.activePresentedTask = nil
                            }
                            .buttonStyle(.bordered)
                        }
                        .padding()
                        .navigationTitle(AppLanguage.text("浮窗详情"))
                        .navigationBarTitleDisplayMode(.inline)
                        .toolbar {
                            ToolbarItem(placement: .cancellationAction) {
                                Button(AppLanguage.text("收起")) { hub.activePresentedTask = nil }
                            }
                        }
                    }
                }
            }
        }
    }
}
#endif
