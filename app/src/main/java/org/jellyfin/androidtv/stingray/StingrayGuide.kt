package org.jellyfin.androidtv.stingray

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jellyfin.androidtv.preference.SystemPreferences
import org.jellyfin.androidtv.stingray.StingrayServer.normalId
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.koin.java.KoinJavaComponent.get

/**
 * Stingray's guide rules, the same as on the Roku:
 *
 * - What's left out everywhere (the guide, channel up/down): the person's hidden channels and hidden channel groups,
 *   adult channels unless Show Adult Channels is on, and other areas' local stations (unless they chose to see them).
 *   These come from Stingray Server, so they match every TV.
 * - The channel toggles (Favourites, Local, My teams, each channel group) join Jellyfin's programme toggles (films,
 *   series, news, kids, sports): a channel shows when it matches ANY toggle that's on.
 *
 * The toggles are kept on this device in [SystemPreferences.stingrayGuideToggles], joined with "|".
 */
object StingrayGuide {
	const val FAVORITES = "Favorites"
	const val LOCAL = "Local"
	const val MY_TEAMS = "MyTeams"
	const val NO_ADULT = "adult:none"
	// Stingray stations (TV channels made from the library) carry the "Stations" tag
	const val STATIONS = "Stations"
	const val NO_STATIONS = "stations:none"
	private const val STATIONS_TAG = "stations"
	const val TAG_PREFIX = "tag:"

	@Volatile var features: Set<String> = emptySet(); private set
	@Volatile var settings: JsonObject = JsonObject(emptyMap()); private set
	@Volatile private var hiddenIds: Set<String> = emptySet()
	@Volatile private var otherLocals: Set<String> = emptySet()
	@Volatile private var localIds: Set<String> = emptySet()
	@Volatile private var teamIds: Set<String> = emptySet()

	/**
	 * "Adult channels only" for this visit: never saved, so the PIN is asked again next time (as on the Roku). With it
	 * on, the guide shows only adult channels, even when Show Adult Channels is off.
	 */
	@Volatile var adultOnly: Boolean = false

	/** The channel groups (tags) among the channels this person sees, for the filter list. */
	@Volatile var groups: List<String> = emptyList(); private set

	fun has(feature: String) = feature in features

	fun setting(key: String): String? = (settings[key] as? JsonPrimitive)?.contentOrNull

	fun settingOn(key: String, default: Boolean = false) = setting(key)?.equals("true", ignoreCase = true) ?: default

	val showAdult get() = settingOn("stingray.showAdult")

	// Jellyfin tags a channel "Kids" by itself whenever any programme in its guide is marked as children's, so the tag
	// says nothing about the channel: left out of the groups, and never used to hide channels
	private val IGNORED_TAG = "kids"

	private val hiddenTags: Set<String>
		get() = StingrayServer.strings(runCatching {
			setting("stingray.hiddenTags")?.let { kotlinx.serialization.json.Json.parseToJsonElement(it) }
		}.getOrNull()).map { it.lowercase() }.filterNot { it == IGNORED_TAG }.toSet()

	// ---- Toggles ----

	private val preferences get() = get<SystemPreferences>(SystemPreferences::class.java)

	fun toggles(): List<String> {
		val saved = preferences[SystemPreferences.stingrayGuideToggles].split("|").map { it.trim() }.filter { it.isNotEmpty() }
		// A group toggle for a group that no longer exists (Teamarr replacing the old NBA/NFL groups) has no box to untick
		// and would hide every channel, so it's ignored once the channel list (and its groups) is known
		val known = groups.map { it.lowercase() }.toSet()
		if (known.isEmpty()) return saved
		return saved.filterNot { it.startsWith(TAG_PREFIX, true) && it.substring(TAG_PREFIX.length).lowercase() !in known }
	}

	fun isOn(toggle: String) = toggles().any { it.equals(toggle, ignoreCase = true) }

	fun setOn(toggle: String, on: Boolean) {
		val list = toggles().filterNot { it.equals(toggle, ignoreCase = true) }.toMutableList()
		if (on) list.add(toggle)
		preferences[SystemPreferences.stingrayGuideToggles] = list.joinToString("|")
	}

	/** Whether any channel toggle limits the guide (the "No adult channels" toggle only leaves channels out). */
	fun channelTogglesOn() = toggles().any { !it.equals(NO_ADULT, ignoreCase = true) && !it.equals(NO_STATIONS, ignoreCase = true) }

	/** Whether a channel is a Stingray station (kept apart from live TV: no Record). */
	fun isStation(channel: BaseItemDto?) = channel != null && STATIONS_TAG in tagsOf(channel)

	/** The same, by channel id, from the guide's channel list. */
	@JvmStatic
	fun isStationChannel(channelId: java.util.UUID?): Boolean {
		if (channelId == null) return false
		val channels = org.jellyfin.androidtv.ui.livetv.TvManager.getAllChannels()
		return isStation(channels.firstOrNull { it.id == channelId })
	}

	// ---- Loading ----

