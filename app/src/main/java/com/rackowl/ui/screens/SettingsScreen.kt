package com.rackowl.ui.screens

import android.annotation.SuppressLint
import com.rackowl.ui.t
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.rackowl.BuildConfig
import com.rackowl.data.HomepageYaml
import com.rackowl.data.allServices
import com.rackowl.data.Notifier
import com.rackowl.data.Settings
import com.rackowl.data.SourceConfig
import com.rackowl.data.SourceType
import com.rackowl.data.ThemeMode
import com.rackowl.data.fmtInterval
import com.rackowl.integrations.GlancesClient
import com.rackowl.monitor.Monitor
import com.rackowl.net.Docker
import com.rackowl.net.Dozzle
import com.rackowl.net.Arcane
import com.rackowl.net.Komodo
import com.rackowl.ui.LocalApp
import com.rackowl.ui.components.Divider
import com.rackowl.ui.components.FieldLabel
import com.rackowl.ui.components.HCard
import com.rackowl.ui.components.HField
import com.rackowl.ui.components.HIcons
import com.rackowl.ui.components.HSwitch
import com.rackowl.ui.components.IconBtn
import com.rackowl.ui.components.PrimaryButton
import com.rackowl.ui.components.SecondaryButton
import com.rackowl.ui.components.SectionTitle
import com.rackowl.ui.components.Segmented
import com.rackowl.ui.components.ServiceIcon
import com.rackowl.ui.components.SettingRow
import com.rackowl.ui.edit
import com.rackowl.ui.openUrl
import com.rackowl.ui.theme.Home
import com.rackowl.ui.theme.mono
import com.rackowl.ui.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Réglages à instance unique (logs et canaux d'alerte) ; les sources multiples passent par SourceConfig. */
private enum class Source { DOZZLE, GOTIFY, NTFY }

/** État d'une source : null = non testée, sinon (ok, texte). */
private typealias SourceState = Pair<Boolean, String>?

@Composable
fun SettingsScreen(@Suppress("UNUSED_PARAMETER") nav: NavHostController) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val c = Home.colors
    val scope = rememberCoroutineScope()
    val config by app.store.config.state.collectAsStateWithLifecycle()
    val runtime by app.store.runtime.state.collectAsStateWithLifecycle()
    var homepageDialog by remember { mutableStateOf(false) }
    val s = config.settings
    var dialog by remember { mutableStateOf<Source?>(null) }
    var chooser by remember { mutableStateOf(false) }
    var lanDialog by remember { mutableStateOf(false) }
    /** Source en cours d'édition, et si elle est nouvelle. */
    var editing by remember { mutableStateOf<Pair<SourceConfig, Boolean>?>(null) }
    /** États de test, par id de source (« dozzle » pour Dozzle). */
    var states by remember { mutableStateOf(mapOf<String, SourceState>()) }
    var reload by remember { mutableIntStateOf(0) }

    // Teste les sources configurées à l'ouverture et après chaque modification.
    LaunchedEffect(reload, s.sources, s.dozzleUrl) {
        val http = app.http()
        states = coroutineScope {
            val jobs = s.sources.map { src -> async { src.id to testSource(http, src, force = false) } } +
                listOfNotNull(s.dozzleUrl.takeIf { it.isNotBlank() }?.let {
                    async {
                        "dozzle" to runCatching { Dozzle(http, s.dozzleUrl, s.dozzleUser, s.dozzlePassword).containers() }
                            .fold({ true to t("${it.map { c -> c.host }.distinct().size} host(s) · ${it.size} containers", "${it.map { c -> c.host }.distinct().size} hôte(s) · ${it.size} conteneurs") }, { false to Monitor.describe(it) })
                    }
                })
            jobs.awaitAll().toMap()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val files = uris.map { uri ->
                        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "fichier"
                        name to (ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: "")
                    }
                    var res: HomepageYaml.ImportResult? = null
                    app.store.config.update { cfg -> HomepageYaml.import(cfg, files).also { res = it }.config }
                    res!!
                }
            }
            result.onSuccess {
                ctx.toast(if (it.files.isEmpty()) t("No Homepage file recognised", "Aucun fichier Homepage reconnu") else t("${it.services} service(s) imported from ${it.files.joinToString()}", "${it.services} service(s) importé(s) depuis ${it.files.joinToString()}"))
                app.monitor.tick(force = true)
            }.onFailure { ctx.toast(t("Import failed: ${it.message}", "Import impossible : ${it.message}")) }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/yaml")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            ctx.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(HomepageYaml.exportServices(app.store.config.value)) }
        }.onSuccess { ctx.toast(t("services.yaml exported", "services.yaml exporté")) }.onFailure { ctx.toast(t("Export failed", "Export impossible")) }
    }

    val pm = ctx.getSystemService(PowerManager::class.java)
    var battIgnored by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(ctx.packageName)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { battIgnored = pm.isIgnoringBatteryOptimizations(ctx.packageName) }

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
        Text(t("Settings", "Réglages"), fontSize = 24.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 12.dp))
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Section("Sources") {
                s.sources.forEach { src ->
                    SourceRow(iconOf(src.type), src.name, src.url, states[src.id], true) { editing = src to false }
                    Divider()
                }
                AddRow(t("Add a source", "Ajouter une source")) { chooser = true }
            }

            Section("Logs") {
                if (s.dozzleUrl.isNotBlank()) SourceRow("dozzle", "Dozzle", s.dozzleUrl, states["dozzle"], true) { dialog = Source.DOZZLE }
                else AddRow(t("Add a Dozzle instance", "Ajouter une instance Dozzle")) { dialog = Source.DOZZLE }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle(t("Refresh", "Actualisation"))
                Segmented(
                    listOf(15, 30, 60, 300).map { it to fmtInterval(it) }, s.refreshSec,
                    { v -> app.edit { updateSettings { it.copy(refreshSec = v) } } },
                    bg = c.surface, height = 40.dp,
                )
                HCard(Modifier.fillMaxWidth()) {
                    SettingRow(
                        t("Ping services", "Pinger les services"),
                        t("Availability checks and offline alerts", "Vérification de disponibilité et alertes hors ligne"),
                    ) {
                        HSwitch(s.pingEnabled, { v -> app.edit { updateSettings { it.copy(pingEnabled = v) } } }, t("Ping services", "Pinger les services"))
                    }
                    Divider()
                    SettingRow(
                        t("Always on", "Toujours active"),
                        t("Continuous checks with a permanent notification, like Gotify", "Vérifications en continu avec une notification permanente, comme Gotify"),
                    ) {
                        HSwitch(s.keepAlive, { v ->
                            scope.launch {
                                app.store.updateSettings { it.copy(keepAlive = v) }
                                com.rackowl.monitor.MonitorService.sync(ctx)
                            }
                        }, t("Always on", "Toujours active"))
                    }
                    Divider()
                    SettingRow(t("Ignore battery optimisation", "Ignorer l'optimisation de batterie")) {
                        HSwitch(battIgnored, { requestBatteryExemption(ctx, battIgnored) }, t("Ignore battery optimisation", "Ignorer l'optimisation de batterie"))
                    }
                }
            }

            Section(t("Offline alerts", "Alertes hors ligne")) {
                NotifierRow(Notifier.ANDROID, s, "Android", t("Local phone notification", "Notification locale du téléphone"), null, null) { app.edit { updateSettings { it.copy(notifier = Notifier.ANDROID) } } }
                Divider()
                NotifierRow(Notifier.GOTIFY, s, "Gotify", s.gotifyUrl.ifBlank { t("Not set up", "Non configuré") }, "gotify", { dialog = Source.GOTIFY }) {
                    app.edit { updateSettings { it.copy(notifier = Notifier.GOTIFY) } }
                }
                Divider()
                NotifierRow(Notifier.NTFY, s, "ntfy", if (s.ntfyTopic.isBlank()) t("Not set up", "Non configuré") else "${s.ntfyUrl.substringAfter("://")}/${s.ntfyTopic}", "ntfy", { dialog = Source.NTFY }) {
                    app.edit { updateSettings { it.copy(notifier = Notifier.NTFY) } }
                }
                Divider()
                SettingRow(
                    t("Quiet hours", "Heures calmes"),
                    t("Silent notifications, except for critical services", "Notifications silencieuses, sauf services critiques"),
                ) {
                    HSwitch(s.quietHours, { v -> app.edit { updateSettings { it.copy(quietHours = v) } } }, t("Quiet hours", "Heures calmes"))
                }
                if (s.quietHours) Row(
                    Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    var start by remember { mutableStateOf(s.quietStart) }
                    var end by remember { mutableStateOf(s.quietEnd) }
                    HField(start, { v -> start = v.take(5); if (com.rackowl.data.parseHm(start) != null) app.edit { updateSettings { it.copy(quietStart = start.trim()) } } },
                        Modifier.weight(1f), mono = true, bg = c.field, height = 40.dp, placeholder = "22:00")
                    Text("→", color = c.muted)
                    HField(end, { v -> end = v.take(5); if (com.rackowl.data.parseHm(end) != null) app.edit { updateSettings { it.copy(quietEnd = end.trim()) } } },
                        Modifier.weight(1f), mono = true, bg = c.field, height = 40.dp, placeholder = "07:00")
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle(t("Appearance", "Apparence"))
                Segmented(
                    listOf(ThemeMode.DARK to t("Dark", "Sombre"), ThemeMode.LIGHT to t("Light", "Clair"), ThemeMode.SYSTEM to t("System", "Système")), s.theme,
                    { v -> app.edit { updateSettings { it.copy(theme = v) } } }, bg = c.surface, height = 40.dp,
                )
                if (android.os.Build.VERSION.SDK_INT >= 31) HCard(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    SettingRow(t("Material You colours", "Couleurs Material You"), t("Follow your wallpaper", "Suivent ton fond d’écran")) {
                        HSwitch(s.dynamicColor, { v -> app.edit { updateSettings { it.copy(dynamicColor = v) } } }, t("Material You colours", "Couleurs Material You"))
                    }
                }
                SectionTitle(t("Category navigation", "Navigation entre catégories"), Modifier.padding(top = 10.dp))
                Segmented(
                    listOf(
                        com.rackowl.data.CategoryNav.DOTS to t("Dots", "Points"),
                        com.rackowl.data.CategoryNav.PILLS to t("Pills", "Puces"),
                        com.rackowl.data.CategoryNav.TABS to t("Tabs", "Onglets"),
                        com.rackowl.data.CategoryNav.MENU to "Menu",
                    ),
                    s.categoryNav, { v -> app.edit { updateSettings { it.copy(categoryNav = v) } } }, bg = c.surface, height = 40.dp,
                )
                SectionTitle(t("Language", "Langue"), Modifier.padding(top = 10.dp))
                Segmented(
                    listOf(com.rackowl.data.Language.EN to "English", com.rackowl.data.Language.FR to "Français"), s.language,
                    { v -> com.rackowl.ui.I18n.language = v; app.edit { updateSettings { it.copy(language = v) } } }, bg = c.surface, height = 40.dp,
                )
            }

            Section(t("Security", "Sécurité")) {
                SettingRow(
                    t("App lock", "Verrouillage de l’app"),
                    t("Fingerprint, face or device PIN when opening", "Empreinte, visage ou code de l’appareil à l’ouverture"),
                ) {
                    HSwitch(s.appLock, { v ->
                        if (v && !com.rackowl.MainActivity.canLock(ctx)) {
                            ctx.toast(t("Set up a screen lock on your phone first", "Configure d’abord un verrouillage d’écran sur le téléphone"))
                        } else app.edit { updateSettings { it.copy(appLock = v) } }
                    }, t("App lock", "Verrouillage de l’app"))
                }
                Text(
                    t("API keys and passwords are encrypted on the phone and never included in Android backups.",
                        "Les clés API et mots de passe sont chiffrés sur le téléphone et jamais inclus dans les sauvegardes Android."),
                    fontSize = 12.sp, color = c.muted, modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                )
            }

            Section(t("Network", "Réseau")) {
                SettingRow(
                    t("Pause away from home", "Pause hors de chez toi"),
                    t("No Wi-Fi at home and no VPN: local services aren’t checked", "Ni Wi-Fi maison ni VPN : les services locaux ne sont pas vérifiés"),
                ) {
                    IconBtn(HIcons.Settings, t("Reference host", "Hôte de référence"), { lanDialog = true }, iconSize = 20.dp, enabled = s.pauseOffLan)
                    HSwitch(s.pauseOffLan, { v -> app.edit { updateSettings { it.copy(pauseOffLan = v) } } }, t("Pause away from home", "Pause hors de chez toi"))
                }
                Divider()
                SettingRow(t("Accept self-signed certificates", "Accepter les certificats auto-signés"), t("Only turn on for your home network", "À activer seulement sur ton réseau local")) {
                    HSwitch(s.allowInsecureTls, { v -> app.edit { updateSettings { it.copy(allowInsecureTls = v) } } }, t("Accept self-signed certificates", "Accepter les certificats auto-signés"))
                }
            }

            Section(t("Import & backup", "Import & Sauvegarde")) {
                ActionRow(HIcons.Download, t("Import a Homepage config", "Importer une config Homepage"), "services.yaml, widgets.yaml, settings.yaml") {
                    importLauncher.launch(arrayOf("*/*"))
                }
                Divider()
                ActionRow(HIcons.Upload, t("Export configuration", "Exporter la configuration"), t("services.yaml with your API keys: keep it private", "services.yaml avec tes clés API : garde-le privé")) {
                    exportLauncher.launch("services.yaml")
                }
                Divider()
                ActionRow(
                    HIcons.Refresh, t("Sync with Homepage", "Synchroniser avec Homepage"),
                    if (s.homepageUrl.isBlank()) t("Keep services aligned with your Homepage instance", "Garde tes services alignés sur ton instance Homepage")
                    else listOfNotNull(s.homepageUrl.substringAfter("://"), runtime.homepageSyncMessage).joinToString(" · "),
                ) { homepageDialog = true }
            }

            Section(t("Updates", "Mises à jour")) {
                SettingRow(
                    t("Check for updates", "Vérifier les mises à jour"),
                    when {
                        runtime.updateVersion != null -> t("Version ${runtime.updateVersion} is available", "La version ${runtime.updateVersion} est disponible")
                        runtime.updateCheckedAt > 0 -> t("Up to date · checked ${com.rackowl.data.fmtAgo(runtime.updateCheckedAt)}", "À jour · vérifié ${com.rackowl.data.fmtAgo(runtime.updateCheckedAt)}")
                        else -> t("Once a day, from GitHub releases", "Une fois par jour, depuis les releases GitHub")
                    },
                    hintColor = if (runtime.updateVersion != null) c.accent else c.muted,
                ) {
                    HSwitch(s.checkUpdates, { v -> app.edit { updateSettings { it.copy(checkUpdates = v) } } }, t("Check for updates", "Vérifier les mises à jour"))
                }
                if (runtime.updateVersion != null) {
                    Divider()
                    ActionRow(HIcons.Download, t("Download ${runtime.updateVersion}", "Télécharger la ${runtime.updateVersion}"), "GitHub") {
                        ctx.openUrl(runtime.updateUrl ?: com.rackowl.net.Updates.RELEASES_URL)
                    }
                }
            }

            Text("Rackowl ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = c.muted, modifier = Modifier.padding(horizontal = 4.dp))
        }
    }

    dialog?.let { src ->
        SourceDialog(src, s, onDismiss = { dialog = null }, onSaved = { reload++ })
    }
    if (homepageDialog) HomepageDialog(s) { homepageDialog = false }
    if (lanDialog) LanProbeDialog(s, config.allServices()) { lanDialog = false }
    if (chooser) SourceChooser(onDismiss = { chooser = false }) { type ->
        chooser = false
        val n = s.sourcesOf(type).size + 1
        val name = when (type) {
            SourceType.DOCKER -> "Docker" + if (n > 1) " $n" else ""
            SourceType.KOMODO -> "Komodo" + if (n > 1) " $n" else ""
            SourceType.ARCANE -> "Arcane" + if (n > 1) " $n" else ""
            SourceType.GLANCES -> if (n == 1) t("Main server", "Serveur principal") else t("Server $n", "Serveur $n")
        }
        val url = when (type) {
            SourceType.DOCKER -> "tcp://192.168.1.20:2375"
            SourceType.KOMODO -> "http://192.168.1.20:9120"
            SourceType.ARCANE -> "http://192.168.1.20:3552"
            SourceType.GLANCES -> "http://192.168.1.20:61208"
        }
        editing = SourceConfig(type = type, name = name, url = url) to true
    }
    editing?.let { (src, isNew) ->
        SourceConfigDialog(src, isNew, onDismiss = { editing = null }, onSaved = { reload++ })
    }
}

