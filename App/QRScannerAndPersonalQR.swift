import AVFoundation
import ChatCore
import CoreImage
import Photos
import PhotosUI
import SwiftUI
import UIKit

@MainActor
struct UniversalQRScannerSheet: View {
    let workspace: NativeWorkspace?
    let store: DemoStore?
    var onRawScan: ((String) -> Void)? = nil
    @Environment(\.dismiss) private var dismiss

    @State private var torchOn = false
    @State private var selectedPhoto: PhotosPickerItem?
    @State private var scannedCode: String?
    @State private var webTargetURL: URL?
    @State private var scanError: String?
    @State private var manualInput = ""
    @State private var showManualEntry = false
    @State private var migrationQRToOpen: String?

    private enum QRKind {
        case payment(String)
        case wechatLink(URL)
        case webURL(URL)
        case miniProgram(String)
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
                if let host = url.host?.lowercased(), host.contains("wechat.com") || host.contains("weixin.qq.com") {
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
                    Image(systemName: "qrcode.viewfinder")
                        .font(.system(size: 64))
                        .foregroundStyle(.white.opacity(0.85))
                    Text(AppLanguage.text("模拟器不支持实时相机取景，可从相册选图或手动输入二维码内容。"))
                        .font(.subheadline)
                        .foregroundStyle(.white.opacity(0.8))
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 28)
                }
                #else
                QRScannerCameraPreview(torchOn: $torchOn) { code in
                    if scannedCode == nil {
                        scannedCode = code
                    }
                }
                .ignoresSafeArea()
                #endif

