package dev.kartograph.index

/** callback의 선두 문장을 소유한 완결된 if/else-if만 읽고, 알 수 없는 문장 뒤는 추측하지 않는다. */
internal fun scanMethodChannelConditions(source: String, masked: String, opening: Int): MethodConditions {
    val closing = methodBodyEnd(masked, opening)
    if (closing < 0) return MethodConditions(emptyList(), 1)
    // if가 없는 기존 when-only callback에는 새 if 경로의 한계를 덧붙이지 않는다.
    if (METHOD_IF.find(masked, opening + 1)?.range?.first?.let { it < closing } != true) {
        return MethodConditions(emptyList(), 0)
    }
    val header = METHOD_PARAMETERS.matchAt(source, opening + 1)
        ?.takeIf { it.range.last < closing }
        ?: return MethodConditions(emptyList(), 1)
    val receiver = header.groupValues[1]
    val methods = mutableListOf<MethodCondition>()
    var index = source.indexOfFirstNonWhitespace(header.range.last + 1)
    while (index < closing) {
        // 새 줄은 Kotlin 문장 경계의 증명이 아니다. 다른 문장을 건너뛰어 내부 if를 승격하지 않는다.
        if (METHOD_IF.matchAt(masked, index) == null) return MethodConditions(methods, 1)
        val seen = mutableSetOf<String>()
        while (true) {
            val open = masked.indexOf('(', index)
            val end = balancedEnd(source, open, closing)
            if (end < 0) return MethodConditions(methods, 1)
            val body = source.indexOfFirstNonWhitespace(end + 1)
            if (masked.getOrNull(body) != '{') return MethodConditions(methods, 1)
            val bodyEnd = methodBodyEnd(masked, body)
            if (bodyEnd < 0 || bodyEnd > closing) return MethodConditions(methods, 1)
            val literal = methodLiteralEquality(source.substring(open + 1, end), receiver)
                ?: return MethodConditions(methods, 1)
            if (seen.add(literal.first)) methods += MethodCondition(literal.first, open + 1 + literal.second)
            index = source.indexOfFirstNonWhitespace(bodyEnd + 1)
            val alternative = METHOD_ELSE.matchAt(masked, index) ?: break
            val next = source.indexOfFirstNonWhitespace(alternative.range.last + 1)
            if (METHOD_IF.matchAt(masked, next) != null) {
                index = next
            } else {
                if (masked.getOrNull(next) != '{') return MethodConditions(methods, 1)
                val elseEnd = methodBodyEnd(masked, next)
                if (elseEnd < 0 || elseEnd > closing) return MethodConditions(methods, 1)
                index = source.indexOfFirstNonWhitespace(elseEnd + 1)
                break
            }
        }
    }
    return MethodConditions(methods, 0)
}

/**
 * 처리기 람다 [opening] 안의 `when (call.method)` 가지에서 메서드 이름을 읽는다.
 *
 * 가지 조건은 `when` 몸체 바로 아래에서 최상위 쉼표로 나눠 하나씩 읽는다. 단일 문자열 리터럴만 이름으로 내고, 상수·이어 붙인 식·보간처럼
 * 값을 증명하지 못한 조건은 지원하지 않는 조건으로 센다. `if`와 `when` 어디서도 메서드를 읽지 못했는데 처리기가 호출 객체를 쓰면
 * (`val m = call.method`, `handlers[call.method]`, `route(call, result)`) 그것도 지원하지 않는 조건이다.
 *
 * @param nested 파일의 모든 처리기 람다의 여는 중괄호 위치다. 이 람다 안의 다른 처리기에 있는 `when`은 그 처리기의 것이다
 * @param conditions 같은 람다에서 `if` 비교로 읽은 결과다. 한 람다의 미지원은 한 번만 센다
 */
