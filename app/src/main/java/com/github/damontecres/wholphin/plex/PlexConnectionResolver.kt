package com.github.damontecres.wholphin.plex

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import timber.log.Timber
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Plex servers are saved with the address that worked when the user signed in. That address may be the server's
 * internet address even when the device is on the same network as the server (or the other way around later on).
 *
 * The first time the app talks to a Plex server after starting, this asks plex.tv for the server's current addresses
 * and switches to the best one that answers: local first, then internet, then Plex's relay.
 * The saved address stays the server's identity in the app; only where requests are sent changes.
 */
class PlexConnectionResolver(
    private val client: PlexClient,
    private val store: PlexLocalStore,
) {
    private class Pending(
        val future: CompletableFuture<String>,
        val startedAt: Long = System.currentTimeMillis(),
    )

    private val resolved = ConcurrentHashMap<String, Pending>()
    private val executor = Executors.newCachedThreadPool()

    /**
     * The address to send requests to for a saved server address. Waits a short time for the check that runs at
     * startup, then uses the saved address until the check finishes.
     */
    fun effectiveBase(savedBase: String): String {
        val pending =
            resolved.computeIfAbsent(savedBase) {
                Pending(CompletableFuture.supplyAsync({ resolve(savedBase) }, executor))
            }
        if (pending.future.isDone) return pending.future.getNow(savedBase)
        val remaining = MAX_WAIT_MS - (System.currentTimeMillis() - pending.startedAt)
        if (remaining <= 0) return savedBase
        return try {
            pending.future.get(remaining, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            savedBase
        }
    }

    /** Record that an address was just confirmed to work, eg during sign in */
    fun markResolved(
        savedBase: String,
        base: String,
    ) {
        resolved[savedBase] = Pending(CompletableFuture.completedFuture(base))
    }

    /**
     * A request failed. If it looks like the address is no longer reachable, check the addresses again on the next request.
     */
    fun onRequestFailed(
        savedBase: String,
        ex: Exception,
    ) {
        val unreachable =
            ex is ConnectException || ex is UnknownHostException || ex is NoRouteToHostException ||
                (ex is InterruptedIOException && ex.message?.contains("timeout", true) == true)
        val pending = resolved[savedBase]
        if (unreachable && pending != null && pending.future.isDone) {
            Timber.i("Plex server %s unreachable, will check its addresses again", savedBase)
            resolved.remove(savedBase, pending)
        }
    }

    private fun resolve(savedBase: String): String {
        val serverToken = PlexSessionCache.tokens[savedBase] ?: store.tokenFor(savedBase)
        val accountToken = store.accountTokenFor(savedBase) ?: serverToken
        var machineId = store.machineIdFor(savedBase) ?: PlexSessionCache.machineIds[savedBase]

        // Fresh addresses from plex.tv, or the last known ones if plex.tv can't be reached (eg no internet, but the LAN works)
        val fresh =
            try {
                if (accountToken == null) {
                    null
                } else {
                    val text =
                        client.execute(
                            "GET",
                            client.url(PlexAuthService.PLEX_TV, "/api/v2/resources", RESOURCE_PARAMS),
                            accountToken,
                            timeoutSeconds = 5,
                        )
                    val servers = parsePlexResources(text)
                    servers.firstOrNull { machineId != null && it.clientIdentifier == machineId }
                        ?: servers.firstOrNull { res -> res.connections.any { it.uri.trimEnd('/') == savedBase } }
                }
            } catch (ex: Exception) {
                Timber.w("Could not get Plex server addresses from plex.tv: %s", ex.message)
                null
            }
        if (fresh != null) {
            machineId = fresh.clientIdentifier.ifBlank { null } ?: machineId
            store.rememberServerInfo(savedBase, machineId, null, fresh.connections)
        }
        val connections = fresh?.connections ?: store.connectionsFor(savedBase)
        if (connections.isEmpty()) return savedBase

        val best = pickBestConnection(client, connections, serverToken, machineId, timeoutSeconds = 3)
        if (best != null && best != savedBase) {
            Timber.i("Plex: using %s instead of saved address %s", best, savedBase)
        }
        return best ?: savedBase
    }

    companion object {
        /** How long requests wait for the startup check before falling back to the saved address */
        const val MAX_WAIT_MS = 4000L

        val RESOURCE_PARAMS = mapOf("includeHttps" to "1", "includeRelay" to "1", "includeIPv6" to "1")
    }
}

/**
 * The URIs to try for a connection. Local connections also get a plain http://ip:port address, which works when
 * the router blocks plex.direct names that point to private addresses ("DNS rebinding protection").
 */
fun PlexConnection.candidateUris(): List<String> =
    buildList {
        add(uri.trimEnd('/'))
        if (local && !relay && address != null && port != null) {
            val host = if (address.contains(':')) "[$address]" else address
            add("http://$host:$port")
        }
    }

/**
 * Try all addresses of a server at the same time and return the best one that answers:
 * local before internet before relay. Doesn't wait for slower, lower ranked addresses.
 */
fun pickBestConnection(
    client: PlexClient,
    connections: List<PlexConnection>,
    token: String?,
    machineId: String?,
    timeoutSeconds: Long,
): String? =
    runBlocking {
        // Separate scope so returning early doesn't wait for the slower probes to time out
        val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ranked =
            connections
                .sortedWith(compareBy({ it.relay }, { !it.local }))
                .flatMap { it.candidateUris() }
                .distinct()
        val probes =
            ranked.map { uri ->
                uri to
                    probeScope.async {
                        try {
                            val id = client.get(uri, token, "/identity", timeoutSeconds = timeoutSeconds).str("machineIdentifier")
                            machineId == null || id == null || id == machineId
                        } catch (ex: Exception) {
                            Timber.d("Plex connection %s failed: %s", uri, ex.message)
                            false
                        }
                    }
            }
        for ((uri, probe) in probes) {
            if (probe.await()) {
                probes.forEach { it.second.cancel() }
                return@runBlocking uri
            }
        }
        null
    }

internal fun parsePlexResources(text: String): List<PlexServerResource> {
    val arr = plexJson.parseToJsonElement(text) as? JsonArray ?: return emptyList()
    return arr
        .mapNotNull { it as? JsonObject }
        .filter { it.str("provides")?.split(',')?.contains("server") == true }
        .map { res ->
            PlexServerResource(
                name = res.str("name") ?: "Plex Media Server",
                clientIdentifier = res.str("clientIdentifier") ?: "",
                accessToken = res.str("accessToken"),
                owned = res.bool("owned") == true,
                connections = res.arr("connections").mapNotNull { it.toPlexConnection() },
            )
        }
}

internal fun JsonObject.toPlexConnection(): PlexConnection? {
    val uri = str("uri") ?: return null
    return PlexConnection(
        uri = uri,
        local = bool("local") == true,
        relay = bool("relay") == true,
        address = str("address"),
        port = int("port"),
    )
}
