# HANDOFF

마지막 갱신: 2026-11-28. 작업 규칙은 [AGENTS.md](AGENTS.md), 분석 한계는 [LIMITATIONS](docs/LIMITATIONS.md)다.
2026-09-30 이전 원문은 [HANDOFF-HISTORY.md](HANDOFF-HISTORY.md)로 옮겼다. 그 안의 "진행 중"·재개 프롬프트는 현재 지시가 아니다.

## 현재 상태

- `VERSION`·CHANGELOG는 **0.26.0**(2026-11-03 준비)이다. 2026-11-04 GitHub Releases 조회 기준 최신 공개 Release는 **v0.25.0**이고
  v0.26.0 Release·Plugin Portal 게시는 확인하지 않았다. 게시 여부는 Release·Portal에서 따로 확인한다(태그·문서만으로 배포 완료가 아니다).
- 0.26.0 이후 `main`에는 release workflow 수정(#220–#222)과 #223이 있다.
- `[Unreleased]`는 PR #223(계열 9개 도구 보완)이다. 2026-11-10 `main`에 squash 머지됐다(c7c1049). 아직 release하지 않았다.
  - 라이브러리가 부르는 재정의(`Runnable.run`·`Comparator.compare`·외부 abstract callback·`Object` 계약)를 도달한 owner에서
    새 origin `libraryCallbackModel`로 잇는다. language-traversal은 이 간선을 `candidate`로 분류한다(owner-callback 아님).
    header 없는 외부 상위 타입 수는 query·snapshot 한계 `library-callback-headers:`로 센다(`dead` 출력에는 없다). 기본 `impact`는
    계층을 쓰지 않아 이 간선을 다른 간선처럼 따라간다.
  - resource XML의 class 이름 속성(`layout_behavior`·`<fragment class>`·menu action·preference `fragment`)과 namespace 기준
    상대 이름(`.Name`은 읽는 모든 속성에서 namespace 아래로 푼다. 런타임이 실제로 푸는 것은 CoordinatorLayout·Navigation뿐이라
    다른 속성은 넓게 보존될 수 있다).
  - SOURCE retention 어노테이션 class 보고 제외: count는 query·snapshot의 `source-retention-annotations:`, 정적 한계
    `SOURCE_RETENTION_ANNOTATIONS`는 dead text·JSON·plugin에 나오고, `--explain`은 숨긴 노드에 `not-reported` 줄을 더한다.
  - `@JvmOverloads` 생성 overload의 `synthesized` 표시는 같은 owner의 `@JvmOverloads` 원본에서 default 매개변수를 끝부터 뺀
    정확한 시그니처만(`@JvmStatic` bridge·직접 작성한 더 긴 같은 이름 함수 제외).
  - 인덱싱은 Android framework·라이브러리 callback 파생 간선을 dispatch 보강의 재구성에 함께 넣는다(출력 바이트 동일, 그래프
    재구성 1회 절약). performance 게이트가 1.0524배로 넘던 원인이었고 수정 뒤 1.0219배다.
  - CLI와 Gradle plugin의 dead `confidence` 규칙 공유(`FindingConfidences`), test 전용 도달 정책을 analysis로 이동.
  - `dynamicScope` 생산자 규칙과 isthmus 벡터 재벤더링(`c76e105`, `sql-relations` 추가).
  - 그 뒤 #226·#227(round 3)·#228(round 4: suspend inline 사본 `$$forInline` 표시, property 어노테이션 도달성)·#230(round 5:
    타입 어노테이션·record component 어노테이션 도달성)과 이 브랜치(round 6: Kotlin metadata 전용 타입 어노테이션 도달성)도
    `[Unreleased]`에 더해졌다(아래 브랜치 절).
- 리뷰: 이 환경에 GLM `packet-ask`가 없어 독립 Claude 리뷰로 대신했다(PR 본문 Verification에 명시). 지적 should-fix 3건과
  nit 5건을 반영했다.
- **index-cost baseline 이동(완료)**: #223 검토 중에는 고정 baseline 78153c3 대비 구조 계수·CLI 출력·semantic graph 차이를
  arm별 고정값으로만 허용하는 임시 delta가 있었다. 머지 직후 이 브랜치의 commit에서 `SOURCE_BASELINE`·`BASELINE`을 c7c1049로 옮기고
  `STRUCTURAL_DELTA_BASELINE`·고정값(`EXPECTED_PROFILE_COUNTS`·`EXPECTED_CLI`·`EXPECTED_SEMANTIC`)·`StructuralDeltaTest`를
  지웠다(33f8ce1·c10be0e와 같은 절차: delta 장치까지 제거하고 행의 `expectedContractDelta=false`·`exact-byte-comparison`은 유지).
  profile 계수·CLI 출력·semantic graph·raw payload는 다시 두 arm의 완전 동일 비교다. 엔진(index·core)을 바꾸지 않는 PR은 엔진 jar
  바이트가 같아 same-engine control로 통과한다. 다음에 의도적으로 구조를 바꾸는 PR은 같은 방식으로 임시 delta를 두거나 머지 뒤
  baseline을 다시 옮긴다(장치는 `git show c7c1049:Scripts/verify-index-cost.py`로 복원할 수 있다).
