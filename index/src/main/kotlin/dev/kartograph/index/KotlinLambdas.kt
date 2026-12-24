package dev.kartograph.index

/**
 * Kotlin 람다 하나다. 위치는 문자열 내용을 가린 뷰([RouteSourceFile.masked]) 기준이다.
 *
 * @property open 여는 `{`의 위치다
 * @property close 닫는 `}`의 위치다. 닫히지 않으면 글의 끝이다
 * @property parameters 화살표 앞에 쓴 매개변수 이름들의 위치다. 화살표가 없으면 null이고, 그때 본문의 `it`은 암시적 매개변수일 수 있다
 */
internal class KotlinLambda(val open: Int, val close: Int, val parameters: List<IntRange>?)

/**
 * [text]의 람다들을 한 번의 전진 스캔으로 찾는다. Kotlin에는 단독 블록이 없으므로 선언 몸체([bodies])와 제어문의 블록이 아닌 `{`는
 * 람다다. 어느 쪽인지 모르는 `{`(접근자, 보조 생성자, enum 항목의 몸체)도 람다로 본다. 그러면 그 안의 `it`이 미확정으로 남을 뿐이지만,
 * 람다를 놓치면 암시적 매개변수를 바깥의 같은 이름으로 읽는다.
 *
 * @param bodies 타입과 함수 몸체, 초기화 블록을 여는 `{`의 위치들이다. `init`은 함수 이름도 되므로 여기에 없는 `init {…}`는 호출이다
 */
internal fun kotlinLambdas(text: String, bodies: Set<Int>): List<KotlinLambda> {
    val lambdas = mutableListOf<KotlinLambda>()
    val braces = ArrayDeque<Pair<Int, BraceKind>>()
    val parentheses = ArrayDeque<Int>()
    // 마지막으로 닫은 소괄호 쌍이다. 제어문의 `{`는 조건의 `)` 바로 뒤에 온다.
    var condition = -1 to -1
    fun close(end: Int) {
        val (open, kind) = braces.removeLastOrNull() ?: return
        if (kind == BraceKind.WHEN) return
        // 블록에는 매개변수가 없다. 화살표 앞에 매개변수가 있으면 블록처럼 보여도 같은 이름의 함수(`init`, `finally`)에 넘긴 람다다.
        val parameters = lambdaParameters(text, open, end)
        if (kind == BraceKind.LAMBDA || parameters != null) lambdas += KotlinLambda(open, end, parameters)
    }
    for (index in text.indices) when (text[index]) {
        '(' -> parentheses.addLast(index)
        ')' -> condition = (parentheses.removeLastOrNull() ?: -1) to index
        '{' -> braces.addLast(index to if (index in bodies) BraceKind.BLOCK else braceKind(text, index, condition, braces.lastOrNull()?.second))
        '}' -> close(index)
    }
    while (braces.isNotEmpty()) close(text.length)
    return lambdas
}

private enum class BraceKind { BLOCK, WHEN, LAMBDA }

private fun braceKind(text: String, open: Int, condition: Pair<Int, Int>, outer: BraceKind?): BraceKind {
    fun tokenEnd(from: Int): Int { var end = from; while (end > 0 && text[end - 1].isWhitespace()) end--; return end }
    var end = tokenEnd(open)
    // `when` 가지의 몸체는 블록이고, 람다의 화살표 뒤에 온 `{`는 람다를 돌려주는 람다다.
    if (text.startsWith("->", end - 2)) return if (outer == BraceKind.WHEN) BraceKind.BLOCK else BraceKind.LAMBDA
    val conditional = end > 0 && condition.second == end - 1
    if (conditional) end = tokenEnd(condition.first.coerceAtLeast(0))
    var start = end
    while (start > 0 && Character.isJavaIdentifierPart(text[start - 1])) start--
    val word = text.substring(start, end)
    return when {
        text.getOrNull(start - 1) == '.' -> BraceKind.LAMBDA
        word == "when" -> BraceKind.WHEN
        word in (if (conditional) CONDITIONAL_BLOCKS else PLAIN_BLOCKS) -> BraceKind.BLOCK
        else -> BraceKind.LAMBDA
    }
}

/**
 * [open]에서 여는 람다의 매개변수 이름들이다. 깊이 0의 화살표가 매개변수 목록을 끝낸다. `f: (Int) -> Int`의 화살표는 타입의 일부다.
 * 화살표가 없거나 그 앞이 매개변수 모양이 아니면 null이다.
 */
private fun lambdaParameters(text: String, open: Int, close: Int): List<IntRange>? {
    val names = mutableListOf<IntRange>()
    var start = open + 1
    var depth = 0
    var index = start
    while (index < close) {
        val arrow = text.startsWith("->", index)
        when (text[index]) {
            '{', ';' -> return null
            '=' -> if (depth == 0) return null
            '(', '[', '<' -> depth++
            ')', ']', '>' -> depth--
            ',', '-' -> if (depth == 0 && (arrow || text[index] == ',')) {
                val (declared, typed) = lambdaParameter(text, start, index) ?: return null
                if (!arrow || !typed || !text.substring(start, index).trimEnd().endsWith(')')) {
                    names += declared
                    if (arrow) return names
                    start = index + 1
                }
            }
        }
        index += if (arrow) 2 else 1
    }
    return null
}

/** [start]와 [end] 사이에 쓴 매개변수 하나의 이름들(구조 분해면 여럿)과 타입 표기가 있는지다. 매개변수 모양이 아니면 null이다. */
private fun lambdaParameter(text: String, start: Int, end: Int): Pair<List<IntRange>, Boolean>? {
    var from = skipSpaces(text, start)
    while (from < end && text[from] == '@') from = skipSpaces(text, annotationEnd(text, from, end))
    if (from >= end) return emptyList<IntRange>() to false
    val nameEnd = if (text[from] == '(') skipBalanced(text, from, end) else PARAMETER_NAME.matchAt(text, from)?.range?.last?.plus(1) ?: return null
    val next = skipSpaces(text, nameEnd)
    if (next < end && text[next] != ':') return null
    return PARAMETER_NAME.findAll(text.substring(from, nameEnd)).map { from + it.range.first..from + it.range.last }.toList() to (next < end)
}

private val CONDITIONAL_BLOCKS = setOf("if", "for", "while", "catch")
private val PLAIN_BLOCKS = setOf("else", "try", "finally", "do")
private val PARAMETER_NAME = Regex(DECLARED_NAME)
