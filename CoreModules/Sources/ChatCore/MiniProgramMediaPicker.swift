import Foundation

#if canImport(AVFoundation) && canImport(ImageIO)
    import AVFoundation
    import ImageIO
    import UniformTypeIdentifiers
#endif

#if canImport(ImageIO) && canImport(UniformTypeIdentifiers)
enum MiniProgramImageCodec {
    struct Compression: Sendable {
        let width: Int?
        let height: Int?
        let quality: Double

        init?(_ params:[String:Any]) {
            width = params["compressedWidth"] as? Int
            height = params["compressedHeight"] as? Int
            let q = params["quality"] as? Double ?? (params["quality"] == nil ? 80 : -1)
            guard (0...100).contains(q), (params["compressedWidth"] == nil || (1...8192).contains(width ?? 0)),
                  (params["compressedHeight"] == nil || (1...8192).contains(height ?? 0)) else { return nil }
            quality = q / 100
        }

        func compress(_ data:Data) -> Data? {
            guard let src = CGImageSourceCreateWithData(data as CFData,nil),
                  let props = CGImageSourceCopyPropertiesAtIndex(src,0,nil) as? [CFString:Any],
                  let w = props[kCGImagePropertyPixelWidth] as? Int,
                  let h = props[kCGImagePropertyPixelHeight] as? Int,
                  (1...65535).contains(w), (1...65535).contains(h) else { return nil }
            let rotated = (5...8).contains(props[kCGImagePropertyOrientation] as? Int ?? 1)
            let originalWidth = rotated ? h : w, originalHeight = rotated ? w : h
            let outputWidth = width ?? max(1, Int((Double(height ?? originalHeight)*Double(originalWidth)/Double(originalHeight)).rounded()))
            let outputHeight = height ?? max(1, Int((Double(outputWidth)*Double(originalHeight)/Double(originalWidth)).rounded()))
            guard (1...8192).contains(outputWidth), (1...8192).contains(outputHeight), outputWidth*outputHeight <= 16_777_216
            else { return nil }
            let options: [CFString:Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways:true, kCGImageSourceCreateThumbnailWithTransform:true,
                kCGImageSourceThumbnailMaxPixelSize:max(outputWidth,outputHeight)
            ]
            guard let source = CGImageSourceCreateThumbnailAtIndex(src,0,options as CFDictionary),
                  let context = CGContext(data:nil,width:outputWidth,height:outputHeight,bitsPerComponent:8,bytesPerRow:0,
                      space:CGColorSpaceCreateDeviceRGB(),bitmapInfo:CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
            let rect = CGRect(x:0,y:0,width:outputWidth,height:outputHeight)
            context.setFillColor(gray:1,alpha:1)
            context.fill(rect)
            context.interpolationQuality = .high
            context.draw(source,in:rect)
            let result = NSMutableData()
            guard let image = context.makeImage(),
                  let dest = CGImageDestinationCreateWithData(result,UTType.jpeg.identifier as CFString,1,nil) else { return nil }
            CGImageDestinationAddImage(dest,image,[kCGImageDestinationLossyCompressionQuality:quality] as CFDictionary)
            guard CGImageDestinationFinalize(dest), (1...20*1024*1024).contains(result.length) else { return nil }
            return result as Data
        }
    }

    static func mime(_ data:Data) -> String? {
        guard let src = CGImageSourceCreateWithData(data as CFData,nil),
              let uti = CGImageSourceGetType(src) as String?, let type = UTType(uti), type.conforms(to:.image),
              let mime = type.preferredMIMEType, mime.hasPrefix("image/") else { return nil }
        return mime
    }
}
#endif

/// Keep source selection separate from authorization. Opening the album never
/// requires the microphone, and asking for a photo never enables movie capture.
struct MiniProgramMediaRequest: Sendable {
    enum Source: String, Sendable {
        case album = "从相册选择"
        case photo = "拍照"
        case movie = "拍视频"
    }
    let event: String
    let limit: Int
    let image: Bool
    let video: Bool
    let sources: [Source]
    let front: Bool
    let duration: TimeInterval
    let quality: Double