/** Hôte de référence du réseau local : détecté automatiquement ou saisi, avec test de joignabilité. */
/** Synchronisation avec une instance Homepage (API /api/services). */
@Composable
private fun HomepageDialog(s: Settings, onDismiss: () -> Unit) {
    val app = LocalApp.current
    val c = Home.colors
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(s.homepageUrl.ifBlank { "http://192.168.1.10:3000" }) }
    var user by remember { mutableStateOf(s.homepageUser) }
    var password by remember { mutableStateOf(s.homepagePassword) }
    var auto by remember { mutableStateOf(s.homepageAutoSync) }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    suspend fun save() = app.store.updateSettings { it.copy(homepageUrl = url.trim().trimEnd('/'), homepageUser = user.trim(), homepagePassword = password, homepageAutoSync = auto) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        title = { Text("Homepage", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = c.text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    t("Reads your services from Homepage’s /api/services: names, links, icons and widget types. Homepage doesn’t share API keys, so yours stay in Rackowl. Nothing is deleted.",
                        "Lit tes services depuis l’API /api/services de Homepage : noms, liens, icônes et types de widget. Homepage ne partage pas les clés API, les tiennes restent dans Rackowl. Rien n’est supprimé."),
                    fontSize = 13.sp, color = c.textSecondary,
                )
                FieldLabel("URL"); HField(url, { url = it; result = null }, mono = true, bg = c.field)
                FieldLabel(t("Username (optional, auth proxy)", "Utilisateur (optionnel, proxy d’auth)")); HField(user, { user = it }, bg = c.field)
                FieldLabel(t("Password", "Mot de passe")); HField(password, { password = it }, bg = c.field, password = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t("Sync every 6 hours", "Synchroniser toutes les 6 h"), fontSize = 14.sp, color = c.text, modifier = Modifier.weight(1f))
                    HSwitch(auto, { auto = it }, t("Sync every 6 hours", "Synchroniser toutes les 6 h"))
                }
                result?.let { Text(it, fontSize = 13.sp, color = c.textSecondary) }
                SecondaryButton(if (busy) t("Syncing…", "Synchronisation…") else t("Sync now", "Synchroniser maintenant"), {
                    if (!busy) { busy = true; scope.launch { save(); result = app.monitor.syncHomepage(); busy = false } }
                }, Modifier.fillMaxWidth(), height = 44.dp, radius = 12.dp, bg = c.field, fontSize = 14, enabled = url.isNotBlank())
            }
        },
        confirmButton = { PrimaryButton(t("Save", "Enregistrer"), { scope.launch { save() }; onDismiss() }) },
        dismissButton = {
            if (s.homepageUrl.isNotBlank()) Text(t("Remove", "Retirer"), color = c.down, fontSize = 14.sp, modifier = Modifier.clickable(role = Role.Button) {
                app.edit { updateSettings { it.copy(homepageUrl = "", homepageUser = "", homepagePassword = "") } }; onDismiss()
            }.padding(12.dp))
            else Text(t("Cancel", "Annuler"), color = c.textSecondary, fontSize = 14.sp, modifier = Modifier.clickable(role = Role.Button, onClick = onDismiss).padding(12.dp))
        },
    )
}

