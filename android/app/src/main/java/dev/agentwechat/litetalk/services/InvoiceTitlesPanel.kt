package dev.agentwechat.litetalk.services

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

private sealed class InvoiceEditorTarget {
    class New : InvoiceEditorTarget()
    data class Edit(val item: InvoiceTitle) : InvoiceEditorTarget()
}

/** iOS `MyInvoiceTitlesPanel`: local-cache-first invoice titles with cloud sync, editor and QR detail. */
@Composable
internal fun InvoiceTitlesPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context, account) { ServicesLocalStore(context, account) }
    var items by remember(account) { mutableStateOf(store.invoiceTitles()) }
    var loading by remember(account) { mutableStateOf(account.isNotBlank()) }
    var notice by remember(account) { mutableStateOf<String?>(null) }
    var editorTarget by remember(account) { mutableStateOf<InvoiceEditorTarget?>(null) }
    var detailItem by remember(account) { mutableStateOf<InvoiceTitle?>(null) }

    val reloadList: suspend () -> Unit = {
        if (account.isNotBlank()) {
            loading = true
            when (val result = ServicesGateway.invoiceTitles(call)) {
                is ServicesResult.Ok -> {
                    val merged = InvoiceTitleRules.mergeServer(items, result.value.items)
                    items = merged
                    store.saveInvoiceTitles(merged)
                    notice = null
                }
                is ServicesResult.Error -> {
                    if (items.isEmpty()) {
                        notice = tr("暂未同步到微信云端抬头，当前使用本地缓存（{0}）", servicesErrorMessage(result.message))
                    }
                }
            }
            loading = false
        }
    }
    val saveItem: suspend (InvoiceTitle) -> Unit = { raw ->
        val normalized = InvoiceTitleRules.normalize(raw)
        val resolved = if (normalized.id == 0L) {
            normalized.copy(id = InvoiceTitleRules.newLocalId(System.currentTimeMillis() / 1000L))
        } else {
            normalized
        }
        if (account.isNotBlank()) {
            val payload = InvoiceTitleRules.serverPayload(resolved)
            when (val result = ServicesGateway.invoiceSave(call, payload)) {
                is ServicesResult.Ok -> {
                    val updated = InvoiceTitleRules.upsert(items, resolved)
                    items = updated
                    store.saveInvoiceTitles(updated)
                    reloadList()
                    notice = tr("已保存并同步到微信发票抬头")
                }
                is ServicesResult.Error -> {
                    val updated = InvoiceTitleRules.upsert(items, resolved)
                    items = updated
                    store.saveInvoiceTitles(updated)
                    notice = tr("已保存到本地抬头缓存（云端同步提示：{0}）", servicesErrorMessage(result.message))
                }
            }
        } else {
            val updated = InvoiceTitleRules.upsert(items, resolved)
            items = updated
            store.saveInvoiceTitles(updated)
            notice = tr("未连接微信账号，已保存到本地缓存")
        }
    }
    val deleteItem: (InvoiceTitle) -> Unit = { item ->
        scope.launch {
            val remaining = InvoiceTitleRules.remove(items, item.id)
            items = remaining
            store.saveInvoiceTitles(remaining)
            if (account.isNotBlank() && item.id != 0L && !InvoiceTitleRules.isLocalId(item.id)) {
                when (val result = ServicesGateway.invoiceDelete(call, item.id)) {
                    is ServicesResult.Ok -> notice = tr("已删除发票抬头")
                    is ServicesResult.Error -> notice = tr(
                        "已从本地删除（云端删除提示：{0}）",
                        servicesErrorMessage(result.message),
                    )
                }
            }
        }
    }

    LaunchedEffect(account) {
        if (account.isNotBlank()) reloadList()
    }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("我的发票抬头"),
            onBack = onBack,
            actions = {
                if (loading) {
                    PySpinner(size = PySpinnerSize.Sm, label = tr("正在加载发票抬头…"))
                } else {
                    PyIconButton(
                        label = tr("刷新"),
                        icon = PyIcons.refresh,
                        onClick = { scope.launch { reloadList() } },
                    )
                }
                PyIconButton(
                    label = tr("新增发票抬头"),
                    icon = PyIcons.add,
                    onClick = { editorTarget = InvoiceEditorTarget.New() },
                )
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                loading && items.isEmpty() -> ServicesLoading(tr("正在加载发票抬头…"))
                items.isEmpty() -> PyEmptyState(
                    icon = PyIcons.article,
                    title = tr("暂无发票抬头"),
                    description = tr("点击右上角“+”新增单位或个人发票抬头，支持一键复制与生成开票二维码。"),
                )
                else -> PyGroupedCard {
                    items.forEachIndexed { index, item ->
                        InvoiceTitleRow(
                            item = item,
                            onClick = { detailItem = item },
                            onEdit = { editorTarget = InvoiceEditorTarget.Edit(item) },
                            onDelete = { deleteItem(item) },
                        )
                        if (index < items.lastIndex) {
                            PyRowDivider(Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
            notice?.let { text ->
                Text(
                    text = text,
                    style = PyTheme.type.caption,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            Spacer(Modifier.height(20.dp))
        }
    }

    when (val target = editorTarget) {
        null -> Unit
        is InvoiceEditorTarget.New -> InvoiceTitleEditorDialog(
            seed = null,
            onSave = saveItem,
            onDismiss = { editorTarget = null },
        )
        is InvoiceEditorTarget.Edit -> InvoiceTitleEditorDialog(
            seed = target.item,
            onSave = saveItem,
            onDismiss = { editorTarget = null },
        )
    }
    detailItem?.let { item ->
        InvoiceTitleDetailDialog(
            item = item,
            onDismiss = { detailItem = null },
            onEdit = {
                detailItem = null
                editorTarget = InvoiceEditorTarget.Edit(item)
            },
        )
    }
}

@Composable
private fun InvoiceTitleRow(
    item: InvoiceTitle,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = PyTheme.colors
    val personal = InvoiceTitleRules.isPersonalType(item.titleType)
    val tint = if (personal) colors.tintTeal else colors.tintBlue
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(tint.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (personal) PyIcons.person else PyIcons.article,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(19.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = item.title,
                        style = PyTheme.type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(6.dp))
                    ServicesBadge(text = if (personal) tr("个人") else tr("单位"), tint = tint)
                }
                if (item.taxNumber.isNotBlank()) {
                    Text(
                        text = tr("税号：{0}", item.taxNumber),
                        style = PyTheme.type.caption.copy(fontFamily = FontFamily.Monospace),
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (item.email.isNotBlank()) {
                    Text(
                        text = item.email,
                        style = PyTheme.type.caption,
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Icon(PyIcons.qrcode, contentDescription = null, tint = colors.secondaryText, modifier = Modifier.size(18.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            ServicesTextAction(text = tr("编辑"), onClick = onEdit)
            ServicesTextAction(text = tr("删除"), onClick = onDelete, destructive = true)
        }
    }
}

@Composable
private fun InvoiceTitleEditorDialog(
    seed: InvoiceTitle?,
    onSave: suspend (InvoiceTitle) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    val scope = rememberCoroutineScope()
    var draft by remember(seed) { mutableStateOf(seed ?: InvoiceTitle()) }
    var saving by remember(seed) { mutableStateOf(false) }
    val personal = InvoiceTitleRules.isPersonalType(draft.titleType)
    val editing = seed != null && seed.id != 0L

    val submit: () -> Unit = {
        if (!saving && draft.title.trim().isNotEmpty()) {
            saving = true
            val payload = InvoiceTitleRules.normalize(draft)
            scope.launch {
                try {
                    onSave(payload)
                } finally {
                    saving = false
                }
                onDismiss()
            }
        }
    }

    PyDialog(
        onDismiss = onDismiss,
        title = if (editing) tr("编辑发票抬头") else tr("新增发票抬头"),
        showClose = false,
        closeDisabled = saving,
        size = PyDialogSize.Xl,
        actions = {
            ServicesTextAction(text = tr("取消"), onClick = onDismiss, enabled = !saving)
            PyPrimaryButton(
                text = tr("保存"),
                onClick = submit,
                enabled = !saving && draft.title.trim().isNotEmpty(),
            )
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PySectionHeader(tr("抬头类型"))
            PySegmentedControl(
                options = listOf(tr("单位"), tr("个人")),
                selectedIndex = if (personal) 1 else 0,
                onSelect = { index ->
                    draft = draft.copy(titleType = if (index == 1) "1" else "0")
                },
            )
            PySectionHeader(tr("基本信息"))
            ServicesTextField(
                value = draft.title,
                onValueChange = { draft = draft.copy(title = it) },
                placeholder = if (personal) tr("姓名 / 个人抬头（必填）") else tr("企业名称（必填）"),
                enabled = !saving,
            )
            if (!personal) {
                ServicesTextField(
                    value = draft.taxNumber,
                    onValueChange = { draft = draft.copy(taxNumber = it) },
                    placeholder = tr("纳税人识别号（税号）"),
                    enabled = !saving,
                )
                PySectionHeader(tr("单位开票详情"))
                ServicesTextField(
                    value = draft.companyAddress,
                    onValueChange = { draft = draft.copy(companyAddress = it) },
                    placeholder = tr("单位地址"),
                    enabled = !saving,
                )
                ServicesTextField(
                    value = draft.telephone,
                    onValueChange = { draft = draft.copy(telephone = it) },
                    placeholder = tr("电话号码"),
                    enabled = !saving,
                    keyboardType = KeyboardType.Phone,
                )
                ServicesTextField(
                    value = draft.bankName,
                    onValueChange = { draft = draft.copy(bankName = it) },
                    placeholder = tr("开户银行"),
                    enabled = !saving,
                )
                ServicesTextField(
                    value = draft.bankAccount,
                    onValueChange = { draft = draft.copy(bankAccount = it) },
                    placeholder = tr("银行账号"),
                    enabled = !saving,
                )
            }
            PySectionHeader(tr("收票联系"))
            ServicesTextField(
                value = draft.email,
                onValueChange = { draft = draft.copy(email = it) },
                placeholder = tr("电子邮箱"),
                enabled = !saving,
                keyboardType = KeyboardType.Email,
            )
        }
    }
}

@Composable
private fun InvoiceTitleDetailDialog(
    item: InvoiceTitle,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
) {
    val colors = PyTheme.colors
    val clipboard = LocalClipboardManager.current
    var copied by remember(item) { mutableStateOf(false) }
    val qrPayload = remember(item) { InvoiceTitleRules.qrPayload(item) }
    val qrBitmap = remember(qrPayload) { generateInvoiceQrBitmap(qrPayload) }
    val detailFields = InvoiceTitleRules.detailFields(item)

    PyDialog(
        onDismiss = onDismiss,
        title = item.title,
        closeLabel = tr("关闭"),
        size = PyDialogSize.Lg,
        headerActions = {
            ServicesTextAction(text = tr("编辑"), onClick = onEdit)
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(196.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White)
                        .padding(12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val bitmap = qrBitmap
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = tr("开票二维码"),
                            filterQuality = FilterQuality.None,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Text(
                            text = tr("二维码生成失败"),
                            style = PyTheme.type.caption,
                            color = colors.destructive,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = tr("开票时出示此二维码，商家扫码即可自动填入抬头"),
                    style = PyTheme.type.caption,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            PySectionHeader(tr("抬头信息"))
            detailFields.forEachIndexed { index, (field, value) ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = invoiceFieldLabel(field),
                        style = PyTheme.type.subheadline,
                        color = colors.secondaryText,
                        modifier = Modifier.width(84.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = invoiceFieldValue(field, value),
                        style = PyTheme.type.subheadline,
                        color = colors.primaryText,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (index < detailFields.lastIndex) PyRowDivider()
            }
            PyPrimaryButton(
                text = if (copied) tr("已复制完整开票文本") else tr("一键复制完整开票文本"),
                onClick = {
                    clipboard.setText(AnnotatedString(InvoiceTitleRules.formattedText(item)))
                    copied = true
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun invoiceFieldLabel(field: InvoiceField): String = when (field) {
    InvoiceField.Type -> tr("类型")
    InvoiceField.Name -> tr("名称")
    InvoiceField.TaxNumber -> tr("税号")
    InvoiceField.Address -> tr("单位地址")
    InvoiceField.Telephone -> tr("电话号码")
    InvoiceField.BankName -> tr("开户银行")
    InvoiceField.BankAccount -> tr("银行账号")
    InvoiceField.Email -> tr("电子邮箱")
}

private fun invoiceFieldValue(field: InvoiceField, value: String): String = when (field) {
    InvoiceField.Type -> if (value == "personal") tr("个人") else tr("单位")
    else -> value
}

private fun generateInvoiceQrBitmap(text: String, size: Int = 512): ImageBitmap? {
    if (text.isEmpty()) return null
    return try {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 1,
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val offset = y * size
            for (x in 0 until size) {
                pixels[offset + x] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            }
        }
        Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
    } catch (_: Exception) {
        null
    }
}

