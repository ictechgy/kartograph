package dev.kartograph.index.fixture.retentionroots.mixedmain

/** 인자를 받는 suspend `main`이 함께 있으면 compiler의 연결 메서드는 이 본문을 부르지 않는다. */
fun main() {
    OnlyFromUnselectedMain()
}

/** 연결 메서드가 compiler가 만든 어댑터 class를 거쳐 이 본문을 시작한다. */
suspend fun main(args: Array<String>) {
    StartedFromSelectedMain(args.size)
}

class OnlyFromUnselectedMain

class StartedFromSelectedMain(val count: Int)
