# kartograph

<img src="icon.png" alt="kartograph의 새 마스코트" width="112" height="112" align="right">

**Kotlin·Java·Android 코드를 고치기 전에, 그 변경이 어디까지 닿는지 코딩 에이전트도 바로 읽을 수 있는 몇 줄로 보여 준다.**

[English](README.md)

kartograph는 빌드가 이미 만들어 둔 class 파일에 Kotlin metadata, Android manifest, XML, keep 규칙을 더해 의존성 그래프 하나를 만든다. 변경 영향, 미사용 코드, 순환 의존, 레이어 규칙을 모두 이 그래프에 묻는다.

## 30초 빠른 시작

```bash
# CLI 설치 (JDK 17 이상 필요)
curl -fLO https://github.com/ictechgy/kartograph/releases/download/v0.28.0/kartograph-0.28.0.zip
unzip -q kartograph-0.28.0.zip && export PATH="$PWD/kartograph-0.28.0/bin:$PATH"

# 내 프로젝트에서: 빌드하고, 컴파일된 class를 캡처한 뒤, 고치려는 class를 묻는다
./gradlew classes
kartograph snapshot --classes build/classes/kotlin/main --project . --include-paths > graph.json
kartograph impact OrderRepository --format agent --graph-file graph.json --project .
```

변경이 닿는 선언이 한 줄에 하나씩 나온다. 아래는 이 저장소에서 실제로 실행한 결과의 일부다.

```text
[IMPACT] AgentTraversalRenderer (export/src/main/kotlin/dev/kartograph/export/AgentTraversalRenderer.kt) | reached:6 | depth:5
  d1 cli/src/main/kotlin/dev/kartograph/cli/TraversalCommand.kt:161 TraversalCommand.execute [direct] | val snapshot = try {
  d2 cli/src/main/kotlin/dev/kartograph/cli/TraversalCommand.kt:47 TraversalCommand.run [direct] | if (isHelpRequest(arguments)) { output.print(help(direction)); return 0
unknown: 15 repo-wide limitation(s) (see --format language-traversal)
```

