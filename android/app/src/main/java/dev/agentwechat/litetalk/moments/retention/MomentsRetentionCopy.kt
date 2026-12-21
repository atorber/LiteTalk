package dev.agentwechat.litetalk.moments.retention

import dev.agentwechat.litetalk.i18n.tr

/** P02 的界面文案（与 iOS MomentsPanel 原文一致），全部经 tr()，英文译文见 i18n 表。 */
internal object MomentsRetentionCopy {
    fun deleteLocalTitle(): String = tr("从本机删除这条朋友圈记录？")

    fun deleteLocalAction(): String = tr("删除本机记录")

    fun deleteLocalConfirmation(): String = tr("仅移除本机保留的这条已删除朋友圈记录，不会向微信发送请求。")

    fun deleteLocalNotice(): String = tr("已从本机删除这条朋友圈记录。")

    fun deleteLocalFailedNotice(): String = tr("暂时无法从本机删除该记录，请重试。")

    fun noVerificationTargetsNotice(): String = tr("当前没有需要核验的动态。")

    /** iOS verifyArchivedMoments 的三种结果文案；newlyDeleted 为 null 表示未取得新的快照。 */
    fun verifiedNotice(checked: Int, newlyDeleted: Int?): String = when {
        newlyDeleted == null -> tr("已核验 {0} 条动态。", checked)
        newlyDeleted > 0 -> tr("已核验 {0} 条动态，发现并标记 {1} 条已删除动态。", checked, newlyDeleted)
        else -> tr("已核验 {0} 条动态，未发现新增已删除动态。", checked)
    }

    /** 纯本地核验（MomentsRetentionStore.verify）后的提示。 */
    fun localVerificationNotice(verification: MomentsRetentionVerification): String = when {
        verification.healthy -> tr("本机留存校验通过：共 {0} 条，已隐藏 {1} 条。", verification.total, verification.hidden)
        else -> tr("本机留存校验发现异常：共 {0} 条，异常 {1} 条，超出窗口 {2} 条。", verification.total, verification.invalid, verification.excess)
    }
}
