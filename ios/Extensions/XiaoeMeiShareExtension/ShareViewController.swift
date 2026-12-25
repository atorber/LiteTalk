import ImageIO
import SwiftUI
import UIKit
import UniformTypeIdentifiers

private struct ShareIntakeDraft: Codable {
    var mode: String?
    var title: String?
    var text: String?
    var urlString: String?
    var imagePath: String?
}

private enum ShareImageDownsampler {
    static let maxExportPixelSize = 2048
    static let maxPreviewPixelSize = 640
    static let maxInputBytes = 40 * 1024 * 1024

    static func downsampledJPEGData(
        from url: URL,
        maxPixelSize: Int = maxExportPixelSize,
        quality: CGFloat = 0.82
    ) -> Data? {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = (attrs[.size] as? NSNumber)?.intValue,
              size > 0, size <= maxInputBytes,
              let source = CGImageSourceCreateWithURL(
                  url as CFURL,
                  [kCGImageSourceShouldCache: false] as CFDictionary
              ) else {
            return nil
        }
        return encodeDownsampledJPEG(from: source, maxPixelSize: maxPixelSize, quality: quality)
    }

    static func downsampledJPEGData(
        from data: Data,
        maxPixelSize: Int = maxExportPixelSize,
        quality: CGFloat = 0.82
    ) -> Data? {
        guard !data.isEmpty, data.count <= maxInputBytes,
              let source = CGImageSourceCreateWithData(
                  data as CFData,
                  [kCGImageSourceShouldCache: false] as CFDictionary
              ) else {
            return nil
        }
        return encodeDownsampledJPEG(from: source, maxPixelSize: maxPixelSize, quality: quality)
    }

    static let maxInMemoryBitmapPixels: CGFloat = 36_000_000

    static func downsampledJPEGData(
        from image: UIImage,
        maxPixelSize: Int = maxExportPixelSize,
        quality: CGFloat = 0.82
    ) -> Data? {
        autoreleasepool {
            let pixelW = image.size.width * image.scale
            let pixelH = image.size.height * image.scale
            let longest = max(pixelW, pixelH)
            guard longest > 0, pixelW * pixelH <= maxInMemoryBitmapPixels else { return nil }
            if longest <= CGFloat(maxPixelSize) {
                return image.jpegData(compressionQuality: quality)
            }
            let ratio = CGFloat(maxPixelSize) / longest
            let targetW = max(1, Int(floor(pixelW * ratio)))
            let targetH = max(1, Int(floor(pixelH * ratio)))
            if image.imageOrientation == .up, let cg = image.cgImage {
                let colorSpace = CGColorSpaceCreateDeviceRGB()
                let bitmapInfo = CGImageAlphaInfo.noneSkipLast.rawValue
                if let ctx = CGContext(
                    data: nil,
                    width: targetW,
                    height: targetH,
                    bitsPerComponent: 8,
                    bytesPerRow: 0,
                    space: colorSpace,
                    bitmapInfo: bitmapInfo
                ) {
                    ctx.interpolationQuality = .medium
                    ctx.draw(cg, in: CGRect(x: 0, y: 0, width: targetW, height: targetH))
                    if let scaledCG = ctx.makeImage() {
                        let mutableData = NSMutableData()
                        if let dest = CGImageDestinationCreateWithData(
                            mutableData as CFMutableData,
                            UTType.jpeg.identifier as CFString,
                            1,
                            nil
                        ) {
                            let props: [CFString: Any] = [
                                kCGImageDestinationLossyCompressionQuality: max(0.3, min(1.0, quality)),
                            ]
                            CGImageDestinationAddImage(dest, scaledCG, props as CFDictionary)
                            if CGImageDestinationFinalize(dest) {
                                return mutableData as Data
                            }
                        }
                    }
                }
            }
            let targetSize = CGSize(width: CGFloat(targetW), height: CGFloat(targetH))
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            let rendered = UIGraphicsImageRenderer(size: targetSize, format: format).image { _ in
                image.draw(in: CGRect(origin: .zero, size: targetSize))
            }
            return rendered.jpegData(compressionQuality: quality)
        }
    }

