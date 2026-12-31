"""실제 release workflow shell을 job별로 실행해 외부 쓰기 전 실패 경계를, job·step 구조로 권한·비밀·캐시 경계를 확인한다.

coverage·verify job은 같은 source의 전체 테스트와 fixture·산출물을 비밀·쓰기 토큰·environment 없이 각각 검증한다.
publish는 둘의 성공을 요구하고 verify의 해시 목록을 자기 재빌드와 다시 대조한 뒤에만 tag·release·Portal에 쓴다.
각 job은 checkout과 GITHUB_ENV를 공유하지 않으므로 테스트도 job마다 새로 둔다.
release-readiness의 증거 step도 실제 shell로 실행해, 공용 배포물 스크립트가 없는 이전 target에서도 gate 전에 멈추지 않는지 본다.
"""

import fnmatch
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

REPOSITORY = Path(__file__).resolve().parents[2]
WORKFLOW = REPOSITORY / ".github/workflows/release.yml"
WORKFLOWS = WORKFLOW.parent
# publish job이 배포물을 다시 빌드하고 해시를 계산할 때 실행하는 저장소 스크립트다. 테스트도 실제 파일을 실행한다.
RELEASE_SCRIPTS = ("Scripts/release-artifacts.sh", "Scripts/prepare-release-metadata.py")
SOURCE = "1" * 40
OTHER = "2" * 40
TAG = "v1.2.3"
ADMIT = "Validate manual source input"
RESOLVE = "Resolve release source"
READINESS = "Verify release artifacts without publishing"
RECORD = "Record verified release artifact hashes"
REBUILD = "Rebuild release artifacts"
MATCH = "Match rebuilt artifacts to the verified hashes"
ENSURE = "Ensure the exact release tag after verification"
CREATE = "Create GitHub release"
PUBLISH = "Publish Gradle plugin"
# 공통 ReleaseRun harness가 실행하는 verify step이다. collector 인자 경계는 별도 shell 검사로 확인하며,
# 나머지 verify step은 실제 Gradle·Android SDK가 필요해 구조로만 확인한다.
VERIFY_BLOCKS = (ADMIT, RESOLVE, READINESS, RECORD)
COVERAGE_BLOCKS = (ADMIT, RESOLVE, "Test and verify coverage")
# publish job의 run step 전체다. 테스트는 publish job의 run step을 빠짐없이 실행한다.
PUBLISH_BLOCKS = (ADMIT, RESOLVE, REBUILD, MATCH, ENSURE, CREATE, PUBLISH)
WRITE_BOUNDARIES = (ENSURE, CREATE, PUBLISH)
# 두 job이 대조한 배포물 바이트를 남기는 upload step이다. publish job의 것은 실패했을 때만 돈다.
EVIDENCE = "Preserve release readiness evidence"
REBUILT_EVIDENCE = "Preserve rebuilt release artifacts after a failure"
DISPATCH_ONLY = "github.event_name == 'workflow_dispatch'"
# Scripts/release-artifacts.sh가 해시 목록을 내는 순서다. POM은 해시로만 대조하고 release asset으로 올리지 않는다.
ARTIFACTS = (
    "cli/build/distributions/kartograph-1.2.3.zip",
    "cli/build/distributions/kartograph-1.2.3.tar",
    "gradle-plugin/build/libs/kartograph-gradle-plugin-1.2.3.jar",
    "compiler-collectors/build/distributions/kartograph-compiler-collectors-1.2.3.zip",
    "gradle-plugin/build/publications/pluginMaven/pom-default.xml",
    "build/release/kartograph-1.2.3.cdx.json",
    "build/release/kartograph-gradle-plugin-1.2.3.cdx.json",
    "build/release/SHA256SUMS",
)
UPLOADS = tuple(path for path in ARTIFACTS if not path.endswith(".xml"))
PLUGIN_JAR = ARTIFACTS[2]
# harness가 흉내 내는 job·run step 키다. 다른 키(예: continue-on-error, working-directory)는 실행 의미가 달라 멈춘다.
JOB_KEYS = {"runs-on", "timeout-minutes", "permissions", "environment", "needs", "outputs", "steps"}
RUN_STEP_KEYS = {"name", "id", "if", "shell", "env", "with", "run"}
READINESS_WORKFLOW = WORKFLOWS / "release-readiness.yml"
READINESS_ADMIT = "Require a full commit SHA"
READINESS_SOURCE = "Verify and record the requested source"
# release-readiness가 gate 증거로 해시하는 스크립트다. 앞의 둘은 이 workflow가 생길 때부터 있었고, 공용 배포물 스크립트는
# 그 도입 뒤의 target에만 있다. 그 전 target의 readiness는 배포물 빌드를 스스로 정의한다.
READINESS_GATES = ("Scripts/verify-release-readiness.sh", "Scripts/verify-analysis-smoke-gate.py")
SHARED_GATE = RELEASE_SCRIPTS[0]
# source 기록 step이 묻는 git 질의만 답하고, 다른 인자는 실패한다.
READINESS_GIT = r"""#!/bin/sh
if [ "$*" = "rev-parse HEAD" ]; then
  echo "$MOCK_HEAD"
elif [ "$*" = "rev-parse HEAD HEAD^{tree}" ]; then
  printf '%s\n%s\n' "$MOCK_HEAD" "$MOCK_TREE"
else
  exit 1
fi
"""

