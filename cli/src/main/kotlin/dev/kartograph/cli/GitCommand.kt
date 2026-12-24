package dev.kartograph.cli

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * CLI가 git을 실행하는 공용 경계다. [GitRevision]·[ChangedFiles]·[GitImpactContext]가 쓴다.
 *
 * 분석 대상 checkout은 출처를 모르는 압축본일 수 있다. 그래서 그 checkout의 설정이 고른 명령을 실행하지 않는다(설계 결정 D1).
 * - 실행 파일 이름만 넘기면 Windows CreateProcess는 PATH보다 현재 디렉터리를 먼저 찾고, POSIX의 JDK는 빈 PATH 항목을
 *   현재 디렉터리로 읽는다. 그래서 PATH의 절대경로 항목에서 직접 찾은 절대경로만 실행한다.
 * - 저장소 config의 `core.fsmonitor` 명령(status·diff·ls-files가 index를 읽을 때)과 `log.showSignature`가 부르는 서명
 *   확인 명령은 명령줄 `-c`로 끈다. 명령줄 `-c`가 저장소 config보다 우선한다.
 * - filter 드라이버(clean·smudge·process)는 git이 작업 트리 파일의 내용을 다시 읽을 때 실행된다. git을 시작할 때마다
 *   바로 앞에서 설정된 드라이버 이름을 읽기 전용으로 다시 모아, 이름마다 세 명령을 빈 값으로, `required`를 false로
 *   덮는다. git은 빈 명령을 실행하지 않는다. `.gitattributes`와 `.git/info/attributes` 어느 쪽이 드라이버를 골라도
 *   막힌다(`--attr-source`는 `.git/info/attributes`를 막지 못한다).
 * - 이름을 덮을 수 없거나 조회가 실패하면 git을 시작하지 않는다(fail-closed, [GitIsolationException]).
 * - partial clone(promisor 원격)이 빠진 객체를 받는 lazy fetch는 저장소 config의 원격 전송 설정(`remote.<이름>.uploadpack`,
 *   `core.sshCommand`, `credential.helper`, `ext::` 원격 등)이 고른 명령을 실행한다. 그래서 모든 git(조회 포함)을 어떤 전송도
 *   허용하지 않고 lazy fetch도 끈 환경([TRANSPORT_ISOLATION])으로 시작한다. 빠진 객체가 필요한 git은 실패해 호출자의 기존
 *   실패 경로를 탄다. 호출자는 [hasPromisorRemote]로 그 실패가 partial clone 때문일 수 있음을 알린다.
 * - 저장소 config는 git이 읽을 파일도 고른다(`include.path`, `core.excludesFile`, `core.attributesFile`). 그 경로가
 *   `/dev/stdin`이면 git은 표준 입력이 닫힐 때까지 기다린다. 그래서 모든 git의 표준 입력을 null 장치에 묶고, 조회를 포함한
 *   모든 실행에 기한을 둔다([run]). 기한이 지나면 강제로 끝낸다. 출력 크기는 호출자의 [run] 읽기 함수가 제한한다.
 * - 물려받은 `GIT_*` 환경 변수는 모두 지운다([isolatedEnvironment]). `GIT_DIR`·`GIT_WORK_TREE`·`GIT_INDEX_FILE`이 남으면
 *   `-C`로 준 프로젝트가 아닌 저장소를 조사하고, `GIT_CONFIG_*`·`GIT_EXTERNAL_DIFF`는 설정과 명령을 주입한다.
 *
 * textconv·외부 diff·작업 트리 diff의 index 자동 갱신·서브모듈은 하위 명령마다 옵션이 달라 호출자가 붙인다.
 * 그 밖의 설정은 범위(시스템·사용자 전역·저장소)와 상관없이 따른다.
 */
internal object GitCommand {
    /**
     * git 한 번의 종료 코드와 [run]의 읽기 함수가 돌려준 값이다.
     *
     * @property status git의 종료 코드. 0이 아닌 값을 실패로 볼지는 호출자가 정한다
     * @property output 표준 출력을 읽은 결과
     */
    class Completed<T>(val status: Int, val output: T)

