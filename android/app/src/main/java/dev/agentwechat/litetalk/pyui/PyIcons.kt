package dev.agentwechat.litetalk.pyui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBackIos
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Newspaper
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SmartDisplay
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Mood
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Widgets

/**
 * iOS SF Symbol 在 Material Icons 里的对应图标。
 *
 * 这些字段是唯一允许业务页面直接引用的图标入口：页面不要各自 import Icons.*，
 * 统一走这里，方便后续整体换图标或换成 iOS 风格偏线性图标。
 */
internal object PyIcons {
    /** `bubble.left.and.bubble.right` */
    val messages: ImageVector = Icons.Filled.Forum

    /** `person.2` */
    val contacts: ImageVector = Icons.Filled.Groups

    /** `safari`（发现） */
    val discover: ImageVector = Icons.Filled.Explore

    /** `play.tv`（PiliPlus） */
    val piliPlus: ImageVector = Icons.Filled.Tv

    /** `person`（我） */
    val me: ImageVector = Icons.Filled.Person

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

    /** `mic.slash` */
    val micOff: ImageVector = Icons.Filled.MicOff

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

    /** 链接 */
    val link: ImageVector = Icons.Filled.Link

    /** 音乐 */
    val music: ImageVector = Icons.Filled.MusicNote

    /** 听一听 */
    val ting: ImageVector = Icons.Filled.Headphones

    /** 视频 */
    val video: ImageVector = Icons.Filled.Videocam

    /** 关闭摄像头 */
    val videoOff: ImageVector = Icons.Filled.VideocamOff

    /** 切换摄像头 */
    val cameraSwitch: ImageVector = Icons.Filled.Cameraswitch

    /** 视频号 */
    val finder: ImageVector = Icons.Filled.SmartDisplay

    /** 通话 */
    val call: ImageVector = Icons.Filled.Call

    /** 挂断 */
    val callEnd: ImageVector = Icons.Filled.CallEnd

    /** 扬声器 */
    val speaker: ImageVector = Icons.Filled.VolumeUp

    /** 画中画 */
    val pip: ImageVector = Icons.Filled.PictureInPictureAlt

    /** 红包 / 转账 / 支付 */
    val payment: ImageVector = Icons.Filled.AccountBalanceWallet

    /** 向下箭头 */
    val arrowDown: ImageVector = Icons.Filled.KeyboardArrowDown

    /** 全部已读 */
    val doneAll: ImageVector = Icons.Filled.DoneAll

    /** 端到端私密会话 */
    val lock: ImageVector = Icons.Filled.Lock

    /** 安全校验 */
    val security: ImageVector = Icons.Filled.Security

    /** 网页 */
    val web: ImageVector = Icons.Filled.Public

    /** 外部打开 */
    val openInBrowser: ImageVector = Icons.AutoMirrored.Filled.OpenInNew

    /** 公众号 / 文章 */
    val officialAccount: ImageVector = Icons.Filled.Article

    /** 看一看 */
    val topStory: ImageVector = Icons.Filled.Newspaper

    /** 小程序 */
    val miniProgram: ImageVector = Icons.Filled.Apps

    /** 二维码 */
    val qrCode: ImageVector = Icons.Filled.QrCode2

    /** 扫一扫 */
    val qrScanner: ImageVector = Icons.Filled.QrCodeScanner

    /** 聊天记录迁移 */
    val migration: ImageVector = Icons.Filled.SwapHoriz

    /** 点赞 */
    val thumbUp: ImageVector = Icons.Filled.ThumbUp

    /** 分享 */
    val share: ImageVector = Icons.Filled.Share

    /** 表情包 */
    val emoji: ImageVector = Icons.Filled.EmojiEmotions

    /** 附件 */
    val attachFile: ImageVector = Icons.Filled.AttachFile

    /** 相机 */
    val camera: ImageVector = Icons.Filled.PhotoCamera

    /** 添加好友 */
    val personAdd: ImageVector = Icons.Filled.PersonAdd

    /** 创建群聊 / 邀请成员 */
    val groupAdd: ImageVector = Icons.Filled.GroupAdd

    /** 通知 */
    val notifications: ImageVector = Icons.Filled.Notifications

    /** 翻译 / OCR */
    val translate: ImageVector = Icons.Filled.Translate

    /** 笔记 */
    val note: ImageVector = Icons.AutoMirrored.Filled.NoteAdd

    /** 编辑 */
    val edit: ImageVector = Icons.Filled.Edit

    /** 发送 */
    val send: ImageVector = Icons.AutoMirrored.Filled.Send

    /** 隐私遮罩 */
    val visibilityOff: ImageVector = Icons.Filled.VisibilityOff

    /** 语言 */
    val language: ImageVector = Icons.Filled.Language

    /** 退出登录 */
    val logout: ImageVector = Icons.AutoMirrored.Filled.ExitToApp

    /** 星标 */
    val star: ImageVector = Icons.Filled.Star

    /** 黑名单 / 屏蔽 */
    val block: ImageVector = Icons.Filled.Block

    /** 待办清单 */
    val checklist: ImageVector = Icons.Filled.Checklist

/** 二维码扫码入口 */
    val qrcode: ImageVector = Icons.Filled.QrCodeScanner

    /** 文章 */
    val article: ImageVector = Icons.Filled.Article

    /** 小组件 */
    val widgets: ImageVector = Icons.Filled.Widgets

    /** 雷达加朋友 */
    val radar: ImageVector = Icons.Filled.Radar

    /** 个人 */
    val personCircle: ImageVector = Icons.Filled.AccountCircle

    /** 隐私与安全 */
    val shield: ImageVector = Icons.Filled.Shield

    /** 在线设备 */
    val devices: ImageVector = Icons.Filled.Devices

    /** 状态 */
    val mood: ImageVector = Icons.Filled.Mood

    /** 表情商店 */
    val sticker: ImageVector = Icons.Filled.EmojiEmotions

    /** 个人中心 */
    val person: ImageVector = Icons.Filled.Person

    /** 信息 / 诊断 */
    val info: ImageVector = Icons.Filled.Info
}
