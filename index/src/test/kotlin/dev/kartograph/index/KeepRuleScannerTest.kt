package dev.kartograph.index

import dev.kartograph.core.KeepDeclarationKind
import dev.kartograph.core.KeepMemberCondition
import dev.kartograph.core.KeepMemberKind
import dev.kartograph.core.KeepRule
import dev.kartograph.core.JvmModifier
import dev.kartograph.core.SourceLocation
import dev.kartograph.core.Visibility
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.jupiter.api.io.TempDir

class KeepRuleScannerTest {
    @Test
    fun `member mode does not swallow unsupported class headers`(@TempDir root: Path) {
        val rules = root.resolve("rules.pro")
        for (body in listOf("{ private ** value; }", "{\n private ** value;\n}")) {
            rules.writeText("-keepclassmembers strictfp class Model $body")
            assertFailsWith<KeepRuleScanningException> { KeepRuleScanner(root, true).scan(listOf(rules)) }
        }
    }

    @Test
    fun `unparseable member specifications broaden conservatively only for member rules`(@TempDir root: Path) {
        val rules = root.resolve("rules.pro")
        rules.writeText("-keepclassmembers class Model { nonsense; }")
        assertEquals(true, KeepRuleScanner(root, true).scan(listOf(rules)).single().keepAllMembers)
        rules.writeText("-keep class Model { nonsense; }")
        assertFailsWith<KeepRuleScanningException> { KeepRuleScanner(root, true).scan(listOf(rules)) }
    }
    @Test
    fun `member mode rejects closing braces after member text rather than dropping the rule`(@TempDir root: Path) {
        val rules = root.resolve("rules.pro")
        rules.writeText("-keepclassmembers class Model {\n private void reflected(); }")
        assertFailsWith<KeepRuleScanningException> { KeepRuleScanner(root, true).scan(listOf(rules)) }
    }
    @Test
    fun `member mode preserves rules from includes and broadens unsupported member signatures`(@TempDir root: Path) {
        val rules = root.resolve("rules.pro")
        rules.writeText("-include members.pro")
        root.resolve("members.pro").writeText("""
            -keepclassmembers class View { void set*(***); }
            -keepclassmembers class Model {
                private ** value;
            }
            -keepclassmembers,allowshrinking class Shrinkable { private void reflected(); }
        """.trimIndent())
        assertEquals(emptyList(), KeepRuleScanner(root).scan(listOf(rules)))
        val parsed = KeepRuleScanner(root, true).scan(listOf(rules))
        assertEquals(listOf("View", "Model"), parsed.map { it.classNamePattern })
        assertEquals(listOf(true, true), parsed.map { it.keepAllMembers })
    }

    @Test
    fun `reads class specifications and ignores rules that allow shrinking`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("app/proguard-rules.pro")
        rules.parent.createDirectories()
        rules.writeText(
            """
                # Direct retention roots
                -keep class dev.fixture.Exact
                -keep,allowoptimization,allowobfuscation interface dev.fixture.Contract {
                    *;
                }
                -keep,allowshrinking class dev.fixture.Shrinkable
                -keepnames class dev.fixture.NameOnly
                -keep enum dev.fixture.Inline { *; }
                -keep public protected class dev.fixture.** extends dev.base.*
                -keep @dev.fixture.Marker class dev.annotated.**
            """.trimIndent(),
        )

        val parsedRules = KeepRuleScanner(projectRoot).scan(listOf(rules)).map { it.copy(rawSpecification = null) }

