package dev.kartograph.index

import dev.kartograph.core.BridgeFact
import dev.kartograph.core.BridgeFactsDocument
import dev.kartograph.core.BridgeLocation
import dev.kartograph.core.BridgeSymbol
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.GraphNode
import dev.kartograph.core.NodeKind
import dev.kartograph.core.qualifiedName
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Kotlin/JVM source의 Flutter 보조 채널(BasicMessageChannel·EventChannel) 경계를 보수적으로 복원한다.
 *
 * 이 스캐너는 개발 소스용 opt-in producer다. Kotlin compiler plugin이나 bytecode를
 * 실행하지 않으므로, graph-file이 제공될 때만 실제 JVM node identity를 붙인다.
 * 이름을 추측해 Pigeon suffix를 만들거나 handler가 실행됐다고 해석하지 않는다.
 * transport별 차이는 [ChannelScanSpec]으로만 주입된다.
 */
internal class ChannelBridgeScanner(private val projectRoot: Path, private val spec: ChannelScanSpec) {

    private val CONSTRUCTOR = Regex("\\b(?:new\\s+)?${spec.constructorName}(?:\\s*<[^>\\n]*>)?\\s*\\(")
    // 수신자의 `?.` safe-call과 `!!` non-null assert를 모두 허용한다 — Android 플러그인은
    // nullable 필드에 `channel!!.setXxx` 형태를 흔히 쓴다.
    private val HANDLER = Regex("(?:\\b([A-Za-z_][A-Za-z0-9_]*)|\\))\\s*(?:!!|\\?)?\\s*\\.\\s*${spec.handlerMethod}\\s*(?=\\(|\\{)")
    private val MUTATION_ASSIGNMENT = Regex("(?m)(?<![.\\w])([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*(?=(?:${spec.constructorName}|new\\s+${spec.constructorName}))")
    private val SEND = spec.senderMethod?.let { Regex("\\b([A-Za-z_][A-Za-z0-9_]*)\\s*(?:!!|\\?)?\\s*\\.\\s*$it\\s*\\(") }
    fun scan(generatedAt: String? = null, graph: CodeGraph? = null): BridgeFactsDocument {
        val facts = mutableListOf<BridgeFact>()
        val limitations = mutableListOf<String>()
        val files = mutableListOf<Path>()
        val exclusions = SourceExclusions()
        ProjectTraversal.walkSources(projectRoot, exclusions = exclusions) { files.add(it) }
        val stats = ScanStats()
        files.sorted().forEach { scanFile(it, facts, stats) }

        val attacher = graph?.let { SnapshotSymbolAttacher(it, projectRoot) }
        val withSymbols = facts.map { fact ->
            attacher?.attach(fact) ?: fact
        }.sortedWith(compareBy({ it.location.path }, { it.location.line }, { it.location.column }, { it.kind }, { it.channel.orEmpty() }))
        val noun = spec.factKind.substringBefore('-')
        val dynamicCount = withSymbols.count { it.dynamic }
        val unattributedCount = withSymbols.count { it.kind == spec.factKind && it.channel == null }
        val sourceOnlyCount = withSymbols.count { it.symbol == null }
        if (dynamicCount > 0) limitations += "${spec.dynamicLimitation}: $dynamicCount $noun fact(s) use a non-literal channel name"
        if (unattributedCount > 0) limitations += "${spec.unattributedLimitation}: $unattributedCount $noun handler(s) have no channel"
        if (stats.unsupportedSends > 0 && spec.unscannedSendLimitation != null) {
            limitations += "${spec.unscannedSendLimitation}: ${stats.unsupportedSends} Kotlin sender call(s) are outside the native receiver-only v2 contract"
        }
        if (sourceOnlyCount > 0) limitations += "missing-handler-usrs: source scanning cannot resolve JVM identifiers for $sourceOnlyCount $noun fact(s); pass --graph-file with a matching compiler snapshot"
        if (stats.javaSources > 0) {
            limitations += "${spec.javaLimitation}: raw Java source is scanned lexically; Kotlin metadata and generator-produced channel identities require --graph-file"
        }
        if (stats.jniInteropSources > 0) {
            limitations += "unscanned-ffi-interop: ${stats.jniInteropSources} Kotlin/Java source file(s) declare JNI/native interop outside channel join coverage"
        }
        limitations += exclusions.limitations()
        val newest = files.maxOfOrNull { Files.getLastModifiedTime(it).toInstant() }
        return BridgeFactsDocument(
            generatedAt = bridgeTimestamp(generatedAt?.let(Instant::parse) ?: Instant.now()),
            sourceModifiedAt = newest?.let(::bridgeTimestamp),
            project = projectIdentity(projectRoot.toRealPath()),
            target = withSymbols.firstOrNull()?.let { "flutter" },
            facts = withSymbols,
            limitations = limitations.distinct().sorted(),
            transport = spec.transport,
            version = 2,
        )
    }

