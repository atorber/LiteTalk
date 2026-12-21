package dev.agentwechat.litetalk.translate

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

private const val TRANSLATE_PREFS_NAME = "app_preferences_v1"
private const val KEY_FOLLOW_SYSTEM = "xm.translate.followSystem"
private const val KEY_TARGET_LANG = "xm.translate.targetLang"

/** 语言偏好的 SharedPreferences 存取（键名与 iOS `TranslateLanguagePreferences` 相同）。 */
internal class TranslatePreferenceStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(TRANSLATE_PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): TranslatePreferences = TranslatePreferences.fromStorage(
        followSystem = if (prefs.contains(KEY_FOLLOW_SYSTEM)) prefs.getBoolean(KEY_FOLLOW_SYSTEM, true) else null,
        savedCode = prefs.getString(KEY_TARGET_LANG, null),
    )

    fun save(value: TranslatePreferences) {
        prefs.edit()
            .putBoolean(KEY_FOLLOW_SYSTEM, value.followSystemLanguage)
            .putString(KEY_TARGET_LANG, value.selectedLanguageCode)
            .apply()
    }
}

private enum class TranslateTab { Text, Web }

/**
 * 「消息翻译与 OCR」面板（iOS `MessageTranslateAndOCR.swift` 的 Android 版）。
 *
 * - 文本翻译：输入任意文本 → translate_text（target_lang 可由「翻译语言」选择，18 种语言 + 跟随系统）；
 * - 网页翻译：url（可选）+ 每行一段 sources → web_translate_h5；
 * - 语言偏好持久化在 app_preferences_v1（xm.translate.followSystem / xm.translate.targetLang）。
 *
 * 聊天消息气泡里的翻译 / 语音转文字由 lead 用 [TranslateClient] + [MessageTranslationStore] 接，
 * 不经过本面板。iOS 的本地 Vision OCR 与本地 Speech 转写在 Android 无可用依赖，未移植。
 *
 * @param account 当前登录账号（仅作状态作用域，不写进请求：generation / account 由宿主注入）
 * @param call 宿主注入的请求入口（传入 mobile_feature 信封，返回已解包的回执信封）
 * @param onBack 返回上一级
 */