internal fun scanMethodChannelWhens(source: String, masked: String, opening: Int, nested: Collection<Int>, conditions: MethodConditions): MethodConditions {
    val closing = methodBodyEnd(masked, opening).let { if (it < 0) masked.length else it }
    // 안쪽 처리기를 같은 길이의 공백으로 지워 위치를 유지한다.
    val own = StringBuilder(masked.substring(0, closing))
    nested.filter { it in opening + 1 until closing }.forEach { inner ->
        val end = methodBodyEnd(masked, inner).let { if (it < 0) closing else it }
        for (index in inner..minOf(end, closing - 1)) own.setCharAt(index, ' ')
    }
    val methods = conditions.methods.toMutableList()
    var unsupported = conditions.unsupported > 0
    var recognized = false
    ANY_WHEN.findAll(own, opening + 1).forEach { match ->
        val body = METHOD_WHEN.matchAt(own, match.range.first)?.range?.last
        if (body == null) {
            // `when (val m = call.method)`처럼 메서드를 다른 식으로 감싼 대상은 가지의 리터럴이 메서드 이름인지 증명하지 않는다.
            val subjectEnd = balancedEnd(source, match.range.last, closing)
            if (subjectEnd > 0 && METHOD_READ.containsMatchIn(own.substring(match.range.last, subjectEnd))) unsupported = true
            return@forEach
        }
        recognized = true
        val end = methodBodyEnd(masked, body)
        if (end < 0) unsupported = true
        else whenConditions(source, own.toString(), body + 1, end).forEach { (from, to) ->
            val literal = whenLiteral(source, from, to)
            if (literal != null) methods += literal else if (source.substring(from, to) != "else") unsupported = true
        }
    }
    if (methods.isEmpty() && !recognized && usesMethodCall(own, opening, closing)) unsupported = true
    return MethodConditions(methods, if (unsupported) 1 else 0)
}

/** 처리기가 첫 매개변수(호출 객체)를 쓰는지 본다. 머리를 읽지 못하면 `.method`를 읽는지로 본다. */
private fun usesMethodCall(own: CharSequence, opening: Int, closing: Int): Boolean {
    val header = CALL_PARAMETER.matchAt(own, opening + 1)
    val body = own.substring(header?.range?.last?.plus(1) ?: (opening + 1), closing)
    val name = header?.groupValues?.get(1) ?: return METHOD_READ.containsMatchIn(body)
    return name != "_" && Regex("(?<![\\w.])$name\\b").containsMatchIn(body)
}

/** 가지 조건 하나가 온전한 문자열 리터럴이면 그 값과 내용의 위치다. */
private fun whenLiteral(source: String, from: Int, to: Int): MethodCondition? {
    val raw = source.startsWith("\"\"\"", from)
    val end = when {
        raw -> source.indexOf("\"\"\"", from + 3) + 3
        source.getOrNull(from) == '"' -> closingQuote(source, from) + 1
        else -> return null
    }
    if (end != to) return null
    val (value, dynamic) = literalOrDynamicChannel(source.substring(from, to))
    return MethodCondition(value, from + if (raw) 3 else 1).takeUnless { dynamic || value.isEmpty() }
}

/**
 * `when` 몸체 `[start, end)`의 가지 조건들의 범위(시작, 끝 다음)다.
 *
 * `->` 앞의 조건 목록이 어디서 시작하는지는 앞 가지의 몸체로 정한다. 블록 몸체는 닫는 중괄호까지이고, 식 몸체는 다음 가지의 조건이 시작하는
 * 줄이나 `;`까지다. 조건이 여러 줄이면(`"a",` 줄바꿈 `"b" ->`) 쉼표와 연산자로 이어진 앞줄까지 거슬러 올라간다.
 */
