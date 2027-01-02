package com.abdullah.visionbridge.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.abdullah.visionbridge.capture.FloatingModeButton

/** The floating mode button: what it does, whether it shows, and the one switch it may need. */
@Composable
internal fun FloatingModeButtonSection(onOpenAccessibilitySettings: () -> Unit) {
    val context = LocalContext.current
    var shown by remember { mutableStateOf(FloatingModeButton.enabled(context)) }
    SectionTitle("زر الأوضاع العائم")
    AccessibleSwitchRow(
        title = "إظهار زر الأوضاع أثناء المشاركة",
        description = "زر دائري يطفو فوق تطبيق النظارة أو الكاميرا. ضغطة واحدة تنقلك بين القراءة والوصف والرفيق، " +
            "ويُنطق الوضع الجديد. الضغط المطوّل يُسكت الكلام، وفي الرفيق يغلق الميكروفون أو يفتحه. يعمل أيضًا بدون إنترنت. يمكن سحبه إلى أي مكان، ولا يظهر في الصورة الملتقطة.",
        checked = shown,
        onCheckedChange = { on ->
            shown = on
            FloatingModeButton.setEnabled(context, on)
        },
    )
    OutlinedButton(
        onClick = onOpenAccessibilitySettings,
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) { Text("تفعيل اختصار VisionBridge في تسهيل الاستخدام، ليظهر الزر بلا أذونات إضافية") }
}
