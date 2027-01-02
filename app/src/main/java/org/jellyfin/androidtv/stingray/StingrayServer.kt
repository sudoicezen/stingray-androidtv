package org.jellyfin.androidtv.stingray

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL

/**
 * Stingray Server: the optional Jellyfin plugin that gives Stingray its extras (channel groups, local channels, teams,
 * settings that follow the person to every TV...). Every call is made with the signed-in person's own Jellyfin sign-in.
 * Without the plugin (or on an older one) the calls return null and Stingray behaves like Jellyfin's app.
 */
object StingrayServer {
	private val json = Json { ignoreUnknownKeys = true }

	/** GET a Stingray Server path, as JSON; null when the server doesn't answer it. */
	suspend fun get(api: ApiClient, path: String): JsonElement? = request(api, "GET", path, null)

	/** POST to a Stingray Server path; null when the server refuses it. */
	suspend fun post(api: ApiClient, path: String, body: String? = null): JsonElement? = request(api, "POST", path, body)

	/** POST with no body and return the HTTP status (0 when the server can't be reached), and the reply. */
	suspend fun postStatus(api: ApiClient, path: String, readTimeoutMs: Int = 20_000): Pair<Int, JsonElement?> = withContext(Dispatchers.IO) {
		val base = api.baseUrl?.trimEnd('/') ?: return@withContext 0 to null
		val token = api.accessToken ?: return@withContext 0 to null
		runCatching {
			val connection = URL(base + path).openConnection() as HttpURLConnection
			try {
				connection.requestMethod = "POST"
				connection.connectTimeout = 10_000
				connection.readTimeout = readTimeoutMs
				connection.setRequestProperty(
					"Authorization",
					AuthorizationHeaderBuilder.buildHeader(api.clientInfo.name, api.clientInfo.version, api.deviceInfo.id, api.deviceInfo.name, token)
				)
				connection.setRequestProperty("Accept", "application/json")
				val code = connection.responseCode
				val stream = if (code in 200..299) connection.inputStream else connection.errorStream
				val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
				code to (if (text.isBlank()) null else runCatching { json.parseToJsonElement(text) }.getOrNull())
			} finally {
				connection.disconnect()
			}
		}.onFailure { Timber.w(it, "Stingray Server: POST %s failed", path) }.getOrNull() ?: (0 to null)
	}

	/** DELETE a path; true when the server accepted it. */
	suspend fun delete(api: ApiClient, path: String): Boolean = request(api, "DELETE", path, null) != null

	private suspend fun request(api: ApiClient, method: String, path: String, body: String?): JsonElement? = withContext(Dispatchers.IO) {
		val base = api.baseUrl?.trimEnd('/') ?: return@withContext null
		val token = api.accessToken ?: return@withContext null
		runCatching {
			val connection = URL(base + path).openConnection() as HttpURLConnection
			try {
				connection.requestMethod = method
				connection.connectTimeout = 10_000
				connection.readTimeout = 20_000
				connection.setRequestProperty(
					"Authorization",
					AuthorizationHeaderBuilder.buildHeader(
						api.clientInfo.name,
						api.clientInfo.version,
						api.deviceInfo.id,
						api.deviceInfo.name,
						token,
					)
				)
				connection.setRequestProperty("Accept", "application/json")
				if (body != null) {
					connection.doOutput = true
					connection.setRequestProperty("Content-Type", "application/json")
					connection.outputStream.use { it.write(body.toByteArray()) }
				}
				if (connection.responseCode !in 200..299) return@runCatching null
				val text = connection.inputStream.bufferedReader().use { it.readText() }
				if (text.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(text)
			} finally {
				connection.disconnect()
			}
		}.onFailure { Timber.w(it, "Stingray Server: %s %s failed", method, path) }.getOrNull()
	}

	/** The plugin's feature names (from /Stingray/Info); empty without the plugin. */
	suspend fun features(api: ApiClient): Set<String> =
		(get(api, "/Stingray/Info") as? JsonObject)?.get("Features")?.let { strings(it) }?.toSet().orEmpty()

	/** A JSON array of strings as a list (other values are skipped). */
	fun strings(element: JsonElement?): List<String> =
		(element as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

	/** A string member of a JSON object. */
	fun JsonElement?.string(name: String): String? = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.contentOrNull

	/** The objects in a JSON array. */
	fun JsonElement?.objects(): List<JsonObject> = runCatching { this?.jsonArray?.map { it.jsonObject } }.getOrNull() ?: emptyList()

	/** A Jellyfin id, as Stingray Server compares them: lower case, no dashes. */
	fun normalId(id: Any?): String = id.toString().replace("-", "").lowercase()
}
