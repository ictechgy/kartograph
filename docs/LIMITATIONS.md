# 분석 한계

kartograph는 컴파일러 산출물에서 관찰한 dependency graph를 질의한다. `unreachable` 또는 finding은 **코드를
안전하게 삭제할 수 있다는 판정이 아니다.** 실제 변경 전에는 출력 근거, runtime 경로, build variant와
테스트를 사람이 확인해야 한다.

## 현재 릴리스의 경계

- 실행 JVM과 분석 SDK는 별개다. 기존 index 생성자는 host JDK의 platform header를 사용한다.
  명시적 `targetJdkHome` 생성자는 해당 SDK의 `jmods`만 읽으며 누락된 platform header를 host로 대체하지 않는다.
  내용 지문·bounded lazy header·cache 분리·측정 비용은 [명시적 JDK 계약](TARGET-JDK.md)을 본다.
  CLI/plugin 기본값이나 JVM bytecode target만으로 동일 SDK 분석을 주장하지 않는다.

- Hilt/Dagger의 확인된 생성 marker와 Hilt application sibling은 구분하지만 모든 generator를 인식하지는 않는다.
  protobuf generated wrapper/Kotlin DSL처럼 marker가 없는 생성물은 `--generated-classes`로 생성 전용 컴파일 root를
  명시할 수 있다. 해당 root는 `--classes`에도 포함돼야 한다. Gradle의 같은 입력은 `generatedClassRoots`다.
  선언은 `synthesized`와 `generatedInput`으로 표시하며 정점·간선은 유지한다. 표시는 보존 root를 추가하지 않는다.
  생성/수동 코드가 섞인 root는 통째로 지정하지 않는다. 잘못된 출처 지정은 수동 코드의 finding도 숨길 수 있다.
  출처를 주지 않으면 기존 marker 정책을 따르므로 일부 생성물이 보고될 수 있다. 공개 표본의 범위와 남은 진단은
  [공개 검증 기록](PUBLIC-VALIDATION.md)에 명시한다. 보고는 삭제 승인이 아니다.
  BINARY/RUNTIME 보존 어노테이션의 명시적 값·parameter annotation의 class 참조와 사용되는 중첩 class의 바깥
  container와 인코딩된 어노테이션 기본값의 class 참조는 도달성에 포함한다. class 파일의 타입 어노테이션(`TYPE_USE`·
  `TYPE_PARAMETER`)과 record component 어노테이션도 같다. class 타입 매개변수·bound·상위 타입은 그 class에서, field 타입은 그
  field에서, method 반환·매개변수·`throws`·receiver·타입 매개변수와 본문의 지역 변수·try-with-resources 변수·cast·`new`·
  `instanceof`·`catch` 타입은 그 method에서, `@Target(RECORD_COMPONENT)` 같은 record component 어노테이션은 그 component의
  field(compiler가 component마다 만드는 같은 이름·descriptor의 private field)에서 어노테이션 class와 그 값이 가리키는 class로 잇는다.
  그래서 record class만 도달하고 생성자·accessor·field가 도달하지 않으면 component 어노테이션은 같은 자리의 선언 어노테이션처럼
  보고된다. 이 간선은 정점의 `annotations` 목록(JVM 선언 어노테이션)에는 더하지 않는다. 간선 weight는 class 파일에 기록된 발생
  횟수라서, 같은 어노테이션이 같은 선언에 선언 어노테이션과 타입 어노테이션으로 함께 기록되거나(`@Target`에 둘 다 있는 경우) record
  component와 그 field에 함께 기록되면 기존 ANNOTATION 간선의 weight가 그 횟수만큼 는다(`cycles`의 가장 약한 간선 선택에 쓰인다).
  Kotlin의 타입 사용 위치 어노테이션(`@Target(AnnotationTarget.TYPE)`)은 위치에 따라 다르다(kotlinc 2.4.21·javap로 확인). 함수
  매개변수·반환·receiver·context 매개변수·생성자 매개변수·property·상위 타입 인자의 것은 `-Xemit-jvm-type-annotations` 없이는 class
  파일이 아니라 Kotlin metadata의 타입에만 남는다(kotlin-reflect의 `KType.annotations`가 읽는 곳이다). 그 metadata 타입을 걸어 class의
  타입 매개변수 상한·상위 타입은 그 class에서(value class의 내부 타입은 그 property·생성자 쪽에서), 함수의 타입 매개변수
  상한·receiver·context 매개변수·매개변수(vararg 원소)·반환은 그 method에서, 생성자 매개변수는 그 생성자에서, property의
  타입·receiver·context 매개변수·타입 매개변수 상한·직접 작성한 setter 매개변수는 그 property의 getter·setter·backing field에서
  어노테이션 class로 ANNOTATION 간선을, 어노테이션 값의 class(`KClass`·`Array<T>::class`의 원소·enum·중첩 어노테이션)로 REFERENCE 간선을
  `kotlinMetadata` 출처로 잇는다(타입 인자와 `Outer<@A T>.Inner`의 바깥 타입 안의 것 포함). typealias를 쓴 자리는 펼친 타입과 쓴
  그대로의 약어(`abbreviatedType`)를 함께 걷는다. 타입 인자를 버리는 `typealias Id<T> = String`의 `Id<@A Int>`처럼 어노테이션이 약어에만
  남을 수 있기 때문이다. typealias 선언 본문의 어노테이션은 펼친 타입에 남아 쓰는 자리에서 도달하고, 쓰지 않는 typealias 선언의 것은
  보고된다. flexible 타입(Java에서 추론한 타입)은 하한만 걷는다(kotlinc 2.4.21 표본에서는 같은 어노테이션이 두 경계에 함께 적혔고,
  상한에만 있는 입력은 확인하지 못했다). 같은 정점에서 같은 class로 가는 class 파일 간선이 이미 있으면(그 옵션으로 compile한 경우, 같은
  어노테이션을 선언에도 쓴 경우) 더하지 않고, 한 선언에 여러 번 나와도 이 간선은 정점·대상마다 하나(weight 1)다(같은 property 정점의
  property 대상 어노테이션 간선과 대상이 같으면 같은 `kotlinMetadata` 간선으로 합쳐져 weight가 는다). 정점의 `annotations` 목록에는
  더하지 않는다. compiler가 함수 타입 문법을 적는
  `kotlin/ExtensionFunctionType`·`kotlin/ParameterName`·`kotlin/ContextFunctionTypeParams`와 class가 없는 compiler 내부 표시
  `kotlin/jvm/internal/EnhancedNullability`·`kotlin/jvm/internal/EnhancedMutability`는 잇지 않는다. `kotlin` package의 class 값은
  metadata가 Kotlin 이름(`kotlin/Int`, `kotlin/collections/List`)으로 적어 그 이름의 JVM class가 없을 수 있으므로 REFERENCE를 내지
  않는다. Java 선언의 타입 사용 어노테이션(JSpecify `@Nullable` 등)은 kotlinc가 그 선언에서 추론한 Kotlin 타입(명시하지 않은
  반환·property 타입)에 옮겨 적으므로 그 Kotlin 선언에서도 간선이 나간다(외부 class면 `graph --include-external-stubs`에서만 보인다).
  남는 경계: inline 함수는 호출이 본문으로 펼쳐져 정점이 도달하지 않아 그 타입 어노테이션은 선언 어노테이션처럼 보고될 수 있다. property
  정점은 그 선언의 class에 있는 것만 쓴다. 그래서 companion object의 private·`@JvmField`·`const` property처럼 field가 바깥 class에 있고
  companion에 accessor가 없거나, multi-file part의 `const val`처럼 field가 facade에 있으면 잇지 못한다(다른 class 정점은 class 하나를
  읽는 단계에서 존재를 확인할 수 없다). `-jvm-default=disable`로 compile한 interface의 default 함수를 구현 class 타입으로 부르면 구현
  class의 bridge와 `DefaultImpls` 본문만 도달하고 metadata가 가리키는 interface 선언 정점은 도달하지 않아, 그 함수의 타입 어노테이션은
  보고될 수 있다(kotlinc는 선언 어노테이션을 `DefaultImpls` 본문에도 복사해 그쪽은 도달한다. `enable`·`no-compatibility`에서는 interface
  선언 정점이 도달한다). property 정점 하나라도 도달하면(생성자의 field 쓰기 포함) 읽지 않는 property의 타입 어노테이션도 도달한다(같은
  자리 Java field 타입 어노테이션과 같다). 함수 본문의 지역 delegated property, contract, class로 compile된 lambda의 metadata, 폐기된
  context receiver 기능으로 compile된 metadata (`contextReceiverTypes`)는 걷지 않는다. 지역 변수 타입·cast(`as @A T`)·lambda 매개변수
  같은 함수 본문 위치의 것은 그 옵션을 써도 class 파일과 metadata 어디에도 남지 않아 SOURCE 보존처럼 복원할 수 없다. 걷지 않거나 복원할
  수 없는 경우 그런 어노테이션 class는 쓰여도 계속 보고될 수 있고 `dead` 출력에 따로 세는 한계 줄은 없다. 타입 매개변수
  어노테이션(`AnnotationTarget.TYPE_PARAMETER`)은 kotlinc가 JVM 타입 어노테이션으로 남겨(property는 getter에) class 파일 간선으로
  도달한다. bytecode에 남지 않는 SOURCE 보존
  어노테이션은 복원하지 못한다. 그래서 `@Retention(SOURCE)`(Java `RetentionPolicy.SOURCE`, Kotlin `AnnotationRetention.SOURCE`)
  어노테이션 class 자체(`@IntDef`류)는 쓰여도 도달 불가로 보이므로 `dead`가 사용 여부와 무관하게 보고하지 않는다. `dead`의 모든
  형식(CLI·Gradle plugin)은 `SOURCE_RETENTION_ANNOTATIONS` 한계로, query·snapshot은 `source-retention-annotations:`로 그 수를
  알린다. `dead --explain`은 그런 class에 `unreachable` 줄과 함께 `not-reported\t<id>\tSOURCE_RETENTION_ANNOTATIONS` 줄을 낸다. `@JvmOverloads`가 만든 overload는
  원본·생성물 모두 `kotlin/jvm/JvmOverloads`를 남기고 Kotlin metadata에는 원본만 있으므로, 같은 owner metadata가 선언하고 class
  파일에 `@JvmOverloads`를 남긴 원본에서 default 매개변수를 끝부터 하나씩 뺀 정확한 시그니처일 때만 `synthesized`로 표시한다.
  suspend 함수의 생성 overload는 JVM 인자 끝의 `Continuation`을 그대로 가진 시그니처로 계산한다.
  value class 매개변수 때문에 compiler가 JVM 이름을 `name-hash`로 바꾼 원본의 생성 overload는 원본 이름을 물려받지 않고 각자
  다른 hash 이름을 받으므로 알아보지 못한다. 그런 생성 overload는 `synthesized`로 표시하지 않아 쓰이지 않으면 그대로 보고된다
  (같은 이름을 `@JvmName`으로 쓴 직접 작성 함수를 숨기지 않는 보수적 방향). value class 멤버의 `-impl`, `@JvmName`으로 정한 이름,
  internal의 `$module` 접미사, `-`가 든 backtick 이름의 생성 overload는 원본과 같은 이름이라 그대로 알아본다.
  같은 이름의 직접 작성 overload(더 긴 것 포함)와, companion `@JvmStatic` 함수가 바깥 class에 남긴 정적 bridge는 그대로다.
  `suspend inline` 함수마다 compiler가 inliner용으로 남기는 사본 `<JVM 이름>$$forInline`(private, 같은 descriptor)도 같은 owner
  metadata가 그 함수를 suspend inline으로 선언했고 사본 이름·descriptor가 정확히 맞을 때만 `synthesized`로 표시한다. 사본은 호출되지
  않아 원본이 쓰여도 `--include-private-members`가 늘 보고하던 노드다. 원본이 suspend가 아니거나 inline이 아닌 함수의 같은 꼴 이름,
  descriptor가 다른 같은 이름, metadata가 없는 Java class의 같은 이름은 표시하지 않는다(kotlinc는 사본과 JVM 시그니처가 같은 직접
  작성 함수를 platform declaration clash로 거부한다). private suspend inline 함수에는 사본이 없어 같은 이름·descriptor의 직접 작성
  `@JvmName` 함수가 compile되며, metadata가 그 함수를 선언한다는 근거로 표시하지 않는다. inline 함수 안 익명 object가 crossinline suspend lambda 때문에 남기는 public
  `run$$forInline`류는 이 규칙의 대상이 아니다(public이라 private 보고에 나오지 않는다).
  Kotlin property 대상 어노테이션은 property가 아니라 호출되지 않는 합성 method `get<Name>$annotations`에 기록된다. metadata
  `syntheticMethodForAnnotations`가 가리키는 그 method의 어노테이션 간선과 어노테이션 값의 class 참조를 같은 property의 getter·
  setter·backing field로 옮긴 `kotlinMetadata` 간선을 더해, property가 도달하면 어노테이션 class도 도달한다(전에는 쓰이는
  property에만 붙은 어노테이션 class가 기본 class-only 모드에서 보고됐다). 합성 method와 그 owner로는 간선을 두지 않으므로 이 보강이
  interface `DefaultImpls`의 다른 method(쓰이지 않는 default 본문 사본, 다른 property의 합성 method)를 도달시키지는 않는다. 다만
  `-jvm-default=disable`에서 쓰이는 구현 class의 호환 bridge가 일반 bytecode 호출로 `DefaultImpls`에 닿으면, 기존 Kotlin 합성 class
  처리(합성 class → 모든 method)가 그 안의 다른 property 합성 method까지 이어 sibling property의 어노테이션이 숨을 수 있다(이 보강
  이전부터 같다). 합성 method 위치는 metadata로 정한다(interface는 `-jvm-default=disable`·`enable`이면 `DefaultImpls`,
  `no-compatibility`·`@JvmDefaultWithoutCompatibility`면 interface 자신, 어노테이션 class의 `@property:` 매개변수는 늘
  `DefaultImpls`). multi-file `const val`의 field는 facade에 있어 그 field와 잇는다. 짝의 property 정점이나 합성 method가 입력에 없으면
  짝은 따로 세지 않고 버려지며 그 어노테이션 class는 이 보강이 없던 때처럼 판정된다.
  넓어지는 경계: backing field에 도달 가능한 접근이 하나라도 있으면 property를 읽지 않아도 그 어노테이션과 어노테이션 값 class가
  도달한다. 생성자나 정적 초기화의 쓰기, data class가 생성한 `equals`·`hashCode`·`toString`·`copy`·`componentN`의 읽기, 상수 owner
  보존(`const val`)이 모두 그렇다(`@field:` 대상 어노테이션과 같다). private 모드는 reachable owner의 비-private accessor를 진입점으로
  보존하므로 읽지 않는 public property의 어노테이션도 도달한다(함수 어노테이션과 같다). 옮긴 ANNOTATION 간선은 정점의 `annotations`
  목록(class 파일이 JVM member에 남긴 어노테이션, keep 규칙의 `@Annotation` member 조건과 framework 어노테이션 보존이 읽는다)에 더하지
  않아 교환 소비자에게는 간선과 목록이 다를 수 있다. 남는 거짓 양성: companion object의 private·`@JvmField`·`const` property처럼
  backing field가 바깥 class에 있고 companion에 accessor가 없으면 짝을 잇지 못해 그 어노테이션 class는 계속 보고될 수 있고(바깥
  class field로 이으면 바깥 class의 정적 초기화 쓰기 때문에 읽지 않는 companion property 어노테이션까지 도달해 위 경계가 더 넓어진다),
  typealias 어노테이션(`<Alias>$annotations`)은 typealias 사용이 bytecode에서 지워져 잇지 않는다. 이 두 형태는 `dead` 출력에 따로 세는
  한계 줄이 없다.
  `dead`의 모든 보고 형식에는 generation marker 한계를 포함한다.

