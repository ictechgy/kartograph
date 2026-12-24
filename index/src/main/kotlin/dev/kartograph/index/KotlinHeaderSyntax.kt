package dev.kartograph.index

/*
 * 선언 머리에서 이름·어노테이션·타입 인자·괄호를 읽는 어휘 도구다. 주 생성자를 찾는 곳(경로 상수의 가림 판정, 선언 줄 보강)과 패키지를
 * 읽는 곳이 같은 규칙을 쓰도록 한 벌로 둔다. 문자열 내용을 가린 뷰([RouteSourceFile.masked])에서 부른다.
 */

/** 이름 하나다. 백틱으로 감싼 이름은 공백을 담을 수 있다. */
internal const val DECLARED_NAME: String = "(?:[\\p{L}_$][\\p{L}\\p{N}_$]*|`[^`\\n]+`)"

/** 점으로 이은 이름(패키지, import 경로)이다. 점 주변에는 공백이 올 수 있다. */
internal const val DECLARED_PATH: String = "$DECLARED_NAME(?:\\s*\\.\\s*$DECLARED_NAME)*"

/**
 * [DECLARED_PATH] 원문(끝의 `*` 포함)을 점으로 이은 이름으로 읽는다. 점 주변 공백과 바깥 백틱만 지운다. 이름 안의 공백은 이름의 일부라서
 * 지우면 `` `API PATH` ``가 `APIPATH`와 같아진다.
 */
internal fun declaredPath(text: String): String = PATH_SEGMENT.findAll(text).joinToString(".") { it.value.removeSurrounding("`") }

/** 타입 이름 뒤 타입 매개변수·어노테이션·수식어를 지나 만나는 주 생성자의 `(` 위치다. 주 생성자가 없으면 null이다. */
internal fun primaryConstructorOpen(text: String, type: RouteTypeDecl): Int? {
    var index = (TYPE_IDENTIFIER.matchAt(text, type.start) ?: return null).range.last + 1
    while (index < type.headerEnd) {
        val character = text[index]
        index = when {
            character == '(' -> return index
            character.isWhitespace() -> index + 1
            character == '<' -> skipBalanced(text, index, type.headerEnd)
            character == '@' -> annotationEnd(text, index, type.headerEnd)
            else -> CONSTRUCTOR_MODIFIER.matchAt(text, index)?.range?.last?.plus(1) ?: return null
        }
    }
    return null
}

/**
 * [at]의 `@`에서 시작하는 어노테이션(`@[A B]`·`@field:[A B]` 묶음 포함)이 타입 인자와 인자 목록까지 포함해 끝나는 위치다. 이름, 타입 인자, 인자 목록
 * 사이에는 공백과 줄바꿈이 올 수 있다. 다만 공백 뒤의 괄호는 뒤에 이름이 이어질 때만 인자 목록이다 — 타입 앞에서는 함수 타입의 괄호일 수
 * 있다(`content: @Composable () -> Unit`).
 */
internal fun annotationEnd(text: String, at: Int, limit: Int): Int {
    var end = annotationNameEnd(text, at, limit)
    if (end < limit && text[end] == '[' && text.substring(at + 1, end).trimEnd().let { it.isEmpty() || it.endsWith(':') }) return skipBalanced(text, end, limit)
    for (open in "<(") {
        val next = skipSpaces(text, end)
        if (next >= limit || text[next] != open) continue
        val close = skipBalanced(text, next, limit)
        if (open == '(' && next > end && !startsName(text, skipSpaces(text, close), limit)) break
        end = close
    }
    return end
}

private fun startsName(text: String, index: Int, limit: Int): Boolean =
    index < limit && (Character.isJavaIdentifierStart(text[index]) || text[index] == '`' || text[index] == '@')

/** [at]의 `@` 뒤 어노테이션 이름(사용 지점 대상과 한정자 포함)이 끝나는 위치다. `.`과 사용 지점 대상의 `:` 주변에는 공백이 올 수 있다. */
internal fun annotationNameEnd(text: String, at: Int, limit: Int): Int {
    var end = at + 1
    while (end < limit) {
        val start = end
        while (end < limit && (Character.isJavaIdentifierPart(text[end]) || text[end] == '`')) end++
        val separator = skipSpaces(text, end)
        val continues = separator < limit && (text[separator] == '.' || text[separator] == ':' && text.substring(start, end) in USE_SITE_TARGETS)
        if (end == start || !continues) return end
        end = skipSpaces(text, separator + 1)
    }
    return limit
}

/** [open]의 여는 괄호와 짝인 괄호 다음 위치다. `<`는 함수 타입의 `->`를 닫는 괄호로 세지 않는다. 짝이 없으면 [limit]이다. */
internal fun skipBalanced(text: String, open: Int, limit: Int): Int {
    val angle = text[open] == '<'
    var depth = 0
    var index = open
    while (index < limit) {
        when (text[index]) {
            '(', '[', '{' -> depth++
            ')', ']', '}' -> depth--
            '<' -> if (angle) depth++
            '>' -> if (angle && text[index - 1] != '-') depth--
        }
        index++
        if (depth == 0) return index
    }
    return limit
}

/** 매개변수 원문에서 어노테이션을 공백으로 바꾼다. 인자 안의 중첩 괄호와 문자열 속 괄호를 건너뛴다. */
internal fun withoutAnnotations(parameter: String): String {
    if ('@' !in parameter) return parameter
    val masked = maskStringContents(parameter)
    return buildString {
        var index = 0
        while (index < parameter.length) {
            if (masked[index] == '@') { index = annotationEnd(masked, index, masked.length); append(' ') } else append(parameter[index++])
        }
    }
}

/** 타입 선언의 키워드와 이름이다. 이름 없는 동반 객체와는 맞지 않는다. */
internal val TYPE_IDENTIFIER: Regex = Regex("(?:class|interface|object|enum|record)\\s+([A-Za-z_]\\w*)")
private val PATH_SEGMENT = Regex("$DECLARED_NAME|\\*")
private val USE_SITE_TARGETS = setOf("file", "field", "property", "get", "set", "receiver", "param", "setparam", "delegate", "all")
private val CONSTRUCTOR_MODIFIER = Regex("(?:public|internal|protected|private|constructor)\\b")
