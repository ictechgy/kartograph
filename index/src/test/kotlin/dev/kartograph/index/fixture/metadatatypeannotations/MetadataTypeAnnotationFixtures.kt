package dev.kartograph.index.fixture.metadatatypeannotations

import kotlin.reflect.KClass

/** 함수 매개변수 타입에만 쓰는 타입 어노테이션이다. 이 build의 kotlinc 설정에서는 Kotlin metadata에만 남는다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnParameter

/** 함수 반환 타입에만 쓰는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnReturn

/** extension receiver 타입에만 쓰는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnReceiver

/** vararg 원소 타입에만 쓰는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnVararg

/** 매개변수 타입의 타입 인자에만 쓰는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnTypeArgument

/** 함수 타입 매개변수의 상한에만 쓰는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnBound

/** inner class 타입을 감싼 바깥 class 타입의 타입 인자에만 쓰는 타입 어노테이션이다. metadata는 `KmType.outerType`에 적는다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnOuterTypeArgument

/** 상위 타입의 타입 인자에만 쓰는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnSupertypeArgument

/** 생성자 매개변수(같은 이름 property의 타입이기도 하다)에만 쓰는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnConstructorParameter

/** property 타입에만 쓰는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnPropertyType

/** 직접 작성한 setter 매개변수 타입에만 쓰는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnSetterParameter

/** typealias 선언에만 쓰고, 그 typealias를 쓰는 자리의 펼친 타입에 남는 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class InAlias

/**
 * 타입 인자를 버리는 typealias를 쓴 자리의 타입 인자에만 쓰는 타입 어노테이션이다. 펼친 타입(`String`)에는 없고 metadata의 약어
 * (`abbreviatedType`) 타입 인자에만 남는다.
 */
@Target(AnnotationTarget.TYPE)
internal annotation class OnAbbreviationOnly

/** 아무도 쓰지 않는 typealias 선언에만 쓰는 타입 어노테이션이다. 보고돼야 한다. */
@Target(AnnotationTarget.TYPE)
internal annotation class InUnusedAlias

/** 호출되지 않는 함수의 매개변수 타입에만 쓰는 타입 어노테이션이다. 보고돼야 한다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnUnusedFunction

/** 도달하지 않는 class의 함수에만 쓰는 타입 어노테이션이다. 보고돼야 한다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnUnreachedClass

/** 함수 본문의 지역 변수 타입에만 쓰는 타입 어노테이션이다. kotlinc가 어디에도 남기지 않아 계속 보고된다. */
@Target(AnnotationTarget.TYPE)
internal annotation class OnLocalVariable

/** 어디에도 쓰지 않는 타입 어노테이션이다. 보고돼야 한다. */
@Target(AnnotationTarget.TYPE)
internal annotation class NeverUsed

/** 함수 선언과 그 매개변수 타입에 함께 쓰는 어노테이션이다. class 파일의 선언 어노테이션 간선이 있어 metadata 간선을 겹쳐 내지 않는다. */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.TYPE)
internal annotation class OnFunctionAndType

/** 값으로 class·enum·중첩 어노테이션·class 배열을 가진 타입 어노테이션이다. */
@Target(AnnotationTarget.TYPE)
internal annotation class WithValues(
    val type: KClass<*>, val mode: ValueMode, val nested: NestedValue, val types: Array<KClass<*>>, val arrayType: KClass<*>,
)

/** [WithValues]의 값으로만 쓰는 중첩 어노테이션이다. */
internal annotation class NestedValue(val type: KClass<*>)

/** [WithValues]의 enum 값으로만 쓰는 enum이다. */
internal enum class ValueMode { FIRST }

/** [WithValues]의 class 값으로만 쓰는 class다. */
internal class ValueOnly

/** [NestedValue]의 class 값으로만 쓰는 class다. */
internal class NestedValueOnly

/** [WithValues]의 class 배열 값으로만 쓰는 class다. */
internal class ArrayValueOnly

/** [WithValues]의 배열 class 값(`Array<ArrayTypeValueOnly>::class`, metadata의 `ArrayKClassValue`)으로만 쓰는 class다. */
internal class ArrayTypeValueOnly

/** 중첩 어노테이션 class를 가진 바깥 class다. metadata는 중첩 class 이름을 `Container.Inner`로 적는다. */
internal class Container {
    /** 중첩 class인 타입 어노테이션이다. */
    @Target(AnnotationTarget.TYPE)
    annotation class Inner
}

