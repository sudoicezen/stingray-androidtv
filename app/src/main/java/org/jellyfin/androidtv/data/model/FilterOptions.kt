package org.jellyfin.androidtv.data.model

import org.jellyfin.sdk.model.api.ItemFilter


class FilterOptions {
	var isFavoriteOnly = false
	var isUnwatchedOnly = false

	// Stingray: filters that stack with the two above. Several genres mean every one of them unless
	// matchAnyGenre; decades ("1970" for the 1970s) and years narrow each other when both are ticked.
	var genres: MutableSet<String> = linkedSetOf()
	var decades: MutableSet<Int> = linkedSetOf()
	var years: MutableSet<Int> = linkedSetOf()
	var officialRatings: MutableSet<String> = linkedSetOf()
	var matchAnyGenre = false

	val filters: Set<ItemFilter>
		get() = buildSet {
			if (isFavoriteOnly) add(ItemFilter.IS_FAVORITE)
			if (isUnwatchedOnly) add(ItemFilter.IS_UNPLAYED)
		}

	/** Several genres ticked and each one required: worked out by Stingray, as the server reads them as "any". */
	val needsAllGenres: Boolean
		get() = genres.size > 1 && !matchAnyGenre

	/** Years to ask for: ticked years, ticked decades, or only those in both; [0] (no title) if they don't overlap. */
	val yearsToAsk: Set<Int>?
		get() {
			val fromDecades = decades.flatMap { it..(it + 9) }.toSet()
			return when {
				years.isEmpty() && fromDecades.isEmpty() -> null
				years.isEmpty() -> fromDecades
				fromDecades.isEmpty() -> years
				else -> years.intersect(fromDecades).ifEmpty { setOf(0) }
			}
		}

	/** How many kinds of filter are on, for the status line. */
	val activeCount: Int
		get() = listOf(isFavoriteOnly, isUnwatchedOnly, genres.isNotEmpty(), decades.isNotEmpty(), years.isNotEmpty(), officialRatings.isNotEmpty()).count { it }

	fun clearStingrayFilters() {
		genres.clear(); decades.clear(); years.clear(); officialRatings.clear(); matchAnyGenre = false
	}
}
