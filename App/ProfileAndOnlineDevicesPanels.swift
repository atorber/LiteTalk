import CryptoKit
import Photos
import PhotosUI
import SwiftUI
import UIKit

@MainActor
struct OwnProfileSettingsPanel: View {
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil

    @State private var nickname = ""
    @State private var signature = ""
    @State private var sex = 0
    @State private var country = ""
    @State private var province = ""
    @State private var city = ""
    @State private var patSuffix = ""
    @State private var alias = ""
    @State private var bindMobile = ""
    @State private var avatarUrl: String?
    @State private var selectedAvatar: PhotosPickerItem?
    @State private var avatarImage: UIImage?
    @State private var showPersonalQR = false
    @State private var showAvatarHistory = false
    @State private var loading = false
    @State private var busy = false
    @State private var statusMessage: String?

    var body: some View {
        Form {
            Section {
                HStack(spacing: 14) {
                    Text(AppLanguage.text("头像"))
                    Spacer()
                    PhotosPicker(selection: $selectedAvatar, matching: .images) {
                        avatarThumbnail
                    }
                    .buttonStyle(.plain)
                }
                Button {
                    showAvatarHistory = true
                } label: {
                    HStack {
                        Text(AppLanguage.text("查看历史头像"))
                            .foregroundStyle(.primary)
                        Spacer()
                        Image(systemName: "clock.arrow.circlepath")
                            .foregroundStyle(.secondary)
                    }
                }
                LabeledContent(AppLanguage.text("名字")) {
                    TextField(AppLanguage.text("名字"), text: $nickname)
                        .multilineTextAlignment(.trailing)
                }
                Picker(AppLanguage.text("性别"), selection: $sex) {
                    Text(AppLanguage.text("未设置")).tag(0)
                    Text(AppLanguage.text("男")).tag(1)
                    Text(AppLanguage.text("女")).tag(2)
                }
                HStack {
                    Text(AppLanguage.text("地区"))
                    Spacer()
                    TextField(AppLanguage.text("省份"), text: $province)
                        .multilineTextAlignment(.trailing)
                        .frame(maxWidth: 95)
                    TextField(AppLanguage.text("城市"), text: $city)
                        .multilineTextAlignment(.trailing)
                        .frame(maxWidth: 95)
                }
                if !bindMobile.isEmpty {
                    LabeledContent(AppLanguage.text("手机号"), value: maskedMobile(bindMobile))
                }
                if !alias.isEmpty || !(workspace?.account ?? "").isEmpty {
                    LabeledContent(AppLanguage.text("微信号"), value: alias.isEmpty ? (workspace?.account ?? "") : alias)
                }
                NavigationLink {
                    ReceiptAddressListPanel(workspace: workspace)
                } label: {
                    Text(AppLanguage.text("我的地址"))
                }
                Button {
                    showPersonalQR = true
                } label: {
                    HStack {
                        Text(AppLanguage.text("我的二维码"))
                            .foregroundStyle(.primary)
                        Spacer()
                        Image(systemName: "qrcode")
                            .foregroundStyle(.secondary)
                    }
                }
                HStack {
                    Text(AppLanguage.text("拍一拍"))
                    Spacer()
                    TextField(AppLanguage.text("朋友拍了拍我的…"), text: $patSuffix)
                        .multilineTextAlignment(.trailing)
                }
                HStack {
                    Text(AppLanguage.text("签名"))
                    Spacer()
                    TextField(AppLanguage.text("未填写"), text: $signature)
                        .multilineTextAlignment(.trailing)
                }
            } footer: {
                VStack(alignment: .leading, spacing: 4) {
                    let sigUnits = Self.signatureDisplayUnits(signature.trimmingCharacters(in: .whitespacesAndNewlines))
                    Text("签名显示长度：\(sigUnits)/60 字符（汉字计 2 字符）")
                        .foregroundStyle(sigUnits > 60 ? .red : .secondary)
                    let trimmedPat = patSuffix.trimmingCharacters(in: .whitespacesAndNewlines)
                    let patBytes = trimmedPat.utf8.count
                    Text("拍一拍长度：\(patBytes)/16 字节（约 5 个汉字）")
                        .foregroundStyle(patBytes > 16 ? .red : .secondary)
                    if !trimmedPat.isEmpty {
                        Text(AppLanguage.text("拍一拍预览：朋友拍了拍我\(trimmedPat)"))
                    }
                }
            }

            Section {
                Button {
                    Task { await saveProfile() }
                } label: {
                    HStack {
                        Spacer()
                        if busy { ProgressView().padding(.trailing, 6) }
                        Text(AppLanguage.text("保存个人资料"))
                            .fontWeight(.medium)
                        Spacer()
                    }
                }
                .disabled(busy || loading)

                Button {
                    Task { await savePatSuffix() }
                } label: {
                    HStack {
                        Spacer()
                        Text(AppLanguage.text("保存拍一拍后缀"))
                        Spacer()
                    }
                }
                .disabled(busy || loading)
            }

            if let statusMessage {
                Section {
                    Text(statusMessage)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
        }
        .navigationTitle(AppLanguage.text("个人资料"))
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showPersonalQR) {
            PersonalQRCodeSheet(workspace: workspace)
        }
        .sheet(isPresented: $showAvatarHistory) {
            AvatarHistorySheet(
                account: workspace?.account ?? "offline",
                workspace: workspace
            ) { restoredImage, newURL in
                avatarImage = restoredImage
                if let newURL { avatarUrl = newURL }
                statusMessage = AppLanguage.text("已将历史头像重新设为当前头像。")
            }
        }
        .onChange(of: selectedAvatar) { _, item in
            guard let item else { return }
            Task { await uploadAvatar(item) }
        }
        .refreshable { await loadProfile() }
        .task { await loadProfile() }
        .onReceive(NotificationCenter.default.publisher(for: .xmOwnProfileDidSync)) { _ in
            Task { await loadProfile() }
        }
    }

    private static func signatureDisplayUnits(_ text: String) -> Int {
        text.unicodeScalars.reduce(0) { $0 + ($1.isASCII ? 1 : 2) }
    }

    @ViewBuilder
    private var avatarThumbnail: some View {
        if let avatarImage {
            Image(uiImage: avatarImage)
                .resizable()
                .scaledToFill()
                .frame(width: 56, height: 56)
                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        } else if let avatarUrl, let url = URL(string: avatarUrl) {
            AsyncImage(url: url) { phase in
                if case .success(let image) = phase {
                    image.resizable().scaledToFill()
                } else {
                    fallbackAvatarView
                }
            }
            .frame(width: 56, height: 56)
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        } else {
            fallbackAvatarView
        }
    }

    @ViewBuilder
    private var fallbackAvatarView: some View {
        if let store, let workspace, !workspace.account.isEmpty {
            Avatar(
                chat: Chat(
                    id: workspace.account,
                    title: nickname.isEmpty ? workspace.accountDisplayName : nickname,
                    symbol: "person.fill",
                    tint: 0,
                    group: false
                ),
                size: 56,
                store: store,
                workspace: workspace
            )
        } else {
            Image(systemName: "person.crop.square.fill")
                .font(.system(size: 52))
                .foregroundStyle(.teal)
        }
    }

    private func maskedMobile(_ raw: String) -> String {
        let digits = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard digits.count >= 7 else { return digits }
        let prefix = digits.prefix(3)
        let suffix = digits.suffix(2)
        return "\(prefix)******\(suffix)"
    }

    private func loadProfile() async {
        if nickname.isEmpty {
            nickname = workspace?.accountDisplayName ?? ""
        }
        guard let workspace, workspace.phase == .connected else { return }
        loading = true
        defer { loading = false }
        let res = await workspace.callMobileFeature("get_own_profile")
        switch res {
        case .success(let reply):
            if let p = reply.ownProfile {
                if !p.nickname.isEmpty { nickname = p.nickname }
                sex = Int(p.sex)
                country = p.country
                province = p.province
                city = p.city
                signature = p.signature
                patSuffix = p.patSuffix
                alias = p.alias
                bindMobile = p.bindMobile
                avatarUrl = p.smallHeadImgUrl ?? p.bigHeadImgUrl
            }
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func saveProfile() async {
        guard let workspace, workspace.phase == .connected else {
            statusMessage = AppLanguage.text("连接微信账号后可提交资料修改。")
            return
        }
        let n = nickname.trimmingCharacters(in: .whitespacesAndNewlines)
        let s = signature.trimmingCharacters(in: .whitespacesAndNewlines)
        guard Self.signatureDisplayUnits(s) <= 60 else {
            statusMessage = AppLanguage.text("个性签名不能超过 60 个字符（30 个汉字）。")
            return
        }
        busy = true
        defer { busy = false }
        var params: [String: Any] = [:]
        let co = country.trimmingCharacters(in: .whitespacesAndNewlines)
        let p = province.trimmingCharacters(in: .whitespacesAndNewlines)
        let c = city.trimmingCharacters(in: .whitespacesAndNewlines)
        if !n.isEmpty { params["nickname"] = n }
        params["signature"] = s
        if (0...2).contains(sex) { params["sex"] = sex }
        if !co.isEmpty { params["country"] = co }
        if !p.isEmpty { params["province"] = p }
        if !c.isEmpty { params["city"] = c }
        let res = await workspace.callMobileFeature("mod_own_profile", params: params)
        switch res {
        case .success:
            if !n.isEmpty { workspace.ownNickname = n }
            statusMessage = AppLanguage.text("已提交个人资料修改。")
            NotificationCenter.default.post(name: .xmOwnProfileDidSync, object: workspace.account)
            await loadProfile()
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func savePatSuffix() async {
        let trimmed = patSuffix.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.utf8.count <= 16 else {
            statusMessage = AppLanguage.text("拍一拍后缀不能超过 16 字节（约 5 个汉字或 16 个英文字符）。")
            return
        }
        guard let workspace, workspace.phase == .connected else {
            statusMessage = AppLanguage.text("连接微信账号后可保存拍一拍后缀。")
            return
        }
        busy = true
        defer { busy = false }
        let res = await workspace.callMobileFeature("mod_pat_suffix", params: ["suffix": trimmed])
        switch res {
        case .success:
            statusMessage = AppLanguage.text("拍一拍后缀已更新。")
            await loadProfile()
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func uploadAvatar(_ item: PhotosPickerItem) async {
        guard let rawData = try? await item.loadTransferable(type: Data.self),
              let uiImage = UIImage(data: rawData) else {
            statusMessage = AppLanguage.text("未能读取选中的图片。")
            return
        }
        // Preserve lossless PNG or JPEG bytes so Rust `prepare_avatar_image` keeps crisp PNG up to 2560px / 10 MiB.
        let isPNGOrJPEG = rawData.starts(with: [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])
            || rawData.starts(with: [0xFF, 0xD8, 0xFF])
        let uploadBytes: Data
        if isPNGOrJPEG && rawData.count <= 10 * 1024 * 1024 {
            uploadBytes = rawData
        } else if let converted = uiImage.jpegData(compressionQuality: 0.88) {
            uploadBytes = converted
        } else {
            statusMessage = AppLanguage.text("未能编码选中的图片。")
            return
        }
        avatarImage = uiImage
        guard let workspace, workspace.phase == .connected else {
            statusMessage = AppLanguage.text("已本地预览头像；连接微信账号后可上传。")
            return
        }
        busy = true
        defer { busy = false }
        let res = await workspace.callMobileFeature("upload_hd_head_img", params: [
            "jpeg_base64": uploadBytes.base64EncodedString(),
        ])
        switch res {
        case .success(let reply):
            avatarUrl = reply.smallHeadImgUrl ?? reply.bigHeadImgUrl ?? avatarUrl
            workspace.avatarCache.invalidate { $0.peer == workspace.account }
            if let jpegToArchive = uiImage.jpegData(compressionQuality: 0.9)
                ?? (uploadBytes.starts(with: [0xFF, 0xD8, 0xFF]) ? uploadBytes : nil) {
                AvatarHistoryStore.save(jpegData: jpegToArchive, account: workspace.account)
            }
            statusMessage = AppLanguage.text("新头像已上传到微信。")
            NotificationCenter.default.post(name: .xmOwnProfileDidSync, object: workspace.account)
        case .failure(let err):
            statusMessage = err.message
        }
    }
}

// MARK: - 历史头像归档与查看

struct AvatarHistoryEntry: Identifiable, Codable, Hashable, Sendable {
    let id: String
    let filename: String
    let createdAt: Date
    let byteCount: Int
}

enum AvatarHistoryStore {
    private static func sanitizedAccountFolderName(_ account: String) -> String {
        let trimmed = account.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty,
           trimmed.range(of: "^[a-zA-Z0-9._-]{1,128}$", options: .regularExpression) != nil,
           !trimmed.contains("..") {
            return trimmed
        }
        let seed = trimmed.isEmpty ? "offline" : trimmed
        let digest = SHA256.hash(data: Data(seed.utf8))
        return digest.prefix(12).map { String(format: "%02x", $0) }.joined()
    }

    static func directory(for account: String) -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base
            .appendingPathComponent("AvatarHistory", isDirectory: true)
            .appendingPathComponent(sanitizedAccountFolderName(account), isDirectory: true)
    }

    private static func metadataURL(for account: String) -> URL {
        directory(for: account).appendingPathComponent("metadata.json")
    }

    static func loadEntries(account: String) -> [AvatarHistoryEntry] {
        let url = metadataURL(for: account)
        guard let data = try? Data(contentsOf: url),
              let entries = try? JSONDecoder().decode([AvatarHistoryEntry].self, from: data) else {
            return []
        }
        let dir = directory(for: account)
        return entries
            .filter { FileManager.default.fileExists(atPath: dir.appendingPathComponent($0.filename).path) }
            .sorted { $0.createdAt > $1.createdAt }
    }

    @discardableResult
    static func save(jpegData: Data, account: String) -> AvatarHistoryEntry? {
        guard !jpegData.isEmpty else { return nil }
        let dir = directory(for: account)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let id = UUID().uuidString.lowercased()
        let filename = "\(id).jpg"
        let fileURL = dir.appendingPathComponent(filename)
        do {
            try jpegData.write(to: fileURL, options: .atomic)
            var entries = loadEntries(account: account)
            let entry = AvatarHistoryEntry(id: id, filename: filename, createdAt: Date(), byteCount: jpegData.count)
            entries.insert(entry, at: 0)
            let encoded = try JSONEncoder().encode(entries)
            try encoded.write(to: metadataURL(for: account), options: .atomic)
            return entry
        } catch {
            try? FileManager.default.removeItem(at: fileURL)
            return nil
        }
    }

    static func imageData(for entry: AvatarHistoryEntry, account: String) -> Data? {
        let fileURL = directory(for: account).appendingPathComponent(entry.filename)
        return try? Data(contentsOf: fileURL)
    }

    static func delete(entry: AvatarHistoryEntry, account: String) {
        let dir = directory(for: account)
        try? FileManager.default.removeItem(at: dir.appendingPathComponent(entry.filename))
        let remaining = loadEntries(account: account).filter { $0.id != entry.id }
        if let encoded = try? JSONEncoder().encode(remaining) {
            try? encoded.write(to: metadataURL(for: account), options: .atomic)
        }
    }
}

@MainActor
struct AvatarHistorySheet: View {
    let account: String
    let workspace: NativeWorkspace?
    var onAvatarRestored: ((UIImage, String?) -> Void)? = nil

    @Environment(\.dismiss) private var dismiss
    @State private var entries: [AvatarHistoryEntry] = []
    @State private var selectedEntry: AvatarHistoryEntry?
    @State private var busy = false
    @State private var notice: String?

    private let columns = [
        GridItem(.flexible(), spacing: 10),
        GridItem(.flexible(), spacing: 10),
        GridItem(.flexible(), spacing: 10)
    ]

    var body: some View {
        NavigationStack {
            Group {
                if entries.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("暂无历史头像记录"),
                        systemImage: "photo.stack",
                        description: Text(AppLanguage.text("每次在个人资料页成功更换头像后，系统会自动将历史头像归档保存于本机。"))
                    )
                } else {
                    ScrollView {
                        LazyVGrid(columns: columns, spacing: 12) {
                            ForEach(entries) { entry in
                                historyTile(entry)
                            }
                        }
                        .padding()
                    }
                }
            }
            .navigationTitle(AppLanguage.text("历史头像"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .onAppear { reload() }
            .sheet(item: $selectedEntry) { entry in
                AvatarHistoryDetailSheet(
                    entry: entry,
                    account: account,
                    workspace: workspace,
                    busy: $busy,
                    onRestore: { image, url in
                        onAvatarRestored?(image, url)
                        reload()
                        notice = AppLanguage.text("已将该历史头像重新设为当前头像。")
                    },
                    onSaveAlbum: { ok in
                        notice = ok ? AppLanguage.text("已保存到系统相册。") : AppLanguage.text("无法保存到相册，请在系统设置中检查“照片”添加权限。")
                    },
                    onDelete: {
                        AvatarHistoryStore.delete(entry: entry, account: account)
                        selectedEntry = nil
                        reload()
                    }
                )
            }
            .alert(AppLanguage.text("提示"), isPresented: Binding(
                get: { notice != nil },
                set: { if !$0 { notice = nil } }
            )) {
                Button(AppLanguage.text("好"), role: .cancel) { notice = nil }
            } message: {
                Text(notice ?? "")
            }
        }
    }

    private func reload() {
        entries = AvatarHistoryStore.loadEntries(account: account)
    }

    @ViewBuilder
    private func historyTile(_ entry: AvatarHistoryEntry) -> some View {
        let data = AvatarHistoryStore.imageData(for: entry, account: account)
        let image = data.flatMap(UIImage.init(data:))
        Button {
            selectedEntry = entry
        } label: {
            VStack(spacing: 6) {
                Group {
                    if let image {
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFill()
                    } else {
                        Color(.secondarySystemFill)
                            .overlay { Image(systemName: "photo").foregroundStyle(.secondary) }
                    }
                }
                .aspectRatio(1, contentMode: .fit)
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))

                Text(entry.createdAt, format: .dateTime.month().day().hour().minute())
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
        }
        .buttonStyle(.plain)
        .contextMenu {
            if let image, let data {
                Button {
                    Task { await restore(image: image, data: data) }
                } label: {
                    Label(AppLanguage.text("重新设为当前头像"), systemImage: "person.crop.circle.badge.checkmark")
                }
                Button {
                    Task {
                        let ok = await saveToPhotoLibrary(image: image)
                        notice = ok ? AppLanguage.text("已保存到系统相册。") : AppLanguage.text("无法保存到相册，请在系统设置中检查“照片”添加权限。")
                    }
                } label: {
                    Label(AppLanguage.text("保存到相册"), systemImage: "square.and.arrow.down")
                }
            }
            Button(role: .destructive) {
                AvatarHistoryStore.delete(entry: entry, account: account)
                reload()
            } label: {
                Label(AppLanguage.text("删除记录"), systemImage: "trash")
            }
        }
    }

    private func restore(image: UIImage, data: Data) async {
        guard let workspace, workspace.phase == .connected else {
            notice = AppLanguage.text("连接微信账号后才可重新设为当前头像。")
            return
        }
        busy = true
        defer { busy = false }
        let res = await workspace.callMobileFeature("upload_hd_head_img", params: [
            "jpeg_base64": data.base64EncodedString()
        ])
        switch res {
        case .success(let reply):
            workspace.avatarCache.invalidate { $0.peer == workspace.account }
            NotificationCenter.default.post(name: .xmOwnProfileDidSync, object: workspace.account)
            onAvatarRestored?(image, reply.smallHeadImgUrl ?? reply.bigHeadImgUrl)
            notice = AppLanguage.text("已将该历史头像重新设为当前头像。")
        case .failure(let err):
            notice = err.message
        }
    }

    fileprivate static func saveToAlbum(_ image: UIImage) async -> Bool {
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard status == .authorized || status == .limited else { return false }
        return await withCheckedContinuation { continuation in
            PHPhotoLibrary.shared().performChanges({
                PHAssetChangeRequest.creationRequestForAsset(from: image)
            }) { success, _ in
                continuation.resume(returning: success)
            }
        }
    }

    private func saveToPhotoLibrary(image: UIImage) async -> Bool {
        await Self.saveToAlbum(image)
    }
}

@MainActor
private struct AvatarHistoryDetailSheet: View {
    let entry: AvatarHistoryEntry
    let account: String
    let workspace: NativeWorkspace?
    @Binding var busy: Bool
    let onRestore: (UIImage, String?) -> Void
    let onSaveAlbum: (Bool) -> Void
    let onDelete: () -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var localError: String?

    var body: some View {
        let data = AvatarHistoryStore.imageData(for: entry, account: account)
        let image = data.flatMap(UIImage.init(data:))

        NavigationStack {
            VStack(spacing: 18) {
                Spacer(minLength: 0)
                if let image {
                    Image(uiImage: image)
                        .resizable()
                        .scaledToFit()
                        .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                        .padding(.horizontal)
                } else {
                    ContentUnavailableView(AppLanguage.text("图片文件已丢失"), systemImage: "photo.badge.exclamationmark")
                }

                VStack(spacing: 4) {
                    Text(entry.createdAt, format: .dateTime.year().month().day().hour().minute())
                        .font(.subheadline)
                    Text(ByteCountFormatter.string(fromByteCount: Int64(entry.byteCount), countStyle: .file))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                if let localError {
                    Text(localError)
                        .font(.footnote)
                        .foregroundStyle(.red)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal)
                }

                Spacer(minLength: 0)

                VStack(spacing: 10) {
                    if let image, let data {
                        Button {
                            Task { await restoreCurrent(image: image, data: data) }
                        } label: {
                            HStack {
                                if busy { ProgressView().padding(.trailing, 4) }
                                Label(AppLanguage.text("重新设为当前头像"), systemImage: "person.crop.circle.badge.checkmark")
                            }
                            .frame(maxWidth: .infinity, minHeight: 46)
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(busy)

                        Button {
                            Task {
                                let ok = await AvatarHistorySheet.saveToAlbum(image)
                                onSaveAlbum(ok)
                            }
                        } label: {
                            Label(AppLanguage.text("保存到相册"), systemImage: "square.and.arrow.down")
                                .frame(maxWidth: .infinity, minHeight: 44)
                        }
                        .buttonStyle(.bordered)
                        .disabled(busy)
                    }

                    Button(role: .destructive) {
                        onDelete()
                    } label: {
                        Label(AppLanguage.text("删除此条记录"), systemImage: "trash")
                            .frame(maxWidth: .infinity, minHeight: 44)
                    }
                    .buttonStyle(.bordered)
                    .disabled(busy)
                }
                .padding(.horizontal)
                .padding(.bottom)
            }
            .navigationTitle(AppLanguage.text("头像详情"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
        }
    }

    private func restoreCurrent(image: UIImage, data: Data) async {
        guard let workspace, workspace.phase == .connected else {
            localError = AppLanguage.text("连接微信账号后才可重新设为当前头像。")
            return
        }
        busy = true
        defer { busy = false }
        let res = await workspace.callMobileFeature("upload_hd_head_img", params: [
            "jpeg_base64": data.base64EncodedString()
        ])
        switch res {
        case .success(let reply):
            workspace.avatarCache.invalidate { $0.peer == workspace.account }
            NotificationCenter.default.post(name: .xmOwnProfileDidSync, object: workspace.account)
            onRestore(image, reply.smallHeadImgUrl ?? reply.bigHeadImgUrl)
            dismiss()
        case .failure(let err):
            localError = err.message
        }
    }
}

@MainActor
struct OnlineDevicesPanel: View {
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil

    @State private var info: OnlineDevicesPayload?
    @State private var deviceDetails: [String: ExtDeviceInfoPayload] = [:]
    @State private var mutedState = false
    @State private var loading = false
    @State private var actionBusy = false
    @State private var errorMessage: String?
    @State private var actionNotice: String?
    @State private var confirmLogoutDevice: OnlineDevicePayload?

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                if loading && info == nil {
                    ProgressView(AppLanguage.text("正在查询已登录设备…"))
                        .padding(.top, 48)
                } else if let info, !info.devices.isEmpty {
                    ForEach(info.devices) { device in
                        deviceCard(device)
                    }
                } else if info != nil {
                    ContentUnavailableView(
                        AppLanguage.text("暂无其他已登录设备"),
                        systemImage: "desktopcomputer",
                        description: Text(AppLanguage.text("当前仅本机处于在线状态。"))
                    )
                    .padding(.top, 36)
                } else {
                    let connected = workspace?.phase == .connected
                    ContentUnavailableView(
                        AppLanguage.text("无法读取多端状态"),
                        systemImage: "laptopcomputer.and.iphone",
                        description: Text(errorMessage ?? AppLanguage.text(connected ? "暂未获取到在线设备信息，可下拉刷新重试。" : "连接微信账号后可查看多端在线设备。"))
                    )
                    .padding(.top, 36)
                }

                if let actionNotice {
                    Text(actionNotice)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .padding(.horizontal)
                }
            }
            .padding()
        }
        .background(Color(.systemGroupedBackground))
        .navigationTitle(AppLanguage.text("已登录设备"))
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await load() }
        .task { await load() }
        .alert(
            AppLanguage.text("退出登录该设备？"),
            isPresented: Binding(
                get: { confirmLogoutDevice != nil },
                set: { if !$0 { confirmLogoutDevice = nil } }
            )
        ) {
            Button(AppLanguage.text("退出登录"), role: .destructive) {
                if let dev = confirmLogoutDevice {
                    Task { await logoutDevice(dev) }
                }
            }
            Button(AppLanguage.text("取消"), role: .cancel) { confirmLogoutDevice = nil }
        } message: {
            Text(AppLanguage.text("退出后该设备上的微信会话将下线。"))
        }
    }

    private func deviceCard(_ device: OnlineDevicePayload) -> some View {
        let detail = device.uuid.flatMap { deviceDetails[$0] }
        let hostTitle = detail?.extDeviceName.isEmpty == false
            ? detail!.extDeviceName
            : (device.deviceHostName ?? device.wording)
        let isLocked = device.isLocked ?? ((device.onlineStatus & 0x4) != 0)
        let supportsAutoLogin = detail?.supportExtDeviceAutoLogin ?? (device.showAutoLogin ?? true)
        let autoLoginOn = detail?.enableExtDeviceAutoLogin ?? (device.autoLoginEnabled ?? false)

        return VStack(spacing: 0) {
            VStack(spacing: 10) {
                Image(systemName: iconName(for: device.iconType, deviceType: device.deviceType))
                    .font(.system(size: 62, weight: .ultraLight))
                    .foregroundStyle(.primary.opacity(0.75))
                    .padding(.top, 28)

                Text(device.deviceName)
                    .font(.title3.weight(.semibold))
                    .padding(.top, 4)

                Text(hostTitle)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)

                HStack(spacing: 28) {
                    deviceCircleAction(
                        icon: mutedState ? "bell.slash" : "bell",
                        label: mutedState ? AppLanguage.text("手机通知已关") : AppLanguage.text("手机通知已开"),
                        active: mutedState
                    ) {
                        Task { await toggleMute() }
                    }

                    deviceCircleAction(
                        icon: isLocked ? "lock.fill" : "lock.open",
                        label: isLocked ? AppLanguage.text("已锁定") : AppLanguage.text("未锁定"),
                        active: isLocked
                    ) {
                        Task { await toggleLock(device, currentlyLocked: isLocked) }
                    }

                    if let store {
                        NavigationLink {
                            Conversation(
                                chat: store.fileTransferConversation ?? Chat.fileTransfer,
                                store: store,
                                native: workspace
                            )
                        } label: {
                            circleActionContent(
                                icon: "folder",
                                label: AppLanguage.text("传文件"),
                                active: false
                            )
                        }
                        .buttonStyle(.plain)
                    } else {
                        deviceCircleAction(icon: "folder", label: AppLanguage.text("传文件"), active: false) {
                            actionNotice = AppLanguage.text("请在消息列表中打开「文件传输助手」发送文件。")
                        }
                    }
                }
                .padding(.top, 24)
                .padding(.bottom, 32)
            }

            if supportsAutoLogin {
                Button {
                    Task { await toggleAutoLogin(device, currentlyEnabled: autoLoginOn) }
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: autoLoginOn ? "checkmark.circle.fill" : "circle")
                            .font(.title3)
                            .foregroundStyle(autoLoginOn ? Color.green : Color.secondary)
                        Text(AppLanguage.text("自动登录该设备"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 14)
                }
                .buttonStyle(.plain)
                .disabled(actionBusy)
            }

            Divider()
                .padding(.horizontal, 20)

            Button {
                confirmLogoutDevice = device
            } label: {
                Text(AppLanguage.text("退出登录"))
                    .font(.body.weight(.medium))
                    .foregroundStyle(Color(red: 0.34, green: 0.42, blue: 0.58))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 16)
            }
            .buttonStyle(.plain)
            .disabled(actionBusy)
        }
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
    }

    private func deviceCircleAction(
        icon: String,
        label: String,
        active: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            circleActionContent(icon: icon, label: label, active: active)
        }
        .buttonStyle(.plain)
        .disabled(actionBusy)
    }

    private func circleActionContent(icon: String, label: String, active: Bool) -> some View {
        VStack(spacing: 10) {
            Image(systemName: icon)
                .font(.title3)
                .foregroundStyle(active ? Color.white : Color.primary)
                .frame(width: 56, height: 56)
                .background(
                    active ? Color.teal : Color(.tertiarySystemFill),
                    in: Circle()
                )
            Text(label)
                .font(.caption)
                .foregroundStyle(.secondary)
                .lineLimit(1)
        }
        .frame(minWidth: 74)
    }

    private func load() async {
        guard let workspace, workspace.phase == .connected else {
            info = OnlineDevicesPayload(
                onlineCount: 1,
                devices: [
                    OnlineDevicePayload(
                        deviceType: 14,
                        onlineStatus: 1,
                        clientVersion: 0xF274_1D1A,
                        iconType: 1,
                        deviceName: "Linux 电脑",
                        wording: "XiaoeMei",
                        uuid: "local",
                        deviceHostName: "XiaoeMei",
                        showAutoLogin: true,
                        autoLoginEnabled: true,
                        bannerTitle: "已登录 Linux 电脑"
                    ),
                ],
                summaryXml: nil
            )
            return
        }
        loading = true
        errorMessage = nil
        let res = await workspace.callMobileFeature("get_online_info", params: ["language": "zh_CN"])
        loading = false
        switch res {
        case .success(let reply):
            info = reply.onlineDevices
            if let devices = reply.onlineDevices?.devices {
                for dev in devices {
                    if let uuid = dev.uuid, !uuid.isEmpty, uuid != "local" {
                        if case .success(let detReply) = await workspace.callMobileFeature("ext_device_action", params: [
                            "op": "info",
                            "uuid": uuid,
                        ]), let det = detReply.extDeviceInfo {
                            deviceDetails[uuid] = det
                        }
                    }
                }
            }
        case .failure(let err):
            errorMessage = err.message
        }
    }

    private func toggleMute() async {
        guard let workspace, workspace.phase == .connected else {
            mutedState.toggle()
            return
        }
        let next = !mutedState
        actionBusy = true
        defer { actionBusy = false }
        switch await workspace.callMobileFeature("ext_device_action", params: [
            "op": "mute",
            "enabled": next,
        ]) {
        case .success:
            mutedState = next
            actionNotice = next ? AppLanguage.text("已关闭手机通知提醒") : AppLanguage.text("已开启手机通知提醒")
        case .failure(let err):
            actionNotice = err.message
        }
    }

    private func toggleLock(_ device: OnlineDevicePayload, currentlyLocked: Bool) async {
        guard let workspace, workspace.phase == .connected else { return }
        actionBusy = true
        defer { actionBusy = false }
        var params: [String: Any] = [
            "op": currentlyLocked ? "unlock" : "lock",
            "device_type": device.deviceType,
        ]
        if let uuid = device.uuid { params["uuid"] = uuid }
        switch await workspace.callMobileFeature("ext_device_action", params: params) {
        case .success:
            actionNotice = currentlyLocked ? AppLanguage.text("已解锁该设备") : AppLanguage.text("已锁定该设备")
            await load()
        case .failure(let err):
            actionNotice = err.message
        }
    }

    private func toggleAutoLogin(_ device: OnlineDevicePayload, currentlyEnabled: Bool) async {
        guard let workspace, workspace.phase == .connected else { return }
        let next = !currentlyEnabled
        actionBusy = true
        defer { actionBusy = false }
        var params: [String: Any] = [
            "op": "autologin",
            "client_version": device.clientVersion,
            "enabled": next,
        ]
        if let uuid = device.uuid { params["uuid"] = uuid }
        if let devId = device.deviceIdBase64 { params["device_id_base64"] = devId }
        switch await workspace.callMobileFeature("ext_device_action", params: params) {
        case .success:
            actionNotice = next ? AppLanguage.text("已开启自动登录该设备") : AppLanguage.text("已关闭自动登录该设备")
            await load()
        case .failure(let err):
            actionNotice = err.message
        }
    }

    private func logoutDevice(_ device: OnlineDevicePayload) async {
        guard let workspace, workspace.phase == .connected else { return }
        actionBusy = true
        defer { actionBusy = false }
        var params: [String: Any] = [
            "op": "logout",
            "device_type": device.deviceType,
            "client_version": device.clientVersion,
        ]
        if let uuid = device.uuid { params["uuid"] = uuid }
        switch await workspace.callMobileFeature("ext_device_action", params: params) {
        case .success:
            actionNotice = AppLanguage.text("已退出该设备登录")
            await load()
        case .failure(let err):
            actionNotice = err.message
        }
    }

    private func iconName(for iconType: UInt32, deviceType: UInt32) -> String {
        switch (iconType, deviceType) {
        case (3, _), (_, 3): return "ipad"
        case (4, _), (_, 4): return "globe"
        case (5, _), (_, 5): return "applewatch"
        case (2, _), (_, 2): return "laptopcomputer"
        default: return "display"
        }
    }
}

// MARK: - 隐私、勿扰时段与发现页管理

@MainActor
@Observable
final class DiscoverVisibilityStore {
    static let shared = DiscoverVisibilityStore()

