# Phase 4 agent contract

## Change impact

수정 전 영향 점검은 `impact`와 [공통 계약](IMPACT.md)을 사용한다. `query`의 기존 JSON은 바꾸지 않는다.
snapshot의 선택적 revision/scope 라벨은 CI 입력 연결용이며 빌드 신선도 증명이 아니다.
v1과 compact v2는 같은 그래프 사실로 복원되고, 스킬은 경로 시점·origin·unknown·truncation을 함께 검토한다.

## Query

`kartograph query <symbol>`은 자매 도구 cartograph의 `SymbolQueryDocument`와 같은 필드 이름과 optional
필드 생략 규칙을 사용한다. `members`·`declaredIn`은 containment이고 `usedBy`·`dependsOn`의 usage 관계와
섞지 않는다. `--depth`와 `--limit`으로 응답을 제한하며 잘렸으면 해당 `truncated.usedBy`·`dependsOn`·`members`가 true다.

query에는 `dead`와 같은 `--manifest`, `--resources`, `--namespace`, `--keep-rules`, `--classpath`,
`--baseline` 입력을 줄 수 있다. `notFound`와 `ambiguous`도 JSON과 계량된 limitations를 stdout에 쓰고 exit
64로 끝나므로 자동화는 문서의 `status`와 종료 코드를 함께 읽어야 한다.

계량 limitations는 현재 class root와 project source에서 문자열 reflection, JNI, 동적 Android 등록,
build 이후 수정된 source를 센다. 관측된 항목이 없으면 배열은 비어 있다.

## 저장 질의

`snapshot`은 live query와 같은 입력으로 `kartograph-query-snapshot` version 1 JSON을 stdout에 쓴다.
전체 그래프 사실과 보존 근거, baseline 억제 정점, private 모드, 계량 한계를 함께 담는다.
`query <symbol> --graph-file <snapshot.json>`은 이 파일만 읽고 동일한 `SymbolQueryDocument` 계약을 반환한다.
원본 class/source/규칙이 없어도 질의할 수 있으며, `--depth`·`--limit` 외 live 입력은 함께 받지 않는다.
`saved-graph` 한계는 현재 파일이나 신선도를 재검사하지 않았다는 의미이며 `notFound`에도 포함한다.

일반 `graph --format json` 문서는 보존 문맥이 없으므로 입력으로 거부한다. snapshot reader는 UTF-8·버전·타입·
중복 정점·dangling edge·상대 source 경로를 검사하고, 기본 64 MiB와 JSON 중첩 깊이 제한을 적용한다.
큰 snapshot은 저장·읽기 명령의 `--snapshot-max-mib`로 최대 1024 MiB까지 명시적으로 허용할 수 있다.
불완전한 문서를 빈 그래프나 성공으로 바꾸지 않는다. 보존 판정은 저장된 근거에서 공통 도달성 알고리즘으로 계산한다.
변경 후의 상태를 조사하려면 해당 입력으로 새 snapshot을 만들어야 한다.

## Bridge facts

