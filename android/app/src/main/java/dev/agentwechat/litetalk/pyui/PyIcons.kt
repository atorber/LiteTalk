package dev.agentwechat.litetalk.pyui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBackIos
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Mood
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Widgets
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

    /** 微信风格朋友圈光圈 */
    val momentsAperture: ImageVector
        get() = PyMomentsAperture

    /** 转发 */
    val forward: ImageVector = Icons.AutoMirrored.Filled.Forward

    /** 回复 / 引用 */
    val reply: ImageVector = Icons.AutoMirrored.Filled.Reply

    /** 复制 */
    val copy: ImageVector = Icons.Filled.ContentCopy

    /** 撤回 / 撤销 */
    val undo: ImageVector = Icons.AutoMirrored.Filled.Undo

    /** 多选 */
    val select: ImageVector = Icons.Filled.SelectAll

    /** 位置 */
    val location: ImageVector = Icons.Filled.Place

    /** 雷达加朋友（iOS dot.radiowaves.left.and.right）。 */
    val radar: ImageVector = Icons.Filled.Radar

    /** 共享实时位置（iOS location.circle）。 */
    val myLocation: ImageVector = Icons.Filled.MyLocation

    /** 链接 */
    val link: ImageVector = Icons.Filled.Link

    /** 音乐 */
    val music: ImageVector = Icons.Filled.MusicNote

    /** 视频 */
    val video: ImageVector = Icons.Filled.Videocam

    /** 通话 */
    val call: ImageVector = Icons.Filled.Call

    /** 红包 / 转账 / 支付 */
    val payment: ImageVector = Icons.Filled.AccountBalanceWallet

    /** 向下箭头 */
    val arrowDown: ImageVector = Icons.Filled.KeyboardArrowDown

    /** 全部已读 */
    val doneAll: ImageVector = Icons.Filled.DoneAll

    /** 表情 */
    val sticker: ImageVector = Icons.Filled.EmojiEmotions

    /** 微信状态（`Mood`）。 */
    val mood: ImageVector = Icons.Filled.Mood

    /** `safari`（发现）；material-icons 没有 Safari，用同形的指南针 `Explore` 近似。 */
    val safari: ImageVector = Icons.Filled.Explore

    /** `qrcode.viewfinder`（扫一扫） */
    val qrcode: ImageVector = Icons.Filled.QrCodeScanner

    /** `play.tv`（PiliPlus） */
    val liveTv: ImageVector = Icons.Filled.LiveTv

    /** `person`（我） */
    val person: ImageVector = Icons.Filled.Person

    /** `person.crop.circle`（个人信息） */
    val personCircle: ImageVector = Icons.Filled.AccountCircle

    /** `lock.shield`（朋友权限与隐私） */
    val shield: ImageVector = Icons.Filled.Shield

    /** `desktopcomputer`（已登录设备） */
    val devices: ImageVector = Icons.Filled.Devices

    /** `app.dashed`（小程序） */
    val widgets: ImageVector = Icons.Filled.Widgets

    /** `newspaper`（公众号 / 服务号） */
    val article: ImageVector = Icons.Filled.Article
    val translate: ImageVector = Icons.Filled.Translate
    val mention: ImageVector = Icons.Filled.AlternateEmail
    val topStory: ImageVector = Icons.Filled.AutoAwesome
}