    /**
     * [workingDirectory]에서 git을 끝까지 실행한다. PATH에서 찾은 git으로 아래 [run]을 부른다.
     *
     * @throws GitIsolationException filter 드라이버 이름을 조회하지 못했거나 덮을 수 없는 이름이 있을 때. 분석용 git을 시작하지 않았다
     * @throws GitTimeoutException 분석용 git이 [seconds] 안에 끝나지 않았을 때. git은 강제로 끝냈다
     * @throws InterruptedIOException 기다리다 중단됐을 때. 스레드의 중단 표시는 다시 세워 둔다
     * @throws IOException PATH에서 git을 찾지 못했거나 시작하지 못했을 때. 호출자는 기존의 "git 사용 불가" 경로를 탄다
     */
    fun <T> run(workingDirectory: Path, arguments: List<String>, seconds: Long, read: (InputStream) -> T): Completed<T> =
        run(executable(workingDirectory), workingDirectory, arguments, seconds, System.getenv(), LOOKUP_SECONDS, read)

    /**
     * [workingDirectory]의 git 설정에 promisor 원격(partial clone)이 있는지다.
     *
     * 분석용 git이 실패했을 때 그 실패가 막아 둔 lazy fetch 때문일 수 있는지 알리려고 호출자가 실패 뒤에만 부른다. 같은 격리로
     * 설정 키 이름만 다시 읽는다. 이 값은 안내 문구만 고르고 막는 일은 [TRANSPORT_ISOLATION]이 맡으므로, 읽지 못하면 false다.
     */
    fun hasPromisorRemote(workingDirectory: Path): Boolean = try {
        promisorRemote(configurationKeys(executable(workingDirectory), workingDirectory, System.getenv(), LOOKUP_SECONDS))
    } catch (_: IOException) {
        // git을 찾지 못했거나 조회가 실패·중단됐다. 호출자는 원래 실패를 partial clone 안내 없이 그대로 알린다.
        false
    }

    /**
     * `git config -z --name-only --list` 출력에 promisor 원격을 만드는 키가 있는지다. git(promisor-remote.c)은
     * `extensions.partialClone`, `remote.<이름>.promisor`, `remote.<이름>.partialCloneFilter`가 있는 원격을 promisor로 쓴다.
     * 키의 section·변수 이름은 소문자로 나온다. 값은 보지 않는다. 거짓 양성(`promisor = false`)은 안내 문구만 바꾼다.
     */
    fun promisorRemote(configurationKeys: ByteArray): Boolean =
        String(configurationKeys, Charsets.ISO_8859_1).split('\u0000').any { key ->
            key == "extensions.partialclone" ||
                key.startsWith("remote.") && (key.endsWith(".promisor") || key.endsWith(".partialclonefilter"))
        }

    /** PATH의 절대경로 항목에서 찾은 git이다. */
    private fun executable(workingDirectory: Path): String {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val excluded = if (windows) excludedDirectories(workingDirectory) else emptyList()
        return locate(System.getenv("PATH"), windows, excluded, ::isExecutableFile)
            ?: throw IOException("git is not in an absolute PATH entry")
    }

    /**
     * 찾아 둔 [executable]로 filter 드라이버 이름을 조회한 뒤 그 드라이버를 덮은 git을 끝까지 실행한다. 조회와 실행이 같은
     * 실행 파일·설정·디렉터리·환경을 쓴다. stderr는 버린다. 저장소 밖 경로 같은 원시 git 메시지를 사용자 출력에 섞지 않기
     * 위해서다. 조회만 실패하는 git(예: 옛 git)과 물려받은 환경을 시험이 넘길 수 있게 PATH 탐색·환경 읽기와 나눴다.
     *
     * 조회는 [LOOKUP_SECONDS]·[LOOKUP_BYTES], 분석용 git은 [seconds] 안에 끝나야 한다(두 기한은 따로 센다). [read]는 표준
     * 출력을 다른 스레드에서 읽는다. [read]가 던진 예외는 그대로 올라오고(크기 제한 등), 그때 git은 강제로 끝낸다.
     *
     * @param inherited 물려받은 환경. [isolatedEnvironment]를 지나 자식 git에 넘어간다
     * @param lookupSeconds 조회의 기한. 시험이 짧게 줄 수 있게 열어 뒀다
     * @throws GitIsolationException 조회가 실패했거나 제한을 넘었거나 덮을 수 없는 이름이 있을 때. 분석용 git을 시작하지 않았다
     * @throws GitTimeoutException 분석용 git이 [seconds] 안에 끝나지 않았을 때
     * @throws InterruptedIOException 기다리다 중단됐을 때
     * @throws IOException git을 시작하지 못했을 때
     */
    fun <T> run(
        executable: String,
        workingDirectory: Path,
        arguments: List<String>,
        seconds: Long,
        inherited: Map<String, String>,
        lookupSeconds: Long = LOOKUP_SECONDS,
        read: (InputStream) -> T,
    ): Completed<T> {
        val filterDrivers = filterDriverNames(configurationKeys(executable, workingDirectory, inherited, lookupSeconds))
        return await(launch(command(executable, workingDirectory, filterDrivers, arguments), inherited), seconds, read)
    }