                VStack {
                    Spacer()
                    RoundedRectangle(cornerRadius: 18, style: .continuous)
                        .strokeBorder(.white.opacity(0.85), lineWidth: 2)
                        .frame(width: 240, height: 240)
                        .background(.clear)
                    Spacer()
                    HStack(spacing: 28) {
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
                            showManualEntry = true
                        } label: {
                            VStack(spacing: 6) {
                                Image(systemName: "keyboard")
                                    .font(.title2)
                                Text(AppLanguage.text("手动输入")).font(.caption)
                            }
                            .foregroundStyle(.white)
                            .padding(12)
                            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                        }
                    }
                    .padding(.bottom, 28)
                }
            }
            .navigationTitle(AppLanguage.text("扫一扫"))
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
                Task { await decodePhotoQR(item) }
            }
            .onChange(of: scannedCode) { _, code in
                guard let code, !code.isEmpty, let onRawScan else { return }
                scannedCode = nil
                onRawScan(code)
                dismiss()
            }
            .alert(AppLanguage.text("输入二维码内容"), isPresented: $showManualEntry) {
                TextField("https://... / wxp://...", text: $manualInput)
                Button(AppLanguage.text("识别")) {
                    let trimmed = manualInput.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !trimmed.isEmpty { scannedCode = trimmed }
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
            .sheet(item: $webTargetURL) { url in
                if let workspace {
                    WeChatWebViewerSheet(initialURL: url, workspace: workspace)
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
                        Text(AppLanguage.text("请复制后在「设置 → 工具 → 小程序」中搜索或打开。"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Section {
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
}

struct QRScannerCameraPreview: UIViewControllerRepresentable {
    @Binding var torchOn: Bool
    let onDetect: (String) -> Void

    func makeUIViewController(context: Context) -> ScannerVC {
        let vc = ScannerVC()
        vc.onDetect = onDetect
        return vc
    }

    func updateUIViewController(_ uiViewController: ScannerVC, context: Context) {
        uiViewController.setTorch(torchOn)
    }

    final class ScannerVC: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
        var onDetect: ((String) -> Void)?
        private let session = AVCaptureSession()
        private var previewLayer: AVCaptureVideoPreviewLayer?

        override func viewDidLoad() {
            super.viewDidLoad()
            view.backgroundColor = .black
            guard let device = AVCaptureDevice.default(for: .video),
                  let input = try? AVCaptureDeviceInput(device: device),
                  session.canAddInput(input) else { return }
            session.addInput(input)
            let output = AVCaptureMetadataOutput()
            guard session.canAddOutput(output) else { return }
            session.addOutput(output)
            output.setMetadataObjectsDelegate(self, queue: .main)
            output.metadataObjectTypes = [.qr, .ean13, .code128]
            let layer = AVCaptureVideoPreviewLayer(session: session)
            layer.videoGravity = .resizeAspectFill
            layer.frame = view.bounds
            view.layer.addSublayer(layer)
            previewLayer = layer
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                self?.session.startRunning()
            }
        }

        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            previewLayer?.frame = view.bounds
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            if session.isRunning {
                DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                    self?.session.stopRunning()
                }
            }
        }

        func setTorch(_ on: Bool) {
            guard let device = AVCaptureDevice.default(for: .video), device.hasTorch else { return }
            try? device.lockForConfiguration()
            device.torchMode = on ? .on : .off
            device.unlockForConfiguration()
        }

        func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection) {
            guard let obj = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
                  let val = obj.stringValue, !val.isEmpty else { return }
            onDetect?(val)
        }
    }
}

struct WeChatWebViewerSheet: View {
    let initialURL: URL
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        WeChatWebViewer(
            initialURL: initialURL,
            accountID: workspace?.account,
            accountDisplayName: workspace?.accountDisplayName,
            resolver: workspace.map { ws in
                { url, reason, referer, cookie in
                    await ws.resolveWeChatWebPage(
                        url: url,
                        scene: .directChat,
                        reason: reason,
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
                        NavigationStack {
                            OfficialAccountProfileView(
                                bizUsername: username,
                                displayTitle: workspace?.inbox?.snapshot.directory?.contacts[username]?.displayName ?? username,
                                workspace: workspace,
                                store: workspace?.inbox
                            )
                            .toolbar {
                                ToolbarItem(placement: .cancellationAction) {
                                    Button(AppLanguage.text("关闭")) {
                                        if let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first,
                                           var top = scene.windows.first(where: \.isKeyWindow)?.rootViewController {
                                            while let next = top.presentedViewController { top = next }
                                            top.dismiss(animated: true)
                                        }
                                    }
                                }
                            }
                        }
                    )
                },
                onScanQRCode: { [weak workspace] in
                    await withCheckedContinuation { continuation in
                        var resolved = false
                        func finish(_ value: String?) {
                            guard !resolved else { return }
                            resolved = true
                            continuation.resume(returning: value)
                        }
                        TopSheetPresenter.present(
                            UniversalQRScannerSheet(workspace: workspace, store: workspace?.inbox) { raw in
                                finish(raw)
                            }
                            .onDisappear { finish(nil) }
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
                    if let url = URL(string: trimmed),
                       let scheme = url.scheme?.lowercased(),
                       scheme == "http" || scheme == "https" {
                        TopSheetPresenter.present(WeChatWebViewerSheet(initialURL: url, workspace: workspace))
                    } else if !trimmed.isEmpty {
                        UIPasteboard.general.string = trimmed
                    }
                }
            )
        )
    }
}

extension URL: @retroactive Identifiable {
    public var id: String { absoluteString }
}

@MainActor
struct PersonalQRCodeSheet: View {
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    @State private var payload: PersonalQrCodePayload?
    @State private var qrImage: UIImage?
    @State private var loading = false
    @State private var errorMessage: String?
    @State private var statusMessage: String?

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                Spacer()
                VStack(spacing: 16) {
                    HStack(spacing: 12) {
                        Image(systemName: "person.crop.circle.fill")
                            .font(.system(size: 40))
                            .foregroundStyle(.teal)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(workspace?.accountDisplayName ?? AppLanguage.text("小而美演示账号"))
                                .font(.headline)
                            Text(AppLanguage.text("扫一扫上面的二维码图案，加我为朋友。"))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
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
                    Button {
                        Task { await load() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(loading)
                }
            }
            .task { await load() }
        }
    }

    private func load() async {
        guard let workspace, workspace.phase == .connected else {
            qrImage = Self.makeFallbackQR(text: "https://u.wechat.com/litetalk-demo")
            return
        }
        loading = true
        errorMessage = nil
        let result = await workspace.callMobileFeature("personal_qrcode", params: ["style": 0])
        loading = false
        switch result {
        case .success(let reply):
            if let qr = reply.personalQrCode {
                if !qr.imageBase64.isEmpty,
                   let data = Data(base64Encoded: qr.imageBase64),
                   let img = UIImage(data: data) {
                    payload = qr
                    qrImage = img
                } else if let url = qr.qrcodeUrl, !url.isEmpty,
                          let img = Self.makeFallbackQR(text: url) {
                    payload = qr
                    qrImage = img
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

    private static func makeFallbackQR(text: String) -> UIImage? {
        guard let filter = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        filter.setValue(Data(text.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 8, y: 8))
        let ctx = CIContext()
        guard let cg = ctx.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}