    init?(_ event: String, _ params: [String: Any]) {
        let kinds: [String]
        switch event {
        case "chooseImage": kinds = ["image"]
        case "chooseVideo": kinds = ["video"]
        case "chooseMedia", "chooseMultiMedia":
            guard params["mediaType"] == nil || params["mediaType"] is [String] else { return nil }
            kinds = params["mediaType"] as? [String] ?? ["image", "video"]
        default: return nil
        }
        guard !kinds.isEmpty, kinds.allSatisfy({ ["image", "video", "mix"].contains($0) }),
            params["sourceType"] == nil || params["sourceType"] is [String]
        else { return nil }
        let requested = params["sourceType"] as? [String] ?? ["album", "camera"]
        guard !requested.isEmpty, requested.allSatisfy({ $0 == "album" || $0 == "camera" }) else { return nil }
        self.event = event
        let multi = event == "chooseMedia" || event == "chooseMultiMedia"
        let maxCount = multi ? 20 : (event == "chooseVideo" ? 1 : 9)
        limit = min(maxCount, max(1, params["count"] as? Int ?? maxCount))
        image = kinds.contains("image") || kinds.contains("mix")
        video = kinds.contains("video") || kinds.contains("mix")
        var choices: [Source] = []
        if requested.contains("album") { choices.append(.album) }
        if requested.contains("camera") {
            if image { choices.append(.photo) }
            if video { choices.append(.movie) }
        }
        sources = choices
        front = params["camera"] as? String == "front"
        duration = min(
            multi ? 30 : 60,
            max(1, params["maxDuration"] as? Double ?? (multi ? 10 : 60)))
        quality = params["sizeType"] as? [String] == ["original"] ? 1 : 0.85
    }
}

#if canImport(AVFoundation) && canImport(ImageIO)
    struct MiniProgramSelectedMedia: Sendable {
        typealias Path = (wxPath: String, fileURL: URL)
        let path: Path
        let video: Bool
        let size: Int
        private(set) var width = 0
        private(set) var height = 0
        private(set) var duration: Double = 0
        private(set) var thumb: Path?
        static let batchLimit = 100 * 1024 * 1024

        func remove() {
            try? FileManager.default.removeItem(at: path.fileURL)
            if let thumb { try? FileManager.default.removeItem(at: thumb.fileURL) }
        }

        static func image(_ bytes: Data, files: MiniProgramFileSystem) -> Self? {
            guard (1...20 * 1024 * 1024).contains(bytes.count),
                let source = CGImageSourceCreateWithData(bytes as CFData, nil),
                let type = CGImageSourceGetType(source) as? String,
                [UTType.jpeg.identifier, UTType.png.identifier].contains(type),
                let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
                let width = props[kCGImagePropertyPixelWidth] as? Int,
                let height = props[kCGImagePropertyPixelHeight] as? Int,
                (1...32768).contains(width), (1...32768).contains(height),
                CGImageSourceGetStatus(source) == .statusComplete
            else { return nil }
            let path = files.makeTempPath(ext: type == UTType.png.identifier ? "png" : "jpg")
            do {
                try bytes.write(to: path.fileURL, options: .atomic)
                return Self(path: path, video: false, size: bytes.count, width: width, height: height)
            } catch { return nil }
        }

        // URL.resourceValues can retain an old size until the next run-loop
        // turn even after a file was deleted. Re-stat the regular file.
        private static func currentSize(_ url: URL) -> Int? {
            guard url.isFileURL, let attributes = try? FileManager.default.attributesOfItem(atPath: url.path),
                  attributes[.type] as? FileAttributeType == .typeRegular else { return nil }
            return (attributes[.size] as? NSNumber)?.intValue
        }

        // PHPicker's URL is valid only during its provider callback. Copy it
        // before returning, without a full-sized base64 round trip through JS.
        static func movie(_ url: URL, files: MiniProgramFileSystem, remaining: Int) -> Self? {
            guard remaining > 0, let size = currentSize(url), size > 0, size <= min(remaining, 64 * 1024 * 1024)
            else { return nil }
            let ext = url.pathExtension.lowercased()
            let path = files.makeTempPath(ext: ["mp4", "mov", "m4v"].contains(ext) ? ext : "mov")
            do {
                try FileManager.default.copyItem(at: url, to: path.fileURL)
                return Self(path: path, video: true, size: size)
            } catch {
                try? FileManager.default.removeItem(at: path.fileURL)
                return nil
            }
        }

