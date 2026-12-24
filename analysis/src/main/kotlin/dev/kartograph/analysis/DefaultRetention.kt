package dev.kartograph.analysis

import dev.kartograph.core.ClassHierarchy
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.KeepRule
import dev.kartograph.core.RetentionEvidence

/** CLI와 Gradle plugin이 같은 보존 판정을 사용하도록 기본 정책을 한곳에서 조립한다. */
public object DefaultRetention {
    /** 입력 adapter가 찾은 근거에 keep·annotation·runtime 보존 정책을 더해 완성된 root를 반환한다. */
    public fun find(
        graph: CodeGraph,
        inputEvidence: Iterable<RetentionEvidence>,
        keepRules: Iterable<KeepRule>,
        classHierarchy: ClassHierarchy = ClassHierarchy.EMPTY,
        includePrivateMembers: Boolean = false,
    ): List<RetentionEvidence> = find(graph, inputEvidence, keepRules, classHierarchy, includePrivateMembers, false)

    public fun find(
        graph: CodeGraph,
        inputEvidence: Iterable<RetentionEvidence>,
        keepRules: Iterable<KeepRule>,
        classHierarchy: ClassHierarchy = ClassHierarchy.EMPTY,
        includePrivateMembers: Boolean = false,
        lenientKeepRules: Boolean,
    ): List<RetentionEvidence> {
        val evidence = buildList {
            addAll(inputEvidence)
            addAll(graph.serviceProviders.map { provider ->
                RetentionEvidence(provider.provider, dev.kartograph.core.RetentionReason.SERVICE_PROVIDER, provider.location)
            })
            addAll(KeepRuleRetention.find(graph, keepRules, classHierarchy, lenientKeepRules))
            addAll(KeepAnnotationRetention.find(graph))
            addAll(FrameworkAnnotationRetention.find(graph, classHierarchy))
            addAll(GeneratedSiblingRetention.find(graph))
            addAll(AndroidEntryPointRetention.find(graph, classHierarchy))
            addAll(JvmEntryPoint.find(graph))
            addAll(InlineConstantRetention.find(graph))
        }
        var retained = RuntimeRetentionExpansion.expand(graph, ExternalBridgeRetention.expand(graph, evidence))
        while (true) {
            if (includePrivateMembers) retained = PrivateMemberRetention.expand(graph, retained)
            // 도달한 class에 달린 상수 근거라 다른 근거가 모두 정해진 뒤 판단한다. 새 owner가 생기면 외부 진입 member도 다시 넓힌다.
            val scoped = InlineConstantRetention.expandScoped(graph, retained)
            if (!includePrivateMembers || scoped.size == retained.size) return scoped
            retained = scoped
        }
    }
}
