package dev.kartograph.index

/*
 * Kotlin 선언 머리에서 어노테이션·타입 인자·괄호를 건너뛰는 어휘 도구다. 주 생성자를 찾는 곳(경로 상수의 가림 판정, 선언 줄 보강)이
 * 같은 규칙을 쓰도록 한 벌로 둔다. 문자열 내용을 가린 뷰([RouteSourceFile.masked])에서 부른다.
 */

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

/** [at]의 `@`에서 시작하는 어노테이션이 타입 인자와 인자 목록까지 포함해 끝나는 위치다. */
internal fun annotationEnd(text: String, at: Int, limit: Int): Int {
    var end = annotationNameEnd(text, at, limit)
    while (end < limit && text[end] in "(<[") end = skipBalanced(text, end, limit)
    return end
}

/** [at]의 `@` 뒤 어노테이션 이름(사용 지점 대상과 한정자 포함)이 끝나는 위치다. */
internal fun annotationNameEnd(text: String, at: Int, limit: Int): Int {
    var end = at + 1
    while (end < limit && (Character.isJavaIdentifierPart(text[end]) || text[end] == '.' || text[end] == ':')) end++
    return end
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
private val CONSTRUCTOR_MODIFIER = Regex("(?:public|internal|protected|private|constructor)\\b")
