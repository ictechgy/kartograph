package dev.kartograph.export

import dev.kartograph.analysis.LanguageTraversalResult
import dev.kartograph.analysis.TraversalDirection
import dev.kartograph.analysis.TraversalReached
import dev.kartograph.analysis.TraversalRoot
import dev.kartograph.core.GraphNode
import dev.kartograph.core.SourceLocation

/**
 * `reach`·`impact`의 `--format agent` 압축 텍스트를 만든다. `language-traversal` 문서와 같은 순회 결과에서 에이전트가 읽을
 * 양만 남긴다: 심볼마다 한 줄이고, 상한 밖의 심볼과 한계 문구는 개수로 밝힌다. isthmus 교환 형식이 아니다.
 */
public object AgentTraversalRenderer {
    /** 심볼 줄 상한이다. */
    public const val MAX_SYMBOLS: Int = 20

    /** 소스 미리보기의 글자 수 상한이다. */
    public const val MAX_PREVIEW_LENGTH: Int = 72

    /** 머리 줄의 root와 `not-found:` 줄에 이름으로 적는 수다. */
    private const val MAX_ROOTS: Int = 2

    /** 생략한 내용을 모두 싣는 형식이다. `reach`는 json을 받지 않고 `impact`의 json은 다른 문서라 이 형식을 안내한다. */
    private const val FULL_FORMAT: String = "--format language-traversal"

    /**
     * @param sourceLine 위치의 소스 한 줄을 읽는다. 읽을 수 없으면 null이고 미리보기를 생략한다. 표시할 심볼에만 부른다
     */
    public fun render(result: LanguageTraversalResult, sourceLine: (SourceLocation) -> String? = { null }): String = buildList {
        add(header(result))
        result.reached.take(MAX_SYMBOLS).forEach { add(reached(it, sourceLine)) }
        val omitted = result.reached.size - MAX_SYMBOLS
        if (omitted > 0) add("  ... +$omitted more (re-run with $FULL_FORMAT for full list)")
        val missing = result.roots.filter { it.node == null }.map { it.id }
        if (missing.isNotEmpty()) add("not-found: ${capped(missing)}")
        val limitations = LanguageTraversalCodec.limitations(result).size
        if (limitations > 0) add("unknown: $limitations repo-wide limitation(s) (see $FULL_FORMAT)")
    }.joinToString("") { singleLine(it) + "\n" }

    /** 도달 수는 표시한 줄이 아니라 순회 전체의 수다. 순회가 잘렸으면 전체로 읽지 않도록 이유를 붙인다. */
    private fun header(result: LanguageTraversalResult): String {
        val label = if (result.direction == TraversalDirection.DEPENDENTS) "IMPACT" else "REACH"
        val reasons = LanguageTraversalCodec.truncationReasons(result)
        return "[$label] ${capped(result.roots.map(::root))} | reached:${result.reached.size} | depth:${result.reached.maxOfOrNull { it.depth } ?: 0}" +
            if (reasons.isEmpty()) "" else " | truncated:${reasons.joinToString(",")}"
    }

    private fun root(root: TraversalRoot): String {
        val node = root.node ?: return "${root.id} (not-found)"
        return shortName(node) + (LanguageTraversalCodec.location(node)?.let { " (${place(it)})" } ?: "")
    }

    /** 위치를 모르면 다시 물을 수 있게 그 자리에 USR을 적는다. */
    private fun reached(row: TraversalReached, sourceLine: (SourceLocation) -> String?): String {
        val location = LanguageTraversalCodec.location(row.node)
        val preview = location?.takeIf { it.line != null }?.let(sourceLine)?.let(::preview).orEmpty()
        return "  d${row.depth} ${location?.let(::place) ?: row.node.id.value} ${shortName(row.node)} [${row.evidence.name.lowercase()}]" +
            if (preview.isEmpty()) "" else " | $preview"
    }

    private fun place(location: SourceLocation): String = location.path + (location.line?.let { ":$it" } ?: "")

    /** package를 뺀 `Owner.member`나 `Owner`다. package는 경로가 이미 보인다. */
    private fun shortName(node: GraphNode): String {
        val owner = node.id.value.substringAfter(':').substringBefore('#').substringAfterLast('/')
        return owner + if ('#' in node.id.value) ".${node.name}" else ""
    }

    private fun preview(line: String): String {
        val text = singleLine(line).trim().replace(Regex("\\s+"), " ").take(MAX_PREVIEW_LENGTH)
        return (if (text.lastOrNull()?.isHighSurrogate() == true) text.dropLast(1) else text).trimEnd()
    }

    private fun capped(items: List<String>): String =
        items.take(MAX_ROOTS).joinToString(", ") + if (items.size > MAX_ROOTS) " +${items.size - MAX_ROOTS}" else ""

    /** 소스와 snapshot의 제어 문자가 줄을 나누거나 터미널 제어열이 되지 않게 한다. */
    private fun singleLine(text: String): String =
        text.map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }.joinToString("")
}
