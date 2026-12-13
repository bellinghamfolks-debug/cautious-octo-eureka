package com.abdullah.visionbridge.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.abdullah.visionbridge.data.security.KeystoreSealedText

/**
 * The companion's two standing choices that are not obvious to ask for by voice. The companion's own
 * preference tool writes the same keys when the user asks it in conversation, so both agree.
 */
@Composable
internal fun CompanionOptionsSection() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("sight_companion_preferences", Context.MODE_PRIVATE) }
    var remembers by remember { mutableStateOf(prefs.getString("memory", null) == "week") }
    var approach by remember { mutableStateOf(prefs.getString("approach_alert", null) == "on") }

    SectionTitle("الرفيق المبصر")
    AccessibleSwitchRow(
        title = "تذكّر أماكن الأشياء بين الجلسات",
        description = if (remembers) {
            "مفعّل. يحفظ الرفيق أين رأى الأشياء لمدة أسبوع، نصًا مشفّرًا فقط بلا صور ولا صوت. " +
                "قل للرفيق «انسَ كل شيء» أو أطفئ هذا الخيار لمسحه فورًا."
        } else {
            "مطفأ. ينسى الرفيق ما رآه عند إغلاقه."
        },
        checked = remembers,
        onCheckedChange = { on ->
            remembers = on
            prefs.edit().putString("memory", if (on) "week" else "session").apply()
            if (!on) KeystoreSealedText(context, "vision_bridge_companion_sightings_v1", "sight_companion_sightings").clear()
        },
    )
    AccessibleSwitchRow(
        title = "نغمة الاقتراب، تجريبية",
        description = "نغمة قصيرة فورية حين يكبر الشيء أمام الكاميرا بسرعة، أي حين تقترب منه. " +
            "إشارة مساعدة فقط، ولا تعني أن الطريق آمن أو غير آمن.",
        checked = approach,
        onCheckedChange = { on ->
            approach = on
            prefs.edit().putString("approach_alert", if (on) "on" else "off").apply()
        },
    )
}