    private fun scanFile(path: Path, facts: MutableList<BridgeFact>, stats: ScanStats) {
        val relative = projectRoot.toRealPath().relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/')
        val source = ProjectTraversal.readSourceLines(projectRoot, path).joinToString("\n")
        val templates = !relative.endsWith(".java")
        val code = stripComments(source, templates)
        val eventCode = maskStringContents(code, templates)
        // 채널 계약 밖의 JNI/FFI interop은 파일 수준 한계로만 관측한다.
        // 문자열 리터럴 안의 표식은 마스킹된 뷰로 제외한다 — 로그 메시지의
        // "System.loadLibrary(...)" 같은 텍스트를 선언으로 오인하지 않기 위해서다.
        if (JNI_INTEROP_PATTERN.containsMatchIn(eventCode) ||
            (path.fileName.toString().endsWith(".java") && JAVA_NATIVE_METHOD_PATTERN.containsMatchIn(eventCode))
        ) stats.jniInteropSources++
        val events = mutableListOf<Event>()
        CONSTRUCTOR.findAll(eventCode).forEach { match ->
            val open = code.indexOf('(', match.range.first)
            val end = balancedEnd(code, open)
            if (open >= 0 && end > open) events += Event.Constructor(match.range.first, end, open, precedingBinding(code, match.range.first), callArguments(code, open, end))
        }
        if (path.fileName.toString().endsWith(".java") && events.any { it is Event.Constructor }) stats.javaSources++
        STRING_ALIAS.findAll(eventCode).forEach { match ->
            val quote = code.indexOf('"', match.range.first)
            val end = quote.takeIf { it >= 0 }?.let { closingQuote(code, it) } ?: -1
            if (quote >= 0 && end > quote) {
                val following = code.substring(end + 1)
                val lineTail = following.substringBefore('\n').trimStart()
                val complete = (lineTail.isEmpty() || lineTail.startsWith(';') || lineTail.startsWith('}')) &&
                    !ALIAS_CONTINUATION.containsMatchIn(following.trimStart())
                events += Event.StringAlias(match.range.first, match.groupValues[1],
                    if (complete) code.substring(quote, end + 1) else match.groupValues[1])
            }
        }
        ALIAS_ASSIGNMENT.findAll(eventCode).forEach { match -> events += Event.Alias(match.range.first, match.groupValues[1], match.groupValues[2]) }
        HANDLER.findAll(eventCode).forEach { match ->
            val receiver = match.groupValues[1].takeUnless { it.isBlank() }
            val callTail = code.substring(match.range.last + 1).dropWhile(Char::isWhitespace)
            val open = if (callTail.startsWith("(")) code.indexOf('(', match.range.last + 1) else -1
            val end = balancedEnd(code, open)
            val isNull = open >= 0 && end > open && code.substring(open + 1, end).trim() == "null"
            val handlerOffset = eventCode.indexOf(spec.handlerMethod, match.range.first).takeIf { it >= 0 } ?: match.range.first
            events += Event.Handler(handlerOffset, receiver, isNull)
        }
        SEND?.findAll(eventCode)?.forEach { match -> events += Event.Send(match.range.first, match.groupValues[1]) }

        // 실행 순서·분기·외부 setter를 분석하지 않으므로 mutable 이름을 literal로 확정하지 않는다.
        // 파일 안의 동명 shadow도 보수적으로 취급하며 실제 위치와 동적 근거는 유지한다.
        val mutableNames = MUTABLE_DECLARATION.findAll(eventCode).map { it.groupValues[1] }.toMutableSet()
        events.filterIsInstance<Event.Constructor>().mapNotNull { it.binding }
            .filter { it.mutable }.forEach { mutableNames += it.name }
        val bindings = mutableListOf<Binding>()
        fun channelFor(name: String, scope: List<Int>): Channel? =
            if (name in mutableNames) Channel(name, true, null) else lookup(bindings, name, scope)
        events.sortedBy { it.offset }.forEach { event ->
            val scope = scopePath(eventCode, event.offset)
            when (event) {
                is Event.Constructor -> {
                    val expression = event.arguments.firstNamed("name") ?: event.arguments.getOrNull(1)
                    val resolved = expression?.let { channelFor(it.trim(), scope) ?: resolveChannel(it) }
                        ?: resolveChannel(null)
                    event.binding?.let { assignment ->
                        val existing = bindings.lastOrNull { it.name == assignment.name && isPrefix(it.scope, scope) }
                        if (existing != null && assignment.mutable) existing.channel = resolved
                        else bindings += Binding(assignment.name, scope, resolved)
                    }
                    event.directHandler = resolved
                }
                is Event.Alias -> {
                    channelFor(event.source, scope)?.let { channel -> bindings += Binding(event.name, scope, channel) }
                }
                is Event.StringAlias -> bindings += Binding(event.name, scope, resolveChannel(event.expression))
                is Event.Handler -> if (!event.isNull) {
                    val channel = event.receiver?.let { channelFor(it, scope) }
                        ?: previousChainedConstructor(events, event.offset, code)?.directHandler
                    val location = sourceLocation(relative, source, event.offset)
                    facts += BridgeFact(spec.factKind, channel?.value, dynamic = channel?.dynamic ?: true,
                        location = location, target = "flutter", channelPrefix = channel?.prefix)
                }
                is Event.Send -> {
                    if (lookup(bindings, event.receiver, scope) != null ||
                        previousChainedConstructor(events, event.offset, code)?.directHandler != null
                    ) stats.unsupportedSends++
                }
            }
        }
    }

    private fun previousChainedConstructor(events: List<Event>, offset: Int, source: String): Event.Constructor? =
        events.filterIsInstance<Event.Constructor>().lastOrNull { constructor ->
            (constructor.end == offset && source.getOrNull(offset) == ')') ||
                (constructor.end < offset && isChainedSeparator(source, constructor.end + 1, offset))
        }

    /** `)`와 메서드 이름 사이가 `.`·`!!.`·`?.`처럼 연쇄 호출 접미사만인지 확인한다. */
    private fun isChainedSeparator(source: String, from: Int, to: Int): Boolean =
        source.substring(from, to).replace("!!", "").replace("?", "").trim() == "."

    private fun precedingBinding(source: String, offset: Int): BindingSpec? {
        val prefix = source.substring(0, offset).takeLast(240)
        ASSIGNMENT.find(prefix)?.let { match -> return BindingSpec(match.groupValues[2], match.groupValues[1] == "var") }
        JAVA_ASSIGNMENT.find(prefix)?.let { match -> return BindingSpec(match.groupValues[2], match.groupValues[1].isEmpty()) }
        MUTATION_ASSIGNMENT.find(prefix)?.let { match -> return BindingSpec(match.groupValues[1], true) }
        return null
    }

    private fun lookup(bindings: List<Binding>, name: String, scope: List<Int>): Channel? =
        bindings.asReversed().firstOrNull { it.name == name && isPrefix(it.scope, scope) }?.channel

    private fun isPrefix(prefix: List<Int>, value: List<Int>): Boolean =
        prefix.size <= value.size && prefix.indices.all { prefix[it] == value[it] }

    private fun scopePath(source: String, end: Int): List<Int> {
        val stack = mutableListOf(0)
        var nextScope = 1
        var quote = false
        var escaped = false
        source.take(end).forEach { c ->
            if (quote) { when { escaped -> escaped = false; c == '\\' -> escaped = true; c == '"' -> quote = false }; return@forEach }
            when (c) {
                '"' -> quote = true
                '{' -> stack += nextScope++
                '}' -> if (stack.size > 1) stack.removeLast()
            }
        }
        return stack.toList()
    }

