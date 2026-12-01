package app.smartdisplay.speech

private val BreathBreak = setOf(
    '、', '。', '！', '？',
    '，', ',', '!', '?',
    '；', ';',
)

private enum class TokenKind {
    Letter,
    Digit,
    Other,
}

/**
 * 半角スペースを読点にして、読み上げで一呼吸置く。連続する空白は1回にする。
 * 英語の文中と、単体の英語のあとはそのまま。
 * 日本語にくっついた英語のあとに日本語が続くときは読点にする。
 * 数字のあとに単位が続くときはスペースを詰め、読点にしない。
 * 時刻の範囲（10:00 - 11:00 など）は「10:00から11:00」にする。
 */
fun breathAtHalfWidthSpace(text: String): String {
    val withRanges = speakTimeRanges(text)
    if (' ' !in withRanges) {
        return withRanges
    }
    val out = StringBuilder(withRanges.length)
    var index = 0
    while (index < withRanges.length) {
        val ch = withRanges[index]
        if (ch != ' ') {
            out.append(ch)
            index++
            continue
        }
        val spaceAt = index
        while (index < withRanges.length && withRanges[index] == ' ') {
            index++
        }
        if (out.isEmpty() || index >= withRanges.length) {
            continue
        }
        val next = withRanges[index]
        if (joinsNumberAndUnit(withRanges, spaceAt - 1, index)) {
            continue
        }
        if (next !in BreathBreak &&
            (isStandaloneEnglish(withRanges, spaceAt - 1) ||
                (!isJapaneseScript(next) &&
                    (isEnglishInterior(withRanges, spaceAt - 1, index) ||
                        followsEnglishWord(withRanges, spaceAt - 1))))
        ) {
            out.append(' ')
            continue
        }
        val last = withRanges[spaceAt - 1]
        if (last !in BreathBreak && next !in BreathBreak) {
            out.append('、')
        }
    }
    return out.toString()
}

/** 10:00 - 11:00 / 10:00–11:00 / 10:00〜11:00 などを「10:00から11:00」にする。 */
private val TimeRangePattern = Regex(
    """(\d{1,2}[:：]\d{2})\s*[-–—−〜～~]\s*(\d{1,2}[:：]\d{2})""",
)

private fun speakTimeRanges(text: String): String {
    if (text.isEmpty()) {
        return text
    }
    return TimeRangePattern.replace(text) { match ->
        "${match.groupValues[1]}から${match.groupValues[2]}"
    }
}

/** スペースの直前が、日本語にくっついていない英単語のとき。 */
private fun isStandaloneEnglish(text: String, prevIndex: Int): Boolean {
    var index = prevIndex
    while (index >= 0) {
        while (index >= 0 && isEnglishPunctuation(text[index])) {
            index--
        }
        if (index < 0 || !isEnglishWordChar(text[index])) {
            return false
        }
        var sawLetter = false
        while (index >= 0 && isEnglishWordChar(text[index])) {
            if (text[index] in 'A'..'Z' || text[index] in 'a'..'z') {
                sawLetter = true
            }
            index--
        }
        if (sawLetter) {
            return index < 0 || !isJapaneseScript(text[index])
        }
        while (index >= 0 && text[index] == ' ') {
            index--
        }
    }
    return false
}

private fun followsEnglishWord(text: String, prevIndex: Int): Boolean {
    val kind = tokenKindBefore(text, prevIndex)
    if (kind == TokenKind.Letter) {
        return true
    }
    if (kind != TokenKind.Digit) {
        return false
    }
    var cursor = prevIndex
    while (cursor >= 0 && isEnglishPunctuation(text[cursor])) {
        cursor--
    }
    while (cursor >= 0 && isEnglishWordChar(text[cursor])) {
        cursor--
    }
    while (cursor >= 0 && text[cursor] == ' ') {
        cursor--
    }
    if (cursor < 0) {
        return false
    }
    return tokenKindBefore(text, cursor) == TokenKind.Letter
}

