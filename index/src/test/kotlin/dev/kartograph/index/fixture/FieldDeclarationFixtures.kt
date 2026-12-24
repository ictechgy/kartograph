@file:Suppress("unused", "UNUSED_PARAMETER", "EnumEntryName")

package dev.kartograph.index.fixture

annotation class FieldMark(val text: String = "", val flags: IntArray = [])

annotation class FieldTypeMark<T>

enum class PlainEntriesFixture { ALPHA, BETA }

enum class RichEntriesFixture(
    val code: Int,
    private val render: (Int) -> String = { value -> val shown = value + 1; shown.toString() },
) {
    @FieldMark("GHOST, OTHER;", flags = [1, 2])
    FIRST(1),
    @Deprecated("x") @FieldTypeMark<Map<String, Int>> SECOND(2, { it.toString() }) {
        val nested = 3
        override fun describe(): String = "$nested, GHOST;"
    },
    /* GHOST, */ @[FieldMark FieldTypeMark<Int>] THIRD(maxOf(3, 4)),
    `in`(5),
    ;

    val shown: Int = code * 2

    open fun describe(): String = render(shown)

    companion object {
        const val FIRST_CODE = 1
        private val byCode = entries.associateBy { it.code }
        fun find(code: Int): RichEntriesFixture? = byCode[code]
    }
}

class CompanionFieldsFixture {
    val limit = 1

    companion object {
        val limit = 2
        const val MAX = 3
        @JvmField val shared: Any = Any()
        private var counter = 0
        val INSTANCE = CompanionFieldsFixture()
        fun next(): Int { val local = ++counter; return local }
    }
}

class NamedCompanionFixture {
    private companion object Defaults {
        const val TIMEOUT = 30
        val names = listOf("a")
    }

    object Sibling {
        const val TIMEOUT = 60
    }

    fun use(): Int = TIMEOUT + names.size
}

interface InterfaceCompanionFixture {
    companion object {
        const val PATH = "/v1"
        val loaded = listOf(PATH)
    }
}

class HeaderPropertiesFixture<T : (Int) -> Unit> @FieldMark("(val ghost: Int", flags = [1]) internal constructor(
    val callback: (first: Int, second: String) -> Unit = { first, _ -> val inner = first; println(inner) },
    @field:FieldMark(")") private var token: Char = ')',
    plain: Int = maxOf(1, 2),
    vararg val rest: T,
) : Comparable<Int> by 1 {
    val inner = plain

    fun read(): Char = token

    class Nested(val inner: Int, val outerToken: String = "val fake: Int")
}

@JvmInline value class InlineHeaderFixture(val raw: String)

/** 동반 객체 이름과 같은 property다. field가 없는 getter라 JVM에는 compiler가 만든 `Factory` 참조 field만 있다. */
class TrickyNamedFixture {
    companion object Factory {
        val Factory: Int get() = 1
    }
}

class TrickyUnnamedFixture {
    companion object {
        val Companion: String get() = "x"
    }
}

/** 동반 객체가 아닌 중첩 타입과 이름이 같은 property는 사용자가 선언한 field다. */
class NestedNameFixture {
    class Factory

    companion object {
        val Factory: NestedNameFixture.Factory = NestedNameFixture.Factory()
    }
}
