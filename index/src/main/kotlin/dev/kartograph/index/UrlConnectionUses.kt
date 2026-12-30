package dev.kartograph.index

/**
 * `openConnection()`이 돌려준 연결을 어디까지 쓰는지 소스에서 끝까지 따라간다.
 *
 * `HttpURLConnection`의 기본 동사(`GET`, `doOutput`이면 `POST`)는 아무도 `requestMethod`를 바꾸지 않을 때만 맞다. 연결이 다른 변수·인자·
 * 반환값으로 나가거나 모르는 확장 함수를 부르면 그 뒤에 동사가 바뀔 수 있으므로, 모든 쓰임이 아는 멤버 접근일 때만 증명한 것으로 본다.
 *
 * @param extensions 프로젝트가 연결 타입에 선언한 확장 함수 이름이다. `apply { asPost() }`처럼 수신자 없이 부른다
 */
internal class UrlConnectionUses(private val file: RouteSourceFile, private val extensions: Set<String>) {
    private val masked = file.masked

    /**
     * 연결 식의 쓰임을 모두 보았는지 판단한다.
     *
     * @param statement 연결 식을 담은 문장의 시작이다
     * @param action `openConnection` 토큰의 위치다
     * @param local 연결을 담은 지역 변수 이름이다. 필드에 담았거나 담지 않았으면 null이다
     * @param end 지역 변수를 볼 수 있는 범위의 끝이다
     */
    fun complete(statement: Int, action: Int, local: String?, end: Int): Boolean {
        val groups = ArrayDeque<Int>()
        for (index in statement until action) when (masked[index]) {
            '(' -> groups.addLast(index)
            ')' -> groups.removeLastOrNull()
        }
        var position = balancedEnd(file, masked.indexOf('(', action)) + 1
        if (position <= 0) return false
        var scoped = false
        while (true) {
            CAST.matchAt(masked, position)?.let { position = it.range.last + 1 }
            val next = masked.indexOfFirstNonWhitespace(position)
            if (masked.getOrNull(next) == ')') {
                // 묶는 괄호만 벗긴다. 호출의 괄호면 연결이 인자로 나간다.
                val open = groups.removeLastOrNull() ?: return false
                if (CALLEE.containsMatchIn(masked.substring(statement, open))) return false
                position = next + 1
                continue
            }
            val member = MEMBER.matchAt(masked, position) ?: break
            val name = member.groupValues[1]
            if (name !in SELF_SCOPES) return memberSeen(name, member.range.last + 1, ownOutput = true)
            position = scopeEnd(name, member.range.last + 1) ?: return false
            scoped = true
        }
        if (groups.isNotEmpty() || !VALUE_END.containsMatchIn(masked.substring(position, minOf(masked.length, position + VALUE_WINDOW)))) return false
        if (local != null) return usesSeen(local, position, end, ownOutput = true)
        return scoped && discarded(statement, action, position)
    }

    /** 범위 함수로만 쓴 식의 값이 버려지는지 본다. 람다의 마지막 식은 값이 밖으로 나간다. */
    private fun discarded(statement: Int, action: Int, position: Int): Boolean {
        if (KEEPS_VALUE.containsMatchIn(masked.substring(statement, action))) return false
        val next = masked.indexOfFirstNonWhitespace(position)
        if (masked.getOrNull(next) != '}') return true
        val function = file.enclosingFunction(action) ?: return false
        return masked.getOrNull(function.bodyStart) == '{' && next >= function.end - 1
    }

    /**
     * `[start, end)`에서 [name]의 모든 등장이 아는 쓰임인지 본다.
     *
     * @param ownOutput [name]의 `doOutput` 대입을 호출자가 이 연결의 것으로 이미 셌는지 여부다
     */
    private fun usesSeen(name: String, start: Int, end: Int, ownOutput: Boolean): Boolean {
        val region = masked.substring(0, end.coerceAtMost(masked.length))
        // [name]은 언제나 지역 이름이거나 `this`다. `this.c`는 이름만 같은 필드라 이 연결의 쓰임이 아니다.
        return Regex("(?<![\\w.@])${Regex.escape(name)}\\b(?!\\s*@)").findAll(region, start.coerceAtMost(region.length)).all { use ->
            useSeen(use.range.first, use.range.last + 1, ownOutput)
        }
    }

