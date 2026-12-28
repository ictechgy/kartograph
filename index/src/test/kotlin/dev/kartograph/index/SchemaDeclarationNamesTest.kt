package dev.kartograph.index

import dev.kartograph.core.BridgeFactsDocument
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** Exposed·Room 선언에서 테이블과 컬럼 이름을 확정하는 규칙이다. */
class SchemaDeclarationNamesTest {
    @TempDir
    lateinit var project: Path

    private fun write(path: String, source: String) = project.resolve(path).apply { parent.createDirectories() }.writeText(source.trimIndent() + "\n")
    private fun scan(): BridgeFactsDocument = SchemaFactScanner(project).scan("2026-01-01T00:00:00Z")
    private fun BridgeFactsDocument.inFile(name: String) = facts.filter { it.location.path.endsWith(name) }
    private fun BridgeFactsDocument.columns(table: String) = facts.filter { it.channel == table && it.method != null }.map { it.method }

    @Test
    fun `exposed table names follow the name argument and the library default`() {
        write("Tables.kt", """
            import org.jetbrains.exposed.sql.Table
            import org.jetbrains.exposed.dao.id.IntIdTable
            object Orders : Table(name = "customer_orders") { val id = integer("order_id") }
            object UsersTable : Table() { val id = integer("user_id") }
            object Plain : Table() { val id = integer("plain_id") }
            object Positional : Table("positional_t") { val id = integer("positional_id") }
            object Keyed : IntIdTable(columnName = "key") { val v = integer("v") }
            object Dynamic : Table(name = NAME) { val id = integer("dynamic_id") }
            fun use() { UsersTable.selectAll(); Orders.selectAll(); Dynamic.selectAll() }
        """)
        val document = scan()
        val proven = document.facts.filter { !it.dynamic }
        assertEquals(setOf("customer_orders", "Users", "Plain", "positional_t", "Keyed"), proven.map { it.channel }.toSet())
        assertEquals(listOf("order_id"), document.columns("customer_orders"))
        assertEquals(listOf("user_id"), document.columns("Users"))
        assertEquals(3, proven.count { it.channel == "Users" })
        assertEquals(listOf("NAME", "Dynamic"), document.facts.filter { it.dynamic }.map { it.channel })
        assertTrue(document.limitations.any { it.startsWith("unjoined-dynamic-relations: 1 ") }, document.limitations.toString())
    }

    private fun entity(packageName: String, table: String) = write("$packageName/User.kt", """
        package $packageName
        import androidx.room.Entity
        @Entity(tableName = "$table")
        data class User(val id: Long)
    """)

    private fun dao(path: String, packageName: String, type: String = "User", import: String = "") = write(path, """
        package $packageName
        import androidx.room.*
        $import
        @Dao interface D {
            @Insert fun i(u: $type)
        }
    """)

    @Test
    fun `room entities with one simple name resolve through the package and imports`() {
        entity("a", "users")
        entity("b", "admin_users")
        dao("a/Same.kt", "a")
        dao("c/Imported.kt", "c", import = "import b.User")
        dao("c/Alias.kt", "c", type = "Admin", import = "import b.User as Admin")
        dao("c/Star.kt", "c", import = "import a.*")
        dao("a/Qualified.kt", "a", type = "b.User")
        dao("c/Elsewhere.kt", "c", import = "import other.User")
        dao("c/Unknown.kt", "c")
        write("a/Query.kt", """
            package a
            import androidx.room.*
            @Dao interface Q { @Query("SELECT * FROM User") fun all(): List<User> }
        """)
        write("c/AmbiguousQuery.kt", """
            package c
            import androidx.room.*
            @Dao interface Q { @Query("SELECT * FROM User") fun all(): List<Any> }
        """)
        val document = scan()
        fun result(name: String) = document.inFile(name).single().let { if (it.dynamic) "dynamic" else it.channel }
        assertEquals("users", result("a/Same.kt"))
        assertEquals("admin_users", result("Imported.kt"))
        assertEquals("admin_users", result("Alias.kt"))
        assertEquals("users", result("Star.kt"))
        assertEquals("admin_users", result("Qualified.kt"))
        assertEquals("dynamic", result("Elsewhere.kt"))
        assertEquals("dynamic", result("Unknown.kt"))
        assertEquals("users", result("a/Query.kt"))
        assertEquals("dynamic", result("AmbiguousQuery.kt"))
        assertTrue(document.limitations.any { it.startsWith("unresolved-room-entities: 3 ") }, document.limitations.toString())
    }

    @Test
    fun `an entity with a unique name still resolves without a visible import`() {
        entity("a", "users")
        dao("c/Unknown.kt", "c")
        assertEquals("users", scan().inFile("Unknown.kt").single().channel)
    }

