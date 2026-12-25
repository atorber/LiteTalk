import Speech
import SwiftUI
import UIKit
import Vision

@MainActor
@Observable
final class TranslateLanguagePreferences {
    static let shared = TranslateLanguagePreferences()

    private enum Keys {
        static let followSystem = "xm.translate.followSystem"
        static let targetLang = "xm.translate.targetLang"
    }

    static let supportedLanguages: [(code: String, label: String)] = [
        ("zh_CN", "简体中文"),
        ("zh_TW", "繁體中文（臺灣）"),
        ("zh_HK", "繁體中文（香港）"),
        ("en", "English"),
        ("id", "Bahasa Indonesia"),
        ("ms", "Bahasa Melayu"),
        ("es", "Español"),
        ("ko", "한국어"),
        ("it", "Italiano"),
        ("ja", "日本語"),
        ("pt", "Português"),
        ("ru", "Pусский"),
        ("th", "ภาษาไทย"),
        ("vi", "Tiếng Việt"),
        ("ar", "العربية"),
        ("tr", "Türkçe"),
        ("de", "Deutsch"),
        ("fr", "Français"),
    ]

    var followSystemLanguage: Bool {
        didSet {
            UserDefaults.standard.set(followSystemLanguage, forKey: Keys.followSystem)
            languageChangeRevision += 1
        }
    }

    var selectedLanguageCode: String {
        didSet {
            UserDefaults.standard.set(selectedLanguageCode, forKey: Keys.targetLang)
            languageChangeRevision += 1
        }
    }

    var languageChangeRevision = 0

    private init() {
        if UserDefaults.standard.object(forKey: Keys.followSystem) == nil {
            self.followSystemLanguage = true
        } else {
            self.followSystemLanguage = UserDefaults.standard.bool(forKey: Keys.followSystem)
        }
        let saved = UserDefaults.standard.string(forKey: Keys.targetLang) ?? "zh_CN"
        self.selectedLanguageCode = Self.supportedLanguages.contains(where: { $0.code == saved }) ? saved : "zh_CN"
    }

    var effectiveLanguageCode: String {
        if !followSystemLanguage {
            return selectedLanguageCode
        }
        let preferred = Locale.preferredLanguages.first?.lowercased() ?? "zh-hans"
        if preferred.hasPrefix("zh-hant-hk") || preferred.hasPrefix("zh-hk") { return "zh_HK" }
        if preferred.hasPrefix("zh-hant") || preferred.hasPrefix("zh-tw") { return "zh_TW" }
        if preferred.hasPrefix("zh") { return "zh_CN" }
        for opt in Self.supportedLanguages where preferred.hasPrefix(opt.code.lowercased()) {
            return opt.code
        }
        return "zh_CN"
    }

    var currentSummaryLabel: String {
        if followSystemLanguage {
            return AppLanguage.text("跟随系统语言")
        }
        return Self.displayName(for: selectedLanguageCode)
    }

    static func displayName(for code: String) -> String {
        supportedLanguages.first(where: { $0.code == code })?.label ?? code
    }
}

@MainActor
struct SettingTranslateLanguageView: View {
    var onChanged: (() -> Void)? = nil
    @Environment(\.dismiss) private var dismiss
    @State private var prefs = TranslateLanguagePreferences.shared

