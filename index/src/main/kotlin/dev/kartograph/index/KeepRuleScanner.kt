package dev.kartograph.index

import dev.kartograph.core.KeepDeclarationKind
import dev.kartograph.core.KeepMemberCondition
import dev.kartograph.core.KeepMemberKind
import dev.kartograph.core.KeepRule
import dev.kartograph.core.JvmModifier
import dev.kartograph.core.SourceLocation
import dev.kartograph.core.Visibility
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** ProGuard/R8 파일에서 class keep specification과 파일·줄 근거를 읽는다. */
public class KeepRuleScanner @JvmOverloads constructor(
    private val projectRoot: Path,
    private val retainClassMembers: Boolean = false,
    private val lenient: Boolean = false,
) {
    /** 재귀 include까지 실제 읽은 입력이다. 빈 규칙 파일도 내용 신선도에 포함한다. */
    public val inputFiles: Set<Path> get() = observedFiles.toSet()
    private val observedFiles = linkedSetOf<Path>()
    /** 모든 독립 규칙의 오류를 수집하며 lenient에서도 누락을 보존한다. */
    public val diagnostics: List<String> get() = observedDiagnostics.toList()
    private val observedDiagnostics = mutableListOf<String>()
    /** 한 스캔에서 노출 경로가 가리키는 실제 파일이다. 규칙은 위치로 구분하므로 두 파일이 한 경로를 나눠 쓰면 안 된다. */
    private val displayPaths = mutableMapOf<String, Path>()

    /**
     * 검증 구간 안에서 [scan]과 같은 입력을 다시 읽어 그래프에 적용할 규칙을 만든다.
     *
     * 첫 스캔은 include까지 포함한 지문 대상을 찾는 데 쓴다. 그 규칙을 그대로 적용하면 첫 스캔과 첫 지문 사이의 편집이
     * 새 지문과 옛 규칙으로 섞인다. 읽은 파일 목록이 달라지면 지문에 없는 파일을 적용한 것이므로 실패한다.
     */
    public fun rescan(ruleFiles: Iterable<Path>): List<KeepRule> {
        val fingerprinted = inputFiles
        val rules = scan(ruleFiles)
        if (inputFiles != fingerprinted) {
            throw KeepRuleScanningException("keep rule includes changed during verified capture; retry the snapshot")
        }
        return rules
    }

    /** 모든 파일을 입력 순서로 읽되 불완전하게 해석할 keep 문법에서는 실패한다. */
    public fun scan(ruleFiles: Iterable<Path>): List<KeepRule> {
        observedFiles.clear()
        observedDiagnostics.clear()
        displayPaths.clear()
        val realProjectRoot = resolveProjectRoot()
        val visited = mutableSetOf<Path>()
        val rules = buildList {
            ruleFiles.forEach { ruleFile ->
                val realRuleFile = resolveTopLevelRule(ruleFile)
                val scope = if (realRuleFile.startsWith(realProjectRoot)) {
                    RuleScope(realProjectRoot, external = false)
                } else {
                    RuleScope(requireNotNull(realRuleFile.parent), external = true)
                }
                addAll(scanFile(realRuleFile, scope, visited, mutableSetOf()))
            }
        }
        if (!lenient && observedDiagnostics.isNotEmpty()) {
            throw KeepRuleScanningException(observedDiagnostics.joinToString("\n"))
        }
        return rules
    }

    private fun scanFile(
        ruleFile: Path,
        scope: RuleScope,
        visited: MutableSet<Path>,
        active: MutableSet<Path>,
    ): List<KeepRule> {
        if (!visited.add(ruleFile)) return emptyList()
        observedFiles.add(ruleFile)
        active.add(ruleFile)
        val sourcePath = displayPath(ruleFile, scope)
        val sourceLines = try {
            Files.readAllLines(ruleFile)
        } catch (error: IOException) {
            throw KeepRuleScanningException("keep rule file cannot be read", error)
        }
        val lines = KeepRuleLayout.normalize(sourceLines)
        var memberBlockDepth = 0
        var memberBlockStart: SourceLocation? = null
        var conditionalRule: KeepRule? = null
        var skippingConditionalRule = false
        val conditionalMembers = mutableListOf<KeepMemberCondition>()
        var plainRule: KeepRule? = null
        var skippingPlainRule = false
        var plainKeepAllMembers = false
        val plainKeptMembers = mutableListOf<KeepMemberCondition>()
        var conservativeMemberBlock = false
        var recovering = false
        fun collectPlainMember(specification: String, location: SourceLocation) {
            val member = try {
                parsePlainMember(specification, location)
            } catch (problem: KeepRuleScanningException) {
                if (!conservativeMemberBlock) throw problem
                PlainMember(keepAll = true)
            } ?: return
            plainKeepAllMembers = plainKeepAllMembers || member.keepAll
            member.condition?.let(plainKeptMembers::add)
        }
        return try {
            val parsedRules = buildList {
                lines.forEachIndexed { index, uncommented ->
                    if (recovering && !uncommented.trim().startsWith('-') && !uncommented.trim().startsWith('@')) {
                        return@forEachIndexed
                    }
                    recovering = false
                    try {
                    // Member 모드에서는 조건부 owner 생존을 보수적으로 가정해 reflection member를 보존한다.
                    val memberHeader = retainClassMembers &&
                        Regex("^\\s*-keepclassmembers(?=[,\\s])").containsMatchIn(uncommented)
                    val ruleLine = when {
                        memberHeader -> {
                            val header = uncommented.replace(Regex("^(\\s*)-keepclassmembers(?=[,\\s])"), "$1-keep")
                            conservativeMemberBlock = '{' in header && '}' !in header
                            header
                        }
                        conservativeMemberBlock && uncommented.trim().startsWith('}') -> {
                            conservativeMemberBlock = false
                            uncommented
                        }
                        else -> uncommented
                    }
                    val location = SourceLocation(sourcePath, index + 1)
                    rejectContentAfterBlock(ruleLine, location)
                    val insideMemberBlock = memberBlockDepth > 0
                    if (retainClassMembers && insideMemberBlock && '}' in ruleLine && !ruleLine.trim().startsWith('}')) {
                        throw unsupported("member block closing must be on its own line", location)
                    }
                    // 앞줄의 규칙에 이을 수 없는 block이다. 조용히 넘기면 그 안의 member 보존이 사라진다.
                    if (!insideMemberBlock && ruleLine.trim().startsWith('{')) {
                        throw unsupported("member block opening must be on the keep rule line", location)
                    }
                    // 목록의 앞부분만 확정하면 나머지 class가 근거 없이 미도달로 보고된다. 첫 줄에서 선언 전체를 거부한다.
                    if (!insideMemberBlock && isRetentionHeader(ruleLine) && KeepRuleLayout.nextLineStartsWith(lines, index, ',')) {
                        throw unsupported("class name list must be on one line", location)
                    }
                    val openingBraces = ruleLine.count { character -> character == '{' }
                    val closingBraces = ruleLine.count { character -> character == '}' }
                    when {
                        insideMemberBlock && (conditionalRule != null || skippingConditionalRule) -> {
                            if (ruleLine.trim().startsWith('}')) {
                                if (conditionalRule != null && conditionalMembers.isEmpty()) {
                                    throw unsupported("conditional keep rule has no supported members", location)
                                }
                                conditionalRule?.let { rule ->
                                    add(rule.copy(memberConditions = conditionalMembers.toList()))
                                }
                                conditionalRule = null
                                skippingConditionalRule = false
                                conditionalMembers.clear()
                            } else if (!skippingConditionalRule) {
                                parseMemberCondition(ruleLine, location)?.let(conditionalMembers::add)
                            }
                        }
                        insideMemberBlock && (plainRule != null || skippingPlainRule) -> {
                            if (ruleLine.trim().startsWith('}')) {
                                if (plainRule != null && !plainKeepAllMembers && plainKeptMembers.isEmpty()) {
                                    throw unsupported("plain keep rule has no supported members", location)
                                }
                                plainRule?.let { rule ->
                                    add(
                                        rule.copy(
                                            keptMembers = plainKeptMembers.toList(),
                                            keepAllMembers = plainKeepAllMembers,
                                        ),
                                    )
                                }
                                plainRule = null
                                skippingPlainRule = false
                                plainKeepAllMembers = false
                                plainKeptMembers.clear()
                            } else if (!skippingPlainRule) {
                                collectPlainMember(ruleLine, location)
                            }
                        }
                        !insideMemberBlock && isConditionalKeepHeader(ruleLine) -> {
                            if (openingBraces != 1 || closingBraces !in 0..1) {
                                throw unsupported("unsupported conditional keep rule block", location)
                            }
                            if (closingBraces == 1) {
                                val header = ruleLine.substringBefore('{') + " {"
                                parseConditionalKeepHeader(header, location)?.let { rule ->
                                    val members = parseInlineConditionalMembers(ruleLine, location)
                                    if (members.isEmpty()) {
                                        throw unsupported("conditional keep rule has no supported members", location)
                                    }
                                    add(rule.copy(memberConditions = members))
                                }
                            } else {
                                conditionalRule = parseConditionalKeepHeader(ruleLine.substringBefore('{') + "{", location)
                                skippingConditionalRule = conditionalRule == null
                                if (!skippingConditionalRule) membersAfterOpening(ruleLine).forEach { specification ->
                                    parseMemberCondition(specification, location)?.let(conditionalMembers::add)
                                }
                            }
                        }
                        !insideMemberBlock && isPlainKeepHeader(ruleLine) &&
                            openingBraces == 1 && closingBraces == 0 -> {
                            plainRule = parseLine(ruleLine.substringBefore('{') + "{", location, insideMemberBlock = false)
                            skippingPlainRule = plainRule == null
                            if (!skippingPlainRule) membersAfterOpening(ruleLine).forEach { collectPlainMember(it, location) }
                        }
                        else -> {
                            val include = includeValue(ruleLine, insideMemberBlock, location)
                            if (include != null) {
                                val includedFile = resolveIncludedRule(include, ruleFile, scope, location)
                                if (includedFile in active) throw unsupported("cyclic keep rule include", location)
                                addAll(scanFile(includedFile, scope, visited, active))
                            } else {
                                val parsed = try {
                                    parseLine(ruleLine, location, insideMemberBlock)
                                } catch (problem: KeepRuleScanningException) {
                                    if (!memberHeader || '{' !in ruleLine || '}' !in ruleLine) throw problem
                                    parseLine(ruleLine.substringBefore('{') + "{ *; }", location, insideMemberBlock)
                                }
                                parsed?.let(::add)
                            }
                        }
                    }
                    if (memberBlockDepth == 0 && openingBraces > closingBraces) memberBlockStart = location
                    memberBlockDepth += openingBraces - closingBraces
                    if (memberBlockDepth < 0) throw unsupported("unbalanced keep rule braces", location)
                    if (memberBlockDepth == 0) memberBlockStart = null
                    } catch (problem: KeepRuleScanningException) {
                        val location = SourceLocation(sourcePath, index + 1)
                        observedDiagnostics.add(problem.message ?: "unsupported keep rule at $sourcePath:${index + 1}")
                        add(KeepRule(KeepDeclarationKind.CLASS, "**", location = location,
                            unresolved = true, rawSpecification = sourceLines[index].trim()))
                        // 오류가 난 block의 나머지를 독립 규칙으로 오인하지 않는다.
                        memberBlockDepth = 0
                        memberBlockStart = null
                        conditionalRule = null
                        plainRule = null
                        conditionalMembers.clear()
                        plainKeptMembers.clear()
                        skippingConditionalRule = false
                        skippingPlainRule = false
                        plainKeepAllMembers = false
                        conservativeMemberBlock = false
                        recovering = true
                    }
                }
            }
            if (memberBlockDepth != 0) {
                val location = requireNotNull(memberBlockStart)
                observedDiagnostics.add("unbalanced keep rule braces at ${location.path}:${location.line}")
                return parsedRules + KeepRule(KeepDeclarationKind.CLASS, "**", location = location, unresolved = true)
            }
            parsedRules
        } finally {
            active.remove(ruleFile)
        }
    }

    /** root를 만드는 규칙의 첫 줄인지다. 축소를 허용한 규칙은 어떻게 읽어도 보존 근거가 아니다. */
    private fun isRetentionHeader(rawLine: String): Boolean =
        (isPlainKeepHeader(rawLine) || isConditionalKeepHeader(rawLine)) &&
            "allowshrinking" !in rawLine.trim().split(WHITESPACE, limit = 2).first().split(',')

    private fun isConditionalKeepHeader(rawLine: String): Boolean =
        rawLine.trim().split(WHITESPACE, limit = 2).first().substringBefore(',') == "-keepclasseswithmembers"

    private fun isPlainKeepHeader(rawLine: String): Boolean =
        rawLine.trim().split(WHITESPACE, limit = 2).first().substringBefore(',') == "-keep"

    private fun parseConditionalKeepHeader(rawLine: String, location: SourceLocation): KeepRule? {
        val line = rawLine.trim()
        val directive = line.split(WHITESPACE, limit = 2).first()
        if (directive.substringBefore(',') != "-keepclasseswithmembers") {
            throw unsupported("unsupported conditional keep rule", location)
        }
        val keepDirective = directive.replaceFirst("-keepclasseswithmembers", "-keep")
        return parseLine("$keepDirective${line.removePrefix(directive)}", location, insideMemberBlock = false)
            ?.copy(rawSpecification = line.substringBefore('{').trim())
    }

    private fun parseMemberCondition(rawLine: String, location: SourceLocation): KeepMemberCondition? {
        val line = rawLine.trim()
        if (line.isEmpty()) return null
        val tokens = line.removeSuffix(";").split(WHITESPACE)
        parseWildcardMember(tokens, location)?.let { condition -> return condition }
        return parseSignatureMember(line.removeSuffix(";"), location)
    }

    private fun parseInlineConditionalMembers(
        rawLine: String,
        location: SourceLocation,
    ): List<KeepMemberCondition> = rawLine.substringAfter('{').substringBeforeLast('}')
        .split(';')
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map { specification ->
            parseMemberCondition("$specification;", location)
                ?: throw unsupported("unsupported inline member specification", location)
        }

    /** block을 여는 줄에 함께 적힌 member다. 다음 줄부터만 읽으면 이 member의 보존 근거가 사라진다. */
    private fun membersAfterOpening(ruleLine: String): List<String> = ruleLine.substringAfter('{')
        .split(';').map(String::trim).filter(String::isNotEmpty).map { specification -> "$specification;" }

    private fun parseWildcardMember(
        tokens: List<String>,
        location: SourceLocation,
    ): KeepMemberCondition? {
        val kind = tokens.lastOrNull()?.toMemberKind() ?: return null
        val requiredVisibilities = mutableSetOf<Visibility>()
        val forbiddenVisibilities = mutableSetOf<Visibility>()
        val requiredModifiers = mutableSetOf<JvmModifier>()
        val forbiddenModifiers = mutableSetOf<JvmModifier>()
        var annotationPattern: String? = null
        tokens.dropLast(1).forEach { qualifier ->
            val forbidden = qualifier.startsWith('!')
            val value = qualifier.removePrefix("!")
            when {
                qualifier.startsWith('@') && !forbidden && annotationPattern == null -> {
                    annotationPattern = qualifier.removePrefix("@").takeIf(CLASS_PATTERN::matches)
                        ?: throw unsupported("unsupported conditional member specification", location)
                }
                value in JVM_VISIBILITIES -> {
                    val target = if (forbidden) forbiddenVisibilities else requiredVisibilities
                    target += requireNotNull(JVM_VISIBILITIES[value])
                }
                value in JVM_MODIFIERS -> {
                    val target = if (forbidden) forbiddenModifiers else requiredModifiers
                    target += requireNotNull(JVM_MODIFIERS[value])
                }
                else -> throw unsupported("unsupported conditional member specification", location)
            }
        }
        return KeepMemberCondition(
            kind = kind,
            requiredAnnotationPattern = annotationPattern,
            requiredJvmVisibilities = requiredVisibilities,
            forbiddenJvmVisibilities = forbiddenVisibilities,
            requiredJvmModifiers = requiredModifiers,
            forbiddenJvmModifiers = forbiddenModifiers,
        )
    }

    private fun String.toMemberKind(): KeepMemberKind? = when (this) {
        "<methods>" -> KeepMemberKind.METHODS
        "<fields>" -> KeepMemberKind.FIELDS
        "<init>", "<init>(...)" -> KeepMemberKind.CONSTRUCTORS
        else -> null
    }

    private fun parseSignatureMember(line: String, location: SourceLocation): KeepMemberCondition {
        val tokens = line.split(WHITESPACE)
        val qualifiers = tokens.takeWhile { it.removePrefix("!") in JVM_ACCESS_FLAGS || it.startsWith('@') }
        val flags = parseWildcardMember(qualifiers + "<methods>", location)!!
        val signature = tokens.drop(qualifiers.size).joinToString(" ")
        val method = METHOD_MEMBER.matchEntire(signature)
        if (method != null) {
            val returnType = method.groupValues[1]
            val name = method.groupValues[2]
            val parameters = method.groupValues[3]
            val constructor = name == "<init>"
            if (constructor && returnType.isNotEmpty()) {
                throw unsupported("unsupported conditional member specification", location)
            }
            val condition = flags.copy(
                kind = if (constructor) KeepMemberKind.CONSTRUCTORS else KeepMemberKind.METHODS,
                namePattern = if (constructor) "<init>" else name,
            )
            val anyReturn = returnType == "***"
            val anyParameters = parameters == "..."
            return when {
                !anyReturn && !anyParameters ->
                    condition.copy(jvmDescriptor = methodDescriptor(returnType, parameters, constructor, location))
                // 생성자의 반환은 항상 void라 매개변수가 열려 있으면 남길 제약이 없다.
                anyParameters && !anyReturn && !constructor ->
                    condition.copy(jvmReturnDescriptor = returnType.exactDescriptorOrNull(location))
                anyReturn && !anyParameters -> condition.copy(jvmParameterDescriptor = parameterDescriptorOrNull(parameters, location))
                else -> condition
            }
        }
        val field = FIELD_MEMBER.matchEntire(signature)
            ?: throw unsupported("unsupported member specification", location)
        return flags.copy(
            kind = KeepMemberKind.FIELDS,
            namePattern = field.groupValues[2],
            jvmDescriptor = field.groupValues[1].takeUnless { it == "***" }?.toJvmDescriptor(location),
        )
    }

    private fun methodDescriptor(
        returnType: String,
        parameters: String,
        constructor: Boolean,
        location: SourceLocation,
    ): String {
        val parameterDescriptor = if (parameters.isBlank()) "" else parameters.split(',')
            .joinToString("") { type -> type.trim().toJvmDescriptor(location) }
        val resultDescriptor = if (constructor) "V" else returnType.toJvmDescriptor(location)
        return "($parameterDescriptor)$resultDescriptor"
    }

    /**
     * 한쪽이 wildcard인 member에서 나머지 쪽을 정확히 옮길 수 있으면 그 제약을, 아니면 null을 반환한다.
     * 전체 specification은 이미 보수적으로 받던 입력이라 옮기지 못한 쪽 때문에 거부하지 않고 제약 없이 둔다.
     */
    private fun String.exactDescriptorOrNull(location: SourceLocation): String? = try {
        toJvmDescriptor(location)
    } catch (_: KeepRuleScanningException) {
        null
    }

    private fun parameterDescriptorOrNull(parameters: String, location: SourceLocation): String? {
        if (parameters.isBlank()) return "()"
        val types = parameters.split(',').map { type -> type.trim().exactDescriptorOrNull(location) ?: return null }
        return types.joinToString("", "(", ")")
    }

    private fun String.toJvmDescriptor(location: SourceLocation): String {
        var type = this
        var dimensions = 0
        while (type.endsWith("[]")) {
            dimensions++
            type = type.removeSuffix("[]")
        }
        if ('*' in type || '?' in type) {
            throw unsupported("unsupported conditional member type wildcard", location)
        }
        val element = when (type) {
            "void" -> "V"
            "boolean" -> "Z"
            "byte" -> "B"
            "char" -> "C"
            "short" -> "S"
            "int" -> "I"
            "long" -> "J"
            "float" -> "F"
            "double" -> "D"
            else -> if (type.matches(CLASS_PATTERN)) "L${type.replace('.', '/')};" else {
                throw unsupported("unsupported conditional member specification", location)
            }
        }
        return "[".repeat(dimensions) + element
    }

    private fun parsePlainMember(rawLine: String, location: SourceLocation): PlainMember? {
        val memberSpecification = rawLine.trim()
        if (memberSpecification.isEmpty()) return null
        if (memberSpecification == "*;") return PlainMember(keepAll = true)
        return PlainMember(condition = parseMemberCondition(memberSpecification, location))
    }

    private fun rejectContentAfterBlock(ruleLine: String, location: SourceLocation) {
        val closingBrace = ruleLine.lastIndexOf('}')
        if (closingBrace >= 0 && ruleLine.substring(closingBrace + 1).isNotBlank()) {
            throw unsupported("content after a member block is not supported", location)
        }
    }

    private fun includeValue(rawLine: String, insideMemberBlock: Boolean, location: SourceLocation): String? {
        if (insideMemberBlock) return null
        val line = rawLine.trim()
        if (line.isEmpty()) return null
        val tokens = line.split(WHITESPACE)
        return when {
            tokens.first() == "-include" && tokens.size == 2 -> tokens[1]
            tokens.first() == "-include" -> throw unsupported("unsupported include directive", location)
            tokens.size == 1 && tokens.first().startsWith('@') && tokens.first().length > 1 ->
                tokens.first().drop(1)
            line.startsWith('@') -> throw unsupported("unsupported keep rule", location)
            else -> null
        }
    }

    private fun parseLine(rawLine: String, location: SourceLocation, insideMemberBlock: Boolean): KeepRule? {
        val line = rawLine.trim()
        if (line.isEmpty()) return null
        val tokens = line.split(WHITESPACE)
        val directive = tokens.first()
        if (insideMemberBlock) return null
        if (line == "-dontshrink") return KeepRule(KeepDeclarationKind.CLASS, "**", location = location,
            shrinkingDisabled = true, rawSpecification = line)
        if (directive == "-if") {
            // KeepRuleLayout이 조건 뒤의 keep 규칙을 찾지 못한 경우다.
            throw unsupported("-if must be followed by a -keep rule", location)
        }
        if (directive == "-basedirectory") {
            throw unsupported("base directory directives are not supported", location)
        }
        if (directive in INHERITANCE_KEYWORDS) {
            throw unsupported("multiline inheritance is not supported", location)
        }

        val baseDirective = directive.substringBefore(',')
        if (baseDirective != "-keep") {
            if (baseDirective in NON_RETENTION_KEEP_DIRECTIVES || baseDirective in IGNORED_DIRECTIVES) return null
            if (directive.startsWith("-keep")) {
                throw unsupported("unsupported keep rule", location)
            }
            if (directive.startsWith('-')) throw unsupported("unsupported directive", location)
            return null
        }

        val modifiers = directive.substringAfter(',', "")
            .split(',')
            .filter(String::isNotEmpty)
            .toSet()
        if ((modifiers - SUPPORTED_MODIFIERS).isNotEmpty()) {
            throw unsupported("unsupported keep rule", location)
        }
        val declarationIndex = tokens.indexOfFirst { token -> token.toDeclarationKind() != null }
        if (declarationIndex < 1) throw unsupported("unsupported keep rule", location)
        val classSpecModifiers = tokens.subList(1, declarationIndex)
        val annotationModifiers = classSpecModifiers.filter { modifier -> modifier.startsWith('@') }
        val accessModifiers = classSpecModifiers - annotationModifiers.toSet()
        val annotationPattern = annotationModifiers.singleOrNull()?.removePrefix("@")
        if (annotationModifiers.size > 1 || annotationPattern?.matches(CLASS_PATTERN) == false) {
            throw unsupported("unsupported keep rule", location)
        }
        if (accessModifiers.any { modifier -> modifier.removePrefix("!") !in JVM_ACCESS_FLAGS }) {
            throw unsupported("unsupported keep rule", location)
        }
        val requiredAccess = accessModifiers.filterNot { modifier -> modifier.startsWith('!') }
        val forbiddenAccess = accessModifiers.filter { modifier -> modifier.startsWith('!') }
            .map { modifier -> modifier.removePrefix("!") }
        val declarationKind = tokens[declarationIndex].toDeclarationKind()
        var nameEnd = declarationIndex + 2
        var classNamePattern = tokens.getOrNull(declarationIndex + 1)
        // `A, B`·`A ,B`처럼 쉼표 주변에서 나뉜 이름 목록을 한 패턴으로 모은다. 다음 줄로 이어지는 목록은 거부한다.
        while (classNamePattern != null && (classNamePattern.endsWith(',') || tokens.getOrNull(nameEnd)?.startsWith(',') == true)) {
            classNamePattern = tokens.getOrNull(nameEnd++)?.let { next -> classNamePattern + next }
        }
        val trailingTokens = tokens.drop(nameEnd)
        val extendsPattern = parseExtendsPattern(trailingTokens, location)
        val inlineMembers = parseInlineMemberBlock(trailingTokens, location)
        if (declarationKind == null || classNamePattern == null || !classNamePattern.split(',').all(CLASS_PATTERN::matches)) {
            throw unsupported("unsupported keep rule", location)
        }
        if ("allowshrinking" in modifiers) return null
        return KeepRule(
            declarationKind = declarationKind,
            classNamePattern = classNamePattern,
            extendsPattern = extendsPattern,
            location = location,
            requiredJvmVisibilities = requiredAccess.mapNotNullTo(mutableSetOf(), JVM_VISIBILITIES::get),
            forbiddenJvmVisibilities = forbiddenAccess.mapNotNullTo(mutableSetOf(), JVM_VISIBILITIES::get),
            requiredJvmModifiers = requiredAccess.mapNotNullTo(mutableSetOf(), JVM_MODIFIERS::get),
            forbiddenJvmModifiers = forbiddenAccess.mapNotNullTo(mutableSetOf(), JVM_MODIFIERS::get),
            requiredAnnotationPattern = annotationPattern,
            keptMembers = inlineMembers?.conditions.orEmpty(),
            keepAllMembers = inlineMembers?.keepAll == true,
            rawSpecification = line.substringBefore('{').trim(),
        )
    }

    private fun parseInlineMemberBlock(tokens: List<String>, location: SourceLocation): InlineMemberBlock? {
        val blockTokens = when {
            tokens.firstOrNull()?.startsWith('{') == true -> tokens
            tokens.firstOrNull() in INHERITANCE_KEYWORDS -> tokens.drop(2)
            else -> emptyList()
        }
        if (blockTokens.isEmpty() || blockTokens == listOf("{")) return null
        val block = blockTokens.joinToString(" ")
        if (!block.startsWith('{') || !block.endsWith('}')) return null
        val memberSpecifications = block.removePrefix("{").removeSuffix("}")
            .split(';')
            .map(String::trim)
            .filter(String::isNotEmpty)
        return InlineMemberBlock(
            keepAll = "*" in memberSpecifications,
            conditions = memberSpecifications.filterNot { specification -> specification == "*" }
                .map { specification ->
                    parseMemberCondition("$specification;", location)
                        ?: throw unsupported("unsupported inline member specification", location)
                },
        )
    }

    private fun parseExtendsPattern(tokens: List<String>, location: SourceLocation): String? = when {
        tokens.isEmpty() || tokens.first().startsWith('{') -> null
        tokens.first() in INHERITANCE_KEYWORDS &&
            tokens.getOrNull(1)?.matches(CLASS_PATTERN) == true &&
            (tokens.size == 2 || tokens.getOrNull(2)?.startsWith('{') == true) -> tokens[1]
        else -> throw unsupported("unsupported keep rule", location)
    }

    private fun String.toDeclarationKind(): KeepDeclarationKind? = when (this) {
        "class" -> KeepDeclarationKind.CLASS
        "interface" -> KeepDeclarationKind.INTERFACE
        "enum" -> KeepDeclarationKind.ENUM
        else -> null
    }

    private fun resolveProjectRoot(): Path = try {
        projectRoot.toRealPath()
    } catch (error: IOException) {
        throw KeepRuleScanningException("project root cannot be resolved", error)
    }

    private fun resolveTopLevelRule(ruleFile: Path): Path = try {
        ruleFile.toRealPath().also { realRuleFile ->
            if (!Files.isRegularFile(realRuleFile)) {
                throw KeepRuleScanningException("keep rule path is not a regular file")
            }
        }
    } catch (error: IOException) {
        throw KeepRuleScanningException("keep rule file cannot be resolved", error)
    }

    private fun resolveIncludedRule(
        value: String,
        includingFile: Path,
        scope: RuleScope,
        location: SourceLocation,
    ): Path {
        val includePath = try {
            Path.of(value.removeSurrounding("\""))
        } catch (error: InvalidPathException) {
            throw unsupported("invalid included keep rule path", location)
        }
        val candidate = if (includePath.isAbsolute) includePath.normalize() else {
            requireNotNull(includingFile.parent).resolve(includePath).normalize()
        }
        if (!candidate.startsWith(scope.root)) {
            throw unsupported("included keep rule file is outside the allowed root", location)
        }
        val realIncludedFile = try {
            candidate.toRealPath()
        } catch (error: IOException) {
            throw KeepRuleScanningException(
                "included keep rule file cannot be resolved at ${location.path}:${location.line}",
                error,
            )
        }
        if (!realIncludedFile.startsWith(scope.root)) {
            throw unsupported("included keep rule file is outside the allowed root", location)
        }
        if (!Files.isRegularFile(realIncludedFile)) {
            throw unsupported("included keep rule path is not a regular file", location)
        }
        return realIncludedFile
    }

    /**
     * 절대경로 없이 파일을 구분하는 위치 경로를 정한다.
     * 외부 규칙은 부모 디렉터리를 숨기므로 여러 라이브러리의 `proguard.txt`가 같은 이름이 된다. 뒤에 온 파일에 번호를 붙여
     * 한 파일의 근거가 다른 파일의 미일치 규칙까지 일치한 것으로 만들지 않게 한다.
     */
    private fun displayPath(ruleFile: Path, scope: RuleScope): String {
        val relativePath = scope.root.relativize(ruleFile).toString().replace('\\', '/')
        if (!scope.external) return relativePath
        val projectRoot = resolveProjectRoot()
        return generateSequence(1) { number -> number + 1 }
            .map { number -> (if (number == 1) "external/" else "external-$number/") + relativePath }
            .first { candidate -> !Files.exists(projectRoot.resolve(candidate)) && displayPaths.putIfAbsent(candidate, ruleFile) == null }
    }

    private data class RuleScope(val root: Path, val external: Boolean)

    private data class PlainMember(
        val keepAll: Boolean = false,
        val condition: KeepMemberCondition? = null,
    )

    private data class InlineMemberBlock(
        val keepAll: Boolean,
        val conditions: List<KeepMemberCondition>,
    )

    private fun unsupported(message: String, location: SourceLocation): KeepRuleScanningException =
        KeepRuleScanningException("$message at ${location.path}:${location.line}")

    private companion object {
        val WHITESPACE = Regex("\\s+")
        val CLASS_PATTERN = Regex("[A-Za-z_$*?][A-Za-z0-9_$*?.]*")
        val INHERITANCE_KEYWORDS = setOf("extends", "implements")
        val JVM_VISIBILITIES = mapOf(
            "public" to Visibility.PUBLIC,
            "protected" to Visibility.PROTECTED,
            "private" to Visibility.PRIVATE,
        )
        val JVM_MODIFIERS = mapOf(
            "final" to JvmModifier.FINAL,
            "abstract" to JvmModifier.ABSTRACT,
            "synthetic" to JvmModifier.SYNTHETIC,
            "native" to JvmModifier.NATIVE,
            "static" to JvmModifier.STATIC,
        )
        val JVM_ACCESS_FLAGS = JVM_VISIBILITIES.keys + JVM_MODIFIERS.keys
        val SUPPORTED_MODIFIERS = setOf("allowoptimization", "allowobfuscation", "allowshrinking")
        // 접근 제한자는 앞에서 KeepMemberCondition의 visibility·modifier 제약으로 옮긴 뒤 남은 부분만 대조한다.
        val METHOD_MEMBER = Regex("(?:(\\S+)\\s+)?([^\\s(]+)\\(([^)]*)\\)")
        val FIELD_MEMBER = Regex("(\\S+)\\s+([^\\s]+)")
        val NON_RETENTION_KEEP_DIRECTIVES = setOf(
            "-keepattributes",
            "-keepnames",
            "-keepclassmembers",
            "-keepclassmembernames",
            "-keepclasseswithmembernames",
            "-keeppackagenames",
        )
        val IGNORED_DIRECTIVES = setOf(
            "-adaptclassstrings",
            "-allowaccessmodification",
            "-assumenosideeffects",
            "-dontnote",
            "-dontobfuscate",
            "-dontoptimize",
            "-dontpreverify",
            "-dontwarn",
            "-flattenpackagehierarchy",
            "-ignorewarnings",
            "-libraryjars",
            "-optimizationpasses",
            "-optimizations",
            "-printconfiguration",
            "-printmapping",
            "-printseeds",
            "-printusage",
            "-repackageclasses",
            "-renamesourcefileattribute",
            "-verbose",
            "-whyareyoukeeping",
        )
    }
}

/** keep 파일을 안전하고 완전하게 읽지 못해 부분 보존 근거를 버릴 때 사용한다. */
public class KeepRuleScanningException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)