    private fun resolveChannel(expression: String?): Channel = when {
        expression == null -> Channel(null, true, null)
        expression.isQuotedOrInterpolated() -> {
            val raw = expression.trim()
            val triple = raw.startsWith("\"\"\"") && raw.endsWith("\"\"\"")
            val body = if (triple) raw.substring(3, raw.length - 3) else raw.substring(1, raw.length - 1)
            val interpolation = interpolationIndex(body, triple)
            if (interpolation >= 0) {
                val prefix = if (triple) decodeRawLiteral(body.substring(0, interpolation)) else decodeLiteral(body.substring(0, interpolation))
                Channel(raw, true, prefix.takeIf { it.isNotEmpty() })
            } else Channel(if (triple) decodeRawLiteral(body) else decodeLiteral(body), false, null)
        }
        else -> Channel(expression.trim(), true, null)
    }

    private data class Channel(val value: String?, val dynamic: Boolean, val prefix: String?)
    private data class Binding(val name: String, val scope: List<Int>, var channel: Channel)
    private data class ScanStats(var unsupportedSends: Int = 0, var javaSources: Int = 0, var jniInteropSources: Int = 0)
    private data class BindingSpec(val name: String, val mutable: Boolean)
    private sealed class Event(open val offset: Int) {
        data class Constructor(override val offset: Int, val end: Int, val open: Int, val binding: BindingSpec?, val arguments: List<String>, var directHandler: Channel? = null) : Event(offset)
        data class StringAlias(override val offset: Int, val name: String, val expression: String) : Event(offset)
        data class Alias(override val offset: Int, val name: String, val source: String) : Event(offset)
        data class Handler(override val offset: Int, val receiver: String?, val isNull: Boolean) : Event(offset)
        data class Send(override val offset: Int, val receiver: String) : Event(offset)
    }

    private companion object {
        val STRING_ALIAS = Regex("\\b(?:val|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*\"")
        val ASSIGNMENT = Regex("\\b(val|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*$")
        val JAVA_ASSIGNMENT = Regex("\\b(?:(final)\\s+)?[A-Za-z_][A-Za-z0-9_]*(?:\\s*<[^>\\n]*>)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*$")
        val MUTABLE_DECLARATION = Regex("\\bvar\\s+([A-Za-z_][A-Za-z0-9_]*)\\b")
        val ALIAS_CONTINUATION = Regex("^(?:[.+*/%?:<>=!&|\\-]|get\\b|@)")
        val ALIAS_ASSIGNMENT = Regex("(?m)\\b(?:val|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*([A-Za-z_][A-Za-z0-9_]*)")
    }
}

/**
 * 문자열 리터럴 내용을 공백으로 마스킹한 뷰를 만든다 — 이벤트 regex와 JNI 표식
 * 판정이 코드처럼 생긴 문자열 텍스트를 사실·선언으로 오인하지 않기 위해서다.
 * v1·v2 브리지 스캐너가 공유한다. 백틱 이름은 식별자라 그대로 둔다([backtickNameEnd]).
 * 가린 뷰는 원문과 길이와 줄바꿈 위치가 늘 같다([blank]). 줄 단위로 읽는 스캐너가 두 뷰를 같은 줄 번호로 잘라 쓴다.
 *
 * @param templates `${ … }`가 식 템플릿인 언어(Kotlin·Groovy)면 참이다. 템플릿은 안의 따옴표까지 통째로 문자열 내용으로
 *   가린다([templateEnd]). Java·SQL에서는 `"${"`가 그 자체로 끝난 문자열이라 거짓을 준다
 * @param kotlin Kotlin이면 참이다. Kotlin만 블록 주석이 중첩되고 `"""` 안의 `\`가 글자 그대로다. Java 텍스트 블록과 Groovy에서는
 *   `\"""`가 문자열을 닫지 않는다. [stripComments]와 같은 값을 준다
 * @param lineStrings 닫지 않은 `"`·`'`를 줄 끝에서 닫으면 참이다. Kotlin·Java의 한 줄 문자열은 줄을 넘지 못하므로, 편집하다 만
 *   문자열 하나가 파일의 나머지를 가리지 않는다. SQL 문자열과 Groovy의 `'''`는 줄을 넘으므로 거짓을 준다
 */
internal fun maskStringContents(source: String, templates: Boolean = true, kotlin: Boolean = templates, lineStrings: Boolean = false): String {
    val out = StringBuilder(source.length)
    var quote: Char? = null
    var rawQuote = false
    var escaped = false
    var templatesClose = templates
    var index = 0
    while (index < source.length) {
        if (templatesClose && quote == '"' && !escaped && source.startsWith("\${", index)) {
            val end = templateEnd(source, index, kotlin)
            if (end >= 0) {
                while (index < end) out.append(blank(source[index++]))
                continue
            }
            // 닫히지 않는 템플릿은 온전한 소스가 아니다. 남은 범위를 매번 끝까지 다시 읽지 않게 이후로는 글자로만 본다.
            templatesClose = false
        }
        if (quote == null && source.startsWith("\"\"\"", index)) {
            rawQuote = true; quote = '"'; out.append("   "); index += 3; continue
        }
        if (rawQuote && !escaped && source.startsWith("\"\"\"", index)) {
            rawQuote = false; quote = null; out.append("   "); index += 3; continue
        }
        if (quote == null && source[index] == '`') {
            val end = backtickNameEnd(source, index)
            out.append(source, index, end); index = end; continue
        }
        val c = source[index]
        when {
            // 문자 리터럴 `'`도 인용으로 본다 — `'"'` 안의 `"`가
            // 문자열을 열어 나머지 파일을 마스킹하지 않게 한다.
            quote == null && (c == '"' || c == '\'') -> { quote = c; out.append(c) }
            lineStrings && !rawQuote && c == '\n' -> { quote = null; escaped = false; out.append(c) }
            quote != null && escaped -> { escaped = false; out.append(blank(c)) }
            quote != null && c == '\\' -> { escaped = !(rawQuote && kotlin); out.append(' ') }
            quote != null && !rawQuote && c == quote -> { quote = null; out.append(c) }
            quote != null -> out.append(blank(c))
            else -> out.append(c)
        }
        index++
    }
    return out.toString()
}

