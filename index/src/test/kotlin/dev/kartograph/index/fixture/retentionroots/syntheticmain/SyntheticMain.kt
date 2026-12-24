package dev.kartograph.index.fixture.retentionroots.syntheticmain

/** launcher가 부르는 `main(String[])` 자체가 synthetic이고 본문도 그 안에 있다. */
@JvmSynthetic
fun main(args: Array<String>) {
    StartedFromSyntheticMain(args.size)
}

class StartedFromSyntheticMain(val count: Int)