    private fun useSeen(start: Int, end: Int, ownOutput: Boolean): Boolean {
        val before = masked.substring((start - LOOKBEHIND).coerceAtLeast(0), start)
        if (COMPARISON.matchAt(masked, end) != null || COMPARED.containsMatchIn(before)) return true
        var position = end
        val cast = CAST.matchAt(masked, position)
        val closing = masked.indexOfFirstNonWhitespace(cast?.range?.last?.plus(1) ?: position)
        if (masked.getOrNull(closing) == ')') when {
            WITH.containsMatchIn(before) -> {
                val brace = masked.indexOfFirstNonWhitespace(closing + 1)
                return masked.getOrNull(brace) == '{' && blockSeen("with", brace) != null
            }
            // `(c as HttpURLConnection).x`와 Java `((HttpURLConnection) c).x`만 벗긴다. 그 밖의 닫는 괄호는 호출 인자다.
            cast != null && GROUP.containsMatchIn(before) || JAVA_CAST.containsMatchIn(before) -> position = closing + 1
            else -> return false
        } else if (cast != null) return false
        var scoped = false
        while (true) {
            val member = MEMBER.matchAt(masked, position)
            if (member == null) {
                // `return c.apply { … }`는 연결을 돌려준다. 문장으로만 쓴 범위 함수의 값은 버려진다.
                val lineStart = maxOf(before.lastIndexOf('\n'), before.lastIndexOf(';'), before.lastIndexOf('{')) + 1
                return scoped && before.substring(lineStart).isBlank()
            }
            val name = member.groupValues[1]
            if (name !in SELF_SCOPES) return memberSeen(name, member.range.last + 1, ownOutput)
            position = scopeEnd(name, member.range.last + 1) ?: return false
            scoped = true
        }
    }

    /** 멤버 하나의 쓰임이다. 여기까지 온 `requestMethod` 대입은 이 연결의 것임을 증명하지 못한 대입이다. */
    private fun memberSeen(name: String, after: Int, ownOutput: Boolean): Boolean = when {
        name in VALUE_SCOPES -> scopeEnd(name, after) != null
        name == "setRequestMethod" || name == "requestMethod" && ASSIGN.matchAt(masked, after) != null -> false
        !ownOutput && (name == "setDoOutput" || name == "doOutput") -> false
        else -> isConnectionMember(name)
    }

    /** 범위 함수 블록 안의 쓰임을 모두 보았으면 블록 뒤 위치다. `also(::configure)`처럼 블록이 아니면 null이다. */
    private fun scopeEnd(name: String, after: Int): Int? {
        val brace = masked.indexOfFirstNonWhitespace(after)
        return if (masked.getOrNull(brace) == '{') blockSeen(name, brace) else null
    }

    private fun blockSeen(scope: String, brace: Int): Int? {
        val close = closingBrace(brace) ?: return null
        val seen = if (scope in RECEIVER_SCOPES) {
            usesSeen("this", brace + 1, close, ownOutput = true) &&
                BARE_CALL.findAll(masked.substring(brace + 1, close)).none { it.groupValues[1] in extensions }
        } else {
            val parameter = LAMBDA_PARAMETER.matchAt(masked, brace + 1)
            when (val name = parameter?.groupValues?.get(1)) {
                null -> usesSeen("it", brace + 1, close, ownOutput = true)
                "_" -> true
                else -> usesSeen(name, parameter.range.last + 1, close, ownOutput = false)
            }
        }
        return (close + 1).takeIf { seen }
    }

    private fun closingBrace(brace: Int): Int? {
        var depth = 0
        for (index in brace until masked.length) when (masked[index]) {
            '{' -> depth++
            '}' -> if (--depth == 0) return index
        }
        return null
    }