	/** Reads this person's Stingray data from the server. Quietly does nothing without Stingray Server. */
	suspend fun refresh(api: ApiClient) {
		features = StingrayServer.features(api)
		if (features.isEmpty()) {
			settings = JsonObject(emptyMap()); hiddenIds = emptySet(); otherLocals = emptySet(); localIds = emptySet(); teamIds = emptySet()
			return
		}
		settings = if (has("userprefs")) StingrayServer.get(api, "/Stingray/UserPrefs/settings") as? JsonObject ?: JsonObject(emptyMap()) else JsonObject(emptyMap())
		hiddenIds = if (has("userprefs")) StingrayServer.strings(StingrayServer.get(api, "/Stingray/UserPrefs/hiddenChannels")).map(::normalId).toSet() else emptySet()
		otherLocals = if (has("locals-hidden") && !settingOn("stingray.showAllLocals"))
			StingrayServer.strings(StingrayServer.get(api, "/Stingray/Locals/Hidden")).map(::normalId).toSet() else emptySet()
		val toggles = toggles()
		localIds = if (has("locals") && toggles.any { it.equals(LOCAL, true) })
			StingrayServer.strings(StingrayServer.get(api, "/Stingray/Locals/Channels")).map(::normalId).toSet() else emptySet()
		teamIds = if (has("teams") && toggles.any { it.equals(MY_TEAMS, true) })
			StingrayServer.get(api, "/Stingray/Teams/Games?hours=24").objects().mapNotNull { it.string("ChannelId") }.map(::normalId).toSet() else emptySet()
	}

	/** Hides a channel on every TV (Stingray Server's userprefs). */
	suspend fun hide(api: ApiClient, channelId: java.util.UUID): Boolean {
		val current = StingrayServer.strings(StingrayServer.get(api, "/Stingray/UserPrefs/hiddenChannels")).map(::normalId).toMutableSet()
		current.add(normalId(channelId))
		val body = kotlinx.serialization.json.JsonArray(current.map { JsonPrimitive(it) }).toString()
		val ok = StingrayServer.post(api, "/Stingray/UserPrefs/hiddenChannels", body) != null
		if (ok) hiddenIds = current
		return ok
	}

	private fun tagsOf(channel: BaseItemDto) = channel.tags.orEmpty().map { it.lowercase() }

	/** The channels this person sees at all (see the class notes). Also notes the channel groups among them. */
	fun visible(channels: Collection<BaseItemDto>): List<BaseItemDto> {
		val hiddenTags = hiddenTags
		val showAdult = showAdult
		val noAdult = isOn(NO_ADULT)
		val noStations = isOn(NO_STATIONS)
		val adultOnly = adultOnly
		val list = channels.filter { channel ->
			val id = normalId(channel.id)
			val tags = tagsOf(channel)
			id !in hiddenIds && id !in otherLocals &&
				(if (adultOnly) "adult" in tags else showAdult && !noAdult || "adult" !in tags) &&
				!(noStations && STATIONS_TAG in tags) &&
				tags.none { it in hiddenTags }
		}
		groups = list.flatMap { it.tags.orEmpty() }
			.filterNot { it.equals("adult", true) || it.equals(IGNORED_TAG, true) || it.equals(STATIONS_TAG, true) }
			.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }
		return list
	}

	/** Whether this person doesn't see a channel (by id and tags), for lists outside the guide such as Networks. */
	fun hiddenHere(id: String, tags: List<String>): Boolean {
		val lower = tags.map { it.lowercase() }
		val nid = normalId(id)
		return nid in hiddenIds || nid in otherLocals || (!showAdult && "adult" in lower) || lower.any { it in hiddenTags }
	}

	/** Whether a channel matches one of the channel toggles that are on. */
	fun matches(channel: BaseItemDto): Boolean {
		val id = normalId(channel.id)
		val tags = tagsOf(channel)
		return toggles().any { toggle ->
			when {
				toggle.equals(FAVORITES, true) -> channel.userData?.isFavorite == true
				toggle.equals(LOCAL, true) -> id in localIds
				toggle.equals(MY_TEAMS, true) -> id in teamIds
				toggle.equals(STATIONS, true) -> STATIONS_TAG in tags
				toggle.startsWith(TAG_PREFIX, true) -> toggle.substring(TAG_PREFIX.length).lowercase() in tags
				else -> false
			}
		}
	}

	/**
	 * Whether a channel's own group matches a programme-category filter that's on (News, Sports, Kids, Movies). Jellyfin's
	 * filters look only at what's airing, so a 24-hour news channel showing a "Special" (CNN on New Year's Eve) dropped
	 * out of News for the day; a channel in the matching group now shows whole, as a channel toggle does.
	 */
	fun inCategoryGroup(channel: BaseItemDto, news: Boolean, sports: Boolean, kids: Boolean, movies: Boolean): Boolean {
		if (!(news || sports || kids || movies)) return false
		val tags = tagsOf(channel)
		return (news && "news" in tags) ||
			(sports && ("sports" in tags || "regional sports" in tags)) ||
			(kids && "kids & family" in tags) ||
			(movies && "movies & premium" in tags)
	}

	/** The channel toggles that are on, for the guide's status line. */
	fun describe(): String = toggles().mapNotNull { toggle ->
		when {
			toggle.equals(FAVORITES, true) -> "favourites"
			toggle.equals(LOCAL, true) -> "local"
			toggle.equals(MY_TEAMS, true) -> "my teams"
			toggle.equals(STATIONS, true) -> "stations"
			toggle.equals(NO_STATIONS, true) -> "no stations"
			toggle.startsWith(TAG_PREFIX, true) -> toggle.substring(TAG_PREFIX.length)
			else -> null
		}
	}.let { if (adultOnly) it + "adult only" else it }.joinToString(", ")
}