private fun isEnglishInterior(text: String, prevIndex: Int, nextIndex: Int): Boolean {
    val left = tokenKindBefore(text, prevIndex)
    val right = tokenKindAfter(text, nextIndex)
    val leftWord = left == TokenKind.Letter || left == TokenKind.Digit
    val rightWord = right == TokenKind.Letter || right == TokenKind.Digit
    if (!leftWord || !rightWord) {
        return false
    }
    return left == TokenKind.Letter || right == TokenKind.Letter
}

private fun tokenKindBefore(text: String, index: Int): TokenKind {
    var cursor = index
    while (cursor >= 0 && isEnglishPunctuation(text[cursor])) {
        cursor--
    }
    var sawLetter = false
    var sawDigit = false
    while (cursor >= 0 && isEnglishWordChar(text[cursor])) {
        when (text[cursor]) {
            in 'A'..'Z', in 'a'..'z' -> sawLetter = true
            in '0'..'9' -> sawDigit = true
        }
        cursor--
    }
    return tokenKind(sawLetter, sawDigit)
}

private fun tokenKindAfter(text: String, index: Int): TokenKind {
    var cursor = index
    while (cursor < text.length && isEnglishPunctuation(text[cursor])) {
        cursor++
    }
    var sawLetter = false
    var sawDigit = false
    while (cursor < text.length && isEnglishWordChar(text[cursor])) {
        when (text[cursor]) {
            in 'A'..'Z', in 'a'..'z' -> sawLetter = true
            in '0'..'9' -> sawDigit = true
        }
        cursor++
    }
    return tokenKind(sawLetter, sawDigit)
}

private fun tokenKind(sawLetter: Boolean, sawDigit: Boolean): TokenKind {
    return when {
        sawLetter -> TokenKind.Letter
        sawDigit -> TokenKind.Digit
        else -> TokenKind.Other
    }
}

private val NumberUnitWords = listOf(
    "キロメートル", "キログラム", "パーセント",
    "リットル", "メートル",
    "グラム", "センチ",
    "か月", "ヶ月", "カ月", "ヵ月", "箇月",
    "番地", "番号", "番線",
    "キロ", "ミリ",
    "秒", "分", "時", "日", "週", "月", "年",
    "円", "度", "人", "名", "個", "本", "枚", "台", "件", "回", "階", "番", "点", "つ", "歳", "才",
    "%", "％", "℃", "℉", "°",
).sortedByDescending { it.length }

private val UnitTailKanji = setOf('後', '前', '間', '目', '半', '弱', '強', '度')

private fun joinsNumberAndUnit(text: String, prevIndex: Int, nextIndex: Int): Boolean {
    if (prevIndex < 0 || !isDigitChar(text[prevIndex])) {
        return false
    }
    val unit = numberUnitAt(text, nextIndex) ?: return false
    return unitTailAllowsJoin(text, nextIndex + unit.length, unit)
}

private fun numberUnitAt(text: String, index: Int): String? {
    return NumberUnitWords.firstOrNull { text.startsWith(it, index) }
}

private fun unitTailAllowsJoin(text: String, index: Int, unit: String): Boolean {
    if (index >= text.length) {
        return true
    }
    val ch = text[index]
    if (!isKanji(ch) || ch in UnitTailKanji) {
        return true
    }
    return unit.none { isKanji(it) }
}

private fun isDigitChar(ch: Char): Boolean {
    return ch in '0'..'9' || ch in '０'..'９'
}

private fun isKanji(ch: Char): Boolean {
    return ch in '\u3400'..'\u9FFF' || ch in '\uF900'..'\uFAFF'
}

private fun isJapaneseScript(ch: Char): Boolean {
    return ch in '\u3040'..'\u30FF' ||
        ch in '\u31F0'..'\u31FF' ||
        ch in '\u3400'..'\u9FFF' ||
        ch in '\uF900'..'\uFAFF' ||
        ch in '\uFF66'..'\uFF9D'
}

private fun isEnglishWordChar(ch: Char): Boolean {
    return ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '\'' || ch == '’' || ch == '-'
}

private fun isEnglishPunctuation(ch: Char): Boolean {
    return ch == '.' || ch == ',' || ch == '!' || ch == '?' || ch == ';' || ch == ':' ||
        ch == '"' || ch == '\'' || ch == '’' || ch == '‘' || ch == '“' || ch == '”' ||
        ch == '(' || ch == ')' || ch == '[' || ch == ']'
}
