package dev.agentwechat.litetalk.services

import dev.agentwechat.litetalk.i18n.tr
import java.net.URI

/** 红包封面：故事解析与安全外链判断（纯 Kotlin，可宿主单测）。 */
internal object RedPacketCoverRules {
    fun isWebUrl(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return false
        return try {
            val uri = URI(text)
            val scheme = uri.scheme?.lowercase()
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun webUrl(raw: String?): String? = raw?.trim()?.takeIf(::isWebUrl)

    /** 点封面时优先使用 packetId 查故事，没有才退回 coverId。 */
    fun lookupId(cover: RedPacketCover): String =
        cover.packetId?.trim()?.takeIf { it.isNotEmpty() } ?: cover.coverId.trim()

    /** 按 ID 进入时不请求故事（cover=null 时才直接用输入 ID 查）。 */
    fun storyLookupId(cover: RedPacketCover?, requestedId: String?): String? {
        if (cover == null) return requestedId?.trim()?.takeIf { it.isNotEmpty() }
        return cover.packetId?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun claimButtonText(cover: RedPacketCover): String {
        val custom = cover.buttonText?.trim().orEmpty()
        return custom
    }
}

/** 发票抬头：本地缓存 / 云端合并、类型归一与开票文本字段。 */
internal object InvoiceTitleRules {
    const val LOCAL_ID_MASK: Long = 0x4000_0000L
    const val LOCAL_ID_FLOOR: Long = 1_000_000_000L
    const val MAX_TITLE_LENGTH: Int = 200

    fun isPersonalType(raw: String): Boolean {
        val normalized = raw.trim().lowercase()
        return normalized == "1" || normalized == "personal" || normalized == "个人"
    }

    fun isLocalId(id: Long): Boolean = id >= LOCAL_ID_FLOOR

    fun newLocalId(epochSeconds: Long): Long =
        (epochSeconds and 0xFFFF_FFFFL) or LOCAL_ID_MASK

    fun normalize(item: InvoiceTitle): InvoiceTitle = item.copy(
        titleType = if (isPersonalType(item.titleType)) "1" else "0",
        title = item.title.trim(),
        taxNumber = item.taxNumber.trim(),
        companyAddress = item.companyAddress.trim(),
        telephone = item.telephone.trim(),
        bankName = item.bankName.trim(),
        bankAccount = item.bankAccount.trim(),
        email = item.email.trim(),
    )

    fun canSave(item: InvoiceTitle): Boolean {
        val title = item.title.trim()
        return title.isNotEmpty() && title.length <= MAX_TITLE_LENGTH
    }

    /** 本地临时 id 不送回云端；编辑云端抬头仍带原 id。 */
    fun serverPayload(item: InvoiceTitle): InvoiceTitle =
        if (isLocalId(item.id)) item.copy(id = 0) else item

    /** 云端列表成功时以云端为准，只保留云端没有同抬头/税号的本地纯缓存。 */
    fun mergeServer(existing: List<InvoiceTitle>, server: List<InvoiceTitle>): List<InvoiceTitle> {
        val serverKeys = server.map { it.title.trim() to it.taxNumber.trim() }.toSet()
        val localOnly = existing.filter { item ->
            isLocalId(item.id) && (item.title.trim() to item.taxNumber.trim()) !in serverKeys
        }
        return server + localOnly
    }

    fun upsert(items: List<InvoiceTitle>, item: InvoiceTitle): List<InvoiceTitle> {
        val index = items.indexOfFirst { it.id == item.id }
        if (index < 0) return listOf(item) + items
        return items.toMutableList().also { it[index] = item }
    }

    fun remove(items: List<InvoiceTitle>, id: Long): List<InvoiceTitle> = items.filterNot { it.id == id }

    /** 详情里展示的抬头字段；Type 的值是 "personal" | "unit" 供界面本地化。 */
    fun detailFields(item: InvoiceTitle): List<Pair<InvoiceField, String>> {
        val fields = mutableListOf<Pair<InvoiceField, String>>()
        fields += InvoiceField.Type to if (isPersonalType(item.titleType)) "personal" else "unit"
        fields += InvoiceField.Name to item.title.trim()
        if (item.taxNumber.isNotBlank()) fields += InvoiceField.TaxNumber to item.taxNumber.trim()
        if (item.companyAddress.isNotBlank()) fields += InvoiceField.Address to item.companyAddress.trim()
        if (item.telephone.isNotBlank()) fields += InvoiceField.Telephone to item.telephone.trim()
        if (item.bankName.isNotBlank()) fields += InvoiceField.BankName to item.bankName.trim()
        if (item.bankAccount.isNotBlank()) fields += InvoiceField.BankAccount to item.bankAccount.trim()
        if (item.email.isNotBlank()) fields += InvoiceField.Email to item.email.trim()
        return fields
    }

    /** 开票二维码内容字段；空字段不出现，地址与电话用单个空格拼成一行。 */
    fun qrFields(item: InvoiceTitle): List<Pair<InvoiceQrField, String>> {
        val fields = mutableListOf<Pair<InvoiceQrField, String>>()
        if (item.title.isNotBlank()) fields += InvoiceQrField.Name to item.title.trim()
        if (item.taxNumber.isNotBlank()) fields += InvoiceQrField.TaxNumber to item.taxNumber.trim()
        val addressPhone = listOf(item.companyAddress.trim(), item.telephone.trim())
            .filter { it.isNotEmpty() }.joinToString(" ")
        if (addressPhone.isNotEmpty()) fields += InvoiceQrField.AddressPhone to addressPhone
        val bankLine = listOf(item.bankName.trim(), item.bankAccount.trim())
            .filter { it.isNotEmpty() }.joinToString(" ")
        if (bankLine.isNotEmpty()) fields += InvoiceQrField.BankAccount to bankLine
        if (item.email.isNotBlank()) fields += InvoiceQrField.Email to item.email.trim()
        return fields
    }

    /** 详情里“一键复制完整开票文本”的纯文本（与 iOS formattedInvoiceText 一致）。 */
    fun formattedText(item: InvoiceTitle): String = detailFields(item).map { (field, value) ->
        when (field) {
            InvoiceField.Type -> tr("抬头类型：{0}", if (isPersonalType(value)) tr("个人") else tr("单位"))
            InvoiceField.Name -> tr("抬头名称：{0}", value)
            InvoiceField.TaxNumber -> tr("税号：{0}", value)
            InvoiceField.Address -> tr("单位地址：{0}", value)
            InvoiceField.Telephone -> tr("电话号码：{0}", value)
            InvoiceField.BankName -> tr("开户银行：{0}", value)
            InvoiceField.BankAccount -> tr("银行账号：{0}", value)
            InvoiceField.Email -> tr("电子邮箱：{0}", value)
        }
    }.joinToString("\n")

    /** 开票二维码载荷：名称、税号、地址电话、开户行及账号、邮箱（空字段不出现）。 */
    fun qrPayload(item: InvoiceTitle): String = qrFields(item).map { (field, value) ->
        when (field) {
            InvoiceQrField.Name -> tr("名称：{0}", value)
            InvoiceQrField.TaxNumber -> tr("税号：{0}", value)
            InvoiceQrField.AddressPhone -> tr("地址电话：{0}", value)
            InvoiceQrField.BankAccount -> tr("开户行及账号：{0}", value)
            InvoiceQrField.Email -> tr("邮箱：{0}", value)
        }
    }.joinToString("\n")
}

/** 服务通知管理：账号来源提示、搜索合并、本地拒收集合与已知账号缓存。 */
internal object SubscribeMsgRules {
    const val MAX_USERNAME_LENGTH: Int = 128

    fun normalizeUsername(raw: String): String = raw.trim()

    fun isValidUsername(raw: String): Boolean {
        val normalized = normalizeUsername(raw)
        return normalized.isNotEmpty() && normalized.length <= MAX_USERNAME_LENGTH
    }

    fun kindOf(username: String): ServiceSenderKind = when {
        username.endsWith("@app") -> ServiceSenderKind.MiniProgram
        username.startsWith("gh_") -> ServiceSenderKind.ServiceAccount
        else -> ServiceSenderKind.ServiceNotice
    }

    fun markRejected(rejected: Set<String>, username: String, reject: Boolean): Set<String> {
        val normalized = normalizeUsername(username)
        if (normalized.isEmpty()) return rejected
        return if (reject) rejected + normalized else rejected - normalized
    }

    fun upsertKnown(
        known: List<KnownServiceSender>,
        username: String,
        displayName: String? = null,
    ): List<KnownServiceSender> {
        val normalized = normalizeUsername(username)
        if (normalized.isEmpty()) return known
        val name = displayName?.trim()?.takeIf { it.isNotEmpty() }
        val index = known.indexOfFirst { it.username == normalized }
        if (index < 0) {
            return known + KnownServiceSender(normalized, name ?: normalized)
        }
        return known.toMutableList().also {
            it[index] = it[index].copy(displayName = name ?: it[index].displayName)
        }
    }

    /** 目录 -> 已知缓存 -> 已拒收集合 合并，按显示名/账号筛选；拒收状态实时派生。 */
    fun mergeCandidates(
        directory: List<ServiceDirectoryEntry>,
        known: List<KnownServiceSender>,
        rejected: Set<String>,
        query: String = "",
    ): List<ServiceSenderCandidate> {
        val cleanRejected = rejected.map(::normalizeUsername).filter { it.isNotEmpty() }.toSet()
        val names = LinkedHashMap<String, String>()
        val kinds = HashMap<String, ServiceSenderKind>()
        for (entry in directory) {
            val username = normalizeUsername(entry.username)
            if (username.isEmpty()) continue
            val display = entry.displayName.trim().takeIf { it.isNotEmpty() } ?: username
            if (!names.containsKey(username)) {
                names[username] = display
                kinds[username] = entry.kindHint ?: kindOf(username)
            }
        }
        for (entry in known) {
            val username = normalizeUsername(entry.username)
            if (username.isEmpty()) continue
            if (!names.containsKey(username)) {
                names[username] = entry.displayName.trim().takeIf { it.isNotEmpty() } ?: username
                kinds[username] = kindOf(username)
            }
        }
        for (username in cleanRejected) {
            if (!names.containsKey(username)) {
                names[username] = username
                kinds[username] = kindOf(username)
            }
        }
        val needle = query.trim()
        // iOS: 已拒收的账号排在最前，其余按显示名排序。
        return names.map { (username, displayName) ->
            ServiceSenderCandidate(
                username = username,
                displayName = displayName,
                kind = kinds[username] ?: kindOf(username),
                rejected = username in cleanRejected,
            )
        }.filter {
            needle.isEmpty() || it.username.contains(needle, ignoreCase = true) ||
                it.displayName.contains(needle, ignoreCase = true)
        }.sortedWith { a, b ->
            if (a.rejected != b.rejected) {
                if (a.rejected) -1 else 1
            } else {
                a.displayName.compareTo(b.displayName, ignoreCase = true)
            }
        }
    }
}

/** 关怀一键通话：本机常用联系人名单与可添加的通讯录联系人（纯逻辑）。 */
internal object CareQuickCallRules {
    fun normalizePeers(peers: List<String>): List<String> =
        peers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun addPeer(peers: List<String>, raw: String): List<String> {
        val normalized = raw.trim()
        if (normalized.isEmpty()) return normalizePeers(peers)
        return normalizePeers(peers + normalized)
    }

    fun removePeer(peers: List<String>, username: String): List<String> =
        normalizePeers(peers).filterNot { it == username.trim() }

    fun eligibleContact(contact: CareContact, peers: List<String>): Boolean {
        val id = contact.username.trim()
        if (id.isEmpty()) return false
        if (id in peers) return false
        if (id == "filehelper") return false
        if (id.startsWith("gh_")) return false
        if (id.endsWith("@chatroom") || id.endsWith("@im.chatroom") || id.endsWith("@openim")) return false
        return true
    }

    fun candidates(all: List<CareContact>, peers: List<String>): List<CareContact> {
        val normalizedPeers = normalizePeers(peers)
        val byId = LinkedHashMap<String, CareContact>()
        for (contact in all) {
            val id = contact.username.trim()
            if (!eligibleContact(contact, normalizedPeers)) continue
            if (!byId.containsKey(id)) {
                byId[id] = CareContact(id, contact.displayName.trim().takeIf { it.isNotEmpty() } ?: id)
            }
        }
        return byId.values.toList()
    }

    /** 通讯录添加弹窗的搜索：显示名或账号包含关键字（忽略大小写）。 */
    fun filterCandidates(all: List<CareContact>, peers: List<String>, query: String): List<CareContact> {
        val base = candidates(all, peers)
        val needle = query.trim()
        if (needle.isEmpty()) return base
        return base.filter {
            it.displayName.contains(needle, ignoreCase = true) ||
                it.username.contains(needle, ignoreCase = true)
        }
    }

    fun canStartCall(account: String): Boolean = account.isNotBlank()
}
