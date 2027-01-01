package org.sysreplace.store

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.os.Build
import android.Manifest
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Storefront
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Update
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.sysreplace.common.ActionSetting
import org.sysreplace.common.PrefChoice
import org.sysreplace.common.PrefSwitch
import org.sysreplace.common.Release
import org.sysreplace.common.SRActivity
import org.sysreplace.common.SRAppTheme
import org.sysreplace.common.SRSettings
import org.sysreplace.common.SettingsScreen
import org.sysreplace.common.SettingsSection

class StoreApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SRSettings.init(this)
        UpdateJob.schedule(this)
        // The hourly check starts this process too: trimming the image cache once a day is plenty.
        Thread {
            val sp = getSharedPreferences("store_cache", MODE_PRIVATE)
            val now = System.currentTimeMillis()
            if (now - sp.getLong("trimmed", 0) !in 0 until 24 * 3600_000L) {
                Images.trim(this)
                sp.edit().putLong("trimmed", now).apply()
            }
        }.start()
    }
}

/** Empty until the first public release; entries start from then on. */
private val CHANGELOG = emptyList<Release>()

sealed class Screen {
    data object Home : Screen()
    data class AppPage(val pkg: String, val repo: Long? = null) : Screen()
    data class Category(val name: String) : Screen()
    data class Author(val name: String) : Screen()
    data object Search : Screen()
}

object Nav {
    val stack = mutableStateListOf<Screen>(Screen.Home)
    /** 0 Store, 1 Updates, 2 Settings. Opens on Updates. */
    var tab by mutableIntStateOf(1)
    /** A repository from a link or QR code, waiting for the user to add it. */
    var addRepo by mutableStateOf<Pair<String, String>?>(null)
    val top get() = stack.last()
    fun go(s: Screen) { stack += s }
    fun back(): Boolean = if (stack.size > 1) { stack.removeAt(stack.lastIndex); true } else false
}

class MainActivity : SRActivity() {
    private val packages = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { Installed.version++ }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registerReceiver(packages, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        })
        if (savedInstanceState == null) {
            // Leftovers of a download or install from before; never one still running (its install screen may be open).
            if (Installer.tasks.isEmpty()) Installer.cleanUp(this)
            take(intent)
            Sync.auto(this)
        }
        setContent {
            SRAppTheme {
                val confirm = Installer.confirm
                LaunchedEffect(confirm) {
                    if (confirm != null) { runCatching { startActivity(confirm) }; Installer.confirm = null }
                }
                StoreApp()
            }
        }
    }

    // "Every 2 hours": checked on coming back to Store, then every 2 hours while it stays open.
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val app = applicationContext
            Thread { Sync.every2h(app) }.start() // reads the database: not on the main thread
            ticker.postDelayed(this, Prefs.TWO_HOURS)
        }
    }

    override fun onResume() {
        super.onResume()
        Installed.version++ // an app may have been removed in Android's settings meanwhile
        ticker.postDelayed(tick, 5_000) // after the start-up refresh, if one ran
    }

    override fun onPause() {
        ticker.removeCallbacks(tick)
        super.onPause()
    }

    override fun onDestroy() {
        unregisterReceiver(packages)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    private fun take(i: Intent?) {
        val data = i?.data
        when {
            i?.action == Intent.ACTION_SHOW_APP_INFO -> i.getStringExtra(Intent.EXTRA_PACKAGE_NAME)?.let { Nav.go(Screen.AppPage(it)) }
            data == null -> {}
            data.scheme == "fdroidrepos" || data.scheme == "fdroidrepo" -> Nav.addRepo = parseRepoLink(data.toString())
            data.scheme == "market" -> data.getQueryParameter("id")?.let { Nav.go(Screen.AppPage(it)) }
            data.host == "f-droid.org" -> data.pathSegments.dropWhile { it != "packages" }.getOrNull(1)?.let { Nav.go(Screen.AppPage(it)) }
        }
    }
}

/** "https://host/repo?fingerprint=…" (or fdroidrepos://…) → address and fingerprint. */
fun parseRepoLink(text: String): Pair<String, String> {
    val t = text.trim()
    val uri = Uri.parse(t.replaceFirst(Regex("^fdroidrepos://"), "https://").replaceFirst(Regex("^fdroidrepo://"), "http://"))
    val fp = (uri.getQueryParameter("fingerprint") ?: "").uppercase()
    val address = uri.buildUpon().clearQuery().fragment(null).build().toString().trimEnd('/')
    return address to fp
}

