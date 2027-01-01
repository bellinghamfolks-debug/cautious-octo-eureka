package com.abdullah.visionbridge.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.abdullah.visionbridge.BuildConfig
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.model.CaptureProfile
import com.abdullah.visionbridge.domain.model.SceneDescriptionStyle
import com.abdullah.visionbridge.domain.model.ViewportMode
import kotlin.math.roundToInt

/**
 * 3.7 settings surface. Only controls with a verified runtime effect are exposed here.
 * Legacy model selection, legacy cloud trust gate and forced-cellular controls were intentionally
 * removed because the Live-only pipeline did not obey them.
 */
@Composable
fun VerifiedSettingsScreen(
    state: MainUiState,
    onSaveApiKey: (String) -> Unit,
    onDeleteApiKey: () -> Unit,
    onSpeechChange: (Boolean) -> Unit,
    onCaptureProfileChange: (CaptureProfile) -> Unit,
    onInterruptSpeechChange: (Boolean) -> Unit,
    onSceneDescriptionStyleChange: (SceneDescriptionStyle) -> Unit,
    onSpeechRateChange: (Float) -> Unit,
    onLiveVoiceChange: (String) -> Unit,
    onPreviousModelsChange: (Boolean) -> Unit,
    onPreviewVoice: (String) -> Unit,
    onUseLocalOcrChange: (Boolean) -> Unit,
    onDescribeAlongsideTextChange: (Boolean) -> Unit,
    onViewportModeChange: (ViewportMode) -> Unit,
    onCaptureFailureEvidenceChange: (Boolean) -> Unit,
    readingAudioEvidence: Boolean,
    onReadingAudioEvidenceChange: (Boolean) -> Unit,
    comprehensiveDiagnostics: Boolean,
    onComprehensiveDiagnosticsChange: (Boolean) -> Unit,
    comprehensiveMicrophone: Boolean,
    onComprehensiveMicrophoneChange: (Boolean) -> Unit,
    onDiscardReadingAudio: () -> Unit,
    onDiscardEvidenceFrames: () -> Unit,
    onOpenAccessibilityShortcutSettings: () -> Unit,
    onExportDiagnostics: () -> Unit,
    onExportCompactDiagnostics: () -> Unit,
    onClearDiagnosticHistory: () -> Unit,
    onBack: () -> Unit,
    onMessageConsumed: () -> Unit,
) {
    var confirmClearHistory by remember { mutableStateOf(false) }
    var apiKey by remember { mutableStateOf("") }
    var speechRateDraft by remember(state.settings.speechRate) {
        mutableFloatStateOf(state.settings.speechRate)
    }
    val snackbarHost = remember { SnackbarHostState() }

    BackHandler(onBack = onBack)
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbarHost.showSnackbar(it)
            onMessageConsumed()
        }
    }

    androidx.compose.runtime.CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        if (confirmClearHistory) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { confirmClearHistory = false },
                title = { Text("حذف التشخيص السابق بالكامل؟") },
                text = { Text("سيُحذف كل سجل التشخيص والصور وملفات المشاركة المحفوظة داخل هذا التطبيق. لا تتأثر إعداداتك أو مفتاح Gemini. لا تُحذف النسخ التي شاركتها أو حفظتها خارج التطبيق. سيبدأ تسجيل جديد تلقائيًا، ولا يمكن التراجع عن الحذف.") },
                confirmButton = {
                    Button(onClick = { confirmClearHistory = false; onClearDiagnosticHistory() }) {
                        Text("حذف التشخيص بالكامل")
                    }
                },
                dismissButton = {
                    OutlinedButton(onClick = { confirmClearHistory = false }) { Text("إلغاء") }
                },
            )
        }
        Scaffold(snackbarHost = { SnackbarHost(snackbarHost) }) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    "الإعدادات الموثقة",
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.semantics { heading() },
                )
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    Text(" رجوع")
                }
                Text(
                    "الإصدار ${BuildConfig.VERSION_NAME}، Build ${BuildConfig.VERSION_CODE}",
                    modifier = Modifier.semantics {
                        contentDescription = "VisionBridge ${BuildConfig.VERSION_NAME}، Build ${BuildConfig.VERSION_CODE}"
                    },
                )

                SectionTitle("المحرك الفعلي")
                Text(
                    if (state.settings.useLocalOcr && state.settings.mode == AnalysisMode.TEXT_READING) {
                        "القراءة: على الجهاز بالكامل، والنطق بصوت أندرويد. لا يخرج شيء من الهاتف."
                    } else {
                        "القراءة: يستخرج الهاتف النص وينطقه Gemini بصوته. الوصف والرفيق: عبر Gemini Live."
                    },
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )

                SectionTitle("Gemini API Key")
                Text(if (state.hasApiKey) "المفتاح محفوظ ومشفّر على الجهاز." else "لا يوجد مفتاح محفوظ.")
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("Gemini API Key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = "حقل Gemini API Key، القيمة مخفية"
                    },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { onSaveApiKey(apiKey); apiKey = "" },
                        enabled = apiKey.isNotBlank(),
                        modifier = Modifier.weight(1f).height(56.dp),
                    ) { Text("حفظ") }
                    OutlinedButton(
                        onClick = onDeleteApiKey,
                        enabled = state.hasApiKey,
                        modifier = Modifier.weight(1f).height(56.dp),
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null)
                        Text(" حذف")
                    }
                }

                SectionTitle("قص نافذة النظارة")
                Text(
                    "النسب مقيسة من لقطة أفقية 1356×610 لنافذة «شارك رؤيتك»: الكاميرا من x 68 إلى " +
                        "1034 و y 76 إلى 533، وتُطبّق على دقة الشاشة الحالية.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                // The crop is refused outright when the capture is not the landscape shape it was
                // measured from — an upright phone camera, for instance. Saying so here is the
                // difference between a setting that looks active and one that is.
                Text(
                    "لا يُطبّق القص إلا على لقطة أفقية بنفس نسبة المرجع. عند رفضه يُسجَّل السبب " +
                        "في ملف التشخيص باسم esightCalibrationReason.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                ViewportMode.entries.forEach { mode ->
                    val selected = state.settings.viewportMode == mode
                    val title = when (mode) {
                        ViewportMode.AUTO -> "تلقائي"
                        ViewportMode.ESIGHT_FIXED -> "eSight ثابت"
                        ViewportMode.ESIGHT_TEXT_SAFE -> "eSight نص آمن، موصى به"
                    }
                    val detail = when (mode) {
                        ViewportMode.AUTO -> "يكتشف الحواف السوداء تلقائيًا. استخدمه لمصادر غير eSight."
                        ViewportMode.ESIGHT_FIXED -> "يستخدم نافذة eSight المعايرة في قراءة النص ووصف المشهد."
                        ViewportMode.ESIGHT_TEXT_SAFE -> "في قراءة النص يستخدم نافذة eSight الثابتة ولا يسمح لظلام المحتوى أو البطاقة أن يغيّر القص. وصف المشهد يبقى تلقائيًا."
                    }
                    OutlinedButton(
                        onClick = { onViewportModeChange(mode) },
                        modifier = Modifier.fillMaxWidth().height(64.dp).semantics {
                            contentDescription = "$title. $detail. ${if (selected) "مختار" else "غير مختار"}"
                        },
                    ) { Text(if (selected) "✓ $title" else title) }
                }

                if (state.settings.mode == AnalysisMode.TEXT_READING) {
                    SectionTitle("مصدر قراءة النص")
                    AccessibleSwitchRow(
                        title = "استخدام PP-OCRv5 على الجهاز",
                        description = if (state.settings.useLocalOcr) {
                            "الصور لا تُرسل إلى Gemini للقراءة. هذا اختيار صريح وليس مسارًا احتياطيًا."
                        } else {
                            "يستخرج التطبيق السطور الواضحة من الصورة على جهازك، ثم ينطقها بصوت Gemini المباشر."
                        },
                        checked = state.settings.useLocalOcr,
                        onCheckedChange = onUseLocalOcrChange,
                    )

                    if (!state.settings.useLocalOcr) {
                        AccessibleSwitchRow(
                            title = "جملة وصفية بعد النص",
                            description = if (state.settings.describeAlongsideText) {
                                "يُرسل الإطار إلى Gemini لإضافة وصف موجز بعد القراءة إذا كان المشهد ظاهرًا."
                            } else {
                                "الناتج نص فقط. لا يُطلب أي وصف للمشهد أو الإضاءة."
                            },
                            checked = state.settings.describeAlongsideText,
                            onCheckedChange = onDescribeAlongsideTextChange,
                        )
                    }

                    SectionTitle("أسلوب التقاط النص")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = state.settings.captureProfile == CaptureProfile.STABLE,
                            onClick = { onCaptureProfileChange(CaptureProfile.STABLE) },
                            label = { Text("ثابت ودقيق") },
                            modifier = Modifier.weight(1f).height(56.dp),
                        )
                        FilterChip(
                            selected = state.settings.captureProfile == CaptureProfile.FAST_TEXT,
                            onClick = { onCaptureProfileChange(CaptureProfile.FAST_TEXT) },
                            label = { Text("سريع") },
                            modifier = Modifier.weight(1f).height(56.dp),
                        )
                    }
                    Text(
                        if (state.settings.captureProfile == CaptureProfile.STABLE) {
                            "للملصقات والمستندات والنص الصغير."
                        } else {
                            "للترجمة والشريط المتحرك، مع الاحتفاظ بأحدث لقطة."
                        },
                    )
                } else {
                    SectionTitle("تفصيل وصف المشهد")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = state.settings.sceneDescriptionStyle == SceneDescriptionStyle.COMPREHENSIVE,
                            onClick = { onSceneDescriptionStyleChange(SceneDescriptionStyle.COMPREHENSIVE) },
                            label = { Text("مفصل") },
                            modifier = Modifier.weight(1f).height(56.dp),
                        )
                        FilterChip(
                            selected = state.settings.sceneDescriptionStyle == SceneDescriptionStyle.BRIEF,
                            onClick = { onSceneDescriptionStyleChange(SceneDescriptionStyle.BRIEF) },
                            label = { Text("موجز") },
                            modifier = Modifier.weight(1f).height(56.dp),
                        )
                    }
                }

                // Out of the PP-OCR block it was buried in until build 63, where it was unreachable
                // for anyone using the cloud path — and labelled as local-only, which stopped being
                // true when Smart Target started governing the live lane as well.
                SectionTitle("مقاطعة النطق")
                AccessibleSwitchRow(
                    title = "إيقاف النطق عند تغيّر الهدف",
                    description = if (state.settings.interruptSpeechOnVisualChange) {
                        "عند تأكّد أن الكاميرا انتقلت إلى هدف آخر يتوقف النطق الحالي فورًا. " +
                            "الاهتزاز والتقريب وتغيّر الإضاءة لا تقاطع وحدها. يعمل في المسارين."
                    } else {
                        "الجملة الحالية تُكمل حتى نهايتها وإن انتقلت الكاميرا. يعمل في المسارين."
                    },
                    checked = state.settings.interruptSpeechOnVisualChange,
                    onCheckedChange = onInterruptSpeechChange,
                )

                SectionTitle("نموذج Gemini")
                AccessibleSwitchRow(
                    title = "العودة إلى النماذج السابقة",
                    description = if (state.settings.previousModels) {
                        "مفعّل: القراءة والوصف والرفيق على النماذج السابقة. أطفئه للعودة إلى أحدث نموذج."
                    } else {
                        "مطفأ: القراءة والوصف والرفيق على أحدث نموذج، Gemini Live 1. لا ينتقل التطبيق بينهما من نفسه. " +
                            "فعّله إذا أخبرك التطبيق أن النموذج الجديد لا يستجيب."
                    },
                    checked = state.settings.previousModels,
                    onCheckedChange = onPreviousModelsChange,
                )

                SectionTitle("النطق")
                AccessibleSwitchRow(
                    title = "نطق النتائج تلقائيًا",
                    description = "تسمع القراءة السحابية ووصف المشهد بصوت Gemini المباشر. تستخدم القراءة المحلية صوت أندرويد.",
                    checked = state.settings.speechEnabled,
                    onCheckedChange = onSpeechChange,
                )
                Text("سرعة النطق: ${(speechRateDraft * 100).roundToInt()}٪")
                Slider(
                    value = speechRateDraft,
                    onValueChange = { speechRateDraft = it },
                    onValueChangeFinished = { onSpeechRateChange(speechRateDraft) },
                    valueRange = AppSettings.MIN_SPEECH_RATE..AppSettings.MAX_SPEECH_RATE,
                    steps = 11,
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = "سرعة النطق ${(speechRateDraft * 100).roundToInt()} بالمئة"
                    },
                )

                Text(
                    "تنطبق السرعة على صوت Gemini في القراءة والوصف والرفيق، وعلى صوت أندرويد في القراءة المحلية، من دون تغيير طبقة الصوت.",
                    style = MaterialTheme.typography.bodyMedium,
                )

                LiveVoiceSection(state.settings.liveVoice, onLiveVoiceChange, onPreviewVoice)

                FloatingModeButtonSection(onOpenAccessibilityShortcutSettings)

                UnrestrictedRunningSection()

                CompanionOptionsSection()

                SectionTitle("التشخيص")
                OutlinedButton(
                    onClick = { confirmClearHistory = true },
                    enabled = !state.capture.isRunning,
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) { Text("حذف التشخيص السابق بالكامل") }
                if (state.capture.isRunning) Text("أوقف القراءة أولًا لحذف التشخيص السابق بأمان")
                AccessibleSwitchRow(
                    title = "حفظ صورة الشاشة عند فشل القراءة",
                    description = if (state.settings.captureFailureEvidence) {
                        "مفعّل مؤقتًا. قد يحتوي ملف التشخيص صورًا لما كنت تنظر إليه."
                    } else {
                        "مطفأ. لا تُحفظ لقطات جديدة."
                    },
                    checked = state.settings.captureFailureEvidence,
                    onCheckedChange = onCaptureFailureEvidenceChange,
                )
                OutlinedButton(
                    onClick = onDiscardEvidenceFrames,
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) {
                    Icon(Icons.Default.Delete, contentDescription = null)
                    Text(" حذف اللقطات المحفوظة")
                }
                AccessibleSwitchRow(
                    title = "التشخيص الشامل للتجارب",
                    description = "لمدة 40 دقيقة: كل صورة أُرسلت إلى Gemini كما هي، وكل ما قاله Gemini بصوته " +
                        "ونصه في القراءة والوصف والرفيق، وكلامك مع الرفيق نصًا، وشاشة الرفيق. قد يبلغ الملف " +
                        "مئات الميجابايت. يبقى مفعّلًا حتى تطفئه، ويُحذف تلقائيًا بعد 14 يومًا.",
                    checked = comprehensiveDiagnostics,
                    onCheckedChange = onComprehensiveDiagnosticsChange,
                )
                if (comprehensiveDiagnostics) {
                    AccessibleSwitchRow(
                        title = "تسجيل الميكروفون في الرفيق",
                        description = "يسجّل صوتك وصوت من حولك أثناء الرفيق، ضمن التشخيص الشامل فقط. " +
                            "فعّله فقط عندما تحتاج أن أسمع ما قلته بالضبط، وأطفئه بعد التجربة.",
                        checked = comprehensiveMicrophone,
                        onCheckedChange = onComprehensiveMicrophoneChange,
                    )
                }
                AccessibleSwitchRow(
                    title = "حفظ صوت القراءة للتشخيص",
                    description = "يحفظ مقاطع صوت القراءة التي شغّلها أندرويد عند تفعيله. قد تتضمن ما قرأته. " +
                        "يمكنك إيقاف الحفظ في أي وقت. لا يسجّل الميكروفون أو الرفيق.",
                    checked = readingAudioEvidence,
                    onCheckedChange = onReadingAudioEvidenceChange,
                )
                OutlinedButton(
                    onClick = onDiscardReadingAudio,
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) { Text("حذف عينات صوت القراءة") }
                Button(
                    onClick = onExportDiagnostics,
                    modifier = Modifier.fillMaxWidth().height(56.dp).semantics {
                        contentDescription = "مشاركة ملف التشخيص. إذا كان أكبر من 28 ميجا يُقسَّم إلى أجزاء تُرسل كلها."
                    },
                ) { Text("مشاركة ملف التشخيص (يُقسَّم تلقائيًا)") }
                OutlinedButton(
                    onClick = onExportCompactDiagnostics,
                    modifier = Modifier.fillMaxWidth().height(56.dp).semantics {
                        contentDescription = "مشاركة ملف مختصر أقل من 30 ميجا: السجل كاملًا والصور المرسلة وصوت Gemini، الأحدث أولًا."
                    },
                ) { Text("مشاركة ملف مختصر (أقل من 30 ميجا)") }
            }
        }
    }
}

