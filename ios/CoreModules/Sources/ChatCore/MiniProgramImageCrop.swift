import Foundation
import CoreImage
import ImageIO
import UniformTypeIdentifiers

/// The library forwards both the original cropScale and its numeric pair.
struct MiniProgramImageCrop: Sendable {
    let width: Int
    let height: Int
    let source: String
    var ratio: CGFloat { CGFloat(width) / CGFloat(height) }

    init?(_ params: [String: Any]) {
        guard let source = params["src"] as? String, !source.isEmpty, source.utf8.count <= 4096,
            source.hasPrefix("wxfile://") || !source.contains(":"),
            !source.hasPrefix("//"), !source.contains("\\"), !source.contains("\0"),
            !source.split(separator: "/").contains("..")
        else { return nil }
        let requested = (params["cropScale"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        if params["cropScale"] != nil, requested == nil { return nil }
        func number(_ key: String) -> Int? {
            guard let value = params[key] as? NSNumber, CFGetTypeID(value) != CFBooleanGetTypeID() else { return nil }
            return value as? Int
        }
        let scale: String
        if params["width"] != nil || params["height"] != nil {
            guard let w = number("width"), let h = number("height") else { return nil }
            scale = "\(w):\(h)"
            if let requested, !requested.isEmpty, requested != scale { return nil }
        } else {
            scale = requested ?? "1:1"
        }
        guard ["16:9", "9:16", "4:3", "3:4", "5:4", "4:5", "1:1"].contains(scale),
            let w = Int(scale.prefix(while: { $0 != ":" })), let h = Int(scale.drop(while: { $0 != ":" }).dropFirst())
        else { return nil }
        width = w
        height = h
        self.source = source
    }

    /// Apply EXIF rotation once. The displayed image and the returned crop use
    /// exactly the same coordinate space; no source metadata is exported.
    static func decode(_ bytes: Data) -> CGImage? {
        guard (1...20 * 1024 * 1024).contains(bytes.count), let src = CGImageSourceCreateWithData(bytes as CFData, nil),
            let info = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any],
            let w = info[kCGImagePropertyPixelWidth] as? Int, let h = info[kCGImagePropertyPixelHeight] as? Int,
            (1...32768).contains(w), (1...32768).contains(h), w * h <= 80_000_000
        else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: min(4096, max(w, h)),
        ]
        return CGImageSourceCreateThumbnailAtIndex(src, 0, options as CFDictionary)
    }

    enum Adjustment: Sendable { case turn, mirror, mono }
    static func adjust(_ image: CGImage, _ effect: Adjustment) -> CGImage? {
        var input = CIImage(cgImage: image)
        switch effect {
        case .turn: input = input.oriented(.right)
        case .mirror: input = input.oriented(.upMirrored)
        case .mono: input = input.applyingFilter("CIPhotoEffectMono")
        }
        return CIContext(options: [.cacheIntermediates: false]).createCGImage(input, from: input.extent)
    }

    func render(_ image: CGImage, visible: CGRect, free:Bool = false) -> Data? {
        guard visible.width > 0, visible.height > 0,
            [visible.minX, visible.minY, visible.maxX, visible.maxY].allSatisfy(\.isFinite)
        else { return nil }
        let bounds = CGRect(x: 0, y: 0, width: image.width, height: image.height)
        let area = visible.intersection(bounds)
        guard !area.isNull, !area.isEmpty else { return nil }
        let rect: CGRect
        if free {
            rect = area.integral.intersection(bounds)
        } else {
            let units = floor(min(area.width / CGFloat(width), area.height / CGFloat(height)))
            guard units >= 1 else { return nil }
            let w = units * CGFloat(width)
            let h = units * CGFloat(height)
            rect = CGRect(x: round(area.midX - w / 2), y: round(area.midY - h / 2), width: w, height: h)
        }
        guard bounds.contains(rect), let selected = image.cropping(to: rect) else { return nil }
        let result = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(result, UTType.jpeg.identifier as CFString, 1, nil) else {
            return nil
        }
        CGImageDestinationAddImage(dest, selected, [kCGImageDestinationLossyCompressionQuality: 0.94] as CFDictionary)
        guard CGImageDestinationFinalize(dest), (1...20 * 1024 * 1024).contains(result.length) else { return nil }
        return result as Data
    }
}

#if os(iOS)
import UIKit