@Composable
fun StoreApp() {
    BackHandler(Nav.stack.size > 1) { Nav.back() }
    when (val s = Nav.top) {
        Screen.Home -> Home()
        is Screen.AppPage -> AppScreen(s.pkg, s.repo)
        is Screen.Category -> CategoryScreen(s.name)
        is Screen.Author -> AuthorScreen(s.name)
        Screen.Search -> SearchScreen()
    }
    Nav.addRepo?.let { (a, f) -> AddRepoDialog(a, f) { Nav.addRepo = null } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Home() {
    val ctx = LocalContext.current
    val tab = Nav.tab
    BackHandler(tab != 1) { Nav.tab = 1 }
    val updates by produceState(0, Sync.version, Installed.version, Prefs.unstable()) {
        value = withContext(Dispatchers.IO) { findUpdates(ctx).size }
    }
    Scaffold(
        topBar = {
            when (tab) {
                0 -> TopAppBar(title = { Text("Store") })
                1 -> TopAppBar(title = { Text("Updates") }, actions = {
                    // Checks the repositories for updates now (same as pulling the list down).
                    if (Sync.running) CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
                    else IconButton(onClick = { Sync.start(ctx) }) { Icon(Icons.Outlined.Refresh, "Check for updates") }
                    SearchButton()
                })
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(tab == 0, { Nav.tab = 0 }, { Icon(Icons.Outlined.Storefront, null) }, label = { Text("Store") })
                NavigationBarItem(tab == 1, { Nav.tab = 1 }, {
                    BadgedBox(badge = { if (updates > 0) Badge { Text("$updates") } }) { Icon(Icons.Outlined.Update, null) }
                }, label = { Text("Updates") })
                NavigationBarItem(tab == 2, { Nav.tab = 2 }, { Icon(Icons.Outlined.Settings, null) }, label = { Text("Settings") })
            }
        },
    ) { pad ->
        if (tab == 2) {
            // The settings screen brings its own top bar, so only the bottom bar's space is taken here.
            val bottom = PaddingValues(bottom = pad.calculateBottomPadding())
            Box(Modifier.padding(bottom).consumeWindowInsets(bottom)) {
                SettingsScreen("Store", CHANGELOG, onBack = { Nav.tab = 1 },
                    dataSummary = "Deletes the repositories you added, your settings and the downloaded app lists") { StoreSettings() }
            }
        } else Column(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> CategoriesTab()
                else -> UpdatesTab()
            }
        }
    }
}

@Composable
private fun SearchButton() {
    IconButton(onClick = { Nav.go(Screen.Search) }) { Icon(Icons.Outlined.Search, "Search") }
}

// ------------------------------------------------------------------------------------------- settings

@Composable
private fun StoreSettings() {
    val ctx = LocalContext.current
    val repos by produceState(emptyList<Repo>(), Sync.version) { value = withContext(Dispatchers.IO) { Db.get(ctx).repos() } }
    val scope = rememberCoroutineScope()
    var showRepo by remember { mutableStateOf<Repo?>(null) }
    var adding by remember { mutableStateOf(false) }
    SettingsSection("Repositories", "${repos.count { it.enabled }} of ${repos.size} turned on") {
        repos.forEach { r ->
            Row(Modifier.fillMaxWidth().clickable { showRepo = r }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.name, style = MaterialTheme.typography.bodyLarge)
                    Text(r.address.removePrefix("https://"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val st = Sync.status[r.id]
                    Text(when {
                        st != null -> st
                        r.error != null -> r.error
                        !r.enabled -> "Off"
                        r.lastSync == 0L -> "Not downloaded yet"
                        else -> "${r.apps} apps · updated ${agoShort(r.lastSync)}"
                    }, style = MaterialTheme.typography.bodySmall,
                        color = if (st == null && r.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(r.enabled, { on ->
                    // Off the main thread: turning one on or off re-sorts which repository shows each app.
                    scope.launch(Dispatchers.IO) {
                        Db.get(ctx).setEnabled(r.id, on); Sync.bump()
                        if (on && r.lastSync == 0L) Sync.start(ctx, r.id)
                    }
                })
            }
        }
        ActionSetting("Add repository", "From its address and fingerprint") { adding = true }
        ActionSetting(if (Sync.running) "Updating…" else "Update repositories now", "Download the newest app lists", enabled = !Sync.running) { Sync.start(ctx) }
    }
    SettingsSection("Updates", "When to check, unstable versions") {
        PrefChoice(Prefs.AUTO_REFRESH, Prefs.REFRESH_DEFAULT, "Update the app lists", Prefs.REFRESH_CHOICES)
        PrefSwitch(Prefs.UNSTABLE, false, "Unstable updates", "Also offer versions newer than the one the developer suggests, such as betas")
        PrefSwitch(Prefs.HIDE_ANTI, false, "Hide apps with anti-features", "Ads, tracking, non-free network services and similar")
        PrefSwitch(Prefs.NOTIFY, true, "Notify about System Replacements updates", "Checks every hour and tells you when one of its apps has a new version")
        // Switched on: Android 13+ asks for notifications first. Either way the hourly check follows the switch.
        val notifyOn = SRSettings.bool(Prefs.NOTIFY, true)
        val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { UpdateJob.schedule(ctx) }
        var wasOn by remember { mutableStateOf(notifyOn) }
        LaunchedEffect(notifyOn) {
            if (notifyOn && !wasOn && !UpdateJob.allowed(ctx) && Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
            wasOn = notifyOn
            UpdateJob.schedule(ctx)
        }
    }
    showRepo?.let { r -> RepoDialog(repos.firstOrNull { it.id == r.id } ?: r) { showRepo = null } }
    if (adding) AddRepoDialog("", "") { adding = false }
}

@Composable
private fun RepoDialog(r: Repo, close: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var deleting by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text(r.name) }, text = {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (r.description.isNotBlank()) Text(r.description.trim(), maxLines = 6, overflow = TextOverflow.Ellipsis)
                Text("Address", style = MaterialTheme.typography.labelLarge)
                Text(r.address, style = MaterialTheme.typography.bodySmall)
                Text("Fingerprint", style = MaterialTheme.typography.labelLarge)
                Text(r.fingerprint.ifEmpty { "Not known yet: taken from the first download" }.chunked(4).joinToString(" "),
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Text(if (r.lastSync == 0L) "Not downloaded yet" else "${r.apps} apps, updated ${agoShort(r.lastSync)}",
                    style = MaterialTheme.typography.bodySmall)
                r.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }, confirmButton = {
        TextButton(onClick = { Sync.start(ctx, r.id); close() }, enabled = r.enabled && !Sync.running) { Text("Update") }
    }, dismissButton = {
        Row {
            TextButton(onClick = { deleting = true }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = close) { Text("Close") }
        }
    })
    if (deleting) AlertDialog(onDismissRequest = { deleting = false }, title = { Text("Delete ${r.name}?") },
        text = { Text("Its apps disappear from Store. Apps you installed from it stay installed, but you won't get their updates.") },
        confirmButton = { TextButton(onClick = {
            scope.launch {
                // Off the main thread: a big repository is thousands of rows. Bumped there too, so closing early can't skip it.
                withContext(Dispatchers.IO) { Db.get(ctx).deleteRepo(r.id); Sync.bump() }
                deleting = false; close()
            }
        }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } })
}

@Composable
fun AddRepoDialog(address0: String, fingerprint0: String, close: () -> Unit) {
    val ctx = LocalContext.current
    var address by remember { mutableStateOf(address0) }
    var fingerprint by remember { mutableStateOf(fingerprint0) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = close, title = { Text("Add repository") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(address, { address = it; problem = null }, label = { Text("Address") }, singleLine = true,
                placeholder = { Text("https://example.org/fdroid/repo") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(fingerprint, { fingerprint = it; problem = null }, label = { Text("Fingerprint (recommended)") },
                modifier = Modifier.fillMaxWidth(), textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace))
            Text(problem ?: "The fingerprint proves the apps really come from this repository. Without it, Store trusts the key it sees first.",
                style = MaterialTheme.typography.bodySmall, color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = {
        TextButton(onClick = {
            val (a, fpFromLink) = parseRepoLink(address)
            val fp = fingerprint.ifBlank { fpFromLink }.replace(Regex("[\\s:]"), "").uppercase()
            val db = Db.get(ctx)
            problem = when {
                !a.startsWith("https://") && !a.startsWith("http://") -> "The address should start with https://"
                fp.isNotEmpty() && !fp.matches(Regex("[0-9A-F]{64}")) -> "A fingerprint is 64 characters, 0-9 and A-F"
                else -> null
            }
            if (problem == null) {
                busy = true
                // The database off the main thread; the refresh is started there too, so closing early can't skip it.
                scope.launch {
                    val added = withContext(Dispatchers.IO) {
                        if (db.repos().any { it.address.equals(a, true) }) false
                        else { val id = db.addRepo(a, fp); Sync.bump(); Sync.start(ctx, id); true }
                    }
                    busy = false
                    if (added) close() else problem = "This repository is already in the list"
                }
            }
        }, enabled = !busy) { Text("Add") }
    }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
