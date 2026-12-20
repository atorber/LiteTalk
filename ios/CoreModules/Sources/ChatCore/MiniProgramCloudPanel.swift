#if canImport(WebKit) && canImport(SwiftUI)
import SwiftUI

/// Created by the native capsule menu, never by a JS api. The presenting
/// workspace's lease is captured before the sheet opens, not after a reload.
@MainActor
final class MiniProgramCloudReview {
    let session: MiniProgramSessionHandle
    let runtime: UUID
    let game: Bool
    let current: @MainActor () -> Bool
    var approval: MiniProgramCloudBinding?

    init(session: MiniProgramSessionHandle, runtime: UUID, game: Bool, current: @escaping @MainActor () -> Bool) {
        self.session = session
        self.runtime = runtime
        self.game = game
        self.current = current
    }
}

@MainActor
struct MiniProgramCloudPanel: View {
    private typealias Grant = MiniProgramCloudBinding
    let review: MiniProgramCloudReview
    let activeEnvironment: String?
    var wechatCloudActive: Bool = false
    let disconnect: @MainActor () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var gateway: String = ""
    @State private var useLogin = false
    @State private var publicKey = ""
    @State private var functions = ""
    @State private var services = ""
    @State private var collections = ""
    @State private var bucket = ""
    @State private var allowWrites = false
    @State private var snapshotWatch = false
    @State private var publicGateway = ""
    @State private var socketHost = ""
    @State private var socketService = ""

    private var endpoints: [Grant.Endpoint] { Grant.endpoints(review.session) }
    private var endpoint: Grant.Endpoint? {
        gateway.isEmpty ? endpoints.first : endpoints.first { $0.origin.absoluteString == gateway }
    }

    private func names(_ field: String) -> Set<String> {
        Set(field.split { $0.isWhitespace || $0 == "," || $0 == "，" }.map(String.init))
    }

