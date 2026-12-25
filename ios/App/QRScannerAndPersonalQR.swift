import AVFoundation
import ChatCore
import CoreImage
import Photos
import PhotosUI
import SwiftUI
import UIKit
import Vision

@MainActor
struct UniversalQRScannerSheet: View {
    let workspace: NativeWorkspace?
    let store: DemoStore?
    var onRawScan: ((String) -> Void)? = nil
    @Environment(\.dismiss) private var dismiss

    private enum ScanMode: String, CaseIterable, Identifiable {
        case qr
        case translate
        var id: Self { self }
        var title: String {
            switch self {
            case .qr: AppLanguage.text("扫码")
            case .translate: AppLanguage.text("扫一扫翻译")
            }
        }
    }

    @State private var scanMode: ScanMode = .qr
    @State private var torchOn = false
    @State private var selectedPhoto: PhotosPickerItem?
    @State private var scannedCode: String?
    @State private var webTargetURL: URL?
    @State private var scanError: String?
    @State private var manualInput = ""
    @State private var showManualEntry = false
    @State private var migrationQRToOpen: String?
    @State private var miniProgramToOpen: MiniProgramLaunchInfo?
    @State private var officialAccountToOpen: (username: String, title: String)?
    @State private var friendProfileToOpen: FriendDiscovery?
    @State private var captureTranslateTrigger = 0
    @State private var translatingImage = false
    @State private var translateResult: QRTranslateResult?
    @State private var showManualTranslate = false
    @State private var manualTranslateText = ""

    private struct QRTranslateResult: Identifiable {
        let id = UUID()
        let sourceText: String
        var translatedText: String
        var targetLang: String
        var brandNote: String?
    }

    private enum QRKind {
        case payment(String)
        case desktopLogin(URL)
        case miniProgram(String)
        case personalContact(URL)
        case groupOrBiz(URL)
        case wechatLink(URL)
        case webURL(URL)
        case migration(String)
        case plainText(String)

        static func classify(_ raw: String) -> QRKind {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            let lower = trimmed.lowercased()
            if lower.hasPrefix("wxp://") || lower.hasPrefix("weixin://wxpay/") || lower.hasPrefix("https://payapp.weixin.qq.com/qr/") || lower.hasPrefix("https://wx.tenpay.com/f2f") {
                return .payment(trimmed)
            }
            if lower.hasPrefix("weixin://dl/chatmigrate") || lower.hasPrefix("wxchatmigrate://") {
                return .migration(trimmed)
            }
            if trimmed.hasPrefix("#小程序://") {
                return .miniProgram(trimmed)
            }
            if let url = URL(string: trimmed), let scheme = url.scheme?.lowercased(), ["http", "https"].contains(scheme) {
                let host = (url.host ?? "").lowercased()
                let path = url.path.lowercased()
                if (host == "login.weixin.qq.com" || host == "login.wechat.com") && path.hasPrefix("/l/") {
                    return .desktopLogin(url)
                }
                if host == "u.wechat.com" || host.hasSuffix(".u.wechat.com") {
                    return .personalContact(url)
                }
                if (host == "weixin.qq.com" || host.hasSuffix(".weixin.qq.com")) && (path.hasPrefix("/g/") || path.hasPrefix("/r/")) {
                    return .groupOrBiz(url)
                }
                if host.contains("wechat.com") || host.contains("weixin.qq.com") {
                    return .wechatLink(url)
                }
                return .webURL(url)
            }
            return .plainText(trimmed)
        }
    }