/** 가린 자리에 남길 글자다. 줄바꿈까지 지우면 뒤의 모든 줄 번호가 원문과 어긋나므로 어떤 상태에서도 그대로 둔다. */
private fun blank(c: Char): Char = if (c == '\n' || c == '\r') c else ' '

/** transport별 표면 차이 — 생성자·등록 메서드·fact kind·한계 라벨만 다르고 스캔 의미는 같다. */
internal data class ChannelScanSpec(
    val constructorName: String,
    val handlerMethod: String,
    val senderMethod: String?,
    val factKind: String,
    val transport: String,
    val dynamicLimitation: String,
    val unattributedLimitation: String,
    val unscannedSendLimitation: String?,
    val javaLimitation: String,
)

internal val BASIC_MESSAGE_CHANNEL_SPEC = ChannelScanSpec(
    constructorName = "BasicMessageChannel",
    handlerMethod = "setMessageHandler",
    senderMethod = "send",
    factKind = "message-handle",
    transport = "basic-message-channel",
    dynamicLimitation = "dynamic-message-channel-names",
    unattributedLimitation = "unattributed-message-handles",
    unscannedSendLimitation = "unscanned-message-sends",
    javaLimitation = "java-source-basic-message-analysis",
)

internal val EVENT_CHANNEL_SPEC = ChannelScanSpec(
    constructorName = "EventChannel",
    handlerMethod = "setStreamHandler",
    senderMethod = null,
    factKind = "stream-handle",
    transport = "event-channel",
    dynamicLimitation = "dynamic-event-channel-names",
    unattributedLimitation = "unattributed-stream-handles",
    unscannedSendLimitation = null,
    javaLimitation = "java-source-event-channel-analysis",
)

/**
 * 한 스캔의 사실들을 snapshot 정점에 붙이는 색인이다. Snapshot의 실제 source location이 한 정점으로만 해석될 때만
 * JVM identity를 붙인다. 생산자는 스캔마다 하나를 만들어 그 스캔의 사실 전부에 공유한다.
 *
 * 사실마다 정점 전체를 훑고 소스를 다시 읽어 선언 범위를 계산하면 비용이 사실 수 × 정점 수로 커진다.
 * 그래서 위치가 있는 함수·메서드 정점을 경로별로 한 번 묶고, 경로별 선언 범위도 한 번만 계산해 기억한다.
 * 부착 규칙은 그대로다 — 사실을 감싼 가장 좁은 선언과 경로·범위·이름이 맞는 정점 중 사실 줄 앞의 하나,
 * 그런 정점이 없으면 범위 안의 하나만 받아들인다.
 *
 * @param graph 부착할 snapshot 그래프다
 * @param projectRoot 사실 위치 경로의 기준 루트다
 * @param readSource 프로젝트 루트와 소스 경로로 소스 줄을 읽는다. 테스트가 경로별 읽기 횟수를 셀 때 바꾼다
 */
internal class SnapshotSymbolAttacher(
    private val graph: CodeGraph,
    private val projectRoot: Path,
    private val readSource: (Path, Path) -> List<String> = { root, source -> ProjectTraversal.readSourceLines(root, source) },
) {
    /** `/`로 정규화한 위치 경로 → 위치가 있는 함수·메서드 정점이다. 묶음 안은 그래프 순서를 유지한다. */
    private val nodesByPath: Map<String, List<GraphNode>> by lazy {
        graph.nodes.values.filter { node -> node.location != null && (node.kind == NodeKind.FUNCTION || node.kind == NodeKind.METHOD) }
            .groupBy { node -> node.location!!.path.replace('\\', '/') }
    }

    /** 사실 경로 → 선언 범위 목록이다. 읽지 못한 경로도 null로 기억해 다시 읽지 않는다. */
    private val declarationsByPath = HashMap<String, List<SourceDeclaration>?>()

    /** 사실을 감싼 선언의 정점이 하나로 정해지면 그 JVM identity를 붙인 사본을, 아니면 원래 사실을 돌려준다. */
    fun attach(fact: BridgeFact): BridgeFact {
        val declaration = enclosingDeclaration(fact.location.path, fact.location.line) ?: return fact
        val candidates = nodesByPath[fact.location.path].orEmpty().filter { node ->
            node.location?.line in declaration.startLine..declaration.endLine && node.name == declaration.name
        }
        val preceding = candidates.filter { (it.location?.line ?: Int.MAX_VALUE) <= fact.location.line }
        val node = preceding.singleOrNull() ?: candidates.singleOrNull()
            ?: return fact
        return fact.copy(symbol = BridgeSymbol(node.qualifiedName, node.id.value))
    }

    /** Current source supplies the only safe body range; graph lines alone do not. */
    private fun enclosingDeclaration(relativePath: String, line: Int): SourceDeclaration? =
        declarations(relativePath)?.filter { line in it.startLine..it.endLine }?.minByOrNull { it.endLine - it.startLine }

    private fun declarations(relativePath: String): List<SourceDeclaration>? {
        if (relativePath in declarationsByPath) return declarationsByPath[relativePath]
        val source = try {
            readSource(projectRoot, projectRoot.resolve(relativePath)).joinToString("\n")
        } catch (_: Exception) {
            // 읽을 수 없는 소스(test source set·프로젝트 밖 링크 등)는 몸체 범위를 증명하지 못한다.
            // 신원을 붙이지 않고, 사실은 스캐너의 missing-*-usrs 한계로 집계된다.
            null
        }
        return source?.let { sourceDeclarations(relativePath, it) }.also { declarationsByPath[relativePath] = it }
    }
}

private data class SourceDeclaration(val name: String, val startLine: Int, val endLine: Int)

