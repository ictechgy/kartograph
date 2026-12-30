package dev.kartograph.index

import dev.kartograph.core.BridgeFactsDocument
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.io.TempDir

/** `when (call.method)` 가지에서 인식한 조건은 사실이나 `unscanned-method-conditions:` 가운데 하나로 반드시 나온다. */
class MethodChannelWhenScannerTest {
    @TempDir
    lateinit var root: Path

    private fun scan(handler: String, prelude: String = ""): BridgeFactsDocument {
        val project = Files.createTempDirectory(root, "case")
        project.resolve("Plugin.kt").writeText(
            "$prelude\nclass Plugin {\n  fun attach(m: Any, handlers: Map<String, (Any) -> Unit>) {\n" +
                "    MethodChannel(m, \"c\").setMethodCallHandler $handler\n  }\n}\n",
        )
        return BridgeFactScanner(project).scan("2026-01-01T00:00:00Z")
    }

    private fun BridgeFactsDocument.methods() = facts.filter { it.kind == "method-handle" }.map { it.method }
    private fun BridgeFactsDocument.unscanned() = limitations.count { it.startsWith("unscanned-method-conditions: 1 ") }

    private fun branches(body: String) = "{ call, result ->\n when (call.method) {\n$body\n }\n }"

    private fun check(expected: List<String>, unscanned: Boolean, handler: String, prelude: String = "") {
        val document = scan(handler, prelude)
        assertEquals(expected, document.methods(), handler)
        assertEquals(if (unscanned) 1 else 0, document.unscanned(), handler + document.limitations)
    }

    @Test
    fun `every literal of a comma separated branch is a handled method`() {
        check(listOf("a", "b"), false, branches("\"a\", \"b\" -> result.success(1)"))
        check(listOf("a", "b", "c", "d"), false, branches("\"a\",\n \"b\"\n , \"c\" -> result.success(1)\n \"d\" -> { result.success(2) }"))
        check(listOf("a", "b", "c"), false, branches("\"a\" -> foo(\n  1, 2)\n \"b\", \"c\"\n -> result.success(1)\n else -> result.notImplemented()"))
        check(listOf("a", "b"), false, branches("\"a\" -> i++\n \"b\" -> result.success(1)"))
        check(listOf("raw"), false, branches("\"\"\"raw\"\"\" -> result.success(1)"))
    }

    @Test
    fun `conditions that are not one literal are counted instead of guessed`() {
        check(listOf("c"), true, branches("M -> result.success(1)\n \"c\" -> result.success(1)"), "const val M = \"constm\"")
        check(listOf("c"), true, branches("\"neg\" + \"x\" -> result.success(1)\n \"c\" -> result.success(1)"))
        check(listOf("c"), true, branches("\"c\" -> result.success(1)\n \"neg\" +\n \"x\" -> result.success(1)"))
        check(listOf("a", "c"), true, branches("\"a\", M -> result.success(1)\n \"c\" -> result.success(1)"))
        check(emptyList(), true, branches("\"x\${suffix}\" -> result.success(1)"))
        check(emptyList(), true, branches("in names -> result.success(1)"))
        check(emptyList(), true, branches("prefix plus \"x\" -> result.success(1)"))
    }

    @Test
    fun `a handler that reads the call without a readable condition is counted`() {
        check(emptyList(), true, "{ call, result -> val x = call.method\n when (x) { \"viaVar\" -> result.success(1) } }")
        check(emptyList(), true, "{ call, result -> when (val x = call.method) { \"bound\" -> result.success(1) } }")
        check(emptyList(), true, "{ call, result -> handlers[call.method]?.invoke(result) }")
        check(emptyList(), true, "{ call: MethodCall, result: Result -> route(call, result) }")
        check(listOf("a"), true, "{ call, result -> when (call.method) { \"a\" -> Unit }\n when (call.method.lowercase()) { \"b\" -> Unit } }")
    }

