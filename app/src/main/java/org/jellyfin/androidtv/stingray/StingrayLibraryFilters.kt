package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.data.model.FilterOptions
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.filterApi
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.QueryFiltersLegacy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import java.util.UUID

/**
 * Stingray: library filters that stack (genre, decade, year, rating, with Unwatched and Favorites), and
 * "every genre ticked", which the server can't do (it reads several genres as "any").
 */
object StingrayLibraryFilters {
	/** The request with the person's filters applied. */
	@JvmStatic
	fun apply(request: GetItemsRequest, options: FilterOptions): GetItemsRequest = request.copy(
		filters = options.filters,
		genres = options.genres.toList().ifEmpty { null },
		years = options.yearsToAsk?.toList(),
		officialRatings = options.officialRatings.toList().ifEmpty { null },
	)

	// The ids for the last all-genres request, so turning pages asks only for the page
	private var cachedKey: GetItemsRequest? = null
	private var cachedIds: List<UUID> = emptyList()

	/**
	 * One page when every genre ticked is required: the ids of titles with the first genre (every other filter
	 * and the sort applied), minus those missing any other genre, then the page fetched by id.
	 */
	suspend fun pageWithAllGenres(api: ApiClient, query: GetItemsRequest, startIndex: Int, batchSize: Int): BaseItemDtoQueryResult {
		val genres = query.genres.orEmpty().toList()
		val key = query.copy(startIndex = null, limit = null)
		val ids = if (key == cachedKey) cachedIds else {
			val wanted = genres.map { it.lowercase() }
			val all = api.itemsApi.getItems(
				key.copy(
					genres = genres.take(1),
					fields = listOf(ItemFields.GENRES),
					enableImages = false,
					enableUserData = false,
					enableTotalRecordCount = false,
				)
			).content.items
			all.filter { item ->
				val have = item.genres.orEmpty().map { it.trim().lowercase() }
				wanted.all { it in have }
			}.map { it.id }.also { cachedKey = key; cachedIds = it }
		}

		val page = ids.drop(startIndex).take(batchSize)
		if (page.isEmpty()) return BaseItemDtoQueryResult(items = emptyList(), totalRecordCount = ids.size, startIndex = startIndex)

		val items = api.itemsApi.getItems(query.copy(genres = null, ids = page, startIndex = null, limit = null)).content.items
		val byId: Map<UUID, BaseItemDto> = items.associateBy { it.id }
		return BaseItemDtoQueryResult(items = page.mapNotNull { byId[it] }, totalRecordCount = ids.size, startIndex = startIndex)
	}

	/** The filter list: each kind opens a tick list; Clear all empties them. [onApply] runs after any change. */
	@JvmStatic
	fun showDialog(fragment: Fragment, api: ApiClient, query: GetItemsRequest, options: FilterOptions, onApply: Runnable) {
		fragment.lifecycleScope.launch {
			val lists = runCatching {
				withContext(Dispatchers.IO) {
					api.filterApi.getQueryFiltersLegacy(
						parentId = query.parentId,
						includeItemTypes = query.includeItemTypes,
					).content
				}
			}.getOrNull() ?: QueryFiltersLegacy()
			if (fragment.isAdded) showMenu(fragment, lists, options, onApply)
		}
	}

	private fun showMenu(fragment: Fragment, lists: QueryFiltersLegacy, options: FilterOptions, onApply: Runnable) {
		val context = fragment.requireContext()
		val genres = lists.genres.orEmpty()
		val years = lists.years.orEmpty().sortedDescending()
		val decades = years.map { it - it % 10 }.distinct()
		val ratings = lists.officialRatings.orEmpty()

		fun count(n: Int) = if (n > 0) " ($n)" else ""
		val entries = buildList {
			if (genres.isNotEmpty()) {
				add("Genres${count(options.genres.size)}")
				add(if (options.matchAnyGenre) "Genres: any ticked" else "Genres: every one ticked")
			}
			if (decades.isNotEmpty()) add("Decades${count(options.decades.size)}")
			if (years.isNotEmpty()) add("Years${count(options.years.size)}")
			if (ratings.isNotEmpty()) add("Parental ratings${count(options.officialRatings.size)}")
			add("Clear all filters")
		}

		AlertDialog.Builder(context)
			.setTitle("Filter")
			.setItems(entries.toTypedArray()) { _, which ->
				val reopen = { showMenu(fragment, lists, options, onApply) }
				when {
					entries[which].startsWith("Genres: ") -> {
						options.matchAnyGenre = !options.matchAnyGenre
						onApply.run(); reopen()
					}
					entries[which].startsWith("Genres") -> pick(fragment, "Genres", genres, options.genres, { it }, onApply, reopen)
					entries[which].startsWith("Decades") -> pick(fragment, "Decades", decades, options.decades, { "${it}s" }, onApply, reopen)
					entries[which].startsWith("Years") -> pick(fragment, "Years", years, options.years, { it.toString() }, onApply, reopen)
					entries[which].startsWith("Parental") -> pick(fragment, "Parental ratings", ratings, options.officialRatings, { it }, onApply, reopen)
					else -> {
						options.clearStingrayFilters()
						options.isFavoriteOnly = false
						options.isUnwatchedOnly = false
						onApply.run()
					}
				}
			}
			.setNegativeButton("Done", null)
			.show()
	}

	private fun <T> pick(
		fragment: Fragment,
		title: String,
		choices: List<T>,
		picked: MutableSet<T>,
		label: (T) -> String,
		onApply: Runnable,
		reopen: () -> Unit,
	) {
		val ticked = BooleanArray(choices.size) { choices[it] in picked }
		AlertDialog.Builder(fragment.requireContext())
			.setTitle(title)
			.setMultiChoiceItems(choices.map(label).toTypedArray(), ticked) { _, which, isChecked -> ticked[which] = isChecked }
			.setPositiveButton("OK") { _, _ ->
				picked.clear()
				choices.forEachIndexed { i, choice -> if (ticked[i]) picked.add(choice) }
				onApply.run()
				if (fragment.isAdded) reopen()
			}
			.setNegativeButton("Cancel") { _, _ -> if (fragment.isAdded) reopen() }
			.show()
	}
}
