package dev.kartograph.index

/**
 * ProGuard/R8은 공백과 줄바꿈을 구분하지 않지만 [KeepRuleScanner]는 규칙 하나를 한 줄 머리에서 읽는다.
 * 뜻이 분명한 배치만 줄 번호를 유지한 채 scanner가 읽는 모양으로 바꾼다. 바꾸지 못한 줄은 그대로 두어 scanner가 오류로 알린다.
 */
internal object KeepRuleLayout {
    /** 주석을 지운 줄에 두 변환을 차례로 적용한다. 결과의 줄 수는 입력과 같다. */
    fun normalize(lines: List<String>): List<String> {
        val texts = lines.mapTo(mutableListOf()) { line -> line.substringBefore('#') }
        lowerConditions(texts)
        joinOpeningBraces(texts)
        return texts
    }

    /**
     * `-if 조건 -keep…`을 조건 없는 `-keep…`으로 낮춘다. 조건이 참인지는 shrinker만 확정하므로 항상 참으로 보는 쪽이
     * 과보존 방향이다. 조건이 잡은 이름을 가리키는 `<n>`은 어떤 이름이든 맞는 wildcard로 넓힌다. class를 적지 않은 조건은
     * 문법 오류라 뒤의 규칙도 조건 없는 규칙으로 확정하지 않는다. 규칙을 `-if` 줄에 붙여 scanner가 한 선언으로 거부하게 한다.
     */
    private fun lowerConditions(texts: MutableList<String>) {
        var depth = 0
        var index = 0
        while (index < texts.size) {
            val target = if (depth == 0 && CONDITION.containsMatchIn(texts[index])) keepAfterCondition(texts, index) else null
            if (target == null) {
                depth = maxOf(0, depth + braceBalance(texts[index]))
                index++
                continue
            }
            val condition = conditionText(texts, index, target)
            val rule = texts[target.line].substring(target.column)
            for (line in index..target.line) texts[line] = ""
            if (!CLASS_CONDITION.containsMatchIn(condition)) {
                texts[index] = "-if $rule"
                depth = maxOf(0, braceBalance(texts[index]))
                index++
                continue
            }
            texts[target.line] = rule
            index = widenReferences(texts, target.line)
        }
    }

    private data class Position(val line: Int, val column: Int)

    /** 조건의 class·member specification을 지나 바로 뒤따르는 keep 지시어의 위치를 찾는다. 다른 지시어면 null이다. */
    private fun keepAfterCondition(texts: List<String>, conditionLine: Int): Position? {
        var depth = 0
        for (line in conditionLine until texts.size) {
            val text = texts[line]
            val start = if (line == conditionLine) text.indexOf("-if") + "-if".length else 0
            for (column in start until text.length) {
                when (text[column]) {
                    '{' -> depth++
                    '}' -> if (--depth < 0) return null
                    '-' -> if (depth == 0 && (column == 0 || text[column - 1].let { it.isWhitespace() || it == '}' })) {
                        return Position(line, column).takeIf { directiveOf(text.substring(column)) in KEEP_DIRECTIVES }
                    }
                }
            }
        }
        return null
    }

    /** `-if`와 [target] 사이에 적힌 class specification이다. member block은 조건의 class가 아니므로 뺀다. */
    private fun conditionText(texts: List<String>, conditionLine: Int, target: Position): String =
        (conditionLine..target.line).joinToString(" ") { line ->
            if (line == target.line) texts[line].substring(0, target.column) else texts[line]
        }.substringBefore('{')

    /** [start]에서 시작하는 규칙 하나의 `<n>`을 넓히고 규칙 다음 줄의 번호를 반환한다. */
    private fun widenReferences(texts: MutableList<String>, start: Int): Int {
        var depth = 0
        var opened = false
        for (line in start until texts.size) {
            texts[line] = PIECES.findAll(texts[line]).joinToString("") { match ->
                when (val piece = match.value) {
                    "{" -> piece.also { depth++; opened = true }
                    "}" -> piece.also { depth-- }
                    ";" -> piece
                    else -> if (depth > 0) widenMember(piece) else piece.replace(REFERENCE, "**")
                }
            }
            val blockFollows = !opened && nextLineStartsWith(texts, line, '{')
            if (depth <= 0 && !blockFollows) return line + 1
        }
        return texts.size
    }

    /** member 하나에서 `<n>`이 든 자리만 넓힌다. 이름은 `*`, 타입은 `***`, 매개변수는 `(...)`, 어노테이션은 `@**`가 된다. */
    private fun widenMember(piece: String): String {
        if (!REFERENCE.containsMatchIn(piece)) return piece
        val head = piece.substringBefore('(')
        val parameters = piece.removePrefix(head)
        val words = head.trim().split(WHITESPACE)
        return words.mapIndexed { index, word ->
            when {
                index == words.lastIndex -> word.replace(REFERENCE, "*")
                word.startsWith('@') -> word.replace(REFERENCE, "**")
                REFERENCE.containsMatchIn(word) -> "***"
                else -> word
            }
        }.joinToString(" ") + if (REFERENCE.containsMatchIn(parameters)) "(...)" else parameters
    }

    /** 규칙 바로 다음 줄에서 여는 `{ …`를 규칙 줄에 붙인다. class 규칙 뒤가 아닌 `{`는 그대로 둔다. */
    private fun joinOpeningBraces(texts: MutableList<String>) {
        var depth = 0
        var header: Int? = null
        texts.indices.forEach { index ->
            val text = texts[index].trim()
            if (text.isEmpty()) return@forEach
            val target = header
            if (target != null && text.startsWith('{')) {
                texts[target] = texts[target].trimEnd() + " " + text
                texts[index] = ""
            }
            depth = maxOf(0, depth + braceBalance(text))
            header = index.takeIf { depth == 0 && '{' !in text && directiveOf(text) in CLASS_SPECIFICATION_DIRECTIVES }
        }
    }

    /** 주석을 지운 [texts]에서 [line] 다음의 빈 줄이 아닌 첫 줄이 [character]로 시작하는지다. */
    fun nextLineStartsWith(texts: List<String>, line: Int, character: Char): Boolean {
        val next = (line + 1 until texts.size).firstOrNull { texts[it].isNotBlank() } ?: return false
        return texts[next].trimStart().startsWith(character)
    }

    private fun braceBalance(text: String): Int = text.count { it == '{' } - text.count { it == '}' }

    private fun directiveOf(text: String): String = text.trimStart().split(WHITESPACE, limit = 2).first().substringBefore(',')

    private val WHITESPACE = Regex("\\s+")
    private val CONDITION = Regex("^\\s*-if(?=\\s|$)")
    private val CLASS_CONDITION = Regex("\\s!?@?(?:class|interface|enum)\\s+\\S")
    private val REFERENCE = Regex("<\\d+>")
    private val PIECES = Regex("[{};]|[^{};]+")
    private val KEEP_DIRECTIVES = setOf("-keep", "-keepclassmembers", "-keepclasseswithmembers", "-keepnames",
        "-keepclassmembernames", "-keepclasseswithmembernames")
    private val CLASS_SPECIFICATION_DIRECTIVES = KEEP_DIRECTIVES + setOf("-assumenosideeffects", "-whyareyoukeeping")
}