    var body: some View {
        List {
            Section {
                Button {
                    prefs.followSystemLanguage = true
                    onChanged?()
                    if onChanged != nil { dismiss() }
                } label: {
                    HStack {
                        Text(AppLanguage.text("跟随系统语言"))
                            .foregroundStyle(.primary)
                        Spacer()
                        if prefs.followSystemLanguage {
                            Image(systemName: "checkmark")
                                .foregroundStyle(.green)
                        }
                    }
                }
            }

            Section {
                ForEach(TranslateLanguagePreferences.supportedLanguages, id: \.code) { item in
                    Button {
                        prefs.followSystemLanguage = false
                        prefs.selectedLanguageCode = item.code
                        onChanged?()
                        if onChanged != nil { dismiss() }
                    } label: {
                        HStack {
                            Text(item.label)
                                .foregroundStyle(.primary)
                            Spacer()
                            if !prefs.followSystemLanguage && prefs.selectedLanguageCode == item.code {
                                Image(systemName: "checkmark")
                                    .foregroundStyle(.green)
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle(AppLanguage.text("翻译语言"))
        .navigationBarTitleDisplayMode(.inline)
    }
}

@MainActor
@Observable
final class MessageTranslationStore {
    enum EntryState: Equatable {
        case loading
        case ready(String, note: String?)
        case failed(String)
    }

    var voiceTranscripts: [MessageKey: EntryState] = [:]
    var textTranslations: [MessageKey: EntryState] = [:]
    private var voiceCache: [MessageKey: (text: String, note: String?)] = [:]
    private var translationCache: [String: (text: String, note: String?)] = [:]

    static var languageOptions: [(code: String, label: String)] {
        TranslateLanguagePreferences.supportedLanguages
    }

    private func loadVoiceWavData(
        for message: ChatMessage,
        store: DemoStore?,
        workspace: NativeWorkspace?,
        localWavURL: URL?
    ) async -> Data? {
        if let localWavURL, let data = try? Data(contentsOf: localWavURL), !data.isEmpty {
            return data
        }
        if let store, let ref = store.sentMediaReference(for: message), ref.kind == .voice,
           let cached = await AccountMediaCache.shared.load(
               ref.slot(),
               format: ref.kind.rawValue,
               maximum: 16 * 1024 * 1024
           ),
           !cached.isEmpty {
            return cached
        }
        if let workspace, workspace.phase == .connected,
           let wavData = try? await workspace.downloadVoice(message.key, encoded: false),
           !wavData.isEmpty {
            return wavData
        }
        return nil
    }

    func transcribeVoice(
        message: ChatMessage,
        store: DemoStore? = nil,
        workspace: NativeWorkspace?,
        localWavURL: URL? = nil,
        forceRefresh: Bool = false
    ) async {
        if !forceRefresh, let cached = voiceCache[message.key] {
            voiceTranscripts[message.key] = .ready(cached.text, note: cached.note)
            return
        }
        voiceTranscripts[message.key] = .loading

        let hasProtectedPacket = store?.voice(for: message.key)?.protectedPacket != nil
        if message.outgoing && !hasProtectedPacket {
            if let wavData = await loadVoiceWavData(for: message, store: store, workspace: workspace, localWavURL: localWavURL),
               let localText = await recognizeLocalWavData(wavData),
               !localText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                let note = AppLanguage.text("本机语音识别")
                voiceCache[message.key] = (localText, note)
                voiceTranscripts[message.key] = .ready(localText, note: note)
                return
            }
            voiceTranscripts[message.key] = .failed(AppLanguage.text("本地暂无该语音缓存，无法转文字。"))
            return
        }

        var serverErrorMessage: String?
        if let workspace, workspace.phase == .connected {
            let own = workspace.account
            let isGroup = message.threadID.hasSuffix("@chatroom")
            let isBrand = message.threadID.hasPrefix("gh_")
            let scene: Int = isGroup ? 2 : (isBrand ? 3 : 1)
            let fromUser = message.outgoing ? own : message.threadID
            let toUser = message.outgoing ? message.threadID : own
            let newMsgId = UInt64(message.overwriteNewMsgId ?? message.id) ?? 0
            let createTime = UInt32(max(0, message.timestamp))
            let localTag = UInt32(truncatingIfNeeded: abs(message.key.serverOrLocalID.hashValue))
            let voiceId = "\(localTag)_\(newMsgId)_\(createTime)"

            let silkData = try? await workspace.downloadVoice(message.key, encoded: true)
            if (silkData?.isEmpty == false) || newMsgId > 0 {
                var params: [String: Any] = [
                    "voice_id": voiceId,
                    "new_msg_id": newMsgId,
                    "from_user": fromUser,
                    "to_user": toUser,
                    "scene": scene,
                    "sample_rate": 16000,
                ]
                if let silkData, !silkData.isEmpty {
                    params["encoded_base64"] = silkData.base64EncodedString()
                }

                let res = await workspace.callMobileFeature("voice_transcribe", params: params)
                switch res {
                case .success(let reply):
                    if let text = reply.voiceTranscript?.text,
                       !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        let note = reply.voiceTranscript?.completed == true
                            ? AppLanguage.text("由微信提供转文字支持")
                            : AppLanguage.text("部分识别结果")
                        voiceCache[message.key] = (text, note)
                        voiceTranscripts[message.key] = .ready(text, note: note)
                        return
                    }
                case .failure(let err):
                    serverErrorMessage = err.message
                }
            }
        }

        if let wavData = await loadVoiceWavData(for: message, store: store, workspace: workspace, localWavURL: localWavURL),
           let localText = await recognizeLocalWavData(wavData),
           !localText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            let note = AppLanguage.text("本机语音识别")
            voiceCache[message.key] = (localText, note)
            voiceTranscripts[message.key] = .ready(localText, note: note)
            return
        }
        voiceTranscripts[message.key] = .failed(
            serverErrorMessage ?? AppLanguage.text("暂无可用转文字结果，请先下载语音或检查连接。")
        )
    }

    private func recognizeLocalWavData(_ wavData: Data) async -> String? {
        guard !wavData.isEmpty else { return nil }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("xm-voice-\(UUID().uuidString).wav")
        defer { try? FileManager.default.removeItem(at: tmp) }
        guard (try? wavData.write(to: tmp)) != nil else { return nil }
        return await recognizeLocalSpeech(fileURL: tmp)
    }

    func translateText(
        message: ChatMessage,
        workspace: NativeWorkspace?,
        targetLang: String? = nil,
        forceRefresh: Bool = false
    ) async {
        let lang = targetLang ?? TranslateLanguagePreferences.shared.effectiveLanguageCode
        let cacheKey = "\(message.key.threadID)|\(message.key.serverOrLocalID)|\(lang)"
        if !forceRefresh, let cached = translationCache[cacheKey] {
            textTranslations[message.key] = .ready(cached.text, note: cached.note)
            return
        }
        textTranslations[message.key] = .loading
        guard let workspace, workspace.phase == .connected else {
            textTranslations[message.key] = .ready(message.body, note: AppLanguage.text("离线演示：连接微信后将调用云端翻译"))
            return
        }
        let isGroup = message.threadID.hasSuffix("@chatroom")
        let cid = UInt32(truncatingIfNeeded: UInt64(message.id) ?? 0)
        let res = await workspace.callMobileFeature("translate_text", params: [
            "text": message.body,
            "chat_room_id": isGroup ? message.threadID : "",
            "target_lang": lang,
            "scene": isGroup ? 1 : 0,
            "client_msg_id": cid,
        ])
        switch res {
        case .success(let reply):
            if let item = reply.translatedText, !item.translatedText.isEmpty {
                let langLabel = TranslateLanguagePreferences.displayName(for: item.targetLang.isEmpty ? lang : item.targetLang)
                let brand = item.brandWording?.isEmpty == false ? item.brandWording! : AppLanguage.text("微信翻译")
                let note = "\(brand) · \(langLabel)"
                translationCache[cacheKey] = (item.translatedText, note)
                textTranslations[message.key] = .ready(item.translatedText, note: note)
            } else {
                textTranslations[message.key] = .failed(AppLanguage.text("未返回译文"))
            }
        case .failure(let err):
            textTranslations[message.key] = .failed(err.message)
        }
    }

    func clearVoice(_ key: MessageKey) {
        voiceTranscripts.removeValue(forKey: key)
    }

    func clearTranslation(_ key: MessageKey) {
        textTranslations.removeValue(forKey: key)
    }

    private func recognizeLocalSpeech(fileURL: URL) async -> String? {
        let auth = await withCheckedContinuation { cont in
            SFSpeechRecognizer.requestAuthorization { status in
                cont.resume(returning: status)
            }
        }
        guard auth == .authorized,
              let recognizer = SFSpeechRecognizer(locale: Locale(identifier: "zh-CN")) ?? SFSpeechRecognizer(locale: Locale.current),
              recognizer.isAvailable else {
            return nil
        }
        if recognizer.supportsOnDeviceRecognition,
           let text = await runRecognition(recognizer: recognizer, url: fileURL, onDevice: true),
           !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return text
        }
        return await runRecognition(recognizer: recognizer, url: fileURL, onDevice: false)
    }

    private final class RecognitionGate: @unchecked Sendable {
        private let lock = NSLock()
        private var resumed = false
        private var continuation: CheckedContinuation<String?, Never>?
        private var task: SFSpeechRecognitionTask?
        private var timeout: Task<Void, Never>?

        func bind(
            continuation: CheckedContinuation<String?, Never>,
            task: SFSpeechRecognitionTask?,
            timeout: Task<Void, Never>?
        ) {
            var shouldCancelImmediately = false
            lock.lock()
            if resumed {
                shouldCancelImmediately = true
            } else {
                self.continuation = continuation
                self.task = task
                self.timeout = timeout
            }
            lock.unlock()
            if shouldCancelImmediately {
                timeout?.cancel()
                task?.cancel()
                continuation.resume(returning: nil)
            }
        }

        func finish(_ value: String?, cancelRecognition: Bool = false) {
            lock.lock()
            guard !resumed else {
                lock.unlock()
                return
            }
            resumed = true
            let cont = continuation
            let activeTask = task
            let activeTimeout = timeout
            continuation = nil
            task = nil
            timeout = nil
            lock.unlock()

            activeTimeout?.cancel()
            if cancelRecognition {
                activeTask?.cancel()
            }
            cont?.resume(returning: value)
        }
    }

    private func runRecognition(recognizer: SFSpeechRecognizer, url: URL, onDevice: Bool) async -> String? {
        guard !Task.isCancelled else { return nil }
        let gate = RecognitionGate()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { cont in
                if Task.isCancelled {
                    cont.resume(returning: nil)
                    return
                }
                let req = SFSpeechURLRecognitionRequest(url: url)
                req.shouldReportPartialResults = false
                req.requiresOnDeviceRecognition = onDevice
                let timeout = Task {
                    try? await Task.sleep(for: .seconds(12))
                    guard !Task.isCancelled else { return }
                    gate.finish(nil, cancelRecognition: true)
                }
                let recognitionTask = recognizer.recognitionTask(with: req) { result, error in
                    if let result, result.isFinal {
                        gate.finish(result.bestTranscription.formattedString)
                    } else if error != nil {
                        gate.finish(nil)
                    }
                }
                gate.bind(continuation: cont, task: recognitionTask, timeout: timeout)
            }
        } onCancel: {
            gate.finish(nil, cancelRecognition: true)
        }
    }
}

@MainActor
struct ImageOCRTranslateSheet: View {
    let image: UIImage
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    @State private var recognizedText = ""
    @State private var translatedText = ""
    @State private var targetLang = TranslateLanguagePreferences.shared.effectiveLanguageCode
    @State private var recognizing = true
    @State private var translating = false
    @State private var errorMessage: String?