    @Test
    fun `exposed objects with one simple name resolve through the package`() {
        listOf("a" to "users", "b" to "admin_users").forEach { (name, table) ->
            write("$name/Users.kt", "package $name\nimport org.jetbrains.exposed.sql.*\nobject Users : Table(\"$table\")")
            write("$name/Use.kt", "package $name\nimport org.jetbrains.exposed.sql.*\nfun use() = Users.selectAll()")
        }
        write("c/Use.kt", "package c\nimport org.jetbrains.exposed.sql.*\nfun use() = Users.selectAll()")
        val document = scan()
        assertEquals("users", document.inFile("a/Use.kt").single().channel)
        assertEquals("admin_users", document.inFile("b/Use.kt").single().channel)
        assertTrue(document.inFile("c/Use.kt").single().dynamic)
    }

    @Test
    fun `kotlin room members without a column are not columns`() {
        write("User.kt", """
            import androidx.room.*
            @Entity(tableName = "users")
            data class User(
                @PrimaryKey val id: Long,
                @Ignore val transientFlag: Boolean = false,
                @field:Ignore @ColumnInfo(name = "dropped") private val skipped: Int = 0,
                @Embedded(prefix = "home_") val address: Address,
                @ColumnInfo(name = "display_name") val name: String,
            ) {
                @Relation(parentColumn = "id", entityColumn = "owner")
                var pets: List<Pet> = emptyList()
                @Transient var cache: Map<String, Int> = emptyMap()
                val label: String get() = "x"
                val pairs: Map<String, Int>
                    get() = emptyMap()
                @get:JvmName("n") val named: String @JvmName("m") get() = "y"
                var nickname: String = ""
                    get() = field.trim()
                lateinit var city: String
                @androidx.room.Ignore
                internal var note: String? = null
                var age: Int = 0
            }
        """)
        val document = scan()
        assertEquals(listOf("id", "display_name", "nickname", "city", "age"), document.columns("users"))
        assertTrue(document.limitations.any { it.startsWith("unexpanded-embedded-columns: 1 ") }, document.limitations.toString())
        assertTrue(document.facts.none { it.dynamic })
    }

    @Test
    fun `java room fields that are static transient or ignored are not columns`() {
        write("User.java", """
            import androidx.room.*;
            @Entity(tableName = "users")
            public class User {
                public static final int MAX = 5;
                @PrimaryKey public long id;
                @Ignore public String skipMe;
                @Ignore public java.util.Map<String, Integer> skipMap;
                public transient String tr;
                @ColumnInfo(name = "kept") public transient String keptTransient;
                @Embedded public Address address;
                @ColumnInfo(name = "display_name") public String name;
                public String plain = "a";
            }
        """)
        val document = scan()
        assertEquals(listOf("id", "kept", "display_name", "plain"), document.columns("users"))
        assertTrue(document.limitations.any { it.startsWith("unexpanded-embedded-columns: 1 ") }, document.limitations.toString())
    }

    @Test
    fun `sql after a backslash escape clause is still read`() {
        fun names(sql: String) = sqlRelations(sql).let { (relations, unresolved) -> relations.map { it.name } to unresolved }
        assertEquals(listOf("a_t", "b_t") to 0, names("SELECT * FROM a_t WHERE n LIKE ? ESCAPE '\\' UNION ALL SELECT * FROM b_t"))
        assertEquals(listOf("a_t", "b_t") to 0, names("SELECT * FROM a_t WHERE n LIKE ? escape '\\'\nUNION SELECT * FROM b_t WHERE x = 'y'"))
        assertEquals(listOf("a_t", "b_t") to 0, names("SELECT * FROM a_t WHERE n LIKE ? ESCAPE '!' UNION ALL SELECT * FROM b_t"))
        assertEquals(listOf("a_t", "b_t") to 0, names("SELECT * FROM a_t WHERE n LIKE ? ESCAPE '\\\\' UNION ALL SELECT * FROM b_t"))
        // MySQL식 escape는 그대로 문자열 안이다.
        assertEquals(listOf("a_t", "b_t") to 0, names("SELECT * FROM a_t WHERE n = 'it\\'s FROM x' UNION SELECT * FROM b_t"))
        // 어느 쪽인지 모르는 채 문자열이 닫히지 않으면 가린 관계가 있을 수 있다고 알린다.
        assertEquals(listOf("a_t") to 1, names("SELECT * FROM a_t WHERE p = 'C:\\' UNION SELECT * FROM b_t"))
        assertEquals(listOf("a_t") to 0, names("SELECT * FROM a_t WHERE n LIKE '%"))
        assertEquals(0, sqlRelations("SELECT a row; it doesn't come from a table", strict = true).second)
    }
}