    private var selection: Grant? {
        guard let endpoint else { return nil }
        let storage = bucket.trimmingCharacters(in: .whitespacesAndNewlines)
        let auth: Grant.Identity = useLogin ? .existingWeChatUser : .publicAccess(publicKey)
        return Grant(
            session: review.session, endpoint: endpoint, identity: auth,
            functions: names(functions), services: names(services), collections: names(collections),
            bucket: storage.isEmpty ? nil : storage,
            allowWrites: allowWrites && (!names(collections).isEmpty || !storage.isEmpty),
            allowSnapshotWatch: snapshotWatch && !names(collections).isEmpty,
            gatewayHost: publicGateway.isEmpty ? nil : publicGateway,
            socketHost: socketHost.isEmpty ? nil : socketHost,
            socketService: socketHost.isEmpty ? nil : socketService, game: review.game)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("当前小程序") {
                    Text(review.session.launchInfo.appId).font(.body.monospaced())
                    if wechatCloudActive {
                        Text("已接入微信原生云开发 (qbase_commapi)")
                        if let activeEnvironment, !activeEnvironment.isEmpty {
                            Text("当前环境：\(activeEnvironment)").font(.footnote).foregroundStyle(.secondary)
                        }
                    } else if let activeEnvironment {
                        Text("本次授权：\(activeEnvironment)")
                        Button("断开云开发", role: .destructive) {
                            disconnect()
                            dismiss()
                        }
                        Text("立即停止后续调用，已提交的操作不会被撤回。").font(.footnote)
                    } else if MiniProgramPublicLibStore.shared.text(for: "WACloud.js") != nil {
                        Text("已加载配套的云开发 SDK，不启用兼容接入。")
                    } else if endpoints.isEmpty {
                        Text("没有可用的 CloudBase 环境。仅支持已登记对应 HTTPS 网关的在线小程序，不能从页面指定网关。")
                        Text("请由开发者在 request 合法域名中登记完整网关域名，例如 https://环境ID.api.tcloudbasegateway.com。")
                            .font(.footnote)
                    }
                }
                if activeEnvironment == nil, MiniProgramPublicLibStore.shared.text(for: "WACloud.js") == nil,
                    let endpoint
                {
                    setup(endpoint)
                }
            }
            .formStyle(.grouped)
            .navigationTitle("云开发")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
            }
            #if os(iOS)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            #elseif os(macOS)
            .frame(minWidth: 490, minHeight: 520)
            #endif
        }
    }

    @ViewBuilder
    private func setup(_ endpoint: Grant.Endpoint) -> some View {
        Section("CloudBase 兼容接入") {
            if endpoints.count > 1 {
                Picker(
                    "环境",
                    selection: Binding(
                        get: { endpoint.origin.absoluteString },
                        set: {
                            gateway = $0
                            socketHost = ""
                            socketService = ""
                            publicGateway = ""
                            snapshotWatch = false
                            publicKey = ""
                        })
                ) {
                    ForEach(endpoints, id: \.self) { item in
                        Text(item.origin.host ?? item.env).tag(item.origin.absoluteString)
                    }
                }
            }
            Text(endpoint.origin.absoluteString).font(.footnote.monospaced())
            if review.game {
                Text("小游戏仅支持公开身份读取指定集合。每次调用指定的云函数或云托管服务需另行确认。不能使用微信身份源、云存储或数据库写入。")
                    .font(.footnote)
            } else {
                Toggle("登录已有的微信身份源账号", isOn: $useLogin)
                    .onChange(of: useLogin) { _, _ in publicKey = "" }
            }
            if useLogin {
                Text("需已配置该 AppID 的身份源。首次使用时另行确认，不注册新用户，也不切换为匿名访问。")
                    .font(.footnote)
            } else {
                SecureField("Publishable Key", text: $publicKey)
                Text("仅填写该环境的客户端公开密钥，按公开权限访问。请勿输入管理员密钥、AppSecret 或登录令牌。")
                    .font(.footnote)
                if !publicKey.isEmpty, !endpoint.acceptsPublishableKey(publicKey) {
                    Text("不是此网关匹配的有效格式，请检查环境与密钥类型。").foregroundStyle(.red).font(.footnote)
                }
            }
        }
        Section("仅开放指定资源") {
            TextField("云函数名", text: $functions)
            TextField("云托管服务名", text: $services)
                .onChange(of: services) { _, _ in
                    if !names(services).contains(socketService) { socketService = ""; socketHost = "" }
                }
            TextField("数据库集合名", text: $collections)
            if !review.game { TextField("云存储桶全名（含数字后缀）", text: $bucket) }
            Text("至少填写一项。名称用逗号分隔，每类最多 24 个，只支持字母、数字、短横线和下划线。" + (review.game ? "" : "存储桶限一个，传输域名也需已登记。"))
                .font(.footnote)
            let storage = bucket.trimmingCharacters(in: .whitespacesAndNewlines)
            if !storage.isEmpty, !Grant.hasStorageDomain(review.session.metadata, bucket: storage, upload: false) {
                Text("未登记此桶的下载域名，无法下载或取得临时链接。").font(.footnote).foregroundStyle(.secondary)
            }
            if allowWrites, !storage.isEmpty,
                !Grant.hasStorageDomain(review.session.metadata, bucket: storage, upload: true)
            {
                Text("未登记此桶的上传域名，无法上传文件。").font(.footnote).foregroundStyle(.secondary)
            }
            if !names(collections).isEmpty {
                Toggle("允许定时读取集合快照", isOn: $snapshotWatch)
                Text("兼容 watch，不是实时推送。每个监听首次读取后每隔 15 秒刷新，最多 4 个监听，每次最多 100 条，可能产生费用。")
                    .font(.footnote)
            }
            if !review.game && (!names(collections).isEmpty || !bucket.isEmpty) {
                Toggle("允许申请数据库和文件写入", isOn: $allowWrites)
                Text("每次修改数据库、上传或删除文件仍需确认。").font(.footnote)
            }
        }
        if !review.game { publicRoutes }
        Section {
            Text("仅用于你有权使用的环境。重新打开会执行小程序的启动逻辑。已允许的云函数和云托管服务可能直接改变云端数据。")
            Text("授权不保存，切到后台、再次加载或关闭时失效。").font(.footnote)
            Button("仅本次启用并重新打开") {
                guard let grant = selection, review.current() else { return }
                review.approval = grant
                publicKey = ""
                dismiss()
            }
            .disabled(selection == nil)
        }
    }

    @ViewBuilder
    private var publicRoutes: some View {
        let sockets = Grant.publicHosts(review.session.metadata, socket: true)
        let gateways = Grant.publicHosts(review.session.metadata, socket: false)
        if !gateways.isEmpty || (!sockets.isEmpty && !names(services).isEmpty) {
            Section("已登记的公开服务") {
                if !gateways.isEmpty {
                    Picker("同域 HTTPS 网关", selection: $publicGateway) {
                        Text("不启用").tag("")
                        ForEach(gateways, id: \.self) { Text($0).tag($0) }
                    }
                }
                if !sockets.isEmpty && !names(services).isEmpty {
                    Picker("云托管 WSS 域名", selection: $socketHost) {
                        Text("不启用").tag("")
                        ForEach(sockets, id: \.self) { Text($0).tag($0) }
                    }
                    if !socketHost.isEmpty {
                        Picker("对应的服务", selection: $socketService) {
                            Text("请选择服务").tag("")
                            ForEach(names(services).sorted(), id: \.self) { Text($0).tag($0) }
                        }
                    }
                }
                Text("仅用于已开放公网的服务。请核对域名与服务的对应关系。不会携带微信身份、访问令牌或 Cookie，也不转发至其他域名。")
                    .font(.footnote)
            }
        }
    }
}
#endif