    /**
     * 표준 출력을 [limit] 바이트까지만 담는 [run]의 읽기 함수다. 넘으면 [GitOutputLimitException]을 던져 git을 끝내게 한다.
     * 한 바이트 더 읽어 정확히 [limit]인 출력과 넘은 출력을 가른다.
     */
    fun bounded(limit: Int): (InputStream) -> ByteArray = { input ->
        input.readNBytes(limit + 1).also { bytes -> if (bytes.size > limit) throw GitOutputLimitException(limit) }
    }

    /**
     * 표준 출력을 담지 않고 흘려 읽는 [run]의 읽기 함수다. [read]가 읽은 누적 바이트가 [limit]을 넘는 순간
     * [GitOutputLimitException]을 던져 git을 끝내게 한다. 정확히 [limit] 바이트인 출력은 받는다. 메모리를 쓰지 않는 읽기에도 상한을
     * 두는 까닭은, 신뢰하지 않는 저장소가 끝없는 출력을 만들 때 기한이 될 때까지 읽지 않기 위해서다.
     */
    fun <T> streamed(limit: Int, read: (InputStream) -> T): (InputStream) -> T = { input -> read(CappedInputStream(input, limit)) }

    /** 읽은 바이트를 세다가 [limit]을 넘으면 [GitOutputLimitException]을 던지는 스트림이다. 닫기는 [source]를 연 쪽이 한다. */
    private class CappedInputStream(private val source: InputStream, private val limit: Int) : InputStream() {
        private var consumed = 0L

        override fun read(): Int = source.read().also { if (it >= 0) count(1) }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = source.read(buffer, offset, length).also { if (it > 0) count(it) }

        private fun count(bytes: Int) {
            consumed += bytes
            if (consumed > limit) throw GitOutputLimitException(limit)
        }
    }

    /**
     * 자식 git에 넘길 환경이다. 물려받은 `GIT_*`를 모두 지우고 [TRANSPORT_ISOLATION]만 둔다. Windows의 환경 이름은
     * 대소문자를 가리지 않으므로 접두사도 가리지 않고 지운다. `PATH`·`HOME`·로캘 같은 나머지는 그대로다(사용자·시스템 설정은 따른다).
     */
    fun isolatedEnvironment(inherited: Map<String, String>): Map<String, String> =
        inherited.filterKeys { name -> !name.startsWith("GIT_", ignoreCase = true) } + TRANSPORT_ISOLATION

    /**
     * 실행할 argv다. 공통 설정과 드라이버 무력화가 `-C`보다 앞에 온다. [arguments]는 `-c` 같은 전역 옵션으로 시작해도 된다.
     *
     * @param filterDrivers 덮을 드라이버 이름([filterDriverNames]의 결과). 이름마다 clean·smudge·process를 빈 값으로,
     *   required를 false로 둔다. 주어진 순서를 그대로 쓴다
     */
    fun command(executable: String, workingDirectory: Path, filterDrivers: List<String>, arguments: List<String>): List<String> =
        listOf(executable) + ISOLATION + filterDrivers.flatMap(::neutralizingOptions) + listOf("-C", workingDirectory.toString()) + arguments

    /**
     * 설정된 filter 드라이버 이름을 읽는 읽기 전용 조회 argv다. 분석용 git과 같은 실행 파일·공통 설정·디렉터리를 써서
     * 그 git이 읽을 설정(include 포함)을 그대로 본다. `--get-regexp`를 쓰지 않는다. UTF-8 로캘의 git은 정규식 `.`이
     * 깨진 UTF-8 바이트와 맞지 않아 그런 이름의 드라이버를 결과에서 빼지만, 속성은 바이트로 대조해 그 드라이버를 실행한다.
     */
    fun configurationQuery(executable: String, workingDirectory: Path): List<String> =
        command(executable, workingDirectory, emptyList(), listOf("config", "-z", "--name-only", "--includes", "--list"))

