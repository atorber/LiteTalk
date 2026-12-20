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

private enum ShareExtensionStorage {
    static let appGroupID = "group.dev.agentwechat.xiaomei"
    static let sharePayloadFilename = "pending_share_payload.json"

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

    static func persistAndBuildURL(mode: String, title: String, text: String, urlString: String, imageData: Data?) -> URL? {
        var imagePath: String?
        if let imageData, !imageData.isEmpty {
            let fileURL = sharedContainerURL.appendingPathComponent("share_image_\(Int(Date().timeIntervalSince1970)).jpg")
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
        view.backgroundColor = .systemBackground
        let rootView = ShareComposerRootView(
            loadContent: { [weak self] in
                await self?.extractSharedContent() ?? ("", "", "", nil)
            },
            onSubmit: { [weak self] mode, title, text, urlString, imageData in
                self?.finishAndOpenHost(mode: mode, title: title, text: text, urlString: urlString, imageData: imageData)
            },
            onCancel: { [weak self] in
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
                    if let raw = try? await provider.loadItem(forTypeIdentifier: UTType.image.identifier) {
                        if let img = raw as? UIImage {
                            imageData = img.jpegData(compressionQuality: 0.85)
                        } else if let url = raw as? URL, let data = try? Data(contentsOf: url) {
                            imageData = data
                        } else if let data = raw as? Data {
                            imageData = data
                        }
                    }
                }
            }
        }
        return (title, text, urlString, imageData)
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
                    if let imageData, let img = UIImage(data: imageData) {
                        Image(uiImage: img)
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
                loaded = true
            }
        }
    }
}
