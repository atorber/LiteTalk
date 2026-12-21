package dev.agentwechat.litetalk.profile

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 个人资料面板：读取 get_own_profile，编辑后以 mod_own_profile 只提交改动字段，
 * 支持相册选图上传头像（upload_hd_head_img）与修改拍一拍后缀（mod_pat_suffix）。
 *
 * [call] 唯一的 Rust 数据入口；提交成功后回调 [onChanged] 并重新拉取核对。
 * [onOpenPersonalQr] 非空时显示「我的二维码」入口；[onOpenOnlineDevices] / [onOpenPrivacy] 同理。
 */
@Composable
internal fun ProfilePanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    onChanged: () -> Unit = {},
    modifier: Modifier = Modifier,
    onOpenPersonalQr: (() -> Unit)? = null,
    onOpenOnlineDevices: (() -> Unit)? = null,
    onOpenPrivacy: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val colors = PyTheme.colors
    var profile by remember { mutableStateOf<OwnProfile?>(null) }
    var nickname by rememberSaveable { mutableStateOf("") }
    var signature by rememberSaveable { mutableStateOf("") }
    var sex by rememberSaveable { mutableStateOf(0) }
    var country by rememberSaveable { mutableStateOf("") }
    var province by rememberSaveable { mutableStateOf("") }
    var city by rememberSaveable { mutableStateOf("") }
    var patSuffix by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableStateOf(0) }
    var avatarUrl by remember { mutableStateOf<String?>(null) }

    /** 拉取个人资料并回填编辑草稿（昵称空串不覆盖）。 */
    suspend fun loadProfile() {
        loading = true
        when (val result = ProfileResponses.ownProfile(call(ProfileRequests.getOwnProfile()))) {
            is ProfileResult.Ok -> {
                val p = result.value
                profile = p
                avatarUrl = p.avatarUrl()
                if (p.nickname.isNotBlank()) nickname = p.nickname
                signature = p.signature
                sex = p.sex.coerceIn(0, 2)
                country = p.country
                province = p.province
                city = p.city
                patSuffix = p.patSuffix
                error = null
            }
            is ProfileResult.Error -> error = profileErrorMessage(result.message)
        }
        loading = false
    }

    LaunchedEffect(account, revision) { loadProfile() }

    val pickAvatar = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            when (val encoded = encodeAvatarForUpload(context.contentResolver, uri)) {
                is AvatarEncode.Ready -> when (val r = ProfileResponses.avatarUpload(call(ProfileRequests.uploadHdHeadImg(encoded.base64)))) {
                    is ProfileResult.Ok -> {
                        avatarUrl = r.value.preferredUrl() ?: avatarUrl
                        notice = tr("新头像已上传到微信。")
                        error = null
                        revision++
                    }
                    is ProfileResult.Error -> error = profileErrorMessage(r.message)
                }
                AvatarEncode.ReadFailed -> error = tr("未能读取选中的图片。")
                AvatarEncode.EncodeFailed -> error = tr("未能编码选中的图片。")
            }
            busy = false
            onChanged()
        }
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PyInlineTopBar(
            title = tr("个人资料"),
            onBack = onBack,
            actions = {
                if (loading) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        PyIcons.refresh,
                        contentDescription = tr("刷新"),
                        tint = colors.accent,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !busy) { scope.launch { loadProfile() } }
                            .padding(6.dp),
                    )
                }
            },
        )

        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            notice?.let {
                Text(it, style = PyTheme.type.footnote, color = colors.secondaryText, modifier = Modifier.padding(vertical = 6.dp))
            }
            error?.let { PyErrorLine(it) }

            ProfileSection(tr("个人信息")) {
                // 头像
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tr("头像"), style = PyTheme.type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                    OwnAvatar(account = account, name = nickname, url = avatarUrl, size = 56.dp)
                }
                ProfileFieldRow(tr("名字"), nickname, { nickname = it })
                SexRow(sex) { sex = it }
                ProfileFieldRow(tr("省份"), province, { province = it })
                ProfileFieldRow(tr("城市"), city, { city = it })
                ProfileFieldRow(tr("拍一拍"), patSuffix, { patSuffix = it }, placeholder = tr("朋友拍了拍我的…"))
                ProfileFieldRow(tr("签名"), signature, { signature = it }, placeholder = tr("未填写"))
                Text(
                    tr("签名显示长度：{0}/60 字符（汉字计 2 字符）", ProfileText.signatureDisplayUnits(signature)),
                    style = PyTheme.type.footnote,
                    color = if (ProfileText.signatureDisplayUnits(signature) > ProfileText.MAX_SIGNATURE_UNITS) colors.destructive else colors.secondaryText,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                )
                Text(
                    tr("拍一拍长度：{0}/16 字节（约 5 个汉字）", ProfileText.patSuffixBytes(patSuffix)),
                    style = PyTheme.type.footnote,
                    color = if (ProfileText.patSuffixBytes(patSuffix) > ProfileText.MAX_PAT_SUFFIX_BYTES) colors.destructive else colors.secondaryText,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                )
                if (patSuffix.isNotBlank()) {
                    Text(
                        tr("拍一拍预览：朋友拍了拍我{0}", patSuffix.trim()),
                        style = PyTheme.type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                    )
                }
                profile?.bindMobile?.takeIf { it.isNotBlank() }?.let {
                    ProfileValueRow(tr("手机号"), ProfileText.maskedMobile(it))
                }
                profile?.let { ProfileValueRow(tr("微信号"), it.displayedAlias(account)) }
                onOpenPersonalQr?.let { open ->
                    PyRowDivider()
                    ProfileNavRow(tr("我的二维码"), onClick = open)
                }
                onOpenOnlineDevices?.let { open ->
                    PyRowDivider()
                    ProfileNavRow(tr("已登录设备"), onClick = open)
                }
                onOpenPrivacy?.let { open ->
                    PyRowDivider()
                    ProfileNavRow(tr("朋友权限与隐私"), onClick = open)
                }
            }

            Spacer(Modifier.size(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PyPrimaryButton(
                    text = tr("保存个人资料"),
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            when (val invalid = validateLocal(signature, patSuffix)) {
                                ProfileValidationError.SIGNATURE_TOO_LONG -> error = tr("个性签名不能超过 60 个字符（30 个汉字）。")
                                ProfileValidationError.PAT_SUFFIX_TOO_LONG -> error = tr("拍一拍后缀不能超过 16 字节（约 5 个汉字或 16 个英文字符）。")
                                null -> {
                                    val changes = profile?.let {
                                        ProfileChanges.between(it, nickname, signature, sex, country, province, city)
                                    }
                                    when {
                                        changes == null -> error = profileErrorMessage(ProfileResponses.ERROR_MALFORMED)
                                        changes.isEmpty -> notice = tr("没有需要保存的资料修改")
                                        else -> when (val r = ProfileResponses.ok(call(ProfileRequests.modOwnProfile(changes)))) {
                                            is ProfileResult.Ok -> {
                                                notice = tr("已提交个人资料修改。")
                                                onChanged()
                                                revision++
                                            }
                                            is ProfileResult.Error -> error = profileErrorMessage(r.message)
                                        }
                                    }
                                }
                            }
                            busy = false
                        }
                    },
                    modifier = Modifier.weight(1f),
                    enabled = !busy && !loading && profile != null,
                )
                PySecondaryButton(
                    text = tr("保存拍一拍后缀"),
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            if (ProfileText.patSuffixBytes(patSuffix) > ProfileText.MAX_PAT_SUFFIX_BYTES) {
                                error = tr("拍一拍后缀不能超过 16 字节（约 5 个汉字或 16 个英文字符）。")
                            } else {
                                when (val r = ProfileResponses.ok(call(ProfileRequests.modPatSuffix(patSuffix)))) {
                                    is ProfileResult.Ok -> {
                                        notice = tr("拍一拍后缀已更新。")
                                        onChanged()
                                        revision++
                                    }
                                    is ProfileResult.Error -> error = profileErrorMessage(r.message)
                                }
                            }
                            busy = false
                        }
                    },
                    modifier = Modifier.weight(1f),
                    enabled = !busy && !loading && profile != null,
                )
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