        func inspected(files: MiniProgramFileSystem) async -> Self? {
            guard video else { return self }
            let asset = MiniProgramVideo.asset(path.fileURL)
            do {
                let length = try await asset.load(.duration).seconds
                guard length.isFinite, length > 0,
                    let track = try await asset.loadTracks(withMediaType: .video).first
                else { return nil }
                let (size, transform) = try await track.load(.naturalSize, .preferredTransform)
                let rect = CGRect(origin: .zero, size: size).applying(transform).standardized
                guard (1...32768).contains(rect.width), (1...32768).contains(rect.height) else { return nil }
                var item = self
                item.width = Int(rect.width.rounded())
                item.height = Int(rect.height.rounded())
                item.duration = length
                let generator = AVAssetImageGenerator(asset: asset)
                generator.appliesPreferredTrackTransform = true
                generator.maximumSize = CGSize(width: 640, height: 640)
                if let frame = try? await generator.image(at: .zero).image {
                    let thumb = files.makeTempPath(ext: "jpg")
                    if let output = CGImageDestinationCreateWithURL(
                        thumb.fileURL as CFURL, UTType.jpeg.identifier as CFString, 1, nil)
                    {
                        CGImageDestinationAddImage(output, frame, nil)
                        if CGImageDestinationFinalize(output) {
                            item.thumb = thumb
                        } else {
                            try? FileManager.default.removeItem(at: thumb.fileURL)
                        }
                    }
                }
                return item
            } catch { return nil }
        }

        static func payload(_ files: [Self], request: MiniProgramMediaRequest) -> [String: Any]? {
            guard !files.isEmpty, files.count <= request.limit,
                files.reduce(0, { $0 + $1.size }) <= batchLimit,
                files.allSatisfy({ item in
                    item.size > 0 && item.width > 0 && item.height > 0
                        && (item.video ? request.video && item.duration > 0 : request.image)
                        && currentSize(item.path.fileURL) == item.size
                        && (item.thumb.map { (currentSize($0.fileURL) ?? 0) > 0 } ?? true)
                })
            else { return nil }
            let info: [[String: Any]] = files.map { item in
                var object: [String: Any] = [
                    "path": item.path.wxPath, "tempFilePath": item.path.wxPath,
                    "fileType": item.video ? "video" : "image", "size": item.size, "width": item.width,
                    "height": item.height,
                ]
                if item.video {
                    object["duration"] = item.duration
                    object["thumbTempFilePath"] = item.thumb?.wxPath
                }
                return object
            }
            var result: [String: Any] = ["errMsg": "\(request.event):ok"]
            switch request.event {
            case "chooseVideo": result.merge(info[0]) { old, _ in old }
            case "chooseImage":
                result["tempFilePaths"] = files.map { $0.path.wxPath }
                result["tempFiles"] = info
            default:
                result["tempFiles"] = info
                result["type"] =
                    files.allSatisfy(\.video) ? "video" : (files.contains(where: \.video) ? "mix" : "image")
            }
            return result
        }
    }
#endif

#if canImport(PhotosUI) && canImport(UIKit) && canImport(QuickLook)
    import PhotosUI
    import UIKit
    import QuickLook
    import WebKit

