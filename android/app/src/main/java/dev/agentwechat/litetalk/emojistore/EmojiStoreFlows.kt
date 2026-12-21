package dev.agentwechat.litetalk.emojistore

import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** 商店单次拉取（reset=true 首页，false 加载更多）；调用前后都返回新状态，不修改入参。 */
internal suspend fun loadEmojiStore(
    call: suspend (JSONObject) -> JSONObject,
    state: EmojiStoreListState,
    reset: Boolean,
): EmojiStoreListState {
    if (!reset && !state.canLoadMore) return state
    val pending = state.beginStoreLoad(reset)
    return try {
        val reply = call(EmojiStoreRequests.storeList(if (reset) null else state.cursor))
        when (val outcome = EmojiStoreResponses.emojiStore(reply)) {
            is EmojiStoreOutcome.Success -> pending.applyStoreReply(reset, outcome.value)
            is EmojiStoreOutcome.Failure ->
                pending.failStoreLoad(emojiStoreErrorMessage(outcome.code) ?: outcome.code)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        pending.failStoreLoad(emojiStoreErrorMessage(error.message) ?: tr("请求失败，请稍后重试"))
    }
}

/** 联想搜表情（op=recommend）。reset=true 时 query 必须非空；加载更多沿用 cursor / sessionId。 */
internal suspend fun searchEmojiStore(
    call: suspend (JSONObject) -> JSONObject,
    state: EmojiRecommendState,
    query: String,
    chatId: String? = null,
    reset: Boolean,
): EmojiRecommendState {
    if (reset) {
        if (query.trim().isEmpty()) return state
    } else if (!state.canLoadMore) {
        return state
    }
    val pending = state.beginSearch(reset)
    return try {
        val request = EmojiStoreRequests.recommend(
            query = query,
            chatId = chatId,
            cursorBase64 = if (reset) null else state.cursor,
            sessionId = if (reset) null else state.sessionId,
        )
        when (val outcome = EmojiStoreResponses.emojiStore(call(request))) {
            is EmojiStoreOutcome.Success -> pending.applyRecommendReply(reset, outcome.value)
            is EmojiStoreOutcome.Failure ->
                pending.failRecommendSearch(reset, emojiStoreErrorMessage(outcome.code) ?: outcome.code)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        pending.failRecommendSearch(
            reset,
            emojiStoreErrorMessage(error.message) ?: tr("请求失败，请稍后重试"),
        )
    }
}

/** 专辑详情（op=detail）。失败只结束 loading，不展示错误（iOS 同款）。 */
internal suspend fun loadEmojiStoreDetail(
    call: suspend (JSONObject) -> JSONObject,
    pack: EmojiStorePack,
    initial: EmojiStoreDetailState = EmojiStoreDetailState(),
): EmojiStoreDetailState {
    val pending = initial.copy(loading = true)
    return try {
        when (val outcome = EmojiStoreResponses.emojiStore(call(EmojiStoreRequests.storeDetail(pack.productId)))) {
            is EmojiStoreOutcome.Success -> pending.applyDetailReply(outcome.value)
            is EmojiStoreOutcome.Failure -> pending.failDetail()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        pending.failDetail()
    }
}

/** 读取宿主 prepare_emoji_sticker 返回的本地文件字节（有界）。 */
internal suspend fun readEmojiStoreLocalBytes(
    path: String,
    maxBytes: Int = 16 * 1024 * 1024,
): ByteArray? = withContext(Dispatchers.IO) {
    try {
        val file = File(path)
        if (!file.isFile) return@withContext null
        val length = file.length()
        if (length <= 0L || length > maxBytes) return@withContext null
        file.readBytes().takeIf { it.isNotEmpty() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}

/**
 * 「添加到我的表情库」全流程（iOS installPack 的镜像）。
 *
 * 逐条 prepare_emoji_sticker → 读 localPath → normalize → 保存并写 manifest。
 * normalize 默认原样返回（纯宿主测试用）；界面传入 StickerMedia 的 canSend/stillPreview 归一。
 */
internal suspend fun installEmojiStorePack(
    call: suspend (JSONObject) -> JSONObject,
    library: EmojiStoreLibrary,
    pack: EmojiStorePack,
    items: List<EmojiStoreItem>,
    detail: EmojiStorePack? = null,
    onProgress: (Int, Int) -> Unit = { _, _ -> },
    readBytes: suspend (String) -> ByteArray? = { readEmojiStoreLocalBytes(it) },
    normalize: suspend (ByteArray) -> ByteArray? = { it },
): EmojiStoreInstallResult {
    val total = items.size
    if (total == 0) return EmojiStoreInstallResult(totalCount = 0)
    val prepared = ArrayList<Pair<EmojiStoreItem, ByteArray>>()
    var failed = 0
    var downloaded = 0
    for (item in items) {
        try {
            when (val outcome = EmojiStoreResponses.preparedSticker(call(EmojiStoreRequests.prepareSticker(item)))) {
                is EmojiStoreOutcome.Success -> {
                    val bytes = readBytes(outcome.value)
                    if (bytes != null && bytes.isNotEmpty()) {
                        val normalized = normalize(bytes)
                        if (normalized != null && normalized.isNotEmpty()) {
                            prepared.add(item to normalized)
                        } else {
                            failed++
                        }
                    } else {
                        failed++
                    }
                }
                is EmojiStoreOutcome.Failure -> failed++
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed++
        }
        downloaded++
        onProgress(downloaded, total)
    }

    if (prepared.isEmpty()) {
        return EmojiStoreInstallResult(
            preparedCount = 0,
            failedCount = failed,
            downloadedCount = downloaded,
            totalCount = total,
            error = tr("未能下载该表情专辑中的表情，请稍后重试。"),
        )
    }

    return try {
        library.savePack(detail ?: pack, prepared)
        val notice = if (failed > 0) {
            tr("已添加 {0} 个表情到我的表情库（{1} 个下载失败）", prepared.size, failed)
        } else {
            tr("已将全部 {0} 个表情添加到我的表情库，可在聊天表情面板直接使用", prepared.size)
        }
        EmojiStoreInstallResult(
            preparedCount = prepared.size,
            failedCount = failed,
            downloadedCount = downloaded,
            totalCount = total,
            notice = notice,
            saved = true,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        EmojiStoreInstallResult(
            preparedCount = prepared.size,
            failedCount = failed,
            downloadedCount = downloaded,
            totalCount = total,
            error = tr("保存本地表情缓存失败，请检查存储空间。"),
        )
    }
}