/** 本地校验：签名显示长度与拍一拍字节数；通过返回 null。 */
internal fun validateLocal(signature: String, patSuffix: String): ProfileValidationError? {
    if (ProfileText.signatureDisplayUnits(signature) > ProfileText.MAX_SIGNATURE_UNITS) return ProfileValidationError.SIGNATURE_TOO_LONG
    if (ProfileText.patSuffixBytes(patSuffix) > ProfileText.MAX_PAT_SUFFIX_BYTES) return ProfileValidationError.PAT_SUFFIX_TOO_LONG
    return null
}

/** 错误行（不自动重试；needs_review/error 时提示即可）。 */
@Composable
internal fun PyErrorLine(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = PyTheme.type.footnote,
        color = PyTheme.colors.destructive,
        modifier = modifier.padding(horizontal = PyDim.pagePadding, vertical = 6.dp),
    )
}

/** 性别选择：未设置 / 男 / 女。 */
@Composable
private fun SexRow(selected: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(tr("性别"), style = PyTheme.type.body, color = PyTheme.colors.primaryText, modifier = Modifier.width(84.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SexOption(tr("未设置"), selected == 0) { onSelect(0) }
            SexOption(tr("男"), selected == 1) { onSelect(1) }
            SexOption(tr("女"), selected == 2) { onSelect(2) }
        }
    }
}

@Composable
private fun SexOption(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = PyTheme.colors
    Box(
        Modifier
            .clip(CircleShape)
            .background(if (selected) colors.accent.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            style = PyTheme.type.footnote,
            color = if (selected) colors.accent else colors.secondaryText,
        )
    }
}

/** 自己的头像：先用远程地址，加载中或失败时回退 PyAvatar 首字占位。 */
@Composable
internal fun OwnAvatar(account: String, name: String, url: String?, size: androidx.compose.ui.unit.Dp) {
    val bitmap = rememberRemoteImage(url)
    Box(Modifier.size(size).clip(CircleShape)) {
        PyAvatar(id = account, label = name.ifBlank { account }, size = size)
        if (bitmap != null) RemoteAvatarImage(bitmap, Modifier.fillMaxSize())
    }
}