/** Pop-up de l'hôte de référence : détecté automatiquement ou saisi, avec test de joignabilité. */
@Composable
private fun LanProbeDialog(s: Settings, services: List<com.rackowl.data.Service>, onDismiss: () -> Unit) {
    val app = LocalApp.current
    val c = Home.colors
    val scope = rememberCoroutineScope()
    var value by remember { mutableStateOf(s.lanProbe) }
    var result by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    val auto = com.rackowl.net.Lan.target(s.copy(lanProbe = ""), services)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        title = { Text(t("Reference host", "Hôte de référence"), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    t(
                        "A machine on your home network. If it doesn’t answer, you’re away from home without VPN: local services are paused, with no alerts.",
                        "Une machine de ton réseau maison. Si elle ne répond pas, c’est que tu es dehors sans VPN : les services locaux sont mis en pause, sans alerte.",
                    ),
                    fontSize = 13.sp, color = c.textSecondary,
                )
                FieldLabel(t("Address (ip:port)", "Adresse (ip:port)"))
                HField(
                    value, { value = it; result = null }, mono = true, bg = c.field,
                    placeholder = auto?.let { "$it (auto)" } ?: "192.168.1.1:80",
                )
                Text(
                    when {
                        result == true -> t("Reachable: you’re on your home network", "Joignable : tu es sur ton réseau maison")
                        result == false -> t("Unreachable: away from home, or wrong address", "Injoignable : hors de chez toi, ou adresse incorrecte")
                        value.isBlank() && auto == null -> t("No local host found: pausing won’t apply", "Aucun hôte local trouvé : la pause ne s’appliquera pas")
                        value.isBlank() -> t("Leave empty to use $auto, detected from your sources", "Laisse vide pour utiliser $auto, détecté depuis tes sources")
                        else -> ""
                    },
                    fontSize = 12.sp, color = when (result) { true -> c.up; false -> c.warn; null -> c.muted },
                )
                SecondaryButton(if (busy) t("Testing…", "Test…") else t("Test", "Tester"), {
                    val target = com.rackowl.net.Lan.target(s.copy(lanProbe = value), services)
                    if (target != null && !busy) {
                        busy = true
                        scope.launch { result = com.rackowl.net.Lan.reachable(target, fresh = true); busy = false }
                    }
                }, Modifier.fillMaxWidth(), height = 44.dp, radius = 12.dp, bg = c.field, fontSize = 14)
            }
        },
        confirmButton = {
            PrimaryButton(t("Save", "Enregistrer"), {
                app.edit { updateSettings { it.copy(lanProbe = value.trim()) } }
                onDismiss()
            })
        },
        dismissButton = {
            Text(t("Cancel", "Annuler"), color = c.textSecondary, fontSize = 14.sp,
                modifier = Modifier.clickable(role = Role.Button, onClick = onDismiss).padding(12.dp))
        },
    )
}

