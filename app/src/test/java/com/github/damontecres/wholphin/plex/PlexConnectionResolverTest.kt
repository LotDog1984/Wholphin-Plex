package com.github.damontecres.wholphin.plex

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket

class PlexConnectionResolverTest {
    private val servers = mutableListOf<HttpServer>()
    private val client = PlexClient(PlexClient.defaultHttpClient(), PlexClientInfo("test-client", "Test"))

    @After
    fun tearDown() {
        servers.forEach { it.stop(0) }
    }

    /** A fake Plex server answering /identity, optionally slowly */
    private fun fakeServer(
        machineId: String,
        delayMs: Long = 0,
    ): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/identity") { exchange ->
            Thread.sleep(delayMs)
            val body = """{"MediaContainer":{"machineIdentifier":"$machineId"}}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        servers.add(server)
        return "http://127.0.0.1:${server.address.port}"
    }

    /** An address where nothing is listening */
    private fun closedAddress(): String {
        val port = ServerSocket(0).use { it.localPort }
        return "http://127.0.0.1:$port"
    }

    @Test
    fun prefers_local_even_when_internet_answers_first() {
        val local = fakeServer("abc", delayMs = 500)
        val remote = fakeServer("abc")
        val best =
            pickBestConnection(
                client,
                listOf(PlexConnection(remote, local = false, relay = false), PlexConnection(local, local = true, relay = false)),
                "token",
                "abc",
                timeoutSeconds = 3,
            )
        assertEquals(local, best)
    }

    @Test
    fun falls_back_to_internet_when_local_unreachable() {
        val remote = fakeServer("abc")
        val best =
            pickBestConnection(
                client,
                listOf(PlexConnection(closedAddress(), local = true, relay = false), PlexConnection(remote, local = false, relay = false)),
                "token",
                "abc",
                timeoutSeconds = 3,
            )
        assertEquals(remote, best)
    }

    @Test
    fun relay_is_last_resort() {
        val relay = fakeServer("abc")
        val remote = fakeServer("abc", delayMs = 300)
        val best =
            pickBestConnection(
                client,
                listOf(PlexConnection(relay, local = false, relay = true), PlexConnection(remote, local = false, relay = false)),
                "token",
                "abc",
                timeoutSeconds = 3,
            )
        assertEquals(remote, best)
    }

    @Test
    fun skips_a_different_server() {
        val other = fakeServer("someone-else")
        val best = pickBestConnection(client, listOf(PlexConnection(other, local = true, relay = false)), "token", "abc", timeoutSeconds = 3)
        assertNull(best)
    }

    @Test
    fun uses_plain_ip_address_when_plex_direct_name_fails() {
        val local = fakeServer("abc")
        val port = local.substringAfterLast(':').toInt()
        val connection =
            PlexConnection(
                uri = "https://127-0-0-1.invalid-hash.plex.direct.invalid:$port",
                local = true,
                relay = false,
                address = "127.0.0.1",
                port = port,
            )
        val best = pickBestConnection(client, listOf(connection), "token", "abc", timeoutSeconds = 3)
        assertEquals(local, best)
    }

    @Test
    fun does_not_wait_for_slow_lower_ranked_addresses() {
        val local = fakeServer("abc")
        val slowRemote = fakeServer("abc", delayMs = 2500)
        val start = System.currentTimeMillis()
        val best =
            pickBestConnection(
                client,
                listOf(PlexConnection(local, local = true, relay = false), PlexConnection(slowRemote, local = false, relay = false)),
                "token",
                "abc",
                timeoutSeconds = 3,
            )
        assertEquals(local, best)
        assertTrue("took ${System.currentTimeMillis() - start}ms", System.currentTimeMillis() - start < 2000)
    }

    @Test
    fun connections_parse_from_plex_tv_resources() {
        val text =
            """[{"name":"Home","clientIdentifier":"abc","provides":"server","accessToken":"t","owned":true,
               "connections":[{"uri":"https://192-168-1-5.h.plex.direct:32400","address":"192.168.1.5","port":32400,"local":true,"relay":false}]},
               {"name":"Phone","clientIdentifier":"p","provides":"player"}]"""
        val servers = parsePlexResources(text)
        assertEquals(1, servers.size)
        val conn = servers[0].connections.single()
        assertEquals(listOf("https://192-168-1-5.h.plex.direct:32400", "http://192.168.1.5:32400"), conn.candidateUris())
    }
}
