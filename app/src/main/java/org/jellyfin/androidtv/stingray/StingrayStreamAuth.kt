package org.jellyfin.androidtv.stingray

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder

/**
 * Signs the player's stream requests in. Upstream relies on Jellyfin serving /Videos/.../stream to anyone who knows
 * the address; Stingray Server's stream guard (on by default) refuses that (401), which stopped Live TV and other
 * playback in this app. The player now sends the same sign-in as every other request, and only to this server: the
 * token never goes to any other host.
 */
class StingrayStreamAuth(private val api: ApiClient) : Interceptor {
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val token = api.accessToken
		val base = api.baseUrl?.toHttpUrlOrNull()
		if (token.isNullOrBlank() || base == null || request.header("Authorization") != null ||
			request.url.host != base.host || request.url.port != base.port
		) return chain.proceed(request)

		val header = AuthorizationHeaderBuilder.buildHeader(
			api.clientInfo.name,
			api.clientInfo.version,
			api.deviceInfo.id,
			api.deviceInfo.name,
			token,
		)
		return chain.proceed(request.newBuilder().header("Authorization", header).build())
	}
}
