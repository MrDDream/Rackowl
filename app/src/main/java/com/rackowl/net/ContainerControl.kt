package com.rackowl.net

import com.rackowl.data.Service
import com.rackowl.ui.t
import com.rackowl.data.Settings
import com.rackowl.data.SourceConfig
import com.rackowl.data.SourceType

/** État et actions (démarrer, redémarrer, arrêter) sur le conteneur d'un service, via Docker, Komodo ou Arcane. */
object ContainerControl {
    enum class Action(val docker: String, val komodo: String) {
        START("start", "StartContainer"),
        RESTART("restart", "RestartContainer"),
        STOP("stop", "StopContainer");

        val label: String get() = when (this) {
            START -> t("Start", "Démarrer")
            RESTART -> t("Restart", "Redémarrer")
            STOP -> t("Stop", "Arrêter")
        }
    }

    /** La source qui gère le conteneur : celle mémorisée, sinon la seule source Docker/Komodo/Arcane. */
    fun sourceFor(s: Service, settings: Settings): SourceConfig? {
        if (s.container == null) return null
        val candidates = settings.sources.filter { it.type in Containers.CONTAINER_SOURCES }
        return candidates.firstOrNull { it.id == s.containerSource } ?: candidates.singleOrNull()
    }

    /** Pilotable : par une source Docker / Komodo / Arcane, sinon par Dozzle si ses actions sont activées. */
    fun canControl(s: Service, settings: Settings) = s.container != null && (sourceFor(s, settings) != null || settings.dozzleUrl.isNotBlank())

    /** Nom affiché du serveur du conteneur. */
    fun serverName(s: Service, settings: Settings) = s.containerHost ?: sourceFor(s, settings)?.name ?: "Dozzle".takeIf { settings.dozzleUrl.isNotBlank() }

    private suspend fun dozzleContainer(http: Http, settings: Settings, s: Service): Pair<Dozzle, Dozzle.Container> {
        val dozzle = Dozzle(http, settings.dozzleUrl, settings.dozzleUser, settings.dozzlePassword)
        val hosts = dozzle.hosts()
        val c = dozzle.containers().firstOrNull { it.name == s.container && (s.containerHost == null || hosts[it.host]?.name.equals(s.containerHost, true)) }
            ?: dozzle.containers().firstOrNull { it.name == s.container }
            ?: throw HttpException(404, t("Container ${s.container} not found in Dozzle", "Conteneur ${s.container} introuvable dans Dozzle"))
        return dozzle to c
    }

    private fun komodoHeaders(src: SourceConfig) = mapOf("x-api-key" to src.key.trim(), "x-api-secret" to src.secret.trim())

    private fun komodoError(r: HttpResponse): Nothing =
        throw HttpException(r.code, runCatching { r.json()["error"].str }.getOrNull()?.let { "$it (HTTP ${r.code})" } ?: "HTTP ${r.code}")

    private suspend fun komodoContainers(http: Http, src: SourceConfig): List<kotlinx.serialization.json.JsonElement> {
        var r = http.postJson(join(src.url, "/read/ListAllContainers"), """{"limit":0}""", komodoHeaders(src))
        if (!r.ok) r = http.postJson(join(src.url, "/read/ListAllDockerContainers"), "{}", komodoHeaders(src))
        if (!r.ok) komodoError(r)
        return r.json().arr
    }

    /** Serveur Komodo du conteneur : celui mémorisé, sinon retrouvé par le nom du conteneur. */
    private suspend fun komodoServer(http: Http, src: SourceConfig, s: Service): String =
        s.containerHost ?: komodoContainers(http, src).firstOrNull { it["name"].str == s.container }?.let { it["server_name"].str ?: it["server_id"].str }
            ?: throw HttpException(404, t("Container ${s.container} not found in Komodo", "Conteneur ${s.container} introuvable dans Komodo"))

    /**
     * Conteneur Arcane du service : (id d'environnement, conteneur). Cherché dans l'environnement
     * mémorisé, sinon dans tous les environnements en ligne.
     */
    private suspend fun arcaneContainer(http: Http, src: SourceConfig, s: Service): Pair<String, kotlinx.serialization.json.JsonElement>? {
        val envs = Arcane.environments(http, src.url, src.key).filter { it.online }
        val targets = s.containerHost?.let { host -> envs.filter { it.name.equals(host, true) }.ifEmpty { envs } } ?: envs
        for (env in targets) {
            Arcane.containers(http, src.url, src.key, env.id).firstOrNull { Arcane.nameOf(it) == s.container }?.let { return env.id to it }
        }
        return null
    }

    /** État Docker du conteneur (« running », « exited »…), ou null s'il est introuvable. */
    suspend fun state(http: Http, settings: Settings, s: Service): String? {
        val src = sourceFor(s, settings) ?: return if (s.container != null && settings.dozzleUrl.isNotBlank()) dozzleContainer(http, settings, s).second.state else null
        val name = s.container ?: return null
        return when (src.type) {
            SourceType.DOCKER -> http.getJson(join(Docker.normalize(src.url), "/containers/$name/json"))["State"]["Status"].str
            SourceType.KOMODO -> komodoContainers(http, src)
                .firstOrNull { it["name"].str == name && (s.containerHost == null || it["server_name"].str == s.containerHost) }
                ?.get("state")?.str?.lowercase()
            SourceType.ARCANE -> arcaneContainer(http, src, s)?.second?.get("state")?.str?.lowercase()
            SourceType.GLANCES -> null
        }
    }

    suspend fun run(http: Http, settings: Settings, s: Service, action: Action) {
        val src = sourceFor(s, settings)
        if (src == null && s.container != null && settings.dozzleUrl.isNotBlank()) {
            val (dozzle, c) = dozzleContainer(http, settings, s)
            dozzle.action(c, action.docker)
            return
        }
        src ?: throw HttpException(0, t("No Docker, Komodo or Arcane source for this container", "Aucune source Docker, Komodo ou Arcane pour ce conteneur"))
        val name = s.container ?: return
        when (src.type) {
            SourceType.DOCKER -> {
                val r = http.request(join(Docker.normalize(src.url), "/containers/$name/${action.docker}"), "POST")
                // 304 = déjà dans l'état demandé.
                if (r.code !in 200..299 && r.code != 304) throw HttpException(r.code, t("Docker rejected the action (HTTP ${r.code})", "Action refusée par Docker (HTTP ${r.code})"))
            }
            SourceType.KOMODO -> {
                val server = komodoServer(http, src, s)
                val body = """{"server":${q(server)},"container":${q(name)}}"""
                val r = http.postJson(join(src.url, "/execute/${action.komodo}"), body, komodoHeaders(src))
                if (!r.ok) komodoError(r)
            }
            SourceType.ARCANE -> {
                val (envId, c) = arcaneContainer(http, src, s)
                    ?: throw HttpException(404, t("Container $name not found in Arcane", "Conteneur $name introuvable dans Arcane"))
                Arcane.action(http, src.url, src.key, envId, c["id"].str ?: name, action.docker)
            }
            SourceType.GLANCES -> throw HttpException(0, t("Glances can’t control containers", "Glances ne pilote pas les conteneurs"))
        }
    }

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