/// The host owns the buttons. A page can suggest the aspect ratio but cannot
/// accept a crop, inspect the picker, or turn a dismissal into a success.
@MainActor
final class MiniProgramCropPanel: UIViewController, UIScrollViewDelegate {
    private let imageView = UIImageView()
    private let viewport = UIScrollView()
    private let cancelButton = UIButton(type: .system)
    private let confirmButton = UIButton(type: .system)
    private let hint = UILabel()
    private var ratio: CGFloat
    private let original: CGImage
    private let editingImage: Bool
    private var square = false
    private let tools = UIStackView()
    private var adjusting = false
    private let pen = UIButton(type:.system)
    private var strokes = [CAShapeLayer]()
    private var path: UIBezierPath?
    private var pointCount = 0
    private var drawing = false {
        didSet {
            pen.tintColor = drawing ? .systemOrange : .white
            imageView.isUserInteractionEnabled = drawing
            viewport.isScrollEnabled = !drawing
        }
    }
    private(set) var output: CGImage?
    private var reply: CheckedContinuation<CGRect?, Never>?
    private var lastSize = CGSize.zero

    init(image: CGImage, crop: MiniProgramImageCrop, editing:Bool = false) {
        original = image
        editingImage = editing
        ratio = editing ? CGFloat(image.width)/CGFloat(image.height) : crop.ratio
        super.init(nibName: nil, bundle: nil)
        imageView.image = UIImage(cgImage: image)
        imageView.frame = CGRect(x: 0, y: 0, width: image.width, height: image.height)
        modalPresentationStyle = .fullScreen
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    func choose(from host: UIViewController) async -> CGRect? {
        guard reply == nil, host.view.window != nil, host.presentedViewController == nil, !Task.isCancelled else {
            return nil
        }
        return await withCheckedContinuation { callback in
            reply = callback
            host.present(self, animated: true)
            if presentingViewController == nil { cancel() }
        }
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        viewport.delegate = self
        viewport.contentInsetAdjustmentBehavior = .never
        viewport.clipsToBounds = true
        viewport.bounces = false
        viewport.bouncesZoom = false
        viewport.showsHorizontalScrollIndicator = false
        viewport.showsVerticalScrollIndicator = false
        viewport.layer.borderWidth = 1
        viewport.layer.borderColor = UIColor.white.withAlphaComponent(0.6).cgColor
        viewport.addSubview(imageView)
        view.addSubview(viewport)
        for button in [cancelButton, confirmButton] {
            button.titleLabel?.font = .preferredFont(forTextStyle: .headline)
            button.layer.cornerRadius = 9
            button.setTitleColor(.white, for: .normal)
            view.addSubview(button)
        }
        cancelButton.setTitle("取消", for: .normal)
        cancelButton.addAction(UIAction { [weak self] _ in self?.cancel() }, for: .touchUpInside)
        confirmButton.setTitle("完成", for: .normal)
        confirmButton.backgroundColor = .systemGreen
        confirmButton.addAction(
            UIAction { [weak self] _ in
                guard let self, !self.adjusting,!self.viewport.isZooming, !self.viewport.isDragging else { return }
                self.output = self.flattened()
                guard self.output != nil else { return }
                self.finish(self.viewport.convert(self.viewport.bounds, to: self.imageView))
            }, for: .touchUpInside)
        hint.text = "拖动或双指缩放图片"
        hint.textAlignment = .center
        hint.font = .preferredFont(forTextStyle: .subheadline)
        hint.textColor = .lightGray
        view.addSubview(hint)
        if editingImage { buildTools() }
    }

    private func buildTools() {
        tools.axis = .horizontal
        tools.distribution = .fillEqually
        let actions: [(String, String, () -> Void)] = [
            ("rotate.right", "顺时针旋转", { [weak self] in self?.adjust(.turn) }),
            ("arrow.left.and.right", "水平翻转", { [weak self] in self?.adjust(.mirror) }),
            ("circle.lefthalf.filled", "黑白", { [weak self] in self?.adjust(.mono) }),
            (
                "crop", "切换方形裁剪",
                { [weak self] in
                    guard let self, let image = self.imageView.image?.cgImage else { return }
                    self.square.toggle()
                    self.resetZoom(image)
                }
            ),
            ("pencil.tip", "涂画", { [weak self] in self?.drawing.toggle() }),
            (
                "arrow.uturn.backward", "撤销画笔",
                { [weak self] in
                    self?.strokes.popLast()?.removeFromSuperlayer()
                    self?.path = nil
                }
            ),
            (
                "arrow.counterclockwise", "还原原图",
                { [weak self] in
                    guard let self else { return }
                    self.square = false
                    self.replace(self.original)
                }
            ),
        ]
        for (symbol, title, action) in actions {
            let button = symbol == "pencil.tip" ? pen : UIButton(type: .system)
            button.setImage(UIImage(systemName: symbol), for: .normal)
            button.accessibilityLabel = title
            button.tintColor = .white
            button.addAction(UIAction { _ in action() }, for: .touchUpInside)
            tools.addArrangedSubview(button)
        }
        let gesture = UIPanGestureRecognizer(target: self, action: #selector(draw(_:)))
        gesture.maximumNumberOfTouches = 1
        imageView.addGestureRecognizer(gesture)
        view.addSubview(tools)
    }

    @objc private func draw(_ gesture: UIPanGestureRecognizer) {
        guard drawing, !adjusting, pointCount < 20_000 else { return }
        let pos = gesture.location(in: imageView)
        guard imageView.bounds.contains(pos) else { return }
        if gesture.state == .began {
            guard strokes.count < 128 else { return }
            let stroke = CAShapeLayer()
            stroke.frame = imageView.bounds
            stroke.strokeColor = UIColor.systemRed.cgColor
            stroke.fillColor = nil
            stroke.lineWidth = 4 / max(0.001, viewport.zoomScale)
            stroke.lineCap = .round
            stroke.lineJoin = .round
            imageView.layer.addSublayer(stroke)
            strokes.append(stroke)
            path = UIBezierPath()
            path?.move(to: pos)
        } else if gesture.state == .changed, let path {
            pointCount += 1
            path.addLine(to: pos)
            strokes.last?.path = path.cgPath
        } else {
            path = nil
        }
    }

    private func flattened() -> CGImage? {
        guard let image = imageView.image else { return nil }
        if strokes.isEmpty { return image.cgImage }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let bounds = imageView.bounds
        return UIGraphicsImageRenderer(size: bounds.size, format: format).image { renderer in
            image.draw(in: bounds)
            for stroke in strokes { stroke.render(in: renderer.cgContext) }
        }.cgImage
    }

    private func resetZoom(_ image: CGImage) {
        drawing = false
        viewport.minimumZoomScale = min(1, viewport.minimumZoomScale)
        viewport.maximumZoomScale = max(1, viewport.maximumZoomScale)
        viewport.zoomScale = 1
        imageView.frame = CGRect(x: 0, y: 0, width: image.width, height: image.height)
        ratio = square ? 1 : CGFloat(image.width) / CGFloat(image.height)
        lastSize = .zero
        view.setNeedsLayout()
    }

    private func replace(_ image: CGImage) {
        for stroke in strokes { stroke.removeFromSuperlayer() }
        strokes.removeAll()
        pointCount = 0
        path = nil
        imageView.image = UIImage(cgImage: image)
        resetZoom(image)
    }

    private func adjust(_ effect: MiniProgramImageCrop.Adjustment) {
        guard !adjusting, let image = flattened() else { return }
        adjusting = true
        drawing = false
        tools.isUserInteractionEnabled = false
        confirmButton.isEnabled = false
        Task { @MainActor [weak self] in
            let result = await Task.detached(priority: .userInitiated) {
                MiniProgramImageCrop.adjust(image, effect)
            }.value
            guard let self, self.reply != nil else { return }
            if let result { self.replace(result) }
            self.adjusting = false
            self.tools.isUserInteractionEnabled = true
            self.confirmButton.isEnabled = true
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        let bounds = view.safeAreaLayoutGuide.layoutFrame.insetBy(dx: 16, dy: 8)
        let extra: CGFloat = editingImage ? 48 : 0
        guard bounds.width > 0, bounds.height > 104 + extra else { return }
        let space = bounds.height - 100 - extra
        if editingImage { tools.frame = CGRect(x: bounds.minX, y: bounds.maxY - 144, width: bounds.width, height: 46) }
        let width = min(bounds.width, space * ratio)
        let height = width / ratio
        let frame = CGRect(
            x: bounds.midX - width / 2, y: bounds.minY + (space - height) / 2, width: width, height: height)
        viewport.frame = frame
        hint.frame = CGRect(x: bounds.minX, y: bounds.maxY - 92, width: bounds.width, height: 36)
        cancelButton.frame = CGRect(x: bounds.minX, y: bounds.maxY - 48, width: 80, height: 46)
        confirmButton.frame = CGRect(x: bounds.maxX - 86, y: bounds.maxY - 48, width: 86, height: 46)
        guard lastSize != frame.size else { return }
        lastSize = frame.size
        let size = imageView.bounds.size
        let scale = max(width / size.width, height / size.height)
        viewport.maximumZoomScale = max(1, scale * 8)
        viewport.minimumZoomScale = scale
        viewport.zoomScale = scale
        viewport.contentSize = imageView.frame.size
        viewport.contentOffset = CGPoint(
            x: max(0, (viewport.contentSize.width - width) / 2),
            y: max(0, (viewport.contentSize.height - height) / 2))
    }

    func viewForZooming(in scrollView: UIScrollView) -> UIView? { imageView }

    func cancel() { finish(nil) }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if reply != nil { cancel() }
    }

    private func finish(_ selected: CGRect?) {
        guard let callback = reply else { return }
        reply = nil
        if presentingViewController != nil, !isBeingDismissed {
            dismiss(animated: true) { callback.resume(returning: selected) }
        } else {
            callback.resume(returning: selected)
        }
    }
}
#endif