`kartograph bridges --project <root>`은 isthmus `bridge-facts` version 1을 출력한다. Kotlin 수신 측에서
Flutter `MethodChannel` 등록·method handler와 React Native `@ReactModule`·`@ReactMethod`를 수집한다.
인라인 Flutter callback 선두의 직접 `if (call.method == "name")` 및 동일 매개변수의 `else if` 리터럴 동등
비교를 수집하며, 리터럴이 왼쪽에 오는 비교도 지원한다. 타입 표기가 없는 두 매개변수와 `->`가 명시된 lambda 및
중괄호 분기만 지원한다. 완결된 직접 if/else-if 문장의 선두 연속만 읽으며, 미지원 조건·header 또는
그 밖의 문장을 만나면 남은 if 수집을 중단하고 `unscanned-method-conditions`로 해당 callback scope를
센다. 새 줄만으로 문장의 소유권을 추측하지 않아 while·대입식·로컬 함수·중괄호 없는 조건의 내부 if를
직접 라우트로 승격하지 않는다. 중첩 함수·lambda·분기 안의 if는 직접 라우트 범위 밖이며, 이 한계 개수는
전체 소스의 누락 개수가 아니다. `when (call.method)`는 처리기 몸체 전체에서 가지를 읽는다. 쉼표로 나눈 조건은 줄이
바뀌어도 각각 메서드로 내고, 상수·이어 붙인 식·보간처럼 단일 문자열 리터럴이 아닌 조건과 `when (val m = call.method)`처럼 다른 식으로
감싼 대상은 확정하지 않고 같은 `unscanned-method-conditions`로 센다. 수신자는 처리기의 첫 매개변수여야 하며, 다른 객체의 `method`를
보는 `when`은 읽지 않는다. `if`와 `when` 어디서도 메서드를 읽지 못했는데 호출 객체를 쓰는
처리기도 센다. `setMethodCallHandler(null)`은 해제이므로 등록 사실이나 미스캔 콜백으로 세지
않는다. 이름 lookup은 lexical block과 알려진 동명 선언·함수/catch/lambda 매개변수를 지킨다. 단순 lambda
header에서 타입 표기가 섞여도 모든 매개변수 이름을 shadowing에 반영하며, 일부 이름만 읽히는 복잡한 header는
미지원 binding으로 남긴다. 타입을 증명하지 못한 lambda/DSL 경계를 가로질러 `this`나 암시적 receiver의 바깥
binding을 확정하지 않고 `unscanned-channel-bindings`를 남긴다. `with`·`apply` 같은 receiver lambda도 포함하며,
일반 함수·클래스·제어 블록은 이 경계와 구분한다. 관측한 문자열
이름과 MethodChannel 인스턴스를 구분해, handler receiver에는 채널 인스턴스만, 생성자 이름 인자에는 문자열만
사용한다. 다른 종류의 값으로 shadow되면 바깥 binding으로 되돌아가지 않고 `incompatible-channel-bindings`로
미확정 사실을 알린다. 이 구분은 compiler type check가 아니라 지원하는 source 모양에서 얻은 값 종류다.
같은 클래스의 companion const는 클래스 scope에서 보이지만 다른 클래스에는 새지 않는다.
불명확한 단순/복합 대입은 중괄호 없는 분기·반복문에서도 같은 선언의 이전 값을 무효화한다. `this` 필드와
동명 지역 변수를 구분하며 다른 객체 필드의 대입을 지역 변수 대입으로 취급하지 않는다. 실제 등록에서 해당
미확정 값을 사용하면 `unresolved-channel-writes`에 project-relative 대입 위치를 남긴다. null 해제는 세지 않는다.
일반 anonymous object 본문도 바깥 클래스와 별도 소유권으로 다루며, 생성자 인자 lambda를 클래스 본문으로
취급하지 않는다. 확인한 class/함수 header의 본문 경계를 소유권과 매개변수 범위에 함께 쓴다.
본문 없는 선언과 `Type::class`/`Type.class` literal을 뒤 문장이나 lambda의 소유자로 취급하지 않는다.
여러 줄 제네릭 반환 타입처럼 해석하지 못한 함수 header는 본문 없는 선언과 구분하며, 매개변수 불확실성과
`unscanned-channel-bindings` 파일 경계를 보존한다. soft keyword 타입 이름을 새 선언으로 해석하지 않으며,
백틱으로 인용한 반환 타입은 미지원 header로 남긴다.
`by` 위임이 있는 클래스/object 헤더는 임의 delegate 표현식을 해석하지 않고 파일 binding을 미확정으로 둔다.
중괄호 없는 조건부 생성 식도 분기 뒤 값을 확정하지 않는다. 생성자 매개변수·구조 분해·for binding·property
accessor·labelled `this`·미해석 class/object/함수 header·한 줄의 여러 binding 문장 등 미지원 형태는 binding을 추측하지 않고
`unscanned-channel-bindings`로 파일 경계를 알린다. 문자열 initializer의 리터럴 접두사만으로 전체 값을 확정하지
않는다. implicit `it`/backing `field`와 범위를 증명하지 못한 매개변수 이름도 미확정이다. 이 보수적 경계는
실제 이름을 놓칠 수 있지만 이전 동명 값에 잘못 연결하지 않기 위한 것이다. 실행 순서·분기 도달성·런타임 등록 상태는 보장하지
않는다. `method-handle`은 source 관찰이며 실제 compiler snapshot이 없으면 JVM USR를 만들지 않는다.
위치의 column은 주석도 포함한 원본 소스 줄 기준 UTF-8 바이트의 1기준 위치다.
`import expo.modules.kotlin.modules.Module`이 있는 파일의 `class X : Module()`는 Expo 모듈로 읽어
`ModuleDefinition { }`의 `Name(…)`·`Function`/`AsyncFunction`·`View(…)`를 모은다. `module-export`·
`component-export`에는 `"mechanism": "expo"`를 싣고 `method-handle`에는 싣지 않는다. 모듈 이름은
`Name(…)`가 이기고 없으면 `javaClass.simpleName`과 같은 클래스명 폴백이다. `View`의 이름 경계는 뷰
클래스가 아니라 모듈 이름이다. 정의 본문이 스캔 범위 밖이면 클래스명을 `dynamic`으로 남긴다.
`abstract` 클래스는 인스턴스화할 수 없어 모듈로 읽지 않는다. 여러 줄 `"""` raw string이나 보간 안의
중첩 따옴표 안에 있는 `{`/`}`는 줄 단위 깊이 추적을 어긋나게 할 수 있다(Flutter 경로와 같은 기존 한계) —
해당 파일의 Expo 사실은 dynamic으로 남거나 누락될 수 있다.
문서의 `project`는 현재 입력 root의 canonical POSIX 절대경로이고 모든 위치는 project-relative다. build 산출물, test source set,
`node_modules`, worktree 복제본은 제외한다. `build`·`out`은 앞에 `src`가 있으면 패키지 이름으로 보고 읽으며, 빌드 파일 옆의 산출물이 아닌
곳에서 `src` 없이 만나 건너뛴 소스는 `excluded-output-sources:`로, 2 MiB를 넘어 읽지 않은 소스는 `oversized-source-files:`로 센다.