    var body: some View {
        NavigationStack {
            Form {
                Section(AppLanguage.text("识别原文")) {
                    if recognizing {
                        ProgressView(AppLanguage.text("正在识别图片文字…"))
                    } else if recognizedText.isEmpty {
                        Text(AppLanguage.text("未在图片中识别到文字")).foregroundStyle(.secondary)
                    } else {
                        Text(recognizedText).textSelection(.enabled)
                        Button(AppLanguage.text("复制原文")) {
                            UIPasteboard.general.string = recognizedText
                        }
                    }
                }

                if !recognizedText.isEmpty {
                    Section(AppLanguage.text("翻译")) {
                        Picker(AppLanguage.text("目标语言"), selection: $targetLang) {
                            ForEach(MessageTranslationStore.languageOptions, id: \.code) { opt in
                                Text(opt.label).tag(opt.code)
                            }
                        }
                        Button {
                            Task { await translateRecognized() }
                        } label: {
                            if translating {
                                ProgressView()
                            } else {
                                Label(AppLanguage.text("翻译识别文本"), systemImage: "character.bubble")
                            }
                        }
                        .disabled(translating)

                        if !translatedText.isEmpty {
                            Text(translatedText).textSelection(.enabled)
                            Button(AppLanguage.text("复制译文")) {
                                UIPasteboard.general.string = translatedText
                            }
                        }
                    }
                }

                if let errorMessage {
                    Section {
                        Text(errorMessage).font(.footnote).foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle(AppLanguage.text("图片文字识别与翻译"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .task { await runOCR() }
        }
    }

    private func runOCR() async {
        recognizing = true
        let cgImage = image.cgImage
        let text = await Task.detached(priority: .userInitiated) { () -> String in
            guard let cgImage else { return "" }
            let request = VNRecognizeTextRequest()
            request.recognitionLevel = .accurate
            request.recognitionLanguages = ["zh-Hans", "zh-Hant", "en-US"]
            request.usesLanguageCorrection = true
            let handler = VNImageRequestHandler(cgImage: cgImage, options: [:])
            try? handler.perform([request])
            let lines = (request.results ?? []).compactMap { $0.topCandidates(1).first?.string }
            return lines.joined(separator: "\n")
        }.value
        recognizedText = text
        recognizing = false
    }

    private func translateRecognized() async {
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可使用云端翻译")
            return
        }
        translating = true
        errorMessage = nil
        let res = await workspace.callMobileFeature("translate_text", params: [
            "text": recognizedText,
            "target_lang": targetLang,
            "scene": 2,
        ])
        translating = false
        switch res {
        case .success(let reply):
            translatedText = reply.translatedText?.translatedText ?? ""
        case .failure(let err):
            errorMessage = err.message
        }
    }
}

@MainActor
struct InlineTranslationBanner: View {
    let state: MessageTranslationStore.EntryState
    let isVoice: Bool
    var onRetranslate: (() -> Void)? = nil
    let onDismiss: () -> Void
    @State private var showLanguagePicker = false

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            switch state {
            case .loading:
                HStack(spacing: 6) {
                    ProgressView().scaleEffect(0.75)
                    Text(isVoice ? AppLanguage.text("正在转文字…") : AppLanguage.text("正在翻译…"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            case .ready(let text, let note):
                Text(text)
                    .font(.subheadline)
                    .textSelection(.enabled)
                HStack(spacing: 10) {
                    if let note, !note.isEmpty {
                        Label(note, systemImage: "checkmark.circle.fill")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    if !isVoice {
                        Button(AppLanguage.text("切换语言")) {
                            showLanguagePicker = true
                        }
                        .font(.caption2)
                        .buttonStyle(.borderless)
                        .padding(.horizontal, 4)
                        .padding(.vertical, 4)
                        .contentShape(Rectangle())
                        if let onRetranslate {
                            Button(AppLanguage.text("重译"), action: onRetranslate)
                                .font(.caption2)
                                .buttonStyle(.borderless)
                                .padding(.horizontal, 4)
                                .padding(.vertical, 4)
                                .contentShape(Rectangle())
                        }
                    }
                    Button(AppLanguage.text("复制")) {
                        UIPasteboard.general.string = text
                    }
                    .font(.caption2)
                    .buttonStyle(.borderless)
                    .padding(.horizontal, 4)
                    .padding(.vertical, 4)
                    .contentShape(Rectangle())
                    Button(AppLanguage.text("收起"), action: onDismiss)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .buttonStyle(.borderless)
                        .padding(.horizontal, 4)
                        .padding(.vertical, 4)
                        .contentShape(Rectangle())
                }
            case .failed(let msg):
                HStack(spacing: 6) {
                    Text(msg).font(.caption).foregroundStyle(.red)
                    Spacer()
                    if !isVoice {
                        Button(AppLanguage.text("切换语言")) {
                            showLanguagePicker = true
                        }
                        .font(.caption2)
                        .buttonStyle(.borderless)
                        .padding(.horizontal, 4)
                        .padding(.vertical, 4)
                        .contentShape(Rectangle())
                    }
                    if let onRetranslate {
                        Button(AppLanguage.text("重试"), action: onRetranslate)
                            .font(.caption2)
                            .buttonStyle(.borderless)
                            .padding(.horizontal, 4)
                            .padding(.vertical, 4)
                            .contentShape(Rectangle())
                    }
                    Button(AppLanguage.text("关闭"), action: onDismiss)
                        .font(.caption2)
                        .buttonStyle(.borderless)
                        .padding(.horizontal, 4)
                        .padding(.vertical, 4)
                        .contentShape(Rectangle())
                }
            }
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        .sheet(isPresented: $showLanguagePicker) {
            NavigationStack {
                SettingTranslateLanguageView {
                    onRetranslate?()
                }
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(AppLanguage.text("取消")) { showLanguagePicker = false }
                    }
                }
            }
        }
    }
}
