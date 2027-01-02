package com.abdullah.visionbridge.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.abdullah.visionbridge.data.phone.PhoneModel

/** One switch for all three modes, and the model that has to be fetched once for it. */
@Composable
fun OfflineSection(onPhone: Boolean, onChange: (Boolean) -> Unit, model: PhoneModel.State, onFetch: (overMobileData: Boolean) -> Unit, onRemove: () -> Unit,
    arabicVoice: Boolean? = null, onOpenVoices: () -> Unit = {}) {
    SectionTitle("العمل بدون إنترنت")
    AccessibleSwitchRow(
        title = "كل شيء داخل الهاتف",
        description = if (onPhone) "القراءة والوصف والرفيق داخل الهاتف، بصوت الهاتف. لا تخرج أي صورة أو صوت منه."
            else "القراءة والوصف والرفيق عبر Gemini المباشر بالإنترنت، وهو أدق وأجمل صوتًا.",
        checked = onPhone,
        onCheckedChange = onChange,
    )
    if (onPhone && arabicVoice == false) {
        Text("لا يوجد في الهاتف صوت عربي يعمل بدون إنترنت، فلن تسمع شيئًا. ثبّته من إعدادات النطق.", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
    }
    OutlinedButton(onClick = onOpenVoices, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("فتح إعدادات صوت الهاتف") }
    val line = when (model) {
        PhoneModel.State.Absent -> "النموذج المحلي غير موجود. بدونه يعمل القارئ الصغير للقراءة فقط، ولا يعمل الوصف ولا الرفيق. حجمه ثلاثة جيجابايت ونصف، ويُنزّل مرة واحدة."
        is PhoneModel.State.Coming -> if (model.waiting) "التنزيل ينتظر الشبكة. وصل ${model.percent} بالمئة." else "جارٍ التنزيل. ${model.percent} بالمئة. يمكنك إغلاق التطبيق، وسيستمر."
        PhoneModel.State.Checking -> "وصل الملف. جارٍ التأكد من سلامته."
        PhoneModel.State.Ready -> "النموذج المحلي جاهز وسليم."
        is PhoneModel.State.Failed -> model.reason
    }
    // Read out when the state changes, and at every quarter of the way; not at each of a hundred steps.
    val spoken = if (model is PhoneModel.State.Coming) "${model.waiting}${model.percent / 25}" else model.toString()
    val announced = remember(spoken) { line }
    Text(line, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite; contentDescription = announced })
    when (model) {
        PhoneModel.State.Absent, is PhoneModel.State.Failed -> {
            Button(onClick = { onFetch(false) }, modifier = Modifier.fillMaxWidth().height(64.dp)) { Text("تنزيل عبر الواي فاي فقط") }
            OutlinedButton(onClick = { onFetch(true) }, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("تنزيل حتى ببيانات الجوال") }
        }
        is PhoneModel.State.Coming -> OutlinedButton(onClick = onRemove, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("إلغاء التنزيل") }
        PhoneModel.State.Ready -> {
            var sure by remember { mutableStateOf(false) }
            OutlinedButton(onClick = { if (sure) { sure = false; onRemove() } else sure = true }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text(if (sure) "اضغط مرة أخرى لتأكيد حذف النموذج" else "حذف النموذج المحلي")
            }
        }
        PhoneModel.State.Checking -> Unit
    }
}