# 실제 네트워크·빌드·게시 명령 대신 job별 인자와 상태 전이를 기록하며, 모르는 명령은 실패한다.
# 호출마다 새 Python 프로세스가 뜨므로 빌드·게시 경로에서만 쓰는 모듈은 그때 import한다.
MOCK = r'''
import json
import os
from pathlib import Path
import sys

state_path = Path(os.environ["MOCK_STATE"])
state = json.loads(state_path.read_text())
command = Path(sys.argv[0]).name
args = sys.argv[1:]
job = os.environ["MOCK_JOB"]
workspace = Path.cwd()
with Path(os.environ["MOCK_LOG"]).open("a") as log:
    log.write(json.dumps({"job": job, "argv": [command, *args]}) + "\n")

def save():
    state_path.write_text(json.dumps(state))

def fail():
    sys.exit(1)

def digest(name):
    import hashlib
    return hashlib.sha256((workspace / name).read_bytes()).hexdigest()

def produce(*names):
    # 같은 source의 빌드는 job이 달라도 같은 바이트를 낸다. rebuild_drift는 지정한 job의 배포물 하나만 바꾼다.
    for name in names:
        path = workspace / name
        path.parent.mkdir(parents=True, exist_ok=True)
        drift = "drifted\n" if state.get("rebuild_drift") == [job, name] else ""
        path.write_text("artifact " + name + "\n" + drift)

if command == "git":
    if args == ["rev-parse", "HEAD"]:
        print(state["head"])
    elif args == ["rev-parse", "FETCH_HEAD^{commit}"]:
        print(state["fetched"])
    elif args[:1] == ["ls-remote"]:
        ref = args[-1]
        if state.get("lookup_failure") == ref:
            fail()
        if ref == "refs/heads/main":
            if state["main"] is None:
                sys.exit(2)
            print(state["main"] + "\t" + ref)
        elif ref == "refs/tags/v1.2.3":
            if state["tag"] is not None:
                print(state.get("tag_object", state["tag"]) + "\t" + ref)
        else:
            fail()
    elif args == ["fetch", "--no-tags", "--depth=1", "origin", "refs/tags/v1.2.3"]:
        if state.get("fetch_failure") or state["tag"] is None:
            fail()
        state["fetched"] = state["tag"]
        save()
    else:
        fail()
elif command == "gh":
    if args[:4] == ["api", "--method", "POST", "repos/example/project/git/refs"]:
        if state.get("create_tag_failure") or state["tag"] is not None:
            fail()
        if args[4:] != ["-f", "ref=refs/tags/v1.2.3", "-f", "sha=" + state["head"]]:
            fail()
        state["tag"] = state["head"]
        save()
    elif args[:3] == ["release", "create", "v1.2.3"]:
        if state.get("release_exists") or state.get("create_release_failure") or "--verify-tag" not in args:
            fail()
        state["release_exists"] = True
        save()
    elif args[:3] == ["release", "upload", "v1.2.3"]:
        if state.get("upload_failure") or "--clobber" in args or not all((workspace / name).is_file() for name in args[3:]):
            fail()
        state["uploaded"] = {name: digest(name) for name in args[3:]}
        save()
    else:
        fail()
elif command == "gradlew":
    version = (workspace / "VERSION").read_text().strip()
    if args == ["--no-daemon", "-Pkotlin.daemon.jvmargs=-Xmx1g", "clean", "test", ":koverVerify"]:
        sys.exit(state.get("coverage_exit", 0))
    elif args == ["--no-daemon", "clean", ":cli:distZip", ":cli:distTar", ":gradle-plugin:jar",
                ":gradle-plugin:generatePomFileForPluginMavenPublication", ":gradle-plugin:validatePlugins",
                ":cli:runtimeSbom", ":gradle-plugin:runtimeSbom"]:
        produce(f"cli/build/distributions/kartograph-{version}.zip", f"cli/build/distributions/kartograph-{version}.tar",
                f"gradle-plugin/build/libs/kartograph-gradle-plugin-{version}.jar",
                "gradle-plugin/build/publications/pluginMaven/pom-default.xml",
                f"cli/build/reports/sbom/kartograph-{version}.cdx.json",
                f"gradle-plugin/build/reports/sbom/kartograph-gradle-plugin-{version}.cdx.json")
    elif args == ["--no-daemon", "-p", "compiler-collectors", "clean", "distZip"]:
        produce(f"compiler-collectors/build/distributions/kartograph-compiler-collectors-{version}.zip")
    elif args == ["--no-daemon", ":gradle-plugin:publishPlugins"]:
        state["published_plugin"] = digest(f"gradle-plugin/build/libs/kartograph-gradle-plugin-{version}.jar")
        save()
    else:
        fail()
elif command == "python3" and args == ["Scripts/prepare-release-metadata.py"]:
    # 실제 release metadata 스크립트가 SBOM을 build/release로 옮기고 SHA256SUMS를 쓴다.
    import runpy
    runpy.run_path(str(workspace / args[0]), run_name="__main__")
else:
    fail()
'''

# verify job의 readiness step이 부르는 gate 대역이다. 실제 readiness의 두 번 빌드와 검증 순서는
# test_release_readiness_order.py가 검사한다. 여기서는 공용 스크립트로 clean build와 봉인(second.sha256)만 하고,
# 앞선 step의 export에 기대지 않고 GRADLE_8_HOME을 받는지 확인한다.
READINESS_GATE = """#!/bin/sh
set -eu
test "$GRADLE_8_HOME" = "$MOCK_GRADLE_HOME"
Scripts/release-artifacts.sh build
mkdir -p build/reports/release-readiness
Scripts/release-artifacts.sh hashes > build/reports/release-readiness/second.sha256
"""


def require(condition, message):
    """harness가 흉내 내지 않는 workflow 배치를 만나면 조용히 통과시키지 않고 멈춘다."""
    if not condition:
        raise AssertionError(message)


def install(path, text):
    """테스트 작업 공간에 실행 파일 하나를 쓴다."""
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    path.chmod(0o755)


def scalar(value):
    """step 값 하나를 읽는다. 따옴표를 벗기고, 따옴표 밖의 줄 끝 주석은 버린다."""
    text = value.strip()
    if text[:1] in ("'", '"'):
        end = text.find(text[0], 1)
        return text[1:end] if end > 0 else text
    return text.split(" #", 1)[0].rstrip()


def job_dependencies(job):
    """harness가 허용하는 job 의존성 이름만 읽고 모르는 식이나 중복은 거부한다."""
    value = job.get("needs", "")
    if not value:
        return []
    names = [name.strip() for name in value[1:-1].split(",")] if value.startswith("[") and value.endswith("]") else [value]
    require(len(names) == len(set(names)) and all(re.fullmatch(r"[a-z][a-z0-9_-]*", name) for name in names),
            "unsupported job dependencies: " + value)
    return names


def block_body(lines):
    """`키: |` 본문 줄을 값 하나로 잇는다. 다음 키 앞의 빈 줄은 본문에 넣지 않는다."""
    while lines and not lines[-1].strip():
        lines.pop()
    return "\n".join(lines) + "\n"


def workflow_jobs(path):
    """PyYAML 없이 job별 최상위 값, permissions·outputs 같은 한 단계 map, step 목록을 읽는다.

    이 저장소 workflow의 2칸 들여쓰기(`jobs:` 아래 `  <job>:`, `    steps:` 아래 `      - `)만 다룬다. step에서는 최상위
    키, with·env 입력, `run: |` 본문과 with·env의 `키: |` 본문(예: upload-artifact의 path 목록)을 읽는다. 다른 배치를
    만나면 빈 값으로 조용히 통과시키지 않도록 ValueError로 멈춘다. 더 깊은 job 설정(예: strategy.matrix)은 판정에 쓰지 않는다.
    """
    # block은 읽는 중인 `키: |` 본문의 (값을 넣을 map, 키, 본문 들여쓰기, 줄 목록)이다.
    jobs, job, step, section, step_section, block, in_jobs = {}, None, None, None, None, None, False
    for raw in path.read_text(encoding="utf-8").split("\n"):
        content = raw.lstrip(" ")
        indent = len(raw) - len(content)
        if block is not None:
            target, key, depth, body = block
            if not content or indent >= depth:
                body.append(raw[depth:])
                continue
            target[key], block = block_body(body), None
        if not content or content.startswith("#"):
            continue
        if indent == 0:
            in_jobs, job = content == "jobs:", None
        elif not in_jobs:
            continue
        elif indent == 2:
            if not content.endswith(":"):
                raise ValueError(f"{path.name}: unexpected job layout: {content}")
            job, section, step = {"steps": []}, None, None
            jobs[content[:-1]] = job
        elif indent == 4:
            key, _, value = content.partition(":")
            section = None if value.strip() else key
            if section is None:
                job[key] = scalar(value)
            elif section != "steps":
                job[section] = {}
        elif section == "steps":
            if indent == 6:
                if not content.startswith("- "):
                    raise ValueError(f"{path.name}: unexpected steps layout: {content}")
                step, step_section = {"with": {}, "env": {}}, None
                job["steps"].append(step)
                content, indent = content[2:], 8
            if step is None:
                raise ValueError(f"{path.name}: unexpected steps layout: {content}")
            if indent == 8:
                key, _, value = content.partition(":")
                step_section = None if value.strip() else key
                if key == "run" and value.strip() == "|":
                    block = (step, "run", 10, [])
                elif step_section is None:
                    step[key] = scalar(value)
            elif indent == 10 and step_section in ("with", "env"):
                key, _, value = content.partition(":")
                if value.strip() == "|":
                    block = (step[step_section], key, 12, [])
                else:
                    step[step_section][key] = scalar(value)
        elif section is not None and indent == 6:
            key, _, value = content.partition(":")
            job[section][key] = scalar(value)
    if block is not None:
        target, key, _, body = block
        target[key] = block_body(body)
    return jobs


def workflow_steps(path):
    """모든 job의 step을 순서대로 잇는다. job을 가리지 않는 캐시 경계 검사에 쓴다."""
    return [step for job in workflow_jobs(path).values() for step in job["steps"]]


