package dev.kartograph.index.fixture.retentionroots.suspended

/** compiler가 `main(String[])` 연결 메서드를 만들고 그 메서드가 이 본문을 부른다. */
suspend fun main() {
    StartedFromSuspendMain().run()
}

/** 이름만 같은 overload다. launcher도 연결 메서드도 부르지 않는다. */
fun main(code: Int): Int {
    OnlyFromOverload()
    return code
}

class StartedFromSuspendMain {
    fun run() = Unit
}

class OnlyFromOverload