    // UserInfoExt.extStatus 位掩码 (DelaySwitchSettingLogic 实测: 置位 = 隐藏, 清零 = 显示)
    nonisolated static let scanExtMask: UInt64 = 0x0000_0000_0010_0000
    nonisolated static let searchExtMask: UInt64 = 0x0000_0000_0020_0000
    nonisolated static let appBrandExtMask: UInt64 = 0x0000_0000_0100_0000
    nonisolated static let weSeeExtMask: UInt64 = 0x0000_0000_0400_0000
    nonisolated static let finderExtMask: UInt64 = 0x0000_0008_0000_0000
    nonisolated static let finderLiveExtMask: UInt64 = 0x0020_0000_0000_0000
    // UserInfoExt.discoveryPageCtrlFlag 位掩码 (置位 = 隐藏)
    nonisolated static let tingCtrlMask: UInt64 = 0x8000
    // UserInfo.pluginFlag 位掩码 (置位 = 关闭)
    nonisolated static let momentsPluginMask: UInt64 = 0x8000

    private static func load(_ key: String) -> Bool {
        UserDefaults.standard.object(forKey: key) as? Bool ?? true
    }

    var showMoments: Bool { didSet { UserDefaults.standard.set(showMoments, forKey: "xm.discover.showMoments") } }
    var showChannels: Bool { didSet { UserDefaults.standard.set(showChannels, forKey: "xm.discover.showChannels") } }
    var showScan: Bool { didSet { UserDefaults.standard.set(showScan, forKey: "xm.discover.showScan") } }
    var showSearch: Bool { didSet { UserDefaults.standard.set(showSearch, forKey: "xm.discover.showSearch") } }
    var showTing: Bool { didSet { UserDefaults.standard.set(showTing, forKey: "xm.discover.showTing") } }
    var showMiniPrograms: Bool { didSet { UserDefaults.standard.set(showMiniPrograms, forKey: "xm.discover.showMiniPrograms") } }
    var showWeSee: Bool { didSet { UserDefaults.standard.set(showWeSee, forKey: "xm.discover.showWeSee") } }
    var showLive: Bool { didSet { UserDefaults.standard.set(showLive, forKey: "xm.discover.showLive") } }

