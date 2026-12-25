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
        return expandReached(graph, RuntimeRetentionExpansion.expand(graph, ExternalBridgeRetention.expand(graph, evidence)), includePrivateMembers)
    }

    /**
     * 이미 정해진 보존 근거에서 도달성에 달린 근거를 더 생기지 않을 때까지 넓힌다. 더할 것이 없으면 [evidence]를 그대로 반환한다.
     *
     * 범위가 정해진 인라인 상수([InlineConstantRetention])와 private 보고의 외부 진입 member([PrivateMemberRetention])는 어떤
     * class가 도달했는지에 따라 달라진다. 그래서 근거를 계산한 그래프와 다른 그래프(모듈별 capture를 합쳐 다시 인덱싱한 그래프)에서
     * 그대로 쓰면, 새로 생긴 모듈 간 간선으로 도달한 class의 상수 owner가 빠진다. 그런 호출자가 합친 그래프에서 다시 부른다.
     *
     * @param evidence 시작점이 되는 보존 근거. keep rule·manifest 같은 입력 근거는 다시 평가하지 않는다
     * @param includePrivateMembers private member 보고를 켠 capture인지. 켰을 때만 외부 진입 member를 넓힌다
     */
    public fun expandReached(
        graph: CodeGraph,
        evidence: List<RetentionEvidence>,
        includePrivateMembers: Boolean,
    ): List<RetentionEvidence> {
        var retained = evidence
        while (true) {
            if (includePrivateMembers) retained = PrivateMemberRetention.expand(graph, retained)
            // 도달한 class에 달린 상수 근거라 다른 근거가 모두 정해진 뒤 판단한다. 새 owner가 생기면 외부 진입 member도 다시 넓힌다.
            val scoped = InlineConstantRetention.expandScoped(graph, retained)
            if (!includePrivateMembers || scoped.size == retained.size) return scoped
            retained = scoped
        }
    }
}