private fun whenConditions(source: String, masked: String, start: Int, end: Int): List<Pair<Int, Int>> {
    val conditions = mutableListOf<Pair<Int, Int>>()
    var bodyStart = start
    while (true) {
        val breaks = mutableListOf<Int>()
        val commas = mutableListOf<Int>()
        var depth = 0
        var index = bodyStart
        while (index < end && !(depth == 0 && masked.startsWith("->", index))) {
            when (masked[index]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                '\n', ';' -> if (depth == 0) breaks += index
                ',' -> if (depth == 0) commas += index
            }
            index++
        }
        if (index >= end) return conditions
        var head = bodyStart
        if (bodyStart != start) for (at in breaks.asReversed()) {
            if (masked[at] == '\n' && continuesCondition(source, bodyStart, at, index)) continue
            head = at + 1
            break
        }
        val bounds = listOf(head - 1) + commas.filter { it >= head } + index
        bounds.zipWithNext().forEachIndexed { position, (left, right) ->
            var from = left + 1
            var to = right
            // raw string은 가린 뷰에서 따옴표까지 공백이라 원문에서 다듬는다.
            while (from < to && source[from].isWhitespace()) from++
            while (to > from && source[to - 1].isWhitespace()) to--
            // 앞 가지의 식과 한 줄에 이어 쓴 조건이다(`"a" -> f(x) "b" -> …`). 식의 끝 뒤에 연산자 없이 오는 리터럴이나 `else`가 조건의 시작이다.
            if (position == 0 && bodyStart != start && source.getOrNull(from) != '"') {
                JUXTAPOSED_CONDITION.find(masked.substring(from, to))?.let { from += (it.groups[1] ?: it.groups[2]!!).range.first }
            }
            if (from < to) conditions += from to to
        }
        val next = masked.indexOfFirstNonWhitespace(index + 2)
        bodyStart = if (masked.getOrNull(next) == '{') methodBodyEnd(masked, next).let { if (it < 0) end else it + 1 } else index + 2
        // 블록 몸체 뒤에 이어지는 식은 없으므로 다음 조건은 그 자리에서 바로 시작한다.
        if (bodyStart >= end) return conditions
    }
}

/** 줄바꿈 [at]이 `->`([arrow]) 앞 조건 목록의 가운데인지 본다. */
private fun continuesCondition(source: String, start: Int, at: Int, arrow: Int): Boolean {
    val after = source.substring(at + 1, arrow).trimStart()
    if (after.isEmpty() || CONDITION_CONTINUATION.any(after::startsWith)) return true
    val before = source.substring(start, at).trimEnd()
    return before.isNotEmpty() && before.last() in ",+-*/%&|.:=" && !before.endsWith("++") && !before.endsWith("--")
}

private fun methodLiteralEquality(expression: String, receiver: String): Pair<String, Int>? {
    val match = METHOD_EQUALITY.matchEntire(expression) ?: return null
    val name = match.groups[1]?.value ?: match.groupValues[4]
    if (name != receiver) return null
    val literal = match.groups[2] ?: requireNotNull(match.groups[3])
    val (value, dynamic) = literalOrDynamicChannel(literal.value)
    if (dynamic || value.isNullOrEmpty()) return null
    return value to literal.range.first + 1
}

private fun methodBodyEnd(masked: String, opening: Int): Int {
    var depth = 0
    for (index in opening until masked.length) {
        when (masked[index]) {
            '{' -> depth++
            '}' -> if (--depth == 0) return index
        }
    }
    return -1
}

internal fun String.indexOfFirstNonWhitespace(start: Int): Int {
    var index = start
    while (index < length && this[index].isWhitespace()) index++
    return index
}

internal data class MethodConditions(val methods: List<MethodCondition>, val unsupported: Int)
internal data class MethodCondition(val name: String, val offset: Int)

private val METHOD_PARAMETERS = Regex("\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*,\\s*[A-Za-z_][A-Za-z0-9_]*\\s*->")
private val METHOD_IF = Regex("(?<![\\w.])if\\s*\\(")
private val METHOD_ELSE = Regex("\\belse\\b")
private const val METHOD_LITERAL = "(\"(?:\\\\.|[^\"\\\\])*\")"
private const val METHOD_RECEIVER = "([A-Za-z_][A-Za-z0-9_]*)\\s*\\.\\s*method"
private val METHOD_EQUALITY = Regex("\\s*(?:$METHOD_RECEIVER\\s*==\\s*$METHOD_LITERAL|$METHOD_LITERAL\\s*==\\s*$METHOD_RECEIVER)\\s*")
private val CALL_PARAMETER = Regex("\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*(?::[^,{}]*?)?,[^{}]*?->")
private val METHOD_READ = Regex("\\.\\s*method\\b")
private val METHOD_WHEN = Regex("\\bwhen\\s*\\(\\s*[A-Za-z_][A-Za-z0-9_]*\\s*\\??\\.\\s*method\\s*\\)\\s*\\{")
private val ANY_WHEN = Regex("\\bwhen\\s*\\(")
private val CONDITION_CONTINUATION = listOf(",", ".", "?.", "?:", "&&", "||")
private val JUXTAPOSED_CONDITION = Regex("[)\\]}\"]\\s+(\"[^\"]*\")$|\\s(else)$")