    static func downsampledUIImage(from data: Data, maxPixelSize: Int = maxPreviewPixelSize) -> UIImage? {
        guard !data.isEmpty,
              let source = CGImageSourceCreateWithData(
                  data as CFData,
                  [kCGImageSourceShouldCache: false] as CFDictionary
              ),
              let cgImage = createThumbnail(from: source, maxPixelSize: maxPixelSize) else {
            return nil
        }
        return UIImage(cgImage: cgImage)
    }

    private static func createThumbnail(from source: CGImageSource, maxPixelSize: Int) -> CGImage? {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceShouldCache: false,
            kCGImageSourceThumbnailMaxPixelSize: max(64, maxPixelSize),
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    private static func encodeDownsampledJPEG(
        from source: CGImageSource,
        maxPixelSize: Int,
        quality: CGFloat
    ) -> Data? {
        autoreleasepool {
            guard let cgImage = createThumbnail(from: source, maxPixelSize: maxPixelSize) else {
                return nil
            }
            let mutableData = NSMutableData()
            guard let dest = CGImageDestinationCreateWithData(
                mutableData as CFMutableData,
                UTType.jpeg.identifier as CFString,
                1,
                nil
            ) else {
                return nil
            }
            let props: [CFString: Any] = [
                kCGImageDestinationLossyCompressionQuality: max(0.3, min(1.0, quality)),
            ]
            CGImageDestinationAddImage(dest, cgImage, props as CFDictionary)
            guard CGImageDestinationFinalize(dest) else { return nil }
            return mutableData as Data
        }
    }
}

private enum ShareExtensionStorage {
    static let appGroupID = "group.dev.agentwechat.xiaomei"
    static let sharePayloadFilename = "pending_share_payload.json"
    static let shareImagePrefix = "share_image_"

    static var sharedContainerURL: URL {
        if let groupURL = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroupID) {
            return groupURL
        }
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        let fallback = base.appendingPathComponent("XiaoeMeiSharedBridge", isDirectory: true)
        try? FileManager.default.createDirectory(at: fallback, withIntermediateDirectories: true)
        return fallback
    }

    static func cleanupSharedImages(keeping keepPath: String? = nil, maxAge: TimeInterval = 0) {
        let fm = FileManager.default
        let dir = sharedContainerURL
        let keepStandardized = keepPath.map { URL(fileURLWithPath: $0).standardizedFileURL.path }
        let now = Date()
        guard let entries = try? fm.contentsOfDirectory(
            at: dir,
            includingPropertiesForKeys: [.contentModificationDateKey, .isRegularFileKey],
            options: [.skipsHiddenFiles]
        ) else {
            return
        }
        for url in entries {
            let name = url.lastPathComponent
            guard name.hasPrefix(shareImagePrefix), name.hasSuffix(".jpg") else { continue }
            if let keepStandardized, url.standardizedFileURL.path == keepStandardized {
                continue
            }
            if maxAge > 0,
               let modDate = (try? url.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate,
               now.timeIntervalSince(modDate) < maxAge {
                continue
            }
            try? fm.removeItem(at: url)
        }
    }

    static func persistAndBuildURL(mode: String, title: String, text: String, urlString: String, imageData: Data?) -> URL? {
        var imagePath: String?
        if let imageData, !imageData.isEmpty {
            let token = UUID().uuidString.prefix(8)
            let fileURL = sharedContainerURL.appendingPathComponent(
                "\(shareImagePrefix)\(Int(Date().timeIntervalSince1970))_\(token).jpg"
            )
            if (try? imageData.write(to: fileURL, options: .atomic)) != nil {
                imagePath = fileURL.path
            }
        }
        let payload = ShareIntakeDraft(
            mode: mode,
            title: title.isEmpty ? nil : title,
            text: text.isEmpty ? nil : text,
            urlString: urlString.isEmpty ? nil : urlString,
            imagePath: imagePath
        )
        let payloadURL = sharedContainerURL.appendingPathComponent(sharePayloadFilename)
        if let encoded = try? JSONEncoder().encode(payload) {
            try? encoded.write(to: payloadURL, options: .atomic)
        }
        // Remove any superseded shared temporary images in the App Group container.
        cleanupSharedImages(keeping: imagePath, maxAge: 0)

        let summary = [title, text, urlString]
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
            .joined(separator: "\n")
        if !summary.isEmpty {
            UIPasteboard.general.string = summary
        }

        var components = URLComponents()
        components.scheme = "xiaomei"
        components.host = "share"
        var items = [URLQueryItem(name: "mode", value: mode)]
        if !title.isEmpty { items.append(URLQueryItem(name: "title", value: String(title.prefix(200)))) }
        if !text.isEmpty { items.append(URLQueryItem(name: "text", value: String(text.prefix(400)))) }
        if !urlString.isEmpty { items.append(URLQueryItem(name: "url", value: String(urlString.prefix(500)))) }
        if let imagePath { items.append(URLQueryItem(name: "imagePath", value: imagePath)) }
        components.queryItems = items
        return components.url
    }
}

@objc(ShareViewController)
final class ShareViewController: UIViewController {
    private var hostingController: UIHostingController<ShareComposerRootView>?

