package com.abdullah.visionbridge.data.phone

/** Gives an answer out sentence by sentence as it comes in, so that the first is heard while the rest is being thought of. */
internal class Sentences(private val out: (String) -> Unit) {
    private val now = StringBuilder()

    fun add(piece: String) {
        for (c in piece) {
            // A point ends a sentence when something else than a digit follows it: "7.5 قدم" is one thing.
            if (c == '\n' || c.isWhitespace() && now.length > SHORTEST && now.last() in ENDS) end() else now.append(c)
        }
    }

    fun end() {
        val text = now.toString().trim().trimStart('-', '*', '•', ' ')
        now.clear()
        if (text.any(Char::isLetterOrDigit) && !callsItSafe(text)) out(text)
    }

    companion object {
        private const val ENDS = ".!؟?"
        private const val SHORTEST = 12
        private val NOTHING_THERE = Regex("(لا|ولا|ليس|ليست|دون|بدون|خال|خالي|خالية|خالٍ)(?![\\p{L}]).{0,30}(عوائق|عائق|عقبات|خطر|مخاطر|أخطار)")
        private val EMPTY = Regex("(المساحة|الطريق|المكان|الممر|الأرض|الأرضية|المسار|المجال).{0,40}(?<![\\p{L}])(فارغ|فارغة|خالٍ|خال|خالي|خالية|مستوية|مستوٍ|مفتوح|مفتوحة)(?![\\p{L}])|(لا يوجد|لا توجد|ليس هناك|لا أرى) (أي )?(شيء|أشياء)(?![\\p{L}])")
        private val SAFE = Regex("(?<![\\p{L}])(آمن|آمنة|آمنًا|بأمان|سالك|سالكة)(?![\\p{L}])")

        /**
         * Told never to, the model still said of a wall "there are no clear obstacles". What it does not see is not
         * proof that nothing is there, and someone may walk on the strength of it: such a sentence is not spoken.
         */
        fun callsItSafe(text: String): Boolean = SAFE.containsMatchIn(text) || EMPTY.containsMatchIn(text) || NOTHING_THERE.containsMatchIn(text)
    }
}