    func apply(profile: OwnProfilePayload) {
        if let plugin = profile.pluginFlag {
            showMoments = (plugin & Self.momentsPluginMask) == 0
        }
        if let ext = profile.extStatus {
            showScan = (ext & Self.scanExtMask) == 0
            showSearch = (ext & Self.searchExtMask) == 0
            showMiniPrograms = (ext & Self.appBrandExtMask) == 0
            showWeSee = (ext & Self.weSeeExtMask) == 0
            showChannels = (ext & Self.finderExtMask) == 0
            showLive = (ext & Self.finderLiveExtMask) == 0
        }
        if let flag = profile.discoveryPageCtrlFlag {
            showTing = (flag & Self.tingCtrlMask) == 0
        }
    }

    private init() {
        showMoments = Self.load("xm.discover.showMoments")
        showChannels = Self.load("xm.discover.showChannels")
        showScan = Self.load("xm.discover.showScan")
        showSearch = Self.load("xm.discover.showSearch")
        showTing = Self.load("xm.discover.showTing")
        showMiniPrograms = Self.load("xm.discover.showMiniPrograms")
        showWeSee = Self.load("xm.discover.showWeSee")
        showLive = Self.load("xm.discover.showLive")
    }
}

struct ServerPrivacyFlags: Equatable, Sendable {
    var needVerifyFriend = true
    var recommendPhoneContacts = true
    var findByWeChatID = true
    var findByPhone = true
    var findByQQ = true
    var addByGroup = true
    var addByQRCode = true
    var addByCard = true
    var addByOther = true