    /**
     * `git config -z --name-only --list` 출력에서 명령을 가진 filter 드라이버 이름을 모은다.
     *
     * 레코드는 `key\0`이고 section·변수 이름은 소문자로, subsection은 원래 대소문자로 나온다. `filter.`과 마지막 `.` 사이
     * 전체(점·빈 문자열 포함)가 이름이고 변수가 clean·smudge·process인 것만 모은다. 바이트를 ISO-8859-1로 1:1 보존해
     * 읽어 이름의 경계와 허용 목록 판정을 원래 바이트에서 한다. 비ASCII 바이트가 든 이름은 허용 목록에서 거부된다.
     *
     * @return 정렬·중복 제거한 이름. argv를 결정적으로 만든다
     * @throws GitIsolationException [OVERRIDABLE_DRIVER_NAME] 밖의 이름이 있을 때. 메시지에 이름 원문을 싣지 않는다
     */
    fun filterDriverNames(configurationKeys: ByteArray): List<String> =
        String(configurationKeys, Charsets.ISO_8859_1).split('\u0000').mapNotNull(::filterDriverName).onEach { name ->
            if (!OVERRIDABLE_DRIVER_NAME.matches(name)) throw GitIsolationException(UNOVERRIDABLE_DRIVER)
        }.distinct().sorted()

    /** `filter.<이름>.<명령 키>`의 이름이다. subsection이 없는 `filter.clean`이나 다른 키는 드라이버 명령이 아니다. */
    private fun filterDriverName(key: String): String? {
        if (!key.startsWith(FILTER_SECTION)) return null
        val rest = key.substring(FILTER_SECTION.length)
        val dot = rest.lastIndexOf('.')
        return if (dot >= 0 && rest.substring(dot + 1) in DRIVER_COMMANDS) rest.substring(0, dot) else null
    }

    /** 드라이버 하나를 덮는 `-c` 목록이다. 빈 명령은 실행되지 않고 required=false라 그 파일에서 git이 실패하지도 않는다. */
    private fun neutralizingOptions(name: String): List<String> =
        DRIVER_COMMANDS.flatMap { command -> listOf("-c", "$FILTER_SECTION$name.$command=") } +
            listOf("-c", "$FILTER_SECTION$name.required=false")

    /**
     * [configurationQuery]를 실행해 출력 바이트를 돌려준다. 종료 코드 0만 성공이다(`--list`의 실패는 128이다).
     *
     * 설정 파일은 신뢰하지 않는 입력이라 조회도 [seconds](기본 [LOOKUP_SECONDS])와 [LOOKUP_BYTES] 안에서만 읽는다. include가 FIFO나 끝없는
     * 장치를 가리켜 조회가 끝나지 않거나 키 목록이 지나치게 크면 드라이버를 다 알 수 없으므로 git을 시작하지 않는다(fail-closed).
     */
    private fun configurationKeys(executable: String, workingDirectory: Path, inherited: Map<String, String>, seconds: Long): ByteArray {
        val lookup = try {
            await(launch(configurationQuery(executable, workingDirectory), inherited), seconds, bounded(LOOKUP_BYTES))
        } catch (_: GitTimeoutException) {
            throw GitIsolationException(UNBOUNDED_CONFIGURATION)
        } catch (_: GitOutputLimitException) {
            throw GitIsolationException(UNBOUNDED_CONFIGURATION)
        }
        if (lookup.status != 0) throw GitIsolationException(UNREADABLE_CONFIGURATION)
        return lookup.output
    }

    /**
     * 시작한 [process]의 표준 출력을 [read]로 읽고 [seconds] 안의 종료를 확인한다. 어떤 경로로 나가든 살아 있는 git은 강제로
     * 끝낸다. [read]가 크기 제한으로 멈추면 git은 막힌 파이프에 쓰다 멈추므로, 종료 코드보다 원인인 읽기 예외를 먼저 올린다.
     */
    private fun <T> await(process: Process, seconds: Long, read: (InputStream) -> T): Completed<T> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        val output = CompletableFuture.supplyAsync { process.inputStream.use(read) }
        try {
            val value = try {
                output.get(seconds, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                throw GitTimeoutException(seconds)
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
            if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) throw GitTimeoutException(seconds)
            return Completed(process.exitValue(), value)
        } catch (interruption: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("git was interrupted").apply { initCause(interruption) }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            output.cancel(true)
        }
    }