    var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()
                #if targetEnvironment(simulator)
                VStack(spacing: 14) {
                    Image(systemName: scanMode == .translate ? "text.viewfinder" : "qrcode.viewfinder")
                        .font(.system(size: 64))
                        .foregroundStyle(.white.opacity(0.85))
                    Text(AppLanguage.text(
                        scanMode == .translate
                        ? "模拟器不支持实时相机取景，可从相册选图识别翻译或手动输入文字。"
                        : "模拟器不支持实时相机取景，可从相册选图或手动输入二维码内容。"
                    ))
                    .font(.subheadline)
                    .foregroundStyle(.white.opacity(0.8))
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 28)
                }
                #else
                QRScannerCameraPreview(
                    torchOn: $torchOn,
                    captureFrameTrigger: captureTranslateTrigger,
                    onDetect: { code in
                        if scanMode == .qr, scannedCode == nil {
                            scannedCode = code
                        }
                    },
                    onCaptureFrame: { image in
                        Task { await recognizeAndTranslate(image: image) }
                    }
                )
                .ignoresSafeArea()
                #endif

                VStack {
                    if onRawScan == nil {
                        Picker(AppLanguage.text("模式"), selection: $scanMode) {
                            ForEach(ScanMode.allCases) { mode in
                                Text(mode.title).tag(mode)
                            }
                        }
                        .pickerStyle(.segmented)
                        .padding(.horizontal, 48)
                        .padding(.top, 12)
                    }
                    Spacer()
                    RoundedRectangle(cornerRadius: 18, style: .continuous)
                        .strokeBorder(scanMode == .translate ? Color.green.opacity(0.9) : .white.opacity(0.85), lineWidth: 2)
                        .frame(width: scanMode == .translate ? 280 : 240, height: scanMode == .translate ? 200 : 240)
                        .overlay(alignment: .bottom) {
                            if scanMode == .translate {
                                Text(AppLanguage.text("对准要翻译的文字"))
                                    .font(.caption)
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 4)
                                    .background(.black.opacity(0.55), in: Capsule())
                                    .padding(.bottom, 10)
                            }
                        }
                    if translatingImage {
                        HStack(spacing: 8) {
                            ProgressView().tint(.white)
                            Text(AppLanguage.text("正在识别并翻译…"))
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.white)
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(.black.opacity(0.7), in: Capsule())
                        .padding(.top, 12)
                    }
                    Spacer()
                    HStack(spacing: 24) {
                        Button {
                            torchOn.toggle()
                        } label: {
                            VStack(spacing: 6) {
                                Image(systemName: torchOn ? "flashlight.on.fill" : "flashlight.off.fill")
                                    .font(.title2)
                                Text(AppLanguage.text("手电筒")).font(.caption)
                            }
                            .foregroundStyle(.white)
                            .padding(12)
                            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                        }

                        if scanMode == .translate {
                            Button {
                                #if targetEnvironment(simulator)
                                showManualTranslate = true
                                #else
                                captureTranslateTrigger &+= 1
                                #endif
                            } label: {
                                VStack(spacing: 6) {
                                    Image(systemName: "camera.circle.fill")
                                        .font(.title2)
                                    Text(AppLanguage.text("拍照翻译")).font(.caption)
                                }
                                .foregroundStyle(.white)
                                .padding(12)
                                .background(Color.green.opacity(0.75), in: RoundedRectangle(cornerRadius: 14))
                            }
                            .disabled(translatingImage)
                        }

                        PhotosPicker(selection: $selectedPhoto, matching: .images) {
                            VStack(spacing: 6) {
                                Image(systemName: "photo.on.rectangle")
                                    .font(.title2)
                                Text(AppLanguage.text("相册")).font(.caption)
                            }
                            .foregroundStyle(.white)
                            .padding(12)
                            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                        }

                        Button {
                            if scanMode == .translate {
                                showManualTranslate = true
                            } else {
                                showManualEntry = true
                            }
                        } label: {
                            VStack(spacing: 6) {
                                Image(systemName: "keyboard")
                                    .font(.title2)
                                Text(AppLanguage.text(scanMode == .translate ? "输入文字" : "手动输入")).font(.caption)
                            }
                            .foregroundStyle(.white)
                            .padding(12)
                            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                        }
                    }
                    .padding(.bottom, 28)
                }
            }
            .navigationTitle(scanMode == .translate ? AppLanguage.text("扫一扫翻译") : AppLanguage.text("扫一扫"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(.visible, for: .navigationBar)
            .toolbarColorScheme(.dark, for: .navigationBar)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .onChange(of: selectedPhoto) { _, item in
                guard let item else { return }
                selectedPhoto = nil
                if scanMode == .translate {
                    Task { await translatePickedPhoto(item) }
                } else {
                    Task { await decodePhotoQR(item) }
                }
            }
            .onChange(of: scannedCode) { _, code in
                guard let code, !code.isEmpty, let onRawScan else { return }
                scannedCode = nil
                onRawScan(code)
                dismiss()
            }
            .alert(AppLanguage.text("输入二维码内容"), isPresented: $showManualEntry) {
                TextField("https://... / #小程序://... / wxp://...", text: $manualInput)
                Button(AppLanguage.text("识别")) {
                    let trimmed = manualInput.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !trimmed.isEmpty { scannedCode = trimmed }
                }
                Button(AppLanguage.text("取消"), role: .cancel) {}
            }
            .alert(AppLanguage.text("输入要翻译的文本"), isPresented: $showManualTranslate) {
                TextField(AppLanguage.text("输入待翻译内容"), text: $manualTranslateText)
                Button(AppLanguage.text("翻译")) {
                    let trimmed = manualTranslateText.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !trimmed.isEmpty {
                        Task { await translateRecognizedText(trimmed) }
                    }
                }
                Button(AppLanguage.text("取消"), role: .cancel) {}
            }
            .alert(AppLanguage.text("扫码提示"), isPresented: Binding(get: { scanError != nil }, set: { if !$0 { scanError = nil } })) {
                Button(AppLanguage.text("好"), role: .cancel) { scanError = nil }
            } message: {
                Text(scanError ?? "")
            }
            .sheet(isPresented: Binding(get: { scannedCode != nil }, set: { if !$0 { scannedCode = nil } })) {
                if let code = scannedCode {
                    scannedResultSheet(code)
                }
            }
            .sheet(item: $translateResult) { res in
                NavigationStack {
                    List {
                        Section(AppLanguage.text("识别原文")) {
                            Text(res.sourceText)
                                .textSelection(.enabled)
                            Button {
                                UIPasteboard.general.string = res.sourceText
                            } label: {
                                Label(AppLanguage.text("复制原文"), systemImage: "doc.on.doc")
                            }
                        }
                        Section {
                            Text(res.translatedText)
                                .font(.body)
                                .textSelection(.enabled)
                            if let note = res.brandNote, !note.isEmpty {
                                Text(note)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Button {
                                UIPasteboard.general.string = res.translatedText
                            } label: {
                                Label(AppLanguage.text("复制译文"), systemImage: "doc.on.doc.fill")
                            }
                        } header: {
                            Text(AppLanguage.text("译文 · \(TranslateLanguagePreferences.displayName(for: res.targetLang))"))
                        }
                    }
                    .navigationTitle(AppLanguage.text("扫一扫翻译"))
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .confirmationAction) {
                            Button(AppLanguage.text("完成")) { translateResult = nil }
                        }
                    }
                }
                .presentationDetents([.medium, .large])
            }
            .sheet(item: $webTargetURL) { url in
                if let workspace {
                    WeChatWebViewerSheet(initialURL: url, workspace: workspace)
                }
            }
            .sheet(item: $miniProgramToOpen) { launch in
                MiniProgramLaunchSheet(launch: launch, workspace: workspace) { nextURL in
                    miniProgramToOpen = nil
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                        webTargetURL = nextURL
                    }
                }
            }
            .sheet(isPresented: Binding(get: { officialAccountToOpen != nil }, set: { if !$0 { officialAccountToOpen = nil } })) {
                if let oa = officialAccountToOpen {
                    NavigationStack {
                        OfficialAccountProfileView(
                            bizUsername: oa.username,
                            displayTitle: oa.title,
                            workspace: workspace,
                            store: store ?? workspace?.inbox
                        )
                        .toolbar {
                            ToolbarItem(placement: .cancellationAction) {
                                Button(AppLanguage.text("关闭")) { officialAccountToOpen = nil }
                            }
                        }
                    }
                }
            }
            .sheet(isPresented: Binding(get: { friendProfileToOpen != nil }, set: { if !$0 { friendProfileToOpen = nil } })) {
                if let match = friendProfileToOpen, let workspace, let resolvedStore = store ?? workspace.inbox {
                    NavigationStack {
                        FriendSearchResultProfileView(
                            match: match,
                            workspace: workspace,
                            store: resolvedStore,
                            recentRecord: nil
                        )
                        .toolbar {
                            ToolbarItem(placement: .cancellationAction) {
                                Button(AppLanguage.text("关闭")) { friendProfileToOpen = nil }
                            }
                        }
                    }
                }
            }
            .sheet(isPresented: Binding(get: { migrationQRToOpen != nil }, set: { if !$0 { migrationQRToOpen = nil } })) {
                if let qr = migrationQRToOpen {
                    NavigationStack {
                        ChatMigrationPanel(store: store, workspace: workspace, initialQR: qr)
                            .toolbar {
                                ToolbarItem(placement: .cancellationAction) {
                                    Button(AppLanguage.text("关闭")) { migrationQRToOpen = nil }
                                }
                            }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func scannedResultSheet(_ code: String) -> some View {
        let kind = QRKind.classify(code)
        NavigationStack {
            List {
                switch kind {
                case .payment(let raw):
                    Section {
                        Label(AppLanguage.text("微信支付 / 收款码"), systemImage: "yenisign.circle.fill")
                            .font(.headline)
                            .foregroundStyle(.green)
                        Text(AppLanguage.text("小而美当前为副设备会话，不采集支付密码或直接扣款，请在官方微信客户端完成支付。"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    Section {
                        Button(AppLanguage.text("复制收款码内容")) {
                            UIPasteboard.general.string = raw
                        }
                        if let wxURL = URL(string: "weixin://"), UIApplication.shared.canOpenURL(wxURL) {
                            Button(AppLanguage.text("打开官方微信")) {
                                UIApplication.shared.open(wxURL)
                            }
                        }
                    }

                case .desktopLogin(let url):
                    DesktopLoginConfirmSection(
                        loginURL: url,
                        workspace: workspace,
                        onDismissResult: { scannedCode = nil }
                    )

                case .personalContact(let url):
                    PersonalContactQRResultSection(
                        url: url,
                        workspace: workspace,
                        store: store ?? workspace?.inbox,
                        onOpenWeb: { target in
                            scannedCode = nil
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                webTargetURL = target
                            }
                        },
                        onOpenOfficialAccount: { username, title in
                            scannedCode = nil
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                officialAccountToOpen = (username, title)
                            }
                        },
                        onOpenFriendProfile: { match in
                            scannedCode = nil
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                friendProfileToOpen = match
                            }
                        }
                    )

                case .groupOrBiz(let url):
                    GroupOrBizQRResultSection(
                        url: url,
                        workspace: workspace,
                        store: store ?? workspace?.inbox,
                        onOpenWeb: { target in
                            scannedCode = nil
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                webTargetURL = target
                            }
                        },
                        onOpenOfficialAccount: { username, title in
                            scannedCode = nil
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                officialAccountToOpen = (username, title)
                            }
                        },
                        onOpenFriendProfile: { match in
                            scannedCode = nil
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                friendProfileToOpen = match
                            }
                        },
                        onOpenMigration: { raw in
                            scannedCode = nil
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                migrationQRToOpen = raw
                            }
                        }
                    )

                case .wechatLink(let url), .webURL(let url):
                    Section(AppLanguage.text("识别到的网页/微信链接")) {
                        Text(url.absoluteString)
                            .font(.footnote.monospaced())
                            .textSelection(.enabled)
                    }
                    Section {
                        if workspace != nil {
                            Button {
                                scannedCode = nil
                                DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                    webTargetURL = url
                                }
                            } label: {
                                Label(AppLanguage.text("使用内置鉴权浏览器打开"), systemImage: "safari")
                            }
                            if url.host?.lowercased().contains("weixin.qq.com") == true {
                                Button {
                                    let raw = url.absoluteString
                                    scannedCode = nil
                                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                        migrationQRToOpen = raw
                                    }
                                } label: {
                                    Label(AppLanguage.text("作为聊天记录迁移二维码导入"), systemImage: "iphone.and.arrow.right.inward")
                                }
                            }
                        }
                        Button(AppLanguage.text("复制链接")) {
                            UIPasteboard.general.string = url.absoluteString
                        }
                    }

                case .miniProgram(let link):
                    Section(AppLanguage.text("微信小程序短链")) {
                        Text(link).font(.footnote.monospaced()).textSelection(.enabled)
                        Text(AppLanguage.text("可直接通过当前微信账号解析并打开该小程序。"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Section {
                        Button {
                            let launch = MiniProgramLaunchInfo(
                                scene: MiniProgramScene.qrScan.rawValue,
                                webUrl: link,
                                accountUsername: workspace?.account,
                                accountDisplayName: workspace?.accountDisplayName,
                                shortLink: link
                            )
                            scannedCode = nil
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                miniProgramToOpen = launch
                            }
                        } label: {
                            Label(AppLanguage.text("直接打开小程序"), systemImage: "app.dashed")
                        }
                        Button(AppLanguage.text("复制小程序链接")) {
                            UIPasteboard.general.string = link
                        }
                    }

                case .migration(let raw):
                    Section(AppLanguage.text("聊天记录迁移二维码")) {
                        Text(raw).font(.footnote.monospaced()).textSelection(.enabled)
                        Text(AppLanguage.text("请确保本机与原手机连接同一 Wi-Fi 后开始导入。"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Section {
                        Button {
                            scannedCode = nil
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                                migrationQRToOpen = raw
                            }
                        } label: {
                            Label(AppLanguage.text("开始从手机导入聊天记录"), systemImage: "iphone.and.arrow.right.inward")
                        }
                    }

                case .plainText(let text):
                    Section(AppLanguage.text("二维码文本内容")) {
                        Text(text).textSelection(.enabled)
                    }
                    Section {
                        Button(AppLanguage.text("复制文本")) {
                            UIPasteboard.general.string = text
                        }
                    }
                }
            }
            .navigationTitle(AppLanguage.text("识别结果"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(AppLanguage.text("完成")) { scannedCode = nil }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private func decodePhotoQR(_ item: PhotosPickerItem) async {
        do {
            guard let data = try await item.loadTransferable(type: Data.self),
                  let ciImage = CIImage(data: data),
                  let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]) else {
                scanError = AppLanguage.text("未能读取图片中的二维码")
                return
            }
            let features = detector.features(in: ciImage).compactMap { ($0 as? CIQRCodeFeature)?.messageString }
            if let first = features.first, !first.isEmpty {
                scannedCode = first
            } else {
                scanError = AppLanguage.text("图片中未检测到有效二维码")
            }
        } catch {
            scanError = AppLanguage.text("读取相册图片失败")
        }
    }

    private func translatePickedPhoto(_ item: PhotosPickerItem) async {
        do {
            guard let data = try await item.loadTransferable(type: Data.self),
                  let image = UIImage(data: data) else {
                scanError = AppLanguage.text("未能读取所选图片")
                return
            }
            await recognizeAndTranslate(image: image)
        } catch {
            scanError = AppLanguage.text("读取相册图片失败")
        }
    }

    private func recognizeAndTranslate(image: UIImage) async {
        guard !translatingImage else { return }
        guard let cgImage = image.cgImage else {
            scanError = AppLanguage.text("无法解析图片内容")
            return
        }
        translatingImage = true
        let recognized: String = await Task.detached(priority: .userInitiated) {
            let request = VNRecognizeTextRequest()
            request.recognitionLevel = .accurate
            request.usesLanguageCorrection = true
            request.recognitionLanguages = ["zh-Hans", "zh-Hant", "en-US", "ja-JP", "ko-KR"]
            let handler = VNImageRequestHandler(cgImage: cgImage, options: [:])
            try? handler.perform([request])
            let lines = (request.results ?? []).compactMap { $0.topCandidates(1).first?.string }
            return lines.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        }.value
        translatingImage = false
        guard !recognized.isEmpty else {
            scanError = AppLanguage.text("未在图片中识别到可翻译文字")
            return
        }
        await translateRecognizedText(recognized)
    }

    private func translateRecognizedText(_ text: String) async {
        translatingImage = true
        defer { translatingImage = false }
        let lang = TranslateLanguagePreferences.shared.effectiveLanguageCode
        guard let workspace, workspace.phase == .connected else {
            translateResult = QRTranslateResult(
                sourceText: text,
                translatedText: text,
                targetLang: lang,
                brandNote: AppLanguage.text("离线演示：连接微信后将调用云端翻译")
            )
            return
        }
        let res = await workspace.callMobileFeature("translate_text", params: [
            "text": text,
            "chat_room_id": "",
            "target_lang": lang,
            "scene": 0,
            "client_msg_id": UInt32(1),
        ])
        switch res {
        case .success(let reply):
            if let item = reply.translatedText, !item.translatedText.isEmpty {
                let effectiveLang = item.targetLang.isEmpty ? lang : item.targetLang
                let brand = item.brandWording?.isEmpty == false ? item.brandWording! : AppLanguage.text("微信翻译")
                translateResult = QRTranslateResult(
                    sourceText: text,
                    translatedText: item.translatedText,
                    targetLang: effectiveLang,
                    brandNote: brand
                )
            } else {
                scanError = AppLanguage.text("未返回译文")
            }
        case .failure(let err):
            scanError = err.message
        }
    }
}

@MainActor
private struct DesktopLoginConfirmSection: View {
    let loginURL: URL
    let workspace: NativeWorkspace?
    let onDismissResult: () -> Void

    @State private var info: ExtDeviceLoginConfirmPayload?
    @State private var loading = false
    @State private var submitting = false
    @State private var syncMsg = true
    @State private var enableAutoLogin = false
    @State private var errorMessage: String?
    @State private var statusMessage: String?

    var body: some View {
        Group {
            Section {
                HStack(spacing: 12) {
                    Image(systemName: "laptopcomputer")
                        .font(.title2)
                        .foregroundStyle(.green)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(info?.title.isEmpty == false ? info!.title : AppLanguage.text("确认电脑/网页登录"))
                            .font(.headline)
                        if let name = info?.deviceName, !name.isEmpty {
                            Text(name)
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                if loading {
                    ProgressView(AppLanguage.text("正在获取登录设备信息…"))
                } else if let info {
                    if !info.content.isEmpty {
                        Text(info.content)
                            .font(.subheadline)
                    }
                    if !info.warning.isEmpty {
                        Text(info.warning)
                            .font(.footnote)
                            .foregroundStyle(.orange)
                    }
                    if info.expired {
                        Text(AppLanguage.text("该登录二维码已过期，请刷新后重试。"))
                            .font(.footnote)
                            .foregroundStyle(.red)
                    }
                    if let spam = info.spamVerifyUrl, !spam.isEmpty, let spamURL = URL(string: spam) {
                        Link(AppLanguage.text("前往安全验证"), destination: spamURL)
                            .font(.footnote)
                    }
                }
                if let errorMessage {
                    Text(errorMessage)
                        .font(.footnote)
                        .foregroundStyle(.red)
                }
                if let statusMessage {
                    Text(statusMessage)
                        .font(.footnote)
                        .foregroundStyle(.green)
                }
            } header: {
                Text(AppLanguage.text("确认电脑/网页登录"))
            }

            if let info, !info.expired, statusMessage == nil {
                if info.needShowSyncMsgButton || !info.autoLoginTip.isEmpty {
                    Section {
                        if info.needShowSyncMsgButton {
                            Toggle(AppLanguage.text("同步最近聊天消息"), isOn: $syncMsg)
                        }
                        if !info.autoLoginTip.isEmpty {
                            Toggle(info.autoLoginTip, isOn: $enableAutoLogin)
                        }
                    }
                }
                Section {
                    Button {
                        Task { await confirmLogin(op: "ok") }
                    } label: {
                        if submitting {
                            ProgressView()
                        } else {
                            Label(info.buttonOk.isEmpty ? AppLanguage.text("确认登录") : info.buttonOk, systemImage: "checkmark.circle.fill")
                                .foregroundStyle(.green)
                        }
                    }
                    .disabled(submitting || workspace?.phase != .connected)

                    Button(role: .destructive) {
                        Task { await confirmLogin(op: "cancel") }
                    } label: {
                        Text(info.buttonCancel.isEmpty ? AppLanguage.text("取消登录") : info.buttonCancel)
                    }
                    .disabled(submitting || workspace?.phase != .connected)
                }
            }
        }
        .task(id: loginURL) {
            await loadConfirmInfo()
        }
    }

    private func loadConfirmInfo() async {
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("请先连接微信账号后再确认登录。")
            return
        }
        loading = true
        errorMessage = nil
        defer { loading = false }
        let res = await workspace.callMobileFeature("ext_device_login_confirm", params: [
            "op": "get",
            "login_url": loginURL.absoluteString,
            "sync_msg": false,
            "enable_auto_login": false,
        ])
        switch res {
        case .success(let reply):
            if let payload = reply.extDeviceLoginConfirm {
                info = payload
                if let err = payload.errorMessage, !err.isEmpty {
                    errorMessage = err
                }
            } else {
                errorMessage = AppLanguage.text("未能读取登录设备信息")
            }
        case .failure(let err):
            errorMessage = err.message
        }
    }

    private func confirmLogin(op: String) async {
        guard let workspace, workspace.phase == .connected, !submitting else { return }
        submitting = true
        errorMessage = nil
        defer { submitting = false }
        let res = await workspace.callMobileFeature("ext_device_login_confirm", params: [
            "op": op,
            "login_url": loginURL.absoluteString,
            "sync_msg": op == "ok" ? syncMsg : false,
            "enable_auto_login": op == "ok" ? enableAutoLogin : false,
        ])
        switch res {
        case .success(let reply):
            if op == "cancel" {
                onDismissResult()
            } else if reply.extDeviceLoginConfirm?.ok == true || reply.ok == true {
                statusMessage = AppLanguage.text("已确认电脑/网页登录")
            } else {
                errorMessage = reply.extDeviceLoginConfirm?.errorMessage ?? AppLanguage.text("确认登录失败")
            }
        case .failure(let err):
            errorMessage = err.message
        }
    }
}

@MainActor
private struct PersonalContactQRResultSection: View {
    let url: URL
    let workspace: NativeWorkspace?
    let store: DemoStore?
    let onOpenWeb: (URL) -> Void
    let onOpenOfficialAccount: (String, String) -> Void
    let onOpenFriendProfile: (FriendDiscovery) -> Void

    @State private var resolving = false
    @State private var resolution: WeChatWebResolution?
    @State private var discovery: FriendDiscovery?
    @State private var lookupError: String?

    var body: some View {
        Group {
            Section {
                Label(AppLanguage.text("个人微信名片二维码"), systemImage: "person.crop.circle.badge.plus")
                    .font(.headline)
                    .foregroundStyle(.teal)
                Text(url.absoluteString)
                    .font(.footnote.monospaced())
                    .textSelection(.enabled)
                if resolving {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text(AppLanguage.text("正在查询联系人信息…"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                } else if let discovery {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(discovery.displayName)
                            .font(.subheadline.weight(.semibold))
                        if let region = discovery.regionText {
                            Text(region)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                } else if let resolution, let title = resolution.title, !title.isEmpty {
                    Text(title)
                        .font(.subheadline.weight(.medium))
                }
                if let lookupError {
                    Text(lookupError)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }

            Section {
                if let discovery, workspace != nil, store != nil {
                    Button {
                        onOpenFriendProfile(discovery)
                    } label: {
                        Label(AppLanguage.text("查看详细资料 / 添加好友"), systemImage: "person.badge.plus")
                    }
                } else if let username = resolution?.username, !username.isEmpty, username.hasPrefix("gh_") {
                    Button {
                        onOpenOfficialAccount(username, resolution?.title ?? username)
                    } label: {
                        Label(AppLanguage.text("打开公众号主页"), systemImage: "person.crop.square")
                    }
                }
                if workspace != nil {
                    Button {
                        onOpenWeb(resolution?.url ?? url)
                    } label: {
                        Label(AppLanguage.text("在内置页面查看名片 / 添加好友"), systemImage: "safari")
                    }
                }
                Button(AppLanguage.text("复制二维码链接")) {
                    UIPasteboard.general.string = url.absoluteString
                }
            }
        }
        .task(id: url) {
            await resolveContact()
        }
    }

    private func resolveContact() async {
        guard let workspace, workspace.phase == .connected else { return }
        resolving = true
        lookupError = nil
        defer { resolving = false }
        let res = await workspace.resolveWeChatWebPage(url: url, scene: .qrCode)
        resolution = res
        if let username = res?.username?.trimmingCharacters(in: .whitespacesAndNewlines),
           !username.isEmpty,
           !username.hasPrefix("gh_"),
           FriendDiscovery.validQuery(username) {
            do {
                discovery = try await workspace.discoverFriend(username)
            } catch {
                lookupError = AppLanguage.text("可通过下方内置页面继续查看名片")
            }
        }
    }
}

@MainActor
private struct GroupOrBizQRResultSection: View {
    let url: URL
    let workspace: NativeWorkspace?
    let store: DemoStore?
    let onOpenWeb: (URL) -> Void
    let onOpenOfficialAccount: (String, String) -> Void
    let onOpenFriendProfile: (FriendDiscovery) -> Void
    let onOpenMigration: (String) -> Void

    @State private var resolving = false
    @State private var resolution: WeChatWebResolution?
    @State private var discovery: FriendDiscovery?

    private var isGroupPath: Bool {
        url.path.lowercased().hasPrefix("/g/")
    }

    var body: some View {
        Group {
            Section {
                Label(
                    AppLanguage.text(isGroupPath ? "群聊 / 邀请二维码" : "公众号 / 服务号二维码"),
                    systemImage: isGroupPath ? "person.3.fill" : "building.2.crop.circle.fill"
                )
                .font(.headline)
                .foregroundStyle(.green)
                Text(url.absoluteString)
                    .font(.footnote.monospaced())
                    .textSelection(.enabled)
                if resolving {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text(AppLanguage.text("正在解析二维码目标…"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                } else if let title = resolution?.title, !title.isEmpty {
                    Text(title)
                        .font(.subheadline.weight(.semibold))
                }
            }

            Section {
                if let username = resolution?.username?.trimmingCharacters(in: .whitespacesAndNewlines),
                   !username.isEmpty, username.hasPrefix("gh_") {
                    Button {
                        onOpenOfficialAccount(username, resolution?.title ?? username)
                    } label: {
                        Label(AppLanguage.text("打开公众号主页"), systemImage: "person.crop.square")
                    }
                } else if let discovery, workspace != nil, store != nil {
                    Button {
                        onOpenFriendProfile(discovery)
                    } label: {
                        Label(AppLanguage.text("查看详细资料 / 添加"), systemImage: "person.badge.plus")
                    }
                }
                if workspace != nil {
                    Button {
                        onOpenWeb(resolution?.url ?? url)
                    } label: {
                        Label(
                            AppLanguage.text(isGroupPath ? "进入群聊确认页" : "使用内置鉴权浏览器打开"),
                            systemImage: "safari"
                        )
                    }
                    if isGroupPath {
                        Button {
                            onOpenMigration(url.absoluteString)
                        } label: {
                            Label(AppLanguage.text("作为聊天记录迁移二维码导入"), systemImage: "iphone.and.arrow.right.inward")
                        }
                    }
                }
                Button(AppLanguage.text("复制链接")) {
                    UIPasteboard.general.string = url.absoluteString
                }
            }
        }
        .task(id: url) {
            await resolveGroupOrBiz()
        }
    }

    private func resolveGroupOrBiz() async {
        guard let workspace, workspace.phase == .connected else { return }
        resolving = true
        defer { resolving = false }
        let res = await workspace.resolveWeChatWebPage(url: url, scene: .qrCode)
        resolution = res
        if let username = res?.username?.trimmingCharacters(in: .whitespacesAndNewlines),
           !username.isEmpty,
           !username.hasPrefix("gh_"),
           !username.hasSuffix("@chatroom"),
           !username.hasSuffix("@im.chatroom"),
           FriendDiscovery.validQuery(username) {
            discovery = try? await workspace.discoverFriend(username)
        }
    }
}

struct QRScannerCameraPreview: UIViewControllerRepresentable {
    @Binding var torchOn: Bool
    var captureFrameTrigger: Int = 0
    let onDetect: (String) -> Void
    var onCaptureFrame: ((UIImage) -> Void)? = nil

    func makeUIViewController(context: Context) -> ScannerVC {
        let vc = ScannerVC()
        vc.onDetect = onDetect
        vc.onCaptureFrame = onCaptureFrame
        vc.lastCaptureTrigger = captureFrameTrigger
        return vc
    }

    func updateUIViewController(_ uiViewController: ScannerVC, context: Context) {
        uiViewController.onDetect = onDetect
        uiViewController.onCaptureFrame = onCaptureFrame
        uiViewController.setTorch(torchOn)
        if uiViewController.lastCaptureTrigger != captureFrameTrigger {
            uiViewController.lastCaptureTrigger = captureFrameTrigger
            uiViewController.captureCurrentFrame()
        }
    }

    static func dismantleUIViewController(_ uiViewController: ScannerVC, coordinator: ()) {
        uiViewController.teardownSession()
    }

    private final class CapturePipeline: @unchecked Sendable {
        let session = AVCaptureSession()
        private let sessionQueue = DispatchQueue(label: "xiaomei.qr.session", qos: .userInitiated)
        private let frameQueue = DispatchQueue(label: "xiaomei.qr.video.frame", qos: .userInitiated)
        private var configured = false
        private var wantsRunning = false

        func prepare(delegate: AVCaptureMetadataOutputObjectsDelegate & AVCaptureVideoDataOutputSampleBufferDelegate) {
            sessionQueue.async { [weak delegate] in
                guard let delegate else { return }
                self.configureIfNeeded(delegate: delegate)
            }
        }

        private func configureIfNeeded(
            delegate: AVCaptureMetadataOutputObjectsDelegate & AVCaptureVideoDataOutputSampleBufferDelegate
        ) {
            guard !configured else { return }
            guard let device = AVCaptureDevice.default(for: .video),
                  let input = try? AVCaptureDeviceInput(device: device),
                  session.canAddInput(input) else { return }
            session.beginConfiguration()
            session.addInput(input)
            let output = AVCaptureMetadataOutput()
            if session.canAddOutput(output) {
                session.addOutput(output)
                output.setMetadataObjectsDelegate(delegate, queue: .main)
                let supported: [AVMetadataObject.ObjectType] = [.qr, .ean13, .code128]
                output.metadataObjectTypes = supported.filter(output.availableMetadataObjectTypes.contains)
            }
            let videoOutput = AVCaptureVideoDataOutput()
            videoOutput.alwaysDiscardsLateVideoFrames = true
            videoOutput.setSampleBufferDelegate(delegate, queue: frameQueue)
            if session.canAddOutput(videoOutput) {
                session.addOutput(videoOutput)
            }
            session.commitConfiguration()
            configured = true
            if wantsRunning && !session.isRunning {
                session.startRunning()
            }
        }

        func start(delegate: AVCaptureMetadataOutputObjectsDelegate & AVCaptureVideoDataOutputSampleBufferDelegate) {
            sessionQueue.async { [weak delegate] in
                self.wantsRunning = true
                if let delegate {
                    self.configureIfNeeded(delegate: delegate)
                }
                if self.configured && !self.session.isRunning {
                    self.session.startRunning()
                }
                if !self.wantsRunning && self.session.isRunning {
                    self.session.stopRunning()
                }
            }
        }

        func stop() {
            sessionQueue.async {
                self.wantsRunning = false
                if let device = AVCaptureDevice.default(for: .video), device.hasTorch, device.torchMode != .off {
                    try? device.lockForConfiguration()
                    device.torchMode = .off
                    device.unlockForConfiguration()
                }
                if self.session.isRunning {
                    self.session.stopRunning()
                }
            }
        }

        func setTorch(_ on: Bool) {
            sessionQueue.async {
                guard self.wantsRunning || !on,
                      let device = AVCaptureDevice.default(for: .video), device.hasTorch else { return }
                let target: AVCaptureDevice.TorchMode = on ? .on : .off
                guard device.torchMode != target else { return }
                try? device.lockForConfiguration()
                device.torchMode = target
                device.unlockForConfiguration()
            }
        }
    }

    final class ScannerVC: UIViewController, AVCaptureMetadataOutputObjectsDelegate, AVCaptureVideoDataOutputSampleBufferDelegate {
        var onDetect: ((String) -> Void)?
        var onCaptureFrame: ((UIImage) -> Void)?
        var lastCaptureTrigger = 0
        private let pipeline = CapturePipeline()
        private var previewLayer: AVCaptureVideoPreviewLayer?
        private let ciContext = CIContext()
        private var latestPixelBuffer: CVPixelBuffer?
        private var isViewVisible = false

        override func viewDidLoad() {
            super.viewDidLoad()
            view.backgroundColor = .black
            let layer = AVCaptureVideoPreviewLayer(session: pipeline.session)
            layer.videoGravity = .resizeAspectFill
            layer.frame = view.bounds
            view.layer.addSublayer(layer)
            previewLayer = layer
            pipeline.prepare(delegate: self)
        }

        override func viewWillAppear(_ animated: Bool) {
            super.viewWillAppear(animated)
            isViewVisible = true
            pipeline.start(delegate: self)
        }

        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            previewLayer?.frame = view.bounds
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            teardownSession()
        }

        func teardownSession() {
            isViewVisible = false
            latestPixelBuffer = nil
            pipeline.stop()
        }

        func setTorch(_ on: Bool) {
            guard isViewVisible || !on else { return }
            pipeline.setTorch(on)
        }

        func captureCurrentFrame() {
            guard let pb = latestPixelBuffer else { return }
            let ci = CIImage(cvPixelBuffer: pb).oriented(.right)
            guard let cg = ciContext.createCGImage(ci, from: ci.extent) else { return }
            onCaptureFrame?(UIImage(cgImage: cg))
        }

        nonisolated func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
            if let pb = CMSampleBufferGetImageBuffer(sampleBuffer) {
                DispatchQueue.main.async { [weak self] in
                    guard let self, self.isViewVisible else { return }
                    self.latestPixelBuffer = pb
                }
            }
        }

        nonisolated func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection) {
            let detected = (metadataObjects.first as? AVMetadataMachineReadableCodeObject)?.stringValue
            guard let val = detected, !val.isEmpty else { return }
            DispatchQueue.main.async { [weak self] in
                guard let self, self.isViewVisible else { return }
                self.onDetect?(val)
            }
        }
    }
}

struct WeChatWebViewerSheet: View {
    let initialURL: URL
    let workspace: NativeWorkspace?
    var initialTitle: String? = nil
    var scene: WeChatWebScene = .directChat
    var peerID: String? = nil
    var prefersReader: Bool = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        WeChatWebViewer(
            initialURL: initialURL,
            initialTitle: initialTitle,
            accountID: workspace?.account,
            accountDisplayName: workspace?.accountDisplayName,
            prefersReader: prefersReader,
            resolver: workspace.map { ws in
                { url, reason, referer, cookie in
                    await ws.resolveWeChatWebPage(
                        url: url,
                        scene: scene,
                        reason: reason,
                        peerID: peerID,
                        referer: referer,
                        cookieBase64: cookie
                    )
                }
            },
            bridgeActions: WeChatWebBridgeActions(
                onMinimize: { url, title in
                    FloatingTaskHub.shared.minimize(
                        kind: url.host?.contains("mp.weixin.qq.com") == true ? .article : .webPage,
                        title: title,
                        subtitle: url.host ?? url.absoluteString,
                        urlString: url.absoluteString
                    )
                },
                onLaunchMiniProgram: { [weak workspace] appId, username, path in
                    let launch = MiniProgramLaunchInfo(
                        appId: appId ?? "",
                        username: username,
                        pagePath: path,
                        scene: 1037,
                        accountUsername: workspace?.account,
                        accountDisplayName: workspace?.accountDisplayName
                    )
                    TopSheetPresenter.present(
                        MiniProgramLaunchSheet(launch: launch, workspace: workspace) { nextURL in
                            TopSheetPresenter.present(WeChatWebViewerSheet(initialURL: nextURL, workspace: workspace))
                        }
                    )
                },
                onOpenOfficialAccount: { [weak workspace] username in
                    TopSheetPresenter.present(
                        HostOfficialAccountSheet(username: username, workspace: workspace)
                    )
                },
                onScanQRCode: { [weak workspace] in
                    final class ScanContinuationBox: @unchecked Sendable {
                        private let lock = NSLock()
                        private var continuation: CheckedContinuation<String?, Never>?

                        init(_ continuation: CheckedContinuation<String?, Never>) {
                            self.continuation = continuation
                        }

                        func resolve(_ value: String?) {
                            lock.lock()
                            let pending = continuation
                            continuation = nil
                            lock.unlock()
                            pending?.resume(returning: value)
                        }

                        deinit {
                            resolve(nil)
                        }
                    }

                    return await withCheckedContinuation { continuation in
                        let box = ScanContinuationBox(continuation)
                        TopSheetPresenter.present(
                            UniversalQRScannerSheet(workspace: workspace, store: workspace?.inbox) { raw in
                                box.resolve(raw)
                            }
                            .onDisappear { box.resolve(nil) },
                            onFailure: { box.resolve(nil) }
                        )
                    }
                },
                onTranslateTexts: workspace.map { ws in
                    { texts in
                        guard ws.phase == .connected else { return nil }
                        let lang = TranslateLanguagePreferences.shared.effectiveLanguageCode
                        var out = Array(repeating: "", count: texts.count)
                        for (idx, text) in texts.enumerated() {
                            let res = await ws.callMobileFeature("translate_text", params: [
                                "text": text,
                                "chat_room_id": "",
                                "target_lang": lang,
                                "scene": 0,
                                "client_msg_id": UInt32(idx + 1),
                            ])
                            if case .success(let reply) = res,
                               let translated = reply.translatedText?.translatedText,
                               !translated.isEmpty {
                                out[idx] = translated
                            }
                        }
                        return out.contains(where: { !$0.isEmpty }) ? out : nil
                    }
                },
                onSaveFavorite: { [weak workspace] title, url in
                    guard let workspace, workspace.phase == .connected, let store = workspace.inbox else {
                        return AppLanguage.text("连接微信账号后可收藏网页")
                    }
                    do {
                        let receipt = try await workspace.writeCloudFavoriteReceipt(
                            .saveLink(title: title, address: url.absoluteString),
                            in: store
                        )
                        return receipt.outcome == .accepted ? AppLanguage.text("已收藏到云端收藏") : AppLanguage.text("收藏已提交")
                    } catch {
                        return error.localizedDescription
                    }
                },
                onHandleQRCodeValue: { [weak workspace] value in
                    let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
                    if trimmed.hasPrefix("#小程序://") {
                        let launch = MiniProgramLaunchInfo(
                            scene: MiniProgramScene.qrScan.rawValue,
                            webUrl: trimmed,
                            accountUsername: workspace?.account,
                            accountDisplayName: workspace?.accountDisplayName,
                            shortLink: trimmed
                        )
                        TopSheetPresenter.present(MiniProgramLaunchSheet(launch: launch, workspace: workspace))
                    } else if let url = URL(string: trimmed),
                              let scheme = url.scheme?.lowercased(),
                              scheme == "http" || scheme == "https" {
                        TopSheetPresenter.present(WeChatWebViewerSheet(initialURL: url, workspace: workspace))
                    } else if !trimmed.isEmpty {
                        UIPasteboard.general.string = trimmed
                    }
                },
                onWebTranslateH5: workspace.map { ws in
                    { texts, pageURL, targetLang in
                        guard ws.phase == .connected else { return nil }
                        let lang = targetLang.isEmpty ? TranslateLanguagePreferences.shared.effectiveLanguageCode : targetLang
                        let res = await ws.callMobileFeature("web_translate_h5", params: [
                            "url": pageURL,
                            "sources": texts,
                            "from_lang": "",
                            "to_lang": lang,
                        ])
                        if case .success(let reply) = res,
                           let targets = reply.webTranslateH5?.targets,
                           targets.contains(where: { !$0.isEmpty }) {
                            return targets
                        }
                        return nil
                    }
                },
                onBizListenArticle: workspace.map { ws in
                    { articleURL in
                        guard ws.phase == .connected else { return nil }
                        let res = await ws.callMobileFeature("biz_listen_article", params: [
                            "url": articleURL.absoluteString,
                        ])
                        if case .success(let reply) = res,
                           let payload = reply.bizListenArticle,
                           payload.ok,
                           !payload.fallbackTts,
                           let rawAudio = payload.audioUrl?.trimmingCharacters(in: .whitespacesAndNewlines),
                           let audioURL = URL(string: rawAudio),
                           ["http", "https"].contains(audioURL.scheme?.lowercased() ?? "") {
                            return (audioURL: audioURL, title: payload.title)
                        }
                        return nil
                    }
                },
                onShareToChat: { [weak workspace] title, desc, url, thumbURL in
                    TopSheetPresenter.present(
                        WebLinkForwardPickerSheet(
                            title: title,
                            desc: desc,
                            url: url,
                            thumbURL: thumbURL,
                            workspace: workspace,
                            store: workspace?.inbox
                        )
                    )
                },
                onShareToMoments: { [weak workspace] title, desc, url, thumbURL in
                    TopSheetPresenter.present(
                        WebShareToMomentsSheet(
                            title: title,
                            desc: desc,
                            url: url,
                            thumbURL: thumbURL,
                            workspace: workspace
                        )
                    )
                },
                onForwardWebImage: { [weak workspace] imageURL in
                    TopSheetPresenter.present(
                        WebImageForwardPickerSheet(
                            imageURL: imageURL,
                            workspace: workspace,
                            store: workspace?.inbox
                        )
                    )
                },
                onSaveWebImageFavorite: { [weak workspace] imageURL in
                    guard let workspace, workspace.phase == .connected, let store = workspace.inbox else { return }
                    Task { @MainActor in
                        _ = try? await workspace.writeCloudFavoriteReceipt(
                            .saveLink(title: AppLanguage.text("网页图片"), address: imageURL.absoluteString),
                            in: store
                        )
                    }
                }
            )
        )
    }
}

@MainActor
private struct WebLinkForwardPickerSheet: View {
    let title: String
    let desc: String
    let url: URL
    let thumbURL: String?
    let workspace: NativeWorkspace?
    let store: DemoStore?
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var sending = false
    @State private var statusMessage: String?

    var body: some View {
        NavigationStack {
            Group {
                if let workspace, let store, workspace.phase == .connected {
                    let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
                    let chats = store.directoryMatches(trimmed).filter { store.canMessageIdentity($0.id) }
                    List {
                        Section {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(title.isEmpty ? url.absoluteString : title)
                                    .font(.subheadline.weight(.semibold))
                                    .lineLimit(2)
                                if !desc.isEmpty {
                                    Text(desc)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(2)
                                }
                                Text(url.absoluteString)
                                    .font(.caption2.monospaced())
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                        }
                        if let statusMessage {
                            Section {
                                Text(statusMessage)
                                    .font(.footnote)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        if chats.isEmpty {
                            ContentUnavailableView(AppLanguage.text("没有可选会话"), systemImage: "person.2")
                        } else {
                            Section(AppLanguage.text("选择转发对象")) {
                                ForEach(chats) { target in
                                    Button {
                                        Task { await forwardLink(to: target, workspace: workspace, store: store) }
                                    } label: {
                                        HStack(spacing: 10) {
                                            Avatar(chat: target, size: 36, store: store, workspace: workspace)
                                            Text(store.currentTitle(target))
                                                .foregroundStyle(.primary)
                                        }
                                    }
                                    .disabled(sending)
                                }
                            }
                        }
                    }
                    .searchable(text: $query, prompt: AppLanguage.text("搜索朋友或群聊"))
                } else {
                    ContentUnavailableView(
                        AppLanguage.text("未连接微信账号"),
                        systemImage: "person.crop.circle.badge.exclamationmark",
                        description: Text(AppLanguage.text("连接微信账号后可转发网页卡片给好友。"))
                    )
                }
            }
            .navigationTitle(AppLanguage.text("转发给好友"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
        }
    }

    private func forwardLink(to target: Chat, workspace: NativeWorkspace, store: DemoStore) async {
        guard !sending else { return }
        let safeTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let finalTitle = safeTitle.isEmpty ? url.absoluteString : safeTitle
        let card = LinkCard.draft(title: finalTitle, address: url.absoluteString, summary: desc, thumb: thumbURL ?? "")
            ?? LinkCard.draft(title: finalTitle, address: url.absoluteString, summary: desc, thumb: "")
        guard let card else {
            statusMessage = AppLanguage.text("当前链接不支持卡片转发")
            return
        }
        sending = true
        let ok = await store.sendLink(card, to: target.id, confirmedRecipient: target.id, using: workspace)
        sending = false
        if ok {
            dismiss()
        } else {
            statusMessage = AppLanguage.text("转发失败，请稍后重试")
        }
    }
}

@MainActor
private struct WebImageForwardPickerSheet: View {
    let imageURL: URL
    let workspace: NativeWorkspace?
    let store: DemoStore?
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var sending = false
    @State private var statusMessage: String?

    var body: some View {
        NavigationStack {
            Group {
                if let workspace, let store, workspace.phase == .connected {
                    let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
                    let chats = store.directoryMatches(trimmed).filter { store.canMessageIdentity($0.id) }
                    List {
                        if let statusMessage {
                            Section {
                                Text(statusMessage)
                                    .font(.footnote)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        if chats.isEmpty {
                            ContentUnavailableView(AppLanguage.text("没有可选会话"), systemImage: "person.2")
                        } else {
                            Section(AppLanguage.text("选择转发对象")) {
                                ForEach(chats) { target in
                                    Button {
                                        Task { await forwardImage(to: target, workspace: workspace, store: store) }
                                    } label: {
                                        HStack(spacing: 10) {
                                            Avatar(chat: target, size: 36, store: store, workspace: workspace)
                                            Text(store.currentTitle(target))
                                                .foregroundStyle(.primary)
                                        }
                                    }
                                    .disabled(sending)
                                }
                            }
                        }
                    }
                    .searchable(text: $query, prompt: AppLanguage.text("搜索朋友或群聊"))
                } else {
                    ContentUnavailableView(
                        AppLanguage.text("未连接微信账号"),
                        systemImage: "person.crop.circle.badge.exclamationmark",
                        description: Text(AppLanguage.text("连接微信账号后可转发图片给好友。"))
                    )
                }
            }
            .navigationTitle(AppLanguage.text("转发图片给好友"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
        }
    }

    private func forwardImage(to target: Chat, workspace: NativeWorkspace, store: DemoStore) async {
        guard !sending else { return }
        sending = true
        defer { sending = false }
        guard let data = await BoundedRemoteImageFetcher.fetchData(from: imageURL, maxBytes: 15 * 1024 * 1024),
              let jpeg = BoundedRemoteImageFetcher.encodeDownsampledJPEG(from: data, maxPixelSize: 2560, quality: 0.90),
              let picture = OutgoingPicture(jpeg: jpeg) else {
            statusMessage = AppLanguage.text("图片下载或编码失败")
            return
        }
        let ok = await store.sendPicture(picture, to: target.id, confirmedRecipient: target.id, using: workspace)
        if ok {
            dismiss()
        } else {
            statusMessage = AppLanguage.text("转发失败，请稍后重试")
        }
    }
}

@MainActor
private struct WebShareToMomentsSheet: View {
    let title: String
    let desc: String
    let url: URL
    let thumbURL: String?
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
                        let safeTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
                        draft.shareCard = .link(
                            title: safeTitle.isEmpty ? url.absoluteString : safeTitle,
                            description: desc,
                            url: url.absoluteString,
                            thumbURL: thumbURL ?? "",
                            sourceName: url.host ?? ""
                        )
                    }
                    refreshLedger()
                }
            } else {
                NavigationStack {
                    ContentUnavailableView(
                        AppLanguage.text("未连接微信账号"),
                        systemImage: "circle.hexagongrid",
                        description: Text(AppLanguage.text("连接微信账号后可分享网页到朋友圈。"))
                    )
                    .navigationTitle(AppLanguage.text("分享到朋友圈"))
                    .navigationBarTitleDisplayMode(.inline)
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

extension URL: @retroactive Identifiable {
    public var id: String { absoluteString }
}

@MainActor
struct PersonalQRCodeSheet: View {
    private enum QRStyleOption: String, CaseIterable, Identifiable {
        case classic
        case colorful
        var id: Self { self }
        var title: String {
            switch self {
            case .classic: AppLanguage.text("经典")
            case .colorful: AppLanguage.text("炫彩")
            }
        }
    }

    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    @State private var payload: PersonalQrCodePayload?
    @State private var qrImage: UIImage?
    @State private var selectedStyle: QRStyleOption = .colorful
    @State private var loading = false
    @State private var showResetConfirm = false
    @State private var errorMessage: String?
    @State private var statusMessage: String?

    private var cachedOwnAvatar: UIImage? {
        guard let workspace, !workspace.account.isEmpty,
              let store = workspace.messageInboxForDisplay else { return nil }
        return workspace.cachedAvatarForDisplay(peer: workspace.account, room: nil, store: store)
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                Spacer()
                VStack(spacing: 16) {
                    HStack(spacing: 12) {
                        if let avatar = cachedOwnAvatar {
                            Image(uiImage: avatar)
                                .resizable()
                                .scaledToFill()
                                .frame(width: 44, height: 44)
                                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                        } else if let workspace, !workspace.account.isEmpty,
                                  let store = workspace.messageInboxForDisplay {
                            Avatar(
                                chat: Chat(
                                    id: workspace.account,
                                    title: workspace.accountDisplayName,
                                    symbol: "person.fill",
                                    tint: 0,
                                    group: false
                                ),
                                size: 44,
                                store: store,
                                workspace: workspace
                            )
                        } else {
                            Image(systemName: "person.crop.circle.fill")
                                .font(.system(size: 40))
                                .foregroundStyle(.teal)
                        }
                        VStack(alignment: .leading, spacing: 3) {
                            Text(workspace?.accountDisplayName ?? AppLanguage.text("小而美演示账号"))
                                .font(.headline)
                            Text(AppLanguage.text("扫一扫上面的二维码图案，加我为朋友。"))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                    }

                    Picker(AppLanguage.text("二维码样式"), selection: $selectedStyle) {
                        ForEach(QRStyleOption.allCases) { option in
                            Text(option.title).tag(option)
                        }
                    }
                    .pickerStyle(.segmented)
                    .onChange(of: selectedStyle) { _, _ in
                        rerenderCurrentQR()
                    }

                    if loading {
                        ProgressView(AppLanguage.text("正在获取个人二维码…"))
                            .frame(width: 220, height: 220)
                    } else if let qrImage {
                        Image(uiImage: qrImage)
                            .interpolation(.none)
                            .resizable()
                            .scaledToFit()
                            .frame(width: 220, height: 220)
                            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                    } else {
                        ContentUnavailableView(
                            AppLanguage.text("暂无二维码"),
                            systemImage: "qrcode",
                            description: Text(errorMessage ?? AppLanguage.text("连接微信账号后可获取个人二维码。"))
                        )
                        .frame(height: 220)
                    }

                    if let footer = payload?.footerWording, !footer.isEmpty {
                        Text(footer)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .padding(22)
                .background(Color(.systemBackground), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                .shadow(color: .black.opacity(0.06), radius: 12, y: 4)
                .padding(.horizontal, 24)

                if let statusMessage {
                    Text(statusMessage)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }

                Spacer()

                if let qrImage {
                    HStack(spacing: 16) {
                        Button {
                            saveToPhotos(qrImage)
                        } label: {
                            Label(AppLanguage.text("保存图片"), systemImage: "square.and.arrow.down")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)

                        ShareLink(item: Image(uiImage: qrImage), preview: SharePreview(AppLanguage.text("我的微信二维码"), image: Image(uiImage: qrImage))) {
                            Label(AppLanguage.text("分享"), systemImage: "square.and.arrow.up")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                    }
                    .padding(.horizontal, 24)
                    .padding(.bottom, 16)
                }
            }
            .background(Color(.systemGroupedBackground).ignoresSafeArea())
            .navigationTitle(AppLanguage.text("我的二维码"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Menu {
                        Button {
                            Task { await load(reset: false) }
                        } label: {
                            Label(AppLanguage.text("刷新二维码"), systemImage: "arrow.clockwise")
                        }
                        if workspace?.phase == .connected {
                            Button(role: .destructive) {
                                showResetConfirm = true
                            } label: {
                                Label(AppLanguage.text("重置二维码"), systemImage: "arrow.triangle.2.circlepath")
                            }
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                    }
                    .disabled(loading)
                }
            }
            .alert(AppLanguage.text("重置个人二维码"), isPresented: $showResetConfirm) {
                Button(AppLanguage.text("取消"), role: .cancel) {}
                Button(AppLanguage.text("重置"), role: .destructive) {
                    Task { await load(reset: true) }
                }
            } message: {
                Text(AppLanguage.text("重置后，旧的个人二维码将立即失效，仅保留新二维码可用。"))
            }
            .task { await load(reset: false) }
        }
    }

    private func rerenderCurrentQR() {
        let avatar = cachedOwnAvatar
        if let url = payload?.qrcodeUrl, !url.isEmpty,
           let img = Self.renderStyledQRCode(text: url, colorful: selectedStyle == .colorful, avatar: avatar) {
            qrImage = img
            return
        }
        if workspace?.phase != .connected,
           let img = Self.renderStyledQRCode(text: "https://u.wechat.com/litetalk-demo", colorful: selectedStyle == .colorful, avatar: avatar) {
            qrImage = img
        }
    }

    private func load(reset: Bool = false) async {
        let avatar = cachedOwnAvatar
        guard let workspace, workspace.phase == .connected else {
            qrImage = Self.renderStyledQRCode(text: "https://u.wechat.com/litetalk-demo", colorful: selectedStyle == .colorful, avatar: avatar)
            return
        }
        loading = true
        errorMessage = nil
        if reset { statusMessage = nil }
        var params: [String: Any] = [
            "style": 994,
            "reset": reset,
        ]
        if let prevUrl = payload?.qrcodeUrl, !prevUrl.isEmpty {
            params["current_url"] = prevUrl
        }
        let result = await workspace.callMobileFeature("personal_qrcode", params: params)
        loading = false
        switch result {
        case .success(let reply):
            if let qr = reply.personalQrCode {
                payload = qr
                if let url = qr.qrcodeUrl, !url.isEmpty,
                   let img = Self.renderStyledQRCode(text: url, colorful: selectedStyle == .colorful, avatar: avatar) {
                    qrImage = img
                    if reset { statusMessage = AppLanguage.text("已重置并更新个人二维码。") }
                } else if !qr.imageBase64.isEmpty,
                          let data = Data(base64Encoded: qr.imageBase64),
                          let img = UIImage(data: data) {
                    qrImage = img
                    if reset { statusMessage = AppLanguage.text("已重置并更新个人二维码。") }
                } else {
                    errorMessage = AppLanguage.text("二维码数据无效")
                }
            } else {
                errorMessage = AppLanguage.text("二维码数据无效")
            }
        case .failure(let err):
            errorMessage = err.message
        }
    }

    private func saveToPhotos(_ image: UIImage) {
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
            guard status == .authorized || status == .limited else {
                Task { @MainActor in statusMessage = AppLanguage.text("未获得相册写入权限") }
                return
            }
            PHPhotoLibrary.shared().performChanges({
                PHAssetChangeRequest.creationRequestForAsset(from: image)
            }) { ok, _ in
                Task { @MainActor in
                    statusMessage = ok ? AppLanguage.text("已保存到相册") : AppLanguage.text("保存失败")
                }
            }
        }
    }

    private static func renderStyledQRCode(text: String, colorful: Bool, avatar: UIImage?) -> UIImage? {
        guard let filter = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        filter.setValue(Data(text.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 10, y: 10))
        let ctx = CIContext()
        guard let cg = ctx.createCGImage(scaled, from: scaled.extent) else { return nil }
        if !colorful {
            return UIImage(cgImage: cg)
        }
        let size = CGSize(width: cg.width, height: cg.height)
        let (startColor, endColor) = qrGradientColors(from: avatar)
        let renderer = UIGraphicsImageRenderer(size: size)
        return renderer.image { drawCtx in
            let rect = CGRect(origin: .zero, size: size)
            UIColor.white.setFill()
            drawCtx.fill(rect)
            drawCtx.cgContext.saveGState()
            drawCtx.cgContext.translateBy(x: 0, y: size.height)
            drawCtx.cgContext.scaleBy(x: 1, y: -1)
            // CIQRCodeGenerator draws dark modules with black pixels and light modules with white pixels;
            // invert alpha mask so dark modules receive the diagonal gradient.
            if let masked = CIFilter(name: "CIMaskToAlpha", parameters: [kCIInputImageKey: CIFilter(name: "CIColorInvert", parameters: [kCIInputImageKey: scaled])?.outputImage ?? scaled])?.outputImage,
               let maskCG = ctx.createCGImage(masked, from: scaled.extent) {
                drawCtx.cgContext.clip(to: rect, mask: maskCG)
                if let gradient = CGGradient(
                    colorsSpace: CGColorSpaceCreateDeviceRGB(),
                    colors: [startColor.cgColor, endColor.cgColor] as CFArray,
                    locations: [0, 1]
                ) {
                    drawCtx.cgContext.drawLinearGradient(
                        gradient,
                        start: .zero,
                        end: CGPoint(x: size.width, y: size.height),
                        options: []
                    )
                }
            }
            drawCtx.cgContext.restoreGState()
        }
    }

    private static func qrGradientColors(from avatar: UIImage?) -> (UIColor, UIColor) {
        let fallbackStart = UIColor(red: 0.03, green: 0.65, blue: 0.34, alpha: 1.0)
        let fallbackEnd = UIColor(red: 0.05, green: 0.54, blue: 0.80, alpha: 1.0)
        guard let cg = avatar?.cgImage else { return (fallbackStart, fallbackEnd) }
        let sampleSize = 16
        var pixels = [UInt8](repeating: 0, count: sampleSize * sampleSize * 4)
        guard let ctx = CGContext(
            data: &pixels,
            width: sampleSize,
            height: sampleSize,
            bitsPerComponent: 8,
            bytesPerRow: sampleSize * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return (fallbackStart, fallbackEnd) }
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: sampleSize, height: sampleSize))
        var rSum = 0.0, gSum = 0.0, bSum = 0.0, count = 0.0
        for idx in stride(from: 0, to: pixels.count, by: 4) {
            let a = Double(pixels[idx + 3]) / 255.0
            guard a > 0.4 else { continue }
            let r = Double(pixels[idx]) / 255.0
            let g = Double(pixels[idx + 1]) / 255.0
            let b = Double(pixels[idx + 2]) / 255.0
            let luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
            if luma < 0.75 && luma > 0.08 {
                rSum += r; gSum += g; bSum += b; count += 1
            }
        }
        guard count >= 8 else { return (fallbackStart, fallbackEnd) }
        let primary = UIColor(red: rSum / count, green: gSum / count, blue: bSum / count, alpha: 1.0)
        var hue: CGFloat = 0, sat: CGFloat = 0, bri: CGFloat = 0, alp: CGFloat = 0
        primary.getHue(&hue, saturation: &sat, brightness: &bri, alpha: &alp)
        let deepStart = UIColor(hue: hue, saturation: max(sat, 0.55), brightness: min(bri, 0.52), alpha: 1.0)
        let shiftedEnd = UIColor(hue: (hue + 0.14).truncatingRemainder(dividingBy: 1.0), saturation: max(sat, 0.60), brightness: min(max(bri, 0.38), 0.58), alpha: 1.0)
        return (deepStart, shiftedEnd)
    }
}