/** 소스의 함수 선언과 몸체 줄 범위를 모두 찾는다. 경로는 Kotlin·Java 선언 모양을 가르는 데만 쓴다. */
private fun sourceDeclarations(relativePath: String, source: String): List<SourceDeclaration> {
    // 사실을 찾은 스캐너 뷰와 같은 어휘 규칙을 쓴다 — `'"'` 같은 문자 리터럴이 문자열을 열어 뒤 함수 머리를 가리지 않게 한다.
    val templates = !relativePath.endsWith(".java")
    val masked = maskStringContents(stripComments(source, templates), templates)
    val ranges = mutableListOf<SourceDeclaration>()
    var depth = 0
    val lines = masked.split('\n')
    lines.forEachIndexed { index, text ->
        val start = index + 1
        val before = depth
        val kotlinHeader = KOTLIN_HEADER_START.find(text)
        val kotlinBody = kotlinHeader?.let { findKotlinBody(lines, index, it.range.last) }
        // Kotlin 클래스 머리(`class A(private val b: B) {`)도 Java 선언 모양이다 — Java 파일에서만 Java 선언으로 읽는다.
        val javaDeclaration = if (kotlinHeader == null && !isKotlinPath(relativePath)) JAVA_DECLARATION.find(text) else null
        val declarationName = kotlinHeader?.groupValues?.get(1) ?: javaDeclaration?.groupValues?.get(1)
        if (declarationName != null && kotlinBody != null && !kotlinBody.block) {
            // 식 몸체(`fun f() = …`)는 식이 끝나는 줄까지다. 뒤 선언의 `{`를 몸체로 오인하지 않는다.
            ranges += SourceDeclaration(declarationName, start, kotlinBody.line + 1)
        }
        val openingLine = kotlinBody?.takeIf { it.block }?.line ?: javaDeclaration?.let { index }
        if (declarationName != null && openingLine != null) {
            val openingDepth = before + 1
            var after = before
            var end = start
            var cursor = index
            var current = before
            while (cursor <= openingLine) {
                current += braceDelta(lines[cursor])
                cursor++
            }
            if (current >= openingDepth) {
                while (cursor < lines.size && current >= openingDepth) {
                    current += braceDelta(lines[cursor])
                    cursor++
                    end = cursor
                }
            }
            if (end == start) end = openingLine + 1
            ranges += SourceDeclaration(declarationName, start, end)
        }
        depth = (before + braceDelta(text)).coerceAtLeast(0)
    }
    return ranges
}

private fun isKotlinPath(path: String): Boolean = path.endsWith(".kt") || path.endsWith(".kts")

/**
 * Kotlin 함수 머리 뒤 몸체다.
 *
 * @property line 블록 몸체면 `{`가 있는 줄, 식 몸체면 식의 마지막 줄(0부터)이다
 * @property block 블록 몸체인지다
 */
private data class KotlinBody(val line: Int, val block: Boolean)

/** 매개변수 목록 뒤 첫 `{`(블록 몸체)나 `=`(식 몸체)를 찾는다. 기본값의 `=`는 괄호 안이라 세지 않는다. */
private fun findKotlinBody(lines: List<String>, declarationLine: Int, afterOpen: Int): KotlinBody? {
    var parentheses = 1
    for (lineIndex in declarationLine until minOf(lines.size, declarationLine + 128)) {
        val offset = if (lineIndex == declarationLine) afterOpen + 1 else 0
        val text = lines[lineIndex].substring(offset.coerceAtMost(lines[lineIndex].length))
        // 매개변수 목록이 닫힌 뒤 다음 선언이 시작하면 몸체 없는 선언(추상·인터페이스 함수)이다.
        if (lineIndex > declarationLine && parentheses == 0 && NEXT_DECLARATION.containsMatchIn(text)) return null
        text.forEachIndexed { column, character ->
            when {
                parentheses > 0 && character == '(' -> parentheses++
                parentheses > 0 && character == ')' -> parentheses--
                parentheses == 0 && character == '{' -> return KotlinBody(lineIndex, block = true)
                parentheses == 0 && character == '=' && text.getOrNull(column + 1) != '=' && text.getOrNull(column - 1)?.let { it in "=!<>" } != true ->
                    return KotlinBody(expressionBodyEnd(lines, lineIndex, offset + column + 1), block = false)
            }
        }
    }
    return null
}

/**
 * 식 몸체의 마지막 줄이다. 괄호가 열려 있거나, 줄이 연산자로 끝나거나, 다음 줄이 멤버 접근·연산자로 이어지면 식이 계속된다.
 */
private fun expressionBodyEnd(lines: List<String>, startLine: Int, startColumn: Int): Int {
    var depth = 0
    var lineIndex = startLine
    while (lineIndex < lines.size) {
        val text = lines[lineIndex].let { if (lineIndex == startLine) it.substring(startColumn.coerceAtMost(it.length)) else it }
        text.forEach { character ->
            when (character) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
            }
        }
        if (depth < 0) return lineIndex
        val trimmed = text.trimEnd()
        val next = lines.getOrNull(lineIndex + 1)?.trimStart().orEmpty()
        val continues = depth > 0 || (lineIndex == startLine && trimmed.isBlank()) ||
            EXPRESSION_CONTINUATION_END.any { trimmed.endsWith(it) } || EXPRESSION_CONTINUATION_START.any { next.startsWith(it) }
        if (!continues || lineIndex + 1 >= lines.size) return lineIndex
        lineIndex++
    }
    return lines.lastIndex
}

private val NEXT_DECLARATION = Regex(
    "^\\s*(?:@|}|(?:(?:public|private|protected|internal|override|open|abstract|final|suspend|inline|operator|infix|data|enum|sealed|inner|" +
        "lateinit|const|companion)\\s+)*(?:fun|val|var|class|object|interface|init|constructor|typealias)\\b)",
)
private val EXPRESSION_CONTINUATION_END = listOf("=", "(", ",", ".", "+", "-", "*", "/", "&&", "||", "?:", "->", "{")
private val EXPRESSION_CONTINUATION_START = listOf(".", "?.", "?:", "+", "-", "*", "/", "&&", "||", ")", "]")

private fun braceDelta(text: String): Int = text.count { it == '{' } - text.count { it == '}' }

private val KOTLIN_HEADER_START = Regex("\\bfun\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\(")
private val JAVA_DECLARATION = Regex("\\b(?:public\\s+|private\\s+|protected\\s+|static\\s+|final\\s+|synchronized\\s+|native\\s+|abstract\\s+)*(?:[A-Za-z_][A-Za-z0-9_<>.?\\[\\]]*\\s+)([A-Za-z_][A-Za-z0-9_]*)\\s*\\([^)]*\\)\\s*\\{")

