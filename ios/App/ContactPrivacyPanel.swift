import SwiftUI

@MainActor
struct ContactPrivacyPanel: View {
    let chat: Chat
    let store: DemoStore
    let workspace: NativeWorkspace

    @State private var draft = FriendPrivacy()
    @State private var baseline = FriendPrivacy()
    @State private var loading = false
    @State private var saving = false
    @State private var errorText: String?
    @State private var savedNote: String?

    private let green = Color(red: 0.03, green: 0.76, blue: 0.38)

    private var changed: Bool { draft != baseline }

    var body: some View {
        List {
            Section {
                scopeRow(AppLanguage.text("聊天、朋友圈、微信运动等"), selected: !draft.chatsOnly) {
                    draft.chatsOnly = false
                }
                scopeRow(AppLanguage.text("仅聊天"), selected: draft.chatsOnly) {
                    draft.chatsOnly = true
                }
            } header: {
                Text(AppLanguage.text("设置朋友权限"))
            }

            if !draft.chatsOnly {
                Section {
                    Toggle(AppLanguage.text("不让他（她）看"), isOn: $draft.hideMyPosts)
                        .tint(green)
                    Toggle(AppLanguage.text("不看他（她）"), isOn: $draft.hideTheirPosts)
                        .tint(green)
                } header: {
                    Text(AppLanguage.text("朋友圈和状态"))
                }
            }

            Section {
                if loading { ProgressView() }
                if let errorText {
                    Text(verbatim: errorText).font(.footnote).foregroundStyle(.red)
                    Button(AppLanguage.text("重试")) { Task { await load() } }
                        .disabled(loading || saving)
                }
                if let savedNote {
                    Text(verbatim: savedNote).font(.footnote).foregroundStyle(.secondary)
                }
            }
        }
        .navigationTitle(AppLanguage.text("朋友权限"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                if saving {
                    ProgressView()
                } else {
                    Button(AppLanguage.text("保存")) { Task { await save() } }
                        .disabled(!changed || loading)
                }
            }
        }
        .task { await load() }
    }

    private func scopeRow(_ title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack {
                Text(verbatim: title).foregroundStyle(.primary)
                Spacer()
                if selected {
                    Image(systemName: "checkmark").foregroundStyle(green).fontWeight(.semibold)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(saving)
    }

    private func apply(_ state: ContactPrivacyStatePayload) {
        let value = FriendPrivacy(chatsOnly: state.chatsOnly, hideMyPosts: state.hideMyPosts, hideTheirPosts: state.hideTheirPosts)
        draft = value
        baseline = value
    }

    private func load() async {
        guard !loading, !saving else { return }
        loading = true
        errorText = nil
        savedNote = nil
        defer { loading = false }
        let result = await workspace.callMobileFeature("contact_privacy_get", params: ["username": chat.id])
        switch result {
        case .success(let reply):
            if let state = reply.contactPrivacy {
                apply(state)
            } else {
                errorText = AppLanguage.text("未能读取朋友权限，请重试")
            }
        case .failure(let error):
            errorText = error.message
        }
    }

    private func save() async {
        guard !saving, changed else { return }
        saving = true
        errorText = nil
        savedNote = nil
        defer { saving = false }
        let wanted = draft
        let result = await workspace.callMobileFeature("contact_privacy_set", params: [
            "username": chat.id,
            "chats_only": wanted.chatsOnly,
            "hide_my_posts": wanted.hideMyPosts,
            "hide_their_posts": wanted.hideTheirPosts,
        ])
        switch result {
        case .success(let reply):
            if let state = reply.contactPrivacy {
                apply(state)
                store.updateCachedFriendPrivacy(chatsOnly: state.chatsOnly, hideMyPosts: state.hideMyPosts,
                                                hideTheirPosts: state.hideTheirPosts, for: chat.id)
                savedNote = AppLanguage.text("已保存")
            } else {
                errorText = AppLanguage.text("保存未获确认，请重试")
            }
        case .failure(let error):
            errorText = error.message
        }
    }
}