    /**
     * git을 시작한다. 표준 입력은 null 장치라 설정이 `/dev/stdin`을 읽게 해도 곧바로 EOF를 받고, 부모(MCP 서버 등)의 표준
     * 입력을 가져가지도 않는다. 환경은 [isolatedEnvironment]로 통째로 바꾼다.
     */
    private fun launch(argv: List<String>, inherited: Map<String, String>): Process = ProcessBuilder(argv)
        .redirectInput(ProcessBuilder.Redirect.from(NULL_DEVICE))
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .apply { environment().apply { clear(); putAll(isolatedEnvironment(inherited)) } }.start()

    /** 읽으면 곧바로 EOF인 장치다(POSIX `/dev/null`, Windows `NUL`). */
    private val NULL_DEVICE = File(if (System.getProperty("os.name").startsWith("Windows")) "NUL" else "/dev/null")

    /** 설정 키 이름 조회의 기한(초)이다. 정상 저장소에서는 수십 ms에 끝난다. */
    const val LOOKUP_SECONDS = 30L

    /** 설정 키 이름 조회 출력의 상한이다. 키 이름만 나오므로 정상 설정은 수 KiB다. */
    const val LOOKUP_BYTES = 4 * 1024 * 1024

    /** 모든 git 호출(드라이버 조회 포함)이 `-C` 앞에 두는 설정이다. fsmonitor 훅과 log 계열의 서명 확인 명령을 끈다. */
    private val ISOLATION = listOf("-c", "core.fsmonitor=false", "-c", "log.showSignature=false")

    /**
     * 모든 git 호출(드라이버 조회 포함)의 환경이다. partial clone의 lazy fetch가 저장소 config의 원격 전송 명령을 실행하지 않게 한다.
     * - `GIT_ALLOW_PROTOCOL`(빈 목록): 어떤 전송 프로토콜도 허용하지 않는다. 저장소 config의 `protocol.<이름>.allow`보다 우선하고
     *   git 2.6.1부터 읽는다. 명령줄 `-c protocol.allow=never`는 저장소의 프로토콜별 설정을 이기지 못해 쓰지 않는다.
     * - `GIT_NO_LAZY_FETCH=1`: lazy fetch 자체를 띄우지 않는다(git 2.44+). 옛 git은 무시하지만 위 변수가 그 fetch의 전송을 막는다.
     * 분석용 git은 원격에 접속할 일이 없으므로 정상 입력의 결과는 같다.
     */
    private val TRANSPORT_ISOLATION = mapOf("GIT_ALLOW_PROTOCOL" to "", "GIT_NO_LAZY_FETCH" to "1")

    private const val FILTER_SECTION = "filter."

    /** git이 작업 트리 파일을 읽고 쓸 때 실행하는 드라이버 명령 키다. */
    private val DRIVER_COMMANDS = listOf("clean", "smudge", "process")

    /**
     * `-c`로 넘겨도 그대로 같은 이름이 되는 드라이버 이름이다. 빈 이름(`[filter ""]`)도 실제로 실행되는 드라이버라 허용한다.
     * 이 밖은 거부한다. `=`는 git이 `-c` 값을 나누는 자리라 덮을 수 없고, 비ASCII는 POSIX JDK가 argv를
     * `sun.jnu.encoding`으로 바꿔 C 로캘에서 `?`가 되며, 공백·따옴표·역슬래시는 Windows 인자 인용 규칙을 탄다.
     */
    private val OVERRIDABLE_DRIVER_NAME = Regex("[A-Za-z0-9._+-]*")

    private const val UNREADABLE_CONFIGURATION =
        "unable to read the git configuration to disable its filter drivers; verify the repository config"

    private const val UNBOUNDED_CONFIGURATION =
        "unable to read the git configuration within its time and size limits, so its filter drivers cannot be disabled; " +
            "verify the repository config and its includes"

    private const val UNOVERRIDABLE_DRIVER =
        "git configuration defines a filter driver whose name cannot be safely overridden; rename or remove that driver"

