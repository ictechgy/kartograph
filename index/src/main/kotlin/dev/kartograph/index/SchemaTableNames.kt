package dev.kartograph.index

/**
 * 선언된 테이블 하나다(Room 엔티티나 Exposed `Table` 객체).
 *
 * @property qualifiedName 소스 선언 사슬로 만든 이름이다(`pkg.Outer.Inner`)
 * @property channel 테이블 이름이다. 정적으로 읽지 못했으면 null이다
 */
internal class SchemaTable(val file: SchemaSourceNames, val qualifiedName: String, val channel: String?) {
    val simpleName: String = qualifiedName.substringAfterLast('.')
}

/** 타입 이름을 푸는 데 필요한 파일의 패키지와 import다. */
internal class SchemaSourceNames(code: String, masked: String) {
    val packageName: String = PACKAGE.find(masked)?.let { declaredPath(code.substring(it.groups[1]!!.range)) }.orEmpty()

    /** import한 경로와 이 파일에서 부르는 이름이다. `*` import의 이름은 `*`다. */
    val imports: List<Pair<String, String>> = IMPORT.findAll(masked).map { match ->
        val path = declaredPath(code.substring(match.groups[1]!!.range))
        if (match.groups[2] != null) path to "*"
        else path to (match.groups[3]?.let { declaredPath(code.substring(it.range)) } ?: path.substringAfterLast('.'))
    }.toList()

    private companion object {
        val PACKAGE = Regex("(?m)^\\s*package\\s+($DECLARED_PATH)")
        val IMPORT = Regex("(?m)^\\s*import\\s+(?:static\\s+)?($DECLARED_PATH)(\\s*\\.\\s*\\*)?(?:\\s+as\\s+($DECLARED_NAME))?")
    }
}

/**
 * 테이블 선언의 이름 색인이다.
 *
 * 단순 이름은 프로젝트에서 유일하지 않다. 쓴 파일에서 보이는 순서(같은 파일, 명시 import, 같은 패키지, `*` import)로 고르고, 그 단계의
 * 선언들이 서로 다른 테이블을 가리키면 고르지 않는다. 보이는 선언을 증명하지 못하면(중첩 타입 등) 같은 이름의 모든 선언이 같은 테이블일
 * 때만 확정한다.
 */
internal class SchemaTableNames(tables: List<SchemaTable>) {
    private val bySimpleName = tables.groupBy { it.simpleName }

    /** [file]에서 본 이름 조회다. */
    fun scope(file: SchemaSourceNames): Scope = Scope(file)

    /** 파일 하나에서 타입 이름을 테이블 이름으로 푸는 조회다. */
    inner class Scope(private val file: SchemaSourceNames) {
        /** [reference]가 가리키는 테이블 이름이다. 선언이 없거나, 이름이 동적이거나, 서로 다른 테이블이 맞으면 null이다. */
        operator fun get(reference: String): String? = channels(reference).singleOrNull()

        /** [reference]가 가리킬 수 있는 테이블 이름들이다. 비면 선언이 없고, null은 이름을 읽지 못한 선언이다. */
        fun channels(reference: String): Set<String?> = candidates(reference).mapTo(LinkedHashSet()) { it.channel }

        private fun candidates(reference: String): List<SchemaTable> {
            if ('.' in reference) return qualified(reference)
            val named = bySimpleName[reference].orEmpty()
            named.filter { it.file === file }.ifEmpty { null }?.let { return it }
            file.imports.filter { it.second == reference }.ifEmpty { null }?.let { imports ->
                return imports.flatMap { (path, _) -> imported(path) }
            }
            named.filter { it.file.packageName == file.packageName }.ifEmpty { null }?.let { return it }
            val stars = file.imports.filter { it.second == "*" }.map { "${it.first}.$reference" }
            return named.filter { it.qualifiedName in stars }.ifEmpty { named }
        }

        private fun qualified(reference: String): List<SchemaTable> {
            val named = bySimpleName[reference.substringAfterLast('.')].orEmpty()
            val exact = named.filter { it.qualifiedName == reference }
            val head = reference.substringBefore('.')
            // 소문자 첫 조각은 패키지다. 정확한 경로가 없으면 프로젝트 밖의 타입이다.
            if (exact.isNotEmpty() || !head.first().isUpperCase()) return exact
            // 바깥 타입을 import했으면(별칭 포함) 그 경로의 선언이고, 바깥 선언을 읽지 못했으면 그 패키지의 선언이 후보다.
            val heads = file.imports.filter { it.second == head }.map { it.first }
            if (heads.isNotEmpty()) return named.filter { table -> heads.any { table.qualifiedName == it + reference.substring(head.length) } }
                .ifEmpty { named.filter { table -> heads.any { it.substringBeforeLast('.', "") == table.file.packageName } } }
            return named.filter { it.qualifiedName.endsWith(".$reference") }.ifEmpty { named }
        }

        private fun imported(path: String): List<SchemaTable> {
            val named = bySimpleName[path.substringAfterLast('.')].orEmpty()
            return named.filter { it.qualifiedName == path }.ifEmpty { named.filter { path.startsWith("${it.file.packageName}.") } }
        }
    }
}
