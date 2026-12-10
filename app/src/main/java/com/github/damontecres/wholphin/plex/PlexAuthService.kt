package com.github.damontecres.wholphin.plex

import com.github.damontecres.wholphin.data.CurrentUser
import com.github.damontecres.wholphin.data.JellyfinServerDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import timber.log.Timber
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton

data class PlexPin(
    val id: Long,
    val code: String,
)

data class PlexAccount(
    val id: String,
    val username: String,
    val token: String,
)

data class PlexConnection(
    val uri: String,
    val local: Boolean,
    val relay: Boolean,
    val address: String? = null,
    val port: Int? = null,
)

data class PlexServerResource(
    val name: String,
    val clientIdentifier: String,
    val accessToken: String?,
    val owned: Boolean,
    val connections: List<PlexConnection>,
)

/**
 * Signing in to plex.tv and adding Plex servers to the app
 */
@Singleton
class PlexAuthService
    @Inject
    constructor(
        private val shim: PlexJellyfinShim,
        private val serverRepository: ServerRepository,
        private val serverDao: JellyfinServerDao,
    ) {
        private val client get() = shim.client

        private fun plexTv(
            method: String,
            path: String,
            token: String?,
            params: Map<String, String?> = emptyMap(),
        ): String = client.execute(method, client.url(PLEX_TV, path, params), token)

        /** Start the PIN based sign in, the user enters the code at https://plex.tv/link */
        suspend fun createPin(): PlexPin =
            withContext(Dispatchers.IO) {
                val obj = plexJson.parseToJsonElement(plexTv("POST", "/api/v2/pins", null, mapOf("strong" to "false"))) as JsonObject
                PlexPin(obj.long("id")!!, obj.str("code")!!)
            }

        /** Returns the auth token once the user has linked the PIN, otherwise null */
        suspend fun checkPin(pin: PlexPin): String? =
            withContext(Dispatchers.IO) {
                val obj = plexJson.parseToJsonElement(plexTv("GET", "/api/v2/pins/${pin.id}", null)) as JsonObject
                obj.str("authToken")
            }

        suspend fun getAccount(token: String): PlexAccount =
            withContext(Dispatchers.IO) {
                val obj = plexJson.parseToJsonElement(plexTv("GET", "/api/v2/user", token)) as JsonObject
                PlexAccount(
                    id = obj.str("id") ?: obj.str("uuid") ?: "unknown",
                    username = obj.str("title") ?: obj.str("username") ?: obj.str("email") ?: "Plex",
                    token = token,
                )
            }

        suspend fun getServers(token: String): List<PlexServerResource> =
            withContext(Dispatchers.IO) {
                parsePlexResources(plexTv("GET", "/api/v2/resources", token, PlexConnectionResolver.RESOURCE_PARAMS))
            }

        /**
         * Try all connections for a server, preferring local, then remote, then relay. Returns the first that responds.
         */
        suspend fun findConnection(
            resource: PlexServerResource,
            token: String,
        ): String? =
            withContext(Dispatchers.IO) {
                pickBestConnection(client, resource.connections, token, resource.clientIdentifier.ifBlank { null }, timeoutSeconds = 6)
            }

        /**
         * Add a Plex server to the app & switch to it
         */
        suspend fun addServer(
            baseUrl: String,
            serverName: String?,
            token: String,
            account: PlexAccount?,
            connections: List<PlexConnection> = emptyList(),
        ): CurrentUser =
            withContext(Dispatchers.IO) {
                val normalized = baseUrl.trim().trimEnd('/').toHttpUrl().toString().trimEnd('/')
                val identity = client.get(normalized, token, "/identity", timeoutSeconds = 10)
                val machineId = identity.str("machineIdentifier") ?: throw IllegalStateException("Not a Plex server: $normalized")
                // Validate the token
                val root = client.get(normalized, token, "/", timeoutSeconds = 10)
                val name = serverName ?: root.str("friendlyName") ?: "Plex"
                PlexSessionCache.machineIds[normalized] = machineId
                PlexSessionCache.tokens[normalized] = token
                shim.store.rememberToken(normalized, token)
                // Saved so the best address can be picked again each time the app starts
                shim.store.rememberServerInfo(normalized, machineId, account?.token, connections)
                shim.connections.markResolved(normalized, normalized)

                val serverId = PlexIds.serverId(machineId)
                val url = PlexUrls.syntheticBaseUrl(normalized)
                // Remove any existing entry for the same server with an old address
                serverDao.getServer(serverId)?.let { existing ->
                    if (existing.server.url != url) {
                        Timber.i("Updating Plex server address for %s", name)
                    }
                }
                val server =
                    JellyfinServer(
                        id = serverId,
                        name = name,
                        url = url,
                        version = PlexJellyfinShim.PLEX_REPORTED_VERSION,
                    )
                val userId = PlexIds.userId(account?.id ?: token)
                val userName = account?.username ?: "Plex"
                shim.store.rememberUser(token, userId, userName)
                serverRepository.addAndChangeServer(server)
                val existingUser = serverDao.getServer(serverId)?.users?.firstOrNull { it.id == userId }
                val user =
                    existingUser?.copy(accessToken = token, lastUsed = ZonedDateTime.now())
                        ?: JellyfinUser(
                            id = userId,
                            name = userName,
                            serverId = serverId,
                            accessToken = token,
                            lastUsed = ZonedDateTime.now(),
                        )
                serverRepository.changeUser(server, user)
            }

        companion object {
            const val PLEX_TV = "https://plex.tv"
            const val LINK_URL = "plex.tv/link"
        }
    }