@Composable
internal fun TranslatePanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val currentCall by rememberUpdatedState(call)
    val prefStore = remember(context) { TranslatePreferenceStore(context) }
    val systemLanguageTag = remember { Locale.getDefault().toLanguageTag() }

    var preferences by remember(account) { mutableStateOf(prefStore.load()) }
    var tab by remember(account) { mutableStateOf(TranslateTab.Text) }
    var showLanguagePicker by remember(account) { mutableStateOf(false) }
    var retranslateAfterPick by remember(account) { mutableStateOf(false) }

    var text by remember(account) { mutableStateOf("") }
    var textState by remember(account) { mutableStateOf<TranslateEntryState?>(null) }
    var textExpanded by remember(account) { mutableStateOf(true) }
    var webUrl by remember(account) { mutableStateOf("") }
    var webSourcesText by remember(account) { mutableStateOf("") }
    var webState by remember(account) { mutableStateOf<WebTranslateState>(WebTranslateState.Idle) }

    fun copyToClipboard(value: String) {
        clipboard.setText(AnnotatedString(value))
        Toast.makeText(context, tr("已复制"), Toast.LENGTH_SHORT).show()
    }

    fun submitText(language: String = preferences.effectiveLanguageCode(systemLanguageTag)) {
        val source = text
        val byteCount = source.toByteArray(Charsets.UTF_8).size
        when {
            source.isBlank() -> textState = TranslateEntryState.Failed(tr("请输入要翻译的文字"))
            byteCount > TranslateRequests.MAX_TEXT_BYTES -> textState =
                TranslateEntryState.Failed(tr("文本过长，单次翻译最多 16 KiB。"))
            else -> {
                textExpanded = true
                textState = TranslateEntryState.Loading
                scope.launch {
                    val request = try {
                        TranslateRequests.translateText(text = source, targetLang = language)
                    } catch (e: Exception) {
                        textState = TranslateEntryState.Failed(tr("翻译服务暂时不可用，请稍后重试。"))
                        return@launch
                    }
                    textState = TranslateClient.translateText(currentCall, request, language)
                }
            }
        }
    }

    fun submitWeb() {
        val sources = webSourcesText.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        when {
            sources.isEmpty() -> webState = WebTranslateState.Failed(tr("请至少输入一段网页文本"))
            sources.size > TranslateRequests.MAX_WEB_SOURCES -> webState =
                WebTranslateState.Failed(tr("一次最多翻译 200 段网页文本。"))
            else -> {
                val language = preferences.effectiveLanguageCode(systemLanguageTag)
                webState = WebTranslateState.Loading
                scope.launch {
                    val request = try {
                        TranslateRequests.webTranslateH5(url = webUrl.trim(), sources = sources, toLang = language)
                    } catch (e: Exception) {
                        webState = WebTranslateState.Failed(tr("翻译服务暂时不可用，请稍后重试。"))
                        return@launch
                    }
                    webState = TranslateClient.translateWeb(
                        call = currentCall,
                        request = request,
                        requestedLang = language,
                        sources = sources,
                    )
                }
            }
        }
    }

    fun openLanguagePicker(retranslate: Boolean) {
        retranslateAfterPick = retranslate
        showLanguagePicker = true
    }

    fun applyPreferences(next: TranslatePreferences) {
        preferences = next
        prefStore.save(next)
        showLanguagePicker = false
        if (retranslateAfterPick) {
            retranslateAfterPick = false
            if (tab == TranslateTab.Text) {
                submitText(next.effectiveLanguageCode(systemLanguageTag))
            } else {
                submitWeb()
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.groupedBackground),
    ) {
        PyInlineTopBar(title = tr("翻译"), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PySegmentedControl(
                options = listOf(tr("文本翻译"), tr("网页翻译")),
                selectedIndex = tab.ordinal,
                onSelect = { index -> tab = TranslateTab.values()[index] },
            )

            PyGroupedCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { openLanguagePicker(false) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(tr("目标语言"), style = type.footnote, color = colors.secondaryText)
                        Spacer(Modifier.height(2.dp))
                        Text(preferences.summaryLabel(), style = type.body, color = colors.primaryText)
                    }
                    Icon(
                        imageVector = PyIcons.chevronRight,
                        contentDescription = tr("翻译语言"),
                        tint = colors.tertiaryText,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            when (tab) {
                TranslateTab.Text -> TextTranslateSection(
                    text = text,
                    onTextChange = { text = it },
                    state = textState,
                    expanded = textExpanded,
                    onTranslate = { submitText() },
                    onRetry = { submitText() },
                    onSwitchLanguage = { openLanguagePicker(true) },
                    onCopy = { value -> copyToClipboard(value) },
                    onCollapse = { textExpanded = false },
                    onDismiss = { textState = null },
                )
                TranslateTab.Web -> WebTranslateSection(
                    url = webUrl,
                    onUrlChange = { webUrl = it },
                    sourcesText = webSourcesText,
                    onSourcesChange = { webSourcesText = it },
                    state = webState,
                    onTranslate = { submitWeb() },
                    onRetry = { submitWeb() },
                    onSwitchLanguage = { openLanguagePicker(true) },
                    onCopy = { value -> copyToClipboard(value) },
                    onDismiss = { webState = WebTranslateState.Idle },
                )
            }

            PyNotice(
                title = tr("功能说明"),
                content = tr("在聊天消息的长按菜单中可使用消息翻译与语音转文字。图片文字识别与翻译未在当前版本提供。"),
            )
            Spacer(Modifier.height(12.dp))
        }
    }

    if (showLanguagePicker) {
        TranslateLanguageDialog(
            preferences = preferences,
            onDismiss = {
                showLanguagePicker = false
                retranslateAfterPick = false
            },
            onFollowSystem = { applyPreferences(preferences.followSystem()) },
            onSelect = { code -> applyPreferences(preferences.selectLanguage(code)) },
        )
    }
}

@Composable
private fun TextTranslateSection(
    text: String,
    onTextChange: (String) -> Unit,
    state: TranslateEntryState?,
    expanded: Boolean,
    onTranslate: () -> Unit,
    onRetry: () -> Unit,
    onSwitchLanguage: () -> Unit,
    onCopy: (String) -> Unit,
    onCollapse: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type

    TranslateTextArea(
        value = text,
        onValueChange = onTextChange,
        placeholder = tr("输入要翻译的文字"),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        PyPrimaryButton(
            text = tr("翻译"),
            onClick = onTranslate,
            enabled = text.isNotBlank() && state !is TranslateEntryState.Loading,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    when (state) {
        null -> Unit
        TranslateEntryState.Loading -> LoadingRow(label = tr("正在翻译…"))
        is TranslateEntryState.Ready -> {
            if (expanded) {
                PyGroupedCard {
                    Column(Modifier.fillMaxWidth().padding(14.dp)) {
                        Text(tr("译文"), style = type.footnote, color = colors.secondaryText)
                        Spacer(Modifier.height(4.dp))
                        Text(state.text, style = type.body, color = colors.primaryText)
                        if (!state.note.isNullOrBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(state.note, style = type.caption, color = colors.tertiaryText)
                        }
                    }
                }
                ActionRow(
                    items = listOf(
                        tr("复制") to { onCopy(state.text) },
                        tr("重译") to onRetry,
                        tr("切换语言") to onSwitchLanguage,
                        tr("收起") to onCollapse,
                    ),
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PySecondaryButton(tr("展开译文"), { onTranslate() }, Modifier.weight(1f))
                    PySecondaryButton(tr("关闭"), onDismiss, Modifier.weight(1f))
                }
            }
        }
        is TranslateEntryState.Failed -> {
            PyNotice(
                title = tr("翻译失败"),
                content = state.message,
                tone = PyNoticeTone.Error,
            )
            ActionRow(
                items = listOf(
                    tr("重试") to onRetry,
                    tr("切换语言") to onSwitchLanguage,
                    tr("关闭") to onDismiss,
                ),
            )
        }
    }
}

@Composable
private fun WebTranslateSection(
    url: String,
    onUrlChange: (String) -> Unit,
    sourcesText: String,
    onSourcesChange: (String) -> Unit,
    state: WebTranslateState,
    onTranslate: () -> Unit,
    onRetry: () -> Unit,
    onSwitchLanguage: () -> Unit,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type

    PySectionHeader(tr("网页地址"))
    PySearchField(
        value = url,
        onValueChange = onUrlChange,
        placeholder = tr("网页地址（可选）"),
        modifier = Modifier.fillMaxWidth(),
    )
    PySectionHeader(tr("网页文本"))
    TranslateTextArea(
        value = sourcesText,
        onValueChange = onSourcesChange,
        placeholder = tr("网页文本（每行一段，最多 200 段）"),
        modifier = Modifier.fillMaxWidth(),
    )
    PyPrimaryButton(
        text = tr("翻译网页"),
        onClick = onTranslate,
        enabled = sourcesText.isNotBlank() && state !is WebTranslateState.Loading,
        modifier = Modifier.fillMaxWidth(),
    )

    when (val current = state) {
        WebTranslateState.Idle -> Unit
        WebTranslateState.Loading -> LoadingRow(label = tr("正在翻译…"))
        is WebTranslateState.Failed -> {
            PyNotice(
                title = tr("翻译失败"),
                content = current.message,
                tone = PyNoticeTone.Error,
            )
            ActionRow(
                items = listOf(
                    tr("重试") to onRetry,
                    tr("切换语言") to onSwitchLanguage,
                    tr("关闭") to onDismiss,
                ),
            )
        }
        is WebTranslateState.Ready -> {
            PyGroupedCard {
                current.pairs.forEachIndexed { index, (source, translation) ->
                    Column(Modifier.fillMaxWidth().padding(14.dp)) {
                        Text(tr("原文"), style = type.footnote, color = colors.secondaryText)
                        Spacer(Modifier.height(2.dp))
                        Text(source, style = type.body, color = colors.secondaryText)
                        Spacer(Modifier.height(8.dp))
                        Text(tr("译文"), style = type.footnote, color = colors.secondaryText)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = translation.ifBlank { "—" },
                            style = type.body,
                            color = colors.primaryText,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = tr("复制译文"),
                            style = type.footnote,
                            color = colors.accent,
                            modifier = Modifier.clickable { onCopy(translation) },
                        )
                    }
                    if (index != current.pairs.lastIndex) PyRowDivider()
                }
            }
            val note = if (current.brandWording.isNullOrBlank()) {
                TranslateLanguages.label(current.toLang)
            } else {
                "${current.brandWording} · ${TranslateLanguages.label(current.toLang)}"
            }
            Text(note, style = type.caption, color = colors.tertiaryText)
            ActionRow(
                items = listOf(
                    tr("重译") to onRetry,
                    tr("切换语言") to onSwitchLanguage,
                    tr("关闭") to onDismiss,
                ),
            )
        }
    }
}

@Composable
private fun LoadingRow(label: String) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PySpinner(label = label)
        Text(label, style = PyTheme.type.body, color = colors.secondaryText)
    }
}

