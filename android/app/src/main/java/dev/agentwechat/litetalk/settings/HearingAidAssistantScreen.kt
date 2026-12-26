package dev.agentwechat.litetalk.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

private enum class HearingGainPreset(val label: String, val gainDb: Float) {
    Mild("轻度 +6dB", 6f),
    Standard("标准 +12dB", 12f),
    Strong("增强 +18dB", 18f),
}

/**
 * Low-latency local voice pass-through pipeline with [LoudnessEnhancer] gain.
 * Intended for wired/Bluetooth headset listening to avoid speaker feedback.
 */
private class LocalVoiceAmplifier {
    private val active = AtomicBoolean(false)
    private var worker: Thread? = null
    @Volatile
    private var targetGainMb: Int = 1200
    @Volatile
    private var enhancer: LoudnessEnhancer? = null

    fun setGainDb(db: Float) {
        val mb = (db.coerceIn(0f, 24f) * 100f).roundToInt()
        targetGainMb = mb
        runCatching { enhancer?.setTargetGain(mb) }
    }

    fun start(): Result<Unit> = runCatching {
        if (active.getAndSet(true)) return@runCatching
        val sampleRate = 16_000
        val inBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(2048)
        val outBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(2048)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            inBuf,
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(outBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val fx = runCatching {
            LoudnessEnhancer(track.audioSessionId).apply {
                setTargetGain(targetGainMb)
                enabled = true
            }
        }.getOrNull()
        enhancer = fx

        val thread = Thread(
            {
                val pcm = ShortArray(inBuf / 2)
                try {
                    recorder.startRecording()
                    track.play()
                    while (active.get()) {
                        val read = recorder.read(pcm, 0, pcm.size)
                        if (read > 0) {
                            track.write(pcm, 0, read)
                        }
                    }
                } catch (_: Throwable) {
                    // Stop cleanly on audio focus/device loss
                } finally {
                    runCatching { fx?.release() }
                    enhancer = null
                    runCatching { recorder.stop(); recorder.release() }
                    runCatching { track.stop(); track.release() }
                }
            },
            "litetalk-hearing-amp",
        )
        worker = thread
        thread.start()
    }.onFailure {
        active.set(false)
    }

    fun stop() {
        active.set(false)
        runCatching { worker?.join(300) }
        worker = null
    }
}

/**
 * Accessibility Hearing-Aid Assistant screen:
 * - Real-time speech-to-text large captions via system [SpeechRecognizer]
 * - Text-to-speech spoken reply via system [TextToSpeech]
 * - Local headset audio gain amplification via [LoudnessEnhancer]
 */
@Composable
internal fun HearingAidAssistantScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = PyTheme.colors
    val type = PyTheme.type

    val hasMicPermission = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    var listening by remember { mutableStateOf(false) }
    var partialCaption by remember { mutableStateOf("") }
    val captionHistory = remember { mutableStateListOf<String>() }
    var largeCaption by remember { mutableStateOf(true) }
    var boostEnabled by remember { mutableStateOf(false) }
    var gainDb by remember { mutableFloatStateOf(HearingGainPreset.Standard.gainDb) }
    var replyDraft by remember { mutableStateOf("") }
    var speechRate by remember { mutableFloatStateOf(0.95f) }
    var statusText by remember { mutableStateOf<String?>(null) }