    /**
     * PATH에서 git 실행 파일의 절대경로를 찾는다. 셸처럼 앞 항목이 이긴다.
     *
     * 빈 항목·`.`·상대경로는 현재 디렉터리 기준이라 건너뛴다. Windows는 `git.exe`를 찾고, 절대경로로 적힌 항목이라도
     * 실행 위치와 분석 대상 디렉터리는 건너뛴다(대소문자와 구분자 차이는 무시한다). OS와 파일 검사를 주입받는 순수
     * 함수라 Windows 규칙도 다른 OS에서 시험할 수 있다.
     *
     * @param pathVariable PATH 값. 없으면 POSIX는 JDK 기본값(`:/bin:/usr/bin`)에서 현재 디렉터리를 뺀 `/bin:/usr/bin`을 쓰고
     *   Windows는 찾지 못한다
     * @param windows Windows 규칙(`;` 구분자, `git.exe`, 디렉터리 제외)을 쓸지
     * @param excludedDirectories Windows에서 건너뛸 디렉터리
     * @param isExecutableFile 후보 경로가 실행할 수 있는 일반 파일인지
     * @return 찾은 git의 절대경로. 없으면 null이다
     */
    fun locate(pathVariable: String?, windows: Boolean, excludedDirectories: List<String>, isExecutableFile: (String) -> Boolean): String? {
        val excluded = excludedDirectories.map(::windowsKey).toSet()
        return (pathVariable ?: if (windows) "" else "/bin:/usr/bin").split(if (windows) ';' else ':')
            .map { entry -> if (windows) entry.trim().removeSurrounding("\"") else entry }
            .filter { entry -> if (windows) WINDOWS_ABSOLUTE.containsMatchIn(entry) && windowsKey(entry) !in excluded else entry.startsWith('/') }
            .map { directory -> if (windows) directory.trimEnd('/', '\\') + "\\git.exe" else directory.trimEnd('/') + "/git" }
            .firstOrNull(isExecutableFile)
    }

    /** 드라이브 절대경로(`C:\`, `C:/`)나 UNC 경로(`\\server\share`)다. `C:dir`·`\dir`는 현재 위치 기준이라 제외한다. */
    private val WINDOWS_ABSOLUTE = Regex("^(?:[A-Za-z]:[\\\\/]|[\\\\/]{2}[^\\\\/])")

    /** Windows 경로 비교 키다. 파일 시스템처럼 대소문자와 구분자, 끝 구분자 차이를 무시한다. */
    private fun windowsKey(path: String): String = path.replace('/', '\\').trimEnd('\\').lowercase(Locale.ROOT)

    /** Windows가 건너뛸 디렉터리다. 실행 위치와 분석 대상의 절대경로·실제 경로를 모두 담는다. */
    private fun excludedDirectories(workingDirectory: Path): List<String> {
        val absolute = workingDirectory.toAbsolutePath().normalize()
        val real = try {
            absolute.toRealPath()
        } catch (_: IOException) {
            // 없는 디렉터리면 git -C가 같은 이유로 실패하므로 주어진 절대경로만 제외한다.
            absolute
        }
        return listOf(Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize(), absolute, real).map(Path::toString)
    }

    /** PATH 후보가 실행할 수 있는 일반 파일인지다. 경로로 읽을 수 없는 PATH 항목에는 git이 있을 수 없다. */
    private fun isExecutableFile(candidate: String): Boolean = try {
        Path.of(candidate).let { Files.isRegularFile(it) && Files.isExecutable(it) }
    } catch (_: InvalidPathException) {
        false
    }
}

/**
 * git 설정이 정한 filter 명령을 막을 수 없어 git을 시작하지 않았다는 오류다(fail-closed).
 *
 * [IOException]이라 호출자의 "git을 쓸 수 없음" 경로를 그대로 탄다. 메시지에 드라이버 이름 원문을 싣지 않는다. 신뢰하지
 * 않는 설정 값이고 제어 문자가 섞일 수 있다.
 */
internal class GitIsolationException(message: String) : IOException(message)

/** 분석용 git이 기한 안에 끝나지 않아 강제로 끝냈다는 오류다. 메시지에 경로나 git 출력을 싣지 않는다. */
internal class GitTimeoutException(val seconds: Long) : IOException("git did not finish within $seconds seconds")

/** git의 표준 출력이 호출자가 정한 상한을 넘었다는 오류다. 일부만 읽은 결과를 정상으로 쓰지 않게 한다. */
internal class GitOutputLimitException(val limit: Int) : IOException("git output exceeds $limit bytes")