@Composable
private fun ActionRow(items: List<Pair<String, () -> Unit>>) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items.forEach { (label, action) ->
            PySecondaryButton(
                text = label,
                onClick = action,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun TranslateTextArea(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    minHeight: Int = 120,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(colors.cardBackground)
            .border(0.5.dp, colors.separator, shape)
            .padding(12.dp),
    ) {
        if (value.isEmpty()) {
            Text(placeholder, style = type.body, color = colors.tertiaryText)
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            textStyle = type.body.copy(color = colors.primaryText),
            cursorBrush = SolidColor(colors.accent),
            modifier = Modifier.fillMaxWidth().heightIn(min = minHeight.dp),
        )
    }
}

@Composable
private fun TranslateLanguageDialog(
    preferences: TranslatePreferences,
    onDismiss: () -> Unit,
    onFollowSystem: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    PyDialog(
        onDismiss = onDismiss,
        title = tr("翻译语言"),
        size = PyDialogSize.Sm,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 480.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            LanguageChoiceRow(
                label = tr("跟随系统语言"),
                selected = preferences.followSystemLanguage,
                onClick = onFollowSystem,
            )
            PyRowDivider()
            val languages = TranslateLanguages.all()
            languages.forEachIndexed { index, language ->
                LanguageChoiceRow(
                    label = language.label,
                    selected = !preferences.followSystemLanguage &&
                        preferences.selectedOrDefault == language.code,
                    onClick = { onSelect(language.code) },
                )
                if (index != languages.lastIndex) PyRowDivider()
            }
        }
    }
}

@Composable
private fun LanguageChoiceRow(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = PyTheme.type.body,
            color = colors.primaryText,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Icon(
                imageVector = PyIcons.check,
                contentDescription = tr("已选择"),
                tint = colors.accent,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}