package dev.agentwechat.litetalk.emojistore

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** 本地表情库的一个条目文件（对应 iOS LocalEmojiItem）。 */
internal data class EmojiStoreLocalItem(
    val md5: String,
    val meaning: String,
    val fileName: String,
)

/** 本地表情库的一个已安装专辑（对应 iOS LocalEmojiPack）。 */
internal data class EmojiStoreLocalPack(
    val productId: String,
    val packName: String = "",
    val packDesc: String = "",
    val iconUrl: String? = null,
    val items: List<EmojiStoreLocalItem> = emptyList(),
    val installedAt: Long = 0L,
)

/**
 * 「我的表情库」的本地缓存（iOS LocalEmojiPackLibrary 的 Android 镜像）。
 *
 * 目录：cacheDir/emojistore/<sha256(account)>/{packs.json, <sha256(productId)>/ 下的 .sticker 文件}。
 * 纯 JVM + org.json，可被宿主单测直接覆盖。
 */
internal class EmojiStoreLibrary(cacheDir: File, private val account: String) {
    val root: File = File(File(cacheDir, "emojistore"), sha256Hex(account.toByteArray(Charsets.UTF_8)))

    private val manifestFile: File
        get() = File(root, "packs.json")

    /** 读取已安装专辑（packs.json 顺序，新安装的在前）；损坏或缺失时当作空库。 */
    fun packs(): List<EmojiStoreLocalPack> {
        if (account.isBlank()) return emptyList()
        val file = manifestFile
        if (!file.isFile) return emptyList()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            return emptyList()
        }
        val array = try {
            JSONArray(text)
        } catch (_: Exception) {
            return emptyList()
        }
        return parsePacks(array)
    }

    /** iOS isInstalled：找到该 productId 且至少有一个条目。 */
    fun isInstalled(productId: String): Boolean =
        packs().any { it.productId == productId && it.items.isNotEmpty() }

    /** 专辑目录：root/SHA256(productId utf8) hex。 */
    fun packDirectory(productId: String): File =
        File(root, sha256Hex(productId.toByteArray(Charsets.UTF_8)))

    /** 条目的实际文件，供聊天表情面板 / 发送侧读取字节。 */
    fun itemFile(pack: EmojiStoreLocalPack, item: EmojiStoreLocalItem): File =
        File(packDirectory(pack.productId), item.fileName)

    /**
     * 保存专辑的已准备表情字节：写 "<safeDigest>-<index>.sticker"，登记 manifest 并置顶。
     * 同 productId 的旧记录先移除。失败抛 IOException，由调用方转成用户提示。
     */
    @Throws(IOException::class)
    fun savePack(pack: EmojiStorePack, downloaded: List<Pair<EmojiStoreItem, ByteArray>>) {
        if (account.isBlank()) throw IOException("account is empty")
        ensureRoot()
        val dir = packDirectory(pack.productId)
        if (dir.exists() && !dir.deleteRecursively()) throw IOException("cannot clear pack directory")
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("cannot create pack directory")

        val stored = ArrayList<EmojiStoreLocalItem>()
        val seen = HashSet<String>()
        for ((index, entry) in downloaded.withIndex()) {
            val (item, bytes) = entry
            if (bytes.isEmpty()) continue
            val safeDigest = if (DIGEST.matches(item.md5)) item.md5 else sha256Hex(bytes)
            val fileName = "$safeDigest-$index.sticker"
            if (!seen.add(fileName)) continue
            val target = File(dir, fileName)
            val temp = File(dir, "$fileName.tmp")
            temp.writeBytes(bytes)
            if (target.exists() && !target.delete()) throw IOException("cannot replace sticker file")
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            stored.add(EmojiStoreLocalItem(md5 = item.md5, meaning = item.meaning, fileName = fileName))
        }

        val record = EmojiStoreLocalPack(
            productId = pack.productId,
            packName = pack.packName.ifEmpty { tr("表情包") },
            packDesc = pack.packDesc,
            iconUrl = pack.iconUrl,
            items = stored,
            installedAt = System.currentTimeMillis() / 1000L,
        )
        val current = packs().filterNot { it.productId == pack.productId }
        persist(listOf(record) + current)
    }

    /** 移除本地专辑（删目录 + manifest 条目）；失败返回 false，不抛异常。 */
    fun removePack(productId: String): Boolean {
        if (account.isBlank()) return false
        return try {
            val dir = packDirectory(productId)
            if (dir.exists()) dir.deleteRecursively()
            persist(packs().filterNot { it.productId == productId })
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureRoot() {
        if (!root.exists() && !root.mkdirs() && !root.isDirectory) {
            throw IOException("cannot create library directory")
        }
    }

    private fun persist(list: List<EmojiStoreLocalPack>) {
        ensureRoot()
        val array = JSONArray()
        for (pack in list) array.put(packToJson(pack))
        val text = array.toString()
        val temp = File(root, "packs.json.tmp")
        temp.writeText(text, Charsets.UTF_8)
        if (!temp.renameTo(manifestFile)) {
            manifestFile.writeText(text, Charsets.UTF_8)
            temp.delete()
        }
    }

    private fun packToJson(pack: EmojiStoreLocalPack): JSONObject {
        val json = JSONObject()
            .put("productId", pack.productId)
            .put("packName", pack.packName)
            .put("packDesc", pack.packDesc)
        pack.iconUrl?.let { json.put("iconUrl", it) }
        val items = JSONArray()
        for (item in pack.items) {
            items.put(
                JSONObject()
                    .put("md5", item.md5)
                    .put("meaning", item.meaning)
                    .put("fileName", item.fileName),
            )
        }
        json.put("items", items)
        json.put("installedAt", pack.installedAt)
        return json
    }

    private fun parsePacks(array: JSONArray): List<EmojiStoreLocalPack> {
        val result = ArrayList<EmojiStoreLocalPack>()
        for (index in 0 until array.length()) {
            val json = array.optJSONObject(index) ?: continue
            val productId = json.stringOrNull("productId")?.takeIf { it.isNotEmpty() } ?: continue
            val rows = json.arrayOrNull("items") ?: JSONArray()
            val items = ArrayList<EmojiStoreLocalItem>()
            for (row in 0 until rows.length()) {
                val itemJson = rows.optJSONObject(row) ?: continue
                val fileName = itemJson.stringOrNull("fileName")?.takeIf { it.isNotEmpty() } ?: continue
                items.add(
                    EmojiStoreLocalItem(
                        md5 = itemJson.stringOrNull("md5").orEmpty(),
                        meaning = itemJson.stringOrNull("meaning").orEmpty(),
                        fileName = fileName,
                    ),
                )
            }
            result.add(
                EmojiStoreLocalPack(
                    productId = productId,
                    packName = json.stringOrNull("packName").orEmpty(),
                    packDesc = json.stringOrNull("packDesc").orEmpty(),
                    iconUrl = json.stringOrNull("iconUrl"),
                    items = items,
                    installedAt = json.optLong("installedAt", 0L),
                ),
            )
        }
        return result
    }

    private companion object {
        val DIGEST = Regex("^[0-9a-f]{32}$")
    }
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val out = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val value = byte.toInt() and 0xFF
        out.append(HEX_DIGITS[value shr 4])
        out.append(HEX_DIGITS[value and 0x0F])
    }
    return out.toString()
}

private const val HEX_DIGITS = "0123456789abcdef"