Java, Android, 멀티 모듈 프로젝트는 class 디렉터리만 바꾸면 된다. [class 디렉터리 고르기](#class-디렉터리-고르기)를 참고한다.

## 언제 `grep`이나 LSP를 쓰고, 언제 `kartograph`를 쓰나

| 작업 | 맞는 도구 | 이유 |
|---|---|---|
| 텍스트·주석·문자열이나 이름이 하나뿐인 심볼 찾기 | **`grep`** | 빌드 없이 수 밀리초면 끝난다 |
| 정의로 이동, 직접 사용처 보기, 이름 바꾸기 | **LSP / IDE** | 이미 에디터에 있고, 저장하지 않은 편집도 본다 |
| 호출과 override를 여러 단계 거쳐 변경이 닿는 모든 곳 | **`kartograph impact`** | 컴파일된 그래프를 따라가며 경로마다 근거가 얼마나 확실한지 표시한다 |
| Android에서 안 쓰는 것처럼 보이는 코드 | **`kartograph dead` / `why`** | 텍스트 검색으로는 잇지 못하는 manifest, XML, keep 규칙, DI, 직렬화까지 살핀다 |
| CI에서 순환, 레이어 규칙, 새 진단 검사 | **`kartograph cycles` / `rules`**, [PR gate](docs/PR-CHECK.md) | 그래프 전체가 필요하다 |
| 반대편의 웹·iOS·Flutter 호출부나 SQL 테이블 | **[`isthmus`](https://github.com/ictechgy/isthmus)** | 둘을 잇는 것이 문자열이라 Kotlin·Java 컴파일러는 따라가지 못한다 |

대신 빌드와 캡처가 필요하다. 이 저장소에서는 캡처와 `impact` 질의에 각각 5초쯤 걸렸고, 그래프는 마지막 빌드 시점의 코드만 안다. reflection이나 동적 등록 뒤에 숨은 호출자는 놓칠 수 있으므로 어떤 결과도 "지워도 된다"는 판정이 아니다. [평가](https://github.com/ictechgy/kartograph/blob/b7bcc1570d1adc851abf77be9f728f186ada1b9b/experiments/impact-evaluation/README.md)에서는 수정 전 검토에 도움이 된 사례를 확인했지만, AI 에이전트의 생산성이 전반적으로 오른다는 근거는 얻지 못했다.

## `isthmus`의 Kotlin / Java / Android 엔진

[isthmus](https://github.com/ictechgy/isthmus)는 언어 엔진 여덟 개를 묶는 정문이고, kartograph는 그중 **Kotlin / Java / Android 엔진**이다. JVM 코드 안에서 끝나는 질문에는 kartograph만 쓰면 된다. 변경이 서버, 웹·iOS 클라이언트, Flutter, React Native, 데이터베이스로 이어진다면 isthmus에서 시작한다.

```bash
npx isthmus-cli try ./server ./android-app   # build.gradle(.kts)가 있는 디렉터리에는 kartograph를 실행한다
```

npm 패키지 이름은 `isthmus-cli`다. `npx isthmus`는 관계없는 패키지를 실행한다. Kotlin·Java 쪽 정보를 직접 내보내려면 [isthmus에 넘길 사실 내보내기](#isthmus에-넘길-사실-내보내기)를 참고한다.

## 설치

### CLI

[GitHub Releases](https://github.com/ictechgy/kartograph/releases)에서 `kartograph-<version>.zip`이나 `.tar`를 받아 `SHA256SUMS`와 대조하고, 압축을 푼 뒤 `bin/kartograph`를 실행한다. release에는 CycloneDX runtime SBOM도 들어 있다. 별도 서명은 배포하지 않는다.

```bash
curl -fLO https://github.com/ictechgy/kartograph/releases/download/v0.28.0/SHA256SUMS
shasum -a 256 -c SHA256SUMS --ignore-missing   # Linux: sha256sum -c SHA256SUMS --ignore-missing
```

### Gradle plugin

```kotlin
plugins {
    id("io.github.ictechgy.kartograph") version "0.28.0"
}
```

설치 예제는 [Plugin Portal 0.28.0](https://plugins.gradle.org/plugin/io.github.ictechgy.kartograph/0.28.0)을 쓴다. Portal과 GitHub Releases는 따로 공개되므로 버전을 올릴 때는 양쪽을 모두 확인한다.

CLI, plugin, 선택 사항인 compiler collector, kartograph 라이브러리는 모두 같은 버전으로 맞춘다.

### 호환성

| 용도 | 요구 사항과 시험한 버전 |
|---|---|
| CLI | JDK 17 이상 |
| Android `dead`·`graph` task | AGP 8.7+, Gradle 8.10+, JDK 17+ (AGP 8.7.3 / Gradle 8.10.2와 AGP 9.x에서 시험) |
| JVM 자동 snapshot | Gradle 9.6.1, JDK 17과 21 |
| Android 자동 snapshot | [시험한 조합](docs/IMPACT.md#android-variant-자동-캡처) |
| Kotlin compiler adapter | KGP 2.4.10. 다른 KGP 버전은 보장하지 않는다 |
| kartograph 소스 빌드 | JDK 17 또는 21. 현재 checkout은 Gradle 9.8.1과 KGP 2.4.21을 쓴다 |

최소 Android 조합은 Gradle 8.10.2에서 시험했지만, KGP 자체는 8.14.4 이상을 권고한다.

<details>
<summary>버전별 업그레이드 안내</summary>

모든 변경은 [변경 기록](CHANGELOG.md)에 있다. 아래는 올릴 때 따로 할 일이 있는 버전이다.

| 버전 | 할 일 |
|---|---|
| 0.26.0 | `impact --git-base`와 MCP `change_impact`가 실제 Git 변경을 비교한다. 양쪽 revision을 같은 버전의 kartograph로 빌드하고 캡처한다. [입력·보고 이전 안내](docs/FEEDBACK-026.md)와 [실제 변경 검증](docs/GIT-IMPACT-VALIDATION.md)을 참고한다 |
| 0.25.0 | [Android layout 영향 분석](docs/ANDROID-RESOURCE-IMPACT.md)을 쓰려면 양쪽 revision을 다시 캡처한다. resource 근거가 든 모듈 snapshot은 병합할 수 없다 |
| 0.24.0 | `GraphNode`와 `QuerySnapshot`의 공개 형태가 바뀌었으므로 kartograph 라이브러리를 쓰는 코드를 다시 빌드한다. [이전 안내](docs/COMPILER-EVIDENCE.md#0240-upgrade-and-enum-migration)를 참고한다 |
| 0.23.0 | 0.22 reader로 snapshot을 다시 저장하면 source-use 근거가 사라진다. 옛 snapshot의 라벨만 바꾸지 말고 다시 캡처한다. [호환성 안내](docs/COMPILER-EVIDENCE.md#0230-upgrade-and-api-compatibility)를 참고한다 |
| 0.22.0 | 이전 `QuerySnapshot`이나 `GraphNode`로 컴파일한 코드를 다시 빌드한다 |
| 0.21.0 | 이 버전은 건너뛴다. 배포가 실패해 내려받을 파일도 Portal plugin도 없다 |

</details>

<details>
<summary>CLI 시작 스크립트가 정하는 JVM 옵션</summary>

시작 스크립트는 HotSpot Tier4(C2) 임계값 네 개를 계층 컴파일 기본값의 4배로 올린다: `-XX:Tier4InvocationThreshold=20000 -XX:Tier4MinInvocationThreshold=2400 -XX:Tier4CompileThreshold=60000 -XX:Tier4BackEdgeThreshold=160000`.

- `JAVA_OPTS`와 `KARTOGRAPH_OPTS`는 명령줄에서 뒤에 붙으므로 이 값을 덮어쓴다. 먼저 읽히는 `JAVA_TOOL_OPTIONS`와 `JDK_JAVA_OPTIONS`는 덮어쓰지 못한다.
- 계층 컴파일을 끄면(`-XX:-TieredCompilation` 또는 `-XX:CompilationMode=high-only`) 그 모드의 HotSpot 값도 함께 넘긴다: `-XX:Tier4InvocationThreshold=5000 -XX:Tier4MinInvocationThreshold=600 -XX:Tier4CompileThreshold=10000 -XX:Tier4BackEdgeThreshold=15000`.

</details>

## 명령

| 명령 | 답하는 질문 | 자세히 |
|---|---|---|
| `impact` | 이 심볼, 파일, Git 변경은 어디까지 닿나? | [변경 영향](docs/IMPACT.md) |
| `reach` | 이 심볼은 몇 단계를 거쳐서라도 무엇에 의존하나? | [순회](docs/IMPACT.md#isthmus-trace용-순회-문서-language-traversal-v1) |
| `query` | 누가 이 심볼을 쓰고, 이 심볼은 무엇을 쓰나? | [에이전트 계약](docs/PHASE4-AGENT.md) |
| `why` | 이 선언은 왜 보존되거나, 도달하거나, 도달하지 않나? | [미사용 코드](#미사용-코드-찾기) |
| `dead`, `baseline` | 도달하지 않는 선언은 무엇이고, 그중 새로 생긴 것은? | [도입 안내](docs/PHASE3-ADOPTION.md) |
| `dependencies` | 선언만 하고 bytecode에서 쓰지 않는 의존성은? | [선언 의존성](docs/DEPENDENCIES.md) |
| `cycles`, `rules`, `metrics` | 순환과 레이어 위반은 어디 있고, Martin 지표는 얼마인가? | [검증 기록](docs/PHASE5-VALIDATION.md) |
| `graph` | 그래프 전체를 DOT, JSON, NDJSON, Neo4j CSV로 | [그래프 내보내기](docs/GRAPH-EXPORT.md) |
| `bindings` | XML 속성이 어떤 Android DataBinding adapter에 닿을 수 있나? | [DataBinding](docs/DATA-BINDING-EVIDENCE.md) |
| `snapshot`, `verify-snapshot` | 그래프를 저장하고, 모듈별로 합치고, 현재 입력과 맞는지 확인한다 | [캡처](docs/IMPACT.md#jvm-빌드에서-자동-캡처) |
| `bridges`, `routes`, `schema` | 네이티브 브리지, HTTP route, SQL 테이블의 Kotlin·Java 쪽 정보 | [isthmus에 넘길 사실](#isthmus에-넘길-사실-내보내기) |
| `mcp`, `skill` | 같은 보고서를 코딩 에이전트에게 제공한다 | [코딩 에이전트](#코딩-에이전트에서-쓰기) |

전체 옵션은 `kartograph <command> --help`로 본다. 종료 코드는 `0` 정상, `1` `--strict`에서 진단이 있거나 임계값을 넘음, `2` 도구 실패, `64` 사용법 오류이거나 심볼이 모호하거나 없음이다.

## 사용법

### class 디렉터리 고르기

`--classes`에는 컴파일된 class가 든 디렉터리나 JAR을 준다. 그래프에 넣을 모듈과 언어마다 반복해서 적는다. 같은 class가 여러 곳에 있으면 먼저 적은 쪽을 쓴다.

| 빌드 | class 디렉터리 |
|---|---|
| Kotlin/JVM | `build/classes/kotlin/main` |
| Java | `build/classes/java/main` |
| Android, AGP 8 | `app/build/tmp/kotlin-classes/debug` |
| Android, AGP 9 내장 Kotlin | `app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes` |

snapshot은 기본 64 MiB까지 읽고 쓴다. 큰 앱은 `--compact --snapshot-max-mib 1024`로 캡처하고, 그 파일을 읽는 모든 명령에도 같은 `--snapshot-max-mib`를 준다. `graph --format json` 출력에는 보존 근거가 없어 snapshot 대신 쓸 수 없다. dependency classpath와 variant는 [Android CLI 입력](docs/ANDROID-CLI-INPUTS.md)을 참고한다.

### 고치기 전에 영향 확인하기

```bash
# 이 심볼에 닿는 모든 곳(impact), 이 심볼이 쓰는 모든 것(reach)
kartograph impact OrderRepository --format agent --graph-file graph.json --project .
kartograph reach  OrderRepository --format agent --graph-file graph.json --project .

# 심볼 하나의 이웃, 도달성, 정확한 JVM id를 JSON으로
kartograph query OrderRepository --graph-file graph.json --depth 2 --limit 100
```

저장한 그래프는 이후의 편집을 반영하지 않는다. 코드를 바꿨으면 다시 빌드하고 캡처한다. 브랜치를 기준 commit과 비교하거나 바뀐 파일을 골라 조사하는 방법은 [변경 영향](docs/IMPACT.md)에 있다.

### 코딩 에이전트에서 쓰기

`--format agent`는 가까운 심볼부터 최대 20개를 출력한다.

| 표식 | 뜻 |
|---|---|
| `d1`, `d2`, … | 물어본 심볼에서 몇 단계 떨어져 있는지 |
| `[direct]` | 모든 단계가 컴파일러가 확정한 호출이나 참조다 |
| `[bound]` | 프로젝트 안의 구현이 하나뿐인 interface·override나, 알려진 runtime 콜백을 거친다 |
| `[candidate]` | 상속 관계로 보아 가능성만 있는 대상을 거친다. 믿기 전에 소스를 확인한다 |
| `... +N more` | 생략한 심볼 수. 전체 목록은 `--format language-traversal`로 본다 |
| `truncated:` / `not-found:` | 순회가 중간에 멈췄거나, 일치하는 심볼이 없다 |
| `unknown: N` | 분석 전체에 걸린 한계의 수. "그 밖에는 영향 없음"이라는 뜻이 아니다 |

`kartograph skill --project .`은 Claude Code용 사용 지침을 설치한다. [MCP 서버](docs/MCP.md)는 저장한 그래프 위에서 `query_symbol`, `impact`, `change_impact`, `freshness`, `discover_symbols`를 제공한다. 그래프를 한 번만 읽으므로 여러 번 물어도 시작 비용이 반복되지 않는다.

### 미사용 코드 찾기

```bash
kartograph dead \
  --classes path/to/compiled/classes \
  --project path/to/project \
  --manifest app/src/main/AndroidManifest.xml \
  --resources app/src/main/res \
  --namespace dev.example.app \
  --keep-rules app/proguard-rules.pro \
  --classpath path/to/dependency/classes.jar \
  --test-classes path/to/test/classes \
  --strict
```

Android 생태계는 "안 쓰는 것처럼 보이지만 남겨야 하는 코드"를 십 년 넘게 ProGuard/R8 keep 규칙으로 적어 왔다. kartograph는 이 규칙과 함께 manifest, XML, `@Keep`, 상속, DI·직렬화 어노테이션, JNI, 프레임워크 콜백을 읽는다. 입력이 빠지면 미사용으로 보고되는 코드가 늘어나므로, `dead`는 주지 않은 입력을 `input-hint`로 알린다. 지원하지 않는 keep 규칙 문법을 만나면 파일과 줄을 밝히고 실패한다.

- **선언 하나만 볼 때:** 같은 입력으로 `kartograph why <symbol>`을 실행하면 보존 근거, root에서 오는 경로, 직접 호출자, 테스트만 쓰는지 여부를 보여 준다.
- **이미 있는 진단:** 같은 입력으로 `kartograph baseline --write .kartograph-baseline.json`을 실행해 지금의 진단을 기록한다. 그 뒤 `dead --baseline .kartograph-baseline.json --strict`는 새 진단에만 실패한다. `--write`의 상대 경로는 `--project` 기준이다.
- **보고 형식:** `--report-format`은 `text`, `gradle`, `github-actions`, `sarif`, `json`, `markdown`을 받는다. 만료일이 있는 예외는 `--suppress`, 바뀐 파일만 보려면 `--since <ref>`를 쓴다.
- **PR 검사:** `--since`는 다른 파일에서 호출자가 지워져 미사용이 된 코드를 놓친다. [PR gate](docs/PR-CHECK.md)는 그래프 전체를 검사한다.
- **신뢰도:** JSON·SARIF·markdown 진단에는 `static`, `needs-runtime-review`, `runtime-observed`, `unmeasured` 중 하나가 붙는다. class 목록(`--runtime-classes`)이나 JaCoCo/Kover XML(`--coverage`)을 주면 실제로 실행된 class를 표시한다. 진단이 사라지거나 종료 코드가 바뀌지는 않는다.

<details>
<summary><code>dead</code>가 보고하는 것과 보고하지 않는 것</summary>

**보고한다:** 도달하지 않는 class, interface, object, enum, annotation class와 Kotlin 파일의 private이 아닌 최상위 함수.

**보고하지 않는다:**

- 도달하는 class 안의 미사용 public·protected·internal member.
- SOURCE retention annotation class. 사용처가 class 파일에 남지 않는다.
- inline 함수, property 접근자, compile-time constant, native method, launcher `main`, 합성 선언.
- manifest, XML layout, service 등록, 생성 코드, DI, 직렬화, runtime 진입점이 보존하는 class와 그 직접 member 전부(private 포함). `@Inject` 생성자만 있는 class, `@Expose` DTO, Room `@TypeConverter` class, JUnit `@Test`나 Retrofit method가 있는 class가 그 예다.

compile-time constant를 가진 class는 보존된다. 다만 상수가 `private`이고 그 값을 읽을 수 있는 범위(같은 nest나 Kotlin 파일)에 도달하는 코드가 없으면 보존하지 않는다. 상수와 annotation에 관한 한계는 모든 보고서에 `INLINE_CONSTANT_REFERENCES`, `FRAMEWORK_ANNOTATION_OWNERS`, `SOURCE_RETENTION_ANNOTATIONS`로 표시된다.

아무것도 보존하지 않은 keep 규칙은 파일·줄과 함께 `unmatched-keep-rule`로 나온다. 측정 결과일 뿐, 규칙을 지워도 된다는 증거는 아니다.

**private member.** `--include-private-members`는 도달하는 class의 private method·field·property와 private 최상위 함수를 더한다. `baseline`과 `query`에도 같은 옵션을 주고, Gradle에서는 `includePrivateMembers`로 켠다.

- `-keepclassmembers` 대상과 그 소유 class를 함께 보존하므로 기본 모드보다 class 진단이 적을 수 있다. 해석할 수 없는 signature는 일치하는 class의 직접 member 전체로 넓힌다.
- field에 값을 쓰는 것도 사용으로 본다. 따라서 읽지 않는 field를 찾는 검사는 아니다.
- 생성자, native·합성 member, compile-time constant, file facade, 도달하지 않는 class의 member는 제외한다.
- 외부 진입점으로 가정한 곳의 private helper는 `EXTERNAL_MEMBER_ENTRY`로 보존하므로 미사용 코드를 덜 보고할 수 있다. reflection·직렬화 관례를 완전히 증명하지는 못하므로 keep 규칙과 runtime 테스트도 함께 확인한다.

**생성 코드.** 생성 코드만 든 class 디렉터리는 `--classes`와 `--generated-classes`(Gradle: `generatedClassRoots`) 양쪽에 적는다. 선언은 그래프에 그대로 남고 `synthesized`와 `generatedInput` 표시가 붙는다. 생성 코드와 직접 쓴 코드가 섞인 디렉터리는 표시하지 않는다. Gradle extension 설정은 모든 variant에 적용되므로, debug 전용 디렉터리는 debug task에 지정한다.

</details>

### 아키텍처 검사하기

```bash
kartograph cycles  --classes path/to/classes --strict
kartograph rules   --classes path/to/classes --config .kartograph.yml --strict
kartograph metrics --classes path/to/classes
```

`cycles`는 모듈·package 순환마다 가장 약한 간선을 짚어 준다. `rules`는 레이어 설정을 읽지 못하면 실패한다.

### Gradle에서 실행하기

```kotlin
kartograph {
    keepRules.from("proguard-rules.pro", "path/to/dependency/consumer-rules.pro")
    strict.set(true)
    baseline.set(layout.projectDirectory.file(".kartograph-baseline.json"))
    reportFormat.set("github-actions") // gradle, github-actions, sarif, json, markdown, text
    includeSourcePaths.set(true) // 그래프 문서에 project 기준 소스 경로를 싣는다(기본 false)
}
```

```bash
./gradlew kartographDeadDebug      # build/reports/kartograph/debug.txt
./gradlew kartographGraphDebug     # build/reports/kartograph/debug-graph.json
./gradlew kartographSnapshotDebug  # Android. JVM에서는 kartographSnapshot
```

- snapshot task는 compiler task의 근거도 기록한다. 그래서 `verify-snapshot`이 그래프가 현재 빌드와 맞는지 확인할 수 있다. [build provenance](docs/BUILD-PROVENANCE.md)를 참고한다.
- `kartograph snapshot merge`는 모듈별 snapshot을 합친다. build 디렉터리가 저장소 밖에 있어도 된다([여러 모듈 캡처](docs/IMPACT.md#여러-모듈과-저장소-밖-build-디렉터리)).
- AGP 공개 API로는 dependency의 consumer rules를 얻을 수 없으므로 그 파일은 직접 지정한다.
- keep 규칙의 include는 실행 중에야 드러나므로 dead task는 매번 다시 실행한다. graph task는 소스 경로 해석을 켰을 때만 그렇다.
- `kartographDependencies`는 JVM·Android 프로젝트의 선언 의존성을 검사한다.

### isthmus에 넘길 사실 내보내기

아래 명령은 [isthmus](https://github.com/ictechgy/isthmus)가 다른 언어의 결과와 잇는 JSON을 쓴다. 코드만으로 이름이나 경로를 확정할 수 없으면 추측하지 않고 `dynamic`으로 남기거나 한계로 센다.

```bash
kartograph bridges --project . --format json                           # Flutter·React Native 처리기
kartograph schema  --project . --format json --graph-file graph.json   # 코드가 쓰는 SQL 테이블과 컬럼
kartograph routes  --role client --project . --graph-file graph.json > routes.json   # 앱이 보내는 HTTP 호출
kartograph routes  --role server --project . --graph-file graph.json   # Spring MVC·WebFlux route
kartograph impact  --format language-traversal --roots-from routes.json --graph-file graph.json --project .
```

`graph.json`은 `--include-paths`로 캡처하고, 모든 명령에 같은 `--project`를 준다. 그래프를 주면 정확한 JVM id가 붙는다. isthmus가 route에서 호출자까지 추적하려면 이 id가 필요하다.

<details>
<summary><code>bridges</code>: Flutter와 React Native</summary>

- **Flutter:** 기본은 `MethodChannel` 처리기다. `--target flutter --messages`는 `BasicMessageChannel`, `--target flutter --events`는 `EventChannel` 처리기를 각각 별도 문서로 낸다.
- **React Native:** core `@ReactModule`·`@ReactMethod`와 Expo Modules(`ModuleDefinition { Name(...) / Function(...) / View(...) }`)를 읽는다. Expo 사실에는 `"mechanism": "expo"`가 붙는다.
- **React Native 이벤트:** `--rn-events`는 명시적인 `getJSModule(...RCTDeviceEventEmitter::class.java).emit(...)` 호출을 낸다. Expo·codegen 이벤트와 변수나 래퍼에 담은 emitter는 해석하지 않는다. `--messages`·`--events`와 함께 쓸 수 없다.
- `generatedAt`은 추출 시각이고 `sourceModifiedAt`은 소스 파일의 수정 시각이다. 둘 다 그래프가 최신이라는 증거는 아니다.

규칙과 경계는 [에이전트 계약](docs/PHASE4-AGENT.md#bridge-facts)에 있다.

</details>

<details>
<summary><code>schema</code>: Room, JDBC, Exposed, jOOQ, SQLDelight, JPA, Spring Data</summary>

**Kotlin·Java 소스에서 읽는 것:** Room 어노테이션, `java.sql`이나 `javax.sql`을 import한 파일의 JDBC 호출, Spring `JdbcTemplate`·`NamedParameterJdbcTemplate`·`JdbcClient`, Exposed 테이블, jOOQ plain SQL, SQL 모양의 문자열 리터럴, SQLDelight `.sq`·`.sqm` 파일. Ktorm, jdbi, Criteria 문자열 경로는 지원하지 않는다. 찾은 것이 없으면 `"target": null`을 쓴다.

**JPA와 Spring Data:**

- 빌드·설정 파일에서 찾은 Hibernate 명명 전략(Spring Boot 3·4 또는 순수 Hibernate 6·7)에 따라 엔티티 매핑을 테이블·컬럼 이름으로 바꾼다. `--jpa-naming spring-boot-3|spring-boot-4|hibernate-6|hibernate-7`로 고정할 수 있다.
- 버전을 모르면 전략마다 달라지는 이름만 dynamic으로 남긴다. 사용자 정의 전략이나 전역 인용 설정이 있으면 모든 JPA 이름이 dynamic이다.
- 파생 질의 이름, `@Query`의 JPQL과 native SQL, 이름 있는 질의, 상속한 CRUD method, `EntityManager` 호출도 읽는다.
- 명명 규칙은 [실제 Hibernate 6·7의 스키마 export와 대조했다](experiments/jpa-persistence/README.md).

`--graph-file`이 현재 입력과 맞으면 저장소 호출마다 그 호출을 담은 method를 함께 기록한다. 이 문서를 `reach`나 `impact`에 `--persistence-facts <file>`로 넘기면 그 호출은 미해결 호출로 세지 않는다.

</details>

<details>
<summary><code>routes --role client</code>: Retrofit, Spring 클라이언트, <code>java.net.URL</code>, 직접 만든 래퍼</summary>

- **Retrofit:** Kotlin·Java의 동사 어노테이션을 `@HTTP`까지 읽는다. base URL은 지역 변수, property, 함수, Dagger/Hilt `@Provides`, Koin을 따라가 찾고 OkHttp가 쓰는 RFC 3986 규칙으로 합친다. 결과는 [Retrofit 2.12.0이 실제로 보낸 요청 기록과 일치한다](experiments/phase4-retrofit/README.md).
- **Spring:** `RestTemplate`, `RestClient`, `WebClient`, `@HttpExchange` interface. [Spring HTTP 클라이언트](docs/SPRING-CLIENTS.md)를 참고한다.
- **래퍼:** 직접 만든 HTTP helper는 isthmus `http-wrappers` v1 파일에 선언하고 `--wrappers`로 넘긴다. `"language": "kotlin"` 항목만 쓴다.
- **dynamic으로 남기는 것:** `@Url`, `@Path(encoded = true)`, 스캔한 소스로 값을 확정할 수 없는 상수(예: build flavor마다 따로 선언한 상수).
- **풀지 못한 base URL:** `pathAnchor: base`와 `baseRef`를 남긴다. isthmus workspace에서 `match.baseRefs`로 이을 수 있고, 그 수는 `unresolved-base-url:`로 센다.
- **URL을 바꾸는 interceptor:** 그 interceptor를 쓴다고 확인된 Retrofit 인스턴스의 base만 버린다. 어느 client에 붙는지 확인하지 못하면 모든 base를 버린다. 두 경우 모두 `url-rewrite-interceptors:`로 알린다.
- **그 밖의 클라이언트:** 직접 쓰는 OkHttp 호출이나 Ktor 등은 한계로 센다.

리터럴 URL에서는 사용자 정보, query, fragment를 떼고 비밀값이나 webhook처럼 보이는 부분을 가린다. 테스트 소스는 `--include-tests`를 줄 때만 포함한다. `--graph-file`을 주면 Retrofit 사실이 어노테이션을 선언한 interface method를 가리키므로 `impact`가 모든 호출자를 찾는다. JVM id를 붙이지 못한 사실은 `missing-route-usrs:`로 센다. 전체 규칙은 [변경 기록의 0.18.0](CHANGELOG.md)에 있다.

</details>

<details>
<summary><code>routes --role server</code>: Spring MVC와 WebFlux</summary>

처리기 매핑마다 `route-decl` 사실을 하나씩 낸다. `@RequestMapping`과 단축 어노테이션, controller의 `@HttpExchange`, 사용자 정의 메타 어노테이션, 물려받은 매핑, 저장소 안 기본 프로필의 context path를 다룬다. `--graph-file`이 현재 입력과 맞으면 어노테이션 값을 컴파일러가 상수를 이미 계산해 둔 bytecode에서 읽는다.

함수형 라우터, 다른 프로필, 프레임워크가 추가하는 route(`/error`, actuator, 정적 리소스)는 한계로 알린다. Spring actuator와 [대조한 기록](docs/SPRING-ROUTES.md)에서는 공개 Spring Boot 앱 3개와 합성 앱 2개 모두 정밀도가 100%였다.

</details>

<details>
<summary><code>impact --format language-traversal</code>과 <code>reach</code>: <code>isthmus trace</code>용 문서</summary>

여러 root를 한 번에 순회한다. 선언마다 거기에 닿는 모든 root, 최단 경로, 근거의 강도(`direct`, `bound`, `candidate`), 해석하지 못한 호출을 기록한다.

- `--dispatch direct|bound|candidates|all`로 따라갈 간선을 고른다. 기본값 `candidates`는 `FunctionN`이나 SAM 타입에 맞는 모든 람다로 퍼지지 않는다.
- 테스트 소스는 별도 프로그램으로 보고 `--include-tests`를 줄 때만 포함한다.
- `revision`은 `--revision`, snapshot에 저장한 라벨, Git `HEAD` 순으로 정한다. `HEAD`는 프로젝트 디렉터리에 커밋하지 않은 변경이나 추적되지 않은 파일이 없을 때만 쓰고, 아니면 생략한다.
- `graphRevision`은 그래프 내용의 해시다. 그래서 같은 snapshot에서 나온 정방향·역방향 문서는 같은 값을 갖는다.

콜백 처리, class hop 등 나머지 규칙은 [변경 영향](docs/IMPACT.md#isthmus-trace용-순회-문서-language-traversal-v1)에 있다.

</details>

<details>
<summary><code>--external-retentions</code>: Dart나 JavaScript가 부르는 처리기 보존하기</summary>

`isthmus retentions --for kartograph`(isthmus 0.8.0 이상)는 Dart나 JavaScript가 부르는 네이티브 처리기를 내보낸다. 이 파일을 평소 입력과 함께 `dead`, `query`, `snapshot`에 `--external-retentions <file>`로 넘긴다.

- 모든 JVM id가 그래프에 있어야 한다. 형식이 잘못됐거나 일치하지 않는 문서는 일부만 적용하지 않고 전체가 실패한다.
- 호출된 member와 그것을 감싼 타입을 보존한다. 형제 method는 보존하지 않는다.
- `dead --explain`은 `EXTERNAL_BRIDGE`와 함께 Dart·JavaScript 호출 위치, 채널, method를 보여 준다.
- 선택 사항인 provenance(wire version 1)는 snapshot, 병합, 보고서까지 그대로 따라가며, 출처가 낡았거나 지원하지 않는 형식이면 주의 문구를 붙인다. 원본 사실이 완전하거나 최신이라는 증명은 아니다.
- 파일은 심볼릭 링크가 아닌 일반 파일이고 16 MiB 이하여야 한다. provenance는 1 MiB, source header 256개, 한계 4,096개, 중첩 64단계로 제한된다. 파일을 다 쓴 뒤에 넘긴다.

</details>

## 결과를 안전하게 읽는 법

`unreachable`을 포함한 모든 진단은 넘겨준 입력에 대한 사실이다. **kartograph는 어떤 코드도 지워도 된다고 말하지 않는다.** reflection, JNI, 동적 등록, 빠진 variant나 classpath, 오래된 빌드 출력은 모두 답을 바꿀 수 있다. 코드를 고치기 전에 근거(`why`나 `dead --explain`), runtime 경로, 해당 variant의 테스트를 확인한다.

- [분석 한계](docs/LIMITATIONS.md)는 그래프가 보지 못하는 것을 설명한다.
- [SECURITY.md](SECURITY.md)는 로컬 입력을 다루는 방식과 보고서를 공개하기 전에 살펴볼 점을 설명한다.

<details>
<summary>runtime 동작과 선택 근거를 다루는 방식</summary>

- **reflection과 class 로딩:** method 내부, static helper, private·final instance helper를 거치는 값을 정해진 한도 안에서 추적한다. [실행 표본 5개](https://github.com/ictechgy/kartograph/blob/b7bcc1570d1adc851abf77be9f728f186ada1b9b/experiments/runtime-returns/README.md)에서 전에 놓치던 경로 3개를 찾아냈다. override할 수 있는 method와 알 수 없는 receiver는 미해결로 남는다. 다른 도구보다 정확하거나 빠르다는 뜻은 아니다.
- **라이브러리 타입을 거치는 호출**은 상속 관계에서 가능한 모든 override로 잇는다. 후보를 좁히는 작업은 아직 실험 단계다.
- **service 등록:** class 디렉터리와 `--service-resources`의 `META-INF/services` 항목은 provider를 보존한다.
- **호출 줄:** `query`의 직접 호출에는 호출자의 파일과 줄이 붙는다. bytecode에는 열 정보가 없다. 옛 snapshot은 이 근거가 없다고 알린다.
- **[compiler collector](docs/COMPILER-EVIDENCE.md)**(선택, 별도 빌드)는 상수 참조, 선택된 Dagger binding, 소스 사용 위치를 더한다. 새 enum 상수가 기존 default 분기로 흘러들 수 있는 곳을 찾는 [enum 확장 후보](docs/IMPACT.md#opt-in-enum-expansion-candidates)에도 쓴다.
- **[processor 귀속](docs/PROCESSOR-GENERATION.md)**(선택)은 어떤 annotation processor가 파일을 만들었는지 기록한다. 도달성은 바뀌지 않는다.
- **Android 입력:** [콜백](docs/ANDROID-CALLBACK-INPUTS.md)과 [layout resource](docs/ANDROID-RESOURCE-IMPACT.md)는 지원 범위가 각각 정해져 있다.
- **[index cache](docs/INDEX-CACHE.md)**(선택)는 바뀌지 않은 class의 사실을 재사용한다. 현재 입력 검사는 캡처할 때마다 다시 한다.

</details>

## 문서

| 문서 | 내용 |
|---|---|
| [변경 영향](docs/IMPACT.md) | 캡처, Git 비교, JSON 계약, 순회 |
| [MCP](docs/MCP.md) | 코딩 에이전트를 저장한 그래프에 연결하기 |
| [PR gate](docs/PR-CHECK.md), [도입 안내](docs/PHASE3-ADOPTION.md) | baseline, 예외 처리, 보고서, CI |
| [에이전트 계약](docs/PHASE4-AGENT.md) | `query` 출력, bridge-facts, 에이전트 skill |
| [분석 한계](docs/LIMITATIONS.md) | 분석이 보지 못하는 것 |
| [공개 표본](docs/PUBLIC-VALIDATION.md), [보존](docs/PHASE2-VALIDATION.md), [아키텍처](docs/PHASE5-VALIDATION.md) 검증 | 공개 표본과 fixture에서 측정한 결과 |
| [bytecode와 Kotlin metadata를 고른 이유](docs/DECISION-truth-source.md), [조사 기록](docs/RESEARCH.md) | 설계의 바탕이 된 실험과 출처 |
| [제품 범위](docs/PRD.md), [계획](docs/PLAN.md) | kartograph가 할 일과 하지 않을 일 |

## 개발

소스 checkout과 JDK 17 이상이 필요하다. 작업 절차는 [CONTRIBUTING.md](CONTRIBUTING.md)에 있다.

```bash
./gradlew test
./gradlew :koverVerify
./gradlew :cli:installDist   # cli/build/install/kartograph/bin/kartograph
Scripts/verify-cli-contract.sh
```

<details>
<summary>전체 검증 스크립트</summary>

```bash
Scripts/verify-fixture-corpus.sh
Scripts/verify-gradle-plugin-fixture.sh
Scripts/verify-agent-surface.sh
python3 -m unittest discover -s Scripts/tests -v
python3 Scripts/verify-runtime-corpus.py # Java/Kotlin 13건, JDK 17
python3 Scripts/verify-runtime-contracts.py # 차등 검사 6건, SDK Build Tools 35.0.0
python3 experiments/compiler-references/run.py # JDK 17
python3 experiments/dagger-bindings/run.py # JDK 17
python3 experiments/callgraph-precision/run.py # JDK 17
Scripts/verify-release-readiness.sh # clean build 두 번, publish하지 않음
```

</details>

## 라이선스

kartograph는 [MIT 라이선스](LICENSE)다. 함께 배포하는 의존성의 저작권과 라이선스 전문은 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)와 [`LICENSES/`](LICENSES/)에 있다.

이름은 **K**otlin + cartograph다. 자매 프로젝트 [cartograph](https://github.com/ictechgy/cartograph)는 Swift에서 같은 일을 한다.
