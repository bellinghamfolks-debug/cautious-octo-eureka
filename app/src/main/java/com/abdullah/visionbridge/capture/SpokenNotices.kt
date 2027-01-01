package com.abdullah.visionbridge.capture

import com.abdullah.visionbridge.data.gemini.LatestModelHealth

/** The sentences the app itself says, kept in the user's Gemini voice; see NoticeVoice. */
internal object SpokenNotices {
    const val NO_TEXT = "لا يوجد نص."
    const val COME_CLOSER = "النص صغير، قرّب قليلًا."
    const val HOLD_STILL = "الصورة غير واضحة، ثبّت لحظة."
    const val TILT = "عليها لمعة ضوء، أمِلها قليلًا."
    const val SMALL_NUMBERS = "الأرقام الدقيقة هنا غير مؤكدة. قرّب أكثر للتأكد منها."
    const val SMALL_WORDS = "الخط دقيق جدًا، وبعض الكلمات قد تكون غير صحيحة. كبّر بالنظارة أو قرّب."
    const val IMAGE_UNAVAILABLE = "الصورة غير متاحة"
    const val WEAK_NETWORK = "الإنترنت ضعيف الآن، وما زلت أحاول."
    const val COMPANION_WAITING = "الرفيق ينتظر تحديث الصورة. افتح معاينة الكاميرا أو مشاركة المشهد في التطبيق الذي شاركته."
    const val COMPANION_LOST = "انقطع اتصال الرفيق المبصر. جارٍ إعادة الاتصال"
    const val MICROPHONE_CLOSED = "الميكروفون مغلق. اضغط مطوّلًا لفتحه."
    const val SILENCED = "تم الإسكات."
    const val MICROPHONE_OPEN = "الميكروفون مفتوح."

    /** Most needed first: they are fetched in this order. */
    val ALL: List<String> = ModeControl.Mode.entries.map { it.announcement } + listOf(
        NO_TEXT, COME_CLOSER, HOLD_STILL, TILT, SMALL_NUMBERS, SMALL_WORDS, WEAK_NETWORK, COMPANION_LOST, COMPANION_WAITING, IMAGE_UNAVAILABLE,
        MICROPHONE_CLOSED, MICROPHONE_OPEN, ModeControl.NOT_SHARING,
        LatestModelHealth.MODEL_NOTICE, LatestModelHealth.QUOTA_NOTICE, LatestModelHealth.KEY_NOTICE,
        SILENCED,
    ) + MediaProjectionService.SPOKEN
}
