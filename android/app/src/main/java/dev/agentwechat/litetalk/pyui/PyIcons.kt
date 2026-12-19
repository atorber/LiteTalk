package dev.agentwechat.litetalk.pyui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBackIos
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * iOS SF Symbol 在 Material Icons 里的对应图标。
 *
 * 这些字段是唯一允许业务页面直接引用的图标入口：页面不要各自 import Icons.*，
 * 统一走这里，方便后续整体换图标或换成 iOS 风格偏线性图标。
 *
 * 需要 `androidx.compose.material:material-icons-extended`（Forum / Groups /
 * PhotoLibrary / Bookmark / PushPin / NotificationsOff / Image / Mic /
 * InsertDriveFile / Download / Pause / ChevronRight / AutoMirrored.ArrowBackIos），
 * 其余（Settings / Search / Create / PlayArrow / Close / MoreVert / Add / Check /
 * Refresh / Warning）来自 material-icons-core。
 */
internal object PyIcons {
    /** `bubble.left.and.bubble.right` */
    val messages: ImageVector = Icons.Filled.Forum

    /** `person.2` */
    val contacts: ImageVector = Icons.Filled.Groups

    /** `photo.on.rectangle.angled` */
    val moments: ImageVector = Icons.Filled.PhotoLibrary

    /** `bookmark` */
    val favorites: ImageVector = Icons.Filled.Bookmark

    /** `gearshape` */
    val settings: ImageVector = Icons.Filled.Settings

    /** `chevron.left`（AutoMirrored，RTL 自动镜像） */
    val back: ImageVector = Icons.AutoMirrored.Filled.ArrowBackIos

    /** `magnifyingglass` */
    val search: ImageVector = Icons.Filled.Search

    /** `square.and.pencil`（新建聊天 / 写信） */
    val compose: ImageVector = Icons.Filled.Create

    /** `pin` */
    val pin: ImageVector = Icons.Filled.PushPin

    /** `bell.slash`（免打扰） */
    val muted: ImageVector = Icons.Filled.NotificationsOff

    /** `arrow.clockwise` */
    val refresh: ImageVector = Icons.Filled.Refresh

    /** `photo` */
    val image: ImageVector = Icons.Filled.Image

    /** `mic` */
    val voice: ImageVector = Icons.Filled.Mic

    /** `doc.text` */
    val file: ImageVector = Icons.AutoMirrored.Filled.InsertDriveFile

    /** `arrow.down.circle`（下载） */
    val download: ImageVector = Icons.Filled.Download

    /** `play.fill` */
    val play: ImageVector = Icons.Filled.PlayArrow

    /** `pause.fill` */
    val pause: ImageVector = Icons.Filled.Pause

    /** `xmark` */
    val close: ImageVector = Icons.Filled.Close

    /** `ellipsis`（更多） */
    val more: ImageVector = Icons.Filled.MoreVert

    /** `chevron.right` */
    val chevronRight: ImageVector = Icons.Filled.ChevronRight

    /** `plus` */
    val add: ImageVector = Icons.Filled.Add

    /** `checkmark` */
    val check: ImageVector = Icons.Filled.Check

    /** `exclamationmark.triangle` */
    val warning: ImageVector = Icons.Filled.Warning

    /** `tag`（标签） */
    val tag: ImageVector = Icons.Filled.LocalOffer

    /** `trash`（删除） */
    val delete: ImageVector = Icons.Filled.Delete
}
