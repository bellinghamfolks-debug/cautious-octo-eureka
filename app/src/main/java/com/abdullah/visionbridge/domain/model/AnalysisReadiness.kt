package com.abdullah.visionbridge.domain.model

/** Shared by the start action and each turn; work on the phone never needs a cloud credential. */
object AnalysisReadiness {
    const val MISSING_KEY = "أضف مفتاح Gemini في الإعدادات، أو فعّل العمل بدون إنترنت"
    const val COMPANION_MISSING_KEY = "أضف مفتاح Gemini من الإعدادات لتشغيل الرفيق المبصر."
    fun requiresCloud(settings: AppSettings): Boolean =
        !settings.onPhone

    /** What keeps a start from working, or null. One rule for every mode: the companion on the phone asks for no key either. */
    fun error(settings: AppSettings, hasKey: Boolean, companion: Boolean = false): String? = when {
        !requiresCloud(settings) || hasKey -> null
        companion -> COMPANION_MISSING_KEY
        else -> MISSING_KEY
    }
}