def step_named(job, name):
    """job에서 이름이 name인 step 하나를 찾는다. 없거나 둘 이상이면 실패한다."""
    matches = [step for step in job["steps"] if step.get("name") == name]
    require(len(matches) == 1, f"expected exactly one step named {name!r}, found {len(matches)}")
    return matches[0]


def action(step):
    """step이 쓰는 action 이름을 고정 SHA 없이 돌려준다. run step이면 빈 문자열이다."""
    return step.get("uses", "").split("@", 1)[0]


def upload_patterns(step):
    """upload-artifact step의 path 입력을 줄마다 pattern 하나로 읽는다. 빈 줄은 뺀다."""
    return [line.strip() for line in step["with"].get("path", "").split("\n") if line.strip()]


def pattern_matches(pattern, path):
    """@actions/glob처럼 `*`·`?`가 경로 구분자를 넘지 않게 pattern 하나로 path를 판정한다.

    `**`가 든 pattern은 판정하지 않고 맞지 않는 것으로 본다. 그런 pattern으로만 덮인 배포물은 덮이지 않은 것으로 보고된다.
    """
    parts, names = pattern.split("/"), path.split("/")
    return "**" not in parts and len(parts) == len(names) and all(
        fnmatch.fnmatchcase(name, part) for name, part in zip(names, parts))


def file_commands(path):
    """runner가 GITHUB_ENV·GITHUB_OUTPUT 파일을 읽는 규칙대로 NAME=VALUE와 NAME<<DELIMITER 값을 읽는다.

    actions/runner처럼 빈 줄은 건너뛰고, 여러 줄 값에는 구분자 바로 앞 줄바꿈을 넣지 않으며, 구분자가 없거나 형식이 틀리면
    실패한다. Linux runner 기준이라 줄바꿈은 LF만 센다.
    """
    lines = path.read_text(encoding="utf-8").split("\n")
    values, index = {}, 0
    while index < len(lines):
        line, index = lines[index], index + 1
        if not line:
            continue
        equals, heredoc = line.find("="), line.find("<<")
        if equals > 0 and (heredoc < 0 or equals < heredoc):
            key, value = line.split("=", 1)
        else:
            key, _, delimiter = line.partition("<<")
            require(heredoc > 0 and delimiter, "invalid file command: " + line)
            require(delimiter in lines[index:], "matching delimiter not found: " + delimiter)
            end = lines.index(delimiter, index)
            value, index = "\n".join(lines[index:end]), end + 1
        values[key] = value
    return values


class WorkflowCacheBoundaryTest(unittest.TestCase):
    """release job과 입력 SHA의 코드를 실행하는 dispatch 검증의 캐시 경계를 확인한다.

    dispatch 검증은 기본 브랜치 캐시 범위에서 검토 전 코드를 실행할 수 있다. 그 job이 저장한 Gradle·JDK 캐시를
    release job이 복원하면, 다시 검증되지 않는 wrapper 배포본의 init 스크립트가 게이트와 게시 단계에 적용된다.
    verify의 해시와 coverage의 통과 결과가 게시 근거이므로 release의 세 job 모두 캐시를 쓰지 않는다.
    """

    def steps_using(self, workflow, action_name):
        steps = [step for step in workflow_steps(WORKFLOWS / workflow) if action(step) == action_name]
        self.assertTrue(steps, f"{workflow} has no {action_name} step")
        return steps

    def cache_actions(self, workflow):
        actions = [action(step) for step in workflow_steps(WORKFLOWS / workflow)]
        return [name for name in actions if name in ("actions/cache", "actions/cache/restore", "actions/cache/save")]

    def test_release_jobs_neither_restore_nor_save_build_caches(self):
        jobs = workflow_jobs(WORKFLOW)
        self.assertEqual(["coverage", "verify", "publish"], list(jobs))
        for name, job in jobs.items():
            with self.subTest(job=name):
                setups = [step["with"] for step in job["steps"] if action(step) == "actions/setup-java"]
                self.assertEqual(1, len(setups))
                self.assertEqual(("temurin", "17"), (setups[0].get("distribution"), setups[0].get("java-version")))
                self.assertNotIn("cache", setups[0])
                self.assertEqual("false", setups[0].get("cache-jdk"))
        # Gradle 8.10.2는 verify job의 AGP 8 fixture에만 필요하다. publish job은 저장소 wrapper만 쓴다.
        gradles = [(name, step) for name, job in jobs.items() for step in job["steps"]
                   if action(step) == "gradle/actions/setup-gradle"]
        self.assertEqual(["verify"], [name for name, _ in gradles])
        for _, step in gradles:
            self.assertEqual("8.10.2", step["with"].get("gradle-version"))
            self.assertEqual("true", step["with"].get("cache-disabled"))
        self.assertEqual([], self.cache_actions("release.yml"))

    def test_dispatch_validation_restores_caches_without_saving_them(self):
        for workflow in ("release-readiness.yml", "cli-repeatability.yml"):
            with self.subTest(workflow=workflow):
                for step in self.steps_using(workflow, "actions/setup-java"):
                    self.assertEqual(("temurin", "17"), (step["with"].get("distribution"), step["with"].get("java-version")))
                    self.assertEqual("gradle", step["with"].get("cache"))
                    self.assertEqual("true", step["with"].get("cache-read-only"))
                for step in workflow_steps(WORKFLOWS / workflow):
                    if action(step) == "gradle/actions/setup-gradle":
                        self.assertIn("true", (step["with"].get("cache-read-only"), step["with"].get("cache-disabled")))
                self.assertFalse([name for name in self.cache_actions(workflow) if name != "actions/cache/restore"])