    internal companion object {
        /** 프로젝트가 연결 타입에 선언한 확장 함수 이름을 모은다. */
        fun extensions(files: List<RouteSourceFile>): Set<String> =
            files.filterNot { it.isJava }.flatMapTo(HashSet()) { file -> EXTENSION.findAll(file.masked).map { it.groupValues[1] } }

        private fun isConnectionMember(name: String): Boolean {
            if (name in METHODS || name in PROPERTIES) return true
            val prefix = listOf("get", "set", "is").firstOrNull { name.startsWith(it) && name.getOrNull(it.length)?.isUpperCase() == true } ?: return false
            val property = name.substring(prefix.length)
            return property in PROPERTIES || property.replaceFirstChar { it.lowercase() } in PROPERTIES
        }

        private const val LOOKBEHIND = 160
        private const val VALUE_WINDOW = 64

        /** 값이 연결 자신인 범위 함수다. */
        private val SELF_SCOPES = setOf("apply", "also")

        /** 값이 블록의 결과인 범위 함수다. 블록이 연결 자신을 돌려주면 맨 이름으로 드러난다. */
        private val VALUE_SCOPES = setOf("run", "let", "use")
        private val RECEIVER_SCOPES = setOf("apply", "run", "with")

        /** `URLConnection`·`HttpURLConnection`·`HttpsURLConnection`의 속성이다. Java 접근자 이름은 여기서 만든다. */
        private val PROPERTIES = setOf(
            "allowUserInteraction", "connectTimeout", "content", "contentEncoding", "contentLength", "contentLengthLong", "contentType",
            "date", "defaultUseCaches", "doInput", "doOutput", "errorStream", "expiration", "followRedirects", "headerFields",
            "ifModifiedSince", "inputStream", "instanceFollowRedirects", "lastModified", "outputStream", "permission", "readTimeout",
            "requestMethod", "requestProperties", "responseCode", "responseMessage", "url", "URL", "useCaches", "cipherSuite",
            "hostnameVerifier", "sslSocketFactory", "SSLSocketFactory", "localCertificates", "serverCertificates", "peerPrincipal",
            "localPrincipal", "class", "javaClass",
        )
        private val METHODS = setOf(
            "connect", "disconnect", "addRequestProperty", "setRequestProperty", "getRequestProperty", "getHeaderField",
            "getHeaderFieldDate", "getHeaderFieldInt", "getHeaderFieldKey", "getHeaderFieldLong", "setChunkedStreamingMode",
            "setFixedLengthStreamingMode", "usingProxy", "setAuthenticator", "toString", "hashCode", "equals",
        )

        private val EXTENSION = Regex("\\bfun\\s+(?:<[^>]*>\\s*)?(?:[\\w.]+\\.)?(?:Https?)?URLConnection\\s*\\??\\s*\\.\\s*([A-Za-z_]\\w*)")
        private val CAST = Regex("\\s*\\bas\\b\\??\\s*[\\w.]+\\??")
        private val MEMBER = Regex("\\s*(?:\\?|!!)?\\s*\\.\\s*([A-Za-z_]\\w*)")
        private val ASSIGN = Regex("\\s*=(?!=)")
        private val CALLEE = Regex("(?<![\\w])(?!(?:return|in|as|else|throw)\\s*$)[A-Za-z_]\\w*\\s*$")

        /** 연결 식 뒤에 연산자나 infix 호출이 이어지지 않고 문장이 끝난다. */
        private val VALUE_END = Regex("^[ \\t]*(?:$|[;\\n}]|\\?:|else\\b)")
        private val KEEPS_VALUE = Regex("(?<![=!<>])=(?!=)|\\b(?:return|throw)\\b|\\?:")
        private val COMPARISON = Regex("\\s*(?:!?is\\b|instanceof\\b|[=!]==?)")
        private val COMPARED = Regex("[=!]==?\\s*$")
        private val WITH = Regex("\\bwith\\s*\\(\\s*$")
        private val GROUP = Regex("(?<![\\w])\\s*\\(\\s*$")
        private val JAVA_CAST = Regex("\\(\\s*\\(\\s*[\\w.]+\\s*\\)\\s*$")
        private val LAMBDA_PARAMETER = Regex("\\s*([A-Za-z_]\\w*)\\s*(?::[^{}\\n]*?)?->")
        private val BARE_CALL = Regex("(?<![\\w.])([A-Za-z_]\\w*)\\s*\\(")
    }
}
