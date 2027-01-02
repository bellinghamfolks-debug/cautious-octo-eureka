package com.abdullah.visionbridge.domain.model

/** Shared by the start action and each turn; work on the phone never needs a cloud credential. */
object AnalysisReadiness {
    const val MISSING_KEY = "أضف مفتاح Gemini في الإعدادات، أو فعّل العمل بدون إنترنت"
    fun requiresCloud(settings: AppSettings): Boolean =
        !settings.onPhone
    fun error(settings: AppSettings, hasKey: Boolean): String? =
        if (requiresCloud(settings) && !hasKey) MISSING_KEY else null
}