- Kotlin Multiplatform 프로젝트에서 검증·문서화한 입력은 `jvm()` target의 class 출력이다. `commonMain` 코드의 영향은 JVM target에
  대해서만 답하며 iOS·JS·Wasm target은 다루지 않는다. 측정한 표본(Kotlin 2.4.10, JDK 17)의 JVM 산출물에는 `expect`/`actual` 짝 중
  `actual` 쪽만 남았으므로 그 관계는 근거로 노출하지 않으며, 짝의 class 소스 위치는 `actual`이 있는 파일이다.
  [KMP 도달성 노트](KMP-REACHABILITY-NOTES.md)를 본다.

- `--include-private-members`는 JVM/source 모두 private인 method·field/property만 선택적으로 추가한다.
  class member는 reachable 비생성 owner가 하나로 확정되는 경우에 한하며 constructor/native/constant는 제외한다.
  file facade의 private top-level 함수는 아래 top-level 보고 규칙을 따르며 이 reachable-owner 요건을 추가로
  요구하지 않는다(facade owner는 synthesized다).
  field 쓰기는 사용으로 취급한다. `-keepclassmembers`는 member와 owner를 무조건 보존하는 보수적 근사이며
  두 모드 간 class finding도 달라질 수 있다. private reflection에는 명시 keep rule이 여전히 필요하다.
  Kotlin inline 함수와 Java serialization callback은 제외하며, 해석할 수 없는 `-keepclassmembers` member
  signature는 matching class의 모든 직접 member 보존으로 확장한다.
  `allowshrinking` 규칙은 이 모드에서도 root가 아니다. Java serialization callback 제외는 이름 기반이므로
  같은 이름의 일반 private member도 보고하지 않을 수 있다. owner가 없거나 여러 개이면 보고를 보류한다.
  Gradle은 SDK boot classpath를 자동 제공하지만 CLI는 framework 상속 규칙을 위해 `android.jar`를
  `--classpath`로 전달해야 할 수 있다.
  reachable owner의 비private member·inline 함수·직렬화 callback도 잠재적 진입점으로 취급하므로
  외부에서 실제 사용되지 않는 public API의 private helper까지 보존할 수 있다.