    var enabledAddMeCount: Int {
        [findByWeChatID, findByPhone, findByQQ, addByGroup, addByQRCode, addByCard, addByOther]
            .filter { $0 }.count
    }

    init() {}

    /// Decode exact WeChat 8.0.81 bitmasks from `GetProfileResponse`.
    init(profile: OwnProfilePayload) {
        let status = profile.status ?? 0
        let pluginSwitch = profile.pluginSwitch ?? 0
        let extStatus = profile.extStatus ?? 0
        let extStatus2 = profile.extStatus2 ?? 0
        self.needVerifyFriend = (status & 0x20) != 0
        self.recommendPhoneContacts = (status & 0x100) == 0
        self.findByWeChatID = (pluginSwitch & 0x200) == 0
        self.findByPhone = (status & 0x200) == 0
        self.findByQQ = ((status & 0x8) == 0) || ((status & 0x10) == 0)
        self.addByGroup = (extStatus & 0x1) == 0
        self.addByQRCode = (extStatus & 0x2) == 0
        self.addByCard = (extStatus & 0x4) == 0
        self.addByOther = (extStatus2 & (UInt64(1) << 47)) == 0
    }
}

@MainActor
struct PrivacyAndDisplaySettingsPanel: View {
    var store: DemoStore? = nil
    let workspace: NativeWorkspace?

    @State private var flags = ServerPrivacyFlags()
    @State private var ownProfile: OwnProfilePayload?
    @State private var snsRecentHours: UInt32 = 0
    @State private var loadingProfile = false
    @State private var savingOp: String?
    @State private var disturbEnabled = false
    @State private var disturbStart = Calendar.current.date(bySettingHour: 22, minute: 0, second: 0, of: Date()) ?? Date()
    @State private var disturbEnd = Calendar.current.date(bySettingHour: 7, minute: 0, second: 0, of: Date()) ?? Date()
    @State private var showMoments = true
    @State private var showChannels = true
    @State private var showScan = true
    @State private var showSearch = true
    @State private var showTing = true
    @State private var showWeSee = true
    @State private var showMiniPrograms = true
    @State private var notice: String?
    @State private var errorNotice: String?

    private let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

    private var blockedCount: Int {
        guard let store else { return 0 }
        return (store.snapshot.directory?.contacts.values.filter { $0.blocked == true }.count) ?? 0
    }

    private var restrictedFriendCount: Int {
        guard let store else { return 0 }
        return (store.snapshot.directory?.contacts.values.filter { profile in
            guard profile.blocked != true, let fp = profile.friendPrivacy else { return false }
            return fp.chatsOnly || fp.hideMyPosts || fp.hideTheirPosts
        }.count) ?? 0
    }

