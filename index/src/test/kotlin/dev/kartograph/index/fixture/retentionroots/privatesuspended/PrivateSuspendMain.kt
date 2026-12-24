package dev.kartograph.index.fixture.retentionroots.privatesuspended

/** 어댑터 class가 다른 class의 private 본문을 접근 메서드(`access$main`)로 부른다. */
private suspend fun main() {
    StartedFromPrivateSuspendMain()
}

class StartedFromPrivateSuspendMain
