package com.csasian.shared

/**
 * Replacements for parts of Java that older Android doesn't have. CloudStream runs on Android 6, where
 * java.util.Base64 (Android 8), Character.UnicodeScript (Android 7) and \p{IsHan} in a Regex are missing.
 */
enum class CsScript {
    LATIN, HAN, HIRAGANA, KATAKANA, HANGUL, THAI, OTHER;

    companion object {
        // Pairs of first and last character.
        private const val LATIN_RANGES = "AZazªªººÀÖØöøʸˠˤᴀᴥᴬᵜᵢᵥᵫᵷᵹᶾḀỿⁱⁱⁿⁿₐₜKÅℲℲⅎⅎⅠↈⱠⱿꜢꞇꞋꟿꬰꭚꭜꭤﬀﬆＡＺａｚ"
        private const val HAN_RANGES = "⺀⿕々々〇〇〡〩〸〻㐀䶿一鿿豈龎"
        private const val HIRAGANA_RANGES = "ぁゖゝゟ"
        private const val KATAKANA_RANGES = "ァヺヽヿㇰㇿ㋐㋾㌀㍗ｦｯｱﾝ"
        private const val HANGUL_RANGES = "ᄀᇿ〮〯ㄱㆎ㈀㈞㉠㉾ꥠꥼ가힣ힰퟻﾠￜ"
        private const val THAI_RANGES = "กฺเ๛"

        /** The inside of a [character class] for Chinese characters. */
        val HAN_CLASS = classOf(HAN_RANGES)

        /** The inside of a [character class] for Chinese, Japanese and Korean characters. */
        val CJK_CLASS = HAN_CLASS + classOf(HIRAGANA_RANGES) + classOf(KATAKANA_RANGES) + classOf(HANGUL_RANGES)

        fun of(c: Char): CsScript = when {
            within(c, LATIN_RANGES) -> LATIN
            within(c, HAN_RANGES) -> HAN
            within(c, HIRAGANA_RANGES) -> HIRAGANA
            within(c, KATAKANA_RANGES) -> KATAKANA
            within(c, HANGUL_RANGES) -> HANGUL
            within(c, THAI_RANGES) -> THAI
            else -> OTHER
        }

        private fun within(c: Char, ranges: String): Boolean {
            // Not "step 2": SkyStream's desktop engine gets that loop's start check backwards and skips it.
            var i = 0
            while (i + 1 < ranges.length) {
                if (c >= ranges[i] && c <= ranges[i + 1]) return true
                i += 2
            }
            return false
        }

        private fun classOf(ranges: String): String = ranges.chunked(2).joinToString("") { "${it[0]}-${it[1]}" }
    }
}

/** Standard and URL-safe base64 (android.util.Base64 isn't there on SkyStream's engine). */
object CsBase64 {
    private const val STANDARD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** Standard base64, with or without its padding; IllegalArgumentException on anything else. */
    fun decode(text: String): ByteArray {
        val end = text.indexOf('=').let { if (it < 0) text.length else it }
        require(text.length - end <= 2 && (end until text.length).all { text[it] == '=' }) { "bad base64 padding" }
        require(end == text.length || text.length % 4 == 0) { "bad base64 padding" }
        require(end % 4 != 1) { "bad base64 length" }
        val out = ByteArray(end * 3 / 4)
        var bits = 0
        var held = 0
        var n = 0
        for (i in 0 until end) {
            val v = STANDARD.indexOf(text[i])
            require(v >= 0) { "bad base64 character" }
            bits = (bits shl 6) or v
            held += 6
            if (held >= 8) {
                held -= 8
                out[n++] = (bits shr held).toByte()
                bits = bits and ((1 shl held) - 1)
            }
        }
        return out
    }

    fun encode(bytes: ByteArray): String = write(bytes, STANDARD, true)

    /** URL-safe, without padding. */
    fun encodeUrl(bytes: ByteArray): String = write(bytes, URL, false)

    private fun write(bytes: ByteArray, alphabet: String, pad: Boolean): String {
        val sb = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i < bytes.size) {
            val left = bytes.size - i
            val v = ((bytes[i].toInt() and 0xFF) shl 16) or
                (if (left > 1) (bytes[i + 1].toInt() and 0xFF) shl 8 else 0) or
                (if (left > 2) bytes[i + 2].toInt() and 0xFF else 0)
            for (k in 0..3) {
                if (k <= left) sb.append(alphabet[(v shr (18 - 6 * k)) and 63]) else if (pad) sb.append('=')
            }
            i += 3
        }
        return sb.toString()
    }
}