    val amplifier = remember { LocalVoiceAmplifier() }
    var recognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }
    var ttsReady by remember { mutableStateOf(false) }
    val tts = remember(context) {
        TextToSpeech(context.applicationContext) { code ->
            ttsReady = code == TextToSpeech.SUCCESS
        }
    }

    fun launchRecognizerCycle() {
        val sr = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.CHINA.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        runCatching { sr.startListening(intent) }
    }

    fun startCaptions() {
        if (!hasMicPermission) {
            statusText = "请先在系统设置中授予麦克风权限"
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            statusText = "当前设备未安装系统语音识别服务，可使用下方文字播报与人声增益"
            return
        }
        val sr = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also { created ->
            created.setRecognitionListener(
                object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        statusText = "正在实时聆听并转写字幕…"
                    }

                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit

                    override fun onError(error: Int) {
                        if (listening) {
                            launchRecognizerCycle()
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val line = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (line.isNotEmpty()) {
                            captionHistory.add(0, line)
                            while (captionHistory.size > 40) captionHistory.removeAt(captionHistory.lastIndex)
                        }
                        partialCaption = ""
                        if (listening) launchRecognizerCycle()
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val line = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (line.isNotEmpty()) partialCaption = line
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                },
            )
            recognizer = created
        }
        listening = true
        launchRecognizerCycle()
    }

    fun stopCaptions() {
        listening = false
        runCatching { recognizer?.stopListening() }
        runCatching { recognizer?.cancel() }
        statusText = "实时字幕已停止"
    }

    fun speakOut(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (!ttsReady) {
            statusText = "系统语音合成尚未就绪"
            return
        }
        runCatching {
            tts.language = Locale.CHINA
            tts.setSpeechRate(speechRate)
            tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "litetalk_tts_${System.currentTimeMillis()}")
            statusText = "正在语音播报…"
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            listening = false
            amplifier.stop()
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts.stop(); tts.shutdown() }
        }
    }

    val quickPhrases = listOf(
        "您好，我听力不太好，请说慢一点。",
        "请稍等一下，我正在看屏幕字幕。",
        "没听清，麻烦再重复一遍可以吗？",
        "好的，我明白了，谢谢您。",
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(title = "无障碍 · 听障助听模式", onBack = onBack)

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                statusText?.let { msg ->
                    Text(msg, style = type.footnote, color = colors.accent, modifier = Modifier.padding(bottom = 4.dp))
                }
                PySectionHeader("实时语音转大字字幕")
                PyGroupedCard {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = partialCaption.ifBlank {
                                captionHistory.firstOrNull() ?: "点击下方按钮开始实时拾音，对话内容将转为大字字幕。"
                            },
                            style = type.body.copy(
                                fontSize = if (largeCaption) 22.sp else 16.sp,
                                lineHeight = if (largeCaption) 30.sp else 22.sp,
                            ),
                            color = colors.primaryText,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PyPrimaryButton(
                                text = if (listening) "停止实时字幕" else "开启实时字幕",
                                onClick = { if (listening) stopCaptions() else startCaptions() },
                                modifier = Modifier.weight(1f),
                            )
                            PyFilterPill(
                                label = if (largeCaption) "超大字" else "标准字",
                                selected = largeCaption,
                                onClick = { largeCaption = !largeCaption },
                            )
                        }
                    }
                }
            }

            item {
                PySectionHeader("耳机人声增益放大")
                PyGroupedCard {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("开启实时人声增益（建议佩戴耳机）", style = type.body, color = colors.primaryText)
                                Text("通过系统音频增益提升近场人声清晰度，避免外放啸叫。", style = type.caption, color = colors.secondaryText)
                            }
                            Switch(
                                checked = boostEnabled,
                                onCheckedChange = { enabled ->
                                    if (enabled && !hasMicPermission) {
                                        statusText = "请先授予麦克风权限后再开启人声增益"
                                        return@Switch
                                    }
                                    boostEnabled = enabled
                                    if (enabled) {
                                        amplifier.setGainDb(gainDb)
                                        amplifier.start()
                                            .onSuccess { statusText = "耳机人声增益已开启 (+${gainDb.roundToInt()}dB)" }
                                            .onFailure {
                                                boostEnabled = false
                                                statusText = "启动音频增益失败：${it.message}"
                                            }
                                    } else {
                                        amplifier.stop()
                                        statusText = "耳机人声增益已关闭"
                                    }
                                },
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            HearingGainPreset.entries.forEach { preset ->
                                PyFilterPill(
                                    label = preset.label,
                                    selected = gainDb.roundToInt() == preset.gainDb.roundToInt(),
                                    onClick = {
                                        gainDb = preset.gainDb
                                        amplifier.setGainDb(preset.gainDb)
                                    },
                                )
                            }
                        }
                        Column {
                            Text("增益强度：+${gainDb.roundToInt()} dB", style = type.caption, color = colors.secondaryText)
                            Slider(
                                value = gainDb,
                                onValueChange = {
                                    gainDb = it
                                    amplifier.setGainDb(it)
                                },
                                valueRange = 0f..24f,
                            )
                        }
                    }
                }
            }

            item {
                PySectionHeader("文字转语音播报（替我说）")
                PyGroupedCard {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = replyDraft,
                            onValueChange = { replyDraft = it },
                            label = { Text("输入要朗读给对方听的话") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PyPrimaryButton(
                                text = "语音播报",
                                onClick = { speakOut(replyDraft) },
                                enabled = replyDraft.isNotBlank(),
                                modifier = Modifier.weight(1f),
                            )
                            PySecondaryButton(
                                text = "停止朗读",
                                onClick = { runCatching { tts.stop() } },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Column {
                            Text("播报语速：${"%.2fx".format(speechRate)}", style = type.caption, color = colors.secondaryText)
                            Slider(
                                value = speechRate,
                                onValueChange = { speechRate = it },
                                valueRange = 0.6f..1.4f,
                            )
                        }
                        PyRowDivider()
                        quickPhrases.forEachIndexed { idx, phrase ->
                            if (idx > 0) PyRowDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        replyDraft = phrase
                                        speakOut(phrase)
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(phrase, style = type.footnote, color = colors.primaryText, modifier = Modifier.weight(1f))
                                Icon(PyIcons.speaker, contentDescription = "播报", tint = colors.accent, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }

            if (captionHistory.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PySectionHeader("最近字幕记录 (${captionHistory.size})")
                        Text(
                            text = "清空",
                            style = type.footnote,
                            color = colors.destructive,
                            modifier = Modifier.clickable { captionHistory.clear() },
                        )
                    }
                }
                items(captionHistory) { line ->
                    PyGroupedCard {
                        Text(
                            text = line,
                            style = type.body,
                            color = colors.primaryText,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}