class ReleaseReadinessEvidenceTest(unittest.TestCase):
    """release-readiness의 SHA 확인·증거 기록 step을 실제 shell과 sha256sum으로 실행한다.

    이 workflow는 dispatch한 ref의 정의로 입력 target_sha를 checkout해 검증한다. target은 main에 rebase하지 않은 PR head나
    이전 release commit일 수 있고, 그 commit의 readiness는 공용 배포물 스크립트 없이 자기 완결이라 gate를 돌릴 수 있다.
    그래서 증거 기록이 그 파일이 없다는 이유로 gate 전에 실패하면 안 된다. 처음부터 있던 gate 파일은 계속 필수다.
    """

    def setUp(self):
        sha256sum = shutil.which("sha256sum")
        if sha256sum is None:
            self.skipTest("sha256sum is required to run the evidence step as the Ubuntu runner does")
        temporary = tempfile.TemporaryDirectory(prefix="kartograph-readiness-evidence-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        install(self.root / "bin/git", READINESS_GIT)
        (self.root / "bin/sha256sum").symlink_to(sha256sum)
        self.job = workflow_jobs(READINESS_WORKFLOW)["validate"]
        # target SHA는 job env로만 들어온다. 테스트는 그 값을 직접 준다.
        self.assertEqual({"TARGET_SHA": "${{ inputs.target_sha }}"}, self.job.get("env"))

    def record(self, gates):
        """gates 파일만 둔 새 target checkout에서 두 step을 runner처럼 차례로 실행한다.

        step마다 새 GITHUB_ENV 파일을 주고 앞 step이 기록한 값을 다음 step 환경에 잇는다. 첫 실패에서 멈추며, 결과와 checkout,
        끝까지 성공했을 때의 증거 디렉터리(실패하면 None)를 돌려준다.
        """
        call = Path(tempfile.mkdtemp(prefix="target-", dir=self.root))
        checkout, commands = call / "checkout", call / "github-env"
        for name in gates:
            install(checkout / name, "gate " + name + "\n")
        env = {"PATH": str(self.root / "bin") + os.pathsep + os.defpath, "HOME": str(self.root), "LC_ALL": "C",
               "TARGET_SHA": SOURCE, "MOCK_HEAD": SOURCE, "MOCK_TREE": OTHER, "RUNNER_TEMP": str(call / "runner")}
        for name in (READINESS_ADMIT, READINESS_SOURCE):
            step = step_named(self.job, name)
            self.assertEqual("bash", step.get("shell"))
            commands.write_text("")
            result = subprocess.run(
                ["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", step["run"]],
                cwd=checkout, env=dict(env, GITHUB_ENV=str(commands)), text=True, capture_output=True, timeout=30,
            )
            if result.returncode:
                return result, checkout, None
            env.update(file_commands(commands))
        return result, checkout, Path(env["EVIDENCE_DIRECTORY"])

    def expected(self, checkout, gates):
        return "".join(f"{hashlib.sha256((checkout / name).read_bytes()).hexdigest()}  {name}\n" for name in gates)

    def test_target_before_the_shared_release_script_records_its_own_gates(self):
        result, checkout, evidence = self.record(READINESS_GATES)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(self.expected(checkout, READINESS_GATES), (evidence / "gates.sha256").read_text())

    def test_target_with_the_shared_release_script_records_it_with_the_gates(self):
        gates = (*READINESS_GATES, SHARED_GATE)
        result, checkout, evidence = self.record(gates)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(self.expected(checkout, gates), (evidence / "gates.sha256").read_text())

    def test_missing_original_gate_still_fails_the_evidence_step(self):
        for missing in READINESS_GATES:
            with self.subTest(missing=missing):
                result, _, evidence = self.record([name for name in (*READINESS_GATES, SHARED_GATE) if name != missing])
                self.assertNotEqual(0, result.returncode)
                self.assertIsNone(evidence)
                # mock git이나 다른 명령이 아니라 빠진 gate 파일 때문에 멈췄다.
                self.assertIn(missing, result.stderr)


class ReleaseJobBoundaryTest(unittest.TestCase):
    """권한·비밀·environment가 닿는 job과, 실행 테스트가 흉내 내지 않는 action·job 설정을 구조로 확인한다.

    publish job의 run step이 fixture·테스트·SDK 명령을 실행하지 않는다는 점은 ReleaseWorkflowTest가 그 job의 run step을
    모르는 명령을 실패시키는 mock으로 빠짐없이 실행해 확인한다.
    """

    def setUp(self):
        self.jobs = workflow_jobs(WORKFLOW)
        self.assertEqual(["coverage", "verify", "publish"], list(self.jobs))
        self.coverage, self.verify, self.publish = (self.jobs[name] for name in ("coverage", "verify", "publish"))

    def test_parallel_verification_keeps_every_gate_without_write_token_or_environment(self):
        for job in (self.coverage, self.verify):
            self.assertEqual({"contents": "read"}, job.get("permissions"))
            self.assertNotIn("environment", job)
            self.assertEqual([], job_dependencies(job))
        self.assertEqual("45", self.coverage.get("timeout-minutes"))
        self.assertEqual("75", self.verify.get("timeout-minutes"))
        self.assertNotIn("outputs", self.coverage)
        self.assertEqual(list(COVERAGE_BLOCKS),
                         [step.get("name") for step in self.coverage["steps"] if "run" in step
                          and step.get("name") not in ("Accept Android SDK licenses", "Install fixture Android platform")])
        for name in ("Accept Android SDK licenses", "Install fixture Android platform"):
            self.assertEqual(step_named(self.verify, name), step_named(self.coverage, name))
        self.assertEqual({"artifact-hashes": "${{ steps.verified.outputs.artifact-hashes }}"}, self.verify.get("outputs"))
        self.assertNotIn("Test and verify coverage", [step.get("name") for step in self.verify["steps"]])
        gate = ["Accept Android SDK licenses", "Install fixture Android platform",
                "Verify fixtures", "Verify optional compiler collectors",
                "Verify exact compiler call positions without skipped checks",
                "Verify minimum supported AGP and Gradle", READINESS, RECORD, "Preserve release readiness evidence"]
        self.assertEqual(gate, [step.get("name") for step in self.verify["steps"] if step.get("name") in gate])
        self.assertEqual("verified", step_named(self.verify, RECORD).get("id"))
        self.assertEqual("always()", step_named(self.verify, "Preserve release readiness evidence").get("if"))

    def test_publish_job_holds_write_token_and_environment_and_runs_only_release_steps(self):
        self.assertEqual(["coverage", "verify"], job_dependencies(self.publish))
        self.assertEqual("30", self.publish.get("timeout-minutes"))
        self.assertEqual("release", self.publish.get("environment"))
        self.assertEqual({"contents": "write"}, self.publish.get("permissions"))
        self.assertEqual(["actions/checkout", "gradle/actions/wrapper-validation", "actions/setup-java",
                          "actions/upload-artifact"],
                         [action(step) for step in self.publish["steps"] if "uses" in step])
        self.assertEqual(list(PUBLISH_BLOCKS), [step.get("name") for step in self.publish["steps"] if "run" in step])
        self.assertEqual({"VERIFIED_HASHES": "${{ needs.verify.outputs.artifact-hashes }}"},
                         step_named(self.publish, MATCH)["env"])

    def test_collector_gate_receives_installed_consumer_and_preserves_failure(self):
        # 실제 workflow shell의 인자 확장을 확인한다. compiler 자체는 기존 integrationTest가 검증한다.
        # 공백 경로에서도 배포물과 CLI가 같은 설치물을 가리키고, 수집기 실패가 step 밖으로 전달돼야 한다.
        script = step_named(self.verify, "Verify optional compiler collectors")["run"]
        with tempfile.TemporaryDirectory(prefix="release collector ") as temporary:
            workspace = Path(temporary).resolve() / "checkout with spaces"
            distribution = workspace / "cli/build/install/kartograph"
            (distribution / "bin").mkdir(parents=True)
            captured = workspace / "collector-inputs.json"
            install(workspace / "gradlew", "#!" + sys.executable + "\n" + '''
import json
import os
from pathlib import Path
import sys
Path(os.environ["COLLECTOR_INPUTS"]).write_text(json.dumps({
    "argv": sys.argv[1:], "cli": os.environ.get("KARTOGRAPH_SNAPSHOT_CLI")
}))
sys.exit(int(os.environ["COLLECTOR_EXIT"]))
''')
            for status in (0, 73):
                with self.subTest(collector_exit=status):
                    result = subprocess.run(
                        ["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", script],
                        cwd=workspace,
                        env={"PATH": os.defpath, "COLLECTOR_INPUTS": str(captured),
                             "COLLECTOR_EXIT": str(status)},
                        text=True, capture_output=True, timeout=20,
                    )
                    self.assertEqual(status, result.returncode, result.stderr)
                    observed = json.loads(captured.read_text())
                    self.assertEqual(["--no-daemon", "-p", "compiler-collectors"], observed["argv"][:3])
                    self.assertIn("integrationTest", observed["argv"])
                    consumer = [argument.split("=", 1)[1] for argument in observed["argv"]
                                if argument.startswith("-Pkartograph.consumerDistribution=")]
                    self.assertEqual([str(distribution)], consumer)
                    self.assertEqual(str(distribution / "bin/kartograph"), observed["cli"])

    def test_cold_fixture_bootstrap_prepares_offline_inputs_and_preserves_failure(self):
        # 실제 workflow shell을 빈 작업 공간에서 실행한다. offline 소비자 전에 입력이 생기고 준비 실패는 전파돼야 한다.
        script = step_named(self.verify, "Verify fixtures")["run"]
        with tempfile.TemporaryDirectory(prefix="release cold inputs ") as temporary:
            for status in (0, 73):
                with self.subTest(bootstrap_exit=status):
                    workspace = Path(temporary).resolve() / str(status) / "checkout with spaces"
                    (workspace / "state").mkdir(parents=True)
                    install(workspace / "gradlew", "#!" + sys.executable + "\n" + '''
import json
import os
from pathlib import Path
import sys
root = Path(os.environ["BOOTSTRAP_STATE"])
args = sys.argv[1:]
(root / "arguments.json").write_text(json.dumps(args))
status = int(os.environ["BOOTSTRAP_EXIT"])
if status:
    sys.exit(status)
for target, marker in [(":cli:installDist", "cli"), (":gradle-plugin:jar", "plugin"),
                       ("testClasses", "test-classes"), (":cli:runtimeCorpusDependencies", "test-runtime")]:
    if target in args:
        (root / marker).write_text("prepared")
''')
                    verifier = "#!" + sys.executable + "\n" + '''
import json
import os
from pathlib import Path
import sys
root = Path(os.environ["BOOTSTRAP_STATE"])
call = [Path(sys.argv[0]).name, *sys.argv[1:]]
if not (root / "cli").is_file():
    sys.exit(68)
if sys.argv[1:] == ["Scripts/verify-runtime-corpus.py"] and not (root / "test-runtime").is_file():
    print("offline test runtime was not prepared", file=sys.stderr)
    sys.exit(69)
with (root / "verifiers.jsonl").open("a") as out:
    out.write(json.dumps(call) + "\\n")
'''
                    for name in ("verify-agent-surface.sh", "verify-fixture-corpus.sh", "verify-gradle-plugin-fixture.sh"):
                        install(workspace / "Scripts" / name, verifier)
                    install(workspace / "bin/python3", verifier)
                    result = subprocess.run(
                        ["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", script],
                        cwd=workspace,
                        env={"PATH": str(workspace / "bin") + os.pathsep + os.defpath,
                             "BOOTSTRAP_STATE": str(workspace / "state"), "BOOTSTRAP_EXIT": str(status)},
                        text=True, capture_output=True, timeout=20,
                    )
                    self.assertEqual(status, result.returncode, result.stderr)
                    state = workspace / "state"
                    calls = [json.loads(line) for line in (state / "verifiers.jsonl").read_text().splitlines()] \
                        if (state / "verifiers.jsonl").is_file() else []
                    if status:
                        self.assertEqual([], calls)
                    else:
                        self.assertEqual(["--no-daemon", "-Pkotlin.daemon.jvmargs=-Xmx1g", ":cli:installDist",
                                          ":gradle-plugin:jar", "testClasses", ":cli:runtimeCorpusDependencies"],
                                         json.loads((state / "arguments.json").read_text()))
                        self.assertTrue(all((state / marker).is_file() for marker in
                                            ("cli", "plugin", "test-classes", "test-runtime")))
                        self.assertEqual(["verify-agent-surface.sh", "Scripts/verify-runtime-corpus.py",
                                          "Scripts/verify-runtime-contracts.py", "verify-fixture-corpus.sh",
                                          "verify-gradle-plugin-fixture.sh", "-m"],
                                         [call[1] if call[0] == "python3" else call[0] for call in calls])

    def test_all_jobs_check_out_admit_and_resolve_the_same_source(self):
        for job in (self.coverage, self.verify, self.publish):
            checkouts = [step["with"] for step in job["steps"] if action(step) == "actions/checkout"]
            self.assertEqual([{"ref": "${{ inputs.source_sha || github.sha }}", "persist-credentials": "false"}], checkouts)
        for name in (ADMIT, RESOLVE):
            with self.subTest(name=name):
                for job in (self.coverage, self.publish):
                    self.assertEqual(step_named(self.verify, name), step_named(job, name))

    def test_both_jobs_keep_the_compared_artifact_bytes(self):
        # 재빌드 해시가 다르면 어느 파일이 다른지는 로그로 알 수 있다. 원인(러너의 JDK 패치, 권한 비트, 환경 의존 바이트,
        # 오염된 verify output)은 두 job이 만든 바이트를 비교해야 가를 수 있다. publish job은 verify job의 파일을 받지 않으므로
        # 두 job이 각자 자기 배포물을 남긴다.
        uploads = {"verify": step_named(self.verify, EVIDENCE), "publish": step_named(self.publish, REBUILT_EVIDENCE)}
        for name, step in uploads.items():
            with self.subTest(job=name):
                self.assertEqual("actions/upload-artifact", action(step))
                patterns = upload_patterns(step)
                # 제외 pattern이 없어야 아래 포함 판정이 실제 upload 대상과 같다.
                self.assertEqual([], [pattern for pattern in patterns if pattern.startswith("!")])
                self.assertEqual([], [path for path in ARTIFACTS
                                      if not any(pattern_matches(pattern, path) for pattern in patterns)])
                self.assertEqual("14", step["with"].get("retention-days"))
        self.assertNotEqual(uploads["verify"]["with"].get("name"), uploads["publish"]["with"].get("name"))
        # publish job의 upload는 실패했을 때만, 모든 쓰기 step 뒤에서 돈다. 빌드 전에 실패해 배포물이 없어도 그 자체로는 실패하지
        # 않고, 비밀·토큰을 받지 않는다.
        rebuilt = uploads["publish"]
        self.assertIs(rebuilt, self.publish["steps"][-1])
        self.assertEqual(("failure()", "ignore"), (rebuilt.get("if"), rebuilt["with"].get("if-no-files-found")))
        self.assertEqual({}, rebuilt["env"])

    def test_secrets_and_workflow_token_reach_only_publish_write_steps(self):
        expressions = re.findall(r"\$\{\{(.*?)\}\}", WORKFLOW.read_text(encoding="utf-8"))
        sensitive = sorted(expression.strip() for expression in expressions
                           if "secrets" in expression or "token" in expression)
        self.assertEqual(["github.token", "github.token", "secrets.GRADLE_PUBLISH_KEY", "secrets.GRADLE_PUBLISH_SECRET"],
                         sensitive)
        self.assertEqual({"GH_TOKEN": "${{ github.token }}"}, step_named(self.publish, ENSURE)["env"])
        self.assertEqual({"GH_TOKEN": "${{ github.token }}"}, step_named(self.publish, CREATE)["env"])
        self.assertEqual({"GRADLE_PUBLISH_KEY": "${{ secrets.GRADLE_PUBLISH_KEY }}",
                          "GRADLE_PUBLISH_SECRET": "${{ secrets.GRADLE_PUBLISH_SECRET }}"},
                         step_named(self.publish, PUBLISH)["env"])

    def test_shell_syntax_and_readiness_precedes_tag_creation(self):
        # tag 생성은 verify job의 readiness가 성공해야 시작되는 publish job에만 있다.
        self.assertTrue(step_named(self.verify, READINESS))
        self.assertTrue(step_named(self.publish, ENSURE))
        self.assertEqual([], [step for step in self.coverage["steps"] if step.get("name") in WRITE_BOUNDARIES])
        self.assertEqual([], [step for step in self.verify["steps"] if step.get("name") in WRITE_BOUNDARIES])
        # 실패 뒤에도 도는 조건은 두 job의 증거 upload뿐이다. publish job의 upload는 실패했을 때만 돈다.
        self.assertEqual({ADMIT: DISPATCH_ONLY, "Preserve release readiness evidence": "always()"},
                         {step.get("name"): step["if"] for step in self.verify["steps"] if "if" in step})
        self.assertEqual({ADMIT: DISPATCH_ONLY},
                         {step.get("name"): step["if"] for step in self.coverage["steps"] if "if" in step})
        self.assertEqual({ADMIT: DISPATCH_ONLY, REBUILT_EVIDENCE: "failure()"},
                         {step.get("name"): step["if"] for step in self.publish["steps"] if "if" in step})
        for name, job in self.jobs.items():
            # job 조건이나 실패 무시가 있으면 verify 실패나 해시 불일치를 넘어 쓰기 단계가 실행될 수 있다.
            self.assertEqual(set(), (set(job) - JOB_KEYS), name)
            for step in job["steps"]:
                self.assertNotIn("continue-on-error", step, step.get("name"))
                if "run" in step:
                    with self.subTest(job=name, step=step.get("name")):
                        result = subprocess.run(["bash", "-n"], input=step["run"], text=True, capture_output=True, timeout=20)
                        self.assertEqual(0, result.returncode, result.stderr)


class ReleaseRun:
    """release.yml의 세 job을 runner처럼 실행하는 임시 작업 공간이다.

    job마다 자기 checkout(작업 디렉터리)과 새 GITHUB_ENV·GITHUB_OUTPUT을 갖고, 원격 상태(state.json)와 호출 기록만 공유한다.
    외부 명령은 모르는 인자를 실패시키는 mock이고, 이 harness가 흉내 내지 않는 workflow 식·조건·키를 만나면 멈춘다.
    """

    def __init__(self, root):
        self.root = root
        self.jobs = workflow_jobs(WORKFLOW)
        self.state_path = root / "state.json"
        self.log_path = root / "calls.jsonl"
        for name in ("git", "gh", "python3"):
            install(root / "bin" / name, "#!" + sys.executable + "\n" + MOCK)
        # readiness step은 `command -v gradle`의 위치로 GRADLE_8_HOME을 정한다.
        install(root / "bin/gradle", "#!/bin/sh\nexit 0\n")
        self.reset()

    def reset(self, event="workflow_dispatch", inputs=None, **changes):
        """원격 상태, 호출 기록, 각 job의 새 checkout, workflow 입력과 runner 환경을 처음 상태로 되돌린다."""
        self.state_path.write_text(json.dumps({"head": SOURCE, "main": SOURCE, "tag": None}))
        self.log_path.write_text("")
        for job in ("coverage", "verify", "publish"):
            workspace = self.root / job
            if workspace.exists():
                shutil.rmtree(workspace)
            install(workspace / "gradlew", "#!" + sys.executable + "\n" + MOCK)
            for script in RELEASE_SCRIPTS:
                install(workspace / script, (REPOSITORY / script).read_text(encoding="utf-8"))
        install(self.root / "verify/Scripts/verify-release-readiness.sh", READINESS_GATE)
        self.set_version("1.2.3")
        dispatch = event == "workflow_dispatch"
        self.inputs = {"source_sha": SOURCE, "tag": TAG} if dispatch else {}
        self.inputs.update(inputs or {})
        self.outputs = {}
        self.env = {
            "PATH": str(self.root / "bin") + os.pathsep + os.defpath,
            "HOME": str(self.root),
            "LC_ALL": "C",
            "MOCK_STATE": str(self.state_path),
            "MOCK_LOG": str(self.log_path),
            "MOCK_GRADLE_HOME": str(self.root),
            "GITHUB_EVENT_NAME": event,
            "GITHUB_REF": "refs/heads/main" if dispatch else "refs/tags/" + TAG,
            "GITHUB_REF_NAME": "main" if dispatch else TAG,
            "GITHUB_SHA": SOURCE,
            "GITHUB_REPOSITORY": "example/project",
        }
        self.env.update(changes)

    def set_version(self, version, jobs=("coverage", "verify", "publish")):
        for job in jobs:
            (self.root / job / "VERSION").write_text(version + "\n")

    def configure(self, **changes):
        state = json.loads(self.state_path.read_text())
        state.update(changes)
        self.state_path.write_text(json.dumps(state))

    def evaluate(self, job, value, step_outputs):
        """`${{ 이름 }}` 하나로 된 값을 workflow 입력, 비밀, 이 job의 step output, needs로 이은 job output으로 푼다."""
        match = re.fullmatch(r"\$\{\{ ([A-Za-z0-9_.-]+) \}\}", value)
        if match is None:
            require("${{" not in value, "unsupported workflow expression: " + value)
            return value
        scope, _, name = match.group(1).partition(".")
        source, separator, output = name.partition(".outputs.")
        if scope == "inputs":
            return self.inputs.get(name, "")
        if scope == "secrets":
            return "mock-secret"
        if match.group(1) == "github.token":
            return "mock-token"
        if scope == "steps" and separator:
            return step_outputs.get(source, {}).get(output, "")
        if scope == "needs" and separator:
            require(source in job_dependencies(self.jobs[job]), f"{job} reads outputs of {source} without needing it")
            return self.outputs.get(source, {}).get(output, "")
        raise AssertionError("unsupported workflow expression: " + value)

    def applies(self, condition):
        if condition is None:
            return True
        require(condition == DISPATCH_ONLY, "unsupported step condition: " + condition)
        return self.env["GITHUB_EVENT_NAME"] == "workflow_dispatch"

    def run_job(self, job, names=None, before=None):
        """job 하나를 자기 checkout과 step마다 새 GITHUB_ENV·GITHUB_OUTPUT 파일로 실행한다.

        names가 없으면 그 job의 run step을 빠짐없이 순서대로 실행한다. before=(step 이름, 함수)는 그 step 직전에 상태를
        바꾼다. 첫 실패에서 멈추고(GitHub의 기본 success() 조건), 끝까지 성공하면 job outputs를 self.outputs[job]에 둔다.
        """
        definition = self.jobs[job]
        require(set(definition) <= JOB_KEYS, f"{job} has job settings this harness does not model")
        env = dict(self.env, MOCK_JOB=job)
        step_outputs, result = {}, None
        for index, step in enumerate(definition["steps"]):
            if "run" not in step or (names is not None and step.get("name") not in names) or not self.applies(step.get("if")):
                continue
            require(set(step) <= RUN_STEP_KEYS and step.get("shell") == "bash",
                    f"{step.get('name')} uses step settings this harness does not model")
            if before is not None and step.get("name") == before[0]:
                before[1]()
            files = {name: self.root / f"{job}-{index}.{name}" for name in ("env", "output")}
            for path in files.values():
                path.write_text("")
            step_env = dict(env, GITHUB_ENV=str(files["env"]), GITHUB_OUTPUT=str(files["output"]))
            step_env.update({key: self.evaluate(job, value, step_outputs) for key, value in step["env"].items()})
            result = subprocess.run(
                ["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", step["run"]],
                cwd=self.root / job, env=step_env, text=True, capture_output=True, timeout=30,
            )
            if result.returncode:
                # GitHub은 실패 뒤의 step도 if로 다시 판정한다. 남은 run step이 기본 success() 조건일 때만 여기서 멈춘 것과 같다.
                later = [step.get("if") for step in definition["steps"][index + 1:] if "run" in step]
                require(set(later) <= {None, DISPATCH_ONLY}, f"{job} has a run step that may run after a failed step")
                return result
            env.update(file_commands(files["env"]))
            if "id" in step:
                step_outputs[step["id"]] = file_commands(files["output"])
        require(result is not None, f"{job} ran no run step named {names}")
        self.outputs[job] = {key: self.evaluate(job, value, step_outputs)
                             for key, value in definition.get("outputs", {}).items()}
        return result

    def run_alone(self, job):
        """job 하나만 실행한다. publish job도 verify job의 output 없이 source를 스스로 먼저 확인해야 한다."""
        blocks = COVERAGE_BLOCKS if job == "coverage" else VERIFY_BLOCKS if job == "verify" else None
        return self.run_job(job, blocks)

    def pipeline(self, handover=None, before=None, verified=None):
        """두 검증이 모두 성공해야 publish를 별도 환경에서 실행한다. 여기서는 verify가 먼저 끝나는 순서를 검사한다.

        verified를 주면 같은 기본 dispatch 입력으로 이미 성공한 verify job의 output을 다시 쓴다. handover는 job 사이에서
        verify output을 바꿔 오염된 verify job이 넘길 수 있는 목록을 흉내 내고, before는 publish job 안에서 적용한다.
        """
        if verified is None:
            result = self.run_job("verify", VERIFY_BLOCKS)
            if result.returncode:
                return result
        else:
            self.outputs["verify"] = dict(verified)
        require(job_dependencies(self.jobs["publish"]) == ["coverage", "verify"],
                "publication requires both independent verification jobs")
        result = self.run_job("coverage", COVERAGE_BLOCKS)
        if result.returncode:
            return result
        if handover is not None:
            self.outputs["verify"]["artifact-hashes"] = handover(self.outputs["verify"]["artifact-hashes"])
        return self.run_job("publish", before=before)

    def calls(self, job=None):
        rows = [json.loads(line) for line in self.log_path.read_text().split("\n") if line]
        return [row["argv"] for row in rows if job is None or row["job"] == job]

    def writes(self):
        # 이 workflow의 gh 호출은 모두 tag·release 쓰기이고, Portal 게시는 publishPlugins다.
        return [call for call in self.calls() if call[0] == "gh" or call[-1] == ":gradle-plugin:publishPlugins"]

    def builds(self, job):
        return [call for call in self.calls(job)
                if call[0] in ("gradlew", "python3") and call[-1] != ":gradle-plugin:publishPlugins"]


class ReleaseWorkflowTest(unittest.TestCase):
    """release job의 실제 shell로 입력·검증 quorum·source 재확인·해시·쓰기 경계를 확인한다."""

    @classmethod
    def setUpClass(cls):
        # 기본 dispatch 입력의 verify job은 tag를 읽지 않고 원격 상태를 바꾸지 않으며, output은 실행마다 같다
        # (test_published_files_...가 새 실행과 비교한다). publish job만 바꾸는 시나리오는 이 output을 다시 쓴다.
        temporary = tempfile.TemporaryDirectory(prefix="kartograph-release-verified-")
        cls.addClassCleanup(temporary.cleanup)
        release = ReleaseRun(Path(temporary.name))
        result = release.run_job("verify", VERIFY_BLOCKS)
        require(result.returncode == 0, "the default verify job failed: " + result.stderr)
        cls.verified = dict(release.outputs["verify"])

    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="kartograph-release-test-")
        self.addCleanup(temporary.cleanup)
        self.release = ReleaseRun(Path(temporary.name))

    def assert_no_publication(self):
        self.assertFalse([call for call in self.release.writes() if call[:2] == ["gh", "release"] or call[0] == "gradlew"])

    def assert_no_mutation(self):
        self.assertEqual([], self.release.writes())

    def test_coverage_failure_blocks_publication_even_when_artifacts_already_passed(self):
        # 실제 coverage shell을 실행한다. 산출물 해시가 준비돼도 테스트 실패를 넘어 게시하면 안 된다.
        release = self.release
        for status in (0, 73):
            with self.subTest(coverage_exit=status):
                release.reset()
                release.configure(coverage_exit=status)
                result = release.pipeline(verified=self.verified)
                self.assertEqual(status, result.returncode, result.stderr)
                self.assertIn(["gradlew", "--no-daemon", "-Pkotlin.daemon.jvmargs=-Xmx1g", "clean", "test", ":koverVerify"],
                              release.calls("coverage"))
                if status:
                    self.assert_no_mutation()
                    self.assertEqual([], release.builds("publish"))
                else:
                    self.assertEqual(4, len(release.writes()))

    def test_release_readiness_reexports_gradle_home_in_its_own_step(self):
        # 앞선 Actions step의 export는 다음 step으로 전달되지 않는다. 기본 환경에는 GRADLE_8_HOME이 없다.
        self.assertNotIn("GRADLE_8_HOME", self.release.env)
        result = self.release.run_job("verify", (READINESS,))
        self.assertEqual(0, result.returncode, result.stderr)

    def test_manual_sha_and_ref_admission_fails_before_external_commands(self):
        release = self.release
        for inputs, changes in (
            ({"source_sha": ""}, {}), ({"source_sha": "1" * 39}, {}),
            ({"source_sha": "A" * 40}, {}), ({"source_sha": OTHER}, {}),
            ({"source_sha": SOURCE + "\nINJECTED=yes"}, {}),
            ({}, {"GITHUB_REF": "refs/heads/feature"}), ({}, {"GITHUB_REF": "refs/tags/" + TAG}),
        ):
            for job in ("coverage", "verify", "publish"):
                with self.subTest(inputs=inputs, changes=changes, job=job):
                    release.reset(inputs=inputs, **changes)
                    self.assertNotEqual(0, release.run_alone(job).returncode)
                    self.assertEqual([], release.calls())

    def test_wrong_tag_version_or_checkout_blocks_publication(self):
        release = self.release
        for inputs, state, version in (
            ({"tag": "1.2.3"}, {}, "1.2.3"),
            ({"tag": TAG + "\nINJECTED=yes"}, {}, "1.2.3"),
            ({}, {}, "1.2.4"), ({}, {"head": OTHER}, "1.2.3"),
            ({}, {"main": OTHER}, "1.2.3"),
        ):
            for job in ("coverage", "verify", "publish"):
                with self.subTest(inputs=inputs, state=state, version=version, job=job):
                    release.reset(inputs=inputs)
                    release.configure(**state)
                    release.set_version(version)
                    self.assertNotEqual(0, release.run_alone(job).returncode)
                    self.assert_no_mutation()
                    self.assertEqual([], release.builds(job))

    def test_wrong_push_ref_or_event_fails_closed(self):
        release = self.release
        for event, ref in (("push", "refs/heads/main"), ("schedule", "refs/tags/" + TAG)):
            for job in ("coverage", "verify", "publish"):
                with self.subTest(event=event, ref=ref, job=job):
                    release.reset(event=event, GITHUB_REF=ref)
                    self.assertNotEqual(0, release.run_alone(job).returncode)
                    self.assert_no_mutation()
                    self.assertEqual([], release.builds(job))

    def test_publish_job_resolves_its_own_source_after_verification(self):
        # GITHUB_ENV는 job을 건너가지 않는다. verify 뒤에 바뀐 source를 publish job이 배포물을 만들기 전에 거부한다.
        release = self.release
        for change in ("head", "main", "version"):
            with self.subTest(change=change):
                release.reset()
                if change == "version":
                    drift = lambda: release.set_version("1.2.4", jobs=("publish",))
                else:
                    drift = lambda change=change: release.configure(**{change: OTHER})
                self.assertNotEqual(0, release.pipeline(before=(RESOLVE, drift), verified=self.verified).returncode)
                self.assert_no_mutation()
                self.assertEqual([], release.builds("publish"))

    def test_absent_manual_tag_is_created_once_before_publication(self):
        result = self.release.pipeline()
        self.assertEqual(0, result.returncode, result.stderr)
        writes = self.release.writes()
        self.assertEqual(["gh", "api", "--method", "POST", "repos/example/project/git/refs",
                          "-f", "ref=refs/tags/" + TAG, "-f", "sha=" + SOURCE], writes[0])
        self.assertEqual(["gh", "release", "create", TAG, "--verify-tag", "--title", "kartograph " + TAG,
                          "--notes", f"See [CHANGELOG.md](https://github.com/ictechgy/kartograph/blob/{TAG}/CHANGELOG.md)."],
                         writes[1])
        self.assertEqual(["gh", "release", "upload", TAG, *UPLOADS], writes[2])
        self.assertEqual(["gradlew", "--no-daemon", ":gradle-plugin:publishPlugins"], writes[3])
        self.assertEqual(4, len(writes))

    def test_published_files_are_rebuilt_bytes_equal_to_the_verified_artifacts(self):
        release = self.release
        result = release.pipeline()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(self.verified, release.outputs["verify"])
        pairs = [line.split("  ", 1) for line in release.outputs["verify"]["artifact-hashes"].split("\n")]
        self.assertEqual(list(ARTIFACTS), [path for _, path in pairs])
        verified = {path: digest for digest, path in pairs}
        state = json.loads(release.state_path.read_text())
        self.assertEqual({path: verified[path] for path in UPLOADS}, state["uploaded"])
        self.assertEqual(verified[PLUGIN_JAR], state["published_plugin"])
        # publish job은 verify job의 파일을 받지 않고 자기 checkout에서 루트·compiler-collectors·metadata만 다시 만든다.
        self.assertEqual(3, len(release.builds("publish")))

    def test_handed_over_hash_list_must_match_the_rebuilt_artifacts_exactly(self):
        def edit_line(index, change):
            def handover(value):
                lines = value.split("\n")
                lines[index] = change(lines[index])
                return "\n".join(lines)
            return handover

        def lines(value):
            return value.split("\n")

        malformed, unexpected, different = ("malformed artifact hash list", "does not name exactly the release artifacts",
                                            "differ from the verified artifacts")
        cases = {
            "changed digest": (edit_line(2, lambda line: ("0" if line[0] != "0" else "1") + line[1:]), None, different),
            "drifted rebuild": (None, ["publish", PLUGIN_JAR], different),
            "missing entry": (lambda value: "\n".join(lines(value)[:2] + lines(value)[3:]), None, unexpected),
            "extra entry": (lambda value: value + "\n" + "f" * 64 + "  build/release/extra.jar", None, unexpected),
            "reordered entries": (lambda value: "\n".join([lines(value)[1], lines(value)[0], *lines(value)[2:]]),
                                  None, unexpected),
            "foreign path": (edit_line(7, lambda line: line.replace("  build/", "  /build/")), None, unexpected),
            "empty list": (lambda value: "", None, malformed),
            "uppercase digest": (edit_line(0, lambda line: line[:64].upper() + line[64:]), None, malformed),
            "binary marker": (edit_line(0, lambda line: line.replace("  ", " *", 1)), None, malformed),
            "carriage return": (edit_line(0, lambda line: line + "\r"), None, malformed),
            "trailing newline": (lambda value: value + "\n", None, malformed),
            "workflow command": (lambda value: "::error::handed-over-marker\n" + value, None, malformed),
        }
        release = self.release
        for case, (handover, drift, message) in cases.items():
            with self.subTest(case=case):
                release.reset()
                if drift is not None:
                    release.configure(rebuild_drift=drift)
                result = release.pipeline(handover=handover, verified=self.verified)
                self.assertNotEqual(0, result.returncode)
                self.assertIn(message, result.stderr)
                self.assert_no_mutation()
                # 다시 빌드하기 전이 아니라, 다시 빌드한 뒤의 비교에서 멈췄다.
                self.assertEqual(3, len(release.builds("publish")))
                # 넘겨받은 값은 workflow 명령으로 해석될 수 있어 로그에 나오지 않는다.
                self.assertNotIn("handed-over-marker", result.stdout + result.stderr)

    def test_verify_job_hands_over_only_artifacts_readiness_sealed(self):
        release = self.release

        def change_after_readiness():
            (release.root / "verify" / PLUGIN_JAR).write_text("changed after readiness\n")
        result = release.run_job("verify", VERIFY_BLOCKS, before=(RECORD, change_after_readiness))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("changed after release readiness sealed them", result.stderr)
        self.assertNotIn("verify", release.outputs)

    def test_existing_lightweight_or_annotated_tag_is_never_recreated(self):
        release = self.release
        for tag_object in (SOURCE, OTHER):
            with self.subTest(tag_object=tag_object):
                release.reset()
                release.configure(tag=SOURCE, tag_object=tag_object)
                result = release.pipeline(verified=self.verified)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertFalse([call for call in release.calls() if call[:2] == ["gh", "api"]])

    def test_existing_different_tag_and_missing_pushed_tag_are_not_changed(self):
        release = self.release
        for event, tag in (("workflow_dispatch", OTHER), ("push", None)):
            with self.subTest(event=event, tag=tag):
                release.reset(event=event)
                release.configure(tag=tag)
                self.assertNotEqual(0, release.pipeline().returncode)
                self.assert_no_mutation()

    def test_historical_tag_push_does_not_require_current_main(self):
        release = self.release
        release.reset(event="push")
        release.configure(main=OTHER, tag=SOURCE)
        result = release.pipeline()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse([call for call in release.calls() if call[:2] == ["gh", "api"] or call[-1] == "refs/heads/main"])

    def test_uncertain_ref_reads_never_authorize_writes(self):
        release = self.release
        main_states = ({"lookup_failure": "refs/heads/main"}, {"main": None})
        for state in (*main_states, {"lookup_failure": "refs/tags/" + TAG}, {"tag": SOURCE, "fetch_failure": True}):
            # verify job은 tag를 읽지 않는다. main 읽기는 verify job과 publish job이 각자 다시 한다.
            for stage in ("verify", "publish") if state in main_states else ("publish",):
                with self.subTest(state=state, stage=stage):
                    release.reset()
                    if stage == "verify":
                        release.configure(**state)
                        result = release.pipeline()
                    else:
                        result = release.pipeline(before=(RESOLVE, lambda state=state: release.configure(**state)),
                                                  verified=self.verified)
                    self.assertNotEqual(0, result.returncode)
                    self.assert_no_mutation()

    def test_tag_creation_failure_blocks_all_publication(self):
        release = self.release
        release.configure(create_tag_failure=True)
        self.assertNotEqual(0, release.pipeline(verified=self.verified).returncode)
        self.assertEqual(1, len([call for call in release.calls() if call[:2] == ["gh", "api"]]))
        self.assert_no_publication()

    def test_existing_or_failed_release_blocks_upload_and_portal(self):
        release = self.release
        for state in ({"release_exists": True}, {"create_release_failure": True}):
            with self.subTest(state=state):
                release.reset()
                release.configure(tag=SOURCE, **state)
                self.assertNotEqual(0, release.pipeline(verified=self.verified).returncode)
                self.assertFalse([call for call in release.writes()
                                  if call[:3] == ["gh", "release", "upload"] or call[0] == "gradlew"])

    def test_failed_upload_blocks_portal(self):
        release = self.release
        release.configure(tag=SOURCE, upload_failure=True)
        self.assertNotEqual(0, release.pipeline(verified=self.verified).returncode)
        self.assertFalse([call for call in release.writes() if call[0] == "gradlew"])

    def test_drift_before_each_write_boundary_fails_closed(self):
        release = self.release
        for boundary in WRITE_BOUNDARIES:
            for drift in ("head", "main", "tag", "version"):
                with self.subTest(boundary=boundary, drift=drift):
                    release.reset()
                    release.configure(tag=SOURCE)
                    marks = []

                    def change(drift=drift, marks=marks):
                        marks.append(len(release.calls()))
                        if drift == "version":
                            release.set_version("1.2.4", jobs=("publish",))
                        else:
                            release.configure(**{drift: OTHER})
                    self.assertNotEqual(0, release.pipeline(before=(boundary, change), verified=self.verified).returncode)
                    self.assertEqual(1, len(marks))
                    subsequent = release.calls()[marks[0]:]
                    self.assertFalse([call for call in subsequent
                                      if call[0] == "gh" or call[-1] == ":gradle-plugin:publishPlugins"])


if __name__ == "__main__":
    unittest.main()