    var body: some View {
        Form {
            if let errorNotice {
                Section {
                    Label(errorNotice, systemImage: "exclamationmark.triangle.fill")
                        .font(.footnote)
                        .foregroundStyle(.red)
                }
            } else if let notice {
                Section {
                    Text(notice).font(.footnote).foregroundStyle(.secondary)
                }
            }

            Section {
                Toggle(isOn: Binding(
                    get: { flags.needVerifyFriend },
                    set: { next in Task { await toggleServerSwitch(op: "need_verify_friend", enabled: next) { $0.needVerifyFriend = next } } }
                )) {
                    Text(AppLanguage.text("加我为朋友时需要验证"))
                }
                .tint(wechatGreen)
                .disabled(workspace?.phase != .connected || savingOp != nil)

                NavigationLink {
                    AddMeWaysSettingsPanel(workspace: workspace, initialProfile: ownProfile) { updated in
                        applyOwnProfile(updated)
                    }
                } label: {
                    LabeledContent(AppLanguage.text("添加我的方式")) {
                        if loadingProfile && ownProfile == nil {
                            ProgressView().controlSize(.small)
                        } else {
                            Text("\(flags.enabledAddMeCount)/7 \(AppLanguage.text("项已开启"))")
                                .foregroundStyle(.secondary)
                        }
                    }
                }

                Toggle(isOn: Binding(
                    get: { flags.recommendPhoneContacts },
                    set: { next in Task { await toggleServerSwitch(op: "recommend_phone_contacts", enabled: next) { $0.recommendPhoneContacts = next } } }
                )) {
                    Text(AppLanguage.text("向我推荐通讯录朋友"))
                }
                .tint(wechatGreen)
                .disabled(workspace?.phase != .connected || savingOp != nil)
            } header: {
                Text(AppLanguage.text("朋友添加与验证"))
            } footer: {
                Text(AppLanguage.text("开启验证后，他人添加你为朋友时需要通过你的验证确认。开关状态从微信服务器实时同步。"))
            }

            if let store {
                Section {
                    NavigationLink {
                        FriendPermissionDirectoryPanel(store: store, workspace: workspace)
                    } label: {
                        LabeledContent {
                            if restrictedFriendCount > 0 {
                                Text("\(restrictedFriendCount) \(AppLanguage.text("人"))")
                                    .foregroundStyle(.secondary)
                            } else {
                                Text(AppLanguage.text("全部好友"))
                                    .foregroundStyle(.secondary)
                            }
                        } label: {
                            Label(AppLanguage.text("朋友权限"), systemImage: "person.2.badge.gearshape")
                        }
                    }

                    NavigationLink {
                        ContactBlacklistPanel(store: store, workspace: workspace)
                    } label: {
                        LabeledContent {
                            Text("\(blockedCount) \(AppLanguage.text("人"))")
                                .foregroundStyle(.secondary)
                        } label: {
                            Label(AppLanguage.text("通讯录黑名单"), systemImage: "nosign")
                        }
                    }
                } header: {
                    Text(AppLanguage.text("朋友权限与黑名单"))
                } footer: {
                    Text(AppLanguage.text("可按「仅聊天」「不让他（她）看」「不看他（她）」等权限筛选并批量管理好友，或管理通讯录黑名单。"))
                }
            }

            Section {
                Picker(AppLanguage.text("允许朋友查看朋友圈的范围"), selection: Binding(
                    get: { snsRecentHours },
                    set: { next in
                        guard next != snsRecentHours else { return }
                        Task { await saveSnsRecentScope(next) }
                    }
                )) {
                    Text(AppLanguage.text("全部")).tag(UInt32(0))
                    Text(AppLanguage.text("最近三天")).tag(UInt32(72))
                    Text(AppLanguage.text("最近一个月")).tag(UInt32(720))
                    Text(AppLanguage.text("最近半年")).tag(UInt32(4320))
                }
                .disabled(workspace?.phase != .connected || savingOp != nil || (loadingProfile && ownProfile == nil))
            } header: {
                Text(AppLanguage.text("朋友圈"))
            } footer: {
                Text(AppLanguage.text("设置后，朋友查看你的朋友圈时仅能看到选定时间范围内的动态。"))
            }

            Section {
                discoverToggle(AppLanguage.text("朋友圈"), isOn: $showMoments, op: "discover_moments") {
                    DiscoverVisibilityStore.shared.showMoments = $0
                }
                discoverToggle(AppLanguage.text("视频号"), isOn: $showChannels, op: "discover_finder") {
                    DiscoverVisibilityStore.shared.showChannels = $0
                }
                discoverToggle(AppLanguage.text("扫一扫"), isOn: $showScan, op: "discover_scan") {
                    DiscoverVisibilityStore.shared.showScan = $0
                }
                discoverToggle(AppLanguage.text("听一听"), isOn: $showTing, op: "discover_ting") {
                    DiscoverVisibilityStore.shared.showTing = $0
                }
                discoverToggle(AppLanguage.text("看一看"), isOn: $showWeSee, op: "discover_wesee") {
                    DiscoverVisibilityStore.shared.showWeSee = $0
                }
                discoverToggle(AppLanguage.text("搜一搜"), isOn: $showSearch, op: "discover_search") {
                    DiscoverVisibilityStore.shared.showSearch = $0
                }
                discoverToggle(AppLanguage.text("小程序"), isOn: $showMiniPrograms, op: "discover_appbrand") {
                    DiscoverVisibilityStore.shared.showMiniPrograms = $0
                }
            } header: {
                Text(AppLanguage.text("发现页入口管理"))
            } footer: {
                Text(AppLanguage.text("关闭后，仅隐藏「发现」中的对应入口，不会清空数据。每次切换都会实时同步至微信服务器，并与官方微信保持一致。"))
            }

            Section(AppLanguage.text("消息免打扰时段")) {
                Toggle(AppLanguage.text("开启夜间免打扰"), isOn: $disturbEnabled).tint(wechatGreen)
                if disturbEnabled {
                    DatePicker(AppLanguage.text("开始时间"), selection: $disturbStart, displayedComponents: .hourAndMinute)
                    DatePicker(AppLanguage.text("结束时间"), selection: $disturbEnd, displayedComponents: .hourAndMinute)
                }
                Button(AppLanguage.text("保存免打扰设置")) {
                    Task { await saveDisturb() }
                }
            }
        }
        .navigationTitle(AppLanguage.text("朋友权限与隐私"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if loadingProfile || savingOp != nil {
                    ProgressView()
                } else {
                    Button {
                        Task { await loadServerSettings() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(workspace?.phase != .connected)
                }
            }
        }
        .refreshable { await loadServerSettings() }
        .task { await loadServerSettings() }
    }

    private func minutesOfDay(_ date: Date) -> UInt32 {
        let comps = Calendar.current.dateComponents([.hour, .minute], from: date)
        return UInt32((comps.hour ?? 0) * 60 + (comps.minute ?? 0))
    }

    private func toggleServerSwitch(op: String, enabled: Bool, mutate: (inout ServerPrivacyFlags) -> Void) async {
        guard let workspace, workspace.phase == .connected else {
            errorNotice = AppLanguage.text("请先连接微信账号")
            return
        }
        let previous = flags
        mutate(&flags)
        savingOp = op
        errorNotice = nil
        notice = nil
        defer { savingOp = nil }
        switch await workspace.callMobileFeature("privacy_switch_action", params: [
            "op": op,
            "enabled": enabled,
        ]) {
        case .success:
            if case .success(let reply) = await workspace.callMobileFeature("get_own_profile"),
               let p = reply.ownProfile {
                applyOwnProfile(p)
            }
            notice = AppLanguage.text("已保存到微信服务器")
        case .failure(let err):
            flags = previous
            errorNotice = AppLanguage.text("保存失败：") + err.message
        }
    }

    private func saveSnsRecentScope(_ nextHours: UInt32) async {
        guard let workspace, workspace.phase == .connected else {
            errorNotice = AppLanguage.text("请先连接微信账号")
            return
        }
        let previous = snsRecentHours
        snsRecentHours = nextHours
        savingOp = "sns_recent_scope"
        errorNotice = nil
        notice = nil
        defer { savingOp = nil }
        let params: [String: Any] = [
            "op": "sns_recent_scope",
            "begin_min": nextHours,
            "sns_flag": ownProfile?.snsFlag ?? 0,
            "sns_bgimg_id": ownProfile?.snsBgimgId ?? "",
            "sns_bgobject_id": ownProfile?.snsBgobjectId ?? 0,
            "sns_flag_ex": ownProfile?.snsFlagEx ?? 0,
        ]
        switch await workspace.callMobileFeature("privacy_switch_action", params: params) {
        case .success:
            if case .success(let reply) = await workspace.callMobileFeature("get_own_profile"),
               let p = reply.ownProfile {
                applyOwnProfile(p)
            }
            notice = AppLanguage.text("已更新朋友圈可见范围")
        case .failure(let err):
            snsRecentHours = previous
            errorNotice = AppLanguage.text("保存失败：") + err.message
        }
    }

    private func saveDisturb() async {
        guard let workspace, workspace.phase == .connected else { return }
        errorNotice = nil
        switch await workspace.callMobileFeature("privacy_switch_action", params: [
            "op": "disturb",
            "enabled": disturbEnabled,
            "begin_min": minutesOfDay(disturbStart),
            "end_min": minutesOfDay(disturbEnd),
        ]) {
        case .success: notice = AppLanguage.text("已同步勿扰时段设置")
        case .failure(let err): errorNotice = err.message
        }
    }

    @ViewBuilder
    private func discoverToggle(
        _ title: String,
        isOn: Binding<Bool>,
        op: String,
        applyLocal: @escaping (Bool) -> Void
    ) -> some View {
        Toggle(isOn: Binding(
            get: { isOn.wrappedValue },
            set: { next in
                Task { await toggleDiscoverEntrance(op: op, enabled: next, binding: isOn, applyLocal: applyLocal) }
            }
        )) {
            Text(title)
        }
        .tint(wechatGreen)
        .disabled(workspace?.phase != .connected || savingOp != nil)
    }

    private func toggleDiscoverEntrance(
        op: String,
        enabled: Bool,
        binding: Binding<Bool>,
        applyLocal: (Bool) -> Void
    ) async {
        let previous = binding.wrappedValue
        binding.wrappedValue = enabled
        applyLocal(enabled)
        guard let workspace, workspace.phase == .connected else {
            notice = AppLanguage.text("已保存到本机；连接微信账号后可同步到服务器。")
            return
        }
        savingOp = op
        errorNotice = nil
        notice = nil
        defer { savingOp = nil }
        var params: [String: Any] = [
            "op": op,
            "enabled": enabled,
        ]
        if op == "discover_ting" {
            params["bit_mask"] = DiscoverVisibilityStore.tingCtrlMask
            params["bit_val"] = ownProfile?.discoveryPageCtrlFlag ?? 0
        } else if op == "discover_moments" {
            params["bit_mask"] = DiscoverVisibilityStore.momentsPluginMask
        }
        switch await workspace.callMobileFeature("privacy_switch_action", params: params) {
        case .success:
            if case .success(let reply) = await workspace.callMobileFeature("get_own_profile"),
               let p = reply.ownProfile {
                applyOwnProfile(p)
                DiscoverVisibilityStore.shared.apply(profile: p)
                syncDiscoverLocalsFromStore()
            }
            notice = AppLanguage.text("已同步发现页设置到微信")
        case .failure(let err):
            binding.wrappedValue = previous
            applyLocal(previous)
            errorNotice = AppLanguage.text("同步微信失败：") + err.message
        }
    }

    private func applyOwnProfile(_ p: OwnProfilePayload) {
        ownProfile = p
        flags = ServerPrivacyFlags(profile: p)
        let recent = p.snsPrivacyRecent ?? 0
        snsRecentHours = [0, 72, 720, 4320].contains(recent) ? recent : 0
    }

    private func syncDiscoverLocalsFromStore() {
        let dStore = DiscoverVisibilityStore.shared
        showMoments = dStore.showMoments
        showChannels = dStore.showChannels
        showScan = dStore.showScan
        showSearch = dStore.showSearch
        showTing = dStore.showTing
        showWeSee = dStore.showWeSee
        showMiniPrograms = dStore.showMiniPrograms
    }

    private func loadServerSettings() async {
        syncDiscoverLocalsFromStore()
        guard let workspace, workspace.phase == .connected else { return }
        loadingProfile = true
        errorNotice = nil
        defer { loadingProfile = false }
        switch await workspace.callMobileFeature("get_own_profile") {
        case .success(let reply):
            guard let p = reply.ownProfile else { return }
            applyOwnProfile(p)
            DiscoverVisibilityStore.shared.apply(profile: p)
            syncDiscoverLocalsFromStore()
        case .failure(let err):
            errorNotice = AppLanguage.text("读取微信服务器设置失败：") + err.message
        }
    }
}

// MARK: - 添加我的方式 (SettingAddMeWayViewController)

@MainActor
struct AddMeWaysSettingsPanel: View {
    let workspace: NativeWorkspace?
    var initialProfile: OwnProfilePayload? = nil
    var onProfileUpdated: ((OwnProfilePayload) -> Void)? = nil

    @State private var profile: OwnProfilePayload?
    @State private var flags = ServerPrivacyFlags()
    @State private var loading = false
    @State private var savingOp: String?
    @State private var statusMessage: String?
    @State private var errorMessage: String?

    private let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

    var body: some View {
        List {
            if let errorMessage {
                Section {
                    Label(errorMessage, systemImage: "exclamationmark.triangle.fill")
                        .font(.footnote)
                        .foregroundStyle(.red)
                }
            } else if let statusMessage {
                Section {
                    Label(statusMessage, systemImage: "checkmark.circle.fill")
                        .font(.footnote)
                        .foregroundStyle(wechatGreen)
                }
            }

            Section {
                switchRow(
                    title: AppLanguage.text("微信号"),
                    subtitle: profile.flatMap { $0.alias.isEmpty ? nil : $0.alias },
                    op: "find_by_wechat_id",
                    isOn: flags.findByWeChatID
                ) { $0.findByWeChatID = $1 }

                switchRow(
                    title: AppLanguage.text("手机号"),
                    subtitle: profile.flatMap { $0.bindMobile.isEmpty ? AppLanguage.text("未绑定") : $0.bindMobile },
                    op: "find_by_phone",
                    isOn: flags.findByPhone
                ) { $0.findByPhone = $1 }

                switchRow(
                    title: AppLanguage.text("QQ号"),
                    subtitle: profile.flatMap { ($0.bindUin ?? 0) > 0 ? String($0.bindUin ?? 0) : AppLanguage.text("未绑定") },
                    op: "find_by_qq",
                    isOn: flags.findByQQ
                ) { $0.findByQQ = $1 }
            } header: {
                Text(AppLanguage.text("可通过以下方式搜索到我"))
            } footer: {
                Text(AppLanguage.text("关闭后，其他用户将不能通过上述信息搜索到你。"))
            }

            Section {
                switchRow(
                    title: AppLanguage.text("群聊"),
                    subtitle: nil,
                    op: "add_by_group",
                    isOn: flags.addByGroup
                ) { $0.addByGroup = $1 }

                switchRow(
                    title: AppLanguage.text("我的二维码"),
                    subtitle: nil,
                    op: "add_by_qrcode",
                    isOn: flags.addByQRCode
                ) { $0.addByQRCode = $1 }

                switchRow(
                    title: AppLanguage.text("名片"),
                    subtitle: nil,
                    op: "add_by_card",
                    isOn: flags.addByCard
                ) { $0.addByCard = $1 }

                switchRow(
                    title: AppLanguage.text("其他方式"),
                    subtitle: AppLanguage.text("如视频号、小程序等"),
                    op: "add_by_other",
                    isOn: flags.addByOther
                ) { $0.addByOther = $1 }
            } header: {
                Text(AppLanguage.text("可通过以下方式添加我"))
            } footer: {
                Text(AppLanguage.text("关闭后，其他用户将不能通过上述方式添加你为朋友。"))
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle(AppLanguage.text("添加我的方式"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if loading || savingOp != nil {
                    ProgressView()
                } else {
                    Button {
                        Task { await loadFromServer() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(workspace?.phase != .connected)
                }
            }
        }
        .refreshable { await loadFromServer() }
        .task {
            if let initialProfile {
                profile = initialProfile
                flags = ServerPrivacyFlags(profile: initialProfile)
            }
            await loadFromServer()
        }
    }

    @ViewBuilder
    private func switchRow(
        title: String,
        subtitle: String?,
        op: String,
        isOn: Bool,
        apply: @escaping (inout ServerPrivacyFlags, Bool) -> Void
    ) -> some View {
        Toggle(isOn: Binding(
            get: { isOn },
            set: { next in Task { await saveSwitch(op: op, enabled: next, apply: apply) } }
        )) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(verbatim: title)
                    if savingOp == op {
                        ProgressView().controlSize(.mini)
                    }
                }
                if let subtitle, !subtitle.isEmpty {
                    Text(verbatim: subtitle)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
        }
        .tint(wechatGreen)
        .disabled(workspace?.phase != .connected || savingOp != nil || (loading && profile == nil))
    }

    private func loadFromServer() async {
        guard let workspace, workspace.phase == .connected else { return }
        loading = true
        errorMessage = nil
        defer { loading = false }
        switch await workspace.callMobileFeature("get_own_profile") {
        case .success(let reply):
            if let p = reply.ownProfile {
                profile = p
                flags = ServerPrivacyFlags(profile: p)
                onProfileUpdated?(p)
            }
        case .failure(let err):
            errorMessage = AppLanguage.text("未能读取服务器配置：") + err.message
        }
    }

    private func saveSwitch(
        op: String,
        enabled: Bool,
        apply: @escaping (inout ServerPrivacyFlags, Bool) -> Void
    ) async {
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("请先连接微信账号")
            return
        }
        let previous = flags
        apply(&flags, enabled)
        savingOp = op
        errorMessage = nil
        statusMessage = nil
        defer { savingOp = nil }
        switch await workspace.callMobileFeature("privacy_switch_action", params: [
            "op": op,
            "enabled": enabled,
        ]) {
        case .success:
            if case .success(let reply) = await workspace.callMobileFeature("get_own_profile"),
               let p = reply.ownProfile {
                profile = p
                flags = ServerPrivacyFlags(profile: p)
                onProfileUpdated?(p)
            }
            statusMessage = AppLanguage.text("已保存到微信服务器")
        case .failure(let err):
            flags = previous
            errorMessage = AppLanguage.text("保存失败：") + err.message
        }
    }
}

// MARK: - 按朋友权限显示好友列表 (FriendPermissionDirectoryPanel)

enum FriendPermissionFilter: String, CaseIterable, Identifiable {
    case chatsOnly
    case hideMyPosts
    case hideTheirPosts
    case fullAccess

    var id: Self { self }

    var title: String {
        switch self {
        case .chatsOnly: AppLanguage.text("仅聊天")
        case .hideMyPosts: AppLanguage.text("不让他（她）看")
        case .hideTheirPosts: AppLanguage.text("不看他（她）")
        case .fullAccess: AppLanguage.text("聊天、朋友圈等")
        }
    }

    var shortBadge: String {
        switch self {
        case .chatsOnly: AppLanguage.text("仅聊天")
        case .hideMyPosts: AppLanguage.text("不让他看")
        case .hideTheirPosts: AppLanguage.text("不看他")
        case .fullAccess: AppLanguage.text("全部权限")
        }
    }

    var footerHint: String {
        switch self {
        case .chatsOnly:
            AppLanguage.text("对方将无法看到你的朋友圈、状态、微信运动等动态，仅支持聊天。可点击右上角「+」批量添加，或左滑移出。")
        case .hideMyPosts:
            AppLanguage.text("列表中的朋友将看不到你发布的朋友圈和状态更新。可点击右上角「+」批量添加，或左滑移出。")
        case .hideTheirPosts:
            AppLanguage.text("你将不会在朋友圈看到列表中朋友的更新。可点击右上角「+」批量添加，或左滑移出。")
        case .fullAccess:
            AppLanguage.text("拥有聊天、朋友圈、微信运动等完整权限的好友。点击任意好友可调整其权限。")
        }
    }
}

@MainActor
struct FriendPermissionDirectoryPanel: View {
    let store: DemoStore
    let workspace: NativeWorkspace?
    var initialFilter: FriendPermissionFilter = .chatsOnly

    @State private var filter: FriendPermissionFilter = .chatsOnly
    @State private var query = ""
    @State private var syncing = false
    @State private var batchBusy = false
    @State private var showPicker = false
    @State private var statusText: String?
    @State private var errorText: String?
    @State private var initializedFilter = false

    private let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

    private var allRegularFriends: [Chat] {
        let own = workspace?.account ?? ""
        return (store.categorizedDirectory("")[.direct] ?? []).filter { chat in
            let p = store.snapshot.directory?.contacts[chat.id]
            return !chat.isKefuContact
                && !chat.id.hasSuffix("@openim")
                && p?.isWeComContact != true
                && p?.blocked != true
                && (own.isEmpty || chat.id.caseInsensitiveCompare(own) != .orderedSame)
        }
    }

    private func matches(_ chat: Chat, filter: FriendPermissionFilter) -> Bool {
        let fp = store.snapshot.directory?.contacts[chat.id]?.friendPrivacy ?? FriendPrivacy()
        switch filter {
        case .chatsOnly: return fp.chatsOnly
        case .hideMyPosts: return fp.hideMyPosts
        case .hideTheirPosts: return fp.hideTheirPosts
        case .fullAccess: return !fp.chatsOnly && !fp.hideMyPosts && !fp.hideTheirPosts
        }
    }

    private func count(for f: FriendPermissionFilter) -> Int {
        allRegularFriends.filter { matches($0, filter: f) }.count
    }

    private var filteredFriends: [Chat] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        return allRegularFriends.filter { chat in
            guard matches(chat, filter: filter) else { return false }
            guard !q.isEmpty else { return true }
            let title = store.currentTitle(chat)
            let p = store.snapshot.directory?.contacts[chat.id]
            return title.localizedStandardContains(q)
                || chat.id.localizedStandardContains(q)
                || (p?.nickname?.localizedStandardContains(q) == true)
                || (p?.alias?.localizedStandardContains(q) == true)
        }
    }

    private var candidateFriendsForAdd: [Chat] {
        allRegularFriends.filter { !matches($0, filter: filter) }
    }

    var body: some View {
        VStack(spacing: 0) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(FriendPermissionFilter.allCases) { item in
                        let selected = filter == item
                        Button {
                            filter = item
                        } label: {
                            HStack(spacing: 5) {
                                Text(item.title)
                                    .font(.subheadline.weight(selected ? .semibold : .regular))
                                Text("\(count(for: item))")
                                    .font(.caption.weight(.semibold))
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 1)
                                    .background(selected ? Color.white.opacity(0.25) : Color.secondary.opacity(0.14), in: Capsule())
                            }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 7)
                            .foregroundStyle(selected ? .white : .primary)
                            .background(selected ? wechatGreen : Color(.secondarySystemGroupedBackground), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
            }
            .background(Color(.systemGroupedBackground))

            List {
                if syncing || batchBusy {
                    Section {
                        HStack(spacing: 10) {
                            ProgressView()
                            Text(batchBusy ? AppLanguage.text("正在保存朋友权限到服务器…") : AppLanguage.text("正在从微信服务器同步好友权限…"))
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                if let errorText {
                    Section {
                        Label(errorText, systemImage: "exclamationmark.triangle.fill")
                            .font(.footnote)
                            .foregroundStyle(.red)
                    }
                } else if let statusText {
                    Section {
                        Text(statusText).font(.footnote).foregroundStyle(.secondary)
                    }
                }

                Section {
                    if filteredFriends.isEmpty {
                        ContentUnavailableView(
                            query.isEmpty ? AppLanguage.text("暂无此类权限的好友") : AppLanguage.text("没有匹配的好友"),
                            systemImage: "person.2.slash",
                            description: Text(filter.footerHint)
                        )
                    } else {
                        ForEach(filteredFriends) { chat in
                            let fp = store.snapshot.directory?.contacts[chat.id]?.friendPrivacy ?? FriendPrivacy()
                            Group {
                                if let workspace {
                                    NavigationLink {
                                        ContactPrivacyPanel(chat: chat, store: store, workspace: workspace)
                                    } label: {
                                        friendRow(chat: chat, privacy: fp)
                                    }
                                } else {
                                    friendRow(chat: chat, privacy: fp)
                                }
                            }
                            .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                                if filter != .fullAccess, workspace?.phase == .connected {
                                    Button(AppLanguage.text("移出"), role: .destructive) {
                                        Task { await applyPermission(to: [chat.id], enable: false) }
                                    }
                                }
                            }
                        }
                    }
                } header: {
                    Text("\(filter.title)（\(filteredFriends.count)）")
                } footer: {
                    if !filteredFriends.isEmpty {
                        Text(filter.footerHint)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .searchable(text: $query, prompt: AppLanguage.text("搜索好友备注、昵称或微信号"))
        }
        .navigationTitle(AppLanguage.text("按朋友权限查看"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if filter != .fullAccess {
                    Button {
                        showPicker = true
                    } label: {
                        Image(systemName: "plus")
                    }
                    .disabled(workspace?.phase != .connected || batchBusy || candidateFriendsForAdd.isEmpty)
                    .accessibilityLabel(AppLanguage.text("添加好友到此权限名单"))
                }
                Button {
                    Task { await syncFromServer() }
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
                .disabled(workspace?.phase != .connected || syncing)
            }
        }
        .sheet(isPresented: $showPicker) {
            FriendMultiPickerSheet(
                title: AppLanguage.text("添加到「\(filter.title)」"),
                confirmTitle: AppLanguage.text("保存"),
                candidates: candidateFriendsForAdd,
                store: store,
                workspace: workspace
            ) { selectedIDs in
                Task { await applyPermission(to: selectedIDs, enable: true) }
            }
        }
        .refreshable { await syncFromServer() }
        .task {
            if !initializedFilter {
                filter = initialFilter
                initializedFilter = true
            }
            await syncFromServer()
        }
    }

    @ViewBuilder
    private func friendRow(chat: Chat, privacy: FriendPrivacy) -> some View {
        HStack(spacing: 11) {
            Avatar(chat: chat, size: 38, store: store, workspace: workspace)
            VStack(alignment: .leading, spacing: 3) {
                Text(store.currentTitle(chat))
                    .font(.body)
                    .lineLimit(1)
                HStack(spacing: 5) {
                    if privacy.chatsOnly {
                        permissionBadge(AppLanguage.text("仅聊天"), color: .orange)
                    }
                    if privacy.hideMyPosts {
                        permissionBadge(AppLanguage.text("不让他看"), color: .purple)
                    }
                    if privacy.hideTheirPosts {
                        permissionBadge(AppLanguage.text("不看他"), color: .blue)
                    }
                    if !privacy.chatsOnly && !privacy.hideMyPosts && !privacy.hideTheirPosts {
                        Text(AppLanguage.text("聊天、朋友圈、微信运动等"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
            }
        }
        .padding(.vertical, 2)
    }

    private func permissionBadge(_ label: String, color: Color) -> some View {
        Text(label)
            .font(.caption2.weight(.medium))
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .foregroundStyle(color)
            .background(color.opacity(0.12), in: Capsule())
    }

    private func syncFromServer() async {
        guard let workspace, workspace.phase == .connected else { return }
        syncing = true
        errorText = nil
        defer { syncing = false }
        let ids = allRegularFriends.map(\.id)
        let batchSize = 100
        var updatedCount = 0
        if ids.isEmpty {
            if case .success(let reply) = await workspace.callMobileFeature("contact_privacy_batch_get", params: ["usernames": [String]()]),
               let batch = reply.contactPrivacyBatch {
                store.applyServerPrivacyBatch(batch)
            }
            return
        }
        var idx = 0
        while idx < ids.count {
            let end = min(idx + batchSize, ids.count)
            let slice = Array(ids[idx..<end])
            switch await workspace.callMobileFeature("contact_privacy_batch_get", params: ["usernames": slice]) {
            case .success(let reply):
                if let batch = reply.contactPrivacyBatch {
                    store.applyServerPrivacyBatch(batch)
                    updatedCount += batch.contacts.count
                }
            case .failure(let err):
                errorText = AppLanguage.text("同步好友权限失败：") + err.message
                return
            }
            idx = end
        }
        if updatedCount > 0 {
            statusText = AppLanguage.text("已从服务器同步 \(updatedCount) 位好友的权限状态")
        }
    }

    private func applyPermission(to usernames: [String], enable: Bool) async {
        guard let workspace, workspace.phase == .connected, !usernames.isEmpty else { return }
        batchBusy = true
        errorText = nil
        statusText = nil
        defer { batchBusy = false }
        var okCount = 0
        var lastErr: String?
        for user in usernames {
            var fp = store.snapshot.directory?.contacts[user]?.friendPrivacy ?? FriendPrivacy()
            switch filter {
            case .chatsOnly: fp.chatsOnly = enable
            case .hideMyPosts: fp.hideMyPosts = enable
            case .hideTheirPosts: fp.hideTheirPosts = enable
            case .fullAccess:
                fp.chatsOnly = false
                fp.hideMyPosts = false
                fp.hideTheirPosts = false
            }
            switch await workspace.callMobileFeature("contact_privacy_set", params: [
                "username": user,
                "chats_only": fp.chatsOnly,
                "hide_my_posts": fp.hideMyPosts,
                "hide_their_posts": fp.hideTheirPosts,
            ]) {
            case .success(let reply):
                if let state = reply.contactPrivacy {
                    store.updateCachedFriendPrivacy(
                        chatsOnly: state.chatsOnly,
                        hideMyPosts: state.hideMyPosts,
                        hideTheirPosts: state.hideTheirPosts,
                        for: user
                    )
                } else {
                    store.updateCachedFriendPrivacy(
                        chatsOnly: fp.chatsOnly,
                        hideMyPosts: fp.hideMyPosts,
                        hideTheirPosts: fp.hideTheirPosts,
                        for: user
                    )
                }
                okCount += 1
            case .failure(let err):
                lastErr = err.message
            }
        }
        if let lastErr {
            errorText = okCount > 0
                ? AppLanguage.text("部分保存成功（\(okCount)/\(usernames.count)），错误：") + lastErr
                : AppLanguage.text("保存失败：") + lastErr
        } else {
            statusText = enable
                ? AppLanguage.text("已将 \(okCount) 位好友保存到「\(filter.title)」")
                : AppLanguage.text("已移出「\(filter.title)」并同步到服务器")
        }
    }
}

// MARK: - 通讯录黑名单 (ContactBlacklistPanel)

@MainActor
struct ContactBlacklistPanel: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var query = ""
    @State private var syncing = false
    @State private var savingUser: String?
    @State private var showAddPicker = false
    @State private var pendingAddIDs: [String] = []
    @State private var showAddConfirm = false
    @State private var statusText: String?
    @State private var errorText: String?

    private var allContacts: [Chat] {
        let own = workspace?.account ?? ""
        let direct = (store.categorizedDirectory("")[.direct] ?? []).filter {
            !$0.isKefuContact && (own.isEmpty || $0.id.caseInsensitiveCompare(own) != .orderedSame)
        }
        let wecom = store.wecomDirectory("")
        var seen = Set<String>()
        var combined: [Chat] = []
        for c in direct + wecom where seen.insert(c.id).inserted {
            combined.append(c)
        }
        return combined
    }

    private var blockedContacts: [Chat] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        return allContacts.filter { chat in
            guard store.snapshot.directory?.contacts[chat.id]?.blocked == true else { return false }
            guard !q.isEmpty else { return true }
            let title = store.currentTitle(chat)
            let p = store.snapshot.directory?.contacts[chat.id]
            return title.localizedStandardContains(q)
                || chat.id.localizedStandardContains(q)
                || (p?.nickname?.localizedStandardContains(q) == true)
        }
    }

    private var unblockableCandidates: [Chat] {
        allContacts.filter { store.snapshot.directory?.contacts[$0.id]?.blocked != true }
    }

    var body: some View {
        List {
            if syncing || savingUser != nil {
                Section {
                    HStack(spacing: 10) {
                        ProgressView()
                        Text(savingUser != nil ? AppLanguage.text("正在同步黑名单更改到微信服务器…") : AppLanguage.text("正在从微信服务器同步黑名单…"))
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
            }
            if let errorText {
                Section {
                    Label(errorText, systemImage: "exclamationmark.triangle.fill")
                        .font(.footnote)
                        .foregroundStyle(.red)
                }
            } else if let statusText {
                Section {
                    Text(statusText).font(.footnote).foregroundStyle(.secondary)
                }
            }

            if blockedContacts.isEmpty {
                ContentUnavailableView(
                    query.isEmpty ? AppLanguage.text("通讯录黑名单为空") : AppLanguage.text("没有匹配的黑名单联系人"),
                    systemImage: "nosign",
                    description: Text(AppLanguage.text("加入黑名单后，你将不再收到对方的消息，并且你们互相看不到对方朋友圈的更新。可点击右上角「+」添加。"))
                )
            } else {
                Section {
                    ForEach(blockedContacts) { chat in
                        HStack(spacing: 11) {
                            NavigationLink {
                                DirectoryDetail(chat: chat, store: store, workspace: workspace)
                            } label: {
                                HStack(spacing: 11) {
                                    Avatar(chat: chat, size: 38, store: store, workspace: workspace)
                                    VStack(alignment: .leading, spacing: 2) {
                                        HStack(spacing: 6) {
                                            Text(store.currentTitle(chat))
                                                .font(.body)
                                                .lineLimit(1)
                                            if chat.id.hasSuffix("@openim") {
                                                WeComBadge(corpName: store.snapshot.directory?.contacts[chat.id]?.corpName)
                                            }
                                        }
                                        Text(verbatim: chat.id)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                    }
                                }
                            }
                            Spacer(minLength: 8)
                            Button(AppLanguage.text("移出")) {
                                Task { await setBlocked(usernames: [chat.id], blocked: false) }
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.small)
                            .disabled(workspace?.phase != .connected || savingUser != nil)
                        }
                        .padding(.vertical, 2)
                        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                            if workspace?.phase == .connected {
                                Button(AppLanguage.text("移出黑名单"), role: .destructive) {
                                    Task { await setBlocked(usernames: [chat.id], blocked: false) }
                                }
                            }
                        }
                    }
                } header: {
                    Text("\(AppLanguage.text("黑名单"))（\(blockedContacts.count)）")
                } footer: {
                    Text(AppLanguage.text("加入黑名单，你将不再收到对方的消息，并且你们互相看不到对方朋友圈的更新。"))
                }
            }
        }
        .listStyle(.insetGrouped)
        .searchable(text: $query, prompt: AppLanguage.text("搜索黑名单联系人"))
        .navigationTitle(AppLanguage.text("通讯录黑名单"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                Button {
                    showAddPicker = true
                } label: {
                    Image(systemName: "plus")
                }
                .disabled(workspace?.phase != .connected || savingUser != nil || unblockableCandidates.isEmpty)
                .accessibilityLabel(AppLanguage.text("添加联系人到黑名单"))

                Button {
                    Task { await syncFromServer() }
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
                .disabled(workspace?.phase != .connected || syncing)
            }
        }
        .sheet(isPresented: $showAddPicker) {
            FriendMultiPickerSheet(
                title: AppLanguage.text("选择加入黑名单的联系人"),
                confirmTitle: AppLanguage.text("加入黑名单"),
                candidates: unblockableCandidates,
                store: store,
                workspace: workspace
            ) { selectedIDs in
                pendingAddIDs = selectedIDs
                showAddConfirm = !selectedIDs.isEmpty
            }
        }
        .confirmationDialog(
            AppLanguage.text("确认加入黑名单？"),
            isPresented: $showAddConfirm,
            titleVisibility: .visible
        ) {
            Button(AppLanguage.text("确认加入（\(pendingAddIDs.count) 人）"), role: .destructive) {
                let ids = pendingAddIDs
                pendingAddIDs = []
                Task { await setBlocked(usernames: ids, blocked: true) }
            }
            Button(AppLanguage.text("取消"), role: .cancel) { pendingAddIDs = [] }
        } message: {
            Text(AppLanguage.text("加入黑名单后，你将不再收到对方的消息，并且互相看不到对方朋友圈的更新。"))
        }
        .refreshable { await syncFromServer() }
        .task { await syncFromServer() }
    }

    private func syncFromServer() async {
        guard let workspace, workspace.phase == .connected else { return }
        syncing = true
        errorText = nil
        defer { syncing = false }
        let regularIDs = allContacts.map(\.id).filter { !$0.hasSuffix("@openim") }
        let batchSize = 100
        var idx = 0
        while idx < regularIDs.count {
            let end = min(idx + batchSize, regularIDs.count)
            let slice = Array(regularIDs[idx..<end])
            switch await workspace.callMobileFeature("contact_privacy_batch_get", params: ["usernames": slice]) {
            case .success(let reply):
                if let batch = reply.contactPrivacyBatch {
                    store.applyServerPrivacyBatch(batch)
                }
            case .failure(let err):
                errorText = AppLanguage.text("同步黑名单失败：") + err.message
                return
            }
            idx = end
        }
        await workspace.syncOpenIMContacts()
    }

    private func setBlocked(usernames: [String], blocked: Bool) async {
        guard let workspace, workspace.phase == .connected, !usernames.isEmpty else { return }
        errorText = nil
        statusText = nil
        var okCount = 0
        var lastErr: String?
        for user in usernames {
            savingUser = user
            switch await workspace.callMobileFeature("contact_block_set", params: [
                "username": user,
                "blocked": blocked,
            ]) {
            case .success(let reply):
                let verified = reply.contactBlock?.blocked ?? blocked
                store.updateCachedBlocked(verified, for: user)
                okCount += 1
            case .failure(let err):
                lastErr = err.message
            }
        }
        savingUser = nil
        if let lastErr {
            errorText = AppLanguage.text("更新黑名单失败：") + lastErr
        } else {
            statusText = blocked
                ? AppLanguage.text("已将 \(okCount) 位联系人加入黑名单并同步到服务器")
                : AppLanguage.text("已移出黑名单并同步到服务器")
        }
    }
}

// MARK: - 通用好友多选弹层 (FriendMultiPickerSheet)

@MainActor
struct FriendMultiPickerSheet: View {
    let title: String
    let confirmTitle: String
    let candidates: [Chat]
    let store: DemoStore
    let workspace: NativeWorkspace?
    let onConfirm: ([String]) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var selected: Set<String> = []

    private let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

    private var visibleCandidates: [Chat] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return candidates }
        return candidates.filter { chat in
            let title = store.currentTitle(chat)
            let p = store.snapshot.directory?.contacts[chat.id]
            return title.localizedStandardContains(q)
                || chat.id.localizedStandardContains(q)
                || (p?.nickname?.localizedStandardContains(q) == true)
        }
    }

    var body: some View {
        NavigationStack {
            List {
                if visibleCandidates.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("没有可选的好友"),
                        systemImage: "person.2"
                    )
                } else {
                    ForEach(visibleCandidates) { chat in
                        let isSelected = selected.contains(chat.id)
                        Button {
                            if isSelected { selected.remove(chat.id) } else { selected.insert(chat.id) }
                        } label: {
                            HStack(spacing: 11) {
                                Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                                    .font(.title3)
                                    .foregroundStyle(isSelected ? wechatGreen : .secondary)
                                Avatar(chat: chat, size: 36, store: store, workspace: workspace)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(store.currentTitle(chat))
                                        .foregroundStyle(.primary)
                                        .lineLimit(1)
                                    if let summary = store.snapshot.directory?.contacts[chat.id]?.friendPrivacySummary {
                                        Text(summary)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                Spacer()
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .searchable(text: $query, prompt: AppLanguage.text("搜索好友"))
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(selected.isEmpty ? confirmTitle : "\(confirmTitle)（\(selected.count)）") {
                        let chosen = Array(selected)
                        dismiss()
                        onConfirm(chosen)
                    }
                    .disabled(selected.isEmpty)
                    .tint(wechatGreen)
                }
            }
        }
    }
}

// MARK: - 消息提醒中心 (MsgRemind)

@MainActor
struct MsgRemindCenterPanel: View {
    let workspace: NativeWorkspace?

    @State private var items: [MsgRemindItemPayload] = []
    @State private var loading = false
    @State private var errorMessage: String?

    var body: some View {
        List {
            if loading {
                ProgressView(AppLanguage.text("正在加载提醒…"))
            } else if items.isEmpty {
                ContentUnavailableView(
                    AppLanguage.text("暂无待处理提醒"),
                    systemImage: "bell.badge",
                    description: Text(errorMessage ?? AppLanguage.text("可在聊天内长按任意消息选择「稍后提醒」。"))
                )
            } else {
                ForEach(Array(items.enumerated()), id: \.offset) { _, it in
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text(it.title.isEmpty ? AppLanguage.text("消息提醒") : it.title)
                                .font(.headline)
                            Spacer()
                            if it.triggerTime > 0 {
                                Text(Date(timeIntervalSince1970: TimeInterval(it.triggerTime)), style: .relative)
                                    .font(.caption)
                                    .foregroundStyle(.teal)
                            }
                        }
                        if !it.desc.isEmpty {
                            Text(it.desc).font(.subheadline).foregroundStyle(.secondary).lineLimit(2)
                        }
                        if !it.chatName.isEmpty {
                            Text(it.chatName).font(.caption2).foregroundStyle(.tertiary)
                        }
                    }
                    .padding(.vertical, 3)
                }
            }
        }
        .navigationTitle(AppLanguage.text("消息提醒"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button(AppLanguage.text("清空"), role: .destructive) {
                    Task { await clearAll() }
                }
                .disabled(items.isEmpty)
            }
        }
        .refreshable { await load() }
        .task { await load() }
    }

    private func load() async {
        guard let workspace, workspace.phase == .connected else { return }
        loading = true
        defer { loading = false }
        switch await workspace.callMobileFeature("msg_remind_action", params: ["op": "list"]) {
        case .success(let reply):
            items = reply.msgRemind?.items ?? []
        case .failure(let err):
            errorMessage = err.message
        }
    }

    private func clearAll() async {
        guard let workspace, workspace.phase == .connected else { return }
        _ = await workspace.callMobileFeature("msg_remind_action", params: ["op": "clear"])
        items = []
    }
}