private fun iconOf(type: SourceType) = when (type) {
    SourceType.DOCKER -> "docker"
    SourceType.KOMODO -> "komodo"
    SourceType.ARCANE -> "arcane"
    SourceType.GLANCES -> "glances"
}

/** Choix du type de source à ajouter ; chaque type peut être ajouté plusieurs fois. */
@Composable
private fun SourceChooser(onDismiss: () -> Unit, onPick: (SourceType) -> Unit) {
    val c = Home.colors
    val options = listOf(
        Triple(SourceType.DOCKER, "Docker", t("A host’s Docker API: containers, homepage.* labels, restart", "API Docker d’un hôte : conteneurs, labels homepage.*, redémarrage")),
        Triple(SourceType.KOMODO, "Komodo", t("Containers from every server in a Komodo", "Conteneurs de tous les serveurs d’un Komodo")),
        Triple(SourceType.ARCANE, "Arcane", t("Containers from every Arcane environment", "Conteneurs de tous les environnements d’un Arcane")),
        Triple(SourceType.GLANCES, "Glances", t("A server’s CPU, RAM and disk", "CPU, RAM et disque d’un serveur")),
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        title = { Text(t("Add a source", "Ajouter une source"), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = c.text) },
        text = {
            Column {
                options.forEachIndexed { i, (type, title, hint) ->
                    if (i > 0) Divider()
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(RoundedCornerShape(10.dp))
                            .clickable(role = Role.Button) { onPick(type) }.padding(horizontal = 4.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ServiceIcon(iconOf(type), title, 28.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(title, fontSize = 15.sp, color = c.text)
                            Text(hint, fontSize = 12.sp, color = c.muted)
                        }
                        Icon(HIcons.ChevronRight, null, Modifier.size(16.dp), tint = c.placeholder)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            Text(t("Cancel", "Annuler"), color = c.textSecondary, fontSize = 14.sp, modifier = Modifier.clickable(role = Role.Button, onClick = onDismiss).padding(12.dp))
        },
    )
}

/**
 * Identifiants Komodo refusés pendant cette session : Komodo bloque après plusieurs échecs,
 * on ne les renvoie donc plus automatiquement (seul « Tester » réessaie).
 */
private val komodoRejected = mutableMapOf<String, String>()

/** Teste une source. [force] = false : ne renvoie pas des identifiants Komodo déjà refusés. */
private suspend fun testSource(http: com.rackowl.net.Http, src: SourceConfig, force: Boolean): Pair<Boolean, String> = when (src.type) {
    SourceType.DOCKER -> runCatching { Docker.containers(http, src.url) }.fold(
        { list ->
            val labelled = list.count { c -> c.labels.keys.any { k -> k.startsWith("homepage.") } }
            true to t("${list.size} containers · $labelled with homepage.* labels", "${list.size} conteneurs · $labelled avec labels homepage.*")
        },
        { false to Monitor.describe(it) },
    )
    SourceType.GLANCES -> runCatching { GlancesClient.read(http, src.url, src.key, src.secret) }.fold(
        { true to t("CPU ${it.cpu?.toInt()}% · RAM ${it.mem?.toInt()}% · disk ${it.disk?.toInt()}%", "CPU ${it.cpu?.toInt()} % · RAM ${it.mem?.toInt()} % · disque ${it.disk?.toInt()} %") },
        { false to Monitor.describe(it) },
    )
    SourceType.ARCANE -> runCatching { Arcane.summary(http, src.url, src.key) }.fold(
        { true to it },
        { false to Monitor.describe(it) },
    )
    SourceType.KOMODO -> {
        val id = listOf(src.url, src.key, src.secret).joinToString("|")
        val rejected = komodoRejected[id]
        if (!force && rejected != null) false to t("$rejected — fix the key, then “Test”", "$rejected — corrige la clé puis « Tester »")
        else runCatching { Komodo.summary(http, src.url, src.key, src.secret) }.fold(
            { komodoRejected.remove(id); true to it },
            { e ->
                val msg = Monitor.describe(e)
                if ((e as? com.rackowl.net.HttpException)?.code == 401) komodoRejected[id] = msg
                false to msg
            },
        )
    }
}

@SuppressLint("BatteryLife")
private fun requestBatteryExemption(ctx: android.content.Context, alreadyIgnored: Boolean) {
    val intent = if (alreadyIgnored) Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    else Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
    runCatching { ctx.startActivity(intent) }.onFailure {
        runCatching { ctx.startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle(title)
        HCard(Modifier.fillMaxWidth()) { content() }
    }
}

@Composable
private fun SourceRow(icon: String, title: String, detail: String?, state: SourceState, configured: Boolean, onClick: () -> Unit) {
    val c = Home.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ServiceIcon(icon, title, 22.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 14.sp)
            if (state != null && !state.first) {
                Text(state.second, style = mono(11, c.down), maxLines = 2, overflow = TextOverflow.Ellipsis)
            } else Text(
                state?.second?.let { listOfNotNull(detail?.substringAfter("://"), it).joinToString(" · ") } ?: detail?.substringAfter("://") ?: t("Not set up", "Non configuré"),
                style = mono(11, c.muted), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            when { !configured -> t("Set up", "Configurer"); state == null -> t("Testing…", "Test…"); state.first -> t("Connected", "Connecté"); else -> t("Error", "Erreur") },
            fontSize = 12.sp,
            color = when { !configured -> c.accent; state == null -> c.muted; state.first -> c.up; else -> c.down },
        )
    }
}

@Composable
private fun AddRow(text: String, onClick: () -> Unit) {
    val c = Home.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(HIcons.Plus, null, Modifier.size(20.dp), tint = c.textSecondary)
        Text(text, fontSize = 14.sp, color = c.textSecondary)
    }
}

@Composable
private fun ActionRow(icon: ImageVector, title: String, hint: String, onClick: () -> Unit) {
    val c = Home.colors
    SettingRow(title, hint, onClick = onClick, leading = { Icon(icon, null, Modifier.size(20.dp), tint = c.textSecondary) }) {
        Icon(HIcons.ChevronRight, null, Modifier.size(16.dp), tint = c.placeholder)
    }
}

@Composable
private fun NotifierRow(
    kind: Notifier, s: Settings, label: String, hint: String, icon: String?, onConfigure: (() -> Unit)?, onSelect: () -> Unit,
) {
    val c = Home.colors
    val on = s.notifier == kind
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.RadioButton, onClick = onSelect)
            .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(18.dp).clip(CircleShape).border(2.dp, if (on) c.accent else c.handle, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (on) c.accent else Color.Transparent))
        }
        if (icon != null) ServiceIcon(icon, label, 22.dp) else Icon(HIcons.Phone, null, Modifier.size(22.dp), tint = c.textSecondary)
        Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, fontSize = 14.sp)
            Text(hint, fontSize = 12.sp, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onConfigure != null) IconBtn(HIcons.Settings, t("Set up $label", "Configurer $label"), onConfigure, iconSize = 20.dp)
    }
}