    override func viewDidLoad() {
        super.viewDidLoad()
        ShareExtensionStorage.cleanupSharedImages(maxAge: 3600)
        view.backgroundColor = .systemBackground
        let rootView = ShareComposerRootView(
            loadContent: { [weak self] in
                await self?.extractSharedContent() ?? ("", "", "", nil)
            },
            onSubmit: { [weak self] mode, title, text, urlString, imageData in
                self?.finishAndOpenHost(mode: mode, title: title, text: text, urlString: urlString, imageData: imageData)
            },
            onCancel: { [weak self] in
                ShareExtensionStorage.cleanupSharedImages(maxAge: 3600)
                self?.extensionContext?.cancelRequest(withError: NSError(domain: "XiaoeMeiShareExtension", code: 0))
            }
        )
        let host = UIHostingController(rootView: rootView)
        addChild(host)
        host.view.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(host.view)
        NSLayoutConstraint.activate([
            host.view.topAnchor.constraint(equalTo: view.topAnchor),
            host.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            host.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            host.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
        ])
        host.didMove(toParent: self)
        self.hostingController = host
    }

    private func extractSharedContent() async -> (title: String, text: String, url: String, image: Data?) {
        guard let items = extensionContext?.inputItems as? [NSExtensionItem] else {
            return ("", "", "", nil)
        }
        var title = ""
        var text = ""
        var urlString = ""
        var imageData: Data?

        for item in items {
            if title.isEmpty, let t = item.attributedTitle?.string, !t.isEmpty {
                title = t
            }
            if text.isEmpty, let c = item.attributedContentText?.string, !c.isEmpty {
                text = c
            }
            for provider in item.attachments ?? [] {
                if urlString.isEmpty, provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
                    if let url = try? await provider.loadItem(forTypeIdentifier: UTType.url.identifier) as? URL {
                        urlString = url.absoluteString
                    }
                }
                if text.isEmpty, provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier) {
                    if let s = try? await provider.loadItem(forTypeIdentifier: UTType.plainText.identifier) as? String {
                        text = s
                    }
                }
                if imageData == nil, provider.hasItemConformingToTypeIdentifier(UTType.image.identifier) {
                    imageData = await Self.extractDownsampledImage(from: provider)
                }
            }
        }
        return (title, text, urlString, imageData)
    }

    private nonisolated static func extractDownsampledImage(from provider: NSItemProvider) async -> Data? {
        final class OnceBox: @unchecked Sendable {
            private let lock = NSLock()
            private var cont: CheckedContinuation<Data?, Never>?
            init(_ cont: CheckedContinuation<Data?, Never>) { self.cont = cont }
            func resume(_ value: Data?) {
                lock.lock()
                let pending = cont
                cont = nil
                lock.unlock()
                pending?.resume(returning: value)
            }
            deinit { resume(nil) }
        }

        // Prefer disk-backed file representation first so ImageIO subsamples directly
        // from disk without decoding a 48MP bitmap into the 120 MB Share Extension limit.
        let fromFile: Data? = await withCheckedContinuation { cont in
            let box = OnceBox(cont)
            _ = provider.loadFileRepresentation(forTypeIdentifier: UTType.image.identifier) { url, _ in
                guard let url else {
                    box.resume(nil)
                    return
                }
                let downsampled = ShareImageDownsampler.downsampledJPEGData(from: url)
                box.resume(downsampled)
            }
        }
        if let fromFile {
            return fromFile
        }

        let fromDataRep: Data? = await withCheckedContinuation { cont in
            let box = OnceBox(cont)
            _ = provider.loadDataRepresentation(forTypeIdentifier: UTType.image.identifier) { data, _ in
                guard let data else {
                    box.resume(nil)
                    return
                }
                box.resume(ShareImageDownsampler.downsampledJPEGData(from: data))
            }
        }
        if let fromDataRep {
            return fromDataRep
        }

        if let raw = try? await provider.loadItem(forTypeIdentifier: UTType.image.identifier) {
            if let url = raw as? URL {
                return ShareImageDownsampler.downsampledJPEGData(from: url)
            } else if let data = raw as? Data {
                return ShareImageDownsampler.downsampledJPEGData(from: data)
            } else if let img = raw as? UIImage {
                return ShareImageDownsampler.downsampledJPEGData(from: img)
            }
        }
        return nil
    }

    private func finishAndOpenHost(mode: String, title: String, text: String, urlString: String, imageData: Data?) {
        if let deepLink = ShareExtensionStorage.persistAndBuildURL(
            mode: mode,
            title: title,
            text: text,
            urlString: urlString,
            imageData: imageData
        ) {
            openURLViaResponderChain(deepLink)
        }
        extensionContext?.completeRequest(returningItems: [], completionHandler: nil)
    }

    private func openURLViaResponderChain(_ url: URL) {
        let selector = sel_registerName("openURL:")
        var responder: UIResponder? = self
        while let current = responder {
            if current.responds(to: selector) {
                _ = current.perform(selector, with: url)
                return
            }
            responder = current.next
        }
    }
}

