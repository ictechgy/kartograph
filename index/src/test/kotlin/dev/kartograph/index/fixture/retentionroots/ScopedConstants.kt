package dev.kartograph.index.fixture.retentionroots

// 같은 파일의 class만 값으로 가져갈 수 있는 상수다. bytecode에는 사용처가 남지 않는다.
private const val FILE_SCOPED_LIMIT = 41

class FileScopedConstantReader {
    fun limit(): Int = FILE_SCOPED_LIMIT + 1
}