/** Configuration d'une source Docker, Komodo, Arcane ou Glances, avec test et (Docker) synchronisation des labels. */
@Composable
private fun SourceConfigDialog(initial: SourceConfig, isNew: Boolean, onDismiss: () -> Unit, onSaved: () -> Unit) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val c = Home.colors
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(initial.name) }
    var url by remember { mutableStateOf(initial.url) }
    var key by remember { mutableStateOf(initial.key) }
    var secret by remember { mutableStateOf(initial.secret) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }

    fun current() = initial.copy(name = name.trim().ifBlank { initial.name }, url = url.trim().trimEnd('/'), key = key.trim(), secret = secret.trim())
    fun save(cfg: com.rackowl.data.Settings) = cfg.copy(
        sources = if (cfg.sources.any { it.id == initial.id }) cfg.sources.map { if (it.id == initial.id) current() else it } else cfg.sources + current(),
    )

    val (title, keyLabel, secretLabel) = when (initial.type) {
        SourceType.DOCKER -> Triple("Docker", null, null)
        SourceType.KOMODO -> Triple("Komodo", t("API key", "Clé API"), t("API secret", "Secret API"))
        SourceType.ARCANE -> Triple("Arcane", t("API key", "Clé API"), null)
        SourceType.GLANCES -> Triple("Glances", t("Username (optional)", "Utilisateur (optionnel)"), t("Password", "Mot de passe"))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        title = { Text(if (isNew) t("New $title source", "Nouvelle source $title") else title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = c.text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FieldLabel(t("Name", "Nom"))
                HField(name, { name = it }, bg = c.field, placeholder = "NAS")
                FieldLabel("URL")
                HField(url, { url = it; result = null }, mono = true, bg = c.field)
                if (keyLabel != null) { FieldLabel(keyLabel); HField(key, { key = it; result = null }, bg = c.field, password = initial.type == SourceType.KOMODO || initial.type == SourceType.ARCANE) }
                if (secretLabel != null) { FieldLabel(secretLabel); HField(secret, { secret = it; result = null }, bg = c.field, password = true) }
                if (initial.type == SourceType.ARCANE) Text(
                    t("Create the key in Arcane › System › API keys. Every online environment becomes a host in the container picker.", "Crée la clé dans Arcane › Système › Clés API. Chaque environnement en ligne devient un hôte dans le choix de conteneur."),
                    fontSize = 12.sp, color = c.muted,
                )
                if (initial.type == SourceType.DOCKER) Text(
                    t("Docker API exposed over TCP (ideally through docker-socket-proxy). “Sync” adds containers with homepage.* labels to your dashboard.", "API Docker exposée en TCP (idéalement via docker-socket-proxy). « Synchroniser » ajoute au tableau de bord les conteneurs portant des labels homepage.*."),
                    fontSize = 12.sp, color = c.muted,
                )
                result?.let { (ok, msg) -> Text(msg, fontSize = 13.sp, color = if (ok) c.up else c.down) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton(if (busy) t("Testing…", "Test…") else t("Test", "Tester"), {
                        if (!busy) { busy = true; scope.launch { result = testSource(app.http(), current(), force = true); busy = false } }
                    }, Modifier.weight(1f), height = 44.dp, radius = 12.dp, bg = c.field, fontSize = 14)
                    if (initial.type == SourceType.DOCKER) SecondaryButton(t("Sync", "Synchroniser"), {
                        if (!busy) {
                            busy = true
                            scope.launch {
                                result = runCatching {
                                    val containers = Docker.containers(app.http(), current().url)
                                    var added = 0
                                    app.store.config.update { cfg ->
                                        val (cats, n) = Docker.merge(cfg.categories, containers, initial.id); added = n
                                        cfg.copy(categories = cats, settings = save(cfg.settings))
                                    }
                                    t("$added service(s) added from labels", "$added service(s) ajouté(s) depuis les labels")
                                }.fold({ true to it }, { false to Monitor.describe(it) })
                                busy = false
                                onSaved()
                            }
                        }
                    }, Modifier.weight(1f), height = 44.dp, radius = 12.dp, bg = c.field, fontSize = 14)
                }
                if (confirmRemove) Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(c.downBg).padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(t("Remove “${initial.name}”?", "Retirer « ${initial.name} » ?"), fontSize = 13.sp, color = c.text, modifier = Modifier.weight(1f))
                    SecondaryButton(t("Remove", "Retirer"), {
                        app.edit { updateSettings { cfg -> cfg.copy(sources = cfg.sources.filterNot { it.id == initial.id }) } }
                        app.edit { runtime.update { it.copy(resourcesBySource = it.resourcesBySource - initial.id) } }
                        ctx.toast(t("Source removed", "Source retirée")); onSaved(); onDismiss()
                    }, height = 36.dp, radius = 9.dp, fontSize = 13, border = c.down)
                }
            }
        },
        confirmButton = {
            PrimaryButton(t("Save", "Enregistrer"), {
                app.edit { updateSettings { save(it) } }
                onSaved(); onDismiss()
            }, enabled = url.isNotBlank())
        },
        dismissButton = {
            if (!isNew) Text(t("Remove", "Retirer"), color = c.down, fontSize = 14.sp, modifier = Modifier.clickable(role = Role.Button) { confirmRemove = true }.padding(12.dp))
            else Text(t("Cancel", "Annuler"), color = c.textSecondary, fontSize = 14.sp, modifier = Modifier.clickable(role = Role.Button, onClick = onDismiss).padding(12.dp))
        },
    )
}

