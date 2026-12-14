package com.streamvault.domain.policy

/** Match provider region labels, not substrings such as Finland or English. */
private val dutchCategoryLabel = Regex("(?:^|[^A-Z0-9])(?:NL|NLD|DUTCH|NETHERLANDS|NEDERLANDS?|NEDERLANDSTALIG)(?:$|[^A-Z0-9])", RegexOption.IGNORE_CASE)
fun isDutchCatalogCategory(name: String): Boolean = dutchCategoryLabel.containsMatchIn(name)

const val CATALOG_REGION_NL = "NL"
const val CATALOG_REGION_WORLD = "WORLD"

fun matchesCatalogRegion(name: String, region: String?): Boolean = when (region) {
    CATALOG_REGION_NL -> isDutchCatalogCategory(name)
    CATALOG_REGION_WORLD -> !isDutchCatalogCategory(name)
    else -> true
}

fun matchesCatalogRegionQuery(name: String, query: String): Boolean = when {
    query.isBlank() -> true
    query.equals("NL", ignoreCase = true) -> isDutchCatalogCategory(name)
    else -> name.contains(query, ignoreCase = true)
}