- `Class.forName`의 overload와 `ClassLoader.loadClass`는 같은 메서드 안의 지역 변수·분기·일부 문자열 결합을
  추적해 프로젝트 class로 연결한다. 알려진 class의 reflection 생성자는 인자 개수에 맞는 후보를 연결한다.
  프로젝트의 정확한 JVM static 호출과 override 불가능한 instance helper에서는 불변 인자와 String/Class 반환값을 전파한다.
  Instance helper는 선언 자체가 private/final이거나 owner class가 final인 경우에 한정한다. Kotlin object/companion도 실제 JVM modifier를 확인하며 receiver의 field 상태는 추측하지 않는다.
  반환 경로가 unknown을 포함하면 일부 상수만으로 해석 완료를 주장하지 않는다. override 가능한 virtual/interface 호출의 반환값,
  dependency 본문, 임의 계산과 동적 component 등록은 완전하게 해석하지 않는다.
  값 집합은 16개·문자열은 4096자, 메서드는 명령 20,000개·frame slot 250,000개로 제한한다. 반환값 분석은
  runtime 메서드별 호출 깊이 8·문맥 128개·누적 frame slot 1,000,000개로 추가 제한하며 재귀·한도 초과는
  `runtime-analysis-limits`와 미해결 호출 개수로 남긴다. 알려진 method 이름·인자 개수와 field 이름의
  reflection 접근은 연결한다. static field의 String/Class 후보는 아래의 may-write 범위로 복원하며, 일반 객체 상태나 reflection 호출 반환값은 추적하지 않는다.
- JNI, native lookup, framework callback과 serialization/DI codegen은 bytecode만으로 완전하게 증명할 수 없다.
- 라이브러리 body가 부르는 재정의(`Thread`가 부르는 `Runnable.run`, `sortedWith`가 부르는 `Comparator.compare`, 외부 abstract
  callback)는 소유 project 타입이 도달할 때만 `libraryCallbackModel` 간선으로 잇는다. 라이브러리가 실제로 부른다는 증명이 아니므로
  순회(impact·reach·language-traversal)의 근거 등급은 `candidate`이고 `--class-hops member-only`의 owner callback에도 들지 않는다. 대상은 header가 전달된 외부 상위 타입이 선언한
  재정의 가능(public/protected·비static·비final) 메서드와 `java/lang/Object`의 `equals`·`hashCode`·`toString`·`finalize`·`clone`을
  같은 JVM 이름·descriptor로 재정의한 메서드다. 기본(class-only)과 `--include-private-members` 모드에 같이 적용된다. 외부 상위
  타입의 header가 없으면 잇지 않고 그런 project 타입 수를 query·snapshot 한계 `library-callback-headers:`로 센다(`dead` 출력에는 없다. CLI는 `android.jar`·AndroidX 등
  dependency를 `--classpath`로 전달한다). 라이브러리가 실제로 부른다는 증명이 아니며, 등록되지 않은 구현도 owner가 도달하면 남는다.
- resource XML은 element 이름·`<view class>`·`fragment`/`FragmentContainerView`의 `android:name`·`class`와 class 이름을 값으로
  받는 속성(`layout_behavior`, menu `actionViewClass`·`actionProviderClass`, preference `fragment`, 각 `android:`·`app:` namespace)을
  보존 근거로 읽는다. `.Name` 상대 이름은 모든 속성에서 Android namespace 아래로 풀어 보존 근거로 쓴다. 런타임에서 이런
  상대 이름을 실제로 해석하는 것은 CoordinatorLayout(`layout_behavior`)과 Navigation(`android:name`)뿐이고, 해석 기준도
  namespace가 아니라 applicationId·package이므로 다른 속성의 상대 이름과 applicationId가 다른 경우는 실제보다 넓게 보존된다
  (보존을 넓히는 쪽이라 미사용 보고는 줄 뿐 거짓 보고는 만들지 않는다). namespace가 없거나 `@string/…` 같은 리소스 간접 참조,
  점 없는 이름은 추측하지 않는다.
- Compose multipreview는 프로젝트 또는 전달된 dependency classpath의 어노테이션 선언에서 `@Preview`와 반복
  컨테이너로 이어지는 경로를 따라간다. 어노테이션 이름만으로 보존하지 않는다. 새 multipreview 경로는 해당
  method를 보존하며, 같은 owner의 무관한 method를 새 root로 만들지 않는다. dependency header가 없거나
  SOURCE-retention으로 정보가 사라졌으면 경로를 복원하지 못한다. 직접 `@Preview`와 그 반복 컨테이너는 같은
  보수적 owner 정책을 사용한다.
- manifest/resource/keep rule 또는 dependency classpath를 전달하지 않으면 그 입력이 만드는 도달성을 볼 수 없다.
  finding이 보고되면 `input-hint` 진단이 같은 누락을 보고 시점에 다시 알리며, 힌트 자체는 과소계측의 정도나
  false positive 여부를 판정하지 않는다.
- `unmatched-keep-rule` 진단은 규칙이 색인된 그래프에서 보존 근거를 하나도 만들지 않았다는 측정만 담는다.
  규칙이 그래프에 없는 dependency class나 downstream consumer만 겨냥할 수 있고, `-keepnames`·`allowshrinking`처럼
  root를 만들지 않는 지시자는 이 검사 대상이 아니다. unmatched는 규칙 삭제 승인이 아니며
  strict·종료 코드·finding 개수에도 영향을 주지 않는다.
- `-if X -keep Y`는 `X`를 평가하지 않고 `-keep Y`로 받으며 역참조 `<n>`은 `**`로 넓힌다. 예를 들어 `-if interface * -keep interface <1>`은
  모든 interface를 보존하므로 R8보다 적게 보고할 수 있다. `!`로 이름을 빼는 class 목록, 쉼표 앞뒤에서 여러 줄로 나눈 class 목록과 class를
  적지 않은 `-if`는 해석하지 않으며 strict에서는 오류, lenient에서는 `UNKNOWN_KEEP_RULE`이다. 읽은 앞부분만 확정 근거로 쓰지 않는다.
- manifest `meta-data`의 class-like `android:name`/`android:value`는 보수적으로 보존한다. class 위치에
  unresolved placeholder가 남은 source manifest는 추측하지 않고 실패하므로 가능하면 merged manifest를 쓴다.
  점으로 구분된 일반 metadata 문자열도 존재하지 않는 class root가 될 수 있고, 실제 class 이름과 우연히
  같으면 과보존할 수 있다. 값 전체가 pure placeholder이면 class인지 API key인지 구분할 수 없어 root로
  추측하지 않는다.
- 분석은 전달된 build variant의 class root만 나타낸다. 다른 flavor, build type, test, dynamic feature의 사실을
  자동으로 합치지 않는다.
- `dead --test-classes`는 production root에서 도달 불가이나 test root에서만 도달되는 finding을 `(used only by
  tests)`로 **표시**만 한다. 표시는 억제·삭제 승인이 아니며 strict/baseline에서 여전히 finding으로 계산한다.
  test root를 전달하지 않으면 이 구분을 볼 수 없고, Gradle plugin은 아직 test variant를 연결하지 않는다(CLI 전용).
  test-only 여부는 전달된 test class root와 production root가 같은 variant/컴파일 기준일 때만 신뢰할 수 있다.
  test 도달성은 production 도달성과 같은 정적 간선 모델(classpath 상위 타입 dispatch 미해결 포함)을 쓰므로, test가
  라이브러리 상위 타입 virtual dispatch로만 도달하는 finding은 표시되지 않을 수 있다(표시 누락은 보수 방향이며
  finding 자체는 계속 보고된다). 같은 FQN이 production·test 양쪽에 있으면 첫 root 사실이 우선해 표시가 누락될 수
  있고, 같은 root를 `--classes`와 `--test-classes` 양쪽에 넘기면 test 전용 seed가 비어 표시 없이 성공한다.
