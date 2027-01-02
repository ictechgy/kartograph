# Changelog

이 프로젝트의 주목할 만한 변경은 이 파일에 기록한다. 형식은
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/)를 따르고 버전은
[Semantic Versioning](https://semver.org/spec/v2.0.0.html)을 따른다.

## [Unreleased]

## [0.29.0] - 2027-01-02

### Changed

- Align `kartograph mcp` protocol negotiation to the 9-tool common MCP v1 standard (`2025-11-25`, `2025-06-18`, `2025-03-26`, `2024-11-05` with `2025-11-25` fallback).

## [0.28.0] - 2027-01-01

### Added

- `impact`·`reach`에 `--format agent`를 더한다. 같은 순회를 심볼당 한 줄(최대 20줄)로 줄이고 생략한 심볼과 한계는 개수로 밝힌다. 기본 출력은 그대로다.

## [0.27.2] - 2026-12-31

### Fixed

- Raise `release.yml` `verify` job timeout from 45 to 75 minutes so full release artifact verification completes reliably.

## [0.27.1] - 2026-12-30

### Fixed

- `bridges`가 Flutter 처리기의 `when (call.method)`를 줄이 아니라 가지 단위로 읽는다. 쉼표로 나눈 조건 중 일부만 나오거나 가지 안의
  다른 `"문자열" ->`가 메서드로 확정됐다. 단일 문자열 리터럴이 아닌 조건과 메서드를 읽지 못한 처리기는 `unscanned-method-conditions:`로 센다.
- 소스 스캐너(`bridges`·`routes`·`schema`)가 `src` 아래의 `build`·`out` 패키지를 산출물로 보고 버리지 않는다. `src` 밖의 `build`·`out`에서
  건너뛴 소스는 `excluded-output-sources:`로 알린다. 빌드 파일 옆의 산출물 디렉터리는 지금처럼 세지 않고 제외한다.
- `routes --role client`가 `HttpURLConnection`의 기본 동사를 연결의 모든 쓰임을 본 때만 확정한다. 연결을 다른 함수에 넘기거나 돌려주면
  `methodDynamic`이므로, `GET`·`POST`로 확정되던 일부 사실이 바뀔 수 있다. 필드에 담은 연결의 `requestMethod`와 한 줄에 쓴 여러 문장도 읽는다.
- `routes --role client`가 `URI(…).toURL()`·`URI.create(…).toURL()`과 `getContent()` 요청을 읽고, 모르는 모양으로 만든 URL 요청을
  `route-call-coverage:`로 센다. 전에는 표시 없이 빠졌다.
- `schema`가 Exposed의 `name =` 인자와 기본 테이블 이름(객체 이름에서 끝의 `Table`을 뗀 것)을 따른다. 이름이 상수나 식이면 객체 이름으로
  확정하지 않고 dynamic으로 남긴다.
- `schema`가 단순 이름이 같은 Room 엔티티와 Exposed 객체를 같은 파일·import·패키지로 구분한다. 전에는 다른 패키지의 테이블로 확정됐다.
- `schema`가 Room 컬럼이 아닌 멤버(`@Ignore`·`@Relation`, `static`·`transient`, backing field가 없는 속성)를 컬럼으로 내지 않는다.
  `@Embedded` 멤버는 `unexpanded-embedded-columns:`로 센다.
- `schema`가 SQL의 `ESCAPE '\'` 뒤에 오는 관계를 읽는다. 닫히지 않은 문자열이 관계 키워드를 가리면 미해석 관계로 센다. 자매 도구와
  공유하는 conformance vector(`sql-relations.json`)에는 이 사례가 아직 없다. vector는 isthmus에서 따로 맞춘다.
- 몸체 없는 선언이나 엔티티가 수천 개인 파일에서 `routes --role server`와 `schema`의 시간이 제곱 이상으로 늘지 않는다. 2 MiB를 넘는
  소스는 읽지 않고 `oversized-source-files:`로 센다.
- `routes --role client`가 URL 변수 하나로 보낸 여러 요청을 모두 읽고, 다시 대입된 변수의 경로와 동사를 앞 요청에 붙이지 않는다. 필드·범위
  함수(`url.run { … }`)·조건식으로 고른 URL의 요청은 `route-call-coverage:`로 센다. 전에는 표시 없이 빠졌다.
- `routes --role client`가 `file:`·`jar:`처럼 HTTP가 아닌 scheme의 URL을 서버 호출로 내지 않는다. `doOutput`에 리터럴이 아닌 값을 넣은
  연결은 `GET`이 아니라 `methodDynamic`이다.
- `bridges`가 처리기의 호출 객체가 아닌 값의 `when (request.method)` 가지를 Flutter 메서드로 내지 않는다. 처리기가 수천 개인 파일에서
  시간과 메모리가 제곱으로 늘지 않는다.
- `schema`가 Room `@Query` SQL의 테이블 이름을 그대로 쓴다. 엔티티 클래스 이름과 같은 물리 테이블을 그 엔티티의 테이블로 바꿨다.
- `schema`가 한정한 Exposed 객체(`Tables.Users`)를 한정자까지 보고 고른다. 단순 이름만 같은 다른 객체의 테이블로 확정됐다.
- `dependencies` 사용 분석이 지역 변수의 제네릭 타입 인자(`List<lib.Type>`)를 사용으로 읽는다. 전에는 쓰는 의존성을 미사용으로 볼 수 있었다.
- 소스 스캐너가 `src/testDebug`·`src/integrationTest` 같은 test source set을 `routes`와 같은 규칙으로 제외한다. 건너뛴 production 소스가
  있으면 `routes --role server`가 Spring Security 구성이 없다고 단정하지 않는다.
- `reach`·`impact`가 사실이 0건인 `schema` 문서(`target: null`)를 `--persistence-facts`로 받는다. 전에는 오류로 끝났다.

## [0.27.0] - 2026-12-25

### Fixed

- git을 부르는 모든 경로(`dead --since`, snapshot `revision` 자동 조사, `impact --git-base`, MCP `change_impact`)가 자식 git의 표준
  입력을 null 장치에 묶고 물려받은 `GIT_*` 환경 변수를 지운다. 저장소 config의 `include.path=/dev/stdin` 한 줄로 명령이 끝나지
  않았고, `GIT_DIR`을 정한 셸에서는 `--project`가 아닌 저장소를 조사했다. 설정 조회(30초·4 MiB), 변경 파일 조회(300초·64 MiB),
  revision 조사(60초, 흘려 읽는 index 목록 256 MiB·status 64 MiB)에 기한과 출력 상한을 두고, 넘으면 자식을 강제 종료한 뒤 일부
  결과 없이 실패한다. revision 조사는 그때 revision을 싣지 않는다. `GIT_CONFIG_GLOBAL`·
  `GIT_CONFIG_COUNT`처럼 환경 변수로만 준 git 설정(예: `safe.directory`)은 이제 적용되지 않으므로 설정 파일에 둔다.
- `snapshot merge`가 도달성에 달린 보존 근거(범위가 열린 private 인라인 상수, `--include-private-members`의 외부 진입 member)를
  합친 그래프에서 다시 넓힌다. 진입점이 다른 모듈에 있으면 한 번에 캡처할 때 `retained`인 선언이 병합본에서는 `unreachable`로 나왔다.
  외부 진입 member 근거는 구성원 것을 옮기지 않고 합친 그래프에서 다시 계산하므로, 같은 정점에 경로 표기만 다른 근거가 둘 남지 않는다.
- `snapshot merge --include-paths`가 수동 `--source-root` 캡처의 project 기준 경로와 `routes`의 경로 기반 USR을 유지한다.
  compiler witness가 없는 구성원은 capture가 지문을 남긴 소스 루트에서 소스를 읽는다. 정점의 파일은 그 class를 내놓은 구성원(같은
  class가 여럿이면 앞선 구성원)의 소스 안에서만 찾으므로, 모듈마다 같은 package·같은 이름의 파일이 있어도 각자의 파일로 확정한다.
  자동 캡처는 지금처럼 witness 소스만 읽고 수동 구성원의 `aggregate-member-unverified:`도 그대로다. 소스 입력이 없는 구성원은
  `aggregate-member-sources-missing:`으로 알리고, 그 구성원의 정점에 다른 모듈의 파일을 붙이지 않는다.
- `routes --role client`가 암시적 수신자의 속성을 먼 상수로 확정하지 않는다. `fun Site.load() { URL(API) }`, `with(site) { … }`,
  `site.run { … }`에서 수신 타입이 그 이름의 속성을 주거나 타입을 모르면 dynamic이다. 이름의 대소문자로 가르지 않으며, 수신 타입과
  그 상위 타입에 이름이 없다고 증명한 때만 import한 상수나 같은 파일의 최상위 상수를 고른다. 그래서 확정되던 일부 사실이 dynamic으로
  바뀔 수 있다(HTTP 라이브러리 빌더와, 대문자 이름에 한해 Kotlin 기본 타입의 수신 객체는 그대로 확정한다). Java 수신 타입이 직접
  선언한 인자 없는 인스턴스 메서드 `getRoot()`는 속성 `root`로, `isUrl()`은 속성 `isUrl`로 본다(`throws` 절에 타입 어노테이션이
  있어도 같다). 그 타입의 메서드 몸체에 쓴 `site.getRoot()` 호출이나 중첩 타입의 getter는 그 타입의 속성이 아니다.
- `http-wrappers` 호출 판정이 호출 위치에서 보이는 가장 가까운 선언 하나의 타입만 본다. 같은 파일의 다른 함수가 같은 이름의 변수를
  래퍼 타입으로 선언했다는 이유로 `client.send(…)`를 래퍼 호출로 내지 않는다. 지역 이름·매개변수·지역 함수·감싸는 타입의 멤버
  함수와 속성(주 생성자의 `val`·`var` 포함)·중첩 타입이 최상위 래퍼 이름, 생성자 이름, 동반 객체 한정자를 가리면 래퍼 호출이
  아니다. 수신자의 타입 이름은 선언 위치에서 풀어, 거기서 더 가까운 같은 이름의 중첩 타입이면 래퍼 소유 타입으로 보지 않는다.
  가림은 호출 위치에서 보이는 선언만 센다. 다른 람다의 매개변수나 이미 닫힌 블록의 지역 클래스는 그 밖의 래퍼 호출과 멤버 수신자
  (`client.get(…)`)를 지우지 않는다. 속성은 선언한 타입의 것이고(중첩 타입의 주 생성자 `val`은 바깥 타입의 속성이 아니다), `inner`가
  아닌 중첩 타입 안에서는 바깥 클래스의 인스턴스 속성과 멤버 함수를 세지 않는다. `val`·`var`가 없는 주 생성자 매개변수는 초기식과
  초기화 블록(거기에 선언한 지역 함수 포함)에서만 보인다. 호출 이름은 그 호출을 받는 `invoke`가 있는 값만 가린다 — 타입(리터럴은
  그 리터럴의 타입이고, `Int`에 들지 않는 정수 리터럴은 `Long`이다)과 상위 타입에 `operator fun invoke` 선언이 없고, 호출 위치에서
  래퍼보다 먼저 보이면서 그 타입을 받는 확장 `invoke`도 없는 속성·매개변수는 같은 이름의 함수·생성자 호출을 가리지 않는다. 확장
  `invoke`의 수신 타입은 타입 관계로 맞춘다: import 별칭을 풀고, `List`의 확장 함수는 `MutableList` 값을 받으며, `Any`가 아닌
  `Number`·`Collection`의 확장 함수는 `String` 값을 받지 않는다. 배열은 `Serializable`·`Cloneable`의 확장 함수가 받는다. 양쪽에
  적은 타입 인자가 맞지 않으면 받지 않는다 — `List<String>`의 확장 함수는 `MutableList<Int>` 값을 받지 않고, `List<*>`와
  `List<Any>`의 확장 함수는 받는다. 타입 표기를 여러 줄로 쓰거나 끝 쉼표를 붙이거나 속성 이름과 `:` 사이, `:` 뒤에서
  줄을 바꿔도 같다. 타입 매개변수가 불변인 자리(`MutableList`의 원소, `Map`의 키)는 안쪽 타입 인자까지 같은 타입만 받는다 —
  `MutableList<List<Number>>`의 확장 함수는 `MutableList<List<Int>>` 값을 받지 않고, `MutableList<Comparable<Number>>`의 확장 함수는
  `MutableList<Comparable<Int>>` 값을 받지 않는다. 타입 표기를 묶은 괄호(`List<(Int)>`, `(List<Int>)?`)는 값의 타입과 확장 함수의 수신
  타입(`fun (String).invoke(…)`, `fun List<(String)>.invoke(…)`) 어느 쪽에서든 벗기고 읽고, 묶은 타입의 타입 인자가 함수
  타입이어도(`(Map<Int, () -> String>)`) 같다 — 매개변수든 속성이든, 수신 타입의 타입 인자든
  (`fun Map<String, () -> String>.invoke(…)`, 그 안의 탭과 줄바꿈 포함) 같다. 타입 인자인 함수 타입도 견준다 —
  `Map<String, () -> String>`의 확장 함수는 `Map<String, String>` 값이나 매개변수 수, 반환 타입이 다른 함수의 맵을 받지 않고,
  반환 타입이 더 좁은 함수의 맵은 받는다. 수신 타입, `suspend`, 어노테이션이 붙은 함수 타입은 매개변수와 반환 타입을 견주지 않지만
  함수 타입이라는 것은 안다 — 제네릭 수신 타입을 쓴 `List<String>.() -> Int`도 `List`가 아니라 함수 타입이라, 어느 쪽에 있든
  `Map<String, String>`과는 맞지 않고 `Map<String, (List<String>) -> Int>`와는 맞는다. 프로젝트 타입의 맵(`Map<String, Ticket>`)의
  확장 함수도 함수의 맵을 받지 않는다. 함수 타입을 상한으로 둔
  타입 매개변수가 있는 확장 함수(`fun <T : () -> String> Map<String, T>.invoke(…)`)도 읽고, 그 자리는 상한의 하위 타입만
  받는다(`Map<String, String>`이나 `Map<String, () -> Int>` 값은 받지 않고 `Map<String, () -> Nothing>` 값은 받는다). 수신 타입과
  상한에 쓴 함수 자신의 타입 매개변수(`fun <R, T : () -> R> Map<String, T>.invoke(…)`의 `R`)는 같은 이름의 프로젝트 타입이 있어도
  타입 매개변수다. 감싸는 타입의 타입 매개변수(`class Scope<R>` 안의 `fun Map<String, R>.invoke(…)`)도 같다 — 함수 타입 상한
  (`class Scope<R : () -> Int>`)은 지키고, 부르는 자리가 그 타입에 준 타입 인자를 직접 적었으면(`fun Scope<String>.use(…)`,
  `class Sub : Scope<String>()`, `scope: Scope<String>`인 `with(scope)`) 그 타입으로 견주며, 그 밖에는 받는다고 본다. 바깥 타입의
  타입 매개변수는 `inner` 클래스에서만 보인다 — 일반 중첩 클래스, 동반 객체, `object`, 중첩 인터페이스 안의 같은 이름은 타입
  선언이다. 안쪽에 쓴 타입 매개변수도 함수 타입 상한을 지킨다(`fun <R : () -> Int> Map<String, List<R>>.invoke(…)`는
  `Map<String, List<String>>` 값을 받지 않는다). 앞의 타입 매개변수를 여러 번 쓰는 상한이 길게 이어져도(`B : (A) -> A`,
  `C : (B) -> B`, …) 바깥 상한이 함수이고 매개변수가 몇 개이며 반환 타입도 함수라는 것은 남기고, 한도를 넘는 안쪽 상한만 견주지
  않는다. 한 가지가 길어 한도를 넘어도 짧은 가지와 반환 타입의 상한은 그대로 견준다(`F : (Triple<…>) -> A`의 `A`) — 반환 타입의
  상한이 고르게 나눈 몫보다 조금 길어도 그것이 함수이고 매개변수가 몇 개인지는 먼저 남긴다. 남은 길이는 더 펼칠 상한이 있는
  이름만 나눠 쓰므로, 다 펼쳐도 한도 안인 상한(`R : () -> A`, `A : () -> Int`를 돌려주는 924자짜리 `F`)은 하나도 버리지 않는다. 상한에 쓴
  이름은 그 상한을 적은 선언에서 읽는다 — `class Scope<T : () -> Int, R : () -> T>` 안의 함수가 `T`를 다시 선언해도 `R`은
  `() -> Int`를 돌려주는 함수다. 값의 타입에 쓴 타입 매개변수도 같은 이름의 import 별칭이나 타입 선언보다 먼저다
  (`import kotlin.Int as T`가 있어도 `fun <T : () -> String> use(call: Map<String, T>)`의 `T`는 타입 매개변수다). 함수 타입을 상한으로
  둔 것은 그 상한의 상위 타입에만 들고 불변인 자리에서는 다른 타입과 같지 않다고 읽으며, 상한이 없거나 함수 타입이 아니거나
  `where` 절로 적은 것은 견주지 않고 받는다고 본다. 함수 타입의 매개변수나 `in` 프로젝션처럼 거꾸로 견주는 자리에서는 그 타입
  매개변수에 다른 타입이 들지 못한다(`Map<String, (String) -> String>`의 확장 함수는 `Map<String, (T) -> String>` 값을 받지 않는다).
  `where`는 매개변수 목록 뒤에 온 제약절일 때만 그렇게 읽고, 함수나 매개변수의 이름인 `where`는 상한을 가리지 않는다. 값의 타입이
  타입 매개변수 자체면(`call: T`) 상한인 함수 타입이 호출의 인자를 받을 때만 가린다 — `T : () -> String`의 `call("/path")`는 함수
  타입의 값을 받는 확장 `invoke`가 보이지 않으면 래퍼 호출이다. 그 상한에 쓴 이름은 상한을 적은 선언의 머리에서 읽어,
  `class Scope<T : (String) -> Int> { class String }`의 `String`은 몸체의 중첩 타입이 아니다. 함수 상한인 타입 매개변수를 수신
  타입으로 쓴 확장 `invoke`(`class Scope<T : () -> String> { operator fun T.invoke(…) }`)는 같은 이름의 import 별칭이나 타입 선언이
  있어도 그 타입 매개변수의 값을 받는다. 다른 선언의 타입 매개변수(`fun <U : () -> String> use(call: U)`, 안쪽에서 다시 선언한 `T`)의
  값은 받지 않는다 — 그 타입의 인스턴스가 다른 타입 인자로 보일 수 있는 자리(하위 타입의 몸체, 그 타입의 수신 객체, 람다·익명
  함수·제어문 블록 안)에서는 전처럼 받는다고 본다. 호출 자리에서 값이 다른 타입으로 좁혀졌으면 그 타입의 `invoke`도 본다 —
  `if (call !is Child) return` 뒤, `if (call === other)` 안, `require(call is Child)`나 `call as Child` 뒤의 `call(…)`은 `Child`나
  `other`의 타입의 `invoke`가 받으면 연산자 호출이다. 좁혀지지 않은 자리(조건의 반대쪽 가지, `==`로 견준 가지, 끝까지 가는 가지를
  지난 뒤, 닫힌 람다·`for`·`else` 없는 `if` 블록의 뒤)는 전처럼 선언한 타입으로만 본다. 타입 이름은 같은 패키지의 `typealias`가
  암시적으로 import한 `kotlin.*`의 같은 이름보다 먼저다 — `typealias Number = String`이 있는 패키지의 `Holder<Number>`는
  `Holder<String>`이다. `invoke`의 매개변수 타입이 그 함수나 감싸는 타입의 타입 매개변수면
  (`fun <P : Comparable<P>> (() -> String).invoke(path: P)`) 같은 이름의 `class P`로 읽지 않는다. 그 타입 매개변수는 상한이 함수
  타입이거나(`P : () -> Int`), 부르는 값의 타입 인자가 정한 타입이 리터럴을 받지 못할 때만 리터럴 인자를 거절한다 — `Holder<Int>`의
  `invoke(path: P)`와 `MutableList<Int>`를 부르는 `fun <P> MutableList<P>.invoke(path: P)`는 문자열을 받지 않는다. 확장 함수의 타입
  매개변수는 수신 타입의 불변인 자리에 그대로 적었을 때만 그렇게 정해진다(`List<P>`와 `List<Int>`의 `P`는 `Any`일 수 있다). 함수 타입의 `in`·`out` 프로젝션은 함수 타입이 아니라 그 상위·하위 타입의 자리다 —
  `MutableList<in () -> Int>`의 확장 함수는 `MutableList<Any>` 값을 받고 `MutableList<String>` 값은 받지 않는다. 불변인 자리의
  안쪽에서는 프로젝션도 같아야 한다(`MutableList<MutableList<in () -> Int>>`의 확장 함수는 `MutableList<MutableList<Any>>`
  값을 받지 않는다). 다만 타입 매개변수를 선언한 변성 그대로 다시 쓴 프로젝션은 없는 것과 같은 타입이다 —
  `MutableList<List<out () -> Int>>`와 `MutableList<List<() -> Int>>`는 서로 받고(`Set`, `Collection`, `Iterable`, `Sequence`, `Pair`,
  `Triple`, `Map`의 값, `Comparable`의 `in`도 같다), `MutableList<MutableList<out () -> Int>>`와 `MutableList<MutableList<() -> Int>>`,
  `List<out () -> Int>`와 `List<() -> Number>`는 불변인 자리의 안쪽에서 서로 받지 않는다. 이 비교는 Kotlin 표준 타입의 타입 인자가
  표준 타입일 때(그 안쪽 타입 인자 포함)와 표준 타입·프로젝트 타입이 엇갈릴 때만 한다. 둘 다 프로젝트 타입인 타입 인자
  (`List<Ticket>`과 `MutableList<Key>`), 프로젝트 제네릭 타입의 타입 인자, 타입 매개변수는 견주지 않고 받는다고 본다. 멤버 확장 `invoke`는 그 타입의 인스턴스가 암시적 수신 객체인
  자리(감싸는 타입과 그 상위 타입, 동반 객체, 수신 타입이 그 타입인 확장 함수와 `with`)에서만 보이고, `inner`가 아닌 중첩 클래스의
  바깥 인스턴스나 다른 타입의 `private` 멤버는 아니다. 동반 객체의 `private` 멤버는 그 클래스의 몸체(중첩 클래스 포함)에서 보인다.
  Kotlin의 후보 순서도 따른다 — 이름을 적어 import한 래퍼는 import한 확장
  `invoke`나 같은 패키지의 확장 `invoke`에 가려지지 않고, `*`로 import한 래퍼는 가려진다. 인자 수나 리터럴 인자의 타입이 맞지
  않는 `invoke`(`operator fun String.invoke()`와 `call("/path")`), 다른 파일의 `private` 확장 함수, import하지 않은 패키지의 확장
  함수, 메서드 몸체의 `fn.invoke()` 호출은 값을 부를 수 있게 하지 않는다. 인자 수를 셀 때 타입 인자의 쉼표
  (`mapOf<String, Int>(…)`, `options: Map<String, Int>`)는 인자를 가르지 않는다. 함수 호출과 견주는 `a < min(), b > 2`는 타입 인자가
  아니라 인자 둘이고, 곱셈(`a < (b * scale), b > 2`)이나 멤버 호출 `out`(`a < scale.out(), b > 2`), 중위 호출(`a < scale out b, b > 2`,
  `a < scale shl b, b > 2`)이 있어도 같다. 한정한 타입 어노테이션 이름은 점 양쪽에 공백이나 주석을 두어도(`@app. Tag Int`)
  어노테이션이고, 이름에 붙여 쓴 `@`는 라벨이라(`a < this@Bounds .min(), b > 2`) 어노테이션이 아니다. 어노테이션 이름에 붙여 쓴
  `@`는 다음 어노테이션이다(`emptyMap<String, @Tag@Label Int>()`). 타입 하나를 묶은
  괄호(`mapOf<String, (Int)>(…)`)와 한 자리를 혼자 차지한 별표(`Map<String, *>`)는 타입 인자다. 색인에 없는 타입은 Kotlin 표준 타입만 부를 수 없다고
  본다. 래퍼와 같은 패키지의 함수 안에 쓴 같은 이름의 지역 타입은 래퍼 타입이 아니다. 별표 타입 인자를 가진 수신 타입의 확장
  함수(`fun Comparable<*>.name()`)도 함수로 읽는다.
- ASCII 밖 이름의 문자열 보간(`"…/items/$식별자"`) 하나로 `routes --role client` 전체가 종료 코드 2로 끝나던 문제를 고친다. 보간
  이름의 시작과 끝을 같은 Kotlin 식별자 규칙으로 읽고, 풀지 못하는 이름은 동적 값 하나로 둔다.
- 호출의 닫는 괄호와 인자 경계를 문자열을 가린 뷰에서 센다. 보간 안의 따옴표·괄호(`"/users/${id.replace(")", "")}"`,
  `"${map["a,b"]}"`), 다중 매개변수 람다, Java 배열 초기화식, 기본값 람다가 있는 매개변수 목록에서 인자가 갈려 경로·method가
  밀리거나 호출이 빠졌다.
- Java 메서드 머리의 `public @NonNull Response intercept(…)`, `@dagger.Provides Retrofit provide()`, `<T> T create(Class<T> c)`를
  읽는다. Java OkHttp 인터셉터를 함수로 읽지 못해 URL 재작성과 client의 결합을 증명하지 못했다.
- provider 안에 쓴 `object : Interceptor`·지역 함수·지역 클래스·익명 함수·Java 람다 블록의 `return`을 provider의 반환 값으로 읽지
  않는다. Retrofit 서비스의 모든 엔드포인트에 base를 모르는 변종과 `unresolved-base-url:`이 붙던 문제다. 식 본문 지역 함수
  (`fun prefix() = "request"`)는 자기 문장에서 끝나므로 그 뒤 바깥 함수의 `return`은 그대로 반환 값이고(식이 후위 `!!`·`++`, 타입
  인자를 닫는 `>`, nullable 표기 `?`로 끝나도 같다. 타입 인자는 여러 줄에 걸치거나 이름과 `<` 사이에 공백이 있거나 함수 타입을
  품어도 읽고, 그 함수 타입의 매개변수에 이름이 있어도(`List<(id: Int) -> String>`), 타입 어노테이션에 인자가 있어도
  (`List<@Tag(1) String>`, 이름 뒤에 공백이나 주석을 둔 `@Tag (1)`, 한정한 이름의 점 뒤에 공백을 둔 `@app. Tag`, 붙여 쓴 `@Tag@Label` 포함), 타입 하나를 괄호로 묶어도(`List<(String)>`) 읽는다), 한글 같은 ASCII 밖 이름의
  함수(`fun 임시(): Retrofit { … }`)도 함수로 읽는다.
- `query`·`snapshot`의 `--baseline`을 `dead`와 같은 64 MiB 상한으로 읽고, 초과를 `baseline file exceeds the 64 MiB limit`로 알린다.
  저장 snapshot을 읽다 힙이 모자라면 스택 트레이스 대신 `JAVA_OPTS=-Xmx…`를 올리라는 문구를 낸다. `query`·`mcp`뿐 아니라 `reach`·
  `impact`·`verify-snapshot`·`snapshot merge`도 같은 안내를 낸다. 링크를 따라가지 않는 읽기는 종류·크기 확인도 링크를
  따라가지 않는다.
- 고정 입력 index-cost 진단의 baseline을 #239 병합 commit 93716ea로 옮기고, 그 PR의 한계 문구만 허용하던 임시 규칙
  (`accepted_limitation_delta`)을 지웠다. CLI 출력은 다시 두 arm의 완전 동일 비교다.
- `routes --role client`가 다른 파일에 선언한 문자열 상수(`@GET(UrlConstants.USERS)`)를 스캔한 소스에서 푼다. 전에는 같은 파일의
  상수만 봐서 이런 주소가 모두 dynamic이었고, `--graph-file`을 줘도 client에서는 `symbol.usr`만 붙었다. 상수는 언어의 이름 해석
  순서로 고른다: 감싸는 타입과 동반 객체(이름 붙은 동반 객체와 물려받은 상수 포함), 명시 import(별칭 포함), 같은 파일, 같은 패키지, `*` import.
  상위 타입의 이름은 그 타입을 선언한 위치에서 풀고, Kotlin은 상위 클래스의 상수만, Java는 모든 상위 타입의 상수를 물려받는다. 프로젝트나
  지정한 소스 루트 밖의 선언, 계산한 값, 직접 쓴 getter나 위임이 있는 `val`(최상위, 함수 안에 쓴 타입과 익명 객체의 속성), 여러 파일이
  선언한 타입(build flavor)의 상수, 순환 참조는 dynamic으로 남는다.
- `routes --role client`가 틀린 주소를 확정하던 두 경우를 고친다. 명시 import가 있어도 범위 밖의 같은 파일 상수를 먼저 골랐고,
  상수 식을 선언 위치가 아니라 호출 위치에서 풀어 호출자의 지역 `val`이 섞였다. 바깥 함수에서 캡처한 지역 `val`의 초기식도 선언 위치에서
  읽는다. 더 가까운 선언의 값을 모르면 이제 다른 후보로 넘어가지
  않고 dynamic이다: 풀지 못한 명시 import, 매개변수·지역 변수(람다·반복 변수, 화살표 없는 람다의 `it`, 바깥 함수에서 캡처한 것, 초기화 블록·생성자의 것,
  `routes.path`의 첫 이름 포함), 상수가 아닌 멤버, 스캔하지 않은 상위 타입이 물려줄 수 있는 이름. 마지막 경우는 명시·static import, 같은 패키지의 다른 파일,
  `*` import에 적용한다. 같은 파일의 선언과 대문자로 시작하는 타입 한정자(`Urls.USERS`)는 계속 확정한다. 그래서 확정되던 일부 사실이
  dynamic으로 바뀔 수 있다. Retrofit·Spring base URL의 상수와 지역 이름도 같은 규칙을 쓰며, build flavor마다 선언한 base를 속성으로 다시 찾아
  한쪽 값으로 확정하지 않는다.
- `routes`·`bridges`·`schema`가 64 MiB를 넘는 `--graph-file`을 원인 없이 거부하던 문제를 고친다. 세 명령도 `--snapshot-max-mib`
  (1..1024, `--graph-file` 필요)를 받고, `query`를 포함해 snapshot이 없음·상한 초과(실제 크기와 상한)·형식 오류·읽기 실패(접근이
  거부된 디렉터리 포함)를 구분해 알린다. 문구는 고정이며 경로나 입력 원문을 싣지 않는다. 스캔 자체의 실패 문구와 종료 코드(2)는 그대로다.
- snapshot 크기 오류가 이미 쓴 `--compact`나 이미 최대인 `--snapshot-max-mib`를 다시 권하지 않고, 상한을 올리면 읽는 명령에도 같은
  값이 필요하다고 알린다(`snapshot`·`snapshot merge`).
- 소스 스캐너가 Kotlin 주 생성자의 함수 타입 `->`나 비교 연산을 타입 매개변수의 닫는 꺾쇠로 세지 않는다. `class A(val f: () -> Unit = {}) {`
  처럼 기본값까지 있으면 클래스 몸체를 놓쳐, 그 안의 선언 줄과 `routes`가 쓰는 상수의 소유 타입이 빠졌다. Java `enum`·`record`와 머리가
  여러 줄인 Java 타입, 다른 코드와 한 줄에 쓴 `package`·`import`, 백틱으로 감싼 패키지 이름(`` package app.`when` ``)도 읽는다. 백틱 안의
  공백은 이름의 일부로 두어 `` app.`a b` ``와 `app.ab`를 구분한다. 어노테이션 이름의 점 주변과 인자 앞의 공백(`@javax . inject . Named ("api")`), 앞줄에 쓴
  수식어, `where`라는 패키지 이름(`app.where.Root()`)도 읽는다.
- 라이브러리 body가 부르는 재정의(`Thread`가 부르는 `Runnable.run`, `sortedWith`가 부르는 `Comparator.compare`, 외부 abstract
  callback, `java.lang.Object`의 `equals`·`hashCode`·`toString`·`finalize`·`clone`)를 소유 project 타입이 도달할 때만
  새 `libraryCallbackModel` origin 간선으로 잇는다(`EdgeOrigin.LIBRARY_CALLBACK_MODEL`, enum 끝에 추가해 기존 ordinal 유지).
  같은 쌍에 Android framework `runtimeModel` 간선이 있으면 그것을 우선한다. language-traversal은 이 간선을 `bound`/owner-callback이
  아니라 `candidate` 계층으로 분류한다(라이브러리가 실제로 부르는지는 모델링하지 않으므로). 계층 분류는 language-traversal에만
  적용되며, 기본 `impact`(`kartograph-impact`)는 계층을 쓰지 않아 이 간선도 다른 간선처럼 따라간다(origin은 graph·snapshot·query
  출력에서 보인다). 그 본문에서만 쓰는 class가 기본(class-only) 모드에서 보고되고 `--include-private-members`에서는
  사라지던 불일치를 고친다. header가 전달된 외부 상위 타입이 선언한 재정의 가능(public/protected·비static·비final) 메서드만
  대상이며, header가 없는 외부 상위 타입을 가진 타입 수는 새 `library-callback-headers:` 한계로 센다(query·snapshot 한계 목록에 나오며 `dead` 출력에는 없다). 쓰이지 않는 구현과
  재정의가 아닌 overload는 계속 보고된다. 보존이 넓어지는 방향이라 일부 기존 class finding이 사라질 수 있다.
- resource XML의 `app:layout_behavior`, `<fragment class>`·`FragmentContainerView class`, menu `actionViewClass`·
  `actionProviderClass`, preference `fragment`(각 `android:`·`app:` namespace)를 XML 보존 근거로 읽는다. CoordinatorLayout
  Behavior처럼 XML에서만 쓰는 class가 보고되던 문제다. `.Name` 상대 이름은 Android namespace(`--namespace`, Gradle variant
  namespace) 아래로 풀고, namespace가 없거나 `@string/…` 간접 참조·점 없는 이름은 추측하지 않는다. `AndroidXmlScanner`에
  선택적 `namespace` 생성자 인자를 더했다(기존 생성자 유지).
- `@Retention(SOURCE)`(Java·Kotlin) 어노테이션 class를 `dead`가 보고하지 않고, 그 수를 query·snapshot 한계 목록의 새 `source-retention-annotations:` 줄로 센다.
  `dead` text·JSON·Gradle 보고는 새 정적 한계 `SOURCE_RETENTION_ANNOTATIONS`를 함께 내고, `dead --explain`은 숨긴 노드에
  `not-reported\t<node>\tSOURCE_RETENTION_ANNOTATIONS` 줄을 더한다.
  `@IntDef`류는 사용처가 class 파일에 남지 않아 쓰여도 도달 불가로 보였다. 그래프는 새 node attribute
  `sourceRetentionAnnotation`으로 표시한다(기존 attribute ordinal과 cache 포맷은 그대로다).
- `@JvmOverloads`가 만든 overload를 `synthesized`로 표시한다. Kotlin 호출은 `$default`를 거쳐 원본에 닿으므로 생성 overload가
  사용자가 쓰는 함수처럼 보고되던 문제다. 원본과 생성물 모두 `kotlin/jvm/JvmOverloads`를 남기고 metadata에는 원본만 있다는 두
  근거가 함께 있을 때만 표시한다. 같은 owner metadata가 선언하고 class 파일에 `@JvmOverloads`를 남긴 함수에서 default 매개변수를
  끝에서부터 하나씩 뺀 정확한 시그니처만 생성물로 보므로, 같은 이름의 직접 작성 overload(더 긴 것 포함), 쓰이지 않는 원본,
  `@JvmStatic` 바깥 class bridge는 그대로 남는다. suspend 함수는 compiler가 JVM 인자 끝에 붙이는 `Continuation`을 유지한
  시그니처로 계산한다. 처음 구현은 이를 receiver처럼 앞쪽 인자로 세어 suspend 함수의 생성 overload를 계속 보고했고, 그렇게
  잘못 계산한 시그니처와 같은 직접 작성 `@JvmOverloads` 원본(예: 같은 이름의 `Int` 확장 함수)을 생성물로 숨겼다.
  value class 매개변수로 JVM 이름이 `name-hash`로 바뀐 원본은 생성 overload마다 다른 hash 이름을 받으므로 계산하지 않는다.
  원본 이름으로 계산하면 그 이름을 `@JvmName`으로 쓴 쓰이지 않는 직접 작성 함수를 생성물로 숨겼다(suspend·비-suspend 모두).
  그런 원본의 생성 overload는 표시하지 않아 쓰이지 않으면 계속 보고된다([LIMITATIONS](docs/LIMITATIONS.md)).
- Gradle `kartographDead<Variant>` 보고의 finding confidence를 CLI `dead`와 같은 규칙(같은 소스 파일의 미해결 runtime
  채널 수로 `static`·`needs-runtime-review`, DataBinding 후보는 review)으로 매긴다. 전에는 binding 후보 외 finding이 등급 없이
  (markdown에서는 `unmeasured`) 나왔다. 규칙은 export의 `FindingConfidences`가 소유한다.
- `--include-private-members`가 `suspend inline` 함수마다 compiler가 inliner용으로 남기는 private 사본 `<JVM 이름>$$forInline`을
  원본이 쓰여도 늘 `unreachable`로 보고하던 문제를 고친다. 같은 owner metadata가 suspend inline으로 선언한 함수의 JVM 이름에
  접미사를 붙이고 descriptor까지 같은 method만 `synthesized`로 표시한다(top-level·member·companion·`@JvmName`·mangled·`-impl`·
  internal `$module` 이름 모두 같은 규칙). 원본이 suspend나 inline이 아닌 함수의 같은 꼴 이름, descriptor가 다른 같은 이름,
  metadata가 없는 Java class, 사본이 없는 private suspend inline 함수와 같은 이름·descriptor로 직접 작성한 `@JvmName` 함수(metadata가
  선언한다)는 표시하지 않는다. kotlinx-coroutines-core 1.8.0을 public API keep으로 분석하면 private 보고가 24건에서
  5건으로 준다(사라진 19건은 모두 이 사본).
- Kotlin property에만 붙은 어노테이션 class를 기본(class-only) `dead`가 쓰여도 `unreachable`로 보고하던 문제를 고친다. compiler는
  property 대상 어노테이션을 호출되지 않는 합성 method `get<Name>$annotations`(metadata `syntheticMethodForAnnotations`)에 기록한다.
  그 method가 class 파일에 남긴 어노테이션 간선과 어노테이션 값의 class 참조를 같은 property의 getter·setter·backing field로 옮긴
  `kotlinMetadata` 간선(ANNOTATION·REFERENCE)을 더한다. 합성 method 자체와 그 owner로는 간선을 두지 않는다. interface의 합성
  method가 있는 `DefaultImpls`는 모든 method를 잇는 Kotlin 합성 class라, 그 길로 이으면 읽은 property 하나 때문에 쓰이지 않는
  default 본문과 다른 property의 어노테이션까지 도달했다(PR 리뷰 B1, 첫 구현의 거짓 음성). 합성 method 위치는 metadata로 정한다:
  interface는 `hasMethodBodiesInInterface`·`isCompiledInCompatibilityMode`에 따라(`-jvm-default=disable`·`enable`은 `DefaultImpls`,
  `no-compatibility`와 `@JvmDefaultWithoutCompatibility` interface는 interface 자신), 어노테이션 class의 `@property:` 매개변수는 늘
  `DefaultImpls`다. multi-file `const val`의 field는 part가 아니라 facade에 있어 그 field와 잇는다. property와 합성 method의 짝은
  class 사실의 내부 간선으로 남기고(cache 형식은 그대로다) 모든 class를 모은 뒤 바꾸므로, 없는 합성 method를 가리키는 간선이나
  `--include-external-stubs` stub은 생기지 않는다. 짝의 property 정점이나 합성 method가 입력에 없으면 그 짝은 조용히 버려진다(따로
  세지 않는다). 보존이 넓어지는 방향이라 일부 기존 class finding이 사라진다. 넓어지는 경계: backing field에 도달 가능한 접근이 하나라도
  있으면(생성자·정적 초기화의 쓰기, data class가 생성한 `equals`·`hashCode`·`toString`·`copy`·`componentN`의 읽기, 상수 owner 보존 등)
  읽지 않는 property의 어노테이션과 그 값 class도 도달한다(`@field:` 대상과 같다). 옮긴 ANNOTATION 간선은 정점의 `annotations` 목록에
  더하지 않는다. 그 목록은 class 파일이 JVM member에 남긴 어노테이션이고 keep 규칙의 `@Annotation` member 조건과 framework
  어노테이션 보존이 그 목록을 읽는다(R8도 property 대상 어노테이션을 member에서 보지 못한다). 그래서 교환 소비자에게는 간선과 목록이
  다를 수 있다(라이브러리 어노테이션, 예: `@JvmStatic val`의 `kotlin/jvm/JvmStatic`도 간선으로만 나온다). backing field가 바깥 class에
  있고 accessor가 없는 companion property와 typealias 어노테이션은 계속 보고될 수 있고, `dead` 출력에 이를 세는 한계 줄은 없다
  ([LIMITATIONS](docs/LIMITATIONS.md)). graph·snapshot·query에는 property 정점에서 어노테이션 class와 어노테이션 값 class로 가는
  간선이 새로 나온다(새 enum·attribute는 없다).
- 타입 어노테이션(`@Target(TYPE_USE)`·`@Target(TYPE_PARAMETER)`)과 record component 어노테이션으로만 쓰는 어노테이션 class를 기본
  (class-only)·`--include-private-members` `dead`가 쓰여도 `unreachable`로 보고하던 문제를 고친다. class 파일은 이 사용을 선언
  어노테이션과 다른 attribute(`RuntimeVisibleTypeAnnotations`·`RuntimeInvisibleTypeAnnotations`, `Record`)에 남기는데, 그래프 인덱서는
  선언·parameter 어노테이션만 읽었다(의존성 사용 검사 `ExternalReferenceScanner`는 이미 읽고 있었다). 이제 class 타입 매개변수·bound·
  상위 타입은 그 class에서, field 타입은 그 field에서, method 반환·매개변수·`throws`·receiver·타입 매개변수와 본문의 지역 변수·
  try-with-resources 변수·cast·`new`·`instanceof`·`catch` 타입은 그 method에서, record component 어노테이션은 그 component의 field
  (compiler가 component마다 만드는 같은 이름·descriptor의 private field)에서 어노테이션 class로 ANNOTATION 간선을, 어노테이션 값이
  가리키는 class로 REFERENCE 간선을 잇는다(선언 어노테이션과 같은 규칙). 도달하지 않는 member의 타입 어노테이션은 선언
  어노테이션처럼 계속 보고되고, record class만 도달하고 그 component의 생성자·accessor·field가 도달하지 않으면 component 어노테이션도
  보고된다. 정점의 `annotations` 목록(JVM 선언 어노테이션, keep 규칙의 `@Annotation` 조건과 framework 어노테이션 보존이 읽는다)에는
  더하지 않는다. 보존이 넓어지는 방향이라 일부 기존 class finding이 사라질 수 있다. graph·snapshot·query와 package·module 단위
  `cycles`·`rules`·`metrics`가 읽는 의존 간선에 이 간선이 새로 나오고, `graph --include-external-stubs`에는 외부 타입 어노테이션
  class(예: Checker Framework qualifier)의 stub이 더해질 수 있다(새 enum·attribute·cache 형식 변경은 없다). 간선 weight는 지금처럼
  class 파일에 기록된 발생 횟수다. 그래서 `@Target`에 선언과 `TYPE_USE`가 함께 있는 어노테이션(예: JetBrains `@NotNull`)이 같은 선언에
  두 번 기록되거나, record component와 javac가 옮겨 적은 그 field에 함께 기록되면 기존 ANNOTATION 간선의 weight가 1에서 2로 는다
  (postgresql 42.7.8 `--include-external-stubs`에서 기존 간선 126개, weight 합 +208). weight는 `cycles`의 가장 약한 간선 선택과
  DOT·CSV 출력에 쓰인다. Kotlin의 타입 사용 위치 어노테이션(`@Target(AnnotationTarget.TYPE)`)은 이 변경으로는 잇지 못했다. 함수 매개변수·
  반환·receiver·property·상위 타입 인자의 것은 kotlinc가 `-Xemit-jvm-type-annotations` 없이는 metadata에만 기록하고(그 옵션이면 이번에
  도달한다. metadata 쪽은 다음 항목에서 잇는다), 지역 변수·cast 같은 함수 본문 위치의 것은 그 옵션을 써도 class 파일과 metadata 어디에도 남지 않아 SOURCE retention처럼
  복원할 수 없다. 타입 매개변수 어노테이션은 kotlinc가 JVM 타입 어노테이션으로 남겨 이번에 도달한다([LIMITATIONS](docs/LIMITATIONS.md)).
- Kotlin metadata에만 남는 타입 사용 위치 어노테이션(`@Target(AnnotationTarget.TYPE)`)으로만 쓰는 어노테이션 class를 기본(class-only)·
  `--include-private-members` `dead`가 쓰여도 `unreachable`로 보고하던 문제를 고친다. kotlinc는 함수 매개변수·반환·receiver·context
  매개변수·생성자 매개변수·property·상위 타입 인자의 이 어노테이션을 `-Xemit-jvm-type-annotations` 없이는 class 파일이 아니라 metadata의
  타입(`KmType.annotations`, kotlin-reflect의 `KType.annotations`가 읽는 곳)에만 기록한다. 이제 그 타입을 걸어 class의 상위 타입·타입
  매개변수 상한은 그 class에서, 함수의 타입 매개변수 상한·receiver·context 매개변수·매개변수(vararg 원소)·반환은 그 method에서, 생성자
  매개변수는 그 생성자에서, property의 타입·receiver·context 매개변수·타입 매개변수 상한·직접 작성한 setter 매개변수는 그 property의
  getter·setter·backing field에서 어노테이션 class로 ANNOTATION 간선을, 어노테이션 값의 class(`KClass`·`Array<T>::class`의
  원소·enum·중첩 어노테이션)로 REFERENCE 간선을 `kotlinMetadata` 출처로 잇는다(타입 인자, inner class 타입의 바깥 타입, typealias를 쓴
  자리의 약어(`abbreviatedType`) 안의 것 포함. 타입 인자를 버리는 `typealias Id<T> = String`의 `Id<@A Int>`는 어노테이션이 약어에만
  남는다). 같은 정점에서 같은 class로 가는 class 파일 간선이 이미 있으면(`-Xemit-jvm-type-annotations`, 같은 어노테이션의 선언 사용)
  더하지 않고, 한 선언에 여러 번 나와도 이 간선은 정점·대상마다 하나(weight 1)다(같은 property 정점의 property 대상 어노테이션 간선과
  겹치면 합쳐져 weight가 는다). 정점의 `annotations` 목록에는 더하지 않는다. compiler가 함수 타입 문법을 적는
  `kotlin/ExtensionFunctionType`·`kotlin/ParameterName`·`kotlin/ContextFunctionTypeParams`와 class가 없는 compiler 내부 표시
  `kotlin/jvm/internal/EnhancedNullability`·`EnhancedMutability`는 잇지 않고, `kotlin` package의 class 값(`Int::class`가 `kotlin/Int`로
  적힌다)은 REFERENCE를 내지 않는다. 보존이 넓어지는 방향이라 일부 기존 class finding이 사라진다. 도달하지 않는 선언·쓰지 않는
  typealias의 것은 계속 보고된다. graph·snapshot·query와 package·module 단위 `cycles`·`rules`·`metrics`가 읽는 의존 간선에 이 간선이
  새로 나온다. 그래서 타입에만 쓴 어노테이션으로 두 package가 서로 의존하면 `cycles --strict`가 새 package cycle을 보고해 1로 끝날 수
  있고, Java 선언에서 추론한 Kotlin 타입은 Kotlin 소스가 이름을 쓰지 않은 package로 가는 의존을 더할 수 있다.
  `graph --include-external-stubs`에는 Kotlin 코드가 직접 쓴 외부 TYPE 어노테이션(`@JvmSuppressWildcards`·`@UnsafeVariance`·Compose
  `@Composable () -> Unit` 등)과, Java 선언에서 추론한 Kotlin 타입에 kotlinc가 옮겨 적는 외부 타입 사용 어노테이션(예: JSpecify
  `@Nullable`)의 stub과 간선이 더해질 수 있다(새 enum·attribute·cache 형식 변경은 없다). 남는 경계: inline 함수(호출이 펼쳐져 정점이
  도달하지 않는다, 선언 어노테이션과 같다), property 정점이 그 class에 없는 경우(field가 바깥 class에 있고 accessor가 없는 companion
  property, field가 facade에 있는 multi-file `const val`), `-jvm-default=disable` interface default 함수를 구현 class 타입으로 부른
  경우의 것은 계속 보고될 수 있고, property 정점 하나라도 도달하면(생성자의 field 쓰기 포함) 읽지 않는 property의 타입 어노테이션도
  도달한다. 함수 본문 위치(지역 변수·cast·lambda 매개변수)의 것은 metadata에도 남지 않아 여전히 복원할 수
  없다([LIMITATIONS](docs/LIMITATIONS.md)).
- JVM launcher가 시작하는 `main`(Java `public static void main(String[])`, Kotlin `fun main`의 `main(String[])`·`main()`)을
  `RUNTIME_ENTRY_POINT` root로 보존한다. 전에는 `main`을 보고에서 빼기만 하고 root로 삼지 않아, `main`에서만 쓰는 class가 모두
  `unreachable`로 보고됐다. root는 launcher가 실제로 부르는 `public static void main(String[])`이고, compiler가 만든 synthetic
  메서드(`private fun main()`의 연결 메서드)와 `@JvmSynthetic fun main(args)`도 포함한다. Kotlin의 무인자·`suspend` 본문은 그 연결
  메서드가 직접 부르거나 compiler가 만든 suspend 어댑터가 부를 때만 함께 인정하므로, 한 파일에 `fun main()`과
  `suspend fun main(args)`가 있으면 실행되지 않는 `main()`은 root가 아니다. `public static int main(int)`처럼 이름만 같은 메서드는
  전처럼 보고하지 않지만 root가 아니므로 그 메서드에서만 쓰는 class는 보고한다.
- `dead --since`가 source 경로를 찾은 뒤에 변경 파일을 거른다. class 파일은 basename만 남기므로 전에는 같은 이름의 다른 파일이
  바뀌어도 finding을 보고했다. baseline 지문은 그대로다.
- snapshot(CLI·Gradle)이 입력을 찾을 때 읽은 keep rule이 아니라 지문이 검증하는 구간 안에서 다시 읽은 keep rule로 그래프를
  만든다. 그 사이에 규칙이 바뀌면 새 규칙의 지문에 이전 규칙의 보존 근거가 붙었다. include 목록이 바뀌었으면 재시도를 요구하고 실패한다.
- keep rule 해석을 고친다. 반환이나 매개변수 한쪽만 `***`·`...`인 member도 나머지 한쪽을 조건으로 지킨다. 쉼표로 나열한 class
  이름, 다음 줄에서 여는 `{`, 여는 줄에 함께 적은 member(전에는 조용히 버렸다)를 읽는다. `-if X -keep Y`는 조건 없는 `-keep Y`로
  넓혀 받고 `<n>`은 `**`로 읽는다. 다음 줄이 `,`로 이어지는 class 목록(사이의 빈 줄·주석 포함)과 class를 적지 않은 `-if`는 앞부분만
  적용하지 않는다. strict에서는 오류, lenient에서는 규칙 전체가 `UNKNOWN_KEEP_RULE`이다. project 밖의 같은 이름 규칙 파일은 `external/`·`external-2/`로 구분한다. lenient 모드의
  미해석 규칙 근거는 정점마다 하나만 만든다(전에는 정점 수 × 규칙 수였다).
- `private` 상수가 쓰이지 않는 owner class를 영구히 보존하지 않는다. 같은 nest(파일 facade는 같은 파일)의 class가 도달할 때만
  `INLINE_CONSTANT`로 보존한다. `serialVersionUID`도 이름이 아니라 가시성으로 가른다. `private`이면 이 규칙을 따르고, 다른 class가 값으로
  읽을 수 있으면 다른 상수처럼 owner를 보존한다. 보존이 좁아지는 방향이라 전에 숨던 class finding이 새로 나올 수 있다. 상수 때문에
  우연히 보존되던 Data Binding의 `DataBinderMapper` 구현은 `RUNTIME_ENTRY_POINT`로 직접 보존한다.
- `invokedynamic`의 descriptor와 bootstrap 인자(class·method type·동적 상수)에만 나오는 class로 `REFERENCE` 간선을 잇는다. lambda로만
  만드는 functional interface가 `unreachable`로 보고되던 문제다. 동적 상수(`CONSTANT_Dynamic`)를 만드는 부트스트랩 메서드와 그 인자에
  중첩된 method handle, `ldc`로 읽는 동적 상수·method handle은 호출로도 잇고, 부트스트랩과 상수로 넘기는 모든 method handle의
  signature에 나오는 타입도 참조로 잇는다. 전에는 JVM이 실제로 부르는 그 메서드의 class와 외부 메서드의 signature에만 나오는 class가
  `unreachable`로 보고됐다. graph·snapshot·query와 `cycles`·`rules`·`metrics`가 읽는 의존 간선이
  늘어난다. `graph --include-external-stubs`에는 lambda마다 `LambdaMetafactory` signature의 `java/lang/invoke` 타입으로 가는 간선도 더해진다.
- `impact --git-base`가 index·base tree 목록을 흘려 읽어, 추적 파일이 많아 목록이 4 MiB를 넘는 저장소에서도 동작한다. 변경 경로 출력이
  제한을 넘으면 Git 종료 코드 대신 그 제한을 알린다.
- `cycles`가 대표 순환으로 두 정점의 상호 순환을 먼저 찾고, 없으면 제한된 수의 시작점에서 가장 짧은 순환을 고른다. 전에는 첫 정점을
  지나는 순환만 봐서 더 짧은 순환을 놓쳤다. 순환에 속한 정점 집합은 그대로다.
- class root와 `ExternalReferenceScanner`가 multi-release JAR에서 dependency hierarchy와 같은 버전의 class를 읽는다(target JDK를 주면
  그 버전, 아니면 실행 JVM 버전). 버전 디렉터리는 JVM처럼 정규 십진 표기만 받는다(`META-INF/versions/017/`은 자원이다). JAR의 class
  entry는 class root든 dependency header든 32 MiB까지만 풀어 읽는다. processor·생성 source의 class 귀속도 이름으로 기본 entry를 다시 읽지
  않고 그래프가 고른 entry의 바이트로 확인한다. 전에는 multi-release JAR에서 다른 버전의 구현에 귀속하거나 맞는 귀속을 놓쳤다.
- `dead`의 `--baseline`·`--suppress` 파일을 64 MiB까지만 읽고, 만료일이 있는 suppression을 실행 환경의 시간대가 아니라 UTC 날짜로 판정한다.
  snapshot 크기 오류가 `--snapshot-max-mib`의 실제 최댓값(1024)을 알린다.
- 소스 스캐너가 Kotlin 문자열 템플릿 안의 따옴표를 바깥 문자열의 끝으로 읽지 않는다. `"${x.replace("\"", "")}"`처럼 템플릿 안에
  문자열이 있으면 가림이 파일 끝까지 뒤집혀 뒤 선언·호출을 놓치거나 문자열 안의 글자를 코드로 읽었다. Kotlin의 중첩 블록 주석은
  짝이 맞는 끝까지 주석으로 읽는다(Java와 Groovy 빌드 파일은 중첩되지 않는다). Java 텍스트 블록과 Groovy 문자열 안의 `\"""`는
  블록의 끝으로 읽지 않고, 문자열 안에서 `\` 뒤에 오는 줄바꿈도 지우지 않아 뒤의 줄 번호가 어긋나지 않는다. `bridges`는 줄마다 따로
  주석을 지우지 않아 `"${"/*"}"`나 raw string 안의 `/*` 뒤에 오는 채널·핸들러·JNI 사실을 놓치지 않는다.

### Added

- `--include-paths --project`가 Kotlin enum 상수, companion property의 field(이름 붙은 companion 포함), 주 생성자의 `val`·`var`
  property에 선언 줄을 채운다. class 파일에는 field 줄이 없어 전에는 모두 비어 있었다. 같은 이름의 선언이 하나일 때만 붙이고
  `INSTANCE`와 companion 참조(`Companion` 또는 companion 이름)처럼 compiler가 만든 field는 같은 이름의
  property가 있어도 비워 둔다. 기존 `sourceDeclarationLocation` 표시를 그대로 쓰지만, 비어 있던 `location.line`과 `sourceDeclaration`이
  채워지므로 이 옵션으로 만든 그래프와 snapshot의 바이트가 바뀐다.
- `graph`가 내보낸 dispatch 후보 간선 수를 새 한계 `dispatch-candidates-included:`로 알리고 빼는 옵션(`--exclude-origin dispatchModel`)을
  함께 적는다. 후보는 가능한 대상일 뿐 관찰한 호출이 아니다. 후보가 없거나 제외했으면 줄이 없다. `dispatch-candidates-over-limit:`은
  `--dispatch-candidate-limit`를 안내하고, `graph --help`와 `docs/GRAPH-EXPORT.md`가 두 옵션과 질의 예를 설명한다. 기본 출력의
  간선은 그대로다.
- `unavailable-source-paths:` 한계가 원인을 셋으로 나눠 센다: compiler 생성 표시가 있음, 같은 이름의 소스는 있지만 package를 맞추지 못함,
  그 이름의 소스가 없음. 같은 줄 안에 더했으며 앞뒤 문구는 그대로다(`dead`도 이 줄을 출력한다). 소스 순회가 실패하면 나누지 않는다.
- isthmus `http-limitation-scope`의 `dynamicScope` 생산자 규칙(`scope.dynamic-validate`·`scope.dynamic-applies`)을
  `RouteLimitationScopes.dynamicScopeProblem`·`dynamicApplies`로 구현하고, 공유 적합성 벡터를 isthmus `c76e105`로 다시
  벤더링했다(`sql-relations` 추가). kartograph는 아직 `dynamicScope`를 내지 않는다. `sql-relations` 케이스는 실제
  `SchemaFactScanner`(SQLDelight `.sq` 경로)로 실행한다.

### Changed

- 인덱싱이 Android framework·라이브러리 callback 파생 간선을 따로 적용하지 않고 dispatch 보강의 그래프 재구성에 함께 넣는다.
  수십만 간선 그래프를 한 번 덜 다시 만들어, 라이브러리 callback 간선 추가로 생긴 runtime 단계 비용(자기 분석 기준 약 100ms)을
  되돌린다. 전체 graph JSON·NDJSON 출력은 바이트 동일하다(`withHierarchy` 경로는 기존대로 먼저 적용한다).
- 고정 입력 index-cost 진단의 baseline을 78153c3에서 #223 병합 commit c7c1049로 옮겼다. 이 commit이 의도된 구조 변경
  (`libraryCallbackModel` 간선, `SOURCE_RETENTION_ANNOTATIONS` 한계, `@JvmOverloads` 표시)을 이미 포함하므로 profile 구조 계수,
  CLI 출력, semantic 전체 graph 바이트와 raw payload는 다시 두 arm의 완전 동일 비교만으로 판정한다. #223 검토 중 78153c3 대비 차이를
  arm별 고정값으로만 허용하던 임시 구조 delta(`contractDelta`, `structural-delta-unpinned`·`structural-delta-stale`)와 그 테스트는
  33f8ce1·78153c3 이동 때와 같이 제거했다. 검증 전용이며 제품 동작은 바뀌지 않는다.
- 고정 입력 index-cost 진단이 위 한계 문구 변경(`graph` stderr, `dead` stdout)만 규칙으로 허용한다. 그 문구를 걷어 낸 바이트가 baseline과
  같고 원인별 집계의 합이 맞아야 통과하며, profile 계수·semantic graph·raw payload는 계속 완전 동일 비교다. baseline을 이 변경의 병합
  commit으로 옮길 때 제거한다. 검증 전용이며 제품 동작은 바뀌지 않는다.
- 0.26.0 CHANGELOG 절의 하위 제목을 Keep a Changelog 형식으로 정리했다(중복 `### Added` 병합, 제목 없던 항목을 `### Changed`로).
  README의 MCP 도구 목록에 `change_impact`를 더했다.
- test 전용 도달 판정 정책을 analysis의 `TestOnlyReachability`로 옮겼다(cli는 입력 조립만, 동작 동일).
- internal 생성자를 가진 공개 data class 세 곳(`EnumDecisionUnresolvedSite`·`SourceEditObservation`·`SourceUseInspection`)에
  `@ExposedCopyVisibility`를 붙여 기존 공개 `copy()`를 유지한 채 Kotlin 2.5의 KT-11914 오류를 막는다(API 변화 없음).
- CI `agp-minimum` job도 Gradle wrapper를 검증한다.
- CLI 배포본에 내장되는 ASM을 9.11.1로 올렸다(`asm`·`asm-tree`·`asm-analysis`, Dependabot #210·#211·#214 대체). 의존성 검증
  metadata에는 Maven Central이 공개한 SHA-1·SHA-256·SHA-512와 대조한 SHA256 핀을 추가하고 9.10.1 핀은 index-cost baseline
  빌드를 위해 남겼다. ASM 9.11의 `Analyzer`는 메서드마다 기본 계산 한도(추적 할당 400MiB, 연산 5×10¹⁰)를 두고 넘으면
  `LimitExceededException`(RuntimeException)을 던진다. 연산은 처리한 명령마다 그 위치의 10배씩 세므로 분기마다 람다를 고르는
  2만 명령 규모의 평범한 javac 메서드도 넘는다. 그대로 올리면 콜백 사실을 모으는 `snapshot`·`query`·Gradle `kartographDead`가
  그 class를 "invalid class file"(종료 코드 2)로 실패한다(PR 리뷰에서 재현, ASM 9.10.1은 1초 남짓에 성공). kartograph가 만드는
  모든 `Analyzer`에 API 최대치 `setComputeLimits(Int.MAX_VALUE, Long.MAX_VALUE)`를 적용해 연산 한도는 사실상 없앴다. 추적 할당
  한도는 `int`라 끌 수 없어 메서드 분석 하나당 약 2GiB가 남는다. 이 값은 GC와 무관하게 누적되고, 예외 처리 범위 안의 명령은
  처리할 때마다 frame 두 개 분량을 더 세므로, 지역 변수가 수백 개인 큰 try 범위와 재처리가 겹치면 9.10.1이 끝내던 입력도 이
  한도에 닿는다(리뷰 재현: 지역 변수 800개·try/catch 하나·람다 40개 cascade 메서드는 9.10.1 snapshot 성공, 9.11.1은 종료 코드 2).
  그때 runtime 값 분석은 기존 계량 한계(`valueAnalysisLimits`)로 세고, 계량 한계가 없는 콜백 값 흐름 분석은 그 사실을 조용히
  버리지 않고 메서드와 원인을 밝혀 실패한다("invalid class file"로 덮지 않는다). 실제 kotlin-compiler-embeddable·KGP 2.4.21
  class 41,312개는 한도와 무관하게 9.10.1과 같은 사실을 냈다(리뷰 측정).
  Gradle plugin JAR도 ASM 9.11.1을 relocation 없이 내장하지만, Android build에서는 AGP가 부모 classloader(예: root project의
  `plugins { … apply false }`)에 올린 ASM이 먼저 쓰인다. 그 ASM이 9.11 이전이면 `setComputeLimits`·`LimitExceededException`이
  없고 한도도 없다(9.10.1과 같은 동작). 그래서 한도 설정은 실행 중인 `Analyzer`에 그 메서드가 있을 때만 하고, 한도 초과는
  class를 직접 참조하지 않고 이름으로 알아본다. 이 경우 plugin의 분석 결과는 내장 ASM이 아니라 host build의 ASM이 정한다.
- Gradle wrapper를 9.8.2로 올렸다(#213 대체). gradle.org 공개 checksum으로 배포 ZIP SHA256을 확인했고 wrapper JAR checksum은
  9.8.1과 같아 `gradle-wrapper.properties`만 바뀐다. index-cost 진단은 검토한 9.8.1→9.8.2 전환을 허용한다.
- CI의 `actions/setup-java`를 6.3.0(`d1374f8…`), `gradle/actions/wrapper-validation`·`setup-gradle`을 6.4.1의 공식 tag
  commit SHA로 고정했다(#224·#215·#212 대체). 두 action이 workflow에서 쓰는 입력은 바뀌지 않았다. setup-java 6.3.0은 Java
  problem matcher(javac 오류·uncaught exception 로그를 GitHub annotation으로 바꾸는 기능)를 기본으로 등록하지 않는다. 어느 job도
  annotation을 판정에 쓰지 않으며 로그와 실패 여부는 그대로다. `actions/upload-artifact` 고정 11곳에 빠져 있던 `# v7.0.2` 주석을
  더해 모든 action 고정에 tag 주석이 있다.

## [0.26.0] - 2026-11-03

### Added

- Bounded DataBinding annotation/XML candidate evidence for same-element `requireAll`,
  multiple attributes, overload ambiguity and explicit resource-priority assertions.
  `dead`/`why` preserve exact unresolved adapter diagnostics, snapshot/MCP preserve the
  limitations, and `bindings` exposes independent compiled caller paths without adding
  retention roots. See [scope and migration](docs/DATA-BINDING-EVIDENCE.md).
- Unresolved adapter evidence follows bounded observed bytecode calls to helper
  findings without changing graph reachability. Android compiler snapshots include
  declared processor metadata inputs; inaccessible provider inputs reject the witness
  while preserving ordinary compilation.

- 0.25.0 feedback: aggregate strict/lenient keep diagnostics, shrinking-disabled and unknown
  retention evidence; repeated resource roots; bounded framework callback/mapper evidence;
  Hilt input hints and verified generation markers. See [migration and limits](docs/FEEDBACK-026.md).
- Gradle graph export options now match CLI JSON/NDJSON, origin filtering, dispatch candidate
  limits and external stubs. Snapshot limits remain 64 MiB by default and accept explicit
  values up to 1024 MiB, with matching compact write/read expansion budgets.
- Partial source traversal preserves readable siblings; declaration locations and recoverable
  fields avoid fabricated coordinates. Module metadata no longer prefixes language qualified
  names. Closed output consumers and storage failures have distinct diagnostics.

- opt-in `impact --git-base`와 MCP `change_impact`가 실제 Git base/head 또는 작업 트리 변경의
  삭제·rename 양쪽 경로를 기존 before/current 영향 탐색에 연결한다. 새 `kartograph-change-impact` v1은
  원래 graphImpact, exact snapshot SHA-256, 전체 파일 seed 정밀도, 별도 current/base freshness를 보존한다.
  commit 라벨을 source/build freshness로 대신하지 않으며 기존 기본 impact 출력·탐색 API는 유지한다.

- language-traversal 간선을 한 번 조립해 순회와 `graphRevision`에 함께 쓰는 라이브러리 API
  `TraversalEdges.prepare`, `LanguageTraversal.traverse(prepared, ...)`,
  `LanguageTraversalCodec.graphRevision(graph, traversalEdges, ...)`와 이름·한정 이름 root를 한 번 만든
  색인으로 해석하는 `TraversalRootResolver`를 추가한다. 기존 공개 시그니처와 data class 형태는 그대로다.

### Fixed

- 호출 선언 보강에서 모든 호출을 재검증하되 값이 바뀐 행만 복사하고, 변경이 없으면 기존 불변 그래프를
  재사용한다. 누락된 header의 오래된 선언은 계속 제거하며 분석 범위와 성능 게이트 예산은 바꾸지 않는다.

- bridges·`routes --role client`·schema의 snapshot USR 부착과 React Native 이벤트의 주석 판정이
  `'"'` 같은 문자 리터럴 뒤에서 어긋나던 문제를 고친다. 주석 속 emit을 사실로 내거나, 함수 머리를 놓쳐
  USR을 빠뜨리거나, 다른 함수의 USR을 한계 표시 없이 붙이던 경우다.
- Kotlin 백틱 이름(`` `isn't ready` ``) 속 `'`·`"`를 인용 시작으로 읽던 문제를 고친다. 그 뒤의 함수에서
  bridges의 snapshot USR이 빠지고, routes·schema·`bridges --messages`·`--events`가 사실을 놓치던 경우다.
- Windows에서 `bridges --rn-events` 문서의 `project`만 `\` 구분자로 남아 다른 교환 문서와 조인되지 않던
  문제를 고친다. POSIX 출력은 그대로다.
- 서로를 가리키는 `@AliasFor` 사슬에서 `routes --role server`가 StackOverflowError(exit 2)로 끝나던 문제를
  고친다. source·class root 모두, Spring이 시작할 때 거부하는 이런 별칭을 쓴 핸들러는 메타 어노테이션의
  경로를 확정 사실로 내지 않는다. dynamic 사실과 `route-coverage:` 한계로 남긴다.
- 서로를 여러 번 참조하는 설정 플레이스홀더·어노테이션 상수·경로 식 때문에 `routes`가 끝나지 않거나
  OutOfMemoryError로 끝나던 문제를 고친다. 최상위 해석마다 펼침 1만 번·새로 만든 문자 64KiB를 넘으면
  기존 placeholder·dynamic·unresolved 한계로 남긴다. 경로 식은 펼치며 읽은 식 문자 1MiB도 센다. 큰 식을
  거듭 따라가는 입력이 펼침 횟수 상한 안에서 오래 걸리지 않게 한다. 상한 안의 입력은 출력이 그대로다.
- `routes --role client`가 exit 2("unable to scan route calls")로 끝나던 두 경우를 고친다. 자기 이름을
  가리거나 서로를 가리키는 지역 `val`의 query 꼬리 증명이 스택을 다 쓰던 경우와, Retrofit
  `@Path(value = 상수, encoded = true)`처럼 함수 머리 안에서 이름을 풀던 경우다.
- `reach`·`impact --format language-traversal`의 revision 확인과 `dead --since`가 현재 디렉터리나 상대 PATH
  항목의 git을 실행하지 않도록 PATH의 절대경로 항목에서 찾은 git만 실행하고, 분석 대상 저장소 config의
  `core.fsmonitor` 명령을 끈다. filter·서명 확인·서브모듈 등 나머지 git 설정의 경계는 아래 Security 절과
  [SECURITY.md](SECURITY.md)를 본다.
- `verify-snapshot`의 사용 오류가 stderr 없이 64로 끝나던 것을 원인별 `error: ...` 문구로 알린다.
  거부 조건과 종료 코드는 그대로이며 경로·값은 싣지 않는다.
- source 경로 해석 중 프로젝트 순회가 밖을 가리키는 `.kt`/`.java` 링크·끊긴 링크·읽을 수 없는 디렉터리로
  실패하면 `unresolved-source-paths`·`unavailable-source-paths` 한계가 생성·외부 source 부재 대신 순회
  실패를 원인으로 적는다. 접두사는 그대로다.
- [SECURITY.md](SECURITY.md)가 bridge-facts의 `project`를 `.`로 설명하던 것을 고친다. bridges·routes·schema와
  `reach`·`impact --format language-traversal` 문서의 `project`는 사용자 홈이나 계정 이름을 드러낼 수 있는
  canonical POSIX 절대 realpath이므로 공개 전에 치환하거나 지운다.

### Changed

- Reuse immutable indexing values after revalidation and reduce repeated SMAP pattern allocations.
- Retain sealed Linux/JFR attribution diagnostics with bounded owned-child observations and full spooled-output comparisons.
- Record the JFR print-frame depth explicitly; legacy observations without that provenance remain unknown.
- Exclude bytecode override structure from architecture dependencies while preserving reachability.
- Read application backup-agent, component-factory and zygote-preload classes from Android manifests.
- The CLI launcher raises only HotSpot's Tier4 (C2) compile thresholds 4x, so short runs stop spending more CPU on
  one-off C2 compilations than on analysis. Same-runner interleaved measurements on eight GitHub Linux runners showed
  the smoke-gate commands at −8.5% median wall (−6.2% worst) and −14.7% CPU. The measured large-input commands
  (`metrics`, `cycles` on kotlin-compiler-embeddable) stayed within −0.4%/−1.3% (worst +2.4%); other large-input
  commands were not measured on runners. Output was byte-identical. `JAVA_OPTS`/`KARTOGRAPH_OPTS` override these flags;
  `JAVA_TOOL_OPTIONS`/`JDK_JAVA_OPTIONS` do not. Users who disable tiered compilation must also pass that mode's
  thresholds (see README "Installation and compatibility").
- Retain JUnit 4/5 lifecycle, rule, parameter and test-template methods, Dagger assisted-injection and
  component types, Hilt entry points and workers, Gson `@Expose` fields and Room type converters as
  framework roots, so a base test class without `@Test` keeps its setup callees reachable. JUnit
  lifecycle, rule and parameter annotations root only the annotated member, so unused sibling private
  helpers stay reportable; test-selecting annotations keep the owner policy.
- Martin abstractness counts only declared types: file facades, Kotlin synthetic classes and other
  synthesized or generated classes are excluded from `A`. `A` can therefore rise (facades no longer
  dilute it) or fall (synthesized abstract bases such as `Hilt_<Activity>` no longer count).
  `MartinMetric` adds `instabilityDefined`, `abstractnessDefined` and `distanceDefined`; `metrics`
  keeps its TSV columns and `0.000` placeholders but lists up to 20 units without cross-unit
  dependencies or declared types, plus a count of the rest, in a stderr `undefined-distance`
  limitation, because their `D=1.000` is not the zone of pain. Compatibility: a successful `metrics`
  run can now write that line to stderr.
- `dead` reports in every format add the `FRAMEWORK_ANNOTATION_OWNERS` limitation: owners retained by
  supported dependency-injection, serialization or runtime-entry annotations (for example a class with
  only an `@Inject` constructor, an unused `@Expose` DTO, an unregistered `@TypeConverter` class or an
  unused `@Component`) and all their members stay conservative roots and are not reported, even when no
  generated code or framework uses them. Retention and findings are unchanged.
- README documents the fixed `dead` report scope: types, file-facade top-level functions and opt-in
  private members, never unused public/protected/internal members of reachable classes, and never
  members of classes retained by manifest, XML, service, generated-code, DI, serialization or
  runtime-entry evidence.
- CI now accepts self-analysis time by a same-runner comparison with the base commit's build instead of the absolute
  5 s per command / 20 s total budget, which the same tree passed at about 15–17 s on AMD EPYC 9V45 and Intel Xeon
  6975P-C runners and failed at 21–25 s on AMD EPYC 7763 runners. The new `performance` job builds both commits and runs
  `Scripts/verify-analysis-smoke-gate.py --reference-binary` on the candidate's inputs, interleaving the two builds in
  ABBA order over six rounds after one warm-up per build. It fails when the sum of per-command medians is more than 5%
  above the base build or any command is more than 15% above it. A base build that exits 1 with strict diagnostics is
  still measured and counted; one that cannot complete a command (other exit codes, timeout, launch failure) fails
  closed (exit 2) instead of passing. The comparison is per change only: regressions below the tolerance can compound
  (ten changes at +4% are about +48%) and input growth affects both builds, so only the new 10 s / 40 s absolute safety
  cap bounds them. The cap applies to the candidate in both modes and replaces the 5 s / 20 s standalone default; the
  5 s / 20 s comparison and the ratios are recorded in the JSON and the job summary without gating. Verification only;
  product behaviour is unchanged.
- The relative performance gate measures a base build's exit 1 as a strict-diagnostic run only when stdout has that
  command's findings output: an `unreachable` row for `dead`, a final `cycles: N findings` line with N ≥ 1 for
  `cycles`, and a final `rules: N findings, M unassigned` line with N + M ≥ 1 for `rules`; `graph` and `metrics` have no
  findings exit. Any other exit 1, including HotSpot VM-initialization failures (which print to stdout) and launcher
  errors, now fails closed (`reference-failed`, exit 2, reason `exit-1-without-findings-output`) instead of being
  measured as an instant run and reported as a large candidate regression. The check keys on the base build's text
  output, so a change to these summary lines or row prefixes must keep accepting the old format while base builds
  still print it; otherwise the `performance` job fails closed and needs a human decision. Verification only;
  product behaviour is unchanged.
- The fixed-input index-cost diagnostic now uses the current analyzer (78153c3) as its baseline instead of 33f8ce1, so
  CLI outputs are byte-compared again and the pinned `dead`/`metrics` deltas and their stale-table classification are
  retired. Its semantic check decides a same-engine control from engine jar bytes: every distribution lib entry except
  the `analysis`, `export` and `cli` jars is compared, top-level lowercase `.jar` files by version-free artifact name
  and other entries (nested or uppercase jars included) by path, and unknown jars count as engine. Equal engine
  fingerprints pass only with byte-identical engine jars, while equal fingerprints with differing or unknown engine
  jars (including a missing `core` or `index` jar) and identical engine jars with differing fingerprints both fail
  closed. Verification only; product behaviour is unchanged.

- 아래 Security 절의 git 경계 때문에 filter를 실행하지 않으므로, git-lfs처럼 filter로 정규화되는 파일은 stat
  정보가 index와 다르면 커밋과 내용이 달라 보인다. 그때 `reach`·`impact --format language-traversal`은
  `--revision`·snapshot 라벨이 없을 때 싣던 `HEAD` revision을 생략하고, `dead --since`는 그런 파일과 시각만 바뀐
  파일도 범위에 넣는다. `Scripts/check-impact.py`는 그런 파일을 작업 트리 변경으로 보고 exit 2로 끝난다. 신뢰하는
  checkout이면 먼저 `git update-index --refresh`로 stat 정보를 갱신한다.
- 프로젝트 아래에 서브모듈(gitlink)이 있으면 깨끗함을 증명할 수 없어 `HEAD` revision을 생략하고(`--revision`으로
  준다) 순회 문서에 `revision-unverified:` limitation을 남긴다. `dead --since`와 `Scripts/check-impact.py`는 서브모듈이
  가리키는 커밋의 변화만 보고 서브모듈 안의 커밋하지 않은 변경은 보지 않는다. `check-impact.py`는 서브모듈이 있으면
  보고서 `limitations`에 `current: working-tree-submodules-unchecked:` 문구를 더한다.
- `-c`로 그대로 덮을 수 없는 filter 드라이버 이름(`A-Z a-z 0-9 . _ + -` 밖의 문자가 든 이름)이 있거나 git 설정을
  읽지 못하면 git을 실행하지 않는다. `HEAD` revision은 생략하고(순회 문서에 `revision-unverified:` limitation),
  `dead --since`와 PR 도우미(`Scripts/check-pr.py`·`Scripts/check-impact.py`)는 exit 2로 끝난다.
- partial clone(`--filter`로 받은 clone)에서 빠진 객체가 필요하면 받아 오지 않는다(아래 Security 절). `dead --since`와
  `check-impact.py`의 diff는 rename을 판정하지 않아 blobless clone(`--filter=blob:none`)에서도 지금처럼 동작한다. 기준
  commit의 tree가 없는 `--filter=tree:0` clone처럼 객체가 꼭 필요하면 `dead --since`는 partial clone임을 알리는 오류로,
  `check-impact.py`는 같은 안내를 덧붙인 오류로 exit 2가 되고 revision 확인은 revision을 생략한다. `Scripts/check-pr.py`는
  PR이 baseline을 고쳐 기준 commit의 baseline blob이 blobless clone에 없으면 exit 2로 끝난다. `--filter` 없이 clone하거나
  신뢰하는 단계에서 객체를 먼저 받는다.
- `schema`의 persistence `relation-use`가 관계 이름이 아닌 세 SQL 자리를 더는 사실로 내지 않는다. 같은 문장 안에서
  한정자 없이 쓴 CTE 이름(`WITH recent AS (…) SELECT * FROM recent`), 함수 인자 안의 `FROM`
  (`EXTRACT(YEAR FROM created_at)`·`TRIM(BOTH ' ' FROM name)`), `IS [NOT] DISTINCT FROM`의 피연산자(`$1` 포함)다.
  Room `@Query`, JDBC·Spring JDBC·jOOQ plain-SQL 인자, JPA native 질의, SQL 모양 문자열 리터럴, SQLDelight
  `.sq`/`.sqm`이 모두 해당한다. isthmus가 완전한 카탈로그와 맞출 때 거짓 `relation-use-without-decl` error를 내던
  원인이며, 계열의 persistence 생산자들과 같은 규칙이다. 그 자리의 자리표시자(`EXTRACT(EPOCH FROM ?)`·
  `IS DISTINCT FROM ?`)는 dynamic 사실과 `unjoined-dynamic-relations` 수에서도 빠진다. CTE 규칙은 문장 단위라 CTE와
  같은 이름의 테이블을 같은 문장에서 쓰면 그 사용도 내지 않는다. 그 밖의 출력은 그대로다.
- Gradle `kartographDependencies*` task의 build cache 키가 checkout·`GRADLE_USER_HOME` 위치와 무관해져, 같은
  의존성·class 입력이면 다른 checkout·CI agent에서도 `FROM-CACHE`로 결과를 재사용한다. task 입력
  `declarations`·`resolved`의 artifact 열은 root project·Gradle user home 기준 위치 키(`{root}/…`,
  `{gradle-user-home}/…`)가 되고, 실제 파일 위치는 새 `artifactLocations`(입력 아님)에, 키와 파일의 대응은 새
  `artifactLocationPositions`(입력)에 둔다. 두 디렉터리 밖의 artifact는 배치가 같을 때만, Android AAR 같은 Gradle
  transform 출력은 Gradle이 정한 작업 디렉터리 이름이 같을 때만 재사용한다. 보고서의 artifact 열은 예전처럼 파일
  이름이고, artifact 열에 경로를 적는 수동 task 설정도 그대로 동작한다([docs/DEPENDENCIES.md](docs/DEPENDENCIES.md)).
- **Breaking**: Gradle task가 내는 file 의존성 coordinate `file:<이름>#<해시>`의 해시를 절대경로 대신 위 위치 키로
  만든다. root project·Gradle user home 안의 파일은 보고서 coordinate와 `dependencies-v1` 지문이 checkout 위치와
  무관해진다. 두 디렉터리 밖의 파일은 root와의 상대 배치가 같을 때만 같은 지문이라, monorepo 형제 디렉터리의 jar는
  checkout마다 같아지고 `/opt/libs/vendor.jar`처럼 위치가 고정된 jar는 checkout 깊이가 다르면 달라진다(0.25.0까지는
  절대 경로가 같으면 같았다). 0.25.0 이하에서 저장한 dependency baseline·suppress의 `file:` 항목은 맞지 않으므로 다시
  capture한다. CLI `dependencies`(TSV 입력)의 출력은 그대로다.
- impact의 `--files-from`·`--symbol` 선택, language-traversal의 root 해석·root 목록·`graphRevision`,
  query 이웃 탐색, bridges·routes·schema의 snapshot 신원 부착, 저장 snapshot의 processor 출력 검증,
  JPA 명명 감지, Android resource XML 읽기, Kotlin route 소스의 문장 끝 판정, routes 경로 식의 지역 선언
  조회에서 요청·사실·정점·펼침 수에 비례해 반복하던 스캔·재읽기·복사를 줄인다. 출력은 바뀌지 않으며
  측정한 입력 밖의 속도·메모리 향상을 보장하지 않는다.

### Security

- `reach`·`impact --format language-traversal`의 revision 확인, `dead --since`, 배포본의 PR 도우미
  (`Scripts/check-pr.py`·`Scripts/check-impact.py`)가 분석 대상 저장소의 git 설정이 고른 명령을 실행하지 않는다.
  git을 부를 때마다 바로 앞에서 설정된 filter 드라이버 이름을 읽어 clean·smudge·process 명령을 빈 값으로 덮고,
  `core.fsmonitor`·서명 확인(`log.showSignature`)·textconv·외부 diff와 작업 트리 diff의 index 자동 갱신(그때
  실행되는 hook 포함)을 끄며, 서브모듈 안에서는 git을 실행하지 않는다. partial clone이 빠진 객체를 받는 lazy fetch도
  저장소에 설정된 원격 전송 명령(`remote.<name>.uploadpack` 등)을 실행하므로, 모든 git을 어떤 전송도 허용하지 않고
  (`GIT_ALLOW_PROTOCOL` 빈 값) lazy fetch를 끈(`GIT_NO_LAZY_FETCH=1`) 환경으로 실행한다. 여기 적지 않은 설정은 여전히
  따르므로, 출처를 모르는 checkout에서는 `--revision`을 명시하고 `--since`를 쓰지 않는 편이 안전하다
  ([SECURITY.md](SECURITY.md)).
- compact(v2) snapshot을 읽을 때 문자열 사전 참조와 정점 위치 참조가 펼치는 문자열을 문서마다 합계
  2,147,483,648자·33,554,432개까지만 허용하고, 넘으면 검증 전에 거부한다(exit 2, 명령마다의 일반 snapshot 읽기 오류로
  나오며 byte 상한을 올려도 풀리지 않으므로 다시 capture한다). 같은 문자열을 많은 행이 참조한
  작은 문서가 경로 검사·식별자 연결·정렬 비교를 참조 수만큼 반복시켜 CPU·메모리를 오래 쓰게 하던 문제다.
  `--graph-file`·`--base-graph`·MCP 시작처럼 저장 snapshot을 읽는 모든 경로에 적용하며 byte 상한과 달리 옵션으로
  바꾸지 않는다. 실측한 대형 capture(AGP 9.2.0 jar의 93 MiB v2: 약 3.7억 자·549만 개)는 영향이 없다. 상한 안의
  적대 문서도 읽는 데 JDK 21에서 약 50초, JDK 17에서 약 80초와 5 GB 가까운 RSS를 쓸 수 있다
  ([SECURITY.md](SECURITY.md)).

이 0.26.0 항목은 릴리스 준비 기록이다. GitHub asset 및 Gradle Portal publication/설치 검증은 별도 절차이며,
태그나 문서만으로 배포 완료를 의미하지 않는다. CLI/plugin/collector/library를 같은 버전으로 맞추고
before/current snapshot을 다시 캡처한다. 기존 impact JSON/API는 유지되며 Git 문맥은 opt-in wrapper로 추가된다.

## [0.25.0] - 2026-10-19

### Added

- 신뢰되고 정지한 Gradle application build에서 main resource inventory와 생산자 byte 지문,
  namespace 및 실제 선택된 R.jar 선언을 함께 검증한다. 선택적 layout 사실과 필드 소유권을 별도로 저장한다.
- 정확한 layout XML 경로의 변경을 non-final static int R.layout 필드와 코드·테스트 후보로 연결한다.
  기록된 literal include의 역방향 closure를 포함하고 qualifier 정의를 보존한다.
- base/current resource seed를 revision별로 분리한다. 삭제·이름 변경·없는 legacy 채널과
  같은 이름의 다른 namespace/scope를 구분하고 불충분한 근거를 unavailable/partial로 남긴다.
- XML parser의 DTD/외부 entity 거부, descriptor-relative no-follow 관측, 명시적 입력 상한,
  선택적 snapshot 크기 fallback 및 Gradle8.10.2 host Kotlin ABI 회귀를 추가한다.

### 업그레이드와 검증 범위

- matching 0.25.0 CLI/plugin/library를 사용하고 직접 JVM client를 다시 컴파일한다.
  양쪽 revision을 같은 도구·scope·설정으로 다시 빌드·캡처한다. resource-bearing snapshot 병합은 거부한다.
- [PR188의 전체 CI](https://github.com/ictechgy/kartograph/actions/runs/39159309408)는
  AGP8.7.3/Gradle8.10.2/KGP2.0.21/JDK17/SDK35 non-final R fixture의 실제 XML-only 변경,
  child/include-parent 필드·호출자·테스트, 관련 없는 layout 배제 및 stale→matched를 검증했다.
  Linux17/21 descriptor capability도 확인했다. 이 소스 CI와 아래 배포 package 검증은 별도 근거다.
- [GitHub release](https://github.com/ictechgy/kartograph/releases/tag/v0.25.0)의 7개 asset이 공개됐다.
  태그 commit은 `d7238cd5d6465219d0c1378a99e7394258b8577b`이며
  [exact-source readiness](https://github.com/ictechgy/kartograph/actions/runs/39183549453)와
  [release run](https://github.com/ictechgy/kartograph/actions/runs/39186955097)이 성공했다.
  retained plugin으로 실행한 AGP8.7.3 fixture build 두 번에서 ZIP/TAR 의미 비교 20쌍이 모두 통과했다.
  impact 17쌍은 strict 비교이며 freshness 3쌍은 검증된 root `hashNanos` 시간 필드만 제외한다.
  ZIP·TAR·plugin 해시는 release metadata와 일치한다. `publishPlugins` task는 성공했으며
  공개 Portal 표시와 독립 Portal 설치 검증은 별도다. 기존 공개 asset과 내장 문서는 변경하지 않는다.
- 제어된 성능 probe에서 current-thread allocated bytes는 감소했다. wall time과 process-lifetime peak RSS는
  혼재하며 architecture probe의 RSS 증가도 포함한다. 전체 속도·메모리 우위를 주장하지 않고,
  이전 20초 smoke gate 실패 기록을 유지한다.
- partial coverage이며 final/inlined ID, overlay/device winner, custom view, navigation,
  data/view binding과 Android inflation은 미검증이다. 신뢰된 정지 입력 전제는 악의적 동시 filesystem
  변경의 원자성·시간 상한을 제공하지 않는다. [캡처·업그레이드 안내](docs/ANDROID-RESOURCE-IMPACT.md)를 따른다.

## [0.24.0] - 2026-10-17

- [GitHub release](https://github.com/ictechgy/kartograph/releases/tag/v0.24.0)의 7개 asset이 공개됐다.
  [release run](https://github.com/ictechgy/kartograph/actions/runs/39039052702)은 packaged readiness와
  plugin publish 단계를 통과했다. 공개 asset/Portal의 독립 consumer 검증과는 별도 결과다.

### Added

- JVM `ACC_ENUM`에서 얻은 enum 상수 전체 목록을 `GraphNode.enumConstants`에 보존한다.
  unavailable과 complete-empty를 구분하고 field view pruning 뒤에도 목록을 유지한다.
  같은 enum 타입의 일반 static field나 alias를 enum 상수로 추측하지 않는다.
- 명시적 compiler `enumDecisions=true`와 `snapshot --include-enum-decisions`로 Java switch의
  authored default, Kotlin when의 authored else, 유한 리터럴 membership/negation의 타입·소스 위치를 수집한다.
  `impact --enum-expansion`은 baseline/current의 추가 상수와 current의 검토 후보·이유·미해결 coverage를 낸다.
  runtime 실행이나 실제 버그를 확정하지 않는다.
- `callPositions=true`와 `--include-source-uses`를 함께 켠 캡처도 지원한다.
  두 채널은 별도이며 기존 graph edge·retention을 바꾸지 않는다.
- impact의 중복 `--format`과 enum/source-edit/traversal 혼합 옵션을 snapshot 읽기 전에 거부한다.

### 업그레이드와 검증 범위

- CLI·plugin·collector·library를 같은 0.24.0 build로 맞추고 직접 JVM library client를 다시 컴파일한다.
  `GraphNode`·`QuerySnapshot` 공개 생성자/`copy` 형태가 바뀌므로 binary drop-in 호환성을 주장하지 않는다.
- baseline/current source revision을 각각 다시 빌드하고 같은 0.24.0 도구·scope로 새 snapshot을 만든다.
  current decision에는 성공한 compiler task의 fresh receipt/witness가 필요하다. baseline에는 complete inventory가
  필요하며 decision row는 필수가 아니다. 라이브러리 enum을 바꿨다면 그 정의를 사용하는 client도 다시 컴파일한다.
- 옛 snapshot의 누락 inventory/evidence를 empty로 취급하거나 version만 바꾸지 않는다.
  옛 reader는 새 `ENUM_CONSTANT`를 거부하거나 optional evidence를 잃을 수 있어 lossless downgrade가 아니다.
  captured enum decision의 snapshot merge/aggregation은 아직 지원하지 않는다.
- 같은 claimed output root의 enum/source 귀속만 해석한다. dependency/shadowed root·일반 equality·동적/custom
  collection·일반 filter 의미는 미해결/미지원이다. Kotlin `!in`은 지원하고 authored `!contains`/`.not()`은
  미지원으로 센다. Java 21 null/pattern collector 분기는 JDK 17 collector CI에서 미실행이다.
- [PR183](https://github.com/ictechgy/kartograph/pull/183)의
  [main CI](https://github.com/ictechgy/kartograph/actions/runs/38928690616)는 소스 빌드의 Java/Kotlin
  compiler → witness → snapshot → impact와 결합 채널을 검증했다. 이는 0.24.0 versioned head의
  release-readiness, archive 재현성, 공개 asset/Portal 소비 또는 배포 완료를 뜻하지 않는다.
  자세한 [0.24.0 migration](docs/COMPILER-EVIDENCE.md#0240-upgrade-and-enum-migration)을 따른다.

## [0.23.0] - 2026-10-15 (prerelease)

- source-use 기능을 추가한 pre-1.0 minor다.
  [v0.23.0](https://github.com/ictechgy/kartograph/releases/tag/v0.23.0)은 tag와 7개 asset이 공개됐고,
  [release run](https://github.com/ictechgy/kartograph/actions/runs/38721915580)의 Gradle plugin publish step도 성공했다.
  v0.23.0은 GitHub prerelease로 보존한다. 2026-10-18 확인 기준 latest stable은 v0.24.0이다.
- 공개 asset·Portal plugin의 독립 consumer 검증은 미완료다. publish step 성공을 독립 설치 성공으로 해석하지 않는다.
  기존 tag·asset·checksum과 발행 당시 archive 문서를 변경하지 않는다. 아래 호환성 근거의 한계도 그대로다.

### Added

- `CodeGraph.compilerSourceUseEvidence`와 `withCompilerSourceUses`·`preserveCompilerSourceUsesFrom`,
  `CompilerEvidenceIndexer.enrichWithSourceUses` 및 별도 core evidence/value 타입을 추가한다.
  `SourceUseQuery.inspect`·`SourceEditImpact.analyze`·`SourceUseCoverage.from`과 typed document/renderer는
  기존 `SymbolQuery`·`ChangeImpact`와 구분되는 additive API다.
- `snapshot --include-source-uses`는 명시한 `--compiler-evidence`·`--scope`·완료된
  `--build-witness`와 producer `callPositions=true`를 요구한다. 누락·오래된 입력은 실패하며 자동 발견하지 않는다.
- saved snapshot의 `query --source-uses`와 `impact --source-edits`는 version 1의 별도 source-use
  문서를 반환한다. ordinary `query`·`graphImpact`를 따로 유지하고 source selection을 CALL 간선으로 바꾸지 않는다.
  source-edit 결과는 변경된 정확한 target을 직접 선택한, 자신은 변경되지 않은 caller만 포함하며 전이 탐색하지 않는다.

### 업그레이드와 호환성

- 일반·compact snapshot 형식 번호는 1·2를 유지한다. 선택적 `graph.compilerSourceUses` extension의
  version은 별도로 1이다. extension 부재는 unavailable이며 captured-empty와 다르다.
  0.22 reader는 호환 graph를 읽지만 다시 저장하면 source-use extension을 잃는다. lossless downgrade가 아니다.
  source-use snapshot을 지원하지 않는 merge/aggregation 경로는 거부한다.
- CLI·plugin·collector와 직접 사용하는 library 모듈은 같은 버전/소스 revision으로 맞춘다.
  새 API 사용자는 0.23.0의 matching 모듈로 빌드하며 published 0.22.0 JAR과 섞지 않는다.
  base/current 비교가 같은 analyzer/tool version을 요구하면 두 snapshot을 같은 0.23.0 도구·설정으로 재캡처한다.
  source-use가 없거나 옛 reader에서 사라진 snapshot에도 명시적 재캡처가 필요하며 버전 필드만 고치지 않는다.
- 기존 compiled 0.22 client 실행과 11개 released class의 public declaration/descriptor 132쌍,
  19개 Stage A class의 252쌍 보존은 제한된 근거다. 모든 API·client·Kotlin source 호환성을 증명하지 않는다.
  새 Stage B API 타입은 그 19개 class inventory 밖이다. 새 API client의 구버전 실패/신버전 성공 비교는 미실행이다.
- coverage는 captured/unavailable 상태와 partial/unknown 범위를 구분하며 complete를 주장하지 않는다.
  saved report의 `currentness: notChecked`는 과거 관찰이며 live source를 읽지 않는다. 신선도는 별도 검증한다.
  기본 graph·retention·reachability·ordinary query/impact 계약은 유지하고 Gradle/MCP 자동 활성화는 없다.
  PSI/IDE 전반의 정확도·성능 우위나 삭제/테스트 생략의 근거가 아니다.
  자세한 [API·snapshot 업그레이드 안내](docs/COMPILER-EVIDENCE.md#0230-upgrade-and-api-compatibility)를 참고한다.

## [0.22.0] - 2026-10-14

### 업그레이드와 호환성

- `QuerySnapshot`의 선택적 external-retention context가 공개 JVM 생성자·기본 인자·
  `copy` signature를 바꾸므로 pre-1.0 minor 버전을 올린다. 직접 라이브러리를 사용하는
  compiled 소비자는 같은 릴리스의 모듈로 다시 컴파일하고 서로 다른 버전의 JAR을 섞지 않는다.
  기존 `ExternalRetentionCodec.parse(String)`과 `AdoptionReporter.render` JVM 진입점은 유지한다.
- 0.20.0에서 올릴 때는 아래 0.21.0의 `GraphNode` ABI·캐시·엄격한 graph reader 안내도 적용한다.
  0.21.0 태그는 보존하며 실패한 배포의 artifact나 Portal 설치 가능성을 이 버전으로 간주하지 않는다.
- 일반·compact snapshot 형식 번호는 각각 1·2를 유지한다. 선택적
  `externalRetentionContexts`가 없는 옛 snapshot은 읽지만 해당 출처 근거가 있다고 간주하지 않는다.
  옛 reader가 새 context를 보존한다고 보장하지 않는다. 원래 cross-language project·caller 경로를
  다른 module 경로로 바꾸지 않으며, context는 compiler freshness나 삭제 승인이 아니다.

### Added

- version 0 `external-retentions`의 선택적 provenance context를 dead/explain, snapshot,
  saved query와 aggregation에 보존한다. 보존 root가 0개여도 source·limitation context를 유지한다.
  version 1의 알려진 필드를 검증하며 알 수 없는 양의 version은 제한된 opaque context로 남긴다.
- 문서 크기·깊이·배열 수와 portable JSON admission을 제한하고, 중복 decoded key·잘못된 Unicode·
  날짜·숫자를 거부한다. source 배열의 원래 순서·중복과 외부 caller/evidence 경로를 유지한다.

### Fixed

- indexing 중 interrupt가 발생해도 cooperative worker cleanup을 기다린 뒤 archive 범위를 벗어난다.
  반복 interrupt가 기존 30초 총 기한을 늘리지 않으며 caller interrupt를 복원한다.
  비협조적인 worker의 강제 종료를 보장하지 않고 cleanup timeout을 보고한다.

### Changed

- cycles/rules/metrics는 사용하지 않는 dispatch-model 간선 생성을 기존 export 선택 경로로 제외한다.
  전체 bytecode·metadata·runtime 분석과 validation은 유지하며 기본 graph/dead·cache API는 바꾸지 않는다.
- export origin filter가 간선을 제거하지 않았고 compiler 위치 근거가 비어 있는 경우에만
  동등한 그래프의 재구성을 생략한다. 실제 제거와 compiler 위치 상태가 있는 경우는 기존 경로를 유지한다.
  고정 비교와 ordinary CI에서 검증했으며 모든 입력에서의 속도 향상을 보장하지 않는다.
- JSON smoke receipt에 선택한 Java·runner·resource의 제한된 관찰과 전용 순차 실행의
  waited-child CPU를 추가한다. 관찰 실패는 기존 결과를 바꾸지 않으며 20초/5초 예산과 측정 순서는 유지한다.

## [0.21.0] - 2026-10-14 (태그 공개, 배포 미완료)

- GitHub 태그·release 페이지는 공개됐으나 [원래 release 실행](https://github.com/ictechgy/kartograph/actions/runs/38510131118)이
  smoke 총합 20.346초로 20초 예산을 넘겨 중단됐다. 배포 asset과 Portal plugin은 발행되지 않았다.
  기존 태그와 실패 기록을 보존하며 아래 항목은 해당 태그의 소스 변경을 설명한다.

### 업그레이드와 호환성

- 0.20.1 준비본은 발행하지 않았으며 아래 수정 사항과 함께 0.21.0에 포함한다.
- `GraphNode`에 `sourceDeclaration`, `kotlinSourceName`, `kotlinDefaultBridge`가 추가되어
  JVM 생성자·`copy`의 binary signature가 바뀐다. 라이브러리를 직접 사용하는 compiled 소비자는
  같은 릴리스의 모듈로 다시 컴파일한다. 이전 버전과 새 버전의 모듈 JAR을 섞지 않는다.
- class 인덱스 캐시 형식은 7에서 9로, hierarchy 캐시 형식은 3에서 4로 바뀐다.
  이전 캐시 항목은 다시 파싱하며 사용자가 캐시를 수동 삭제할 필요는 없다.
- 일반·compact snapshot 형식 번호는 각각 1·2를 유지한다. 선택적 `sourceDeclarations`,
  `kotlinSourceNames`, `kotlinDefaultBridges` 표가 없는 옛 snapshot도 읽지만 새 근거가 있다고 간주하지 않는다.
  옛 reader가 새 근거를 보존한다고 보장하지 않는다.
- graph JSON의 선택적 node 근거와 NDJSON의 `sourceDeclaration` record를 엄격하게 제한하는
  소비자는 reader의 허용 필드·record 종류를 확인한다. CLI·Gradle plugin·선택적 compiler collector
  JAR·runner·cache adapter는 같은 릴리스로 함께 설치한다.

### Added

- 현재 소스 선언 위치를 compiler 위치와 구분해 그래프·snapshot·saved query에 보존한다.
  지원하는 같은 인자 수의 method overload는 타입과 compiler 줄 근거가 함께 유일할 때만 연결한다.
- Kotlin metadata와 실제 bytecode CALL이 함께 증명한 기본 인자 bridge의 원본 선언과
  Kotlin 함수 이름을 JVM identity와 구분해 제공한다.
- 고정 Java/Kotlin fixture의 embedded PSI 비교와 inline·default argument·lambda lowering
  경계 실험을 재현 가능한 소스·오라클과 함께 제공한다. 전체 프로젝트 정확도나 성능 보장은 아니다.

### Fixed

- generic signature 참조와 유효한 virtual dispatch 후보를 보존하고 프로젝트 호출 해석을 보완한다.
- generic method 안의 lambda를 포함한 유효한 class 파일을 shared reference visitor가 잘못 거부하던
  문제를 고친다. 완전한 compile root를 사용하는 `dependencies` 명령의 정상·strict 종료와 진단을 검증한다.

### Changed

- DOT escaping의 문자 boxing과 layer 규칙의 동일 glob pattern 반복 컴파일을 줄인다.
  기존 출력·규칙 계약은 유지하며 작은 비교 실험의 결과를 모든 입력에 대한 속도 보장으로 일반화하지 않는다.
- CI smoke gate는 완료된 측정의 명령별 표본을 JSON으로 남긴다. 시간 예산·판정 계산은 바꾸지 않는다.

## [0.20.1] - 2026-10-11 (미발행, 0.21.0에 포함)

### Fixed

- JVM subclass owner로 기록된 상속 static·super 호출과 field 접근을 실제 프로젝트 선언에 연결한다.
  호출 횟수·줄·원래 operand를 보존하며, hiding·인터페이스 field 우선순위·누락된 hierarchy를 구분한다.
- 같은 JVM operand에 super 호출과 virtual 호출이 함께 있어도 정확한 호출의 근거만 별도로 보존한다.
  virtual 호출의 줄·횟수를 직접 호출의 근거로 옮기지 않으며 `--dispatch direct`에서도 super 호출을 유지한다.
- 상속한 static·super 호출을 해석한 사실을 불확실한 virtual dispatch로 계수하지 않는다.

## [0.20.0] - 2026-10-09

### Added

- 선택적 compiler-selected CALL 위치와 완료 witness를 실제 compiler identity·artifact/source hash로 확인하고 graph·snapshot·saved query에 보존한다. Gradle snapshot과 zero-skip 통합 검사를 함께 제공한다.

- 큰 그래프는 CLI와 Gradle graph task에서 JSON을 순서대로 쓰며, CLI는 NDJSON과 고정 헤더 Neo4j CSV도 제공한다. 출처 제외·후보 수 상한·입력별 모듈 이름·외부 stub을 명시적으로 선택할 수 있다.
- NDJSON/CSV 간선은 출처별 정적 관찰 가중치를 보존하며 합치고, dispatch 후보를 실제 override와 구분한다.
- package 선언으로 소스 경로 후보를 좁히고 모호함·부재를 나눠 보고한다. 유일한 타입·직접 field/property·method·명시 constructor 선언은 현재 소스의 줄로 보강하고 관찰 속성을 구분한다.

### Fixed

- 외부 stub의 JVM signature를 원래 JVM identity 형식으로 보존한다. 간선 관찰을 중복으로 추가하지 않는다.
- CSV 쓰기 실패 때 이번 호출의 임시 트리를 정리하고 원래 오류를 보존한다. 기존 목적지·reservation을 덮어쓰지 않는다.

## [0.19.0] - 2026-10-08

### Added

- 직접 bytecode CALL의 호출부 줄을 `query` 이웃의 선택적 `references`와 그래프의 `callSiteLines`로 제공한다.
  Kotlin SMAP은 자신의 소스 파일의 identity 줄만 채택하며 기존 선언 위치·column·offset을 바꾸거나 추측하지 않는다.
- 일반·compact snapshot은 선택적 sparse `callSiteEvidence`를 보존한다. 필드가 없는 옛 snapshot은
  `call-site-lines:` 한계를 알리고, 새로 인덱싱하는 merge는 입력 snapshot의 나이와 관계없이 새 근거를 보존한다.

### Fixed

- snapshot JSON을 모두 만든 뒤 검사하던 byte 상한을 인코딩 중에 적용한다. 선택한 상한과 trailing newline을
  같은 UTF-8 예산으로 세며, 초과 입력은 부분 문서 대신 기존 크기 오류로 실패한다.

### Changed

- `CodeGraph.enrichedWith`가 정규화된 정점·사실을 재사용하고 새 간선만 합친다. runtime·dispatch 보강에서
  전체 그래프를 반복 정리하는 비용을 줄이며 기존 생성자와 간선 순서·가중치·검증 경계는 유지한다.

- `GraphEdge`와 `SymbolQueryNeighbor` 생성자·copy의 binary signature가 바뀐다. JVM 라이브러리를
  직접 사용하는 compiled 소비자는 같은 릴리스의 모듈로 다시 컴파일한다. JSON 선택 필드와 옛 snapshot 읽기는 유지한다.
- class 파싱 캐시 형식을 7로 올려 호출부 줄이 없는 형식 6의 항목을 다시 파싱한다.
  같은 간선의 weight와 줄은 한 번의 누적 순회로 결합하며 간선 출처는 구분한다.

## [0.18.2] - 2026-10-01

0.18.1 기록의 SQL 함수 추출 수정을 이번 발행본에 포함한다.

### Fixed

- 의존성 분석 설치 예제와 compiler collector 안내의 버전을 현재 릴리스와 맞춘다.

## [0.18.1] - 2026-10-01 (미발행)

배포 문서의 설치 버전 검사에서 중단되어 아카이브·Portal에 발행하지 않았다. 태그는 유지한다.

### Fixed

- SQL FROM/JOIN의 테이블 값 함수를 관계로 추측하지 않고 미해석 피연산자로 센다.

## [0.18.0] - 2026-09-30

### 요약과 업그레이드 주의

- 새 명령과 형식: `routes --role client`(선언 래퍼·`java.net.URL`·Retrofit·Spring RestTemplate/RestClient/WebClient/
  `@HttpExchange`), `routes --role server`(Spring MVC·WebFlux, `limitationScopes`), `impact --format language-traversal`과
  새 `reach`, `schema`의 JPA·Spring Data persistence 사실, Gradle plugin `snapshot merge`. 세부는 아래 절이다.
- isthmus 호환: `routes`·`language-traversal` 문서는 isthmus http 도메인과 `trace`가 있는 isthmus-cli 0.10.0 이상(발행 예정)이
  필요하다. isthmus-cli 0.9.0은 이 문서를 거부한다. 벤더링한 적합성 벡터 lock은 isthmus `76b6141`이다.
- 동작 변경: class 인덱스 캐시 형식이 4(0.17.0)에서 6으로 바뀌어 업그레이드 뒤 첫 실행에서 옛 캐시 항목을 한 번 다시
  파싱한다. `schema`는 JPA 프로퍼티 이름을 그대로 컬럼으로 내던 동작 대신 감지한 Hibernate 명명 전략을 적용하며
  `jpa-persistence-sources:` limitation이 없어졌다. `bridges`·`schema`는 신선도가 확인된 snapshot에 사유가 빈
  `graph-file-freshness-matched: ` 한계를 더 이상 싣지 않는다. 이스케이프된 따옴표(`"\""`) 뒤 문자열 리터럴을 이제 리터럴로 읽어
  `bridges`·`schema` 결과가 달라질 수 있다.
- Gradle plugin: resource witness의 외부 디렉터리 슬롯 이름이 바뀌어 `processResources`가 한 번 다시 실행될 수 있다.
  `snapshot merge` 병합본의 `memberScopes`를 모르는 0.17.0 이하는 병합본을 `build-scope-mismatch`로 거부한다(fail-closed).
- 바뀌지 않은 것: `impact` 기본 출력(`kartograph-impact` v1), 도달성·dead·query 결과, 단일 capture snapshot 바이트.

### Added

- `routes --role client --project <dir> [--wrappers <http-wrappers.json>] [--include-tests] [<source-root>...]`가
  isthmus http 도메인용 `"target": "http"`, `"roles": ["client"]` `bridge-facts` 문서로 클라이언트 HTTP
  호출(`route-call`)을 낸다. isthmus `http-wrappers` v1로 선언한 래퍼(생성자 위치 인자, 기본 동사,
  순서가 바뀐 명명 인자, `methodEnum`·`.name`), 경로·동사를 증명한 `java.net.URL` 요청, Retrofit 동사
  어노테이션을 읽는다.
- 경로 해석은 isthmus `url-compose`·`http-template` 공유 벡터를 따른다. 같은 파일 상수, 세그먼트 전체
  보간(`{}`), query 꼬리와 `?`로 시작함을 증명한 끝 지역 변수 제거, userinfo·query·fragment 제거와
  고엔트로피·웹훅 세그먼트 마스킹을 적용한다. 벡터는 `fixtures/isthmus-conformance/`에 lock과 함께
  벤더링하고 테스트가 sha256 대조 뒤 모든 생산자 케이스를 실행한다.
- 테스트 소스 세트는 기본 제외(`sourceSets.tests: "excluded"`)이며 `--include-tests`는 `testSource`를
  단다. 낡은 선언(`http-wrapper-unresolved:`), 선언되지 않은 싱크(`http-wrapper-undeclared:`), 모델링하지
  않은 클라이언트(`route-call-coverage:`), 미상 base 뒤 상대 경로(`ambiguous-base-join:`)는 추측한 사실
  대신 limitation으로 계수한다.
- `impact --format language-traversal`이 isthmus `trace`용 `language-traversal` v1 역방향 문서를, 새 `reach`
  명령이 정방향(`dependencies`) 문서를 낸다. 여러 root를 한 번에 순회해 정점마다 닿는 모든 root(`roots`, 최대 64개와
  `rootsTruncated`), 최단 via 목격, root별 하한 근거 등급(`evidence`), 잇지 못한 호출(`unresolvedCalls`)을 싣는다.
  `--roots-from`은 routes·schema의 bridge-facts 문서를 root 목록으로 받는다. 결과는 무작위 그래프에서 root별 전수
  BFS와 대조해 검증한다.
- `--dispatch direct|bound|candidates|all`(기본 `candidates`)로 따를 dispatch 간선을 고른다. 구현이 하나로 정해지는
  프로젝트 수신 타입의 dispatch는 `bound`, 그 밖의 계층 후보는 `candidate`이며, `FunctionN`/SAM `invoke`에서 모든
  람다·익명 class 본문으로 퍼지는 후보는 기본에서 빼고 `lambda-dispatch-excluded:`로 계수한다.
- `language-traversal` 문서가 `revision`과 `graphRevision`을 cartograph와 같은 규칙으로 싣는다. `revision`은
  `--revision <rev>`(임의의 revision 문자열), snapshot의 commit 라벨, 프로젝트 디렉터리에 커밋하지 않은 변경·추적되지
  않은 파일이 없을 때의 git `HEAD` 순이며 작업 트리가 더러우면 뺀다. 고친 소스 위에서 `HEAD`를 실으면 isthmus가 낡은
  분석을 최신으로 보기 때문이다. git은 CLI 계층만 부른다. `graphRevision`은 snapshot 파일 바이트 해시 대신 정점
  id·종류, 간선 종류·출처, 순회 근거 등급, 어휘적 소속과 그 캡처 여부, 잇지 못한 호출 수의 `sha256:` 내용 해시라서
  같은 snapshot의 `impact --format language-traversal`과 `reach`가, snapshot 표기(`--compact`·`--include-paths`)와
  무관하게 같은 값을 낸다. root와 `--revision`에 isthmus가 거부하는 제어 문자(C0·DEL·C1·U+2028·U+2029)나 짝 없는
  서러게이트가 있으면 문서를 만들기 전에 종료 코드 64로 거부한다.
- `snapshot`이 classfile `EnclosingMethod`를 `graph.enclosures`로 싣는다. 순회는 람다·익명 객체·suspend 람다 본문을
  감싼 선언의 일부(`contains`, `direct`)로 잇는다. 이 필드가 없는 옛 snapshot은 `lexical-enclosures-unavailable:`로 알린다.

### Changed

- `routes`가 JVM 신원을 붙이지 못한 사실을 `missing-route-usrs:`로 센다. `--graph-file` snapshot의 source 경로가
  공통 접두사만큼 어긋나면 snapshot과 routes의 `--project` 불일치를 접두사와 함께 밝히고, snapshot이 stale이거나
  없을 때도 이유를 적는다. 전에는 usr가 조용히 0건이 됐다.
- class 인덱스 캐시 형식을 0.17.0의 4에서 6으로 올렸다(5를 거쳐 콜백 사실로 6). 옛 캐시 항목은 한 번 다시 파싱된다.

### Retrofit baseUrl 결합 (Added·Changed)

- `routes --role client`가 Retrofit 서비스 인터페이스를 만드는 `create` 호출(`create(Api::class.java)`·`create(Api.class)`·
  `create<Api>()`, `Class<T>`·reified 생성 함수의 호출)을 찾아 수신 식의 `baseUrl`을 따라간다. 같은 식의 빌더 사슬
  (`apply { baseUrl(…) }` 포함), 지역 `val`, 속성(`= …`, `by lazy`, getter, `var`·Java 필드의 모든 대입), 함수 몸체, 한정자가
  맞는 Dagger/Hilt `@Provides` provider(`@Inject` 생성자·필드, `@Provides` 매개변수), Koin `single`·`factory`와 `get()`을 읽는다.
  하위 서비스로 만든 결합은 상위 서비스 인터페이스의 상속 메서드에도 적용한다. 테스트 소스의 `create`는 보지 않는다.
- base가 리터럴(문자열·템플릿·같은 파일/다른 파일 상수·읽기 전용 속성·`HttpUrl.get`/`toHttpUrl` 래퍼·가장 가까운 모듈의
  `buildConfigField` 리터럴)이면 Retrofit 사실이 `authority`와 OkHttp RFC 3986 규칙으로 base 경로를 결합한 `pathAnchor: root`
  템플릿을 싣는다(`items/{id}` + `https://h/shop/v2/` → `/shop/v2/items/{}`, `../v1/x` → `/shop/v1/x`). base가 여럿이면(여러
  `create`, 빌드 타입마다 다른 `BuildConfig`) base마다 사실 하나다. isthmus workspace link의 `match.hosts`로 귀속된다.
- base를 풀지 못하면 `pathAnchor: base`를 유지하고, Retrofit 인스턴스를 담은 선언을 찾았으면 그 소스 한정 id를 새 route-call
  필드 `baseRef`(`kt:<pkg>.<Type>.<member>`, Koin 한정자는 `#named:x`)로 싣는다 — `match.baseRefs`로 귀속할 수 있다. 그런
  서비스 수는 `unresolved-base-url:`로 센다. 실행 시점 값·모호한 DI 결합·`/`로 끝나지 않는 base 경로는 authority를 만들지 않는다.
- URL을 바꾸는 OkHttp 인터셉터(`intercept` 몸체·인터셉터 람다 안의 `newBuilder()` 뒤 `url`·`host`·경로 변경)가 있으면 모든 Retrofit base를 버리고
  `url-rewrite-interceptors:`로 센다(헤더만 바꾸는 인터셉터는 세지 않는다).
- 검증: Retrofit 2.12.0 + MockWebServer 오라클에 코퍼스 팩토리로 만든 baseUrl 결합 케이스 10개를 더해 54케이스 중 일치 48·
  이유 있는 dynamic 6·불일치 0(결합 전 불일치 10). pythograph Phase 6 e2e에서 Android 주문·결제 호출이 isthmus trace 체인의
  `OrderViewModel.refresh`·`CheckoutViewModel.pay`까지 닿고 `unattributed-calls-omitted`가 사라졌다.

### Retrofit 인터셉터 client 결합 (Changed·Fixed)

- URL을 바꾸는 OkHttp 인터셉터 하나가 프로젝트의 모든 Retrofit base를 버리던 규칙을 인스턴스별로 좁혔다. 재작성 인터셉터(class·
  `object`와 그 하위 타입·`Interceptor { … }` 람다·익명 객체·부착 호출 안 람다)가 만들어지는 모든 곳에서 `addInterceptor`·
  `addNetworkInterceptor`까지 값의 흐름을 따라가고, Retrofit `client(…)`·`callFactory(…)`의 OkHttpClient를 base와 같은 DI 규칙
  (`@Provides` 한정자·Koin `get(named(…))`·속성·함수 몸체)과 빌더 사슬·`newBuilder()` 복사본·빌더 지역 변수로 풀어, 재작성이 붙은
  client를 쓰는 인스턴스의 base만 버린다. `client`를 주지 않은 Retrofit은 인터셉터 없는 기본 client다.
- 인스턴스마다 `url-rewrite-interceptors: Retrofit instance <baseRef> …` 한 줄을 내고, 모든 재작성이 원래 요청 URL의 authority만
  바꿈을 증명하면 숨은 요청(root 템플릿·상대 경로 접미사·리터럴 동사)의 isthmus 호출 측 `limitationScopes`를 싣는다.
- 보수 규칙: `Authenticator`·`EventListener`는 `NONE`이나 몸체에 재작성이 없는 프로젝트 구현만 요청을 바꾸지 않는 것으로 보고,
  OkHttpClient임을 증명하지 못한 `callFactory`는 재작성으로 본다. 재작성·부착의 흐름이나 base를 푼 인스턴스의 client를 하나라도
  증명하지 못하면(목록·반복문·래퍼·다른 함수 인자, `interceptors()` 조작, 매개변수 빌더·확장 함수 안 부착, 어디에도 붙지 않은 재작성,
  상위 타입 `@Provides`·`@Binds`, 원천을 모르는 client) 이전처럼 모든 base를 버리고 이유를 적은 프로젝트 한 줄로 센다.
- 수정: 재작성 client는 전체 URL·network-path 어노테이션의 host도 바꿀 수 있어 그 사실의 `authority`도 믿지 않는다(이전에는 인터셉터가
  있어도 어노테이션 host를 실었다). 새 요청 생성(`Request.Builder()`·`Request(…)`), 원래 요청이나 그 사본이 아닌 요청을 넘기는
  `chain.proceed(x)`, `newBuilder().apply { url(…) }`, 부착 호출 괄호 안의 Java 람다, Java `Interceptor x = …` 초기식도 재작성으로 센다.
  `Authenticator`는 돌려주는 요청이 모두 `null`·`response.request()` 계열일 때만 요청을 바꾸지 않는 것으로 본다.
- 내부: #123의 DI·속성·함수 몸체·Koin 추적을 `SourceValueResolver`로 옮겨 Retrofit base 해석과 OkHttpClient 해석이 공유한다.
- 검증: Retrofit 오라클에 인터셉터 결합 코퍼스(`interceptor-client`, 규칙마다 케이스 18개)를 더해 로컬 프록시로 실제 요청을 기록했다
  (Dagger 2.59·Koin 4.2.2, Maven Central). 일치 7·재작성으로 base를 버림 11(기록이 모두 재작성을 확인, 스코프 8개가 기록한 요청을 덮음)·
  불일치 0이며, 변경 전 `main`(5564cb3)은 18개 사실 모두 authority가 없었다. 기존 54케이스 기록은 바뀌지 않았다.

### Spring HTTP 클라이언트 route-call (Added·Fixed)

- `routes --role client`가 Spring `RestTemplate`(`getForObject`·`postForEntity`·`exchange`·`execute` 등)·`RestClient`·`WebClient`
  (`get()`…`method(…)` 뒤 `.uri(…)`) 호출과 `@HttpExchange` 인터페이스 메서드를 `route-call`로 낸다. 수신 식이 Spring 클라이언트임을
  증명한 호출만 보고, URL은 문자열 템플릿·`UriComponentsBuilder` 사슬·`URI`·빌더 람다를 읽는다. `@HttpExchange` 사실의 신원은
  인터페이스 메서드이고, 명령형 호출은 감싸는 메서드다.
- base URL은 빌더 사슬(`baseUrl`·`RestTemplateBuilder.rootUri`·`DefaultUriBuilderFactory`)·`@Bean`(타입·`@Qualifier`·`@Primary`·이름)·
  `@Value("${key}")`(저장소 안 기본 프로필 설정)로 풀고, Spring Framework 6.2.19·Boot 3.5.16 소스로 확인한 규칙으로 잇는다 —
  `UriBuilderFactory`는 문자열 연결 뒤 `//` 축약(`/api` + `users` = `/apiusers`), `rootUri`는 `/`로 시작하는 템플릿에만 붙는다.
  `@HttpExchange`는 타입·메서드 url을 `HttpServiceMethod.initUrl`처럼 잇고 `createClient`에 쓴 어댑터 클라이언트의 base를 쓴다.
  풀지 못하면 `pathAnchor: base`와 `baseRef`, `unresolved-base-url:`이고, 다른 프로필이 바꾸는 설정 값도 같은 접두사로 알린다.
  `service`는 싣지 않는다(대상 서비스 이름은 호출자 저장소에 없다 — link의 `match.hosts`·`match.baseRefs`로 귀속한다).
- 모델링하지 못한 요청 모양(`RequestEntity`, 클라이언트로 증명하지 못한 수신 식)은 `route-call-coverage:`로 센다. Spring 클라이언트
  import만으로 파일 전체를 모델링하지 않은 클라이언트로 세던 계수는 빼고, Feign(`org.springframework.cloud.openfeign.`)을 더했다.
- 합성 Spring Boot 앱 32개 호출의 실행 오라클(로컬 프록시 기록)과 모두 일치한다(변경 전 사실 0건). 서비스 A 핸들러 → RestClient →
  서비스 B route 체인이 isthmus trace workspace link로 이어진다([experiments/phase7b-spring-clients](experiments/phase7b-spring-clients/README.md)).
- 수정: 한 줄 식 몸체 Kotlin 함수(`fun f() = client.get()…`) 안의 사실이 `symbol.usr`를 잃던 결함 — 주 생성자가 있는 클래스 머리가
  Java 선언 정규식에 맞아 더 좁은 범위로 이겼고, 식 몸체는 뒤 선언의 `{`까지 범위를 잡았다. Kotlin 파일에는 Java 선언 모양을 쓰지 않고
  식 몸체는 식이 끝나는 줄까지로 잡는다.
- 내부: Retrofit base 해석의 소스 범위 도구(지역 선언·매개변수·속성 대입·`return`)를 `SourceScopes`로 옮겨 Spring 해석과 공유한다.
- 적합성 벡터를 isthmus `76b6141`로 다시 벤더링했다. isthmus #131이 이 결합 규칙을 base 결합 표에 받아 url-compose 벡터
  `base-join/spring-*` 13개(`producer:kartograph`, join `spring-uri-builder`·`spring-root-uri`·`spring-http-exchange`)로 고정했고,
  `RouteConformanceTest`가 케이스마다 합성 Kotlin 클라이언트를 실제 `RouteCallScanner`로 스캔해 템플릿·앵커·authority·
  `ambiguous-base-join:`을 비교한다(13개 모두 통과, 생산자 코드 변경 없음). 새 suite `http-dispatch`도 lock에 더했다 — 생산자 케이스는
  `order` 검증뿐이고 kartograph는 `order`를 내지 않으므로(서버 문서는 항상 `specificity`) 다른 생산자 규칙이 생기면 실패하도록만 검사한다.

### Spring 서버 라우트 (Added)

- `routes --role server --project <dir> [--graph-file <snapshot> [--input-bindings <file>]] [--service <name>] [--include-tests] [<source-root>...]`가
  Spring MVC·WebFlux 어노테이션 controller를 isthmus http `route-decl` 사실로 낸다(`"roles": ["server"]`,
  `"dispatch": "specificity"`). `@RequestMapping`·`@GetMapping` 계열·`@HttpExchange` 계열, 명시 `@AliasFor`로 병합한
  사용자 합성·메타 어노테이션, 인터페이스·상위 class에서 물려받은 매핑, 클래스×메서드 경로 곱, 동사 합집합과 동사 없는
  매핑의 `ANY`를 spring-webmvc 7.0.8 규칙대로 다룬다. 근거와 규칙표는 [Spring 서버 라우트](docs/SPRING-ROUTES.md)다.
- 신선한 `--graph-file`이 있으면 snapshot provenance의 class root에서 바이트코드 어노테이션 값(컴파일러가 접은
  Java·Kotlin 상수)을 읽고, `symbol.usr`는 snapshot에 있는 핸들러 메서드 JVM id(`impact`·`reach`와 같은 id)다. 위치는
  소스의 어노테이션 토큰이며 소스만 있을 때는 프로젝트 안 상수 색인으로 값을 푼다. snapshot 형식은 바꾸지 않았다.
- 저장소 안 Boot 설정의 기본 프로필로 `server.servlet.context-path`·`spring.webflux.base-path`와 `${key:default}`
  플레이스홀더를 푼다(저장소 어디에도 없는 키의 기본값만 `configDefault`). 기본값이 아닌 `spring.mvc.servlet.path`,
  `addPathPrefix`, 다른 프로필 재정의, 웹 스택 미상은 `unresolved-route-prefix:`와 `base` 앵커로 알린다.
- `trailingSlash`(Boot 3 이상 `strict`, Boot 2 `optional`, 버전 미상은 생략과 `route-framework-version-unknown:`),
  `narrowed`, 정규식 경로 변수의 `paramConstraints`(포함 관계를 증명한 모양만 `int`·`uuid`·`slug`), 끝 `/**`·`{*path}`의
  접두사 decl 펼침(usr가 있을 때 `catchAllPrefix`)을 싣는다. 템플릿으로 옮길 수 없는 경로·풀지 못한 상수·플레이스홀더는
  dynamic 사실과 `route-coverage:`로, 프레임워크 제공 경로(`/error`, 정적 리소스, actuator, Security, springdoc 등)는
  `framework-provided-routes:`로, 함수형 라우터·view controller·서블릿 등록·JAX-RS·AntPathMatcher는 `route-coverage:`로 센다.
- 검증: 공개 Spring Boot 앱 3개(spring-petclinic, spring-petclinic-kotlin, spring-petclinic-rest)와 합성 MVC·WebFlux 앱의
  `/actuator/mappings` 대비 정밀도 100%(바이트코드·소스 모드 모두). 합성 앱 소스와 기록한 오라클을
  `fixtures/spring-routes-corpus/`에 두고 `SpringRouteCorpusTest`가 대조한다. `missing-route-usrs:` 문구가 사실 종류
  (`route-decl`·`route-call`)를 밝힌다.

### Spring 라우트 limitation 스코프·CRUD 미해결 분류 (Added·Changed)

- `routes --role server`가 `framework-provided-routes:`를 제공자마다 한 줄로 내고, 받을 수 있는 요청의 상한을 증명한 제공자에
  isthmus http `limitationScopes`를 붙인다: 오류 컨트롤러(`/error`, 모든 method), welcome page(루트), 정적 리소스·webjars
  (`static-path-pattern`·`webjars-path-pattern` 접두사, `GET`·`HEAD`), actuator(base-path), springdoc(`GET`·`HEAD`), H2 console.
  원소는 context-path·base-path를 붙인 요청 경로이고, 설정을 확정하지 못하거나 다른 프로필이 바꾸면 그 제공자의 스코프를
  생략한다. Spring Security·Data REST·GraphQL은 스코프 없이 문서 전체에 적용된다. isthmus `78d3dee` 측정에서 error 판정
  가능 비율이 spring-petclinic 0%→57.1%, spring-petclinic-kotlin 0%→56.7%가 됐고(spring-petclinic-rest는 Security 때문에
  0%), 거짓 error는 0건이다.
- Spring이 빈 값을 받는 자리(마지막 요소 `*`, 부분 세그먼트의 변수·`*`)를 빈 값으로 채운 decl을 함께 낸다. 원본 포함 16개를
  넘으면 dynamic과 `route-template-expansion-capped:`다. 부분 세그먼트 `*`(`/files/*.json`)는 이제 dynamic이 아니다.
  `setMatchOptionalTrailingSeparator(true)`만 있는 프로젝트는 `trailingSlash: "optional"`이다.
- isthmus 적합성 벡터를 `78d3dee`로 다시 벤더링했다(`http-template`의 Spring PathPattern 15건, 새 `http-limitation-scope`).
  `RouteConformanceTest`가 `producer:kartograph` 케이스를 실제 서버 생산자로 돌린다.
- `reach`·`impact --format language-traversal --persistence-facts <file>`: `schema --graph-file` 문서가 호출 줄에서 호출자에
  그 저장소의 relation을 귀속한 상속 Spring Data 저장소 호출(`save`·`findById` 등, 프로젝트 저장소 인터페이스 owner)을
  `unresolvedCalls`에서 빼고 `persistence-modeled-calls: N`으로 알린다. fragment 재정의나 프로젝트 저장소 구현 class가 있으면
  빼지 않는다. spring-petclinic에서 isthmus trace의 `reach-possibly-incomplete`가 사라졌다.
- JPA 명명 전략과 Spring 라우트 설정의 Spring Boot 버전 검출을 `SpringBootVersions` 하나로 합쳤다. 표지 목록·버전 해석·카탈로그
  참조 해석을 공유하고, 형식마다 인정하는 소비자를 적어 두 쪽이 합치기 전에 읽던 형식 집합을 그대로 지킨다(동작 불변). 형식을
  합집합으로 넓히면 plugin 버전과 다른 버전을 고정한 starter 좌표가 함께 있을 때 라우트 설정의 버전이 "모름"으로 바뀐다.

### Spring Security·Data REST·GraphQL limitation 스코프 (Added·Changed)

- `routes --role server`가 Spring Security `framework-provided-routes:`에 스코프를 붙인다. `@Bean` 메서드가 `HttpSecurity`
  하나로 `SecurityFilterChain`을 만들고 몸체가 DSL 호출(lambda·chained·Kotlin `http { }`)과 `build()`뿐이면, 필터가 직접 응답하는
  경로(`LogoutFilter`의 `logoutUrl` — CSRF가 꺼지면 GET·POST·PUT·DELETE, form login 처리 URL의 POST, 기본 로그인·로그아웃 페이지와
  `/default-ui.css`의 GET, `oauth2Login`의 `/oauth2/authorization`·`/login/oauth2/code`, 7.x 보호 자원 메타데이터)를 context-path 아래
  요청 경로로 싣는다. 체인 bean이 없거나 모두 조건부거나 앱이 여럿이면 Boot 기본 체인(`formLogin`·`httpBasic`) 경로를 더한다. 모르는
  호출·configurer·사용자 필터·`RequestMatcher`·`WebSecurityCustomizer`·`Customizer` bean·spring.factories configurer·리액티브
  Security·Boot 2·일부 source 루트 스캔이면 이전처럼 문서 전체에 적용한다. 근거는 Spring Security 6.0.8·6.5.5·7.1.0과 Spring Boot
  3.0.13·3.5.6·4.1.0 공식 소스다.
- Spring Data REST는 `spring.data.rest.base-path`가 루트가 아니고 Boot 자동 구성 모듈이 있으며 코드가 base path를 바꾸지 않을 때 그
  아래 전체(모든 method)로, GraphQL은 `spring.graphql.http.path`·옛 `spring.graphql.path`·기본 `/graphql`과 `/schema`, GraphiQL,
  WebSocket 경로의 GET·HEAD·POST로 좁힌다. 값을 풀지 못하면 스코프를 생략한다.
- Spring Security 표지를 넓혔다. starter 없이 `spring-security-web`·`-config`나 OAuth2 starter만 써도 Security 한계를 낸다.
- isthmus `c395c59` 재측정에서 error 판정 가능 비율이 spring-petclinic-rest 0/49→40/49(81.6%)가 됐고, spring-petclinic 16/28·
  spring-petclinic-kotlin 17/30은 같다. 필터 응답을 실제로 기록한 오라클로 거짓 error는 0건이다(`measure_judgeable.py --probe`).

### language-traversal 도움말 (Fixed)

- `impact --help`가 안내하는 `impact --format language-traversal --help`(와 `-h`)가 `unknown traversal option: --help`로
  종료 코드 64였다. `--format language-traversal` 한 쌍을 뗀 나머지가 `--help`·`-h` 하나뿐이면 순회 도움말을 내고 0으로 끝난다.
  `reach --format language-traversal --help`도 같다. 다른 인자가 섞이면 이전처럼 사용 오류다.

### Gradle plugin 다중 모듈 snapshot (Fixed·Added)

- Fixed: build 디렉터리를 project 밖으로 옮긴 Android 모듈의 snapshot이 `Android XML is outside the project root`로
  실패하던 문제를 고쳤다. 선언된 build 디렉터리 아래 merged manifest·생성 resource는 `build/...` 근거 위치로 기록하고,
  resource producer witness의 외부 디렉터리는 위치 기반 불투명 슬롯으로 다시 연결한다. `kartographDead<Variant>`도 같다.
- Fixed: 같은 바이트의 외부 JAR(AndroidX stub JAR 등)가 여러 위치에 있으면 `compiler input binding is missing or ambiguous`로
  실패하던 문제를 고쳤다. compiler 선언 입력을 우선해 결정적으로 고르고, 내용이 같은 디렉터리만 task·입력·후보를 밝혀 거부한다.
- Fixed: Java만 있는 Android unit test에서 생성되지 않은 Kotlin unit-test 출력 때문에 javac witness가
  `fingerprint input is missing`으로 거부되던 문제를 고쳤다. 같은 variant compiler 출력은 부재까지 추적한다.
- Added: `kartograph snapshot merge`가 모듈별 snapshot을 구성원 class root 재인덱싱으로 하나로 합친다. provenance는 경로만
  옮겨 `memberScopes`와 함께 싣고 `--input-bindings-output`에 로컬 연결을 써서 합친 snapshot도 다시 검증할 수 있다.
- Added: `routes --input-bindings`로 project 밖 입력이 있는 snapshot의 신선도를 확인한다.
- Added: Android `snapshotIncludeUnitTests`(기본 `true`, `-Pkartograph.snapshotIncludeUnitTests`)로 unit-test component를
  snapshot에서 뺄 수 있다. 빼면 `unit-test-components-excluded:` limitation을 남긴다.
- Compatibility: 단일 capture 문서는 바이트가 같다. `memberScopes`는 병합본에만 쓰며, 이 필드를 모르는 옛 버전은
  병합본을 `build-scope-mismatch`로 검증하지 않는다(fail-closed). resource witness의 외부 디렉터리 슬롯 이름이 바뀌어
  `processResources`가 한 번 다시 실행될 수 있다.

### Compatibility

- `impact`의 기본 출력(`kartograph-impact` v1)은 바뀌지 않는다. `graph.enclosures`는 간선이 아닌 선택 필드라 도달성·dead·
  query·기존 impact 결과에 영향이 없고, 옛 reader는 이 키를 읽지 않는다.

### Callback flow (language-traversal)

- `snapshot`이 bytecode 값 흐름으로 관측한 콜백 사실 `graph.callbackArguments`(한 메서드에서 만든 람다·지역 class가
  호출 인자로 그대로 넘어간 사실), `graph.parameterUses`(함수형 파라미터의 실행·전달·캡처·필드·반환 쓰임),
  `graph.lambdaEscapes`(만든 람다를 필드·반환·직접 실행 등 호출 인자 밖으로 쓴 사실)를 싣는다.
  Compose `ComposableLambdaKt` 래퍼는 감싼 람다와 같은 값으로 본다.
- `impact --format language-traversal`이 받은 람다를 실행하거나 수정 없이 넘기는 함수(최대 8단계)를 람다 본문에
  `callback` 관계로 잇는다. 값이 빠져나가지 않고 실행 지점이 모두 프로젝트 안이면 `bound`, 라이브러리 코드에 넘기거나
  필드·반환 등으로 빠져나가면 `candidate`다. 이 간선으로 닿은 함수는 그 호출 문맥에서만 목록에 싣고 다른 호출자로
  퍼뜨리지 않아, 공통 UI 함수를 통해 무관한 화면이 들어오지 않는다. 실행 지점 없이 빠져나간 흐름은
  `callback-flow-unresolved:`에 이유별로, 콜백 사실이 없는 옛 snapshot은 `callback-facts-unavailable:`로 알린다.
  `reach`(정방향)는 콜백 간선을 따르지 않는다.
- class 인덱스 캐시 형식 6부터 `graphRevision`이 콜백 간선과 콜백 사실 캡처 여부를 담는다(형식 5 개발 빌드와 값이 다르다).
- Gradle plugin `kartographSnapshot`(Android variant 포함)도 CLI `snapshot`과 같은 콜백 사실을 싣는다. 이전에는
  `includeSourcePaths`를 켜면 source 경로를 붙이는 재조립에서 세 목록이 빠져, 캡처 표식은 참인데 사실이 비어 콜백 간선이
  조용히 사라졌다. 이 snapshot을 `snapshot merge`로 합친 결과도 한 번에 캡처한 CLI snapshot과 같은 사실을 싣는다.
- 호환성: 새 필드는 간선이 아닌 선택 필드라 도달성·dead·query·기본 `impact` 출력은 그대로다.

### 테스트 소스와 신선도 (language-traversal·routes)

- Changed: `impact --format language-traversal`과 `reach`가 테스트 소스 선언을 기본으로 순회하지 않는다. 테스트 소스는
  production과 따로 컴파일되는 별도 프로그램이고 production 코드는 테스트 class를 참조하지 않으므로, production 호출 지점의
  `bound` 판정은 production 구현만 센다. 전에는 plugin snapshot이 unit test를 기본으로 담으면 `FakeClient : Client` 같은
  테스트 fake가 두 번째 구현이 되어 `bound`가 `candidate`로 떨어지고 테스트 정점이 도달 목록을 채웠다. 테스트 정점은
  소스 위치의 경로 규칙(`routes`의 기본 테스트 제외와 같은 `src/test`·`src/androidTest`·`src/test<Variant>`·`src/*Test`·
  `src/testFixtures`)으로 가리고, 뺀 수를 `test-sources-excluded:`로 알린다. `--include-tests`는 전체 그래프를 순회한다.
  root가 테스트 선언이거나 production 선언이 테스트 선언을 호출·참조·상속하면(가정 위반) 빼지 않고 `test-sources-included:`로
  이유를 밝힌다. `graphRevision`은 실제로 순회한 그래프의 해시다.
- Added: `impact --format language-traversal`과 `reach`가 `routes`처럼 snapshot 입력의 신선도를 확인하고
  `--input-bindings`로 project 밖 입력을 다시 연결한다. 전에는 항상 `saved-graph:` 한계에 머물렀다.
- Fixed: `routes`·`bridges`·`schema`가 신선도가 확인된 snapshot에도 사유가 빈 `graph-file-freshness-matched: `를 한계로
  냈다. matched는 한계가 아니므로 싣지 않고 unverified·stale만 원인과 함께 싣는다.

### Class hop 범위 (language-traversal)

- Added: `impact --format language-traversal`과 `reach`에 `--class-hops all|member-only`(기본 `all`)를 더했다. 프레임워크
  콜백 모델(`runtimeModel`, class → 모든 멤버)을 거꾸로 따르면 ViewModel 멤버 하나의 변경이 소유 class를 거쳐 그 타입을
  시그니처·필드·캡처로 적은 모든 선언으로 퍼진다. `member-only`는 이름만 적은 참조와 콜백 모델을 같은 class 정점(상속 사슬
  포함)에서 잇지 않는다. class는 목록에 남고, 인스턴스 생성·상속·어휘적 소속·콜백·런타임 모델 참조·멤버 호출은 계속
  따른다. 따르지 않은 간선 수는 `class-hops-narrowed:`로 알린다. 기본값의 문서와 `graphRevision`은 그대로다.

### JPA·Spring Data persistence (schema)

- `schema`가 JPA 엔티티 매핑을 테이블·컬럼 사실로 낸다. `@Table(name, schema)`·`@Column`·`@JoinColumn(s)`·`@JoinTable`·
  `@Embedded`/`@Embeddable`과 `@AttributeOverride(s)`·SINGLE_TABLE/JOINED/TABLE_PER_CLASS 상속과 `@DiscriminatorColumn`·
  `@PrimaryKeyJoinColumn`·`@ElementCollection`/`@CollectionTable`/`@OrderColumn`·`@Transient`·`@MappedSuperclass`·Java getter
  property access를 다룬다. 이전에는 JPA 프로퍼티 이름을 그대로 컬럼으로 냈으나 이제 Hibernate 명명 전략을 적용한다.
- 명명 전략을 빌드·설정 파일에서 감지한다: Spring Boot 3(Hibernate 6 `CamelCaseToUnderscoresNamingStrategy` +
  `SpringImplicitNamingStrategy`), Spring Boot 4(Hibernate 7 `PhysicalNamingStrategySnakeCaseImpl` — 숫자 경계와 인용 이름
  처리가 다르다), 순수 Hibernate 6·7 기본값. `--jpa-naming <profile>`로 고정할 수 있다. 버전을 모르면 후보 사이에서 갈리는
  이름만 dynamic이고, 사용자 정의 전략·전역 인용·검증하지 않은 Hibernate 5 세대(`javax.persistence`, Boot 2)는 근거와 함께
  limitation(`jpa-naming-assumed:`·`jpa-naming-unresolved:`)으로 밝힌다.
- 명명 벡터 `fixtures/jpa-naming/vectors.json`(합성 엔티티 → 실제 Hibernate 6.6.53·7.2.24·7.4.5 스키마 export)을 추가하고
  `JpaNamingVectorTest`가 6개 케이스 × 31개 테이블의 완전 일치를 검사한다. 오라클은 네트워크가 필요해
  `experiments/jpa-persistence/run.py`로 따로 돌린다(기본 CI 밖).
- Spring Data 저장소(제네릭 기반 인터페이스·`@RepositoryDefinition` 포함)의 파생 질의 이름(Spring Data `PartTree` 규칙의
  속성 경로), `@Query` JPQL(별칭·join·`IN(…)`·SpEL `#{#entityName}`), native `@Query`, `@NamedQuery`/`@NamedNativeQuery`,
  상속 CRUD를 관계·컬럼 사실로 낸다. `EntityManager`의 `createQuery`/`createNativeQuery`/`createNamedQuery`/`find`/
  `getReference`와 Spring JDBC 수신자(`JdbcTemplate` 계열·`JdbcClient`) 호출도 읽는다.
- `--graph-file`이 있으면 저장소 호출 지점마다 사실을 내고 호출 명령을 담은 메서드의 JVM id를 `symbol.usr`로 싣는다
  (스파이크 S3: javac·kotlinc는 상속 CRUD 호출도 사용자 저장소 owner의 `invokeinterface`로 기록하지만 프로젝트 정점이
  없어 외부 호출로만 남는다). 저장소에 선언된 질의 메서드의 선언 사실은 인터페이스 메서드 id를 싣는다.
- 모델링하지 않은 매핑·해석하지 못한 질의 경로·JPA가 아닌 저장소·타입을 모르는 EntityManager 작업은 dynamic 사실과
  `jpa-unmodelled-mappings:`·`jpa-unresolved-query-paths:`·`unresolved-repository-methods:`·`non-jpa-repositories:`·
  `untyped-entity-manager-operations:`·`repository-call-sites-need-snapshot:` limitation으로 남긴다. 기존
  `jpa-persistence-sources:` limitation은 없어졌다.

### Fixed (schema)

- 문자열 리터럴 판정이 `"\""`처럼 이스케이프된 따옴표 바로 뒤의 닫는 따옴표를 놓쳐 리터럴을 동적 식으로 읽던 문제를
  고쳤다(bridges·schema 공용 해석기).

### Retrofit 오라클과 순회 대칭성 (Phase 4 종료 조건)

- `routes --role client`의 Retrofit 템플릿을 Retrofit 2.12.0 + OkHttp MockWebServer 실행 기록과 대조하는 합성 코퍼스
  (`fixtures/retrofit-corpus/`)와 재생성 오라클(`experiments/phase4-retrofit/`)을 더했다. 44개 케이스 중 38개가 템플릿·동사·
  authority까지 일치하고 6개는 이유가 있는 dynamic(`@Url`, `@Path(encoded = true)`, 부분 세그먼트, base 위 `..`, 파일 밖
  상수)이며 불일치는 0이다(수정 전 13개). cli `RetrofitOracleTest`가 커밋된 기록으로 검사한다.
- Fixed: Java Retrofit 어노테이션의 명명 요소(`@GET(value = …)`, `@HTTP(method = …, path = …)`)를 읽지 못해 `/{}` 템플릿과
  `methodDynamic`을 내던 문제, 풀지 못한 경로 상수(다른 파일 object 등)를 경로 매개변수 `{}`로 바꿔 거짓 템플릿(`/{}`)을 내던
  문제(이제 dynamic, query 뒤면 무시), `@Path(encoded = true)` 값이 `/`로 여러 세그먼트가 될 수 있는데 `{}` 한 세그먼트로 내던
  문제(이제 그 자리부터 dynamic), OkHttp가 지우는 점 세그먼트(`./x`, `a/../b`, `.`)를 템플릿에 남기던 문제(base 위로 올라가는
  `..`는 dynamic), 완전한 이름 `@retrofit2.http.GET`을 놓치던 문제, Java 인터페이스 상수(암묵적 static final)를 상수로 보지
  못하던 문제, OkHttp 값 타입(`RequestBody`·`ResponseBody`·`MediaType`·`MultipartBody`·`Headers`)만 import한 Retrofit 서비스
  파일을 모델링하지 않은 클라이언트로 세어 거짓 `route-call-coverage:`를 내던 문제(`FormBody`와 중첩 타입·동반 객체 확장
  `RequestBody.Companion.create`·`MultipartBody.Part` 포함).
- `RouteUrlRules.removeDotSegments`와 `JoinMode.Declared(resolveDotSegments)`를 더했다. 점 세그먼트 제거는 OkHttp로 확인한
  Retrofit 경로만 켜고, 엔진마다 다를 수 있는 `JoinMode.Rfc3986`(Ktor 등)은 바꾸지 않았다. 벤더링한 url-compose 벡터(isthmus
  `78d3dee`와 바이트 동일)는 그대로 모두 통과한다.
- `reach`와 `impact --format language-traversal`의 대칭성을 검증했다. 따르는 콜백 간선이 없으면(`--dispatch direct` 등) 모든
  `--class-hops`에서 정확한 전치(depth·evidence 포함)이고, 콜백 간선이 있으면 `impact`만 콜백 문맥 쌍
  `{G | G →cb+ B, B = U 또는 U ∈ reach(B)}`만큼 넓다(설계). 테스트 소스는 root가 범위를 정하므로 `--include-tests`나
  production 쌍에서만 같은 그래프를 비교한다. analysis `TraversalSymmetryTest`(무작위 그래프)와 cli
  `TraversalSymmetrySelfTest`(kartograph 자신의 컴파일 그래프 표본 373,161쌍)로 고정했다. 의도하지 않은 비대칭은 없었다.
  규칙은 [IMPACT](docs/IMPACT.md#정방향역방향-대칭성-reach--impact)다.

### Retrofit route-call 신원 (Fixed)

- Fixed: `routes --role client --graph-file`이 Retrofit route-call 사실에 `symbol.usr`를 붙이지 못하던 문제. 서비스 메서드는
  추상이라 bytecode에 줄 번호가 없고 사실 위치는 어노테이션 줄이어서 위치 기반 부착이 어떤 정점도 찾지 못했고,
  `missing-route-usrs:`만 남아 isthmus trace가 Android 주문·결제 호출에서 클라이언트 심볼로 이어지지 못했다. 이제 소스에서
  복원한 소유 타입(중첩은 `$`)·이름·동사 어노테이션으로 snapshot 정점을 찾고, 같은 이름·동사의 overload는 매개변수 수
  (`suspend`의 `Continuation` 제외)로 가른다. 신원은 인터페이스 메서드 자신이다 — 호출 지점이 이를 `invokeinterface`로 부르므로
  역방향 순회가 저장소·ViewModel까지 닿고, 같은 엔드포인트의 호출 지점이 여럿이어도 사실 하나로 덮는다.
- Fixed: 하위 인터페이스를 수신 타입으로 부른 상속 추상 메서드(`invokeinterface Sub.m`, `m`은 상위 인터페이스 선언)의 호출
  간선이 그래프에서 사라지던 문제. `Sub#m` 정점이 없어 간선이 버려지고 dispatch 모델은 구현 후보만 이어, 상위 선언(상속
  Retrofit 메서드의 usr)에서 역방향 순회가 호출자에 닿지 못했다. snapshot이 JVM 인터페이스 메서드 해석(JVMS §5.4.3.4)의 최대
  특수 추상 선언으로 `call` 간선을 더한다. default 메서드·`java/lang/Object` 메서드·class 수신 타입은 바꾸지 않고 외부 호출
  해석(`external-dispatch`)도 그대로다.
- Kotlin(suspend·`@HTTP`·기본 인자·overload·중첩·상속)과 Java 서비스의 실제 바이트코드로 usr와 역방향 도달을 index
  `RetrofitSymbolTest`·`InheritedInterfaceCallTest`, cli `RoutesCliTest`에 고정했다.

## [0.17.0] - 2026-09-24

### Added

- `schema --project <dir> [--format json] [--graph-file <snapshot>]`가 isthmus용
  `"target": "persistence"` `bridge-facts` 문서로 DB 관계 참조(`relation-use`)를 낸다.
  Room 어노테이션, `java.sql`/`javax.sql` import가 있는 파일의 JDBC 호출 인자, Exposed `Table`·DSL,
  jOOQ plain-SQL, SQL 모양 문자열 리터럴, SQLDelight `.sq`/`.sqm`을 스캔한다.
- 동적·미해석 근거는 `dynamic` 사실과 계량된 limitation으로 보존한다. 게이트 없는 리터럴은
  대문자 SQL 키워드만 인정하고 건너뛴 리터럴 수를 `skipped-sql-literals`로 알린다.
  JPA 파생 쿼리·Spring Data·Ktorm·jdbi는 지원을 주장하지 않으며 빈 스캔은 `"target": null`이다.
  `--graph-file`은 snapshot이 fresh일 때만 JVM 심볼 식별자를 붙인다.

## [0.16.0] - 2026-09-23

### Added

- MCP `discover_symbols`로 심볼 또는 파일의 실제 USR 후보를 페이지 조회한다. 응답 크기에 따라
  페이지를 줄여도 다음 offset과 전체 후보 수를 유지하며, current/base 존재 시점을 표시한다.

### Fixed

- Kotlin `package.function` 표기가 실패하면 FILE_FACADE metadata에 근거한 후보를 제공한다.
  모듈 snapshot에 저장소 기준 파일 경로를 보낸 경우에는 정확한 경로 우선·경로 구성 요소 suffix로
  실제 선언 후보를 제안한다. 오버로드와 여러 파일 중 하나를 자동 선택하지 않는다.
- 파일 전체 impact가 16 KiB를 넘으면 discovery 후 선택한 USR만 재조회하도록 안내한다.
  원래 query/impact 문서의 `notFound`·`ambiguous`·한계와 분석 결과는 유지한다.

### Verified

- v8 공개 detekt/ktlint snapshot의 실패 선택자 3개를 후보 조회와 정확한 USR 재조회로 복구했다.
  이는 저장된 그래프의 선택자 검증이며 AI 효용 개선이나 현재 빌드 신선도 증명이 아니다.
  기존 실험 원문·점수는 변경하지 않았다.

## [0.15.0] - 2026-09-22

### Added

- 선택적 `compilerInputs` 설정으로 javac/KAPT/KSP task의 선언 파일·값 속성과 구현 artifact를
  실행 전후에 대조하는 v3 processor receipt를 추가했다. KSP의 ABI 요약과 별도로 원본 library도
  추적하고, 정규화된 cache가 복원한 옛 JAR bytes·실패 빌드의 완료 기록은 거부한다.
- snapshot의 processor 출력에 실제 class bytes·JVM ID·선택된 class root가 일치하는 선언 귀속을
  보존한다. source basename·resource로 선언을 추측하거나 호출 간선·보존·synthesized를 바꾸지 않는다.
  공개 metadata는 `coverage: gradle-declared-task-inputs`, `complete: false`로 관찰 범위를 명시한다.

### Fixed

- JVM snapshot이 Java 소스가 없는 의존 프로젝트의 정상적인 빈 class 출력을 누락된 필수 입력으로
  거부하던 문제를 수정했다. Gradle이 선언한 프로젝트 class 디렉터리만 부재까지 추적하며, 같은 내용의
  빈 외부 출력도 위치 식별자로 구분한다. 임의 라이브러리 누락은 계속 실패하고 출력 파일이 생기거나 바뀌면 stale이 된다.

### Verified

- 보존된 Now in Android 산출물을 복원해 `RealAgpRJarCliTest` 2개를 skip 없이 재실행했다.
  실제 R.jar root의 witness 누락 거부·추가 후 matched·bytes 변조 시 stale 계약을 유지한다.

## [0.14.0] - 2026-09-21

### Added

- `snapshot --processor-output-config`와 Gradle snapshot task의 `processorOutputConfigs`가
  javac/KAPT/KSP의 완료된 v2 output receipt를 입력·artifact·scope·raw·출력 bytes와 대조하고
  `processorOutputs`에 보존한다. API 생성과 callback 중 직접 쓰기를 구분하며, 그래프 간선·
  synthesized·보존·의존성 판정은 바꾸지 않는다. source-only `processorGenerations`와 별도다.
- 선택적 Gradle adapter가 native processor task의 출력에 raw sidecar와 명시한 직접 쓰기 파일을
  추가한다. 실제 javac17/KAPT2.4.10/KSP2.3.12의 build cache 복원과 configuration cache 재사용,
  4종 출력·stale·실패 빌드를 검증한다. 모든 compiler 입력의 완전성을 주장하지 않는다.
- 버전·라이선스·collector JAR·runner·cache adapter를 포함한 별도 collector ZIP을
  GitHub release 산출물과 SHA256SUMS에 추가한다. CLI/plugin runtime 의존성은 늘리지 않는다.
  두 번의 재현 빌드와 압축 해제한 독립 javac 소비 프로젝트로 설치 계약을 검사한다.

### Changed

- standalone runner의 새 receipt는 제품과 같은 content fingerprint를 쓰는 v2다. 성공 뒤에는
  후속 Gradle 작업이 cache key를 재사용할 수 있게 token을 보존한다. token은 성공 증거가 아니다.
  기존 v1 receipt의 독립 `verify`는 유지하며 snapshot에 연결하려면 v2로 다시 수집한다.

## [0.13.0] - 2026-09-20

### Added

- `dependencies --baseline`·`--suppress`·`--write-baseline`과 Gradle의 dependencyBaseline/
  dependencySuppress·baselineOutput을 제공한다. 좌표·버전·scope·제안·클래스 근거를 정확히
  지문화하고 UTC 만료일과 입력 변경을 검사한다. capture는 필터 전 관찰을 저장하며,
  Gradle의 capture 설정은 strict를 비활성화하지 않는다. 잘못된 입력은 덮어쓰지 않는다.
- 선택적 소스 빌드 collector `javac-processors`가 JSR-269 Filer의 source 생성/close와
  실제 processor artifact를 관찰한다. 완료된 compiler/generated-source receipt와 일치한
  근거만 snapshot의 `processorGenerations`에 보존한다. 캐시·변조·실패·processing 비활성화
  경계를 검증하며, 귀속만으로 참조 간선·reachability·dependency unused 판정을 바꾸지 않는다.
  KAPT/KSP·직접 filesystem·class/resource 출력은 범위 밖이다.

### Changed

- 모든 `bridges` transport의 `generatedAt`을 문서 추출 시각으로 통일하고, 읽은 source의
  최신 filesystem mtime은 선택적 `sourceModifiedAt`에 기록한다. 빈 입력은 mtime을 생략한다.
  0.12.0 이하의 기본 generatedAt은 source mtime이었다. 두 시각 모두 compiler freshness
  또는 앱 실행 완전성을 증명하지 않는다.
- 새 processor 사용 문서를 CLI ZIP/TAR에 포함하고 선택적 collector의 소스 빌드 범위를 명시한다.

### Fixed

- compiler collector의 프로젝트·source 경로 별칭을 정규화해 macOS의 반복 javac 빌드에서
  같은 `/var`·`/private/var` 입력을 서로 다른 프로젝트 경계로 오인하지 않는다.

## [0.12.0] - 2026-09-20

### Added

- `dependencies --library`는 JVM Signature·Kotlin metadata·inline 본문으로 `api`/`implementation`
  배치를 검토하고, `--resolved-dependencies`는 실제 compile classpath에서 미선언 전이 의존성의
  소유자와 참조 타입을 보고한다. main/test 사용을 분리하고 모든 6개 보고 형식에 같은 근거·한계를
  유지한다. 모호한 소유권·미해석 API의 부재를 삭제나 scope 축소 근거로 삼지 않는다.
- Gradle의 `kartographDependencies` 및 Android `kartographDependencies<Variant>`가 public
  provider/Artifact API로 컴파일 출력을 연결한다. 선택적 test 컴파일, configuration cache,
  class/scope 입력 변경에 따른 무효화와 report를 쓴 뒤 strict 실패를 지원한다. 빌드 파일 자동
  수정·processor별 생성 코드 귀속은 제공하지 않는다.

### Fixed

- `bridges --target react-native`의 일반 RN/Expo 수신 측 스캔을 복원한다. 0.11.0의 RN 이벤트
  옵션 검증이 일반 v1 필터까지 Flutter로 제한해 정상 명령을 코드 64로 거부하던 회귀를 고쳤다.
  Basic/EventChannel·RN 이벤트 문서의 target 구분과 잘못된 옵션 거부는 유지한다.
- 의존성 분석 사용 문서를 CLI ZIP/TAR에 포함하고, README가 가리키는 문서가 실제 아카이브에
  존재하는지 릴리스 게이트에서 검사한다.
- dependency 참조 스캐너가 descriptor에서 지워진 제네릭 타입을 classfile Signature에서 복원해
  실제 컴파일 의존성이 미사용으로 보고되는 경우를 막는다. AAR의 class/embedded JAR를 읽고,
  손상된 내부 ZIP과 과도하게 깊은 Signature는 부분 판정 없이 거부한다.

## [0.11.0] - 2026-09-20

### Added

- Accept isthmus external-retentions v0 in `dead --external-retentions`, retain exact JVM nodes and
  their owning types, and preserve original bridge caller evidence in `--explain` and snapshots.
  Unmatched IDs and malformed documents fail without partial application.
- Export core React Native global event emissions with `bridges --rn-events`, using a separate
  v2 transport. Dynamic names and unsupported emitter bindings remain explicit limitations.

- `dead`가 누락된 보존 입력을 `input-hint` 진단으로 보고한다. keep/consumer rule이나 dependency classpath
  입력이 전달되지 않았거나 manifest가 component 보존 근거를 만들지 못한 채 finding이 보고되면
  text/gradle/github-actions/sarif/json/markdown 형식에 측정 사실과 과소계측 가능성을 함께 싣는다.
  JSON은 `inputHints`(id·message)로 노출한다. hint는 finding이 아니므로 strict 판정·baseline·종료 코드에
  관여하지 않고, finding이 0건이면 보고하지 않는다. Gradle plugin의 report도 같은 신호를 공유한다.
- `dead`가 `--runtime-classes`(줄 단위 class 목록)와 `--coverage`(JaCoCo/Kover XML)로 사용자가 제공한 런타임
  근거를 선택 입력으로 받는다. 관측된 class의 finding은 JSON·SARIF·markdown `confidence`가
  `runtime-observed`로 표시된다. 커버리지를 수집·실행하지 않고 class 단위로만 판정하며, finding·strict·
  종료 코드·baseline은 바뀌지 않는다.
- `dependencies` 명령이 선언 의존성 목록(TSV: coordinate·scope·artifact)과 classfile 참조를 대조해
  참조가 없는 dependency를 `unused-dependency`로 text/JSON에 보고한다. 참조는 descriptor·annotation
  (type-use 포함)·invokedynamic(handle descriptor 포함)·LDC/ConstantDynamic·지역 변수·module
  uses/provides까지 독립 스캐너로 모은다. `--strict`는 finding이 있으면 exit 1이고, processor·
  runtime-only와 test root 없는 test scope는 판정하지 않고 개수만 알린다. artifact는 project-relative
  경로를 그대로, 절대경로는 파일 이름만 출력하며, 판정은 dependency 삭제 승인이 아니다.

## [0.10.2] - 2026-09-18

### Added

- `dead`가 보존 근거를 하나도 만들지 않은 keep rule을 `unmatched-keep-rule` 입력 진단으로 보고한다.
  CLI와 Gradle plugin의 text/gradle/github-actions/sarif/json/markdown 보고에 규칙의 파일·줄 근거를 싣고,
  JSON은 `unmatchedKeepRules` 필드로 노출한다. `-keepnames`·`allowshrinking`처럼 root를 만들지 않는
  지시자는 대상이 아니며, unmatched는 규칙 삭제 승인이 아니다.

### Fixed

- `bridges`의 Expo Modules DSL 스캔이 세 가지 형태를 놓치던 공백을 메운다.
  중첩 제네릭 인자(`AsyncFunction<List<String>>`), 완전 정규화된 `ModuleDefinition`
  래퍼(`expo.modules.kotlin.modules.ModuleDefinition { }`), 수신자 한정 호출
  (`this.AsyncFunction`)이 모두 스캔에서 투명해 사실과 limitation 없이 사라졌다.
  제네릭 절은 탐욕 일치가 비교식 안의 `>`를 호출 앵커로 잘못 고정할 수 있어
  지연 일치로 바꿨고, `View<T>` 제네릭 형태를 새로 인식한다.
  0.10.1에서 인식되던 Expo 사실의 출력은 그대로다 — `expo-haptics@14.1.4`
  재스캔에서 module-export·method-handle 4건이 동일하게 나옴을 확인했다.

## [0.10.1] - 2026-09-18

### Added

- `bridges --target flutter --events`가 Flutter EventChannel의 `setStreamHandler`에서 stream-handle 사실을
  별도 v2 문서(`transport: event-channel`)로 보낸다. `--messages`와는 별도 문서라 동시 사용은 usage 오류다.
  송신 개념이 없는 EventChannel에는 send 계열 limitation을 만들지 않는다.
- `bridges`가 Expo Modules DSL을 인식한다. `import expo.modules.kotlin.modules.Module`이 있는 Kotlin
  파일에서 `class X : Module()` 선언을 모듈로 보고 `ModuleDefinition { }` 본문의 `Name(…)`·`View(…)`·
  `Function`/`AsyncFunction`을 읽는다. `module-export`·`component-export`에는 `"mechanism": "expo"`를
  싣고 메서드 사실에는 싣지 않는다. `Name`이 없으면 런타임 규칙과 같은 클래스명 폴백을 쓰고, 정의
  본문이 스캔 범위 밖이면 클래스명을 `dynamic` 근거로 남긴다. 컴포넌트 이름 경계는 뷰 클래스가 아니라
  모듈 이름이다(`requireNativeViewManager(moduleName)`). Java 파일은 receiver DSL을 쓸 수 없어
  import만 보이면 `unscanned-expo-java:`로 알린다.

### Changed

- `snapshot`의 입력 fingerprint가 파일 digest를 최대 4개 worker에서 병렬로 계산한다. digest 값·입력 순서·before/after 검증
  계약·내용 해시 정책은 그대로이며, spool 예산은 입력 순서대로 크기 기준으로 선할당한 뒤 실제 크기로 정산한다.
  dependency JAR이 많은 입력에서 fingerprint 단계 시간이 줄고, class 하나를 바꾼 뒤의 캡처 비율 측정은 `docs/INDEX-CACHE.md`에 기록한다.

### Fixed

- `bridges`가 `setMethodCallHandler`/`setStreamHandler`/`send` 수신자의 `!!`·`?.`을 인식한다.
  nullable 필드의 `channel!!.setXxx` 패턴을 놓쳐 경계가 비던 사례를 고친다. JNI/native interop
  파일은 정적 채널 키로 귀속할 수 없어 fact 대신 파일 수준 `unscanned-ffi-interop` limitation으로 보고한다.
- `snapshot` 입력 fingerprint의 병렬 digest에서 (1) 계획 단계의 symlink 검사와 파일 열기 사이가 벌어져 그 사이 symlink로
  바뀐 파일을 따라갈 수 있던 문제를 열기·크기 읽기에 `NOFOLLOW_LINKS`를 적용해 막고, (2) 캡처가 interrupt되면 worker가 만든
  임시 spool이 남을 수 있던 문제를 scope가 worker 종료를 기다린 뒤 닫도록 고치며, (3) 크기를 읽지 못한 JAR이 예산을
  차지하지 않은 채 spool돼 총 상한(256 MiB)을 넘길 수 있던 문제를, 속성을 읽지 못한 JAR을 그 pass의 spool 대상에서 빼는 것으로 막는다. 기록되는 fingerprint 값은 바뀌지 않는다.
- `impact`의 계약 확장이 dispatch 모델의 호출자→구현 후보 간선(`origin = dispatchModel`)을 변경 method의 override로 잘못
  따르던 문제를 고친다. 변경 method가 호출하는 인터페이스의 구현체가 영향 후보에 오르고, 실제 호출 사슬 대신 후보 경로가
  witness로 선택돼 `transitive` 호출자가 `structural`로 분류되던 사례가 있었다. 호출자 방향의 dispatch 후보 사용은 그대로다.
- `impact`가 멤버→소유 class `reference` 간선(도달성용)을 사용 관계로 읽어, `<clinit>`이나 class 정점에 닿는 변경이 같은 class의
  모든 멤버로 퍼지던 문제를 고친다. 다른 class와 중첩 class에서 오는 참조는 계속 영향에 포함한다.

## [0.10.0] - 2026-09-16

### Added

- `why <symbol>` 명령은 `dead`와 같은 입력·분석으로 한 선언의 보존 상태, 파일:줄 근거, 보존 root부터의 대표 경로,
  직접 caller, test-only 표시, 측정된 신뢰도 등급을 한 번에 출력한다. 답은 도달성 사실이며 삭제 승인이 아니다.
- JSON·SARIF·markdown finding에 `confidence` 등급(`static`/`needs-runtime-review`/`unmeasured`)을 싣는다.
  같은 소스 파일에서 측정된 미해결 runtime 채널 관측에서 산출하며 text/gradle/github-actions 출력은 바꾸지 않는다.
- `dead --suppress <file>`은 `expires` 날짜가 있는 finding 억제를 fail-closed로 읽고, 만료된 억제는 풀어
  machine report의 `expiredSuppressions`에 남긴다. `markdown` 리포트 형식과 dead JSON을 PR 코멘트 본문으로 바꾸는
  `Scripts/render-dead-comment.py`를 추가한다.
- Gradle plugin의 Android **application** variant 자동 캡처가 `process<Variant>Resources`의 생성 `R.jar`를
  resource producer witness로 덮는다. 0.9.0에서 `unwitnessed-class-root`로 거부되던 application snapshot이
  `matched`가 되고, R.jar가 바뀌면 `stale`로 보고한다. task 실패 시 witness를 기록하지 않는다.
- `bridges --target flutter --messages`는 Kotlin/JVM Flutter `BasicMessageChannel`의 실제 `setMessageHandler`
  등록을 선택적으로 bridge-facts v2로 내보낸다. literal 채널 이름과 immutable alias만 해석하고,
  Kotlin `var`·Java non-final·재할당된 이름은 dynamic으로 남긴다. Kotlin 송신 호출은 fact로 만들지 않고
  `unscanned-message-sends` limitation으로 센다.
- `--graph-file`을 주면 관찰 위치를 compiler snapshot의 실제 Kotlin/JVM 함수·메서드 정점과 조인할 때만
  `symbol.usr`를 붙이고, graph가 없거나 위치가 모호하면 `missing-handler-usrs` limitation을 보존한다.
  MethodChannel 사실도 같은 compiler 신원을 사용하며, snapshot 신선도를 먼저 확인해 stale 그래프의 USR은 버리고
  `graph-file-freshness-<status>` limitation으로 기록한다.

### Fixed

- bridge-facts v1과 v2의 위치 열을 교환 계약대로 UTF-8 byte offset으로 계산한다. 다국어 주석이 앞에 있는
  줄에서 문자 인덱스를 열로 내던 문제를 바로잡는다.
- Kotlin 함수 범위 계산에서 주석과 `when` 제어문을 제외해 compiler symbol 귀속이 오염되지 않게 한다.

### Changed

- ASM 9.10.1과 kotlin-metadata-jvm 2.4.20으로 갱신하고 의존성 검증 metadata를 다시 생성했다.
- `bridges` 문서의 `project`는 `.` 대신 입력 root의 canonical POSIX 절대경로다. 모든 위치는 여전히 project-relative다.

## [0.9.0] - 2026-09-14

### Added

- `snapshot --index-cache`와 Gradle snapshot의 선택적 로컬 파싱 캐시를 추가한다.
  현재 class 내용·분석기 구현·dependency JAR 내용을 확인하고, 변경되지 않은 파싱 사실만 재사용한다.
  입력 신선도·전체 분석·보존·source 위치는 다시 계산하며 cold/warm/변경 입력의 snapshot 일치를 검증한다.
- `mcp`는 MCP 2025-11-25 stdio에서 `query_symbol`·`impact`·`freshness`를 제공한다.
  시작 시 고정한 snapshot과 CLI의 분석·보고 경로를 공유하고, 크기 제한·취소·EOF·실제 Claude 연결을 검증한다.
- 정확히 선택되는 Java private/final instance helper와 Kotlin object/companion의 String/Class 반환값을 추적한다.
  실제 실행 표본 4건의 누락 경로를 복원하고 override·receiver 상태·재귀·분석 한도는 unknown으로 유지한다.
- 저장·읽기 한도를 명시하는 `--snapshot-max-mib`와 Gradle `snapshotMaxMiB`를 추가한다.
  기본 64 MiB를 유지하며 최대 128 MiB까지 허용한다. 실제 fastjson2 core/test의 88.7 MB snapshot을 검증한다.

### Fixed

- 공개 Gradle 표본의 classpath 수집을 task 실행 시점으로 옮겨 configuration lifecycle 오류를 해결한다.
- 자기 분석 smoke의 정점 수 검증을 독립 JSON 출력과 대조해 제품 성장에도 정점과 간선을 구분한다.
- 저장할 수 없는 큰 JAR 때문에 cache population을 반복하지 않고, 캐시 사용 불가 통계를 class당 한 번 센다.
- 실제 class header의 FINAL을 사용하고, 런타임 입력에 기여하지 않는 helper 호출이 분석 예산을 소진하지 않도록 한다.
- MCP의 실패한 source-style selector에 실제 USR 후보를 제공하며 overload를 임의 선택하지 않는다.
  도구 내용은 16 KiB로 제한하고, 페이지·경로 예산 조정을 명시해 클라이언트 표시 한도에 대응한다.
- `impact --summary-limit`와 MCP `summaryLimit`으로 전역 요약 항목 수를 별도로 제한한다.
  원래·반환·생략 수를 기록하며 선택·영향 후보·경로·분석 한계를 바꾸지 않는다.
- MCP worker의 치명적 오류가 영구 busy 상태를 남기지 않도록 종료하며,
  graph 명령의 손상·누락 classpath 입력을 정제된 도구 오류 2로 반환한다.
- 중첩 JSON 출력의 임시 문자열 생성을 줄이며 기존 출력 바이트와 문자 식별자를 보존한다.

### Changed

- `QuerySnapshotCodec`의 기본 render도 reader와 같은 64 MiB 한도를 적용한다.
  큰 문서를 직접 만드는 API 호출은 명시적 한도 overload를 사용하며 최대 128 MiB까지 허용한다.
- AI 변경 전 조사 48회와 원본 입력 감사를 공개한다. 일반적인 AI 생산성 향상은 미입증으로 유지한다.

## [0.8.0] - 2026-09-13

### Added

- 선택적 javac/Kotlin 2.4.10 상수 참조와 javac Dagger 2.59 선택 binding collector를 compiler 증거와 함께 snapshot에 연결하고, 불완전한 참조를 계량한다.

- Gradle JVM main/test의 `kartographSnapshot` 자동 수집과 checkout 전용 external-input bindings를 추가한다.
  Kotlin/Java별 실제 소스·출력·compiler 증거를 확인하며, 누락된 compiler와 정상 `NO-SOURCE`를 구분한다.
- Android variant의 `kartographSnapshot<Variant>`는 main/unit-test compiler 증거와 SDK·manifest·XML 입력을 함께 캡처한다.
  실제 AGP 9.3.2 배포 JAR 소비, configuration cache, 같은 수정 시각의 내용 변경과 테스트 소스 삭제를 검증한다.
- compiler task의 source/class/config/classpath 지문을 snapshot에 연결하고 `verify-snapshot`과 CI helper에서
  내용 일치·stale·미검증 상태를 구분한다. Java/Kotlin producer의 실패·캐시·경로 이동과 Android 입력을 검증한다.
- `impact`: 수정 예정 심볼/파일의 직접·간접 영향 후보를 시점별 경로·간선 출처와 함께 보고한다.
  base/current snapshot, 삭제·rename 경로, interface override 계약, CI helper와 에이전트 스킬을 연결한다.
- `snapshot --include-paths --revision --scope`와 lossless `--compact` v2. 기존 v1/query 필드 호환성을 유지한다.
- 공개 OkHttp/AnkiDroid 실제 회귀, runtime 영향 경로, 읽기 전용 AI 질의 비교와 재현·채점 스크립트.
- 프로젝트 static helper의 String/Class 반환값과 불변 인자를 제한적으로 전파해 reflection 대상을 연결한다.
  Java/Kotlin 실행·overload·unknown·재귀·분석량 제한 회귀와 SearchDeadCode/R8 비교 실험을 추가한다.
- `snapshot`과 `query --graph-file`: 그래프·보존 근거·baseline 상태·계량 한계를 저장하고 원본 입력 없이 질의한다.
- `--generated-classes`와 Gradle `generatedClassRoots`: 생성 전용 컴파일 입력의 출처로 선언을 구분하며 정점·간선은 유지한다.

### Changed

- CLI `impact`의 기본 정렬을 `review`로 바꿔 직접·간접 경로를 구조적·미확인 경로보다 먼저 보여준다.
  전체 후보·경로·한계는 유지한다. 기존 순서는 `--sort usr`로 선택하며 분석 API의 기본 정렬은 바뀌지 않는다.

### Fixed

- 일시적인 입력 변경·관측 실패가 해결된 뒤 이전 rejection 기록에 묶이지 않고 compiler 증거를 다시 생성한다.
- 빌드 실패 후 비어 있는 witness 출력이 `UP-TO-DATE`로 고정되는 문제를 복구하고, 실패 기록 삭제를 빌드 종료 시점으로 옮긴다.
- included build 하위 convention 모듈의 설정·소스 변경도 snapshot 입력으로 추적한다.
- 자동 compiler 관측의 미지원 입력으로 일반 빌드를 중단하지 않고, 스냅샷 요청에서 증거 거부 사유를 보고한다.
- 하위 프로젝트의 상위 설정 파일 연결과 설정 변경 추적을 보완하고, 설정 파일·catalog·build logic의 추가도 감지한다.
- Kotlin compiler witness의 toolchain 연결이 기존 bytecode target을 덮어쓰지 않도록 보존한다.
  JDK 21 / target 17 Android 일반 빌드와 자동 수집을 비교해 검증한다.
- static field의 String/Class 초기값·재대입·reflection get/set에서 알려진 런타임 후보를 복원한다.
  필드의 불확실성을 유지하며, classfile String 상수·상속/숨김·분석 한도와 Java/Kotlin 실행 대조를 검증한다.
- 프로젝트와 dependency에 정의된 반복·중첩 Compose multipreview 어노테이션을 보존 근거로 연결한다.
- JAR의 2초 시각 정밀도 안에서 발생한 차이는 stale로 단정하지 않고 freshness unknown으로 표시한다.

## [0.7.0] - 2026-09-09

### Added

- Java/Kotlin 4개 표본에서 실제 실행과 SootUp CHA/RTA·WALA 0-1-CFA·kartograph를 대조하는 정밀도 실험과 CI 검증.
- 호출 signature로 선택하는 JDK runtime 모델 목록과 외부 호출의 모델 ID.
- 알려진 reflection method/field 접근을 연결하고 미해결 호출을 각각 계량한다.
- 실제 Dagger SPI의 qualifier별 선택 binding을 JVM 선언에 연결하고 stale 입력·누락 binding을 거부하는 독립 실험.
- DroidBench 패턴의 Java 실행·kartograph 후보·R8 보존/실행을 분리하는 6개 차등 회귀 계약과 CI 검증.

## [0.6.0] - 2026-09-08

### Added

- 인라인 전 javac/FIR 상수 참조를 같은 입력의 그래프에 연결하는 독립 비교 실험과 CI 검증을 추가한다(제품 자동 보강은 아님).
- 제한된 메서드 내 값 추적에 기반한 class 로딩·reflection 생성자, 외부 상위 타입 dispatch와 서비스 provider 입력을 그래프에 연결한다.
- 간선 출처와 외부 호출 해석 상태를 JSON에 기록하고 Java/Kotlin 실행 코퍼스 13건을 CI에서 검증한다.
- 외부 호출 사실을 앱 선언과 분리해 그래프에 보존하고 런타임 사각지대와 상수 참조 손실을 query에 계량한다.
- Java/Kotlin 런타임·상수·DI 반례를 고정한 compiler 코퍼스를 추가한다.

### Fixed

- 인코딩된 어노테이션 기본값의 class 참조를 도달성에 반영한다.
- 상수 field query가 보존된 owner와 달리 unreachable로 보이지 않도록 INLINE_CONSTANT 근거를 공유한다.

## [0.5.0] - 2026-09-08

### Added

- AGP 8.7.3 / Gradle 8.10.2 / KGP 2.0.21의 영구 소비 프로젝트와 CI 게이트.
- 빌드 의존성 SHA256 검증, Dependabot, 배포 runtime CycloneDX SBOM과 SHA256SUMS.

### Changed

- 세 source 스캐너가 실제 하위 디렉터리 가지치기를 공유한다. XML 위치 계산은 파일당 줄 목록을 한 번 읽는다.
- query는 class 인덱싱에서 수집한 runtime 관측값을 재사용한다.

### Fixed

- source 탐색과 skill 설치가 프로젝트 밖 심볼릭 링크를 따라 읽거나 쓰지 않도록 경계를 검사한다.
- 컴파일 선언이 없는 입력을 실패로 처리하고 명령에 맞지 않거나 다른 모드에서 무시되는 CLI 옵션을 거부한다.
- source 신선도를 대응 class별로 비교하고 대응 불가능한 source는 계량 한계로 알린다.
- 누락된 JDK 상위 타입을 오류에 안내하고 bridges 시각은 반복 가능한 source snapshot 시각으로 기록한다.

## [0.4.1] - 2026-09-07

### Changed

- README를 영어로 쓰고 한국어 문서를 `README.ko.md`로 분리했다. 배포본에도 두 문서를 함께 싣는다.
- Portal 승인 가이드에 따라 Gradle 기능 호환성을 게시 메타데이터에 선언한다. configuration cache
  재사용은 Android fixture 게이트로 검증한 그대로 `true`로 게시한다.

## [0.4.0] - 2026-09-07

### Added

- Gradle plugin이 AGP 8.7 이상을 지원한다. 사용하는 Variant API가 AGP 7대부터 stable이라
  컴파일 기준을 `gradle-api:8.7.3`으로 낮췄고, AGP 8.7 + Gradle 8.10 조합에서 dead·graph task와
  configuration cache 재사용을 검증했다. AGP 9.x는 기존 Android fixture 게이트로 계속 검증한다.

### Fixed

- `query`·`bridges`·`skill`·`cycles`·`rules`·`metrics`가 `--help`/`-h`를 사용 오류(`64`)로
  거부하지 않고 각 명령의 사용법을 출력한 뒤 성공(`0`)으로 끝낸다. `baseline --help`는 `dead`
  도움말 대신 baseline 전용 사용법을 출력한다.
- variant keep 입력에 포함된 빌드 중간 산출물이 아직 생성되지 않았으면 건너뛴다(AGP 8의
  `default_proguard_files`). 빌드 출력 디렉터리 아래의 누락만 건너뛰고, 소스 트리 경로의
  누락은 기존대로 실패로 둔다.

## [0.3.1] - 2026-09-07

### Fixed

- 표준 출력을 UTF-8로 고정하고 machine 문서의 비ASCII를 `\uXXXX`로 escape한다. 이전에는 `LC_ALL=C` 같은
  비UTF-8 로케일에서 비ASCII 식별자가 `?`로 뭉개져 서로 다른 선언이 같은 `usr`로 붕괴하고, 교환 문서의
  join key가 조용히 충돌했다. 이제 로케일과 무관하게 같은 바이트를 낸다.
- 출력 쓰기가 실패하면(디스크 부족, 소비자 조기 종료 등) 잘린 문서를 성공으로 보고하지 않고 도구 실패(`2`)로
  끝낸다. 예기치 못한 실패도 JVM 기본 종료 코드 `1`(strict finding과 같은 값) 대신 `2`로 수렴시킨다.
- `SourceFile` attribute에 담긴 경로를 그래프에 넣기 전에 파일 이름 성분으로 줄인다. 이전에는 후처리 도구가
  남긴 절대경로가 `dead` report·`query`·저장소에 커밋되는 baseline 지문으로 그대로 흘러갈 수 있었다.
  **호환성**: 표준 javac/kotlinc 산출물처럼 attribute가 파일 이름만 담은 경우 지문은 그대로이므로 기존
  baseline이 계속 동작한다. attribute에 경로가 담겼던 항목만 지문이 바뀌므로(그 지문에는 절대경로가 새겨져
  있었다) 해당 baseline은 다시 생성해야 한다.
- `--include-paths`(Gradle `includeSourcePaths`)가 이름만 같은 무관한 파일을 사실로 확정하지 않는다. 선언의
  package가 후보 파일 디렉터리의 suffix일 때만 확정하고, 아니면 `unresolved-source-paths`로 센다.
- 프로젝트 source 탐색의 가지치기 규칙을 세 스캐너가 공유하는 한 벌로 통일한다. 이전에는
  `SourcePathIndex`·`BridgeFactScanner`·`RuntimeLimitationScanner`가 각자 다른 제외 집합을 써서
  `.claude/`·`.omx/`의 예제 코드가 `bridges` 교환 문서로 수확되거나 staleness 집계에 섞일 수 있었다.
  정본(`docs/DECISION-truth-source.md`) 6종에 빌드 산출물·도구 캐시를 더한 집합만 제외하며, 기존에
  제외하던 디렉터리를 다시 순회하지는 않으므로 종전 출력은 그대로다.
- 그래프 교환 문서가 경로 해석을 요청하지 않아도 `missing-source-paths`를 보고한다. 개수만으로 계산되는
  한계를 opt-in 뒤에 숨기지 않는다.

### Changed

- 게시되는 Gradle plugin POM에 name·description·url·licenses·developers·scm을 채우고, release 준비 검증이
  이 메타데이터와 배포본 문서의 버전 일관성을 함께 확인한다.
- README·`docs/PR-CHECK.md`·`docs/LIMITATIONS.md`·`docs/PUBLIC-VALIDATION.md`의 버전 하드코딩과 옛 서술을
  현행화한다.

## [0.3.0] - 2026-09-06

### Added

- BINARY/RUNTIME 보존 어노테이션의 명시적 값·배열·enum·중첩 어노테이션과 parameter annotation의 class 참조를
  도달성 간선으로 복원한다. 어노테이션 인자로만 참조되는 선언(예: BINARY 보존 `@PreviewParameter(X::class)`)이
  미사용 오탐이 되지 않는다.
- 중첩 class를 바깥 container와 참조 간선으로 연결해, 사용되는 중첩 class를 둔 바깥 선언이 미사용으로 보고되지 않는다.
- 바로 앞 constant 문자열 인자를 사용하는 `Class.forName`의 대상을 class 참조로 해석한다.
- 단일 file facade와 multi-file part의 도달 불가 top-level 함수를 finding으로 보고한다. inline 함수·property
  접근자·native·컴파일 상수·launcher `main`과 class-only 모드의 private top-level은 보수적으로 제외한다.
- `dead --test-classes <root>`는 production root에서는 도달 불가하나 test 코드에서만 도달되는 finding을
  `(used only by tests)`로 표시한다. 표시는 억제·삭제 승인이 아니며 strict/baseline에서 여전히 finding으로 계산한다.
  현재 CLI만 지원하고 Gradle plugin의 test variant 연결은 후속 작업이다.
- `graph --format json`은 정점의 `usr`·`qualifiedName`·`kind`·`accessibility`·`location`과 간선을 담은 결정적
  교환 문서(`code-graph` v1)를 만든다. `--include-paths --project <dir>`는 class debug 정보의 source file 이름을
  project 안에서 유일하게 일치하는 파일의 상대경로로 해석하고, 각 위치의 출처를 `pathKind`로, 확정하지 못한 수를
  `unresolved-source-paths`·`missing-source-paths` 한계로 함께 싣는다. 절대경로는 내보내지 않으며 `dot` 출력은
  기존대로 위치를 담지 않는다.
- Gradle plugin이 Android variant마다 `kartographGraph<Variant>` task를 등록해 같은 `code-graph` v1 문서를
  `build/reports/kartograph/<variant>-graph.json`에 쓴다. `kartograph { includeSourcePaths.set(true) }`는
  CLI의 `--include-paths`와 같이 opt-in이며, 켰을 때만 선언되지 않은 project source를 읽으므로 그때만
  task output을 재사용하지 않는다.

### Changed

- source 경로 인덱스와 그래프 경로 해석을 `index` 모듈의 공개 `SourcePathIndex`로 옮겨 CLI와 Gradle plugin이
  같은 해석 규칙을 쓴다. 동작과 출력은 그대로다.
- `--since`는 debug 정보가 basename만 남긴 경우 프로젝트의 유일 source 경로로 대조해 모호한 매칭을 줄인다.
  인덱스 실패나 모호한 basename은 기존 보수적 매칭으로 폴백한다.
- `dead` limitations에서 해결된 enclosing declaration 한계를 제거하고, annotation 값 한계는 SOURCE 보존
  어노테이션·기본값으로 좁혀 유지하며, top-level property 미보고 한계를 추가한다.

## [0.2.0] - 2026-09-05

### Added

- CLI/Gradle opt-in private member findings, 공통 보고 정책, 같은 모드의 baseline/query와 member keep-rule 보존.
- Gradle hierarchy에 Android SDK boot classpath를 포함해 framework 상속 keep 규칙을 해석한다.
- 기준 Git commit의 baseline만 적용하는 `Scripts/check-pr.py`와 실제 Git/javac 기반 PR 회귀 검증.
  전체 그래프를 검사해 수정하지 않은 파일의 새 미사용도 보고하고 PR의 baseline 추가로 숨기지 않는다.
- 고정 공개 nowinandroid 빌드의 Hilt 생성 코드 회귀 verifier와 재현 절차.

### Fixed

- Dagger/Hilt 생성 annotation과 실제 enclosing 관계를 반영해 생성 Java와 중첩 class를 일반 미사용 코드로 보고하지 않는다.
- Hilt application에서 정확한 generated component sibling을 보존하고 버전 테스트는 단일 VERSION과 대조한다.

## [0.1.1] - 2026-09-05

### Fixed

- 일반적인 비보존 ProGuard/R8 directive와 한 줄 `-keepclasseswithmembers` 규칙을 처리한다.
- manifest `meta-data`의 class 참조를 보존하고 unresolved placeholder 입력은 명시적으로 실패한다.
- reachable member에서 owner class로 이어지는 보수적 참조와 `javax` 등 JDK hierarchy를 복원한다.
- Gradle baseline capture, qualified-name architecture 설명과 Android generated-class 회귀 검증을 정렬한다.
- 실제 Moshi KSP nested adapter를 코퍼스에 추가하고 CI에서 Gradle wrapper와 Node 24 action을 검증한다.

## [0.1.0] - 2026-09-04

### Added

- JVM bytecode와 Kotlin metadata에서 class, method, field 및 근거가 있는 dependency graph 생성
- manifest, Android resource, keep rule, annotation과 runtime callback을 반영한 explainable reachability
- baseline, Git 변경 범위, Gradle/GitHub Actions/SARIF/sorted JSON report
- symbol query, isthmus bridge facts, 설치형 agent skill
- package/module cycle, YAML layer rule, Martin metric 분석
- Android variant별 분석 task를 제공하는 Gradle plugin

### Safety

- 결과는 graph에서 관찰한 도달성 상태이며 코드 삭제 승인이나 런타임 안전성 보장이 아니다.
- 동적 reflection, JNI, 런타임 등록과 불완전한 classpath 등 측정 가능한 한계를 결과에 포함한다.
- 잘린 class 입력은 정제된 도구 실패로 처리하고, activity alias와 FragmentContainerView 참조를 보존한다.
- JVM descriptor로 정확히 표현할 수 없는 member type wildcard keep rule은 파일·줄 오류로 거부한다.
- `bridge-facts`의 프로젝트와 위치를 상대경로로 제한하고 사용되지 않는 빈 test-support module을 제거했다.
- 배포본에 내장된 ASM과 Kotlin/JetBrains runtime dependency의 제3자 라이선스를 함께 제공한다.

[Unreleased]: https://github.com/ictechgy/kartograph/compare/v0.29.0...HEAD
[0.29.0]: https://github.com/ictechgy/kartograph/compare/v0.28.0...v0.29.0
[0.28.0]: https://github.com/ictechgy/kartograph/compare/v0.27.2...v0.28.0
[0.27.2]: https://github.com/ictechgy/kartograph/compare/v0.27.1...v0.27.2
[0.27.1]: https://github.com/ictechgy/kartograph/compare/v0.27.0...v0.27.1
[0.27.0]: https://github.com/ictechgy/kartograph/compare/v0.26.0...v0.27.0
[0.26.0]: https://github.com/ictechgy/kartograph/compare/v0.25.0...v0.26.0
[0.25.0]: https://github.com/ictechgy/kartograph/releases/tag/v0.25.0
[0.24.0]: https://github.com/ictechgy/kartograph/releases/tag/v0.24.0
[0.23.0]: https://github.com/ictechgy/kartograph/releases/tag/v0.23.0
[0.19.0]: https://github.com/ictechgy/kartograph/compare/v0.18.2...v0.19.0
[0.18.0]: https://github.com/ictechgy/kartograph/compare/v0.17.0...v0.18.0
[0.17.0]: https://github.com/ictechgy/kartograph/compare/v0.16.0...v0.17.0
[0.16.0]: https://github.com/ictechgy/kartograph/compare/v0.15.0...v0.16.0
[0.15.0]: https://github.com/ictechgy/kartograph/compare/v0.14.0...v0.15.0
[0.14.0]: https://github.com/ictechgy/kartograph/compare/v0.13.0...v0.14.0
[0.13.0]: https://github.com/ictechgy/kartograph/compare/v0.12.0...v0.13.0
[0.12.0]: https://github.com/ictechgy/kartograph/compare/v0.11.0...v0.12.0
[0.11.0]: https://github.com/ictechgy/kartograph/compare/v0.10.2...v0.11.0
[0.10.2]: https://github.com/ictechgy/kartograph/compare/v0.10.1...v0.10.2
[0.10.1]: https://github.com/ictechgy/kartograph/compare/v0.10.0...v0.10.1
[0.10.0]: https://github.com/ictechgy/kartograph/compare/v0.9.0...v0.10.0
[0.9.0]: https://github.com/ictechgy/kartograph/compare/v0.8.0...v0.9.0
[0.8.0]: https://github.com/ictechgy/kartograph/compare/v0.7.0...v0.8.0
[0.7.0]: https://github.com/ictechgy/kartograph/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/ictechgy/kartograph/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/ictechgy/kartograph/compare/v0.4.1...v0.5.0
[0.4.1]: https://github.com/ictechgy/kartograph/compare/v0.4.0...v0.4.1
[0.4.0]: https://github.com/ictechgy/kartograph/compare/v0.3.1...v0.4.0
[0.3.1]: https://github.com/ictechgy/kartograph/compare/v0.3.0...v0.3.1
[0.3.0]: https://github.com/ictechgy/kartograph/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/ictechgy/kartograph/compare/v0.1.1...v0.2.0
[0.1.1]: https://github.com/ictechgy/kartograph/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/ictechgy/kartograph/releases/tag/v0.1.0