    @MainActor
    final class MiniProgramMediaPicker: NSObject, PHPickerViewControllerDelegate, UIImagePickerControllerDelegate,
        UINavigationControllerDelegate, UIAdaptivePresentationControllerDelegate
    {
        typealias Item = MiniProgramSelectedMedia
        let request: MiniProgramMediaRequest
        private let files: MiniProgramFileSystem
        private var pending: CheckedContinuation<[Item]?, Never>?
        private weak var controller: UIViewController?

        init(request: MiniProgramMediaRequest, files: MiniProgramFileSystem) {
            self.request = request
            self.files = files
        }

        // A request from a webview must never present over a different account's scene.
        static func presenter(for webView: WKWebView?) -> UIViewController? {
            guard let window = webView?.window, window.windowScene?.activationState == .foregroundActive,
                var vc = window.rootViewController
            else { return nil }
            while let next = vc.presentedViewController {
                guard !next.isBeingDismissed, !next.isBeingPresented else { return nil }
                vc = next
            }
            guard let webView, webView.isDescendant(of: vc.view), !vc.isBeingDismissed else { return nil }
            return vc
        }

        static func readyPresenter(for webView: WKWebView?) async -> UIViewController? {
            // SwiftUI may still be dismissing the source/permission sheet.
            for _ in 0..<30 {
                if let vc = presenter(for: webView) { return vc }
                guard !Task.isCancelled, webView?.window != nil else { break }
                try? await Task.sleep(for: .milliseconds(30))
            }
            return nil
        }

        func present(_ source: MiniProgramMediaRequest.Source, from vc: UIViewController) async -> [Item]? {
            guard pending == nil, request.sources.contains(source), vc.view.window != nil,
                vc.presentedViewController == nil, !Task.isCancelled
            else { return nil }
            let view: UIViewController
            if source == .album {
                var config = PHPickerConfiguration()
                config.selectionLimit = request.limit
                config.filter =
                    request.image && request.video
                    ? .any(of: [.images, .videos]) : request.video ? .videos : .images
                if request.limit > 1 { config.selection = .ordered }
                let picker = PHPickerViewController(configuration: config)
                picker.delegate = self
                view = picker
            } else {
                guard UIImagePickerController.isSourceTypeAvailable(.camera) else { return nil }
                let picker = UIImagePickerController()
                let type = source == .movie ? UTType.movie.identifier : UTType.image.identifier
                guard UIImagePickerController.availableMediaTypes(for: .camera)?.contains(type) == true else {
                    return nil
                }
                picker.sourceType = .camera
                picker.mediaTypes = [type]
                if request.front && UIImagePickerController.isCameraDeviceAvailable(.front) {
                    picker.cameraDevice = .front
                }
                if source == .movie {
                    picker.cameraCaptureMode = .video
                    picker.videoMaximumDuration = request.duration
                }
                picker.delegate = self
                view = picker
            }
            controller = view
            view.presentationController?.delegate = self
            return await withCheckedContinuation { continuation in
                pending = continuation
                vc.present(view, animated: true)
                if view.presentingViewController == nil { cancel() }
            }
        }

        private func finish(_ items: [Item]?) {
            guard let continuation = pending else {
                items?.forEach { $0.remove() }
                return
            }
            pending = nil
            let view = controller
            controller = nil
            if let view, view.presentingViewController != nil, !view.isBeingDismissed {
                view.dismiss(animated: true) { continuation.resume(returning: items) }
            } else {
                continuation.resume(returning: items)
            }
        }

        func cancel() { finish(nil) }

        func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
            if presentationController.presentedViewController === controller { cancel() }
        }

        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { cancel() }