/** Configuration de Dozzle ou d'un canal d'alerte (Gotify, ntfy), avec test. */
@Composable
private fun SourceDialog(src: Source, s: Settings, onDismiss: () -> Unit, onSaved: () -> Unit) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val c = Home.colors
    val scope = rememberCoroutineScope()
    var url by remember {
        mutableStateOf(
            when (src) {
                Source.DOZZLE -> s.dozzleUrl.ifBlank { "http://192.168.1.20:8080" }
                Source.GOTIFY -> s.gotifyUrl.ifBlank { "https://" }
                Source.NTFY -> s.ntfyUrl
            },
        )
    }
    var a by remember { mutableStateOf(when (src) { Source.DOZZLE -> s.dozzleUser; Source.GOTIFY -> s.gotifyToken; Source.NTFY -> s.ntfyTopic }) }
    var b by remember { mutableStateOf(when (src) { Source.DOZZLE -> s.dozzlePassword; Source.NTFY -> s.ntfyToken; else -> "" }) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var busy by remember { mutableStateOf(false) }

    val (title, aLabel, bLabel) = when (src) {
        Source.DOZZLE -> Triple("Dozzle", t("Username (optional)", "Utilisateur (optionnel)"), t("Password", "Mot de passe"))
        Source.GOTIFY -> Triple("Gotify", t("App token", "Jeton d’application"), null)
        Source.NTFY -> Triple("ntfy", t("Topic", "Sujet"), t("Access token (optional)", "Jeton d’accès (optionnel)"))
    }

    fun settingsWith(base: Settings) = when (src) {
        Source.DOZZLE -> base.copy(dozzleUrl = url.trim().trimEnd('/'), dozzleUser = a.trim(), dozzlePassword = b)
        Source.GOTIFY -> base.copy(gotifyUrl = url.trim().trimEnd('/'), gotifyToken = a.trim(), notifier = Notifier.GOTIFY)
        Source.NTFY -> base.copy(ntfyUrl = url.trim().trimEnd('/'), ntfyTopic = a.trim(), ntfyToken = b.trim(), notifier = Notifier.NTFY)
    }

    suspend fun test(): Pair<Boolean, String> {
        val http = app.http()
        val t = settingsWith(s)
        return runCatching {
            when (src) {
                Source.DOZZLE -> Dozzle(http, t.dozzleUrl, t.dozzleUser, t.dozzlePassword).containers().let { t("${it.size} containers", "${it.size} conteneurs") }
                Source.GOTIFY, Source.NTFY -> {
                    com.rackowl.monitor.AlertNotifier(ctx).send(
                        http, t.copy(muteUntil = 0),
                        com.rackowl.data.AlertEvent(serviceId = null, service = "Rackowl", kind = com.rackowl.data.AlertKind.UP, title = "Test", detail = t("Alerts will arrive here.", "Les alertes arrivent bien ici.")),
                    )
                    t("Test notification sent", "Notification de test envoyée")
                }
            }
        }.fold({ true to it }, { false to Monitor.describe(it) })
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        title = { Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FieldLabel(if (src == Source.NTFY) t("Server", "Serveur") else "URL")
                HField(url, { url = it; result = null }, mono = true, bg = c.field)
                FieldLabel(aLabel); HField(a, { a = it; result = null }, bg = c.field, password = src == Source.GOTIFY)
                if (bLabel != null) { FieldLabel(bLabel); HField(b, { b = it; result = null }, bg = c.field, password = true) }
                result?.let { (ok, msg) -> Text(msg, fontSize = 13.sp, color = if (ok) c.up else c.down) }
                SecondaryButton(if (busy) t("Testing…", "Test…") else t("Test", "Tester"), {
                    if (!busy) { busy = true; scope.launch { result = test(); busy = false } }
                }, Modifier.fillMaxWidth(), height = 44.dp, radius = 12.dp, bg = c.field, fontSize = 14)
            }
        },
        confirmButton = {
            PrimaryButton(t("Save", "Enregistrer"), {
                app.edit { updateSettings { settingsWith(it) } }
                onSaved(); onDismiss()
            })
        },
        dismissButton = {
            if (src == Source.DOZZLE && s.dozzleUrl.isNotBlank()) {
                Text(t("Remove", "Retirer"), color = c.down, fontSize = 14.sp, modifier = Modifier.clickable(role = Role.Button) {
                    app.edit { updateSettings { it.copy(dozzleUrl = "", dozzleUser = "", dozzlePassword = "") } }
                    ctx.toast(t("Dozzle removed", "Dozzle retiré")); onSaved(); onDismiss()
                }.padding(12.dp))
            } else {
                Text(t("Cancel", "Annuler"), color = c.textSecondary, fontSize = 14.sp, modifier = Modifier.clickable(role = Role.Button, onClick = onDismiss).padding(12.dp))
            }
        },
    )
}
