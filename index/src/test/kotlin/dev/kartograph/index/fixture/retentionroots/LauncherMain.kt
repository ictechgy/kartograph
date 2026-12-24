package dev.kartograph.index.fixture.retentionroots

/** launcher `main`에서만 닿는 타입과 아무도 부르지 않는 타입을 한 파일에 둔다. */
fun main() {
    StartedFromMain().run()
}

fun neverCalledFromMain() {
    OnlyFromUnusedFunction()
}

class StartedFromMain {
    fun run() = Unit
}

class OnlyFromUnusedFunction