// 문자열 리터럴 해석 — ChannelBridgeScanner와 BridgeFactScanner(Expo DSL)가 공유한다.
// 따옴표 종류·보간·이스케이프를 한 곳에서 판정해 두 스캐너의 결과가 어긋나지 않게 한다.

internal fun closingQuote(source: String, opening: Int): Int {
    var escaped = false
    for (index in opening + 1 until source.length) {
        when (val c = source[index]) {
            '\\' -> escaped = !escaped
            // 이스케이프된 따옴표 뒤에는 이스케이프 상태를 끝낸다 — `"\""`의 마지막 따옴표를 닫는 따옴표로 읽는다.
            '"' -> if (!escaped) return index else escaped = false
            else -> escaped = false
        }
    }
    return -1
}

internal fun interpolationIndex(value: String, raw: Boolean): Int {
    var index = 0
    while (index < value.length) {
        if (!raw && value[index] == '\\') { index += 2; continue }
        if (value[index] == '$') {
            if (value.isDollarLiteral(index)) { index += 6; continue }
            val next = value.getOrNull(index + 1)
            if (next == '{' || next == '_' || next?.isLetter() == true) return index
        }
        index++
    }
    return -1
}

internal fun String.isDollarLiteral(index: Int): Boolean =
    index + 5 < length && this[index] == '$' && this[index + 1] == '{' && this[index + 2] == '\'' &&
        this[index + 3] == '$' && this[index + 4] == '\'' && this[index + 5] == '}'

internal fun decodeRawLiteral(value: String): String = buildString {
    var index = 0
    while (index < value.length) {
        if (value.isDollarLiteral(index)) { append('$'); index += 6 } else { append(value[index]); index++ }
    }
}

internal fun decodeLiteral(value: String): String = buildString {
    var index = 0
    while (index < value.length) {
        if (value.isDollarLiteral(index)) { append('$'); index += 6; continue }
        when (val c = value[index]) {
            '\\' -> when (val escaped = value.getOrNull(index + 1)) {
                null -> { append('\\'); index++ }
                'u' -> {
                    val digits = value.substring(index + 2, (index + 6).coerceAtMost(value.length))
                    if (digits.length == 4 && digits.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                        append(digits.toInt(16).toChar()); index += 6
                    } else { append('u'); index += 2 }
                }
                else -> { append(when (escaped) { 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; '\\' -> '\\'; '"' -> '"'; '\'' -> '\''; else -> escaped }); index += 2 }
            }
            else -> { append(c); index++ }
        }
    }
}

internal fun String.isQuotedOrInterpolated(): Boolean = trim().let {
    if (it.startsWith("\"\"\"")) it.length >= 6 && it.indexOf("\"\"\"", 3) == it.length - 3
    else it.length >= 2 && it.first() == '"' && closingQuote(it, 0) == it.lastIndex
}

/**
 * 따옴표로 감싼 문자열 리터럴을 값으로 푼다.
 * 리터럴이 아니거나 `$` 보간이 있으면 원문을 dynamic으로 돌려준다.
 */
internal fun literalOrDynamicChannel(expression: String): Pair<String, Boolean> {
    val raw = expression.trim()
    if (!raw.isQuotedOrInterpolated()) return raw to true
    val triple = raw.startsWith("\"\"\"") && raw.endsWith("\"\"\"")
    val body = if (triple) raw.substring(3, raw.length - 3) else raw.substring(1, raw.length - 1)
    return if (interpolationIndex(body, triple) >= 0) raw to true
    else (if (triple) decodeRawLiteral(body) else decodeLiteral(body)) to false
}

/**
 * [start]의 백틱에서 시작하는 Kotlin 백틱 이름(`` `isn't ready` ``)의 끝 다음 위치다. 백틱 이름은 식별자라 그 안의 `'`·`"`·`//`는
 * 인용이나 주석을 열지 않는다. 문자 리터럴로 읽으면 다음 `'`까지 파일이 문자열이 되어 뒤 선언·호출을 가린다. 이름은 줄을 넘지
 * 않으므로 닫히지 않으면 줄 끝에서 멈춘다. 이 뷰를 함께 쓰는 SQLDelight(`.sq`)의 백틱 식별자도 그 안의 `'`가 문자열을 열지 않는다.
 */
internal fun backtickNameEnd(source: String, start: Int): Int {
    var index = start + 1
    while (index < source.length && source[index] != '`' && source[index] != '\n') index++
    return if (index < source.length && source[index] == '`') index + 1 else index
}

/**
 * [start]의 `${`에서 시작하는 문자열 템플릿이 닫힌 다음 위치다. 닫히지 않으면 -1이다.
 *
 * 템플릿 안은 다시 코드라 문자열·문자 리터럴·백틱 이름·주석이 올 수 있고, 안쪽 문자열은 또 템플릿을 품는다. 그 따옴표와 중괄호를
 * 바깥 문자열의 것으로 세면 `"${list.joinToString(", ")}"`가 중간에서 끝나고 뒤 코드의 가림이 뒤집힌다. 재귀 대신 열린 중괄호와
 * 문자열을 한 목록에 쌓아 깊은 중첩도 호출 스택을 쓰지 않고 한 번에 읽는다. [kotlin]의 뜻은 [maskStringContents]와 같다.
 */
internal fun templateEnd(source: String, start: Int, kotlin: Boolean = true): Int {
    val open = ArrayDeque(listOf(BRACE))
    var index = start + 2
    while (index < source.length) {
        val c = source[index]
        val inner = open.last()
        when {
            inner != BRACE && source.startsWith("\${", index) -> { open.addLast(BRACE); index += 2 }
            inner == RAW_STRING -> when {
                c == '\\' && !kotlin -> index += 2
                source.startsWith(RAW_STRING, index) -> { open.removeLast(); index += 3 }
                else -> index++
            }
            inner == STRING -> when (c) {
                '\\' -> index += 2
                '\n' -> return -1
                else -> { if (c == '"') open.removeLast(); index++ }
            }
            c == '{' -> { open.addLast(BRACE); index++ }
            c == '}' -> { open.removeLast(); index++; if (open.isEmpty()) return index }
            source.startsWith(RAW_STRING, index) -> { open.addLast(RAW_STRING); index += 3 }
            c == '"' -> { open.addLast(STRING); index++ }
            c == '\'' -> index = characterLiteralEnd(source, index)
            c == '`' -> index = backtickNameEnd(source, index)
            source.startsWith("//", index) -> index = source.indexOf('\n', index).let { if (it < 0) source.length else it }
            source.startsWith("/*", index) -> index = blockCommentEnd(source, index, kotlin)
            else -> index++
        }
    }
    return -1
}

