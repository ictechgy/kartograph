package dev.kartograph.index

import java.util.Collections
import java.util.IdentityHashMap
import org.objectweb.asm.ConstantDynamic
import org.objectweb.asm.Handle
import org.objectweb.asm.Type

/**
 * `ldc`와 bootstrap 인자의 상수가 해석될 때 함께 쓰이는 타입과 메서드다.
 *
 * 동적 상수(`CONSTANT_Dynamic`)를 읽으면 JVM이 그 부트스트랩 메서드를 실제로 부르고, 인자에는 다시 method handle과 동적 상수가 올 수
 * 있다. 여러 인자가 같은 동적 상수를 나눠 쓰면 경로 수가 지수로 늘므로 상수 객체마다 한 번만 펼친다. ASM은 상수 풀 항목 하나를 객체
 * 하나로 읽고, `equals`는 인자까지 재귀로 비교하므로 동일성은 참조로 본다.
 */
internal class ConstantReferences(constants: Iterable<Any?>) {
    /** class·method type 상수와 동적 상수 결과의 descriptor다. */
    val descriptors: Set<String>

    /** 상수로 전달된 method handle이다. 직접 준 것과 동적 상수의 인자로 준 것을 모두 담는다. */
    val handles: Set<Handle>

    /** 동적 상수를 만들려고 JVM이 부르는 부트스트랩 메서드다. */
    val bootstraps: Set<Handle>

    init {
        val descriptors = linkedSetOf<String>()
        val handles = linkedSetOf<Handle>()
        val bootstraps = linkedSetOf<Handle>()
        val visited = Collections.newSetFromMap(IdentityHashMap<ConstantDynamic, Boolean>())
        val pending = ArrayDeque<Any?>().apply { addAll(constants) }
        while (pending.isNotEmpty()) when (val constant = pending.removeFirst()) {
            is Type -> descriptors += constant.descriptor
            is Handle -> handles += constant
            is ConstantDynamic -> if (visited.add(constant)) {
                descriptors += constant.descriptor
                bootstraps += constant.bootstrapMethod
                repeat(constant.bootstrapMethodArgumentCount) { pending.addLast(constant.getBootstrapMethodArgument(it)) }
            }
        }
        this.descriptors = descriptors
        this.handles = handles
        this.bootstraps = bootstraps
    }
}

/** `ldc`로 읽을 때 메서드를 가리키거나 부르는 상수인지다. 이런 명령은 호출 명령처럼 호출 순번 하나를 쓴다. */
internal fun Any?.isInvokingConstant(): Boolean = this is Handle || this is ConstantDynamic
