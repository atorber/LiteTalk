package dev.agentwechat.litetalk.radar

import dev.agentwechat.litetalk.i18n.tr

/**
 * 群聊目录面板的纯状态：已加载的全部群聊、加载中/错误、搜索词、正在切换保存状态的账号、
 * 以及需要弹出的错误提示。所有转移都是 copy()，方便宿主单测。
 */
internal data class GroupDirectoryState(
    val groups: List<DirectoryGroup> = emptyList(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val errorMessage: String? = null,
    val query: String = "",
    val toggling: Set<String> = emptySet(),
    val dialogMessage: String? = null,
) {
    val visibleGroups: List<DirectoryGroup>
        get() = groups.filter { it.matches(query) }

    val unsavedCount: Int
        get() = visibleGroups.count { it.savedToContacts == false }

    val summary: String?
        get() = groupDirectorySummary(visibleGroups)

    fun loadingStarted(): GroupDirectoryState = copy(loading = true, errorMessage = null)

    fun loaded(groups: List<DirectoryGroup>): GroupDirectoryState =
        copy(groups = groups, loading = false, loaded = true, errorMessage = null)

    fun loadFailed(message: String): GroupDirectoryState =
        copy(loading = false, loaded = true, errorMessage = message)

    fun queryChanged(query: String): GroupDirectoryState = copy(query = query)

    fun toggleStarted(id: String): GroupDirectoryState =
        if (id in toggling) this else copy(toggling = toggling + id)

    fun toggleSucceeded(id: String, saved: Boolean): GroupDirectoryState = copy(
        groups = groups.map { if (it.id == id) it.copy(savedToContacts = saved) else it },
        toggling = toggling - id,
    )

    fun toggleFailed(id: String, message: String): GroupDirectoryState = copy(
        toggling = toggling - id,
        dialogMessage = message,
    )

    fun dismissDialog(): GroupDirectoryState = copy(dialogMessage = null)
}

/** 
 * 与 iOS 一致：只有存在未保存到通讯录的群聊时才显示统计头；统计的是当前搜索过滤后的行。
 */
internal fun groupDirectorySummary(groups: List<DirectoryGroup>): String? {
    val unsaved = groups.count { it.savedToContacts == false }
    if (unsaved == 0) return null
    return tr("共 {0} 个群聊，其中 {1} 个未保存到通讯录", groups.size, unsaved)
}

/** 只有 @chatroom 账号才有 savedToContacts（Rust 对其他群类型不提供该字段），才显示保存/移出操作。 */
internal fun canToggleGroupSaved(group: DirectoryGroup): Boolean =
    group.savedToContacts != null && validGroupRoomId(group.id)