        assertEquals(
            listOf(
                KeepRule(KeepDeclarationKind.CLASS, "dev.fixture.Exact", location = location(2)),
                KeepRule(
                    KeepDeclarationKind.INTERFACE,
                    "dev.fixture.Contract",
                    location = location(3),
                    keepAllMembers = true,
                ),
                KeepRule(
                    KeepDeclarationKind.ENUM,
                    "dev.fixture.Inline",
                    location = location(8),
                    keepAllMembers = true,
                ),
                KeepRule(
                    KeepDeclarationKind.CLASS,
                    "dev.fixture.**",
                    extendsPattern = "dev.base.*",
                    location = location(9),
                    requiredJvmVisibilities = setOf(Visibility.PUBLIC, Visibility.PROTECTED),
                ),
                KeepRule(
                    KeepDeclarationKind.CLASS,
                    "dev.annotated.**",
                    location = location(10),
                    requiredAnnotationPattern = "dev.fixture.Marker",
                ),
            ),
            parsedRules,
        )
    }

    @Test
    fun `rejects unsupported keep patterns without exposing absolute paths`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText("-keep strictfp class dev.fixture.Exact")

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(rules))
        }

        assertEquals("unsupported keep rule at proguard-rules.pro:1", error.message)
        assertFalse(error.message.orEmpty().contains(projectRoot.toString()))
    }

    @Test
    fun `parses required and forbidden JVM access flags`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText("-keep final !abstract !private class dev.fixture.Entry")

        val parsedRule = KeepRuleScanner(projectRoot).scan(listOf(rules)).single()

        assertEquals(setOf(JvmModifier.FINAL), parsedRule.requiredJvmModifiers)
        assertEquals(setOf(JvmModifier.ABSTRACT), parsedRule.forbiddenJvmModifiers)
        assertEquals(setOf(Visibility.PRIVATE), parsedRule.forbiddenJvmVisibilities)
    }

    @Test
    fun `reads nested include directives relative to their containing file`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        val nestedDirectory = projectRoot.resolve("rules").createDirectories()
        rules.writeText("-include rules/first.pro")
        nestedDirectory.resolve("first.pro").writeText(
            """
                -keep class dev.fixture.First
                @second.pro
            """.trimIndent(),
        )
        nestedDirectory.resolve("second.pro").writeText("-keep class dev.fixture.Second")

        val parsedRules = KeepRuleScanner(projectRoot).scan(listOf(rules)).map { it.copy(rawSpecification = null) }

        assertEquals(
            listOf(
                KeepRule(
                    KeepDeclarationKind.CLASS,
                    "dev.fixture.First",
                    location = SourceLocation("rules/first.pro", 1),
                ),
                KeepRule(
                    KeepDeclarationKind.CLASS,
                    "dev.fixture.Second",
                    location = SourceLocation("rules/second.pro", 1),
                ),
            ),
            parsedRules,
        )
    }

    @Test
    fun `rejects include cycles with relative evidence`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        val nested = projectRoot.resolve("rules/nested.pro")
        nested.parent.createDirectories()
        rules.writeText("-include rules/nested.pro")
        nested.writeText("-include ../proguard-rules.pro")

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(rules))
        }

        assertEquals("cyclic keep rule include at rules/nested.pro:1", error.message)
    }

    @Test
    fun `rejects includes outside the allowed root without reading them`(@TempDir directory: Path) {
        val projectRoot = directory.resolve("project").createDirectories()
        val rules = projectRoot.resolve("proguard-rules.pro")
        directory.resolve("outside.pro").writeText("-keep class dev.fixture.Outside")
        rules.writeText("-include ../outside.pro")

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(rules))
        }

        assertEquals("included keep rule file is outside the allowed root at proguard-rules.pro:1", error.message)
        assertFalse(error.message.orEmpty().contains(directory.toString()))
    }

    @Test
    fun `allows explicit external rule roots without exposing their absolute path`(@TempDir directory: Path) {
        val projectRoot = directory.resolve("project").createDirectories()
        val externalRules = directory.resolve("sdk/proguard-defaults.txt")
        externalRules.parent.createDirectories()
        externalRules.writeText("-keep class dev.fixture.PlatformEntry")

        val parsedRule = KeepRuleScanner(projectRoot).scan(listOf(externalRules)).single()

        assertEquals(SourceLocation("external/proguard-defaults.txt", 1), parsedRule.location)
        assertFalse(parsedRule.location.path.contains(directory.toString()))
    }

    @Test
    fun `parses annotated plain members without mistaking them for includes`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keep class dev.fixture.Factory {
                    @javax.inject.Inject <init>(...);
                }
            """.trimIndent(),
        )

        val parsedRule = KeepRuleScanner(projectRoot).scan(listOf(rules)).single()

        assertEquals(
            listOf(KeepMemberCondition(KeepMemberKind.CONSTRUCTORS, "javax.inject.Inject")),
            parsedRule.keptMembers,
        )
    }

    @Test
    fun `rejects multiline inheritance instead of dropping its constraint`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keep class dev.fixture.Parser
                    extends dev.fixture.BaseParser
            """.trimIndent(),
        )

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(rules))
        }

        assertEquals("multiline inheritance is not supported at proguard-rules.pro:2", error.message)
    }

    @Test
    fun `rejects an unterminated member block at its opening line`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keep class dev.fixture.First {
                    *;
            """.trimIndent(),
        )

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(rules))
        }

        assertEquals("unbalanced keep rule braces at proguard-rules.pro:1", error.message)
    }

    @Test
    fun `rejects another directive after a closing brace on the same line`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText("-keep class dev.fixture.First { *; } -keep class dev.fixture.Dropped")

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(rules))
        }

        assertEquals("content after a member block is not supported at proguard-rules.pro:1", error.message)
    }

    @Test
    fun `rejects a directory include before attempting to read it`(@TempDir projectRoot: Path) {
        projectRoot.resolve("rules").createDirectories()
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText("-include rules")

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(rules))
        }

        assertEquals("included keep rule path is not a regular file at proguard-rules.pro:1", error.message)
    }

    @Test
    fun `rejects a condition without a keep rule at its own line`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        for (following in listOf("", "-dontwarn dev.fixture.**", "-if class dev.fixture.Other")) {
            rules.writeText("-if class dev.fixture.Condition\n$following")

            val error = assertFailsWith<KeepRuleScanningException> {
                KeepRuleScanner(projectRoot).scan(listOf(rules))
            }

            assertEquals("-if must be followed by a -keep rule at proguard-rules.pro:1", error.message.orEmpty().lines().first())
        }
    }

    @Test
    fun `rejects unknown directives instead of silently dropping a keep typo`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText("-kep class dev.fixture.EntryPoint")

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(rules))
        }

        assertEquals("unsupported directive at proguard-rules.pro:1", error.message)
    }

    @Test
    fun `global dontshrink records explicit retention instead of reporting dead code`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText("-dontshrink")
        val rule = KeepRuleScanner(projectRoot).scan(listOf(rules)).single()
        assertEquals(true, rule.shrinkingDisabled)
        assertEquals("-dontshrink", rule.rawSpecification)
    }

    @Test
    fun `ignores class member and optimization directives that do not retain classes`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -allowaccessmodification
                -dontwarn dev.fixture.**
                -keepclassmembers,allowoptimization class dev.fixture.Model {
                    public <fields>;
                }
            """.trimIndent(),
        )

        assertEquals(emptyList(), KeepRuleScanner(projectRoot).scan(listOf(rules)))
    }

    @Test
    fun `ignores non retention input and package directives without dropping keep rules`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -libraryjars libs/dependency.jar
                -adaptclassstrings dev.fixture.**
                -flattenpackagehierarchy dev.internal
                -repackageclasses ''
                -keep class dev.fixture.Entry
            """.trimIndent(),
        )

        assertEquals(
            listOf(KeepRule(KeepDeclarationKind.CLASS, "dev.fixture.Entry", location = locationAtRoot(5))),
            KeepRuleScanner(projectRoot).scan(listOf(rules)).map { it.copy(rawSpecification = null) },
        )
    }

    @Test
    fun `parses annotated member conditions that retain their owning class`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keepclasseswithmembers class dev.fixture.Conditional* {
                    @dev.fixture.EntryPoint <methods>;
                }
            """.trimIndent(),
        )

        val parsedRule = KeepRuleScanner(projectRoot).scan(listOf(rules)).single().copy(rawSpecification = null)

        assertEquals(
            KeepRule(
                declarationKind = KeepDeclarationKind.CLASS,
                classNamePattern = "dev.fixture.Conditional*",
                location = locationAtRoot(1),
                memberConditions = listOf(
                    KeepMemberCondition(KeepMemberKind.METHODS, "dev.fixture.EntryPoint"),
                ),
            ),
            parsedRule,
        )
    }

    @Test
    fun `parses multiple conditional members from a single line block`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            "-keepclasseswithmembers class dev.fixture.Callback { " +
                "@dev.fixture.EntryPoint <methods>; public long value; }",
        )

        val parsedRule = KeepRuleScanner(projectRoot).scan(listOf(rules)).single()

        assertEquals(
            listOf(
                KeepMemberCondition(KeepMemberKind.METHODS, "dev.fixture.EntryPoint"),
                KeepMemberCondition(
                    kind = KeepMemberKind.FIELDS,
                    requiredJvmVisibilities = setOf(Visibility.PUBLIC),
                    namePattern = "value",
                    jvmDescriptor = "J",
                ),
            ),
            parsedRule.memberConditions,
        )
    }

    @Test
    fun `rejects unsupported inline conditional members without dropping them`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText("-keepclasseswithmembers class dev.fixture.Callback { unsupported-member; }")

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(rules))
        }

        assertEquals("unsupported member specification at proguard-rules.pro:1", error.message)
    }

    @Test
    fun `parses ordinary method signature conditions`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keepclasseswithmembers class dev.fixture.Callback {
                    public void onEvent(java.lang.String);
                }
            """.trimIndent(),
        )

        val condition = KeepRuleScanner(projectRoot).scan(listOf(rules)).single().memberConditions.single()

        assertEquals(KeepMemberKind.METHODS, condition.kind)
        assertEquals(setOf(Visibility.PUBLIC), condition.requiredJvmVisibilities)
        assertEquals("onEvent", condition.namePattern)
        assertEquals("(Ljava/lang/String;)V", condition.jvmDescriptor)
    }

    @Test
    fun `rejects member signature type wildcards instead of creating an exact descriptor`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        listOf(
            "public void onEvent(java.lang.*);",
            "public dev.fixture.? value();",
        ).forEach { signature ->
            rules.writeText("-keepclasseswithmembers class dev.fixture.Callback {\n  $signature\n}")

            val error = assertFailsWith<KeepRuleScanningException> {
                KeepRuleScanner(projectRoot).scan(listOf(rules))
            }

            assertEquals("unsupported conditional member type wildcard at proguard-rules.pro:2", error.message)
        }
    }

    @Test
    fun `keeps conservative full-token method and constructor wildcards`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keepclasseswithmembers class dev.fixture.Callback {
                    public void onEvent(...);
                    public *** getName();
                    public <init>(...);
                }
            """.trimIndent(),
        )

        val conditions = KeepRuleScanner(projectRoot).scan(listOf(rules)).single().memberConditions

        assertEquals(
            listOf(
                KeepMemberCondition(
                    kind = KeepMemberKind.METHODS,
                    requiredJvmVisibilities = setOf(Visibility.PUBLIC),
                    namePattern = "onEvent",
                    jvmReturnDescriptor = "V",
                ),
                KeepMemberCondition(
                    kind = KeepMemberKind.METHODS,
                    requiredJvmVisibilities = setOf(Visibility.PUBLIC),
                    namePattern = "getName",
                    jvmParameterDescriptor = "()",
                ),
                KeepMemberCondition(
                    kind = KeepMemberKind.CONSTRUCTORS,
                    requiredJvmVisibilities = setOf(Visibility.PUBLIC),
                ),
            ),
            conditions,
        )
    }

    @Test
    fun `parses constructor field array and forbidden member visibility`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keepclasseswithmembers class dev.fixture.Callback {
                    !private <init>(java.lang.String[]);
                    protected long[] values;
                }
            """.trimIndent(),
        )

        val conditions = KeepRuleScanner(projectRoot).scan(listOf(rules)).single().memberConditions

        assertEquals(
            KeepMemberCondition(
                kind = KeepMemberKind.CONSTRUCTORS,
                forbiddenJvmVisibilities = setOf(Visibility.PRIVATE),
                namePattern = "<init>",
                jvmDescriptor = "([Ljava/lang/String;)V",
            ),
            conditions[0],
        )
        assertEquals(
            KeepMemberCondition(
                kind = KeepMemberKind.FIELDS,
                requiredJvmVisibilities = setOf(Visibility.PROTECTED),
                namePattern = "values",
                jvmDescriptor = "[J",
            ),
            conditions[1],
        )
    }

    @Test
    fun `parses native method modifier conditions`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keepclasseswithmembers class dev.fixture.NativeBridge {
                    native <methods>;
                }
            """.trimIndent(),
        )

        val condition = KeepRuleScanner(projectRoot).scan(listOf(rules)).single().memberConditions.single()

        assertEquals(KeepMemberKind.METHODS, condition.kind)
        assertEquals(setOf(JvmModifier.NATIVE), condition.requiredJvmModifiers)
    }

    @Test
    fun `parses an inline plain keep constructor specification`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText("-keep class dev.fixture.Controller { <init>(...); }")

        val parsedRule = KeepRuleScanner(projectRoot).scan(listOf(rules)).single()

        assertEquals(
            listOf(
                KeepMemberCondition(
                    kind = KeepMemberKind.CONSTRUCTORS,
                ),
            ),
            parsedRule.keptMembers,
        )
        assertFalse(parsedRule.keepAllMembers)
    }

    @Test
    fun `parses multiple plain members from a single line block`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            "-keep class dev.fixture.Controller { public long value; public void run(...); }",
        )

        val parsedRule = KeepRuleScanner(projectRoot).scan(listOf(rules)).single()

        assertEquals(
            listOf(
                KeepMemberCondition(
                    kind = KeepMemberKind.FIELDS,
                    requiredJvmVisibilities = setOf(Visibility.PUBLIC),
                    namePattern = "value",
                    jvmDescriptor = "J",
                ),
                KeepMemberCondition(
                    kind = KeepMemberKind.METHODS,
                    requiredJvmVisibilities = setOf(Visibility.PUBLIC),
                    namePattern = "run",
                    jvmReturnDescriptor = "V",
                ),
            ),
            parsedRule.keptMembers,
        )
    }

    @Test
    fun `ignores assume no side effects blocks because they do not retain code`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -assumenosideeffects class android.util.Log {
                    public static int d(...);
                }
            """.trimIndent(),
        )

        assertEquals(emptyList(), KeepRuleScanner(projectRoot).scan(listOf(rules)))
    }

    @Test
    fun `parses qualified and bare member wildcards without treating them as fields`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keepclasseswithmembers class dev.fixture.Callback {
                    public static <methods>;
                    <fields>;
                }
            """.trimIndent(),
        )

        val conditions = KeepRuleScanner(projectRoot).scan(listOf(rules)).single().memberConditions

        assertEquals(
            KeepMemberCondition(
                kind = KeepMemberKind.METHODS,
                requiredJvmVisibilities = setOf(Visibility.PUBLIC),
                requiredJvmModifiers = setOf(JvmModifier.STATIC),
            ),
            conditions[0],
        )
        assertEquals(KeepMemberCondition(KeepMemberKind.FIELDS), conditions[1])
    }

    @Test
    fun `reads a member block that opens on the following line`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        for (body in listOf("{\n    *;\n}", "{ *; }", "{ *;\n}", "\n# comment\n\n{\n*;\n}")) {
            rules.writeText("-keep class dev.fixture.Controller\n$body\n-keep class dev.fixture.Next\n")

            val parsed = KeepRuleScanner(projectRoot).scan(listOf(rules))

            assertEquals(listOf("dev.fixture.Controller", "dev.fixture.Next"), parsed.map { it.classNamePattern }, body)
            assertEquals(listOf(true, false), parsed.map { it.keepAllMembers }, body)
            assertEquals(1, parsed.first().location.line)
        }
    }

    @Test
    fun `rejects a member block that does not follow a class rule`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        for (body in listOf("{\n*;\n}", "{ *; }")) {
            rules.writeText("-dontwarn dev.fixture.**\n$body\n")

            val error = assertFailsWith<KeepRuleScanningException> {
                KeepRuleScanner(projectRoot).scan(listOf(rules))
            }

            assertEquals("member block opening must be on the keep rule line at proguard-rules.pro:2", error.message)
        }
    }

    @Test
    fun `ignores conditional class rules that allow shrinking`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            """
                -keepclasseswithmembers,allowshrinking class dev.fixture.Conditional* {
                    @dev.fixture.EntryPoint <methods>;
                }
            """.trimIndent(),
        )

        assertEquals(emptyList(), KeepRuleScanner(projectRoot).scan(listOf(rules)))
    }

    @Test
    fun `ignores inline conditional rules that explicitly allow shrinking`(@TempDir projectRoot: Path) {
        val rules = projectRoot.resolve("proguard-rules.pro")
        rules.writeText(
            "-keepclasseswithmembers,allowshrinking class dev.fixture.Conditional { " +
                "@dev.fixture.EntryPoint <methods>; }",
        )

        assertEquals(emptyList(), KeepRuleScanner(projectRoot).scan(listOf(rules)))
    }

    @Test
    fun `reports missing files without exposing absolute paths`(@TempDir projectRoot: Path) {
        val missingRules = projectRoot.resolve("missing.pro")

        val error = assertFailsWith<KeepRuleScanningException> {
            KeepRuleScanner(projectRoot).scan(listOf(missingRules))
        }

        assertEquals("keep rule file cannot be resolved", error.message)
        assertFalse(error.message.orEmpty().contains(projectRoot.toString()))
    }

    private fun location(line: Int): SourceLocation = SourceLocation("app/proguard-rules.pro", line)

    private fun locationAtRoot(line: Int): SourceLocation = SourceLocation("proguard-rules.pro", line)
}
