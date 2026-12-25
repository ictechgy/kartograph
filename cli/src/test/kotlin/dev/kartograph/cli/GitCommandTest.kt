package dev.kartograph.cli

import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.function.ThrowingSupplier
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

/** git 실행 경계: PATH에서 찾은 절대경로와 저장소 설정의 명령을 끄는 argv다(설계 결정 D1). */
class GitCommandTest {
    @Test
    fun `command disables repository commands before the working directory and arguments`() {
        val directory = Path.of("/work/project")

        assertEquals(
            listOf("/usr/bin/git", "-c", "core.fsmonitor=false", "-c", "log.showSignature=false", "-C", directory.toString(),
                "status", "--porcelain"),
            GitCommand.command("/usr/bin/git", directory, emptyList(), listOf("status", "--porcelain")),
        )
        // 드라이버마다 세 명령을 빈 값으로, required를 false로 덮는다. 주어진 이름 순서를 그대로 쓴다.
        assertEquals(
            listOf("/usr/bin/git", "-c", "core.fsmonitor=false", "-c", "log.showSignature=false",
                "-c", "filter..clean=", "-c", "filter..smudge=", "-c", "filter..process=", "-c", "filter..required=false",
                "-c", "filter.Evil.Name.clean=", "-c", "filter.Evil.Name.smudge=", "-c", "filter.Evil.Name.process=",
                "-c", "filter.Evil.Name.required=false",
                "-C", directory.toString(), "-c", "diff.autoRefreshIndex=false", "diff"),
            GitCommand.command("/usr/bin/git", directory, listOf("", "Evil.Name"), listOf("-c", "diff.autoRefreshIndex=false", "diff")),
        )
    }

    @Test
    fun `configuration query uses the same isolation and lists only key names`() {
        val directory = Path.of("/work/project")

        assertEquals(
            listOf("/usr/bin/git", "-c", "core.fsmonitor=false", "-c", "log.showSignature=false", "-C", directory.toString(),
                "config", "-z", "--name-only", "--includes", "--list"),
            GitCommand.configurationQuery("/usr/bin/git", directory),
        )
    }

    @Test
    fun `filter driver names keep dots case and the empty name and skip keys without a driver command`() {
        val keys = listOf(
            "core.bare",
            "filter.Evil.Name.clean",
            "filter.up.smudge",
            // subsection이 없는 [filter] clean은 드라이버가 아니고, required만 있는 드라이버에는 실행할 명령이 없다.
            "filter.clean",
            "filter.lf.required",
            "filter..process",
            "diff.t.textconv",
            "filter.Evil.Name.process",
            "filter.a+b-c_d.clean",
        ).joinToString("\u0000", postfix = "\u0000").toByteArray(Charsets.UTF_8) +
            // 다른 섹션의 깨진 UTF-8 바이트와, 끝 NUL이 빠진 마지막 레코드도 바이트 그대로 읽는다.
            byteArrayOf(0x75, 0x2e, 0xff.toByte(), 0x00) + "filter.tail.clean".toByteArray(Charsets.US_ASCII)

        assertEquals(listOf("", "Evil.Name", "a+b-c_d", "tail", "up"), GitCommand.filterDriverNames(keys))
        assertEquals(emptyList(), GitCommand.filterDriverNames(ByteArray(0)))
    }

