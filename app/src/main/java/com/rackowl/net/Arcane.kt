package com.rackowl.net

import com.rackowl.ui.t
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Client de l'API REST d'Arcane (https://getarcane.app), authentifiée par l'en-tête X-API-Key.
 *
 * Les « environnements » d'Arcane sont des hôtes Docker : `0` est le Docker local du Manager,
 * les autres sont des agents distants. Arcane ≥ 3.0 les expose sous /api/agents, les versions
 * antérieures sous /api/environments : le préfixe est détecté à la lecture de la liste.
 */
object Arcane {
    const val LOCAL_ID = "0"

    data class Env(
        val id: String,
        val name: String,
        val online: Boolean,
        val apiUrl: String,
        val hostname: String?,
        val publicIp: String?,
    )

    data class Counts(val running: Long, val total: Long, val unhealthy: Long, val updates: Long)

    /** Préfixe d'API par URL d'Arcane : « agents » (≥ 3.0) ou « environments » (avant). */
    private val prefixes = ConcurrentHashMap<String, String>()

    fun headers(key: String) = mapOf("X-API-Key" to key.trim(), "Accept" to "application/json")

    private fun base(url: String) = url.trim().trimEnd('/')

    /** Erreur lisible : détail Huma, « error » ou « message » du corps JSON, avec le code HTTP. */
    fun error(r: HttpResponse): HttpException {
        val j = runCatching { r.json() }.getOrNull()
        val msg = j["detail"].str ?: j["error"].str ?: j["message"].str ?: j["title"].str
        return HttpException(r.code, if (msg.isNullOrBlank()) "HTTP ${r.code}" else "$msg (HTTP ${r.code})")
    }

    private fun isApiPage(r: HttpResponse) = r.ok && runCatching { r.json() is JsonObject && r.json()["data"] != null }.getOrDefault(false)

    /** Liste des environnements actifs ; détecte au passage le préfixe d'API. */
    suspend fun environments(http: Http, url: String, key: String): List<Env> {
        val b = base(url)
        val h = headers(key)
        val known = prefixes[b]
        var r = http.request(join(b, "/api/${known ?: "agents"}?start=0&limit=100"), headers = h)
        if (known == null) {
            if (isApiPage(r)) prefixes[b] = "agents"
            else if (r.code == 404 || (r.ok && !isApiPage(r))) {
                val legacy = http.request(join(b, "/api/environments?start=0&limit=100"), headers = h)
                if (isApiPage(legacy)) prefixes[b] = "environments"
                r = legacy
            }
        }
        if (!r.ok) throw error(r)
        return r.json()["data"].arr
            .filter { it["enabled"].bool != false && it["localDockerEnabled"].bool != false }
            .map { e ->
                val host = e["agentHost"]
                Env(
                    id = e["id"].str.orEmpty(),
                    name = e["name"].str?.takeIf { it.isNotBlank() } ?: e["id"].str.orEmpty(),
                    online = e["status"].str.equals("online", true),
                    apiUrl = e["apiUrl"].str.orEmpty(),
                    hostname = host["hostname"].str?.takeIf { it.isNotBlank() },
                    publicIp = host["publicIp"].str?.takeIf { it.isNotBlank() },
                )
            }
    }

    private suspend fun prefix(http: Http, url: String, key: String): String =
        prefixes[base(url)] ?: run { environments(http, url, key); prefixes[base(url)] ?: "agents" }

    private suspend fun envPath(http: Http, url: String, key: String, envId: String, path: String) =
        join(base(url), "/api/${prefix(http, url, key)}/${urlEncode(envId)}$path")

    /** Tous les conteneurs d'un environnement (pages de 200). */
    suspend fun containers(http: Http, url: String, key: String, envId: String): List<JsonElement> {
        val all = mutableListOf<JsonElement>()
        var start = 0
        while (true) {
            val r = http.request(envPath(http, url, key, envId, "/containers?start=$start&limit=200"), headers = headers(key))
            if (!r.ok) throw error(r)
            val j = r.json()
            val page = j["data"].arr
            all += page
            start += page.size
            if (page.isEmpty() || j["pagination"]["hasNextPage"].bool != true) break
        }
        return all
    }

    /** Compteurs d'un environnement : [kind] = « containers » ou « projects ». */
    suspend fun counts(http: Http, url: String, key: String, envId: String, kind: String): Counts {
        val r = http.request(envPath(http, url, key, envId, "/$kind/counts"), headers = headers(key))
        if (!r.ok) throw error(r)
        val d = r.json().let { it["data"] ?: it }
        val k = if (kind == "projects") "Projects" else "Containers"
        return Counts(
            running = d["running$k"].long ?: 0,
            total = d["total$k"].long ?: 0,
            unhealthy = d["unhealthy$k"].long ?: 0,
            updates = d["updatesAvailable"].long ?: 0,
        )
    }

    /** Démarre, redémarre ou arrête un conteneur ([action] = « start », « restart », « stop »). */
    suspend fun action(http: Http, url: String, key: String, envId: String, containerId: String, action: String) {
        val r = http.request(envPath(http, url, key, envId, "/containers/${urlEncode(containerId)}?action=$action"), "POST", headers(key))
        if (!r.ok) throw error(r)
    }

    /** Nom d'un conteneur tel que renvoyé par Arcane (« names[0] » sans « / »). */
    fun nameOf(c: JsonElement): String = (c["names"][0].str ?: c["name"].str).orEmpty().trimStart('/')

    /** Test de connexion : nombre d'environnements et de conteneurs. */
    suspend fun summary(http: Http, url: String, key: String): String {
        val envs = environments(http, url, key)
        val containers = envs.filter { it.online }.sumOf { runCatching { counts(http, url, key, it.id, "containers").total }.getOrDefault(0) }
        return t("${envs.size} environments · $containers containers", "${envs.size} environnements · $containers conteneurs")
    }

    private fun urlEncode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