`kartograph bridges --project <root> --target flutter --messages`는 Kotlin/JVM Flutter
`BasicMessageChannel`의 실제 `setMessageHandler` 등록만 bridge-facts v2로 출력한다. Kotlin 송신
호출은 receiver 전용 교환 계약에 맞지 않아 fact로 만들지 않고 `unscanned-message-sends` limitation으로 센다.
채널을 만들기만 한 지점과 `setMessageHandler(null)`은 등록 사실로 만들지 않는다. literal 이름,
immutable alias를 추적하며 Kotlin `var`·Java non-final·관찰한 재할당의 이름은 실행 순서를
확정하지 않고 dynamic으로 남긴다. 같은 파일의 동명 shadow도 보수적으로 영향을 받을 수 있다.
Kotlin `val`·Java `final`과 직접 연결한 생성식의 literal은 유지한다. 문자열 interpolation에서는 보수적으로 확인한
비어 있지 않은 `channelPrefix`만 함께 낸다. `--graph-file`을 주면 관찰 위치를 compiler snapshot의
실제 Kotlin/JVM 함수·메서드 정점과 조인할 수 있을 때만 `symbol.usr`를 붙인다. source scanner가
이름이나 Pigeon 생성 규칙으로 JVM identity를 추측하지 않으며, graph가 없거나 위치가 모호하면
`missing-handler-usrs` limitation을 보존한다. raw Java는 lexical 사실을 낼 수 있지만 Kotlin
metadata와 generated identity는 graph snapshot 없이는 증명하지 않는다.

`kartograph bridges --project <root> --target flutter --events`는 같은 스캐너를
`EventChannel`·`setStreamHandler` 표면에 적용해 `transport: event-channel` v2 문서의
`stream-handle` fact를 출력한다. `--messages`와 `--events`는 별도 문서이며 동시에 쓸 수 없다.
Kotlin 측 `EventSink.success`·`error` 같은 이벤트 방출 호출은 교환 계약에 kind가 없어
스캔·계수하지 않는다 — 등록된 스트림 핸들러 경계만 사실로 낸다.

동적 channel, 귀속하지 못한 handler, inline lambda가 아닌 handler, source scan으로 JVM USR을 만들 수 없는
handler는 fact를 버리거나 성공으로 가장하지 않고 각각 limitation으로 센다. 현재 source scanner는
`missing-handler-usrs`를 항상 명시하며, isthmus는 `channel: null` 또는 dynamic fact를 조인하지 않는다.

## Agent skill

`kartograph skill [--project <root>]`은 검토 가능한 [`Skills/kartograph/SKILL.md`](../Skills/kartograph/SKILL.md)를
`.claude/skills/kartograph/SKILL.md`에 설치한다. 기존 파일은 `--force` 없이는 덮어쓰지 않는다. 이 skill은
unreachable을 삭제 승인으로 해석하지 않고 limitations, truncation, baseline, 다른 언어의 bridge를 먼저
확인하도록 가르친다.

## 재현성과 파일 경계

`bridges.generatedAt`은 문서를 추출한 wall clock 시각이다. 검사한 source들의 최신 filesystem
mtime은 선택적 `sourceModifiedAt`에 따로 기록하고, 빈 source 입력에서는 이 필드를 생략한다.
두 시각은 UTC 밀리초로 정규화한다. `generatedAt`을 제외한 동일 입력의 내용은 결정적이다.
0.12.0 이하에서는 기본 `generatedAt`이 source mtime(빈 입력은 Unix epoch)이었다.
archive의 오래된 mtime이나 현재 추출 시각은 compiler snapshot의 신선도를 증명하지 않는다.
빌드 일치는 별도의 [provenance 검증](BUILD-PROVENANCE.md)으로 확인한다.
프로젝트 내부의 source 파일 링크는 실제 대상도 허용 경계 안일 때만 읽고, 디렉터리 링크는 순회하지 않는다.
프로젝트 밖 또는 실제 대상을 해석할 수 없는 source 링크는 부분 보고 없이 실패한다.
경로 인덱스는 이런 실패에서 전체를 미확정으로 돌려 유일 후보를 잘못 단언하지 않는다. `skill`은 프로젝트 루트 alias를 허용하지만
`.claude/skills/kartograph/SKILL.md` 설치 경로 안의 링크는 `--force`여도 거부한다.

탐색·설치는 부모 디렉터리가 실행 중 교체되지 않는 로컬 트리를 전제로 한다. 파일을 열 때 최종 링크를
따라가지 않고 읽기 직전 실제 경계를 재검사하지만, 다른 프로세스의 동시 부모 디렉터리 교체를 격리하는
파일시스템 sandbox는 아니다. `skill --force`는 기존 파일 내용을 직접 덮지 않고 새 파일로 교체해
프로젝트 밖 hard link의 내용도 보존한다.