- Kotlin compiler/Compose/KSP/kapt가 만든 선언은 `synthesized`로 구분하지만 모든 code generator를 식별하지는 않는다.
- Kotlin file facade 자체는 synthesized infrastructure로 제외하지만, 단일 file facade와 multi-file part의 도달
  불가한 top-level 함수는 finding으로 보고한다. `@JvmMultifileClass` facade의 위임 method는 synthesized로
  취급해 보고하지 않으므로(보수적 방향) multi-file top-level은 part 기준으로만 보고된다. inline 함수·property
  접근자·backing field·native 함수·launcher `main`과 private 모드 아닌 private top-level은 보수적으로 보고하지
  않는다. top-level property는 여전히 미사용이어도 보고되지 않는다.
- JVM operand의 owner가 상속한 멤버를 직접 선언하지 않아도, 제공된 프로젝트 class 사슬 안의 static 호출·직접 superclass
  `super` 호출과 상속 field 접근은 실제 선언에 연결한다. [JVMS field/method resolution](https://docs.oracle.com/javase/specs/jvms/se21/html/jvms-5.html#jvms-5.4.3.2)
  규칙에 따라 field는 인터페이스를 superclass보다 먼저 살피며, 같은 이름이라도 JVM descriptor가 다르면 다른 멤버다.
  가장 가까운 선언을 넘어 먼 ancestor에 연결하지 않는다. 원래 호출 operand와 call-site line·weight는 보존한다.
  필드 탐색의 관련 hierarchy가 빠졌거나 여러 인터페이스 선언으로 모호하면 대상을 추측하지 않는다. dependency field header,
  생성자 상속, private 상속, 인터페이스 default `super` 호출은 새 경로에서 복원하지 않는다. virtual 호출은 기존 dispatch
  후보 모델을 유지하며, 이 보강은 PSI 전체의 대체나 실행 시점의 완전성을 증명하지 않는다.
- source file과 line은 JVM debug attribute에 의존하므로 누락되거나 같은 basename 때문에 모호할 수 있다.
- `graph --format json --include-paths`와 Gradle의 `kartographGraph<Variant>`(`includeSourcePaths`)는
  그 source file 이름을 `--project` 안에서 유일하게 일치하는 파일에만
  상대경로로 확정한다. 같은 이름이 여러 모듈에 있거나 project 밖에서 컴파일된 class는 확정하지 않고 파일 이름을
  그대로 두며, 각 위치의 출처를 `pathKind`(`projectRelative`/`sourceFileName`)로, 확정하지 못한 수를
  `unresolved-source-paths`·`missing-source-paths` 한계로 함께 싣는다. 이름이 유일해도 선언의 package가 후보
  파일이 놓인 디렉터리의 suffix가 아니면 확정하지 않는다(다른 모듈이나 project 밖 class가 이름만 같은 파일로
  단언되지 않게 한다). package와 디렉터리가 다른 합법적인 Kotlin 배치도 이 때문에 미확정으로 남을 수 있다.
  `SourceFile` attribute는 임의 문자열이라 절대경로가 담길 수 있으므로 그래프에 들어가기 전에 파일 이름 성분만
  남기며, 남는 이름이 없으면 위치를 만들지 않는다. 따라서 graph·dead·query·baseline 어느 표면에서도 빌드 기계의
  절대경로를 내보내지 않는다. `missing-source-paths`는 개수만으로 계산되므로 경로 해석을 요청하지 않아도 보고한다.
  Gradle task의 project root는 Gradle project 디렉터리이므로 경로도 그 기준이다.
  경로 인덱스는 `build` 등 산출물 디렉터리를 순회에서 제외하므로, KSP/kapt가 그 안에 만든 생성 source와 이름이
  같은 project source가 있으면 생성 선언이 사람이 쓴 파일로 확정될 수 있다. 확정된 경로도 그래프가 아니라 파일
  이름 대조의 결과이며 삭제 판단의 근거가 아니다.
- stale build output은 stale graph를 만든다. kartograph는 source를 컴파일하지 않는다.
  `query`는 유일한 source 파일 이름에 대응하는 class들의 시각과 source 시각을 비교한다. 서로 다른 source의
  최신 class가 오래된 산출물을 가리지 않는다. SourceFile 누락·동명 source·미컴파일 source는
  `index-freshness-unknown`으로 계수한다. 이름 대조와 파일 시각은 내용 지문이나 완전한 freshness 증명이 아니며,
  시각을 보존한 파일 복사·source 삭제·프로젝트 밖의 동명 산출물을 항상 구분하지 못한다.
  JAR entry 시각은 일반 ZIP의 정밀도를 고려해 2초 구간으로 보수적으로 취급한다. source 시각이 그 구간 안에
  있으면 stale이 아니라 `index-freshness-unknown`이며, 구간 이후의 변경은 계속 stale로 잡는다.
  디렉터리 class 파일은 이 허용 구간을 적용하지 않는다.
- 직접 bytecode CALL의 `callSiteLines`는 컴파일러 LineNumberTable에서 관측한 줄이다. 깊이 1의
  `query` 이웃에만 선택적 `references`로 노출하며, 기존 `location`은 선언/호출자 위치다.
  column·offset은 제공하지 않는다. 파일 경로 해석을 하지 않은 live query의 경로는 SourceFile 이름이다.
  Kotlin SMAP의 외부 소스·모호한 동명 소스·미매핑 줄 및 identity가 아닌 inline 합성 줄과 bootstrap/method-handle 간선에는 호출부 줄을 붙이지 않는다.
  새 snapshot은 빈 근거 배열도 캡처 여부로 구분하며, 필드가 없는 옛 snapshot은 `call-site-lines:` 한계를 싣는다.
- `snapshot`은 생성 시점의 그래프·보존 근거·baseline 상태·측정 한계를 고정한다. `query --graph-file`은
  원본 class/source/규칙 파일을 읽지 않으며 `saved-graph` 한계를 추가한다. 현재 source와 일치하는지는 확인하지
  않으므로 변경 후에는 새 snapshot을 만든다. live 입력이나 baseline을 섞어 저장된 의미를 바꿀 수 없다.
  일반 `graph --format json` 문서에는 보존 문맥이 없으므로 질의 snapshot으로 읽지 않는다. 입력은 UTF-8 JSON,
  기본 64 MiB이며 `--snapshot-max-mib`로 명시한 경우 최대 1024 MiB다(`--graph-file`을 읽는 `routes`·`bridges`·`schema`도 같다). 출력도 인코딩 중 같은 byte 상한으로 제한한다. 지원하지 않는 버전·손상·중복 정점·dangling edge를 오류로 거부한다.
- `snapshot --compact` v2는 반복 문자열과 graph 행을 인덱스로 저장한다. 사실을 생략하지 않으며 v1도 계속 읽는다.
  `--revision`/`--scope`는 호출자의 입력 라벨이고 내용 지문이나 빌드 신선도 증명이 아니다.
- `impact`는 잠재적 사용/계약 의존을 역방향으로 조사하며 실제 동작 변화나 테스트 생략을 승인하지 않는다.
  삭제/rename을 조사할 때는 같은 analyzer·입력 범위로 만든 base/current snapshot이 필요하다.
  보존만 됐다는 사실은 호출자 근거가 아니다. 범위가 큰 클래스/파일 변경은 많은 후보를 만들 수 있으며, 출력·깊이·방문·경로
  예산에 따른 잘림과 불명확한 파일 매핑을 보고한다. [영향 점검 계약](IMPACT.md)을 따른다.
- `impact --format language-traversal`과 `reach`의 `bound` 등급은 분석한 class가 프로젝트 타입의 구현을 모두 담는다는
  닫힌 세계 가정에 기댄다. 런타임 proxy·mock·snapshot 밖 class는 모델링하지 않는다. 기본 `--dispatch candidates`는
  `FunctionN`/SAM 콜백 fan-out을 따르지 않고 람다 본문을 `EnclosingMethod` 소속으로만 잇는다. 받은 람다를 실행하거나
  그대로 넘기는 함수는 bytecode 값 흐름으로 증명한 경우에만 `callback` 간선으로 잇는다(호출 문맥 안에서만 목록에 싣고
  그 함수의 다른 호출자로 퍼뜨리지 않는다). 필드·생성자·class 기반 클로저·suspend continuation을 거친 콜백, 객체를 반환하는
  라이브러리 호출을 거친 별칭, 구현이 둘 이상인 인터페이스로 넘긴 람다, `ComposableSingletons` 필드의 composable 람다는
  추적하지 않으며 `callback-flow-unresolved:`로 수만 알린다. 이런 콜백의 호출 측은 `--dispatch all`에서만 보인다.
  테스트 소스 선언은 기본으로 순회하지 않으며 소스 경로 규칙(`src/test`·`src/androidTest`·`src/testFixtures` 등)으로만
  가린다. 관례 밖 source set, 생성된 테스트 코드, main source에 둔 테스트 도우미 모듈은 production으로 남아 `bound`를
  약하게 만들 수 있다. production이 테스트 선언을 참조하는 그래프는 전체를 순회한다(`test-sources-included:`).
  `--class-hops member-only`는 멤버 변경이 콜백 모델로 소유 class에 오른 뒤 그 class를 이름만 적은 선언으로 퍼지지
  않게 한다. 프레임워크가 class literal·reflection·DI로 class 전체를 얻어 쓰는 경로는 추적한 생성자 호출이 없으면 빠지며
  `class-hops-narrowed:`로 따르지 않은 간선 수를 알린다. 기본 `all`은 이 경로를 모두 따른다.
  라이브러리 코드에 넘긴 콜백(대부분의 Compose UI 함수)은 실행을 증명하지 못해 `candidate`다. 콜백 간선은 정방향
  `reach`에서 따르지 않는다. `unresolvedCalls`는 kartograph가 관측한 미해석 dispatch·미해석 reflection 모델·모델 없는
  invokedynamic만 세며 모든 런타임 경로를 안다고 주장하지 않는다.
  `revision`을 git `HEAD`에서 자동으로 채울 때는 저장한 snapshot을 지금 작업 트리에서 캡처했다고 가정한다. 다른
  커밋에서 캡처한 snapshot은 `snapshot --revision` 라벨이나 `--revision`으로 revision을 명시한다.
  어휘적 소속 사실(`graph.enclosures`)이 없는 옛 snapshot은 람다 후보를 `candidate`로 따라가므로 결과가 넓다.
- `routes --graph-file`이 사실에 JVM 신원을 붙이지 못하면 `missing-route-usrs:`로 수를 세고, source 경로가 공통 접두사만큼
  어긋나면 snapshot과 routes의 `--project` 불일치(`project-root-mismatch:`)를 밝힌다. 경로 비교로 찾지 못하는 원인은
  일반 문구로만 남는다.
- Retrofit 사실의 신원은 소스에서 복원한 소유 타입·메서드 이름·동사 어노테이션이 같고 같은 파일 경로에 있는 snapshot 정점이
  하나일 때만 붙는다. 같은 이름·동사의 overload는 소스 매개변수 수로 가르고, 그래도 여럿이면 신원을 붙이지 않는다. 값 class
  매개변수로 바뀐 JVM 이름(`name-<hash>`)은 같은 선언으로 본다. 하위 인터페이스를 수신 타입으로 부른
  상속 추상 메서드에는 JVM 인터페이스 메서드 해석이 고르는 선언으로 `call` 간선을 더한다. 수신 타입이 인터페이스일 때만이고
  (추상 class 사슬은 dispatch 모델만 따른다), 선언과 호출이 같은 snapshot에 있어야 한다 — 모듈별 snapshot을 `snapshot merge`로
  합치면 다른 모듈의 상위 인터페이스로 가는 간선은 생기지 않는다. 이 간선은 선언 정점에서 모든 override로 퍼지므로 정방향
  순회가 수신 타입의 하위가 아닌 구현까지 넓게 닿을 수 있다. 실행 대상 해석(`external-dispatch`)은 바꾸지 않는다.
- Retrofit base URL 결합은 소스 어휘 해석이다. 서비스를 만드는 `create` 호출의 수신 식을 같은 식의 빌더 사슬·지역 `val`·속성·함수
  몸체·`@Provides`(한정자 일치)·Koin 정의까지만 따라가며, 매개변수로 받은 Retrofit은 `@Provides`·`@Inject` 문맥일 때만 DI로 푼다.
  같은 한정자의 provider가 둘 이상이면(다른 컴포넌트) 고르지 않는다. 오버로드된 팩토리 함수, 확장 함수 수신 객체(`fun Retrofit.x()`),
  `with(retrofit) { create(…) }`, Dagger `@Binds`·다중 모듈 컴포넌트 그래프, Koin `named` 밖의 한정자·스코프는 모델링하지 않아
  base 앵커로 남는다. `BuildConfig` 값은 가장 가까운 모듈 빌드 파일의 `buildConfigField` 리터럴만 읽는다(`gradle.properties`·환경
  변수·`local.properties`·빌드 스크립트 계산 값은 모름). 값이 여럿이면(빌드 타입·flavor) base마다 사실을 내므로 한 빌드에서는 그중
  하나만 실제로 쓰인다. authority는 OkHttp `HttpUrl`처럼 scheme 기본 포트(http 80·https 443)를 지우고, 범위 밖이거나 0으로
  시작하는 포트의 base는 풀지 않는다(isthmus 계약의 기본 포트 정규화는 미결이라 다른 생산자와 표기가 다를 수 있다). `baseRef`는 JVM 정점 id가 아니라 소스 한정 이름(`kt:` 접두사)이다.
- URL을 바꾸는 OkHttp 재작성도 어휘로만 센다 — `intercept` 함수 몸체, `Interceptor { … }` 람다, `addInterceptor { … }` 블록·부착 호출의
  인자 괄호(Java 람다), Java `Interceptor x = …` 초기식 안의 `newBuilder()` 뒤 `url`·`host`·scheme·port·경로 변경(`apply { … }` 포함)과
  새 요청 생성(`Request.Builder()`·`Request(…)`), 그리고 원래 요청(`chain.request()`)이나 그 `newBuilder()` 사본이 아닌 요청을 넘기는
  `chain.proceed(x)`다. 인터셉터 문맥 밖 헬퍼 함수로 옮긴 재작성(그 결과를 proceed하지 않는 경우)과 라이브러리 인터셉터는 보지 못한다. 재작성 개체(class·
  object와 그 하위 타입·람다·익명 객체)가 만들어지는 모든 곳에서 부착 호출(`addInterceptor`·`addNetworkInterceptor`)까지 값의 흐름을
  따라가고(생성·지역·속성 변수의 모든 참조·함수 반환값의 모든 호출·같은 타입의 `@Provides` 주입 지점), Retrofit `client(…)`·
  `callFactory(…)`의 client를 base와 같은 DI 규칙으로 풀어(빌더 사슬·`newBuilder()` 복사본·다른 곳에 넘기지 않은 빌더 지역 변수) 재작성이
  붙은 client를 쓰는 인스턴스의 base와 전체 URL 어노테이션의 host만 버린다. `Authenticator`·`EventListener`는 `NONE`이나 몸체에 재작성이
  없고 프로젝트 상위 타입이 없는 구현만(`Authenticator`는 돌려주는 요청이 모두 `null`·`response.request()` 계열일 때만) 요청을 바꾸지
  않는 것으로 보고, OkHttpClient임을 증명하지 못한 `callFactory`는 재작성으로 본다.
  흐름을 하나라도 증명하지 못하면 — 목록·반복문·다른 함수 인자·래퍼로 넘긴 인터셉터, `interceptors()` 목록 조작, 매개변수로 받은 빌더·
  확장 함수 안의 부착, 어디에도 붙지 않은 재작성, `@Provides`가 상위 타입(`Interceptor`)으로 돌려준 인터셉터, `@Binds`·다중 바인딩,
  메서드 참조, 원천을 모르는 client로 base를 푼 인스턴스 — #123처럼 프로젝트의 모든 Retrofit base를 버리고 개수만 센다. 인스턴스별
  `url-rewrite-interceptors:`의 호출 측 limitation 스코프는 모든 재작성이 원래 요청 URL의 `newBuilder()` 사본에서 authority·query만 바꿈을
  증명하고 그 인스턴스의 모든 사실의 경로를 알 때만 싣는다(base를 알던 경로는 root 템플릿, 모르던 상대 경로는 접미사). 재작성 뒤 요청이
  가는 host는 모르므로 버린 base를 공급하던 인스턴스의 `baseRef`는 그대로 싣는다 — 매니페스트가 그 `baseRef`를 다른 서비스로 선언하면
  isthmus는 그 서비스로 귀속한다.
- `java.net.URL` 요청의 기본 동사(`GET`, `doOutput`이면 `POST`)는 연결의 모든 쓰임이 아는 멤버 접근일 때만 확정한다. 연결을 다른 함수에
  넘기거나 돌려주거나 다른 변수·필드에 담으면 `methodDynamic`이다. URL을 만드는 모양을 모르는 요청과, URL을 필드·
  범위 함수·조건식에 담아 보낸 요청은 `route-call-coverage:`로 센다. `doOutput`에 `true`·`false`가 아닌 식을 넣어도 `methodDynamic`이다.
- `schema`는 Room `@Embedded` 멤버를 임베드한 타입의 컬럼으로 펼치지 않고 `unexpanded-embedded-columns:`로 센다. 같은 단순 이름의 Room
  엔티티나 Exposed 객체는 같은 파일·import·패키지로 고르고, 고를 수 없으면 dynamic으로 남긴다.
- Spring HTTP 클라이언트(`RestTemplate`·`RestClient`·`WebClient`·`@HttpExchange`) 사실도 소스 어휘 해석이다. 수신 식을 import한 타입의
  선언·생성 식·`@Bean`(타입·`@Qualifier`·`@Named`·`@Primary`·이름)으로 증명한 호출만 내고, 일반 메서드 매개변수로 받은 클라이언트·프로젝트
  한정자 어노테이션·`@ConfigurationProperties` 객체·환경 변수·다른 프로필 값·SpEL은 base를 모르는 쪽으로 둔다. `with(client) { … }`처럼
  수신 식이 없는 호출과 여러 문장으로 나눈 요청 spec은 보지 않거나 `route-call-coverage:`로 센다. OkHttp·Ktor·Volley·`java.net.http`·
  Feign을 직접 호출하는 요청은 사실로 내지 않고 import로 감지해 `route-call-coverage:`로만 센다. Kotlin `@file:JvmName`으로 이름을
  바꾼 파일의 최상위 HTTP 래퍼는 facade 이름(`ApiKt`)을 파일 이름에서만 만들기 때문에 연결하지 못하고 `http-wrapper-unresolved`로 남는다. `RestTemplate` 기본 인코딩은 경로
  변수의 `/`를 인코딩하지 않지만 `{}`(한 세그먼트)로 낸다. `@HttpExchange`의 `${…}`는 dynamic이고, Spring Boot 4의
  `@ImportHttpServices`·HTTP 서비스 그룹 base는 모델링하지 않는다. 규칙과 출처는 [Spring HTTP 클라이언트](SPRING-CLIENTS.md)다.
- `routes --role server`는 어노테이션 controller만 읽는다. 함수형 라우터·view controller·서블릿 등록·JAX-RS는 사실 없이
  `route-coverage:`로, 프레임워크 제공 경로는 `framework-provided-routes:`로만 알린다. 제공 경로의 스코프는 상한을 증명한
  제공자(오류 컨트롤러·welcome page·정적 리소스·actuator·springdoc·H2 console, base path를 아는 Data REST, 경로를 푼 GraphQL, 정적으로
  풀리는 서블릿 `SecurityFilterChain` 구성의 Security)에만 붙고, 정적 리소스 위치는 열거하지 않아 GET·HEAD 호출은 언제나 가려진다.
  사용자 필터·`WebSecurityCustomizer`·`Customizer` bean·SAML·WebAuthn·리액티브 Security와 의존성 JAR이 더하는 Security 구성은 증명하지
  않거나 보지 못한다. 프로필은 기본 프로필만 템플릿에
  쓰고 환경 변수·명령행·config server 재정의는 모델링하지 않는다. 라이브러리가 선언한 stereotype·합성 어노테이션·상위 타입의
  매핑은 보이지 않는다. 빈 값을 받는 자리(끝 `*`, 부분 세그먼트)는 빈 값 변형 decl로 펼치되 원본과 묶는 표식은 아직 없다.
  목록과 근거는 [Spring 서버 라우트](SPRING-ROUTES.md#프레임워크-제공-경로와-스코프)다.
- `reach`·`impact --format language-traversal`의 `--persistence-facts`는 persistence 문서가 호출 줄에 그 저장소의 relation을
  귀속한 상속 Spring Data 저장소 호출만 `unresolvedCalls`에서 뺀다. 같은 줄에서 같은 테이블을 쓰는 다른 문장과는 구분하지 않고,
  저장소 AOP advice처럼 프레임워크가 끼워 넣는 프로젝트 코드는 모델링하지 않는다.
- `snapshot merge`는 구성원 class root를 다시 인덱싱하지만 보존 근거는 구성원별 결과를 합친다. 한 모듈의 keep rule·manifest가
  다른 모듈 선언을 보존하는 관계는 다시 평가하지 않으며 `aggregate-retention:`으로 알린다. 도달성에 달린 근거(범위가 열린 private
  인라인 상수, private member 보고의 외부 진입 member)만 합친 그래프에서 다시 넓힌다. processor 관측과 compiler-evidence
  witness가 있는 구성원은 아직 합치지 않는다. 생성 출처(`generationEvidence`)가 있는 구성원도 선언 0개인 capture를 포함해
  거부하므로, 생성 분류·관측 요약은 원래 모듈 snapshot에서 각각 확인해야 한다.
- package/module architecture는 JVM 이름과 입력 root를 기준으로 하며 Gradle dependency resolution model 자체는 아니다.
- Java와 Kotlin bytecode를 함께 읽지만 reflection configuration, runtime class loading과 외부 서비스 설정은 별도 입력이다.

`query`는 class root와 source에서 실제로 측정된 항목만 `limitations`에 싣고, 알릴 측정값이 없으면 빈
배열을 반환한다. `dead`와 그 machine report는 삭제 판단에 쓰이는 경로이므로 reflection·동적 등록·인라인
상수처럼 입력만으로 부재를 증명할 수 없는 보수적 한계를 항상 함께 싣는다.

## 런타임 관측 범위

그래프 JSON의 `externalCalls`는 앱 정점 밖 메서드 호출을 별도로 보존한다. 외부 선언을 앱의 dead 후보로
추가하지 않으며 호출자·대상 JVM identity·호출 종류·같은 메서드 내 invoke 명령 ordinal·위치를 기록한다. invokedynamic의 bootstrap과 method handle 대상도 구분해 기록한다.
`resolvedTargets`는 제공된 사실으로 연결한 프로젝트 대상이며 빈 배열은 대상 부재의 증명이 아니다.

선택 `externalCalls.declaration`은 `target` JVM identity, `scope`(`project`/`external`),
`ownerChain`(operand owner부터 첫 선언까지)을 별도로 싣는다. 필드가 없으면 **미확정**이며 선언 부재가 아니다.
class 경로는 단일한 superclass 사슬과 모든 sibling 종류가 알려진 virtual/static 및 직접 superclass-special 호출만
확인한다. 첫 외부 선언이 더 먼 프로젝트 선언을 가리면 외부 선언에서 멈춘다. abstract 선언도 선언으로
확인할 수 있지만 실행 body나 dispatch 후보라는 뜻은 아니다. final 선언은 override 후보를 추가하지 않는다.
`kind=interface`는 알려진 interface header의 완전한 직접 method 목록에서 정확한 name+descriptor가
하나이며 public·non-static인 경우에만 같은 owner의 선언을 확인한다. `ownerChain`은 반드시 한 원소다.
별도 proof 필드 없이 부모 `kind`가 class 사슬과 직접 interface 근거를 구분하며 길이만으로 추정하지 않는다.
프로젝트 직접 operand는 기존 내부 BYTECODE CALL로 남고 externalCalls를 추가하지 않는다.
알 수 없는 조상은 직접 선언의 증명을 막지 않지만, 직접 선언이 없으면 inherited/default/abstract 선택과
Object fallback은 미확정이다. interface-owned static·special도 지원하지 않는다.
그 밖에 누락·종류 미상·다중 class 부모·cycle, constructor, signature-polymorphic,
기타 special 형태와 256개 초과 사슬은 추측하지 않는다. 접근 권한과 static 호환성을 확인하며 다른 package의
protected virtual 호출은 caller 상속과 receiver owner 제약을 함께 증명한다. private nestmate는 같은 owner가
아니면 지원하지 않는다. class 가시성·module export의 접근 사실은 보존되지 않아 전체 JVM linkage나
실행 성공을 증명하지 않는다. CHA 후보 목록에서 선언을 골라내거나 원래 operand·ordinal·호출 수를 바꾸지 않는다.
이 근거는 현재 dependency header 조립 뒤 다시 계산하고 raw class cache에는 저장하지 않는다. 외부 선언은
앱 정점·dead 후보나 새로운 usage 간선을 만들지 않는다. source-call 소비자는 `project` 선언만 선택한 뒤
독립적으로 확인한 Kotlin default-bridge 근거를 적용해야 한다. 이 제한된 관계는 PSI와의 동등성을 주장하지 않는다.

`query`는 ClassLoader 로딩, reflection 생성자, ServiceLoader, 프로젝트 상위 타입에 대한 미해결 외부
virtual 호출, 해석된 프로젝트 밖 runtime 대상, 값 분석 한도, 인라인 상수 사용처 손실을 실제 입력 개수로 알린다.
notFound 응답에도 동일하게 포함한다. 이 관측은 아직 연결하지 못한 관계를 드러내는 것이며 실제 실행 횟수가 아니다.
상수 field도 `INLINE_CONSTANT`로 보존하지만 원래 호출자 간선을 복원했다는 뜻은 아니다.

`dead`의 `runtime-observed` confidence는 사용자가 제공한 class-list/JaCoCo·Kover XML에서 그 class가 관측됐다는
사실만 뜻한다. 커버리지를 수집하거나 실행하지 않고 class 단위로만 판정하며, 실제 실행 횟수·호출 경로·method
단위 실행이나 특정 테스트와의 대응을 증명하지 않는다. finding·strict 판정·종료 코드·baseline을 바꾸지 않는다.

외부 virtual/interface 호출은 전달된 classpath header와 프로젝트 상속 관계로 가능한 구현을 연결한다.
이는 실제 receiver를 증명하는 points-to 분석이 아니므로 여러 구현과 상속 메서드를 보수적으로 연결할 수 있다.
`externalCalls.resolution`과 간선 `origin`은 미해결 호출, 후보 dispatch, runtime 모델을 구분한다.

`META-INF/services`는 class root의 디렉터리/JAR 및 CLI `--service-resources`에서 읽는다. 등록된 프로젝트
provider는 `SERVICE_PROVIDER` 근거로 보존하고 알려진 `ServiceLoader` 요청에 연결한다. 파일·줄은 입력별
상대 위치로 기록하며 provider 코드를 실행하지 않는다. Gradle plugin은 해당 variant의 Java resource 원천
디렉터리를 전달한다. 병합된 최종 resource가 아니므로 overlay·패키징 제외에 따라 과보존할 수 있다.
JPMS `module-info`의 `provides`와 동적 provider 등록은 지원하지 않는다.

DI 어노테이션 보존은 지원되는 어노테이션을 진입점으로 삼는 보수적 모델이다. Dagger/Hilt binding 선택이나
실제 객체 수명·주입 경로를 증명하지 않는다. 직렬화(`@Expose`, `@TypeConverter` 등)와 runtime 진입(JUnit `@Test`,
Retrofit 등) annotation도 같다. 이 annotation이 보존한 owner와 그 모든 직접 member는 root이므로 `@Inject` 생성자만
있고 어떤 component도 요청하지 않는 class, 쓰이지 않는 `@Expose` DTO, 등록되지 않은 `@TypeConverter` class와 그
callee, 쓰이지 않는 `@Component` 같은 owner도 보고하지 않는다. `dead`의 모든 형식은 이를 `FRAMEWORK_ANNOTATION_OWNERS`
한계로 알린다. JUnit 생명주기·rule·parameter annotation은 owner 없이 그 member만 root로 만든다. 같은 이유로 `const val`
등 compile-time constant의 owner도 사용처가 bytecode에서 사라지므로 보존하고 `INLINE_CONSTANT_REFERENCES`로 알린다.
`private` 상수는 같은 nest(Kotlin 파일 facade는 같은 파일) 밖에서 값으로 가져갈 수 없으므로 그 범위의 class가 도달할 때만 보존한다.
그 class가 값을 실제로 가져갔는지는 알 수 없어, 읽는 곳이 없는 중첩 class도 바깥 class가 도달하면 함께 보존된다. 범위를 class 파일에서
확정하지 못하면 다른 상수처럼 늘 보존한다. `serialVersionUID`도 이름이 아니라 가시성으로 가른다. `private`이면 위 규칙을 따르고, `public`·
`protected`·package 접근이면 다른 class가 값으로 읽어도 흔적이 없으므로 owner를 늘 보존한다.
launcher 진입점은 `public static void main(String[])`(compiler가 만든 synthetic 메서드 포함)와, 그 연결 메서드나 compiler가 만든 suspend
어댑터가 부르는 Kotlin `main` 본문만 root다. 한 파일에 둘 이상의 `main`이 있으면 연결 메서드가 고르지 않은 것과 다른 서명의 `main`은
보고에서 빼되 root가 아니다. Java 25의 instance `main`·무인자 `main`은 launcher가 시작하더라도 인식하지 않으므로 keep rule로 보존한다.
개별 판정은 `dead --explain`의 `DEPENDENCY_INJECTION`·`SERIALIZATION`·`RUNTIME_ENTRY_POINT`·`INLINE_CONSTANT` 근거로
확인한다.

외부 dispatch 후보 간선은 도달성에 사용하지만 호출자의 선언 의존성을 뜻하지 않으므로 패키지 순환·레이어 규칙·
결합도에서는 제외한다. bytecode·metadata·값 기반 runtime 참조는 해당 구조 질의에 유지한다.

서비스 registry의 유효한 이름 파일은 잘못된 provider·인코딩·크기 초과 시 부분 결과 대신 실패한다.
서비스 이름이 될 수 없는 백업·편집기 파일은 건너뛴다. 입력 ordinal은 같은 입력 순서에서 결정적이며 순서를
바꾸면 위치가 달라질 수 있다. baseline 지문은 이 위치에 의존하지 않는다. dependency classpath는 header 전용이며
그 안의 registry를 읽으려면 CLI `--service-resources`에도 해당 JAR을 전달해야 한다. 외부 provider의 구현 본문은
프로젝트 class root에 포함되지 않는 한 분석하지 않는다.

간선 identity는 `(source, target, kind, origin)`이다. 같은 쌍에 bytecode와 모델 근거가 함께 있으면 별도 간선으로
보존하고 weight는 각 출처 안에서만 합친다. 출처 없는 기존 JSON 간선은 `bytecode`를 뜻한다. `resolvedTargets`와
`projectCandidates`는 실행 대상의 확정이 아니며 query의 `dispatch-candidates`가 이런 호출 개수도 함께 알린다.

## 선언 의존성 분석

`dependencies`는 전달한 class root의 JVM descriptor·Signature·annotation·명령 참조와 Kotlin metadata의
타입·가시성·inline 본문을 사용한다. descriptor에서 지워진 generic type 인자도 Signature에 남으면 복원한다.
reflection 문자열, runtime class loading, SOURCE-retention annotation, resource 기반 사용과 processor별
생성물 귀속은 완전하게 해석하지 않으므로 unused finding이 dependency 삭제 승인이 아니다. 제공된 생성 class의
참조는 읽지만, compiler snapshot의 processor 출력 근거가 dependency unused 판정을 바꾸지는 않는다.
test root를 주지 않으면 test scope는 판정하지 않지만, main scope dependency가 test에서만 쓰이면 unused로
보일 수 있다. 동명 class가 여러 component 또는 프로젝트 출력에 겹치면 소유자를 추측하지 않는다.
metadata·typealias 소유자·internal 공개 경로·Java module API 등을 복원하지 못하면 부재에 근거한 unused와
scope 축소를 보류한다. processor·runtime-only scope와 class가 없는 artifact는 판정하지 않고 개수·한계를 알린다.
artifact는 project-relative 경로를 그대로, 절대경로는 파일 이름만 출력한다. baseline과 기한 있는 suppress는
0.13.0부터 제공하며, `dead`의 runtime-observed confidence와는 별개다. 지원 scope·ABI 기준·억제 계약은
[선언 의존성 분석](DEPENDENCIES.md)을 따른다.

## 라이브러리 runtime 모델

JDK API 모델은 owner·이름·descriptor·static 여부를 확인하고 해당 호출이 있을 때만 적용한다. 호출이 없는
모델은 보존 root를 만들지 않는다. 지원 모델은 `RuntimeLibraryModels`에 모으며 외부 호출 JSON의 `model`은
대응하는 모델 ID, `resolution`과 `resolvedTargets`는 실제 대상 해석 결과다. 모델 ID만으로 해석 완료를 뜻하지 않는다.

`Class.getMethod/getDeclaredMethod`와 `Method.invoke`는 알려진 이름·인자 개수의 프로젝트 method 후보를 연결한다.
같은 개수의 overload는 보수적으로 포함하며 선언 밖의 override·실제 receiver까지 완전하게 구분하지 않는다.
`Class.getField/getDeclaredField`의 이름을 `Field.get/set` 및 primitive 변형까지 전달한다. public lookup은 상속된
선언을 찾되 일치하는 선언에서 멈춰 숨겨진 부모 field를 섞지 않는다. 입력 class의 public 선언·interface·superclass 순서로 찾고 declared lookup은 해당 owner만 검색한다. dependency header의 상속 경로도 따르지만 그 header의 field 선언·숨김은 수입하지 않으므로 경계 밖에서는 조상 후보를 보수적으로 포함할 수 있다. 알려지지 않은 이름은 method/field별 호출 개수로 알린다.
프로젝트 static helper와 정확히 선택되는 private/final instance helper의 String/Class 반환값은 제한적으로 추적하지만 외부 선언의 구현·reflection 메서드 반환값·
field 값의 일반적 흐름은 여전히 미해결일 수 있다.

static field는 실제 `PUTSTATIC`과 알려진 `Field.set`의 stack 값에서 String/Class 후보를 수집한다. 직접 `GETSTATIC`과
`Field.get`은 같은 field lookup을 사용한다. mutable 필드도 대상으로 하며 선언된 타입만으로 값을 만들지 않는다.
대입 명령이 없는 static String 상수는 classfile `ConstantValue` 속성을 읽으며 같은 4096자 한도를 적용한다.
별도 helper의 write·여러 write·분기 후보를 합치되, 실행 순서나 마지막 write를 단정하지 않는 may-write 분석이다.
알려진 후보의 `runtimeModel` 간선을 생성해도 초기화 전 기본값, initializer 순환/재진입, unknown 대입, 공개 field나
외부로 전달한 reflection handle의 변경 가능성이 남는다. 따라서 field에서 유래한 class 로딩·생성 호출은 후보가 있어도
`reflection-strings`·`reflective-construction` 등의 미해결 개수를 유지한다. 이는 final field에도 적용하는 보수적 한계이며 완전한 값 해석을 뜻하지 않는다.
알려진 필드에 대한 알려진 reflective write는 후보에 포함하지만, unknown lookup·외부/JNI/MethodHandle write의 값,
인자를 따라가는 void helper write와 instance field/heap 상태는 복원하지 않는다. 문자열 원문은 보고서에 추가하지 않는다.
순환 read는 unknown으로 끊고 그 결과에 의존한 field/helper 요약은 다른 read를 위해 캐시하지 않는다.
field의 String/Class 후보를 각각 16개·깊이 8·writer 분석 128회·누적 frame slot 1,000,000개로 runtime 메서드별로 제한한다.
직접 writer를 한 번 인덱싱해 무관한 field의 쓰기는 예산을 소비하지 않는다. 알려진 reflective setter는 실제 조회 대상이
정해질 때까지 후보 writer로 분석한다. 이름이 literal에 한정되면 다른 field의 setter를 제외하며, field/문자열 계산에서
이름이 올 수 있으면 후보를 유지한다. 호출·반환·선택한 write의 입력을 역방향으로 조사해 소비되지 않는 field 값은
해석하지 않는다. `Object`에 담긴 String/Class도 소비 경로가 있으면 분석한다. 이 의존 수집은 명령당 producer 64개와
method당 의존 간선 100,000개로 제한하며 불완전하면 기존 전체 값 분석으로 되돌아가 후보를 임의로 버리지 않는다.
개별 메서드 예산은 위와 같으며 field writer의 helper들은 별도의 반환값 예산
(깊이 8·문맥 128·frame slot 1,000,000)을 공유한다. 호출자에서 직접 분석하는 helper 예산과는 독립적이다.
write 값에 영향을 준 한도는 부분 요약을 버리고 `runtime-analysis-limits`를 남긴다. 후보 집합이 한도를 넘은 상태는
합류 때 다시 알려진 후보로 되돌아가지 않게 해 반복문 분석이 수렴하도록 한다.
실제 javac/Kotlin 테스트는 상속/숨김·여러/unknown write·reflective get/set·외부 handle escape·초기화 재진입·한도 초과와
unused control을 확인한다. `reflective_field` 실행 표본의 mutable 초기화는 바꾸지 않았으며 JVM 실행과 역방향 impact의
`main → Target 생성자 → Used` 경로를 함께 확인한다. 이는 임의 런타임 경로의 완전성 증거는 아니다.

이는 NullAway의 라이브러리 모델 분리와 GraalVM의 조건부 metadata 설계를 참고한 호출별 모델이다. GraalVM
`typeReached` JSON을 Android에 그대로 import하거나 JVM agent의 관측 부재를 미사용 증거로 취급하지 않는다.
지원되지 않은 호출의 반환값은 unknown으로 유지한다. helper 인자에는 변경 가능한 객체 상태를 전달하지 않으며
문자열·Class·정수와 불변인 배열 길이만 사용한다. callee가 객체나 field를 변경하지 않는다고 가정하지 않는다.

이름은 알려졌지만 public/declared 검색 조건 등에 맞는 프로젝트 member가 없으면 `runtime-member-lookup`으로
별도 계량한다. 외부 class 대상과 조회 조건 불일치를 같은 범주로 단정하지 않는다.

### Kotlin 기본 인자 source association

`GraphNode.kotlinDefaultBridge`와 graph JSON의 같은 이름 필드는 raw JVM `CALL`과 별도인 선택적 근거다.
공식 Kotlin metadata에 기본 인자가 있는 함수의 정확한 JVM signature/value parameter 수와 동일 owner의
static synthetic bridge descriptor, 실제 원본 호출이 모두 일치할 때만 `kotlinMetadataAndBytecode`로 기록한다.
dispatch/extension/context receiver와 continuation은 value parameter mask 수에 포함하지 않는다.
Kotlin 2.4.20의 실제 context parameter 및 value-class 맹글링 fixture도 같은 exact signature 계약으로 검증한다. default expression이 호출하는 다른
함수/overload를 포함한 모든 실제 `CALL`은 보존하며, 도달성이나 외부 호출 개수를 다시 정의하지 않는다.
null/필드 누락은 미확정이다. 이름만 같은 사용자 함수는 연결하지 않는다. 생성자 default overload,
다른 owner로 이동한 legacy interface `DefaultImpls`/multifile facade, 변형되거나 모호한 lowering 등은
이 연관으로 추측하지 않는다. source-level 소비자는 미확정을 성공한 빈 결과로 바꾸면 안 된다.
선택적 snapshot side table은 v1/v2에 동일하게 적용되며 오래된 snapshot의 누락은 null로 읽는다.
ClassFacts cache binary v8은 재사용하지 않고 v9로 재파싱한다.
그래프 선택/가지치기 또는 origin 제외로 원본 정점이나 BYTECODE CALL 근거가 사라지면 연관도 null로
정규화한다. 원본 그래프의 사실과 raw CALL은 변경하지 않는다.

### Direct compiler-source observations

Opt-in saved query/impact source reports expose only admitted direct compiler selections. They do not cover source transitivity,
unobserved syntax, local/lambda/ambiguous mappings, external targets/consumers, unbuilt variants or dynamic execution. A missing
exact bytecode CALL is a correlation fact, not an inline/erased/unused classification. Querying a class does not expand its members.
Captured root/producer/import omissions remain global historical gaps after narrowing; a smaller view cannot improve capture
coverage or restore removed rows. Source page counts and graph traversal/path truncation are independent. Saved snapshot identity
hashes are neither producer authentication nor current-build freshness. `verify-snapshot` remains a separate explicit check.

## Captured Android layout impact (0.25.0 preparation)

[Layout impact](ANDROID-RESOURCE-IMPACT.md) uses exact captured paths, admitted non-final R.layout fields
and recorded literal reverse includes. The demonstrated application fixture is AGP8.7.3/Gradle8.10.2/KGP2.0.21,
JDK17/SDK35. Other Android snapshot compatibility results do not establish this resource mapping path.
Coverage stays partial: dynamic/external includes may hide parents; final/inlined IDs, custom views,
navigation, data/view binding, overlay/device winners and runtime inflation are unmeasured.
Trusted quiescent build capture is required. Descriptor-relative no-follow observations do not provide
atomic snapshots or hostile-filesystem time bounds. Unsupported/oversized capture remains unavailable,
not successful empty selection. Legacy missing channels cannot borrow another revision's binding.
Resource-bearing snapshots, including captured-empty channels, cannot be aggregated. Keep per-module
scope/namespace/output ownership and use matching CLI/plugin/library versions with recompiled JVM clients.