private struct ShareComposerRootView: View {
    let loadContent: () async -> (title: String, text: String, url: String, image: Data?)
    let onSubmit: (_ mode: String, _ title: String, _ text: String, _ url: String, _ image: Data?) -> Void
    let onCancel: () -> Void

    @State private var title = ""
    @State private var text = ""
    @State private var urlString = ""
    @State private var imageData: Data?
    @State private var previewImage: UIImage?
    @State private var selectedMode = "friend"
    @State private var loaded = false

    private let modes: [(id: String, label: String, icon: String)] = [
        ("friend", "发送给好友", "paperplane.fill"),
        ("note", "存为云端笔记", "note.text.badge.plus"),
        ("moments", "分享到朋友圈", "camera.aperture"),
    ]

    var body: some View {
        NavigationStack {
            List {
                Section("分享内容预览") {
                    if let previewImage {
                        Image(uiImage: previewImage)
                            .resizable()
                            .scaledToFit()
                            .frame(maxHeight: 160)
                            .clipShape(RoundedRectangle(cornerRadius: 10))
                    }
                    if !urlString.isEmpty {
                        Label(urlString, systemImage: "link")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    }
                    TextField("补充说明或标题", text: $text, axis: .vertical)
                        .lineLimit(2...6)
                }

                Section("选择目标") {
                    ForEach(modes, id: \.id) { item in
                        Button {
                            selectedMode = item.id
                        } label: {
                            HStack {
                                Label(item.label, systemImage: item.icon)
                                Spacer()
                                if selectedMode == item.id {
                                    Image(systemName: "checkmark.circle.fill")
                                        .foregroundStyle(Color.green)
                                }
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .navigationTitle("分享到小而美")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消", action: onCancel)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("下一步") {
                        onSubmit(selectedMode, title, text, urlString, imageData)
                    }
                    .fontWeight(.semibold)
                    .disabled(!loaded)
                }
            }
            .task {
                guard !loaded else { return }
                let fetched = await loadContent()
                title = fetched.title
                text = fetched.text
                urlString = fetched.url
                imageData = fetched.image
                if let data = fetched.image {
                    previewImage = ShareImageDownsampler.downsampledUIImage(from: data)
                }
                loaded = true
            }
        }
    }
}