- **index-cost 임시 문구 delta(제거 완료)**: `feat/case2-routes-and-graph-quality`(#239)가 `graph`·`dead`의 한계 문구를 의도적으로 바꿔,
  c7c1049 대비 그 문구만 규칙으로 허용하는 임시 장치(`accepted_limitation_delta`)가 있었다. 머지 뒤 `fix/r2-review-high-and-p0`에서
  `SOURCE_BASELINE`·`BASELINE`을 병합 commit 93716ea로 옮기고 이 함수·`LIMITATION_DELTA*`·
  `test_only_the_intended_limitation_text_may_differ_from_the_baseline`을 지웠다. CLI 출력은 다시 두 arm의 완전 동일 비교다
  (행의 `expectedContractDelta=false`·`exact-byte-comparison`은 유지). 장치는 `git show 93716ea:Scripts/verify-index-cost.py`로 복원할 수 있다.

### 2026-11-28 브랜치 `ccr-37904670-hxdjsx`(8301442 기준, round 6)

PR #230(round 5)은 `main`에 squash 머지됐다(8301442). 이 브랜치는 그 위에서 다시 시작했다. 열린 Dependabot PR #229는 건드리지 않았다.
사용자 결정 항목(F2·N2·다음 후보 13 `EXTERNAL_RETENTIONS` 표기·Kotlin 본문 위치 TYPE 어노테이션을 세는 일)은 손대지 않았다.

- **Kotlin metadata 전용 타입 어노테이션의 도달성(다음 후보 12의 metadata 부분)**: kotlinc는 `@Target(AnnotationTarget.TYPE)` 어노테이션을
  `-Xemit-jvm-type-annotations` 없이는 class 파일이 아니라 metadata의 타입(`KmType.annotations`, kotlin-reflect `KType.annotations`가 읽는 곳)에만
  남긴다. 그래서 함수 매개변수·반환·receiver·context 매개변수·생성자 매개변수·property·상위 타입 인자에만 쓰는 어노테이션 class는 쓰여도
  class-only·private `dead` 모두 `unreachable`로 보고됐다.
  - 재현(kotlinc 2.4.21, base 8301442 설치본, `Entry#run` keep): 표본 k1(매개변수·반환·receiver·상한·타입 인자·vararg·생성자·property·
    상위 타입 인자·typealias·함수 타입 인자·BINARY·값 class/enum/중첩/배열·setter로만 쓰는 property·flexible 추론 타입)의 class-only 보고
    29개가 수정 후 7개(`InUnusedAlias NeverReached NeverUsed OnLambdaParam OnLocal OnUnreachedClassMember OnUnusedFun`, 쓰지 않는
    typealias·도달하지 않는 class와 그 member·어디에도 안 씀·본문 위치·안 쓰는 함수)다. private은 29 → 6(안 쓰는 public 함수는 진입점).
    k2(companion·context 매개변수·inline·data·enum·value class·suspend·interface default·abstract override·익명 object·지역 class·
    지역 delegated·중첩 어노테이션·바깥 타입 인자·`@JvmOverloads`)는 25 → 8(남는 것: companion의 private·`const`·`@JvmField` 경계 3,
    쓰지 않는 interface `K`와 그 어노테이션 2, 호출하지 않는 익명 object 함수, inline 함수, 지역 delegated property).
  - 수정(`KotlinTypeAnnotationEdges`, `KotlinMetadataEnricher`가 부른다): metadata 타입을 걸어 class의 상위 타입·타입 매개변수 상한은 그 class,
    함수의 상한·receiver·context 매개변수·매개변수(vararg 원소)·반환은 그 method, 생성자 매개변수는 그 생성자, property의 타입·receiver·context
    매개변수·상한·직접 작성한 setter 매개변수는 이 class의 getter·setter·backing field에서 어노테이션 class로 ANNOTATION, 값의 class(`KClass`·enum·
    중첩 어노테이션, 배열 안 포함)로 REFERENCE를 `kotlinMetadata` 출처로 낸다. 타입 인자, inner class 타입의 바깥 타입(`outerType`),
    typealias 약어(`abbreviatedType`)를 재귀 없이 걷는다(약어는 리뷰 S1로 더했다, 아래). flexible 상한은 걷지 않는다(표본 k7·k8에서 Java
    선언의 어노테이션은 두 경계에 함께 적혔다. 상한에만 있는 입력은 확인하지 못했다). 타입 매개변수 어노테이션은 kotlinc가 class 파일(property는 getter)에도 남겨 걷지 않는다. value class 내부 타입은
    class에서 잇지 않는다(그 property·생성자가 같은 타입을 가진다. class에서 이으면 round 5 nit 1처럼 class만 도달해도 숨는다). 같은 정점에서
    같은 대상·종류의 class 파일 간선이 이미 있으면 더하지 않고, 정점·대상·종류마다 한 번(weight 1)이다. 정점 `annotations` 목록에는 더하지
    않는다. compiler가 타입 성질을 적는 `kotlin/ExtensionFunctionType`·`ParameterName`·`ContextFunctionTypeParams`와 class가 없는 내부 표시
    `kotlin/jvm/internal/EnhancedNullability`·`EnhancedMutability`(compiler `JvmAnnotationNames`에 있는 이름. 후자는 표본에서 나오지 않았다)는
    잇지 않고, `kotlin/`로 시작하는 값 class(`Int::class`가 `kotlin/Int`로 적힌다)는 REFERENCE를 내지 않는다(외부 stub을 지어내지 않게).
    property 정점은 그 class에 있는 것만 쓴다(multi-file facade의 `const` field처럼 다른 class 정점은 존재를 확인할 수 없고, 없으면 외부 대상
    간선이 짝 없는 stub을 만든다). 기존 property 어노테이션 짝 계산은 같은 `propertyVertices`를 쓰도록 꺼냈을 뿐 결과가 같다. cache 형식(v10)은
    그대로이고 engine identity가 바뀌어 옛 항목을 재사용하지 않는다.
  - 남는 경계(LIMITATIONS·다음 후보 12(b)): inline 함수(선언 어노테이션과 같다. 표본 k3), property 정점이 그 class에 없는 경우(companion
    private·`const`·`@JvmField`, multi-file `const val`. k10 `OnMultiConst`), `-jvm-default=disable` interface default 함수를 구현 class 타입으로
    부른 경우(k10·k11: kotlinc는 선언 어노테이션을 `DefaultImpls` 본문에도 복사해 그쪽은 도달하지만 이 수정의 짝 정점은 interface 선언이다.
    `enable`·`no-compatibility`에서는 도달한다), 지역 delegated property·contract·class lambda metadata·폐기된 context receiver. 넓어지는 경계:
    property 정점 하나라도 도달하면(생성자의 field 쓰기 포함) 읽지 않는 property의 타입 어노테이션도 도달한다(k1 `OnUnreadProperty`. 같은
    자리 Java field 타입 어노테이션과 같은 규칙).
  - 회귀 테스트 `KotlinMetadataTypeAnnotationTest`(fixture `fixture/metadatatypeannotations`·`fixture/metadatatypemultifile`, 5개 중 2개는
    `KARTOGRAPH_KOTLIN_COMPILER_LIB` env-gated: context 매개변수와 `-Xemit-jvm-type-annotations` 중복, Java 선언에서 추론한 타입의 JSpecify·
    프로젝트 어노테이션과 `EnhancedNullability`)와 `TypeAnnotationReferenceTest`의 Kotlin 테스트(round 5에서 "보고된다"로 고정했던 `OnKotlinType`이
    이제 metadata 간선으로 도달). 변이 24개를 모두 잡는다: 수정 전체 제거(5개 실패), compiler 표시 필터·`EnhancedNullability` 항목·`kotlin/` 값
    건너뛰기·class 파일 중복 건너뛰기·타입 인자·바깥 타입·생성자·property·setter 매개변수·상위 타입·값 종류 5가지·상한·`toJvmInternalName`·
    context 매개변수·vararg·receiver·반환·중복 제거·class 밖 property 정점 거르기. `EnhancedNullability`·context 매개변수 변이는 env-gated
    테스트만 잡는다(CI에는 변수가 없어 skip, 로컬 실행). 처음 기록한 "`ArrayKClassValue` 가지는 kotlinc 2.4.21 표본에서 만들지 못했다"는
    틀렸다(`Array<T>::class` 값이 만든다. 리뷰 S2, 아래에서 테스트를 더했다).
  - index-cost: kartograph 자신의 class에는 metadata 타입 어노테이션이 `ExtensionFunctionType` 6·`ParameterName` 3뿐이다(모두 거른다).
    gradle-plugin은 AGP가 없어 build할 수 없어, AGP를 import하지 않는 30개 파일을 Gradle 9.8.2 API와 작은 stub 2개(`AndroidCompilerInputs`·
    `AndroidTasks`)로 kotlinc compile해 metadata를 덤프했다: `EnhancedNullability` 2개(거른다)뿐이다. AGP를 import하는 4개 파일의 추론 타입
    선언은 함수 지역 변수와 `Set<String>` 상수뿐이다(소스 확인). base·head 설치본의 `IndexEquivalenceProbe`(5개 root + 그 139개 class)는 raw
    payload 1,515개와 두 graph 형식이 같다(engine은 다르다). CI index-cost가 근거다.
  - 실제 라이브러리(base 8301442 대비, graph·stub graph NDJSON과 `-keep public class * { *; }` dead class-only·private): coroutines 1.8.0·
    kover 0.9.11·kotlin-metadata-jvm 2.4.21·postgresql 42.7.8·log4j-api 2.25.2는 모두 같다. stdlib 2.4.21은 graph·stub에 ANNOTATION
    6개(`kotlin/internal/NoInfer` 4·`Exact` 2, stdlib 소스의 `@NoInfer`·`@Exact`)가 더해진다. KGP 2.4.21(15,296 class)은 graph가 같고 stub
    graph에 외부 stub 6개(`JvmWildcard`·`JvmSuppressWildcards`·`NoInfer`·JSpecify `Nullable`·JetBrains `SystemIndependent`·IntelliJ `NlsSafe`)와
    ANNOTATION 28개가 더해진다(Java 선언에서 추론한 타입의 어노테이션은 대부분 lambda metadata라 걷지 않는다). dead는 일곱 라이브러리 모두 같다.
    stdlib을 `-keep public class kotlin.collections.** { *; }`로 좁히면 class-only 2073 → 2072(`kotlin/internal/Exact`, `MapAccessorsKt#getValue`의
    receiver 타입 인자)·private 214 → 212(`Exact`와 inline `filterIsInstance`의 반환 타입 인자 `NoInfer`)다. base에 없던 보고는 없다.
  - 로컬 검증(JDK 17, Gradle 9.8.2, `--max-workers=2`, `LC_ALL=C.UTF-8`): `:core`·`:index`·`:analysis`·`:export`·`:cli` test 실패 0(core 118·
    index 1063·analysis 263·export 270·cli 380. index는 env-gated 테스트 포함. core·analysis·export는 입력이 같아 Gradle up-to-date), `:cli:installDist`,
    `verify-cli-contract.sh`(`통과`)·`verify-agent-surface.sh`(`Agent surface verified`). 자기 분석(gradle-plugin을 뺀 5개 root): base·head 설치본의
    dead·private dead·cycles·rules·metrics 출력과 graph JSON·stub graph JSON이 바이트 동일하다(class-only 11개는 plugin만 쓰는 index class, 나머지 0).
    `python3 -m unittest discover -s Scripts/tests`는 641개 중 실패 5·오류 2로 알려진 환경 요인뿐이다(smoke gate 5개는 gradle-plugin class root
    부재, index-cost 2개는 `JAVA_TOOL_OPTIONS`. 그 변수를 빼고 JDK 17로 다시 돌리면 2개 모두 통과).
    시간: 이 환경은 부하 10~25에서 ABBA 측정이 크게 흔들렸다(자기 분석 `dead` wall 4.2~9.9초). `IndexCostProbe dead` 8라운드의 parse 단계(이 수정이
    도는 곳) 중앙값은 base 2,281ms·head 2,273ms였다. performance·index-cost 판정은 CI가 근거다.
  - CI만: `:gradle-plugin`·6개 root smoke gate·Android fixture·koverVerify(AGP 필요), performance·index-cost.
- **독립 리뷰(PR #231, head 5a946ec) 반영**: blocker 없음(소유 정점·값·compiler 표시 필터·결정성 확인, 거짓 간선과 숨은 미사용 class 없음).
  should-fix 2건·nit 3건을 리뷰어 표본(r1–r5·j1, kotlinc 2.4.21)으로 재현한 뒤 고쳤다.
  - S1: `typealias Id<T> = String`·`typealias Fn<T> = () -> Unit`을 `Id<@Phantom Int>`·`Fn<@OnPhantomFunType Int>`로 쓰면 어노테이션이 metadata
    약어(`abbreviatedType`)의 타입 인자에만 있다(펼친 타입에 T가 없다). 5a946ec는 약어를 걷지 않아 r1에서 둘 다 보고됐고, "kotlinc가 펼친 타입에도
    적는다"는 KDoc·HANDOFF·PR 설명이 이 모양에서 틀렸다. 이제 약어도 걷는다(쓴 그대로의 타입이고 중복 제거로 weight는 1이다). fixture에
    `Ignoring<@OnAbbreviationOnly Int>`를 더했다(약어 걷기를 빼면 `abbreviated -> OnAbbreviationOnly`에서 실패).
  - S2: `Array<ArrTarget>::class` 값은 `ArrayKClassValue`를 만든다. `WithValues`에 `Array<ArrayTypeValueOnly>::class`를 더했다(그 가지를 빼면
    `annotation value ArrayTypeValueOnly`에서 실패).
  - N1: PR 본문의 정책 문장을 고쳤다. 새로 도달하는 것은 metadata의 실제 사용으로 도달하는 어노테이션·값 class와, 그로부터 전이적으로 보존되는
    것(meta-어노테이션, 값 class의 상위 타입, 바깥 class 등)이다. "base에 없던 보고가 없다"는 `dead`에만 맞다. 새 간선은 package 의존이기도
    해서 타입에만 쓴 어노테이션으로 두 package가 서로 의존하면 `cycles --strict`가 새 cycle을 보고해 1로 끝날 수 있다(r5 `r5.a -> r5.b -> r5.a`).
    Java 선언에서 추론한 타입은 Kotlin 소스가 이름을 쓰지 않은 package 의존을 더할 수 있다. CHANGELOG 호환성 문장에 둘 다 적었다.
  - N2: CHANGELOG의 stub 출처에 Kotlin 코드가 직접 쓴 외부 TYPE 어노테이션(`@JvmSuppressWildcards`·`@UnsafeVariance`·Compose
    `@Composable () -> Unit`)을 더했다(KGP 새 stub 6개 중 `JvmWildcard`·`JvmSuppressWildcards`·`NoInfer`가 이 경우다).
  - N3: `collect`는 어노테이션을 먼저 모으고, 없으면 정점 ID를 만들거나 class 파일 간선 집합을 찾지 않는다(출력 불변).
  - 검증(리뷰 반영 head): 리뷰어 표본 r1은 5a946ec 대비 `Phantom`·`OnPhantomFunType`만 사라지고(남는 `StarArg`는 어디에도 안 씀), r2·r3은
    5a946ec와 같다. r5 `cycles --strict`는 base 0 → head 1(`r5.a -> r5.b -> r5.a`, 위 N1). 내 표본 k1–k3·k10(세 mode)·k11은 base에 없던 보고가
    없고 수가 이전과 같다. stub 모드에서 새 정점은 r3의 `java/lang/Integer`(사용자가 쓴 `java.lang.Integer::class` 값)뿐이고 compiler 표시·`kotlin/`
    값 stub은 없다. 새 테스트의 변이: 약어 걷기 제거·`ArrayKClassValue` 가지 제거가 각각 실패하고, 재구성한 `collect`에 다시 건 변이 12개(수정 전체·
    중복 건너뛰기·생성자·property·setter 매개변수·상위 타입·상한·context 매개변수·receiver·반환·중복 제거·class 밖 property 정점)도 모두 잡힌다.
    `:core`·`:index`·`:analysis`·`:export`·`:cli` test 실패 0(index 1063, env-gated 포함), `:cli:installDist`, `verify-cli-contract.sh`(`통과`)·
    `verify-agent-surface.sh`(`Agent surface verified`). 자기 분석 5개 root는 base와 dead·private dead·cycles·rules·metrics·graph JSON·stub graph
    JSON이 바이트 동일하다. `IndexEquivalenceProbe`(5개 root + gradle-plugin 대리 class 139개)의 raw payload 1,515개와 graph가 base와 같다.
    실제 라이브러리 일곱 개의 graph·stub graph·dead는 5a946ec 때 수치와 같다(약어 걷기가 더한 간선 없음). stdlib `kotlin.collections.**` keep은
    2072/212 그대로다.

### 2026-11-25 브랜치 `ccr-37904670-hxdjsx`(eaeffec 기준, round 5)

PR #228(round 4)은 `main`에 squash 머지됐다(eaeffec). 이 브랜치는 그 위에서 다시 시작했다. 열린 Dependabot PR #229는 건드리지 않았다.

- **타입 어노테이션·record component 어노테이션의 도달성(새 발견)**: 그래프 인덱서(`FactsVisitor`)는 선언·parameter 어노테이션만
  읽고 `RuntimeVisibleTypeAnnotations`·`RuntimeInvisibleTypeAnnotations`와 `Record` attribute의 어노테이션은 읽지 않았다(의존성 사용 검사
  `ExternalReferenceScanner`는 이미 읽는다). 그래서 `@Target(TYPE_USE)`·`@Target(TYPE_PARAMETER)`·`@Target(RECORD_COMPONENT)` 어노테이션
  class는 쓰여도 기본·private `dead` 모두 `unreachable`로 보고됐다.
  - 재현(javac 17, `Entry#run` keep, base eaeffec 설치본): field 타입·반환(CLASS retention)·매개변수·타입 매개변수·상위 타입·지역 변수·
    cast·`new`·`catch`·`throws`와 어노테이션 값 class를 쓰는 표본에서 class-only 보고가 `NeverUsed OnCast OnCatch OnFieldType OnLocal
    OnNew OnParamType OnReturnType OnSuperType OnThrows OnTypeParam OnUnusedMember OnlyInTypeAnnotationValue WithValue`였다. 수정 후
    `NeverUsed`(어디에도 안 씀)와 `OnUnusedMember`(도달하지 않는 member에만 붙음. 같은 자리의 선언 어노테이션과 같은 규칙이고 private
    모드에서는 그 member가 진입점이라 사라진다)만 남는다. `dead --explain class:p3/OnFieldType`은 base `unreachable`, 수정 후
    `Entry#run -> field:Holder#names -> OnFieldType`.
  - 수정: class·field·method의 `visitTypeAnnotation`, method 본문의 `visitInsnAnnotation`·`visitTryCatchAnnotation`·
    `visitLocalVariableAnnotation`, `visitRecordComponent`의 선언·타입 어노테이션에서 선언을 소유한 정점 → 어노테이션 class ANNOTATION 간선과
    값 class REFERENCE 간선을 낸다(기존 `annotationEdge`·`AnnotationValueVisitor`를 재사용해 잘못된 descriptor도 선언 어노테이션과 같이
    실패한다). 본문 위치는 그 method가, record component는 그 component의 field(같은 이름·descriptor의 private field)가 소유한다
    (`@Target(RECORD_COMPONENT)`만 허용한 어노테이션은 javac가 `Record` attribute에만 남긴다. javap 확인. 처음 구현은 record class에서
    이었다가 리뷰 nit 1로 고쳤다, 아래). 정점 `annotations` 목록에는 더하지 않는다. cache는 기존 간선 직렬화를 쓰고(형식 v10 그대로)
    engine identity가 바뀌므로 옛 항목을 재사용하지 않는다.
  - Kotlin: kotlinc 2.4.21은 기본 설정에서 타입 매개변수 어노테이션만 JVM 타입 어노테이션(method·class 타입 매개변수)으로 남긴다.
    `@Target(AnnotationTarget.TYPE)` 어노테이션은 함수 매개변수·반환·receiver·property·상위 타입 인자에서는 metadata `d2` 문자열에만
    남고(javap) `-Xemit-jvm-type-annotations`로 compile했을 때만 도달한다. 지역 변수 타입·cast(`as @A T`) 같은 본문 위치의 것은 그 옵션을
    써도 자기 class 파일 밖 어디에도(metadata 포함) 남지 않아 복원할 수 없다(리뷰 should-fix 1, 아래). 다음 후보 12.
  - 회귀 테스트 `TypeAnnotationReferenceTest`(javac 표본은 테스트 안에서 compile, Kotlin은 fixture `fixture/typeannotations`): 간선 16쌍,
    값 class REFERENCE, `annotations` 목록 불변, cache miss·hit 간선 동일, class-only·private 보고 집합, Kotlin 타입 매개변수 간선과
    metadata 전용 `OnKotlinType`이 남는 경계. 변이 10개를 모두 잡는다: 수정 전체를 되돌리면 두 테스트, class `visitTypeAnnotation`을 빼면
    `class:probe/Holder -> OnClassTypeParameter`, record component를 빼면 `Point -> OnComponentOnly`(그때는 class 소유), field는 `names -> OnField`,
    method는 `first -> OnReturn`과 Kotlin 테스트, 본문 명령·`catch`·지역 변수 visitor를 각각 빼면 `body` 단언, 값 visitor를 빼면
    `class value of a type annotation`, 타입 어노테이션을 `annotations` 목록에 넣으면 `names` 목록 단언에서 실패한다.
  - 적대 입력(base 설치본과 비교, 위치는 javap로 확인): Java 표본(lambda 본문·익명 class 본문의 지역 변수, `Map<String, List<@Deep String>>`,
    `String @A []`, `Outer.@A In`, 반복 어노테이션의 container와 원소, 중첩 어노테이션·enum·class 배열 값, interface default method 반환,
    정적 초기화 지역 변수, method reference 타입 인자, 쓰는/안 쓰는 private method, SOURCE retention, 도달하지 않는 class의 field)는 base가
    19개 class(어노테이션·값 class와 `NeverReached`)를 보고했고 수정 후 `NeverReached`·그 field의 `OnUnreachableClass`·안 쓰는 private method의 `OnPrivateUnused`만
    남는다(private 모드는 그 method 자체도 보고). Kotlin 표본(class·함수 타입 매개변수, 안 쓰는 함수의 타입 매개변수, property·receiver·
    상위 타입 인자의 TYPE 어노테이션)은 기본 compile에서 타입 매개변수 2개만 사라지고 TYPE 3개와 안 쓰는 함수의 것은 남는다.
    `-Xemit-jvm-type-annotations` compile에서는 안 쓰는 함수의 타입 매개변수 어노테이션만 남는다.
  - 실제 라이브러리(base eaeffec 설치본 대비): graph JSON은 KGP 2.4.21(15,295 class)·log4j-api·log4j-core 2.25.2·jdependency 2.13·
    coroutines 1.8.0이 바이트 동일, postgresql 42.7.8 +3 REFERENCE(receiver `@UnderInitialization(WrappedFactory.class)`의 값),
    checker-qual 3.49.5 +7 ANNOTATION(자기 `Nullable`), stdlib 2.4.21 +22 ANNOTATION(`kotlin/internal/OnlyInputTypes`)이다(노드 불변).
    `--include-external-stubs` postgresql은 외부 Checker Framework·JetBrains 어노테이션 stub 12개, 새 ANNOTATION 간선 1,372개·REFERENCE
    간선 3개가 더해지고 기존 ANNOTATION 간선 126개(JetBrains `@NotNull` 102·`@Nullable` 24)의 weight가 합 +208 는다(처음 기록한
    "ANNOTATION 간선 1,498개"는 weight만 바뀐 126개를 새 간선으로 센 값이었다, 리뷰 nit 3). 같은 stub 모드에서 log4j-api는 stub 1개·간선
    31개, log4j-core는 stub 1개·간선 76개, checker-qual은 간선 7개가 더해진다. `dead`는 `-keep public class * { *; }`로 일곱 라이브러리 class-only·private 모두 동일하다.
    stdlib을 `-keep public class kotlin.collections.** { *; }`로 좁히면 class-only 2074→2073·private 215→214이고 사라진 것은
    `kotlin/internal/OnlyInputTypes` 하나다(javap: 보존된 `CollectionsJDK8Kt#getOrDefault`의 `RuntimeInvisibleTypeAnnotations`
    `METHOD_TYPE_PARAMETER`). base에 없던 보고는 없다.
- **로컬 검증(7d7ec5e, JDK 17, Gradle 9.8.2, `--max-workers=2`, `LC_ALL=C.UTF-8`)**: `:core`·`:index`·`:analysis`·`:export`·`:cli` test
  실패 0(core 118·index 1057·analysis 263·export 270·cli 380. index는 `KARTOGRAPH_KOTLIN_COMPILER_LIB`를 주어 env-gated 세 mode 테스트도 실행했다.
  core·analysis·export는 입력이 같아 Gradle up-to-date), `:cli:installDist`, `Scripts/verify-cli-contract.sh`(`통과`)·
  `verify-agent-surface.sh`(`Agent surface verified`). `python3 -m unittest discover -s Scripts/tests`는 641개 중 실패 6·오류 2다. 5개는 smoke gate의 gradle-plugin class root 부재,
  오류 2개는 `JAVA_TOOL_OPTIONS`(빼고 JDK 17로 다시 돌리면 통과), 나머지 1개는 부하 42에서 실패한 0.3초 timeout 회수 테스트
  (`test_timeout_reaps_a_child_after_its_leader_has_already_exited`, 이 변경과 무관. 부하 18에서 단독 3회 통과). 자기 분석(gradle-plugin을 뺀 5개 root): cycles·rules
  `--strict` 0, private dead `--strict` 0, class-only dead는 plugin만 쓰는 index class 11개(round 4와 같은 목록)다. base 설치본과 이 head의
  dead·private dead·cycles·rules·metrics 출력과 `graph --format json`(SHA-256 앞 16자리 `4a591084ff7dc05d`)이 바이트 동일하다(kartograph
  class에는 타입 어노테이션이 없다). 엔진 jar가 달라 index-cost는 same-engine control이 아니며 CI가 근거다. `:gradle-plugin`·6개 root smoke
  gate·Android fixture·koverVerify는 AGP가 필요해 CI가 근거다.
- **독립 리뷰(PR #230, head 7d7ec5e) 반영**: blocker 없음(새 간선의 소유 정점, `annotations` 목록 불변, base에 없던 보고 없음,
  engine identity로 나뉜 cache, 결정적 출력, keep 규칙 동작 확인). should-fix 1건·nit 3건을 리뷰어 입력(j01–j09 javac 17, k07·k09
  kotlinc 2.4.21, k08 = k07 + `-Xemit-jvm-type-annotations`)으로 재현한 뒤 고쳤다.
  - should-fix 1(문서): k07·k08의 `val s: @OnLocal String = o as @OnCast String`에서 `OnLocal`·`OnCast` 이름은 두 compile 모두 자기 class
    파일에만 있고 metadata에도 없다(직접 확인). 두 build 모두 class-only·private에서 보고된다. "옵션 없이만 잃는다"·"metadata에만 있다"는
    이 위치에 거짓이어서 LIMITATIONS·CHANGELOG·다음 후보 12를 "함수 본문 위치는 옵션을 써도 어디에도 남지 않아 SOURCE retention처럼
    복원할 수 없다"로 고쳤다. 셀지는 11번·N2와 함께 결정으로 남겼다(새 `dead` 한계 줄은 더하지 않았다).
  - nit 1(record component 소유): 7d7ec5e는 record component 어노테이션을 record class에서 이었다. j08(`record Custom(@NoTargetCustomObj
    @RcCustomObj int a, @TuCustomObj String b)`, equals·hashCode·toString 직접 작성, 정적 `helper()`만 호출)에서 base class-only는 세
    어노테이션 class를 보고하고 7d7ec5e는 `Entry#run -> class:Custom -> NoTargetCustomObj`로 모두 숨겼다(`Custom#a`·accessor·생성자는 도달
    불가). 수정 후 소유 정점은 component의 field(`JvmNodeId.fieldId(owner, name, descriptor)`, field가 없으면 그래프 조립이 간선을 버린다)이고
    j08 class-only는 base와 같은 3개다. private은 base 2개(`RcCustomObj`·`TuCustomObj`) → 0개다: 비-private accessor가 private 모드 진입점이고
    `a()`가 field를 읽어 `RcCustomObj`가, `b()`의 반환 타입 어노테이션으로 `TuCustomObj`가 도달한다(같은 자리 선언 어노테이션과 같은 규칙).
    다른 리뷰어 입력의 보고는 7d7ec5e와 같고(j01–j07·j09·k07–k09 class-only·private), graph에서 바뀐 것은 j02·j07·j08 record의 class →
    어노테이션 간선이 component field 간선으로 옮겨진 것뿐이다(노드 불변). 회귀 테스트 `record component annotations follow the component
    field, not the record class`(j08 모양 + 생성하는 일반 record `Built`)는 7d7ec5e의 `ClassFileIndexer.kt`로 돌리면 `component field` 단언에서
    실패하고(첫 테스트도 `field:probe/Point#a:I -> OnComponentOnly`에서 실패), 수정 후 3/3 통과한다.
  - nit 2(weight): weight는 그대로 class 파일에 기록된 발생 횟수로 둔다(호출 명령 수를 세는 CALL 간선, 선언·parameter 어노테이션과 같은 규칙.
    타입 사용만 따로 빼면 같은 attribute 계열 안에서 규칙이 갈린다). 그래서 선언과 `TYPE_USE`를 함께 허용하는 어노테이션이 같은 선언에 두 번
    기록되거나 record component와 그 field에 함께 기록되면 기존 ANNOTATION 간선 weight가 는다(j05 `field:FieldDecl#g -> KeepField` 1→2,
    j08 `field:Custom#a -> NoTargetCustomObj` 2). weight는 `cycles`의 가장 약한 간선 선택과 DOT·CSV 출력에 쓰여 CHANGELOG·LIMITATIONS에 적었다.
  - nit 3: 위 실제 라이브러리 항목의 postgresql stub 수치를 고쳤다(1,372·3·126/+208, 직접 다시 셈).
  - 다시 잰 실제 라이브러리(eaeffec / 7d7ec5e / 이 head): graph JSON·stub graph JSON·`-keep public class * { *; }` dead(class-only·private)는
    7d7ec5e와 이 head가 일곱 라이브러리 모두 바이트 동일하고(이 라이브러리들에는 record가 없다), KGP graph JSON은 세 arm 모두 같다.
    stdlib `kotlin.collections.**` keep은 2074/215 → 2073/214 → 2073/214다.
  - 로컬 검증(이 head): `:core`·`:index`·`:analysis`·`:export`·`:cli` test 실패 0(core 118·index 1058·analysis 263·export 270·cli 380,
    env-gated 세 mode 테스트 실행, core·analysis·export는 up-to-date), `:cli:installDist`, `verify-cli-contract.sh`(`통과`)·`verify-agent-surface.sh`
    (`Agent surface verified`). 자기 분석은 현재 class root(이 head의 index class 포함)에서 eaeffec·7d7ec5e·이 head 세 설치본의 dead·private
    dead·cycles·rules·metrics 출력과 graph JSON(SHA-256 앞 16자리 `70242be234308339`)이 바이트 동일하다(class-only 11개·나머지 0).
    `python3 -m unittest discover -s Scripts/tests`는 641개 중 실패 5·오류 2로 알려진 환경 요인뿐이다(smoke gate의 gradle-plugin class root
    부재 5개, `JAVA_TOOL_OPTIONS` 오류 2개는 변수를 빼고 JDK 17로 다시 돌리면 통과. 이번에는 timeout 회수 테스트도 통과했다).
- **보고만 하고 손대지 않은 것**: Kotlin metadata 전용·본문 위치 타입 어노테이션(다음 후보 12), 외부 보존과 무관한 진단에 붙는
  `EXTERNAL_RETENTIONS` 표시(다음 후보 13, 출력 표기 결정 필요). 사용자 결정 항목(F2·N2·보존을 좁히는 후보·`main` root)은 그대로다.

### 2026-11-22 브랜치 `ccr-37904670-hxdjsx`(3bdb99d 기준, round 4, PR #228)

PR #227(round 3)은 `main`에 squash 머지됐다(3bdb99d). 이 브랜치는 그 위에서 다시 시작했고 PR #228로 올라갔다(d1125a8, 리뷰 반영
5996768, delta 리뷰 반영은 그 뒤 commit). Dependabot의 ASM·wrapper PR 4건은 사용자 결정으로 닫혔고 다시 들이지 않았다. 두 수정 모두
Kotlin metadata 근거만 쓴다. d1125a8의 첫 property 어노테이션 구현은 독립 리뷰에서 거짓 음성(B1)이 확인돼 아래처럼 다시 만들었다.
지금 출력은 base(3bdb99d)보다 줄어들기만 한다. 사라지는 finding은 compiler 산출물로 거짓임을 확인한 것(`$$forInline` 사본, 쓰이는
property의 어노테이션과 그 값 class)이거나, LIMITATIONS에 적은 backing field·상수 경계에 드는 것이다. 경계의 예: 생성자만 초기화하고
읽지 않는 property, data class의 생성 `equals` 등이 읽는 field(리뷰 delta S4의 a1·a8 표본에서 base가 보고하던 `OnInitOnly`·
`OnlyFromInitOnly`·`DataPropUnused`는 "읽지 않는 property" 기준으로는 맞는 보고였고 이제 숨는다).

- **suspend inline 사본 `name$$forInline`(리뷰 F3, 다음 후보 10)**: kotlinc는 public·protected·internal `suspend inline` 함수마다
  상태 기계 없는 private 사본 `<JVM 이름>$$forInline`을 같은 descriptor로 남긴다. inliner가 다른 class로 복사해 갈 본문일 뿐 호출되지
  않아, `--include-private-members`는 원본이 쓰여도 사본을 늘 `unreachable`로 보고했다(원본은 inline이라 원래 보고 대상이 아니다).
  - 재현(kotlinc 2.4.21, top-level·member·companion·object·`@JvmName`·value class mangled·`-impl`·internal `$main`·multi-file part·
    enum·sealed·inner·nested·interface companion 표본을 모두 쓰는 `Entry` keep): base CLI private 보고 5+12+17건이 모두 사본이었다.
  - 수정: 같은 owner metadata가 suspend inline으로 선언한 함수의 JVM 이름에 `$$forInline`을 붙이고 descriptor까지 같은 method만
    `synthesized`로 표시한다. metadata가 함수로 선언한 method는 제외한다. kotlinc는 사본과 JVM 시그니처가 같은 직접 작성 함수
    (`@JvmName("twice\$\$forInline")`·backtick 이름)를 platform declaration clash로 거부한다. 그러나 private suspend inline 함수에는
    사본이 없어 같은 이름·descriptor의 `@JvmName` 함수가 compile된다(리뷰 S2, javap로 직접 작성 본문 확인). 이 경우는 metadata 선언
    여부만이 가른다.
  - 수정 후 같은 표본의 private 보고는 사본 0건이다. descriptor가 다른 직접 작성 함수, Java class의 같은 이름, 위 private 경우는
    `synthesized`가 아니다. graph JSON에서 바뀐 노드는 사본의 `synthesized`뿐이다.
  - 회귀 테스트 `suspend inline copies for the inliner are compiler output while authored lookalikes stay reportable`(fixture
    `fixture/suspendinlinecopy`, Java lookalike는 테스트 안 javac). 두 guard는 kotlinc 입력으로 각각 가를 수 있다(round 4 첫 기록의
    "가를 수 없다"는 틀렸다): metadata 선언 검사를 빼면 private suspend inline 옆의 `@JvmName` 함수에서, suspend inline 원본 검사를 빼면
    inline 함수 안 익명 object의 public `run$$forInline`(원본 `run`은 inline이 아니다)에서 실패한다. 호출을 빼면 `top-level copy`에서
    실패한다.
- **property 어노테이션의 도달성(새 발견, 리뷰 B1·S1 반영)**: compiler는 property 대상 어노테이션을 property가 아니라 호출되지 않는
  합성 method `get<Name>$annotations`(metadata `syntheticMethodForAnnotations`)에 기록한다. 그래서 쓰이는 property에만 붙은 프로젝트
  어노테이션 class가 기본(class-only) `dead`에서 `unreachable`로 보고됐다(private 모드는 public `$annotations`를 외부 진입점으로 보존해
  대부분 숨겼다. 두 모드가 어긋났다).
  - d1125a8의 첫 구현은 getter·setter·field에서 합성 method로 REFERENCE 간선을 이었다. 리뷰 B1: 모든 method에 있는 method→owner
    간선 때문에 합성 method가 `I$DefaultImpls` class를 도달시키고, 기존 SyntheticClass 처리(합성 class → 모든 method)가 쓰이지 않는
    default 본문 사본(`I.access$…$jd`를 거쳐 임의 코드)과 다른 property의 합성 method까지 도달시켰다. 리뷰 fixture(읽는 abstract
    property `used`, 읽지 않는 sibling, `OnlyInUnusedDefault`만 만드는 default 본문)에서 class-only 보고는 base `AUnusedSibling·AUsed·
    OnlyInUnusedDefault`, d1125a8은 `-jvm-default=enable`·`disable`에서 없음(거짓 음성 2건), `no-compatibility`에서 `AUnusedSibling·
    OnlyInUnusedDefault`였다. 리뷰 S1: 두 위치를 모두 후보로 둔 간선이 `graph --include-external-stubs`에서 없는 method
    (`I#getUsed$annotations`, `I$DefaultImpls#…`)의 가짜 stub을 만들었다. 둘 다 재현했다.
  - 다시 만든 수정: 합성 method로는 간선을 두지 않는다. metadata 보강은 property 정점(getter·setter·이 class의 backing field)과 합성
    method의 짝을 class 사실의 내부 짝 간선(`kotlinMetadata` 출처, 대상이 method인 ANNOTATION. 다른 생산자는 ANNOTATION을 class로만
    낸다)으로 남긴다. 모든 class를 모은 조립 단계(`PropertyAnnotationHolders.attach`)가 짝을 지우고, 합성 method가 class 파일에 남긴
    어노테이션 간선과 어노테이션 값의 class 참조를 `kotlinMetadata` 출처로 property 정점에 옮긴다(합성 method owner와 descriptor
    형식 참조는 옮기지 않는다). 짝은 기존 간선 직렬화로 cache에 저장되므로 cache 형식(v10, 고정 fixture 테스트)은 그대로다. interface
    합성 method 위치는 metadata `hasMethodBodiesInInterface`·`isCompiledInCompatibilityMode`로 정한다(`!본문 || 호환`이면 `DefaultImpls`,
    javap로 세 mode와 `@JvmDefaultWithoutCompatibility` 확인).
  - 수정 후 리뷰 fixture class-only 보고는 세 mode 모두 `AUnusedSibling·OnlyInUnusedDefault`(`AUsed` 사라짐), private은 세 mode 모두
    없음(읽지 않는 public property와 public default 본문은 private 모드의 외부 진입점이다. base도 `disable`·`no-compatibility`에서
    없음). stub 모드 graph는 base와 노드가 같고 간선만 getter→어노테이션 2개가 더해진다. 그 밖의 표본(getter 전용·backing field·
    top-level·extension·`lateinit`·`by lazy`·`@JvmField`·setter로만 쓰는 property·companion getter·object·multi-file·interface·nested
    interface·override·`@get:JvmName`·`@property:`·BINARY·어노테이션 값 `KClass`·중첩 어노테이션·enum 값)은 d1125a8과 같은 결과이고,
    어노테이션 값으로만 쓰는 class(`OnlyInPropertyValue` 등)도 이제 도달한다.
  - 남는 보고: 도달하지 않는 owner·interface의 property, 읽지 않는 property(함수 어노테이션과 같은 규칙), companion object의
    private·`@JvmField`·`const` property처럼 backing field가 바깥 class에 있고 companion에 accessor가 없는 경우, typealias 어노테이션.
    앞의 둘은 맞는 보고이고 뒤의 둘은 LIMITATIONS에 적은 남은 거짓 양성이다(`dead` 출력에 세는 한계 줄은 없다. 리뷰 N2, 기존 동작).
  - 넓어지는 경계(LIMITATIONS): backing field에 도달 가능한 접근이 하나라도 있으면(생성자·정적 초기화의 쓰기, data class가 생성한
    `equals`·`hashCode`·`toString`·`copy`·`componentN`의 읽기, `const val`의 상수 owner 보존) 읽지 않는 property의 어노테이션과 그 값
    class도 도달한다(`@field:` 대상과 같다).
  - 회귀 테스트 `annotations of a used Kotlin property are reachable from the property, not through its synthetic holder`(fixture
    `fixture/propertyannotations`: 위 형태와 B1의 `Gauge`(DefaultImpls), `@JvmDefaultWithoutCompatibility` `Plain`(interface 자신),
    extension, 어노테이션 값, cache miss·hit 비교)와 env-gated `property annotations follow the holder owner of every jvm-default mode`
    (`KARTOGRAPH_KOTLIN_COMPILER_LIB`가 있을 때 리뷰 fixture를 세 mode로 `K2JVMCompiler` 컴파일. CI에는 변수가 없어 skip, 로컬에서 실행).
    변이 11개를 모두 잡는다(`mutants`는 focused suite, env-gated 테스트 포함): 짝 해석을 빼면(B1과 같은 결과) 두 테스트 모두,
    interface를 늘 `DefaultImpls`로 보면 `no-compatibility`·`interface without DefaultImpls`, 늘 interface 자신으로 보면 `disable`·
    `interface through DefaultImpls`, d1125a8처럼 합성 method로 간선을 이으면 `disable`(보고 없음)·`getter`, 합성 method owner 참조를
    옮기면 `DefaultImpls stays unreached`, descriptor 형식을 옮기면 `receiver type…`, REFERENCE를 옮기지 않으면 `annotation value`, 짝
    간선을 지우지 않으면 `no property edge reaches a synthetic holder`에서 실패한다. `$$forInline` 쪽 변이 3개는 위 항목과 같다. 수정 후
    `CompilerErasedUseTest` 8/8(env-gated 1개 실행), `ClassFactsAttributeCompatibilityTest` 3/3(cache v10 고정 바이트 그대로).
- **delta 리뷰(5996768) 반영**: should-fix 4건·nit 3건을 리뷰어 입력 a1–a13(a3·a9는 세 `-jvm-default` mode)으로 직접 재현한 뒤
  고쳤다.
  - S1: 어노테이션 class의 `@property:` 매개변수 합성 method는 세 mode 모두 `Tagged$DefaultImpls`에 있다(javap). 5996768은 `Tagged#…`로
    짝을 만들어 조용히 버렸다. 수정 후 a3의 `A8AnnoParam`이 base·5996768에서는 class-only·private 모두 보고되고 이 head에서는 사라진다
    (`Entry#run -> Tagged#v()I -> A8AnnoParam`).
  - S2: multi-file `const val`의 field는 facade(`Util.MF_CONST`)에만 있고 part에는 합성 method만 있다(javap). part의 `const` property는
    facade field와 잇고, 다른 class 정점이라 존재 확인은 조립 단계가 한다. a5 `MfConst`·a11 `MfConst2`가 사라진다(`field:a5/Util#MF_CONST:I
    -> MfConst`, 일반 top-level `const val`과 같아진다). companion의 바깥 class field는 정적 초기화 쓰기 때문에 경계가 더 넓어져 다음 후보
    11로 남겼다.
  - S3: CHANGELOG의 "index cache 형식 10→11"은 사실이 아니어서 지웠다(`VERSION = 10` 그대로).
  - S4: 경계를 "backing field에 도달 가능한 접근이 하나라도 있으면(생성 data class member 포함) 그 property의 어노테이션이 도달한다"로
    고쳐 적었다(a1 init-only, a8 data class `DataPropUnused`는 base가 보고하던 맞는 보고를 이 경계로 숨긴다. 위 첫 문단).
  - N1: 짝의 property 정점·합성 method가 없으면 세지 않고 버린다(LIMITATIONS 한 줄). N2: `-jvm-default=disable`에서 쓰이는 호환
    bridge가 bytecode로 `DefaultImpls`에 닿아 sibling 어노테이션이 숨는 기존 경로를 LIMITATIONS에 적었다(base와 같다). N3: 옮긴
    ANNOTATION 간선은 정점 `annotations` 목록에 더하지 않는다(그 목록은 class 파일 member 어노테이션이고 keep 규칙 `@Annotation`
    member 조건·framework 어노테이션 보존이 읽는다). CHANGELOG·LIMITATIONS에 적었다.
  - 리뷰어 입력 전체에서 이 head는 5996768보다 `A8AnnoParam`(a3 세 mode, class·private)·`MfConst`(a5)·`MfConst2`(a11)만 덜 보고하고,
    base에 없는 보고는 없다. stub 모드 graph(a1·a2·a3 세 mode·a5·a8·a11)는 base와 노드가 같고 더해진 간선은 모두 class로 가는
    `kotlinMetadata` 간선이다.
  - 테스트: 기존 fixture에 `Tagged`(`@property:OnAnnotationParameter`), top-level·multi-file `const val`(`PropertyAnnotationConstants`
    facade)을 더하고 dead 단언을 `DefaultRetention`(상수 owner 보존 포함)으로 바꿨다. env-gated 세 mode 테스트에 어노테이션 class 경우를
    더했다. 5996768 production code로 돌리면 `annotation class parameter`와 env-gated `disable`(`AParam` 보고)에서, S1 수정만 되돌리면
    같은 두 곳에서, S2 수정만 되돌리면 `multi-file const field in the facade`에서 실패한다.
- **실제 라이브러리 비교(base 3bdb99d / 5996768 / 이 head, public API keep)**: base→이 head의 `dead`는 coroutines 1.8.0
  class 0→0·private 24→5(사라진 19건 모두 `$$forInline`), stdlib 2.4.21 1744→1744·30→30, kover 0.9.11 0→0·0→0, KGP 2.4.21(15,296 class)
  49→49·132→132이고 base에 없는 보고는 없다. 5996768과 이 head의 `dead` 출력은 네 라이브러리 모두 같다. graph JSON은 `forInline`·
  `kotlinMetadata`가 든 줄을 뺀 나머지가 세 arm에서 SHA-256이 같고, base 대비 바뀐 것은 coroutines 사본 19개의 `synthesized`와 property
  정점→class 간선뿐이다(coroutines +12, stdlib +231(ANNOTATION 216·REFERENCE 15), kover +0, KGP +61). 5996768 대비 더해진 간선은
  coroutines 1·stdlib 7·KGP 1개로, 모두 multi-file `const` field(`FlowKt`·`MathKt`)나 어노테이션 class 매개변수(`kotlin/Metadata#bv` 등)에서
  나간다. 합성 `$annotations` method로 가는 간선은 없다(d1125a8은 +65·+174·+4·+635였다).
- **로컬 검증(JDK 17, Gradle 9.8.2, `--max-workers=2`, `LC_ALL=C.UTF-8`)**: `:core`·`:index`·`:analysis`·`:export`·`:cli` test 실패 0
  (core 118·index 1055·analysis 263·export 270·cli 380. index는 `KARTOGRAPH_KOTLIN_COMPILER_LIB`를 주어 env-gated 세 mode 테스트도
  실행했다. skip은 외부 입력 assumption이고 core·analysis·export는 입력이 같아 Gradle up-to-date), `:cli:installDist`,
  `Scripts/verify-cli-contract.sh`(통과)·`verify-agent-surface.sh`(`Agent surface verified`). `python3 -m unittest discover -s
  Scripts/tests`는 641개 중 실패 5·오류 2로 round 3과 같은 환경 요인이다(smoke gate 5개는 gradle-plugin class root 부재, index-cost 2개는
  `JAVA_TOOL_OPTIONS` 때문이며 빼고 JDK 17로 다시 돌리면 통과). 앞서 부하 20 이상에서 한 번 실패한 0.3초 timeout의 process-group
  회수 테스트(`test_timeout_reaps_a_child_after_its_leader_has_already_exited`, 이 변경과 무관)는 이번 전체 실행에서 통과했다. 자기
  분석(gradle-plugin을 뺀 5개 root): cycles·rules `--strict` 0, private dead `--strict` 0, class-only dead는 plugin만 쓰는 index class
  11개(round 3과 같은 목록)다. base 빌드와 이 head의 `graph --format json`(SHA-256 앞 16자리 `87f1eee3c15da934`, delta 리뷰 반영 뒤
  입력 class 기준)·class-only dead·metrics 출력이 바이트 동일하다(kartograph class에는 `$annotations`·`$$forInline` method가 없다). 그래서 index-cost 고정 입력의 출력도 같을
  것으로 본다(엔진 jar가 달라 same-engine control은 아니다. CI가 근거).
- **보고만 하고 손대지 않은 것**: F2(`@JvmOverloads` 등 생성물로 숨긴 노드의 `dead --explain`에 `not-reported` 이유 줄)는 출력 계약
  결정이 필요해 그대로다. `$$forInline` 사본도 같은 모양(`unreachable`만)으로 설명된다. companion 바깥 class field·typealias 어노테이션과
  그 한계를 `dead` 출력에 세는 일(N2)은 아래 다음 후보 11에 남겼다.

### 2026-11-22 브랜치 `ccr-37904670-hxdjsx`(5c52008 기준, round 3)

PR #226은 2026-11-16 `main`에 squash 머지됐다(5c52008). 이 브랜치는 그 위에서 다시 시작했고 PR #227로 올라갔다(0be712d까지).
그 뒤 독립 리뷰 F1 수정이 더해졌다.

- **suspend `@JvmOverloads` 생성 overload 계산 오류(#223 회귀 범위, 미release)**: `KotlinMetadataEnricher.generatedOverloads`가 JVM
  인자 수에서 value parameter 수를 뺀 나머지를 모두 앞쪽(receiver) 인자로 셌다. suspend 함수는 compiler가 JVM 인자 끝에
  `Continuation`을 붙이므로 위치가 한 칸 밀려 생성 overload `fetch(I, Continuation)` 대신 `fetch(II)`를 계산했다.
  - 재현(수정 전 CLI, kotlinc 2.4.21로 컴파일한 `@JvmOverloads suspend fun fetch(id: Int, retries: Int = 3)`, 같은 파일의 쓰이지
    않는 `@JvmOverloads fun Int.fetch(scale: Int = 1): Any`, 비교용 비-suspend `plain`, `fetch`·`plain`을 부르는 `Entry`를 keep): `dead`가
    `unreachable method:p/S2Kt#fetch(ILkotlin/coroutines/Continuation;)Ljava/lang/Object;`(생성물)를 보고하고, 쓰이지 않는 직접 작성
    확장 함수 `fetch(II)Ljava/lang/Object;`는 생성물로 잘못 표시돼 보고하지 않았다. 같은 형태의 비-suspend `plain(I)`은 #223 이후
    보고되지 않는다.
  - 수정 후 같은 입력: `unreachable method:p/S2Kt#fetch(II)Ljava/lang/Object; S2.kt:7` 한 줄만 남는다(생성 suspend overload 1건
    감소, 숨던 직접 작성 함수 1건 증가). 생성 overload는 #223과 같은 근거(원본·생성물의 `kotlin/jvm/JvmOverloads` + metadata에
    원본만 있음)로 `synthesized`이며 새 한계는 없다. context parameter·extension receiver·suspend를 함께 쓴 함수도 수정 후 보고가 없음을
    같은 방식으로 확인했다.
  - 회귀 테스트 `CompilerErasedUseTest`의 `JvmOverloads keeps the trailing continuation of suspend functions`(test source set을
    compiler가 만든 실제 class, fixture `fixture/jvmoverloadssuspend`): 수정 전 첫 단언에서 실패, 수정 후 통과.
  - 자기 분석 입력(5개 root)의 `graph --format json`은 수정 전후 SHA-256이 같다(`761037a5…`). kartograph 소스에는 suspend
    `@JvmOverloads`가 없어 index-cost 고정 입력의 출력도 바뀌지 않을 것으로 본다(엔진 jar는 달라 same-engine control은 아니다. CI가 근거).
- **독립 리뷰 F1(같은 함수의 mangled 이름, 미release #223 범위)**: `generatedOverloads`는 생성 overload 이름을 원본 JVM 이름에서
  가져왔다. value class 매개변수로 이름이 `name-hash`로 바뀐 원본은 생성 overload마다 다른 hash 이름을 받는다(kotlinc 2.4.21:
  `vc-zyo9C5M(IIILContinuation;)`의 생성물은 `vc-qPW8dFk(IILContinuation;)`·`vc-6pm1oMU(ILContinuation;)`).
  - 재현(리뷰 fixture fx5·fx6을 다시 컴파일, `Entry` keep): 원본 이름으로 계산한 `vc-zyo9C5M(IILContinuation;)`이
    `@JvmName("vc-zyo9C5M") @JvmOverloads suspend fun other(a: Int, b: Int = 0)`(쓰이지 않음)의 원본과 같아 `dead`에서 숨었다.
    비-suspend fx6(`vc-qPW8dFk(II)I`)도 같다(이번 round 이전부터의 동작). fx3에서는 mangled 원본의 생성 overload가 계속 보고된다.
  - 수정: Kotlin 이름 뒤에 `-hash`가 붙은 원본(`jvmName != kotlinName`, `jvmName != "$kotlinName-impl"`, `"$kotlinName-"` 접두)은 생성
    overload를 계산하지 않는다. value class 멤버 `-impl`, `@JvmName` 이름, internal `$module`, `-`가 든 backtick 이름은 생성
    overload가 같은 이름이라(kotlinc로 확인) 계속 알아본다.
  - 수정 후: fx5에 `unreachable method:vcd/XKt#vc-zyo9C5M(IILkotlin/coroutines/Continuation;)Ljava/lang/Object; X.kt:5`, fx6에
    `unreachable method:vcd/YKt#vc-qPW8dFk(II)I Y.kt:4`가 더해진다(숨던 직접 작성 함수 각 1건). mangled 원본의 생성 overload는 전후
    모두 보고된다(fx3 2건, fx5·fx6 각 2건). 보고가 늘어나는 보수적 방향이며 LIMITATIONS에 그 경계를 적었다. `@JvmName`·internal·
    backtick 표본은 `dead` 출력과 `synthesized` 표시가 그대로다.
  - 회귀 테스트 `JvmOverloads does not derive overload names from a mangled original`(fixture `fixture/jvmoverloadsmangled`):
    guard를 빼면 `authored suspend original named like the mangled original`에서, `-impl` 예외를 빼면 `generated value class member
    overload`에서 실패한다. 수정 후 suite 5/5 통과.
  - kartograph 자신의 `@JvmOverloads` 함수 3개(`enrich`·`javaCompile`·`kotlinCompile`)는 suspend도 mangled도 아니어서 이 guard가
    걸리지 않는다. 따라서 index-cost 고정 입력의 출력은 같을 것으로 본다(CI가 근거).
- **CI 고정 정리(다음 후보 6)**: `actions/setup-java`를 v6.3.0(`d1374f8`, `git ls-remote`로 확인)으로 14곳 모두 올렸다. v6.2.0과의
  `action.yml` 차이는 `problem-matcher` 기본값 true→false뿐이다(Java 컴파일 오류·uncaught exception 로그의 GitHub annotation이 기본으로
  꺼진다. 로그와 step 실패는 그대로이고 어느 job도 annotation을 판정에 쓰지 않는다). `actions/upload-artifact` 고정 11곳(ci.yml 10,
  release.yml 1)에 `# v7.0.2` 주석을 달아 모든 `uses:` 줄에 tag 주석이 있다(`cf430e0` = v7.0.2 = v7 확인).
- **역방향 wrapper 전환 테스트(다음 후보 6)**: `test_each_committed_transition_is_accepted_forward_and_rejected_in_reverse`가 실제
  `REVIEWED_WRAPPER_TRANSITIONS`의 쌍마다 정방향 정렬과 역방향(9.8.2→9.8.1 등) `build-tool-identity-mismatch` 거부를 확인한다. 집합에
  `("9.8.2", "9.8.1")`을 더한 사본에서 실패함을 확인했다.
- **로컬 검증(JDK 17, Gradle 9.8.2, `--max-workers=2`)**: `:core`·`:index`·`:analysis`·`:export`·`:cli` test 실패 0(core 118·index 1051·
  analysis 263·export 270·cli 380, skip 19는 collector·AGP 등 외부 입력이 없을 때의 assumption), `:cli:installDist`, `Scripts/verify-cli-contract.sh`(`LC_ALL=C.UTF-8`)·
  `verify-agent-surface.sh` 통과, `test_release_workflow`(31)·`test_index_cost_wrapper`(13) 통과, workflow YAML 7개 파싱.
  `python3 -m unittest discover -s Scripts/tests`는 641개 중 실패 5·오류 2로 main과 같은 환경 요인이다(smoke gate 5개는 gradle-plugin
  class root 부재, index-cost 2개는 `JAVA_TOOL_OPTIONS` — 이 변수를 빼고 JDK 17로 두 테스트를 다시 돌리면 통과).
  자기 분석은 gradle-plugin을 뺀 5개 root로만 돌렸다: cycles·rules `--strict` 0, private dead 0, class-only dead는 plugin만 쓰는
  index class 11개(수정 전과 같은 목록)와 plugin keep 규칙 미일치다. 6개 root smoke gate·`:gradle-plugin`·Android fixture·koverVerify
  (root 집계가 gradle-plugin을 포함)는 AGP가 필요해 CI가 근거다.
- **보고만 하고 손대지 않은 것**:
  - Dependabot #210·#211·#214는 테스트 전용 `legacyAsm(...:9.10.1)` 핀을 9.11.1로 올린다(이 핀은 9.11 이전 ASM 회귀 테스트 입력이라
    올리면 테스트 의미가 사라진다). Dependabot `ignore`는 의존성 이름·버전으로만 걸러 같은 좌표의 실제 ASM 갱신까지 막고, 파일 단위
    `exclude-paths`를 쓰려면 핀을 별도 script로 옮겨야 하며 Gradle `apply(from=…)` script에 대한 동작을 여기서 검증할 수 없다.
    설정은 바꾸지 않았다. PR을 닫을 때 이유를 남기는 쪽을 권한다. #213 wrapper 갱신은 이미 main에 있다.
  - `suspend fun main()`·`fun main()`은 보고에서만 빠지고 root는 아니다. 그래서 keep 규칙 없이 돌리면 `main`만 부르는 함수가
    보고된다(kotlinc 표본으로 확인). root로 삼으면 보존이 넓어지는 정책 변경이라 사용자 결정으로 남긴다.

### 2026-11-15~16 브랜치 `ccr-37904670-hxdjsx`(d133c52 기준, PR #226, 2026-11-16 머지 5c52008)

PR #226의 원격 head와 이 브랜치의 차이는 `git log origin/ccr-37904670-hxdjsx..HEAD`로 확인한다. 41ac472(1차 리뷰 반영)의 CI는
`Android fixtures and release metadata`만 실패했다(아래 host ASM 문제). 그 수정과 2차 리뷰(N1·S1'·nit) 반영이 그 위에 있다.

- **TestKit daemon 정리 flake 원인과 수정**: main CI `compatibility (17)`(d133c52, job 129974581927)에서
  `OwnedTestKitHomeTest > failed build ... awaits its owned daemon`이 45행 `Expected value to be false`로 실패했다.
  - 근거: TestKit daemon은 테스트 JVM의 직접 자식이고(로컬에서 `parent()`로 확인) `onExit()`는 JDK의 reaping completion을
    돌려준다. 그래서 `close()`가 정상 반환하면 daemon은 이미 회수돼 45행이 실패할 수 없다. 즉 CI에서는 `close()`가 **던졌다**.
    실패 경로에서는 `use`가 그 예외를 `UnexpectedBuildFailure`의 suppressed로만 남기고 테스트가 출력하지 않아 원인이 사라졌다
    (실패 테스트 XML artifact는 이 환경에서 blob 저장소가 막혀 받지 못했고, 받아도 suppressed는 없다).
  - 결함: `close()`가 daemon 종료를 정상 경로에서만 보장했다. 정상 stop 전에 JVM 사이 `startInstant`를 비교해 실패하면 stop
    자체를 건너뛰었고(Linux JDK 17은 startInstant를 JVM마다 한 번 읽은 `/proc/stat` btime으로 계산함을 로컬에서 확인 — 시계가
    보정되면 같은 프로세스도 초 단위로 달라진다), stop client 실패·40초 초과·daemon 종료 10초 초과에는 소유 daemon을 그대로 둔 채
    예외만 던졌다. `gradle --stop`은 아무것도 멈추지 못해도 0으로 끝날 수 있다.
  - CI가 어느 분기를 탔는지는 증거가 없어 확정하지 못했다. 로컬에서는 stop 응답 후 daemon 종료가 34~372ms(부하 15~20, 4 vCPU)라
    10초 기한을 넘기려면 runner 정지 수준의 지연이 필요하다. 같은 JVM에서 뒤이은 3개 daemon 테스트가 통과했으므로 지속적인
    btime 어긋남은 아니다.
  - 수정(`OwnedTestKitHome`): 소유 확인은 이미 소유로 확인한 daemon이거나 **이번 빌드 직전 `children()` 스냅샷에 없던** 테스트
    JVM의 살아 있는 자식 handle로 하고(리뷰 S1: 테스트가 띄운 프로세스나, 빌드 사이에 다른 fixture가 띄운 daemon은 소유가
    아니다), 이후 비교는 같은 JVM handle로만 한다
    (JVM 사이 시각 비교 제거, stop 전 실패 분기 제거). 정상 stop이 어떤 이유로든 실패하면 소유가 확인된 daemon만
    `destroyForcibly`로 끝내고 종료를 기다린 뒤, 원래 실패를 cause로 담은 예외를 던진다. 그 메시지에는 JUnit 임시 폴더와 함께
    지워지는 `testkit-stop.log`의 앞 4KB를 붙인다(리뷰 S2). 실패 경로 테스트는 단언 메시지에 suppressed를 함께 보여 준다.
  - **flake를 없앤 것이 아니라 완화한 것이다.** 정상 stop이 기한을 넘기면 실패 경로 테스트는 강제 종료 덕분에 통과하고(정리 예외는
    suppressed에만 남는다), 성공 경로 테스트는 같은 상황에서 정리 예외로 실패한다. 10초를 넘는 runner 정지는 여전히 테스트를
    실패시킬 수 있다. 바뀐 것은 daemon이 테스트 뒤에 남지 않는다는 점과 실패 원인(stop log 포함)이 보인다는 점이다.
  - 회귀 테스트 4개(수정 전 모두 실패 확인): 종료 hook에 묶여 stop 후 끝나지 않는 daemon(stop log 포함 여부까지), 1초 다른
    시계로 보고한 신원, 테스트 JVM 자신을 신원으로 보고하는 fixture, 첫 빌드 전에 테스트 JVM이 띄운 형제 프로세스를 신원으로
    보고하는 fixture. `:gradle-plugin`은 로컬에서 해석되지 않아 같은 두 소스 파일을 독립 Gradle 9.8.1 harness(JDK 17)에서
    돌렸다: 수정 전 각각 실패, 수정 후 9/9 통과. 원격 CI가 최종 근거다.
  - 리뷰 nit(남은 일): 강제 종료는 daemon의 자손 프로세스를 남길 수 있다(정상 `--stop`도 같다, 회귀 아님). 필요하면
    `descendants()`도 함께 끝낸다.
- **의존성 갱신(Dependabot #210·#211·#214·#213·#224·#215·#212 대체)**:
  - ASM 9.11.1: ASM PR들은 `gradle/verification-metadata.xml`에 9.11.1 핀이 없어 5개 검사가 의존성 검증에서 실패했다. Maven Central
    원본 6개 파일을 받아 공개 SHA-1·SHA-256·SHA-512와 모두 일치함을 확인하고 핀을 추가했다. index-cost가 baseline 핀의 유지를
    요구하므로 9.10.1 핀은 남겼다(`verification-metadata-existing-pin-changed`). THIRD_PARTY_NOTICES의 ASM 행도 9.11.1로 고쳤다
    (Kotlin 행 2.4.10은 이전부터 낡았고 그대로 두었다).
  - **ASM 9.11 계산 한도(리뷰 B1)**: 9.11의 `Analyzer`는 메서드마다 기본 한도(추적 할당 400MiB, 연산 5×10¹⁰)를 두고 넘으면
    `LimitExceededException`(RuntimeException, `analyze`가 그대로 다시 던짐)을 낸다. 연산은 처리한 명령마다 그 위치의 10배씩 세므로
    분기 40개가 람다를 고르는 2만 명령 javac 메서드도 넘는다. 한도 없는 `CallbackFactScanner`가 이를 "invalid class file"로
    바꿔 snapshot·query·Gradle `kartographDead`가 종료 코드 2로 실패했다(9.10.1은 성공). 처음의 "heap을 소진할 크기에서만"이라는
    판단은 틀렸다. 수정: 다섯 `Analyzer` 생성 지점을 `AnalysisLimits.UNBOUNDED`(`setComputeLimits(Int.MAX_VALUE, Long.MAX_VALUE)`,
    API가 받는 최대치)로 통일했다. 연산 한도는 사실상 없어졌지만 **9.10.1과 완전히 같아지지는 않는다**: 추적 할당 한도는 `int`라
    끌 수 없어 메서드 분석 하나당 약 2GiB가 남고, GC와 무관하게 누적되며 예외 처리 범위 안 명령은 처리마다 frame 두 개 분량을 더
    센다. 리뷰 재현(2차, S1'): 지역 변수 800개·try/catch 하나·람다 40개 cascade(76KB)와 지역 변수 400개·중첩 try 3개 메서드는
    9.10.1 snapshot이 약 22초에 성공하지만 이 브랜치는 원인을 밝힌 메시지로 종료 코드 2다(지역 변수 400개·try 하나는 1.5~2GiB에서
    통과). 로컬 재현: 지역 변수 800개·try/catch 하나·람다 40개×문장 90개(82KB) javac 메서드는 이 브랜치 CLI가 8초에 종료 코드 2
    (`callback value-flow analysis exceeded the ASM compute limit (Too many allocated bytes); … not analyzed: method:TryLocals800#run…`),
    같은 빌드에 ASM 9.10.1 jar를 넣으면(host ASM 경로, 한도 설정 생략) 15초에 성공한다(46KB 판은 둘 다 성공). 실제
    kotlin-compiler-embeddable·KGP 2.4.21 class 41,312개는 실패 0, 사실 digest가 9.10.1과 같다(리뷰 측정, 기본 400MiB에서도).
    한도에 닿으면 RuntimeValueAnalyzer는 기존 `valueAnalysisLimits`로 세고, RuntimeFieldDemand는 기존처럼 "수요 모름"으로 돌아가며,
    계량 한계가 없는 콜백 값 흐름은 그 사실을 조용히 버리지 않고 메서드와 원인을 밝힌 `ClassIndexingException`으로 실패한다
    (`parse`가 이를 "invalid class file"로 덮지 않는다). 기존 `AnalyzerException`·`MAX_ORIGINS` 경로는 이전처럼 그 메서드 사실을
    세지 않고 버린다. 회귀 테스트(`AnalyzerComputeLimitTest` 5개, cli 1개): javac cascade 메서드는 수정 전 실패했고 수정 후 콜백
    사실이 9.10.1 결과(파라미터 쓰임 3개, 람다 빠져나감 80개, 콜백 인자 0개)와 같다. reflective class(본문·정적 helper 반환값·
    `<clinit>` 정적 필드에서 온 `Class.forName` 이름)는 한도 없이 세 호출 모두 `class:Target`으로 풀리고, 내부 seam
    (`ClassFileIndexer.runtimeLimits`)으로 낮춘 연산 한도에서는 실패 없이 계량 한계 3개로 센다(RuntimeValueAnalyzer·RuntimeFieldDemand의
    한도 catch 경로). 낮춘 할당 한도에서 콜백 분석 메시지가 메서드와 `Too many allocated bytes`를 밝히는 것도 확인한다.
  - **plugin은 host build의 ASM에서 돈다(41ac472 CI 실패)**: `Scripts/verify-gradle-plugin-fixture.sh`의
    `:app:kartographDeadDebug`가 `NoSuchMethodError: Analyzer.setComputeLimits(int, long)`로 실패했다. false-positive-corpus는
    AGP 9.3.2를 root `plugins { … apply false }`(부모 classloader)에, kartograph plugin(ASM 9.11.1을 내장한 JAR)를 `:app`(자식)에
    올린다. Gradle classloader는 부모를 먼저 보므로 `Analyzer`는 AGP의 9.11 이전 ASM에서, 9.11에만 있는 `LimitExceededException`은
    plugin JAR에서 와 ASM 판이 섞였다(AGP 9.3.2의 정확한 ASM 판은 Google Maven이 이 환경에서 막혀 확인하지 못했다. 메서드 부재가
    9.11 이전임을 보인다). AGP와 plugin을 한 buildscript classloader에 두는 agp-8-smoke·TestKit Android 테스트는 통과했다(그쪽에서는
    plugin JAR의 ASM이 이긴 것으로 보인다). 수정: `AnalysisLimits`가 실행 중인 `Analyzer`에서 `setComputeLimits`를 한 번 reflection으로
    찾아 있을 때만 부르고(9.11 이전 ASM에는 한도 자체가 없어 이미 무제한이다), 한도 초과는 `LimitExceededException`을 직접 참조하지
    않고 class 이름으로 구분한다. index·analysis·export·cli·core bytecode에 9.11 전용 class·메서드 참조가 없음을 constant pool로
    확인했다(남은 것은 reflection·이름 비교용 문자열뿐). 회귀 테스트 `LegacyAsmRuntimeTest`(테스트 전용 `legacyAsmTestRuntime`
    구성으로 ASM 9.10.1 jar를 받음): 격리 classloader(9.10.1만)와 부모(9.10.1)·자식(kartograph+9.11.1) 구성 둘 다 수정 전
    `NoClassDefFoundError: LimitExceededException`·CI와 같은 `NoSuchMethodError`로 실패했고, 수정 후 cascade·reflective 입력의 외부 호출
    (풀린 대상 포함)·콜백 사실·간선·runtime 관측이 테스트 classpath(9.11.1)의 결과와 문자열로 같다. 즉 Android build에서 plugin
    결과는 내장 ASM이 아니라 AGP가 올린 ASM이 정한다(그 ASM에는 한도가 없어 위의 할당 한도 실패도 없다).
  - Gradle wrapper 9.8.2: #213은 index-cost가 검토한 wrapper 전환을 9.7.1→9.8.1 하나로 고정해 `build-tool-identity-mismatch`로
    실패했다. `REVIEWED_WRAPPER_TRANSITIONS`에 9.8.1→9.8.2를 더하고 9.8.2 신원·배포 SHA256을 등록했다. 배포 ZIP SHA256과 wrapper JAR
    checksum은 gradle.org/release-checksums에서 확인했다(JAR은 9.8.1과 동일). wrapper가 이 환경에서 9.8.2 배포 ZIP을 받아
    `distributionSha256Sum`으로 검증했고, 9.8.2에서 공식 `./gradlew wrapper --gradle-version 9.8.2 --distribution-type bin
    --gradle-distribution-sha256-sum …`을 다시 돌려도 `gradlew`·`gradlew.bat`·`gradle-wrapper.jar`·properties가 바이트 그대로였다
    (gradle/gradle v9.8.1·v9.8.2 start script template도 바이트 동일).
  - `actions/setup-java` 6.2.0(`77dd5b2…`), `gradle/actions` 6.4.1(annotated tag의 commit `8da46b5…`): `git ls-remote`로 공식 tag를
    확인했다. #224의 실패는 GitHub 다운로드 500(AndroidApplicationSnapshotIntegrationTest의 kotlin-compiler 다운로드)이라 action과
    무관하다. kartograph workflow에는 파일 바이트·해시 고정 검사가 없다(실행 중 harness 해시 비교만 있다).
- **로컬 검증(JDK 17, Gradle 9.8.2)**: `:core`·`:index`·`:analysis`·`:export`·`:cli` test와 `:cli:installDist` 통과(실패 0,
  의존성 검증이 새 ASM 핀으로 해석됨). ASM 동등성: 같은 production class root 5개에 대한 `graph --format json`·`ndjson`(콜백 사실을
  모으지 않는 경로)과, 같은 root에 cascade class를 더한 `snapshot`(v1 265MB·`--compact` 46MB)·live `query` 3개 심볼×depth 1/2·
  `--graph-file` query가 ASM 9.10.1(d133c52 빌드)과 이 브랜치에서 모두 바이트 동일했다. 같은 입력의 index parse 시간은 부하
  6~19에서 두 묶음의 중앙값 비율이 1.26·0.88로 잡음이 커 차이를 판정하지 못했다(시간 판정은 CI performance가 근거). `Scripts/verify-cli-contract.sh`(`LC_ALL=C.UTF-8`)·`verify-agent-surface.sh` 통과.
  `python3 -m unittest discover -s Scripts/tests`의 실패 5·오류 2는 main clone과 같은 환경 요인이다(smoke gate의 gradle-plugin
  class root 부재, `JAVA_TOOL_OPTIONS`). 실제 index-cost 진단 전체·smoke gate·`:gradle-plugin`·release readiness는 AGP가 필요해
  CI가 근거다. 실제 baseline(c7c1049) wrapper·metadata에 대한 `aligned_build_inputs`는 9.8.1→9.8.2·핀 6개 추가로 통과했다.

## 다음 후보

사용자가 고르기 전에는 착수하지 않는다.

0. ~~(머지 직후, 필수) index-cost baseline을 #223 병합 commit으로 옮기고 임시 고정 delta를 제거한다.~~ 완료(이 브랜치의
   baseline 이동 commit, 위 현재 상태 참고). 원격 CI의 index-cost 통과는 PR에서 확인한다.
1. **보존을 좁히는 두 후보**(검토 보고서 P1-5·P1-6, #223에서 제외): JVM private 상수만 가진 owner의 `INLINE_CONSTANT` 보존,
   패키지와 무관한 `R`·`BR`·`BuildConfig`·`Manifest` 이름 숨김. 둘 다 미사용 판정을 늘리는 방향이라 거짓 양성 위험이 있어
   보존을 넓히기만 하는 #223에 섞지 않았다. 반대 방향 코퍼스와 실제 프로젝트 델타가 먼저다.
2. `routes --role client`: OkHttp·Ktor·Volley 직접 호출 사실화, `@file:JvmName` 래퍼 연결(지금은 `route-call-coverage:`·
   `http-wrapper-unresolved`로만 남는다).
3. 함수형 라우터 등에서 `dynamicScope`를 실제로 내기(GRAPH-EXCHANGE 생산자 의무 예시). 규칙과 벡터는 이미 통과한다.
4. Gradle plugin의 test 전용 표시(`TestOnlyReachability`를 plugin에도 연결).
5. 콜백 값 흐름 분석의 계량 한계: 지금은 ASM 추적 할당 한도(메서드당 약 2GiB, 끌 수 없음)에 닿으면 원인을 밝혀 실패한다. 즉
   9.10.1이 끝내던 큰 try 범위·많은 지역 변수 메서드가 CLI에서 종료 코드 2가 될 수 있다(위 S1' 재현). 기존 `AnalyzerException`·
   출처 집합 상한(`MAX_ORIGINS`)은 그 메서드 사실을 세지 않고 버린다("unanalyzed"로 이어진다). 버린 메서드를 snapshot·query 한계로
   세는 방식으로 바꾸려면 출력 계약이 바뀌므로 자매 저장소 공지와 함께 다룬다. 할당 한도를 피하려면 콜백 스캔에도 frame 예산을
   두는 방법이 있다(보존 영향 검토 필요).
7. Gradle plugin JAR는 ASM을 relocation 없이 내장해, Android build에서는 AGP가 부모 classloader에 올린 ASM이 쓰인다(판이 섞일 수
   있다). 결과가 host ASM에 좌우되지 않게 하려면 plugin JAR의 ASM relocation(shading)을 검토한다(배포물·라이선스 고지·SBOM 영향).
6. ~~리뷰 nit: upload-artifact 버전 주석, setup-java v6.3.0, 역방향 wrapper 전환 테스트~~ 완료(2026-11-22 브랜치). 남은 nit는
   OwnedTestKitHome 강제 종료가 daemon의 자손 프로세스를 남길 수 있다는 점이다(정상 `--stop`과 같다, 회귀 아님).
8. `main`을 launcher root로 볼지(지금은 보고에서만 제외). 보존을 넓히는 정책 변경이라 반대 방향 표본과 함께 결정한다.
9. 리뷰 F2(이전부터): `@JvmOverloads` 생성 overload로 숨긴 node에 `dead --explain`이 `not-reported` 이유 없이 `unreachable`만
   낸다(`SOURCE_RETENTION_ANNOTATIONS`처럼 이유 줄을 더할지 결정 필요, 출력 계약 변경). 확인: fx3의 `plain(ILContinuation;)` explain.
   round 4 뒤로 `$$forInline` 사본도 같은 모양이다. 생성물 전반(`synthesized`)에 이유 줄을 줄지 함께 결정한다.
10. ~~리뷰 F3: `--include-private-members`의 `name$$forInline` 사본 보고~~ 완료(round 4). 이름만이 아니라 같은 owner metadata의
   suspend inline 원본·같은 descriptor·metadata 미선언을 함께 요구한다.
11. property 어노테이션 도달성의 남은 형태(round 4에서 LIMITATIONS에 기록): companion object의 private·`@JvmField`·`const`
   property는 backing field가 바깥 class에 있고 companion에 accessor가 없어 간선을 잇지 못한다(바깥 class는 metadata의 class 이름에서
   정확히 얻을 수 있지만 interface companion(`isMovedFromInterfaceCompanion`)·`access$…$cp` 경로 확인이 필요하고, 바깥 class의 정적 초기화가
   field를 쓰므로 그 class가 도달하면 읽지 않는 companion property 어노테이션까지 도달해 field 경계가 더 넓어진다. delta 리뷰 S2에서
   multi-file `const val`만 facade field로 고치고 이 형태는 남겼다). typealias 어노테이션(`<Alias>$annotations`)은
   typealias 사용이 bytecode에서 지워진다(metadata `abbreviatedType`으로 일부 복원할 수 있는지 검토가 먼저다).
   두 형태는 `dead` 출력에 한계 줄이 없다(리뷰 N2). 세려면 새 정적 한계 또는 계량 한계가 필요해 출력 계약과 함께 결정한다.
12. Kotlin 타입 사용 위치 어노테이션(`@Target(AnnotationTarget.TYPE)`): metadata(`KmType.annotations`)에 남는 위치는 round 6에서
   `kotlinMetadata` 간선으로 이었다(위 round 6 절). 남은 것: (a) 지역 변수 타입·cast·lambda 매개변수 같은 함수 본문 위치는
   `-Xemit-jvm-type-annotations`를 써도 class 파일과 metadata 어디에도 남지 않아(리뷰 k07·k08) SOURCE retention처럼 복원할 수 없다.
   이것을 셀지(SOURCE_RETENTION_ANNOTATIONS 같은 정적 한계 또는 계량 한계)는 11번·N2와 함께 출력 계약 결정으로 남긴다(사용자 결정).
   (b) round 6이 잇지 않는 metadata 위치: 이 class에 정점이 없는 property(field가 바깥 class에 있고 accessor가 없는 companion
   property, field가 facade에 있는 multi-file `const val`. 다른 class 정점으로 잇는 일은 11번과 같은 조립 단계 확인이 필요하다),
   `-jvm-default=disable` interface default 함수를 구현 class 타입으로 부르는 경우(구현 class bridge와 `DefaultImpls` 본문만 도달한다.
   kotlinc는 선언 어노테이션은 `DefaultImpls` 본문에도 복사해 도달하지만 metadata 타입 어노테이션의 짝 정점은 다른 class라 잇지 않았다),
   inline 함수(선언 어노테이션과 같은 기존 경계), 지역 delegated property·contract·class lambda metadata·폐기된 context receiver.
   (b)는 거짓 사실 없이 넓힐 수 있는 후보지만 다른 class 정점의 존재 확인(외부 stub 오염 방지)을 함께 설계해야 한다.
13. `dead`의 text·gradle·github-actions·markdown 보고는 `--external-retentions` 없이도 source 경로 해석 진단
   (`unresolved-source-paths:`·`unavailable-source-paths:`)과 `unknown-keep-rule:` 진단을 `limitation\tEXTERNAL_RETENTIONS\t…`(github은
   `kartograph external retentions`)로 표시한다(`AdoptionReporter.render`가 `diagnostics`를 외부 보존 caveat와 합친다. `--explain`·
   `--write-baseline`은 같은 진단을 `limitation\t…`로 낸다). 재현: `--project`에 source가 없는 입력의 `dead`(round 5 탐색 표본)가
   `limitation\tEXTERNAL_RETENTIONS\tunresolved-source-paths: 210 of 210 …`을 낸다. 표기를 바꾸면 출력 계약이 바뀌므로(새 이름 결정,
   smoke gate 테스트 문자열) 사용자 결정으로 남긴다.

## 로컬 검증 메모

- 저장소 toolchain은 JDK 17이다. 17이 없는 환경은 `-Porg.gradle.java.installations.paths=<JDK17 경로>`로 명시한다.
- `dl.google.com`이 막힌 환경에서는 AGP가 필요한 `:gradle-plugin`이 해석되지 않는다. 그 모듈의 컴파일·TestKit은 CI가 근거다.
- 비 BMP 파일 이름을 쓰는 `AndroidResourceCaptureTest`는 POSIX locale에서 `InvalidPathException`으로 실패한다. `LC_ALL=C.UTF-8`로 돌린다.
- `JAVA_TOOL_OPTIONS`가 설정된 환경(프록시 주입 등)에서는 JVM이 stderr에 `Picked up ...`을 써서 `Scripts/tests/test_index_cost.py`의
  실제 java probe 테스트가 `invalid-probe-output`으로 실패한다. CI에는 없는 환경 요인이다. 그 두 테스트만 `env -u JAVA_TOOL_OPTIONS`와
  JDK 17(`JAVA_HOME`·`PATH`)로 다시 돌리면 통과한다(JDK 21이면 JFR 테스트가 `unexpected-jfr-event-type`). 반대로 Gradle은 그 변수의
  프록시 설정이 있어야 plugin을 해석하므로 `./gradlew`를 돌릴 때는 지우지 않는다.
- AGP 없이 suspend·`@JvmOverloads` 같은 Kotlin compiler 산출물을 재현하려면 Gradle 캐시의 `kotlin-compiler-embeddable` 2.4.21과
  stdlib·script-runtime·reflect·daemon-embeddable·coroutines-core·annotations jar로 `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`를
  JDK 17에서 직접 실행한다(`-no-stdlib -no-reflect -classpath <stdlib>`).
- 이 환경에서 curl의 `downloads.gradle.org`(`.sha256` 파일)와 Actions artifact blob 저장소 접근은 프록시가 막는다(wrapper JVM의
  배포 ZIP 다운로드는 됐다). Gradle checksum은 gradle.org/release-checksums, action tag는 `git ls-remote`로 확인한다. `OwnedTestKitHome`은 AGP가 필요 없어 두 소스 파일을
  `gradleTestKit()`·`kotlin("test")`만 쓰는 독립 Gradle 프로젝트로 옮겨(`kartograph.test.gradleHome` system property 필요) 돌릴 수 있다.
