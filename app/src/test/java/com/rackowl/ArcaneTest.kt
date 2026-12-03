package com.rackowl

import com.rackowl.data.Service
import com.rackowl.data.Settings
import com.rackowl.data.SourceConfig
import com.rackowl.data.SourceType
import com.rackowl.integrations.Integrations
import com.rackowl.net.ContainerControl
import com.rackowl.net.Containers
import com.rackowl.net.Http
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Source et tuile Arcane contre un faux serveur (formes JSON de l'API Arcane 3.x). */
class ArcaneTest {
    private val envs = """{"success":true,"data":[
        {"id":"0","name":"Local Docker","apiUrl":"http://localhost:3553","status":"online","enabled":true},
        {"id":"abc","name":"nas","apiUrl":"http://192.168.1.50:3553","status":"online","enabled":true,"agentHost":{"hostname":"nas"}},
        {"id":"off","name":"old","apiUrl":"http://192.168.1.60:3553","status":"offline","enabled":true},
        {"id":"dis","name":"disabled","apiUrl":"http://192.168.1.70:3553","status":"online","enabled":false}
    ],"pagination":{"totalItems":4,"hasNextPage":false}}"""

    private val localContainers = """{"success":true,"data":[
        {"id":"c1","names":["/jellyfin"],"image":"jellyfin/jellyfin:10.9","state":"running",
         "ports":[{"privatePort":8096,"publicPort":8096,"type":"tcp"},{"privatePort":7359,"publicPort":7359,"type":"udp"}],
         "labels":{"homepage.name":"Films"}}
    ],"pagination":{"hasNextPage":false}}"""

    private val nasContainers = """{"success":true,"data":[
        {"id":"c2","names":["/sonarr"],"image":"lscr.io/linuxserver/sonarr:latest","state":"exited",
         "ports":[{"privatePort":8989,"publicPort":8989,"type":"tcp"}],"labels":{}}
    ],"pagination":{"hasNextPage":false}}"""

    /** Faux Arcane ; [legacy] = routes /api/environments (Arcane < 3.0). */
    private fun server(legacy: Boolean, calls: MutableList<String>): MockWebServer {
        val prefix = if (legacy) "/api/environments" else "/api/agents"
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls += "${request.method} ${request.requestUrl!!.encodedPath}?${request.requestUrl!!.encodedQuery.orEmpty()}"
                if (request.getHeader("X-API-Key") != "arc_key") return MockResponse().setResponseCode(401).setBody("""{"title":"Unauthorized","status":401,"detail":"invalid API key"}""")
                val body = when (request.requestUrl!!.encodedPath) {
                    prefix -> envs
                    "$prefix/0/containers" -> localContainers
                    "$prefix/abc/containers" -> nasContainers
                    "$prefix/abc/containers/c2" -> """{"success":true,"data":{"message":"ok"}}"""
                    "$prefix/0/containers/counts" -> """{"success":true,"data":{"runningContainers":5,"stoppedContainers":1,"totalContainers":6,"unhealthyContainers":1,"updatesAvailable":2}}"""
                    "$prefix/abc/containers/counts" -> """{"success":true,"data":{"runningContainers":3,"stoppedContainers":0,"totalContainers":3,"unhealthyContainers":0,"updatesAvailable":0}}"""
                    "$prefix/0/projects/counts" -> """{"success":true,"data":{"runningProjects":2,"stoppedProjects":1,"totalProjects":3,"updatesAvailable":1}}"""
                    "$prefix/abc/projects/counts" -> """{"success":true,"data":{"runningProjects":1,"stoppedProjects":0,"totalProjects":1,"updatesAvailable":0}}"""
                    else -> return MockResponse().setResponseCode(404).setBody("""{"title":"Not Found","status":404}""")
                }
                return MockResponse().setBody(body)
            }
        }
        server.start()
        return server
    }

    private fun settings(url: String) = Settings(sources = listOf(SourceConfig(id = "src1", type = SourceType.ARCANE, name = "Arcane", url = url, key = "arc_key")))

    private fun pickHosts(legacy: Boolean) = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val server = server(legacy, calls)
        try {
            val url = server.url("/").toString().trimEnd('/')
            val r = Containers.hosts(Http(false), settings(url), describe = { it.message.orEmpty() })
            assertTrue(r.errors.toString(), r.errors.isEmpty())
            // Environnements hors ligne et désactivés ignorés.
            assertEquals(listOf("Local Docker", "nas"), r.hosts.map { it.name })
            val local = r.hosts[0]
            assertEquals("arcane:src1:Local Docker", local.key)
            assertEquals(SourceType.ARCANE, local.sourceType)
            // Environnement local : l'hôte de l'URL d'Arcane (hostOf écarte localhost, d'où le même calcul ici).
            assertEquals(Containers.hostOf(url), local.detectedIp)
            assertEquals(listOf(8096 to 8096), local.containers.single().ports)
            assertTrue(local.containers.single().running)
            val nas = r.hosts[1]
            assertEquals("192.168.1.50", nas.detectedIp)
            assertEquals("sonarr", nas.containers.single().name)

            val svc = Containers.toService(nas.containers.single(), nas, nas.detectedIp, "http")
            assertEquals("nas", svc.containerHost)
            assertEquals("src1", svc.containerSource)
            assertEquals("http://192.168.1.50:8989", svc.url)
        } finally {
            server.shutdown()
        }
    }

    @Test fun pickHostsFromArcane() = pickHosts(legacy = false)

    @Test fun pickHostsFromLegacyArcane() = pickHosts(legacy = true)

    @Test
    fun containerStateAndRestart() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val server = server(false, calls)
        try {
            val s = settings(server.url("/").toString())
            val svc = Service(name = "Sonarr", url = "http://192.168.1.50:8989", container = "sonarr", containerSource = "src1", containerHost = "nas")
            assertTrue(ContainerControl.canControl(svc, s))
            assertEquals("exited", ContainerControl.state(Http(false), s, svc))
            ContainerControl.run(Http(false), s, svc, ContainerControl.Action.RESTART)
            assertTrue(calls.toString(), calls.contains("POST /api/agents/abc/containers/c2?action=restart"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun tileSumsOnlineEnvironments() = runBlocking {
        val server = server(false, CopyOnWriteArrayList())
        try {
            val s = Service(name = "Arcane", url = server.url("/").toString(), widget = "arcane", apiKey = "arc_key")
            val d = Integrations.byId("arcane")!!.fetch(Http(false), s)
            assertEquals(listOf("8 / 9", "3 / 4", "1", "3", "2 / 3"), d.stats.map { it.value })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun rejectedKeyIsReadable() = runBlocking {
        val server = server(false, CopyOnWriteArrayList())
        try {
            val e = runCatching { com.rackowl.net.Arcane.summary(Http(false), server.url("/").toString(), "wrong") }.exceptionOrNull()
            assertEquals("invalid API key (HTTP 401)", e?.message)
        } finally {
            server.shutdown()
        }
    }
}