/**
 * [start]에서 여는 블록 주석의 끝 다음 위치다. 닫히지 않으면 원문 끝이다. Kotlin은 안쪽에서 여는 표시마다 닫는 표시를 하나씩 더
 * 요구하고([nested]), Java·Groovy는 처음 닫는 표시에서 끝난다.
 */
private fun blockCommentEnd(source: String, start: Int, nested: Boolean): Int {
    var depth = 1
    var index = start + 2
    while (index < source.length) when {
        source.startsWith("*/", index) -> { index += 2; if (--depth == 0) return index }
        nested && source.startsWith("/*", index) -> { depth++; index += 2 }
        else -> index++
    }
    return source.length
}

/** [start]의 `'`에서 시작하는 문자 리터럴의 끝 다음 위치다. 문자 하나로 닫히지 않으면 그 `'`만 건너뛴다. */
private fun characterLiteralEnd(source: String, start: Int): Int {
    // `'\uXXXX'`가 가장 길다. 이스케이프된 글자 자체는 닫는 따옴표로 보지 않는다.
    val closing = if (source.getOrNull(start + 1) == '\\') start + 3..start + 7 else start + 2..start + 2
    return closing.firstOrNull { source.getOrNull(it) == '\'' }?.let { it + 1 } ?: (start + 1)
}

private const val BRACE = "{"
private const val STRING = "\""
private const val RAW_STRING = "\"\"\""

// 문자열을 거스르지 않고 주석만 공백으로 지우는 전체 파일 뷰다 — channel과
// schema 스캐너가 같은 어휘 경계를 공유해 결과가 어긋나지 않게 한다. 백틱 이름은 [backtickNameEnd]로 건너뛴다.
// 매개변수의 뜻과 원문과 같은 줄바꿈 위치는 [maskStringContents]와 같다. 문자열 안의 템플릿은 그대로 옮긴다.
internal fun stripComments(source: String, templates: Boolean = true, kotlin: Boolean = templates, lineStrings: Boolean = false): String {
    val out = StringBuilder(source.length)
    var quote: Char? = null
    var rawQuote = false
    var escaped = false
    var templatesClose = templates
    var index = 0
    while (index < source.length) {
        if (templatesClose && !escaped && (rawQuote || quote == '"') && source.startsWith("\${", index)) {
            val end = templateEnd(source, index, kotlin)
            if (end >= 0) { out.append(source, index, end); index = end; continue }
            templatesClose = false
        }
        val c = source[index]
        val next = source.getOrNull(index + 1)
        if (rawQuote && !escaped && source.startsWith("\"\"\"", index)) {
            out.append("\"\"\""); rawQuote = false; index += 3; continue
        }
        if (rawQuote) { escaped = !escaped && !kotlin && c == '\\'; out.append(c); index++; continue }
        if (quote == null && source.startsWith("\"\"\"", index)) {
            out.append("\"\"\""); rawQuote = true; index += 3; continue
        }
        when {
            quote != null -> {
                out.append(c)
                when {
                    lineStrings && c == '\n' -> { quote = null; escaped = false }
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == quote -> quote = null
                }
                index++
            }
            c == '`' -> backtickNameEnd(source, index).let { end -> out.append(source, index, end); index = end }
            c == '"' || c == '\'' -> { quote = c; out.append(c); index++ }
            c == '/' && next == '*' -> {
                val end = blockCommentEnd(source, index, kotlin)
                while (index < end) out.append(blank(source[index++]))
            }
            c == '/' && next == '/' -> {
                while (index < source.length && source[index] != '\n') out.append(blank(source[index++]))
            }
            else -> { out.append(c); index++ }
        }
    }
    return out.toString()
}

/**
 * [from]부터 [until] 앞까지 코드 수준의 문자만 [visit]에 넘긴다. 문자열·문자 리터럴·백틱 이름의 내용은 넘기지 않고, 문자열 안의
 * `${ … }` 템플릿은 안의 따옴표·괄호·쉼표까지 통째로 문자열 내용이다([templateEnd]). 템플릿을 문자열의 끝으로 읽으면
 * `get("/users/${id.replace(")", "")}")`가 보간 안의 `)`에서 끝나고 `"${map["a,b"]}"`가 쉼표에서 갈린다.
 *
 * @param quoted 거짓이면 [source]가 이미 문자열 내용을 가린 뷰다([maskStringContents]). 따옴표를 다시 읽지 않고 백틱 이름만 건너뛴다
 * @param visit 거짓을 돌려주면 멈춘다
 */
private inline fun scanCode(source: String, from: Int, until: Int, quoted: Boolean, visit: (index: Int, character: Char) -> Boolean) {
    var quote: Char? = null
    var rawQuote = false
    var escaped = false
    var index = from
    while (index < until) {
        val c = source[index]
        if (rawQuote || quote == '"' && !escaped) {
            // 닫히지 않는 템플릿은 글자로 본다. Java의 `"${"`처럼 그 자체로 끝난 문자열이 뒤를 가리지 않는다.
            val end = if (source.startsWith("\${", index)) templateEnd(source, index) else -1
            if (end in (index + 1)..until) { index = end; continue }
        }
        if (rawQuote) {
            if (source.startsWith("\"\"\"", index)) { rawQuote = false; index += 3 } else index++
            continue
        }
        // 문자 리터럴 `'`도 인용이다 — `')'` 같은 리터럴이 괄호 균형을 깨지 않게 한다.
        if (quote != null) { when { escaped -> escaped = false; c == '\\' -> escaped = true; c == quote -> quote = null }; index++; continue }
        when {
            quoted && source.startsWith("\"\"\"", index) -> { rawQuote = true; index += 3; continue }
            quoted && (c == '"' || c == '\'') -> quote = c
            c == '`' -> { index = backtickNameEnd(source, index); continue }
            !visit(index, c) -> return
        }
        index++
    }
}