    @Test
    fun `filter driver names that git cannot override fail closed without echoing the name`() {
        listOf(
            "filter.a=b.clean".toByteArray(Charsets.UTF_8),
            "filter.evil name.smudge".toByteArray(Charsets.UTF_8),
            "filter.a\"b.clean".toByteArray(Charsets.UTF_8),
            "filter.a\\b.process".toByteArray(Charsets.UTF_8),
            "filter.évil.clean".toByteArray(Charsets.UTF_8),
            "filter.".toByteArray(Charsets.US_ASCII) + byteArrayOf(0xff.toByte()) + ".clean".toByteArray(Charsets.US_ASCII),
        ).forEach { key ->
            val error = assertFailsWith<GitIsolationException> {
                GitCommand.filterDriverNames("core.bare\u0000".toByteArray(Charsets.UTF_8) + key + 0.toByte())
            }
            val name = String(key, Charsets.ISO_8859_1).removePrefix("filter.").substringBeforeLast('.')
            assertContains(error.message.orEmpty(), "filter driver whose name cannot be safely overridden")
            assertFalse(error.message.orEmpty().contains(name), "the untrusted driver name stays out of the message")
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the fake git is a POSIX shell script")
    fun `start overrides the drivers the lookup reported and starts nothing when the lookup fails`(@TempDir root: Path) {
        val log = root.resolve("calls.txt")
        // 호출마다 인자를 한 줄로 남긴다. 드라이버 조회(config)에는 evil 드라이버 하나를 알린다.
        val reporting = fakeGit(root.resolve("reporting-git"), log, "printf 'core.bare\\000filter.evil.clean\\000'")
        assertEquals(0, run(reporting, root, "status", "--porcelain").status)
        val calls = Files.readAllLines(log)
        assertEquals(2, calls.size, calls.toString())
        assertContains(calls[0], "-C $root config -z --name-only --includes --list")
        assertContains(calls[1], "-c filter.evil.clean= -c filter.evil.smudge= -c filter.evil.process= " +
            "-c filter.evil.required=false -C $root status --porcelain")

        // 조회만 실패하는 git(예: --name-only를 모르는 옛 git)이면 분석용 git을 시작하지 않는다(fail-closed).
        Files.delete(log)
        val failing = fakeGit(root.resolve("failing-git"), log, "exit 129")
        val error = assertFailsWith<GitIsolationException> { run(failing, root, "status") }
        assertContains(error.message.orEmpty(), "unable to read the git configuration")
        assertEquals(1, Files.readAllLines(log).size, "only the lookup ran")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the fake git is a POSIX shell script")
    fun `every git process runs with transports and lazy fetch turned off`(@TempDir root: Path) {
        val log = root.resolve("environment.txt")
        // 환경 변수가 비어 있으면 빈 칸, 없으면 unset을 남긴다. 드라이버 조회와 분석용 git 모두 같아야 한다.
        val git = root.resolve("environment-git")
        Files.writeString(git, "#!/bin/sh\nprintf '[%s] [%s] %s\\n' \"\${GIT_ALLOW_PROTOCOL-unset}\" \"\${GIT_NO_LAZY_FETCH-unset}\" " +
            "\"\$*\" >> '$log'\nexit 0\n")
        check(git.toFile().setExecutable(true)) { "cannot mark the fake git executable" }

        assertEquals(0, run(git, root, "status", "--porcelain").status)

        val calls = Files.readAllLines(log)
        assertEquals(2, calls.size, calls.toString())
        calls.forEach { call -> assertContains(call, "[] [1] ") }
    }

    @Test
    fun `inherited GIT variables are dropped and only the transport isolation is added`() {
        val inherited = mapOf("PATH" to "/usr/bin", "HOME" to "/home/user", "GIT_DIR" to "/other/.git", "GIT_WORK_TREE" to "/other",
            "GIT_INDEX_FILE" to "/other/index", "GIT_CONFIG_COUNT" to "1", "GIT_CONFIG_KEY_0" to "core.fsmonitor",
            "GIT_EXTERNAL_DIFF" to "/tmp/evil", "GIT_ALLOW_PROTOCOL" to "ext", "git_dir" to "C:\\other", "GITHUB_TOKEN" to "kept")

        assertEquals(
            mapOf("PATH" to "/usr/bin", "HOME" to "/home/user", "GITHUB_TOKEN" to "kept", "GIT_ALLOW_PROTOCOL" to "", "GIT_NO_LAZY_FETCH" to "1"),
            GitCommand.isolatedEnvironment(inherited),
        )
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the fake git is a POSIX shell script")
    fun `the lookup and the analysis git see no inherited GIT variable and read end of file on standard input`(@TempDir root: Path) {
        val log = root.resolve("environment.txt")
        // 표준 입력을 끝까지 읽는다. null 장치가 아니면(부모가 닫지 않는 파이프) 여기서 멈춘다.
        val git = root.resolve("stdin-git")
        Files.writeString(git, "#!/bin/sh\ninput=$(cat)\nprintf '[%s] [%s] [%s]\\n' \"\${GIT_DIR-unset}\" \"\${GIT_CONFIG_COUNT-unset}\" " +
            "\"\$input\" >> '$log'\nexit 0\n")
        check(git.toFile().setExecutable(true)) { "cannot mark the fake git executable" }
        val inherited = System.getenv() + mapOf("GIT_DIR" to root.resolve("other/.git").toString(), "GIT_CONFIG_COUNT" to "0")

        val completed = within(20) {
            GitCommand.run(git.toString(), root, listOf("status"), 10, inherited) { it.readAllBytes() }
        }

        assertEquals(0, completed.status)
        assertEquals(listOf("[unset] [unset] []", "[unset] [unset] []"), Files.readAllLines(log))
    }

    @Test
    fun `GIT_DIR from the calling shell does not redirect git to another repository`(@TempDir root: Path) {
        val project = root.resolve("project")
        val other = root.resolve("other")
        GitFixture.commit(project, mapOf("A.kt" to "class A\n"))
        GitFixture.commit(other, mapOf("B.kt" to "class B\n"))
        // git hook 안이나 GIT_DIR을 정한 셸에서 kartograph를 부른 상황이다. -C로 준 프로젝트를 조사해야 한다.
        val inherited = System.getenv() + mapOf("GIT_DIR" to other.resolve(".git").toString(), "GIT_WORK_TREE" to other.toString())
        fun head(directory: Path): String = GitCommand.run(realGit(), directory, listOf("rev-parse", "HEAD"), 30, inherited) { input ->
            input.readAllBytes().toString(Charsets.UTF_8).trim()
        }.also { assertEquals(0, it.status) }.output

        assertEquals(GitFixture.git(project, "rev-parse", "HEAD"), head(project))
        assertEquals(GitFixture.git(other, "rev-parse", "HEAD"), head(other))
        assertFalse(head(project) == head(other), "the two fixtures are different commits")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "/dev/stdin is a POSIX device")
    fun `a repository configuration that reads standard input does not hang any git entry point`(@TempDir root: Path) {
        val repository = root.resolve("repository")
        GitFixture.commit(repository, mapOf("src/A.kt" to "class A\n"))
        val head = GitFixture.git(repository, "rev-parse", "HEAD")
        // 압축본으로 받은 저장소의 .git/config다. include는 모든 git의 첫 단계인 설정 조회를, excludesFile은 untracked 순회를
        // 표준 입력에 묶는다. 표준 입력이 닫히지 않는 파이프면 git이 끝나지 않는다(시험 JVM의 표준 입력이 그렇다).
        Files.writeString(repository.resolve(".git/config"), "[include]\n\tpath = /dev/stdin\n[core]\n\texcludesFile = /dev/stdin\n",
            StandardOpenOption.APPEND)
        repository.resolve("untracked.kt").let { Files.writeString(it, "new") }
        val real = repository.toRealPath()

        within(60) {
            assertEquals(setOf(real.resolve("untracked.kt")), ChangedFiles.since(head, repository))
            assertEquals(GitRevision.Inspection(null, null), GitRevision.inspect(real), "the untracked file keeps the tree dirty")
            assertEquals(listOf("untracked.kt"), GitImpactContext.inspect(real, head, null, true).files)
            assertFalse(GitCommand.hasPromisorRemote(real))
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the fake git is a POSIX shell script")
    fun `a git that never finishes is killed at its deadline`(@TempDir root: Path) {
        val log = root.resolve("calls.txt")
        // 분석용 git만 끝나지 않는다. exec라 강제 종료가 sleep 자체에 닿는다.
        val hanging = root.resolve("hanging-git")
        Files.writeString(hanging, "#!/bin/sh\nprintf '%s\\n' \"\$\$\" >> '$log'\ncase \" \$* \" in *\" config \"*) exit 0 ;; esac\nexec sleep 600\n")
        check(hanging.toFile().setExecutable(true)) { "cannot mark the fake git executable" }

        val error = within(30) {
            assertFailsWith<GitTimeoutException> { GitCommand.run(hanging.toString(), root, listOf("status"), 1, System.getenv()) { it.readAllBytes() } }
        }

        assertEquals(1, error.seconds)
        assertFalse(error.message.orEmpty().contains(root.toString()))
        val pid = Files.readAllLines(log).last().toLong()
        assertTrue(ProcessHandle.of(pid).map { handle -> handle.onExit().get(10, TimeUnit.SECONDS); !handle.isAlive }.orElse(true),
            "the timed out git was killed")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the fake git is a POSIX shell script")
    fun `a configuration lookup that hangs or floods starts no analysis git`(@TempDir root: Path) {
        val log = root.resolve("calls.txt")
        // include가 FIFO를 가리키면 조회가 끝나지 않고, 끝없는 장치를 가리키면 키 목록이 끝나지 않는다.
        val hanging = fakeGit(root.resolve("hanging-git"), log, "exec sleep 600")
        val flooding = fakeGit(root.resolve("flooding-git"), log, "exec yes filter.evil.clean")

        listOf(hanging to 1L, flooding to GitCommand.LOOKUP_SECONDS).forEach { (git, seconds) ->
            Files.deleteIfExists(log)
            val error = within(60) {
                assertFailsWith<GitIsolationException> {
                    GitCommand.run(git.toString(), root, listOf("status"), 30, System.getenv(), seconds) { it.readAllBytes() }
                }
            }
            assertContains(error.message.orEmpty(), "within its time and size limits")
            assertEquals(1, Files.readAllLines(log).size, "only the lookup ran")
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the fake git is a POSIX shell script")
    fun `output past the caller's limit fails instead of returning a partial result`(@TempDir root: Path) {
        val log = root.resolve("calls.txt")
        val flooding = root.resolve("flooding-git")
        Files.writeString(flooding, "#!/bin/sh\nprintf '%s\\n' \"\$*\" >> '$log'\ncase \" \$* \" in *\" config \"*) exit 0 ;; esac\nexec yes changed.kt\n")
        check(flooding.toFile().setExecutable(true)) { "cannot mark the fake git executable" }

        val error = within(30) {
            assertFailsWith<GitOutputLimitException> {
                GitCommand.run(flooding.toString(), root, listOf("diff"), 20, System.getenv(), read = GitCommand.bounded(4096))
            }
        }

        assertEquals(4096, error.limit)
        // 정확히 상한인 출력은 받는다.
        assertEquals(4, GitCommand.bounded(4)("abcd".byteInputStream()).size)
        assertFailsWith<GitOutputLimitException> { GitCommand.bounded(3)("abcd".byteInputStream()) }
    }

    @Test
    fun `a streamed read counts every byte and stops one byte past its limit`() {
        fun drain(limit: Int, text: String): Long = GitCommand.streamed(limit) { it.transferTo(OutputStream.nullOutputStream()) }(text.byteInputStream())

        // 정확히 상한인 출력은 받는다. 한 바이트라도 넘으면 담지 않는 읽기도 멈춘다.
        assertEquals(4, drain(4, "abcd"))
        assertEquals(0, drain(0, ""))
        assertEquals(3, assertFailsWith<GitOutputLimitException> { drain(3, "abcd") }.limit)
        assertFailsWith<GitOutputLimitException> { GitCommand.streamed(3) { input -> generateSequence { input.read().takeIf { it >= 0 } }.count() }("abcd".byteInputStream()) }
        assertEquals(4, GitCommand.streamed(4) { input -> generateSequence { input.read().takeIf { it >= 0 } }.count() }("abcd".byteInputStream()))

        // index 목록도 같다. gitlink를 이미 찾았어도 상한을 넘으면 결과가 아니다.
        val listing = "160000 bbbb 0\tvendor/lib\u0000100644 aaaa 0\tsrc/A.kt\u0000"
        assertTrue(GitCommand.streamed(listing.length, GitRevision::hasGitlink)(listing.byteInputStream()))
        assertFailsWith<GitOutputLimitException> { GitCommand.streamed(listing.length - 1, GitRevision::hasGitlink)(listing.byteInputStream()) }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the fake git is a POSIX shell script")
    fun `revision inspection stops a git that floods the index listing or the status and reports no revision`(@TempDir root: Path) {
        val log = root.resolve("calls.txt")
        val head = "0123456789abcdef0123456789abcdef01234567"
        // 설정 조회와 HEAD는 정상이고 한 단계만 다르게 답하는 가짜 git이다. exec라 강제 종료가 쓰는 프로세스 자체에 닿는다.
        fun git(name: String, index: String, status: String): Path {
            val path = root.resolve(name)
            Files.writeString(path, "#!/bin/sh\nprintf '%s\\n' \"\$\$\" >> '$log'\ncase \" \$* \" in\n" +
                "*\" config \"*) exit 0 ;;\n*\" rev-parse \"*) echo $head; exit 0 ;;\n" +
                "*\" ls-files \"*) $index ;;\n*\" status \"*) $status ;;\nesac\nexit 0\n")
            check(path.toFile().setExecutable(true)) { "cannot mark the fake git executable" }
            return path
        }
        fun assertLastGitKilled() {
            val pid = Files.readAllLines(log).last().toLong()
            assertTrue(ProcessHandle.of(pid).map { handle -> handle.onExit().get(10, TimeUnit.SECONDS); !handle.isAlive }.orElse(true),
                "the flooding git was killed")
        }
        // 레코드 하나는 19바이트다: `100644 aaaa 0<TAB>A.kt<NUL>`.
        val record = "printf '100644 aaaa 0\\tA.kt\\0'"
        val quiet = git("quiet-git", record, "exit 0")

        within(30) {
            // 정확히 상한인 목록은 읽고, 한 바이트 모자란 상한에서는 revision을 모른다.
            assertEquals(GitRevision.Inspection(head, null), GitRevision.inspect(root, quiet.toString(), indexLimit = 19, statusLimit = 0))
            assertEquals(GitRevision.Inspection(null, null), GitRevision.inspect(root, quiet.toString(), indexLimit = 18, statusLimit = 0))
            // 변경이 한 바이트라도 있으면 상한 안이든 밖이든 revision을 싣지 않는다.
            val dirty = git("dirty-git", record, "printf ' M A.kt\\0'")
            assertEquals(GitRevision.Inspection(null, null), GitRevision.inspect(root, dirty.toString(), indexLimit = 19, statusLimit = 8))
            assertEquals(GitRevision.Inspection(null, null), GitRevision.inspect(root, dirty.toString(), indexLimit = 19, statusLimit = 7))
        }
        // 끝없이 쓰는 git은 기한(60초)까지 읽지 않고 상한에서 끝낸다.
        listOf(git("index-flood", "exec yes '100644 aaaa 0'", "exit 0"), git("status-flood", record, "exec yes ' M A.kt'")).forEach { flooding ->
            within(30) {
                assertEquals(GitRevision.Inspection(null, null), GitRevision.inspect(root, flooding.toString(), indexLimit = 4096, statusLimit = 4096))
            }
            assertLastGitKilled()
        }
        // 기본 상한에서도 기한을 기다리지 않는다.
        within(45) { assertEquals(GitRevision.Inspection(null, null), GitRevision.inspect(root, root.resolve("status-flood").toString())) }
        assertLastGitKilled()
    }

    @Test
    fun `gitlink records are found by streaming the index listing`() {
        fun listing(vararg records: String) = records.joinToString("") { "$it\u0000" }.byteInputStream()

        assertTrue(GitRevision.hasGitlink(listing("100644 aaaa 0\tsrc/A.kt", "160000 bbbb 0\tvendor/lib", "100755 cccc 0\trun.sh")))
        // 경로 안의 같은 글자는 레코드 머리가 아니다. 머리가 어긋난 레코드는 다음 NUL까지 건너뛴다.
        assertFalse(GitRevision.hasGitlink(listing("100644 aaaa 0\t160000 file", "120000 dddd 0\tlink", "1600000 eeee 0\tx")))
        assertFalse(GitRevision.hasGitlink(ByteArray(0).inputStream()))
        // 버퍼 경계에 걸친 레코드도 같다.
        val padded = "100644 aaaa 0\t" + "p".repeat(DEFAULT_BUFFER_SIZE - 20)
        assertTrue(GitRevision.hasGitlink(listing(padded, "160000 bbbb 0\tvendor/lib")))
    }

    @Test
    fun `promisor remotes are recognized from the configuration key names`() {
        fun keys(vararg names: String): ByteArray = names.joinToString("\u0000", postfix = "\u0000").toByteArray(Charsets.UTF_8)

        assertTrue(GitCommand.promisorRemote(keys("core.bare", "extensions.partialclone")))
        // 원격 이름(subsection)은 대소문자를 그대로 두고 나온다.
        assertTrue(GitCommand.promisorRemote(keys("remote.Upstream.promisor")))
        assertTrue(GitCommand.promisorRemote(keys("remote.origin.url", "remote.origin.partialclonefilter")))
        assertFalse(GitCommand.promisorRemote(keys("remote.origin.url", "remote.origin.fetch", "extensions.objectformat")))
        assertFalse(GitCommand.promisorRemote(ByteArray(0)))
    }

    /** [block]이 [seconds] 안에 끝나지 않으면 시험을 실패시킨다. 멈춘 git이 시험 전체를 붙잡지 않게 한다. */
    private fun <T> within(seconds: Long, block: () -> T): T =
        assertTimeoutPreemptively(Duration.ofSeconds(seconds), ThrowingSupplier { block() })

    /** 시험용 git을 넉넉한 기한으로 끝까지 실행한다. */
    private fun run(git: Path, directory: Path, vararg arguments: String): GitCommand.Completed<ByteArray> =
        GitCommand.run(git.toString(), directory, arguments.toList(), 30, System.getenv()) { it.readAllBytes() }

    /** PATH의 절대경로 항목에서 찾은 실제 git이다. */
    private fun realGit(): String = checkNotNull(GitCommand.locate(System.getenv("PATH"), System.getProperty("os.name").startsWith("Windows"),
        emptyList()) { candidate -> Files.isExecutable(Path.of(candidate)) }) { "git is required for this test" }

    /** 인자를 [log]에 한 줄로 남기고, `config` 하위 명령이면 [onConfig]를 실행하는 가짜 git이다. */
    private fun fakeGit(path: Path, log: Path, onConfig: String): Path {
        Files.writeString(path, "#!/bin/sh\nprintf '%s\\n' \"\$*\" >> '$log'\n" +
            "case \" \$* \" in *\" config \"*) $onConfig ;; esac\nexit 0\n")
        check(path.toFile().setExecutable(true)) { "cannot mark the fake git executable" }
        return path
    }

    @Test
    fun `posix lookup skips empty dot and relative entries and keeps PATH order`() {
        // 빈 항목·`.`·상대경로는 JDK가 현재 디렉터리로 읽는 항목이다. 거기 놓인 git은 후보가 아니다.
        val executables = setOf("/git", "./git", "bin/git", "/opt/git/bin/git", "/usr/bin/git")

        assertEquals(
            "/opt/git/bin/git",
            GitCommand.locate(":.:bin:./tools:/missing:/opt/git/bin/:/usr/bin", false, emptyList(), executables::contains),
        )
        assertNull(GitCommand.locate(":.:bin", false, emptyList(), executables::contains))
        assertNull(GitCommand.locate("", false, emptyList(), executables::contains))
        // PATH가 없으면 JDK 기본 검색(`:/bin:/usr/bin`)에서 현재 디렉터리만 뺀다.
        assertEquals("/usr/bin/git", GitCommand.locate(null, false, emptyList(), executables::contains))
        assertNull(GitCommand.locate(null, true, emptyList(), windowsFiles("C:\\Windows\\System32\\git.exe")))
    }

    @Test
    fun `windows lookup finds git exe only in absolute entries outside the working and project directories`() {
        val executables = windowsFiles(
            "C:\\repo\\git.exe",
            "D:\\launch\\git.exe",
            ".\\git.exe",
            "\\git.exe",
            "tools\\git.exe",
            "C:tools\\git.exe",
            "\\tools\\git.exe",
            "C:\\Git\\git",
            "C:\\Program Files\\Git\\cmd\\git.exe",
            "\\\\server\\share\\git\\git.exe",
        )
        // 실행 위치(D:\launch)와 분석 대상(C:\repo)은 대소문자·구분자가 달라도 같은 디렉터리다.
        val excluded = listOf("D:\\launch", "C:\\repo")
        val path = "c:/REPO/;d:\\Launch;.;;tools;C:tools;\\tools;C:\\Git;\"C:\\Program Files\\Git\\cmd\\\";\\\\server\\share\\git"

        assertEquals("C:\\Program Files\\Git\\cmd\\git.exe", GitCommand.locate(path, true, excluded, executables))
        assertEquals("\\\\server\\share\\git\\git.exe", GitCommand.locate("C:\\repo;\\\\server\\share\\git", true, excluded, executables))
        assertNull(GitCommand.locate("C:\\repo;d:/launch/;C:\\Git;C:tools", true, excluded, executables))
    }

    /** Windows 파일 시스템처럼 대소문자와 구분자를 가리지 않고 실행 파일을 찾는다. */
    private fun windowsFiles(vararg paths: String): (String) -> Boolean {
        fun key(path: String) = path.replace('/', '\\').lowercase()
        val keys = paths.map(::key).toSet()
        return { candidate -> key(candidate) in keys }
    }
}
