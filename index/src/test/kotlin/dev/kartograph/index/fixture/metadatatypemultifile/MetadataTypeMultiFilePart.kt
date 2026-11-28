@file:JvmMultifileClass
@file:JvmName("MetadataTypeMultiFile")

package dev.kartograph.index.fixture.metadatatypemultifile

/**
 * multi-file part의 `const val`이다. field는 part가 아니라 facade `MetadataTypeMultiFile`에 있어, part만 입력되면 그 field 정점이 없다.
 * 외부 타입 어노테이션(`@JvmSuppressWildcards`)을 붙여 짝 없는 외부 stub이 생기지 않는지 확인한다.
 */
internal const val PART_CONSTANT: @JvmSuppressWildcards Int = 1