        func imagePickerController(
            _ picker: UIImagePickerController,
            didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]
        ) {
            guard picker === controller, pending != nil else { return }
            if let image = info[.originalImage] as? UIImage,
                let bytes = image.jpegData(compressionQuality: request.quality),
                let item = Item.image(bytes, files: files)
            {
                finish([item])
            } else if let url = info[.mediaURL] as? URL,
                let movie = Item.movie(url, files: files, remaining: Item.batchLimit)
            {
                Task { @MainActor in
                    guard let item = await movie.inspected(files: files) else {
                        movie.remove()
                        cancel()
                        return
                    }
                    finish([item])
                }
            } else {
                finish([])
            }
        }

        func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
            guard picker === controller, pending != nil else { return }
            guard !results.isEmpty else {
                cancel()
                return
            }
            guard results.count <= request.limit else {
                finish([])
                return
            }
            Task { @MainActor in
                var items: [Item] = []
                var remaining = Item.batchLimit
                for result in results {
                    guard pending != nil, let raw = await importItem(result.itemProvider, remaining: remaining)
                    else {
                        items.forEach { $0.remove() }
                        finish([])
                        return
                    }
                    guard raw.size <= remaining, let item = await raw.inspected(files: files) else {
                        raw.remove()
                        items.forEach { $0.remove() }
                        finish([])
                        return
                    }
                    remaining -= item.size
                    items.append(item)
                }
                finish(items)
            }
        }

        private func importItem(_ provider: NSItemProvider, remaining: Int) async -> Item? {
            let fs = files
            if request.video && provider.hasItemConformingToTypeIdentifier(UTType.movie.identifier) {
                return await withCheckedContinuation { waiter in
                    provider.loadFileRepresentation(forTypeIdentifier: UTType.movie.identifier) { url, _ in
                        waiter.resume(returning: url.flatMap { Item.movie($0, files: fs, remaining: remaining) })
                    }
                }
            }
            let quality = request.quality
            guard request.image, provider.canLoadObject(ofClass: UIImage.self) else { return nil }
            return await withCheckedContinuation { waiter in
                provider.loadObject(ofClass: UIImage.self) { object, _ in
                    guard let data = (object as? UIImage)?.jpegData(compressionQuality: quality),
                        data.count <= remaining
                    else {
                        waiter.resume(returning: nil)
                        return
                    }
                    waiter.resume(returning: Item.image(data, files: fs))
                }
            }
        }
    }

    @MainActor
    final class MiniProgramDocumentPanel: NSObject, QLPreviewControllerDataSource, QLPreviewControllerDelegate,
        UIAdaptivePresentationControllerDelegate
    {
        private final class Document: NSObject, QLPreviewItem {
            var previewItemURL: URL?
        }
        private let item = Document()
        private weak var view: UIViewController?
        private var completion: ((Bool) -> Void)?
        private var didClose: (() -> Void)?

        func present(
            data: Data, type: String, sharing: Bool, from presenter: UIViewController,
            closed: @escaping () -> Void, result: @escaping (Bool) -> Void
        ) {
            guard !data.isEmpty, data.count <= 64 * 1024 * 1024,
                presenter.view.window != nil, presenter.presentedViewController == nil
            else {
                closed()
                result(false)
                return
            }
            completion = result
            didClose = closed
            let controller: UIViewController
            if sharing {
                guard let decoded = MiniProgramImageCrop.decode(data) else {
                    close()
                    return
                }
                let activity = UIActivityViewController(activityItems: [UIImage(cgImage:decoded)], applicationActivities: nil)
                activity.completionWithItemsHandler = { [weak self] _, sent, _, error in
                    Task { @MainActor in self?.close(sent && error == nil) }
                }
                activity.popoverPresentationController?.sourceView = presenter.view
                activity.popoverPresentationController?.sourceRect = CGRect(
                    x: presenter.view.bounds.midX, y: presenter.view.bounds.midY, width: 1, height: 1)
                controller = activity
            } else {
                let ext = type.lowercased()
                guard
                    ["doc", "docx", "xls", "xlsx", "ppt", "pptx", "pdf", "txt", "csv", "png", "jpg", "jpeg"]
                        .contains(ext)
                else {
                    close()
                    return
                }
                let file = FileManager.default.temporaryDirectory.appendingPathComponent(
                    "wx_doc_\(UUID().uuidString)"
                ).appendingPathExtension(ext)
                item.previewItemURL = file
                guard (try? data.write(to: file, options: [.atomic, .completeFileProtection])) != nil,
                    QLPreviewController.canPreview(file as NSURL)
                else {
                    close()
                    return
                }
                let preview = QLPreviewController()
                preview.delegate = self
                preview.dataSource = self
                controller = preview
            }
            view = controller
            controller.presentationController?.delegate = self
            presenter.present(controller, animated: true) { [weak self] in
                guard let self, !sharing, self.view?.presentingViewController != nil else { return }
                let finish = self.completion
                self.completion = nil
                finish?(true)
            }
            if controller.presentingViewController == nil { close() }
        }

        func cancel() {
            view?.dismiss(animated: false)
            close()
        }

        private func close(_ success: Bool = false) {
            let finish = completion
            let clear = didClose
            completion = nil
            didClose = nil
            if let url = item.previewItemURL { try? FileManager.default.removeItem(at: url) }
            item.previewItemURL = nil
            view = nil
            clear?()
            finish?(success)
        }

        func numberOfPreviewItems(in controller: QLPreviewController) -> Int { item.previewItemURL == nil ? 0 : 1 }
        func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> QLPreviewItem {
            item
        }
        nonisolated func previewControllerDidDismiss(_ controller: QLPreviewController) {
            Task { @MainActor [weak self] in self?.close() }
        }
        func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
            if presentationController.presentedViewController is QLPreviewController { close() }
        }
    }
#endif
