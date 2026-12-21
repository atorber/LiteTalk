package dev.agentwechat.litetalk.official

import java.util.Locale

/** 公众号账号的识别与分组。 */
object OfficialAccounts {
    const val BUSINESS_PREFIX = "gh_"
    const val MAX_SUFFIX_LENGTH = 125

    /**
     * 是否为公众号 / 服务号候选账号。
     *
     * 镜像 rust `directory::business_candidate`：gh_ 前缀，剩余 1..125 个 [A-Za-z0-9_] 字符。
     * 内置联系人（filehelper 等）都不以 gh_ 开头，无需额外排除。
     */
    fun isBusinessCandidate(id: String): Boolean {
        if (!id.startsWith(BUSINESS_PREFIX)) return false
        val suffix = id.substring(BUSINESS_PREFIX.length)
        if (suffix.isEmpty() || suffix.length > MAX_SUFFIX_LENGTH) return false
        return suffix.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }
    }

    /** businessKind → 业务类型：service 为服务号，official 为订阅号，其余归为 OTHER。 */
    fun classify(businessKind: String?): OfficialAccountKind = when (businessKind?.trim()?.lowercase(Locale.ROOT)) {
        "service" -> OfficialAccountKind.SERVICE
        "official" -> OfficialAccountKind.SUBSCRIPTION
        else -> OfficialAccountKind.OTHER
    }

    /** 通讯录资料行 → 订阅列表行。 */
    fun accountOf(profile: OfficialContactProfile): OfficialAccount =
        OfficialAccount(id = profile.id, title = profile.title, kind = classify(profile.businessKind))

    /**
     * 按业务类型分组并去重。
     *
     * 对齐 iOS：服务号单独一组；订阅号一组里包含 official 以及其余 gh_ 账号（iOS 会把
     * 会话列表里的其他 gh_ 账号并入订阅号），且不会重复出现在服务号里。
     */
    fun partition(accounts: List<OfficialAccount>): OfficialAccountLists {
        val seen = HashSet<String>()
        val unique = accounts.filter { seen.add(it.id) }
        val service = unique.filter { it.kind == OfficialAccountKind.SERVICE }
        val serviceIds = service.mapTo(HashSet()) { it.id }
        val subscription = unique.filter { it.kind != OfficialAccountKind.SERVICE && it.id !in serviceIds }
        return OfficialAccountLists(service = service, subscription = subscription)
    }

    /** 按展示名做大小写不敏感的包含过滤（对齐 iOS 的 localizedStandardContains）。 */
    fun filter(accounts: List<OfficialAccount>, query: String): List<OfficialAccount> {
        val needle = query.trim()
        if (needle.isEmpty()) return accounts
        return accounts.filter { it.title.contains(needle, ignoreCase = true) }
    }
}