/**
 * One Gemini voice for reading, describing and the companion, each with a real sample. Selecting and
 * listening are separate, large buttons, so TalkBack users can hear a voice before choosing it.
 */
@Composable
private fun LiveVoiceSection(current: String, onChoose: (String) -> Unit, onPreview: (String) -> Unit) {
    SectionTitle("صوت Gemini: القراءة والوصف والرفيق")
    Text(
        "صوت واحد لكل الأوضاع. «استمع» يُسمعك جملة قصيرة بالصوت نفسه وبالسرعة المختارة أعلاه؛ تحتاج اتصالًا بالإنترنت.",
        style = MaterialTheme.typography.bodyMedium,
    )
    val options = listOf(com.abdullah.visionbridge.data.gemini.LiveVoices.DEFAULT to ("الافتراضي" to "صوت Gemini المعتاد")) +
        com.abdullah.visionbridge.data.gemini.LiveVoices.all.map { it.name to (it.label to it.character) }
    options.forEach { (name, text) ->
        val (label, character) = text
        val selected = current == name
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { onChoose(name) },
                modifier = Modifier.weight(1f).height(64.dp).semantics {
                    contentDescription = "$label، $character. ${if (selected) "مختار" else "اضغط لاختياره"}"
                },
            ) { Text(if (selected) "✓ $label · $character" else "$label · $character") }
            Button(
                onClick = { onPreview(name) },
                modifier = Modifier.height(64.dp).semantics { contentDescription = "استمع إلى صوت $label" },
            ) { Text("استمع") }
        }
    }
}