/** inner class를 가진 generic class다. */
internal class Generic<T> {
    /** 바깥 class의 타입 인자를 물려받는 inner class다. */
    inner class Inner
}

/** 선언에 타입 어노테이션을 붙인 함수 타입 별칭이다. */
internal typealias Callback = @InAlias (Int) -> Unit

/** 타입 인자를 쓰지 않는 별칭이다. */
internal typealias Ignoring<T> = String

/** 아무도 쓰지 않는 함수 타입 별칭이다. */
internal typealias UnusedCallback = @InUnusedAlias (Int) -> Unit

/** 타입 인자를 받는 상위 interface다. */
internal interface Box<T>

/** 상위 타입 인자에 타입 어노테이션을 둔 class다. */
internal class Boxed : Box<@OnSupertypeArgument String>

/** 선언 위치마다 metadata 전용 타입 어노테이션을 둔 도달 가능한 owner다. */
internal class MetadataTypeHolder(val size: @OnConstructorParameter Int) {
    /** property 타입 어노테이션을 둔 property다. */
    var label: @OnPropertyType String = ""

    /** setter 매개변수 타입에만 어노테이션을 둔 property다. */
    var tagged: String = ""
        set(value: @OnSetterParameter String) {
            field = value
        }

    /** 상한·매개변수·vararg 원소·타입 인자·반환 타입에 어노테이션을 둔다. */
    fun <T : @OnBound Any> describe(value: @OnParameter String, vararg counts: @OnVararg Int, names: List<@OnTypeArgument String>): @OnReturn String =
        value + counts.size + names.size

    /** receiver 타입에 어노테이션을 둔 extension 함수다. */
    fun @OnReceiver String.twice(): String = this + this

    /** [twice]를 부른다. */
    fun callTwice(): String = "a".twice()

    /**
     * typealias(두 번)와 compiler가 metadata에 어노테이션으로 적는 함수 타입 문법(이름 있는 매개변수, receiver)을 쓴다.
     */
    fun register(callback: Callback, again: Callback, named: (count: Int) -> Unit, scoped: String.() -> Unit) {
        callback(1)
        again(1)
        named(2)
        "c".scoped()
    }

    /** 중첩 class인 타입 어노테이션을 쓴다. */
    fun nested(value: @Container.Inner Int): Int = value

    /** 바깥 class 타입의 타입 인자에 어노테이션을 둔 inner class 타입을 쓴다. */
    fun outer(value: Generic<@OnOuterTypeArgument String>.Inner): Int = value.hashCode()

    /** 값을 가진 타입 어노테이션을 쓴다. `Int::class`는 metadata에 `kotlin/Int`로 적힌다. */
    fun valued(
        value: @WithValues(ValueOnly::class, ValueMode.FIRST, NestedValue(NestedValueOnly::class), [ArrayValueOnly::class, Int::class],
            Array<ArrayTypeValueOnly>::class) String,
    ): String = value

    /** 타입 인자를 버리는 별칭의 타입 인자에 어노테이션을 둔다. */
    fun abbreviated(value: Ignoring<@OnAbbreviationOnly Int>): String = value

    /** 선언 어노테이션과 매개변수 타입 어노테이션으로 같은 class를 쓴다. */
    @OnFunctionAndType
    fun both(value: @OnFunctionAndType Int): Int = value

    /** 호출하지 않는 함수다. */
    fun unused(value: @OnUnusedFunction String): String = value

    /** 본문 지역 변수 타입에만 어노테이션을 둔다. */
    fun body(value: Any): Int {
        val text: @OnLocalVariable String = value as String
        return text.length
    }
}

/** 아무도 만들지 않는 class다. */
internal class UnreachedTypeHolder {
    /** 도달하지 않는 class의 함수다. */
    fun take(value: @OnUnreachedClass Int): Int = value
}

/** [MetadataTypeHolder.unused]를 뺀 모든 선언을 쓰는 진입점이다. */
internal fun useMetadataTypeAnnotations(holder: MetadataTypeHolder): Int {
    holder.label = holder.label + holder.describe<Any>("v", 1, names = listOf("n"))
    holder.register({}, {}, {}, {})
    holder.tagged = "t"
    return holder.size + holder.callTwice().length + holder.nested(1) + holder.outer(Generic<String>().Inner()) + holder.valued("w").length + holder.abbreviated("x").length + holder.both(2) + holder.body("b") +
        Boxed().hashCode()
}
