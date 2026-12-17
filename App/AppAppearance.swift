import Foundation
import LocalAuthentication
import Observation
#if os(iOS)
import PhotosUI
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

            Section(header: Text(AppLanguage.text("关怀与字体模式"))) {
                Toggle(AppLanguage.text("关怀模式（超大字体与高对比）"), isOn: Binding(
                    get: { CareModePreferences.shared.careModeEnabled },
                    set: { CareModePreferences.shared.careModeEnabled = $0 }
                ))
                if !CareModePreferences.shared.careModeEnabled {
                    Picker(AppLanguage.text("字体大小"), selection: Binding(
                        get: { CareModePreferences.shared.fontScale },
                        set: { CareModePreferences.shared.fontScale = $0 }
                    )) {
                        ForEach(AppFontScale.allCases) { scale in
                            Text(scale.title).tag(scale)
                        }
                    }
                }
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
    case standard, large, extraLarge
    var id: Self { self }

    var title: String {
        switch self {
        case .standard: return AppLanguage.text("标准")
        case .large: return AppLanguage.text("较大")
        case .extraLarge: return AppLanguage.text("特大")
        }
    }

    var dynamicSize: DynamicTypeSize {
        switch self {
        case .standard: return .large
        case .large: return .xxLarge
        case .extraLarge: return .accessibility2
        }
    }
}

@MainActor
@Observable
final class CareModePreferences {
    static let shared = CareModePreferences()

    private let careKey = "xiaomei.caremode.enabled.v1"
    private let scaleKey = "xiaomei.fontscale.v1"

    var careModeEnabled: Bool {
        didSet { UserDefaults.standard.set(careModeEnabled, forKey: careKey) }
    }
    var fontScale: AppFontScale {
        didSet { UserDefaults.standard.set(fontScale.rawValue, forKey: scaleKey) }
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
    case webPage, article, note, audio, file
    var icon: String {
        switch self {
        case .webPage: return "safari"
        case .article: return "doc.text"
        case .note: return "note.text"
        case .audio: return "headphones"
        case .file: return "doc.fill"
        }
    }
}

struct FloatingTaskItem: Identifiable, Codable, Equatable, Sendable {
    let id: String
    let kind: FloatingTaskKind
    let title: String
    let subtitle: String
    let urlString: String?
}

@MainActor
@Observable
final class FloatingTaskHub {
    static let shared = FloatingTaskHub()
    private(set) var tasks: [FloatingTaskItem] = []
    var activePresentedTask: FloatingTaskItem?
    var showTaskListSheet = false

    private init() {}

    func minimize(kind: FloatingTaskKind, title: String, subtitle: String = "", urlString: String? = nil) {
        let cleanTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let id = "\(kind.rawValue)-\(urlString ?? cleanTitle)"
        tasks.removeAll { $0.id == id }
        tasks.insert(
            FloatingTaskItem(
                id: id,
                kind: kind,
                title: cleanTitle.isEmpty ? AppLanguage.text("浮窗内容") : cleanTitle,
                subtitle: subtitle,
                urlString: urlString
            ),
            at: 0
        )
        if tasks.count > 6 {
            tasks = Array(tasks.prefix(6))
        }
    }

    func remove(_ item: FloatingTaskItem) {
        if item.kind == .file {
            WeChatFloatingFileStore.removeIfManaged(item.urlString)
        }
        tasks.removeAll { $0.id == item.id }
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
