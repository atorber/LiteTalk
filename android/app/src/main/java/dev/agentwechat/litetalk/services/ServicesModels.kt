package dev.agentwechat.litetalk.services

/* Pure models for the Android port of the iOS "服务" panels. No android.* imports. */

internal data class RedPacketCover(
    val coverId: String,
    val title: String,
    val thumbUrl: String? = null,
    val receiveUrl: String? = null,
    val remain: Int = 0,
    val packetId: String? = null,
    val buttonText: String? = null,
)

internal data class RedPacketStory(
    val title: String,
    val logoUrl: String? = null,
    val description: String = "",
    val corpName: String = "",
    val packetId: String = "",
    val actionButtonText: String? = null,
    val actionUrl: String? = null,
    val sameReceiveLink: String? = null,
    val mediaUrls: List<String> = emptyList(),
)

internal data class RedPacketCoversState(
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val covers: List<RedPacketCover> = emptyList(),
    val error: String? = null,
) {
    fun startLoading(): RedPacketCoversState = copy(loading = true, error = null)

    fun finishLoading(covers: List<RedPacketCover>): RedPacketCoversState =
        RedPacketCoversState(loading = false, loaded = true, covers = covers, error = null)

    fun fail(message: String): RedPacketCoversState =
        copy(loading = false, loaded = true, error = message)

    val isEmpty: Boolean get() = loaded && covers.isEmpty()
}

internal data class RedPacketStoryState(
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val story: RedPacketStory? = null,
    val error: String? = null,
) {
    fun startLoading(): RedPacketStoryState = copy(loading = true, error = null)

    fun finishLoading(story: RedPacketStory?): RedPacketStoryState =
        RedPacketStoryState(loading = false, loaded = true, story = story, error = null)

    fun fail(message: String): RedPacketStoryState =
        copy(loading = false, loaded = true, error = message)
}

internal data class RedPacketDetailTarget(
    val cover: RedPacketCover?,
    val lookupId: String,
)

internal data class InvoiceTitle(
    val id: Long = 0,
    val titleType: String = "0",
    val title: String = "",
    val taxNumber: String = "",
    val companyAddress: String = "",
    val telephone: String = "",
    val bankName: String = "",
    val bankAccount: String = "",
    val email: String = "",
)

internal data class InvoiceTitleReply(
    val ok: Boolean,
    val items: List<InvoiceTitle>,
    val rawJson: String? = null,
    val detail: String? = null,
)

internal enum class InvoiceField { Type, Name, TaxNumber, Address, Telephone, BankName, BankAccount, Email }

internal enum class InvoiceQrField { Name, TaxNumber, AddressPhone, BankAccount, Email }

internal data class SubscribeTemplate(
    val templateId: String,
    val title: String,
    val settingStatus: Int,
    val isOpen: Boolean,
    val isBan: Boolean,
)

internal data class SubscribeMsgReply(
    val ok: Boolean,
    val isOpen: Boolean,
    val notifySwitchStatus: Int,
    val items: List<SubscribeTemplate>,
    val detail: String? = null,
)

internal enum class ServiceSenderKind { MiniProgram, ServiceAccount, ServiceNotice }

internal data class ServiceSenderCandidate(
    val username: String,
    val displayName: String,
    val kind: ServiceSenderKind,
    val rejected: Boolean,
)

internal data class ServiceDirectoryEntry(
    val username: String,
    val displayName: String,
    val kindHint: ServiceSenderKind? = null,
)

internal data class KnownServiceSender(val username: String, val displayName: String)

internal data class CareContact(val username: String, val displayName: String)

internal sealed interface ServicesResult<out T> {
    data class Ok<T>(val value: T) : ServicesResult<T>
    data class Error(val message: String) : ServicesResult<Nothing>
}