    @Test
    fun `fully read handlers keep no limitation`() {
        check(listOf("a", "b"), false, branches("\"a\" -> { when (kind) { \"nested\" -> Unit } }\n \"b\" -> items.map { x -> x }"))
        check(listOf("a", "b"), false, "{ call, result -> when (call.method) { \"a\" -> { result.success(1) } \"b\" -> result.success(2) else -> Unit } }")
        check(listOf("a", "b"), false, "{ call, result -> when (call.method) { \"a\" -> result.success(1) \"b\" -> result.success(2) } }")
        check(listOf("a", "b"), false, "{ call, result -> when (call.method) { \"a\" -> result.success(1); \"b\" -> result.success(2); } }")
        check(emptyList(), false, "{ _, result -> result.notImplemented() }")
        check(emptyList(), false, "{ call, result -> result.notImplemented() }")
        check(emptyList(), false, branches("else -> result.notImplemented()"))
        check(listOf("a"), false, branches("\"a\" -> when (call.argument<String>(\"type\")) { \"inner\" -> Unit\n else -> Unit }"))
    }

    @Test
    fun `nested handlers keep their own methods and locations point at the literal`() {
        val document = scan(
            "{ call, result ->\n when (call.method) {\n  \"open\" -> MethodChannel(m, \"inner\").setMethodCallHandler { c, r ->\n" +
                "   when (c.method) { \"x\", \"y\" -> Unit }\n  }\n  \"close\" -> Unit\n }\n }",
        )
        assertEquals(
            listOf("c" to "open", "inner" to "x", "inner" to "y", "c" to "close"),
            document.facts.filter { it.kind == "method-handle" }.map { it.channel to it.method },
        )
        assertEquals(0, document.unscanned())
        val second = document.facts.single { it.method == "y" }
        assertEquals(7 to 28, second.location.line to second.location.column)
    }

    @Test
    fun `branches over another object are not channel methods`() {
        check(listOf("open"), false, branches(
            "\"open\" -> {\n when (req?.method) {\n \"GET\", \"POST\" -> result.success(1)\n else -> result.success(0)\n }\n }\n else -> result.notImplemented()"))
        check(emptyList(), false, "{ call, result -> when (http.method) { \"GET\" -> x() } }")
        check(listOf("a"), false, "{ call, result ->\n val req = http.current()\n when (req.method) { \"GET\" -> x() }\n when (call.method) { \"a\" -> x() } }")
        check(emptyList(), false, "{ _, result -> when (request.method) { \"GET\" -> x() } }")
        // 대조: 매개변수 이름과 안전 호출은 결과를 바꾸지 않는다.
        check(listOf("a", "b"), false, "{ methodCall: MethodCall, r: Result -> when (methodCall?.method) { \"a\", \"b\" -> r.success(1) } }")
    }

    @Test
    fun `a receiver bound inside the handler is counted instead of trusted`() {
        check(emptyList(), true, "{ call, result -> val same = call\n when (same.method) { \"a\" -> x() } }")
        check(emptyList(), true, "{ call, result -> call.let { c -> when (c.method) { \"a\" -> x() } } }")
        check(emptyList(), true, "{ call, result -> requests.forEach { call -> when (call.method) { \"GET\" -> x() } } }")
        check(emptyList(), true, "{ call, result -> for (call in requests) { when (call.method) { \"GET\" -> x() } } }")
        // 가린 이름의 범위가 끝난 뒤에는 다시 호출 객체다.
        check(listOf("a"), false, "{ call, result -> requests.forEach { call -> log(call) }\n when (call.method) { \"a\" -> x() } }")
        check(listOf("a"), false, "{ call, result ->\n fun log(call: Any) { println(call) }\n when (call.method) { \"a\" -> x() } }")
    }

    @Test
    fun `allocation grows with the source and not with the square of the handlers`() {
        fun source(count: Int) = "class Plugin {\n  fun attach(m: Any) {\n" + (0 until count).joinToString("") {
            "    MethodChannel(m, \"c$it\").setMethodCallHandler { call, result -> when (call.method) { \"view\" -> result.success(1) } }\n"
        } + "  }\n}\n"
        fun allocated(count: Int): Long {
            val project = Files.createTempDirectory(root, "growth")
            project.resolve("Plugin.kt").writeText(source(count))
            val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
            val document = BridgeFactScanner(project).scan("2026-01-01T00:00:00Z")
            val used = threads.getThreadAllocatedBytes(Thread.currentThread().id) - before
            assertEquals(count, document.facts.count { it.kind == "method-handle" })
            return used
        }
        allocated(400)
        // 처리기 수가 4배면 할당도 4배 안팎이다. 처리기마다 파일 앞부분을 복사하던 때는 13배를 넘었다.
        val ratio = allocated(1_600).toDouble() / allocated(400)
        kotlin.test.assertTrue(ratio < 7, "allocation ratio $ratio")
    }
}