/**
 * `(` 위치부터 짝이 맞는 `)`의 위치를 돌려준다 — 닫히지 않으면 -1. `()`·`[]`·`{}`를 함께 세고 문자열과 그 안의 템플릿은 건너뛴다
 * ([scanCode]).
 */
internal fun balancedEnd(source: String, open: Int, endExclusive: Int = source.length): Int = balancedEnd(source, open, endExclusive, quoted = true)

/**
 * [file]의 `(` 위치부터 짝이 맞는 `)`의 위치다. 구조는 문자열을 가린 뷰([RouteSourceFile.masked])에서 센다 — 가린 뷰는 언어별
 * 문자열·템플릿 규칙을 이미 반영했고 원문과 위치가 같다.
 */
internal fun balancedEnd(file: RouteSourceFile, open: Int, endExclusive: Int = file.masked.length): Int =
    balancedEnd(file.masked, open, endExclusive, quoted = false)

private fun balancedEnd(source: String, open: Int, endExclusive: Int, quoted: Boolean): Int {
    if (open < 0 || source.getOrNull(open) != '(') return -1
    var depth = 0
    var close = -1
    scanCode(source, open, minOf(source.length, endExclusive), quoted) { index, c ->
        when (c) {
            '(', '[', '{' -> depth++
            // 다른 종류의 괄호가 호출을 닫으면 온전한 식이 아니다.
            ')', ']', '}' -> if (--depth == 0) { if (c == ')') close = index; return@scanCode false }
        }
        true
    }
    return close
}

/**
 * `(`와 `)` 사이를 최상위 쉼표로 나눈 인자 원문들이다. 괄호·대괄호·중괄호 안의 쉼표(다중 매개변수 람다 `{ a, b -> … }`, Java 배열
 * 초기화식 `new String[]{"a", "b"}`)와 문자열·템플릿 안의 쉼표는 인자를 가르지 않는다.
 */
internal fun callArguments(source: String, open: Int, end: Int): List<String> =
    argumentRanges(source, open, end, quoted = true).map { source.substring(it.first, it.second).trim() }

/** [file]의 호출 인자 원문들이다. 쉼표 위치는 문자열을 가린 뷰에서 찾고, 원문은 주석만 지운 뷰([RouteSourceFile.code])에서 자른다. */
internal fun callArguments(file: RouteSourceFile, open: Int, end: Int): List<String> =
    argumentRanges(file.masked, open, end, quoted = false).map { file.code.substring(it.first, it.second).trim() }

/**
 * Kotlin [file]의 `(`와 `)` 사이를 인자 단위로 나눈 가려진 원문들이다. [callArguments]가 가르는 자리에 더해 타입 인자 안의 쉼표도 인자를
 * 가르지 않는다 — `call("/path", mapOf<String, Int>())`의 인자와 `(path: String, options: Map<String, Int>)`의 매개변수는 둘이다. 인자
 * 수를 선언과 견주는 자리에서 쓴다. 타입 인자인지는 [RouteSourceFile.typeArgumentsOpen]이 본다.
 */
internal fun kotlinArguments(file: RouteSourceFile, open: Int, end: Int): List<String> =
    argumentRanges(file.masked, open, end, quoted = false, file::typeArgumentsOpen).map { file.masked.substring(it.first, it.second).trim() }

/**
 * [open]의 `(`와 [end] 사이에서 최상위 쉼표로 나뉘는 인자들의 범위다(시작, 끝 다음).
 *
 * @param typeArgumentsOpen `>`의 위치를 받아, 그것이 타입 인자 목록을 닫으면 짝이 되는 `<`의 위치를, 아니면 -1을 돌려준다. 그 사이의
 *   쉼표는 인자를 가르지 않는다
 */
private fun argumentRanges(
    source: String,
    open: Int,
    end: Int,
    quoted: Boolean,
    typeArgumentsOpen: ((close: Int) -> Int)? = null,
): List<Pair<Int, Int>> {
    if (end <= open + 1) return emptyList()
    val commas = mutableListOf<Int>()
    var depth = 0
    scanCode(source, open + 1, minOf(end, source.length), quoted) { index, c ->
        when (c) {
            '(', '[', '{' -> depth++
            ')', ']', '}' -> depth--
            ',' -> if (depth == 0) commas += index
            '>' -> if (depth == 0 && typeArgumentsOpen != null) {
                val start = typeArgumentsOpen(index)
                if (start > open) commas.removeAll { it > start }
            }
        }
        true
    }
    return (listOf(open) + commas).zip(commas + end) { before, after -> before + 1 to after }
}

/** `name = value` 형태의 명명 인자 값을 찾는다 — `name == value` 같은 비교 식은 인자가 아니므로 없으면 null. */
internal fun List<String>.firstNamed(name: String): String? = firstOrNull { argument ->
    argument.substringBefore('=', "").trim() == name &&
        !argument.substringAfter('=', "").startsWith('=')
}?.substringAfter('=', "")?.trim()

/**
 * 교환 문서의 `project` 값이다. isthmus는 문서마다 이 문자열이 같아야 조인하므로 모든 생산자가 이 규칙 하나를 쓴다.
 * 구분자를 `/`로 맞춘 canonical 절대경로다 — Windows의 `\`도 다른 문서와 같은 POSIX 형태가 된다.
 *
 * @param realRoot `toRealPath()`로 정규화한 프로젝트 루트다
 */
internal fun projectIdentity(realRoot: Path): String = realRoot.toString().replace('\\', '/')

/** source 오프셋을 프로젝트 상대 경로의 1기반 줄·UTF-8 바이트 열 위치로 변환한다. */
internal fun sourceLocation(path: String, source: String, offset: Int): BridgeLocation {
    val line = source.substring(0, offset.coerceIn(0, source.length)).count { it == '\n' } + 1
    val lineStart = source.lastIndexOf('\n', (offset - 1).coerceAtLeast(0)) + 1
    val column = source.substring(lineStart, offset.coerceIn(lineStart, source.length))
        .toByteArray(Charsets.UTF_8).size + 1
    return BridgeLocation(path, line, column)
}
