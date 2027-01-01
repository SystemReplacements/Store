package org.sysreplace.store

import org.sysreplace.common.SRSettings
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.TextButton
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Card
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.Manifest
import android.content.Context
import android.content.Intent
import android.text.Html
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.sysreplace.common.openUrl

// ------------------------------------------------------------------------------------------- shared pieces

fun ago(t: Long): String = if (t <= 0) "" else DateUtils.getRelativeTimeSpanString(t, System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS).toString()

/** "just now", "5 minutes ago", "2 days ago". */
fun agoShort(t: Long): String = if (System.currentTimeMillis() - t < 60_000) "just now" else DateUtils.getRelativeTimeSpanString(t).toString()

/** "New" for apps added recently, else when the app was last updated. */
fun freshness(a: App): String = if (a.added > 0 && a.updated - a.added < DateUtils.DAY_IN_MILLIS) "New · ${ago(a.added)}" else "Updated ${ago(a.updated)}"

/** While the app lists download: which repository and how far. */
@Composable
private fun SyncBanner() {
    if (!Sync.running) return
    val ctx = LocalContext.current
    val names by produceState(emptyMap<Long, String>(), Sync.version) { value = withContext(Dispatchers.IO) { Db.get(ctx).repos().associate { it.id to it.name } } }
    val (id, st) = Sync.status.entries.firstOrNull()?.toPair() ?: (null to "Starting")
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("Updating repositories: ${id?.let { names[it] } ?: ""} ${st.lowercase()}".replace("  ", " "), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
fun AppRow(a: App, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().clickable { Nav.go(Screen.AppPage(a.pkg)) }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        AppIcon(a.url(a.icon), 48.dp)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(a.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (a.summary.isNotBlank()) Text(a.summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@Composable
private fun Empty(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackBar(title: String, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = { IconButton(onClick = { Nav.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }, actions = actions)
}

// ------------------------------------------------------------------------------------------- Categories

/**
 * F-Droid's categories, sorted into groups. A category no group names (from another repository) goes under Other.
 * Old F-Droid categories (Internet, Multimedia, Reading, …) sit in the group they now belong to.
 */
private val GROUPS = listOf(
    "Internet & chat" to listOf("Browser", "Email", "Messaging", "Voice & Video Chat", "Social Network", "Forum", "News", "Podcast", "Bookmark",
        "Internet", "Connectivity", "VPN & Proxy", "Cloud Storage & File Sync", "File Transfer", "Phone & SMS"),
    "Media" to listOf("Local Media Player", "Online Media Player", "Gallery", "Multimedia", "Graphics", "Draw", "Music Practice Tool"),
    "Productivity" to listOf("Note", "Task", "Calendar & Agenda", "Writing", "Text Editor", "Ebook Reader", "Reading", "Dictionary",
        "Translation & Dictionary", "Calculator", "Unit Convertor", "Time", "Habit Tracker", "Recipe Manager", "Office"),
    "Money" to listOf("Money", "Finance Manager", "Wallet", "Pass Wallet"),
    "Places & travel" to listOf("Navigation", "Public Transport", "Location Tracker & Sharer", "Weather"),
    "Health & sport" to listOf("Sports & Health", "Workout"),
    "Personalise" to listOf("Launcher", "Keyboard & IME", "Theming", "Wallpaper", "Icon Pack"),
    "System & security" to listOf("System", "App Store & Updater", "Security", "Password & 2FA", "File Encryption & Vault", "Development"),
    "Learning & games" to listOf("Science & Education", "Games"),
)

/** The Store tab: a search bar, then the category groups; a category opens its own page of apps. */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun CategoriesTab() {
    val ctx = LocalContext.current
    val cats by produceState<List<Pair<String, Int>>?>(null, Sync.version, Prefs.hideAnti()) {
        value = withContext(Dispatchers.IO) { Db.get(ctx).categories() }
    }
    val groups = remember(cats) {
        val have = cats.orEmpty().toMap()
        val named = GROUPS.flatMap { it.second }.toSet()
        (GROUPS.map { (g, names) -> g to names.mapNotNull { n -> have[n]?.let { n to it } } } +
            ("Other" to have.filterKeys { it !in named }.toList().sortedBy { it.first.lowercase() }))
            .filter { it.second.isNotEmpty() }
    }
    PullToRefreshBox(isRefreshing = false, onRefresh = { Sync.start(ctx) }, modifier = Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                // Search bar at the top, like F-Droid's categories page.
                Surface(onClick = { Nav.go(Screen.Search) }, shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(12.dp))
                        Text("Search apps", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                SyncBanner()
            }
            if (cats?.isEmpty() == true) item {
                Empty(if (Sync.running) "Downloading the app lists. The first time takes a minute or two."
                    else "No apps yet.")
            }
            items(groups, key = { it.first }) { (group, list) ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(group, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        list.forEach { (name, count) ->
                            Surface(onClick = { Nav.go(Screen.Category(name)) }, shape = MaterialTheme.shapes.large,
                                color = MaterialTheme.colorScheme.secondaryContainer) {
                                Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(name, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
                                    Text("  $count", style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CategoryScreen(name: String) {
    val ctx = LocalContext.current
    val apps by produceState<List<App>?>(null, name, Sync.version, Prefs.hideAnti()) { value = withContext(Dispatchers.IO) { Db.get(ctx).category(name) } }
    Scaffold(topBar = { BackBar(name) }) { pad ->
        val list = apps
        if (list != null) LazyColumn(Modifier.padding(pad).fillMaxSize()) { items(list, key = { it.pkg }) { AppRow(it) } }
    }
}

/** All apps by one author (tap "by …" on an app's page). */
@Composable
fun AuthorScreen(name: String) {
    val ctx = LocalContext.current
    val apps by produceState<List<App>?>(null, name, Sync.version, Prefs.hideAnti()) { value = withContext(Dispatchers.IO) { Db.get(ctx).byAuthor(name) } }
    Scaffold(topBar = { BackBar(name) }) { pad ->
        val list = apps
        if (list != null) LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            item {
                Text(if (list.size == 1) "1 app" else "${list.size} apps", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
            items(list, key = { it.pkg }) { AppRow(it) }
        }
    }
}

// ------------------------------------------------------------------------------------------- Search

@Composable
fun SearchScreen() {
    val ctx = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val results by produceState<List<App>>(emptyList(), query, Sync.version, Prefs.hideAnti()) {
        delay(150)
        value = withContext(Dispatchers.IO) { Db.get(ctx).search(query) }
    }
    Scaffold(topBar = {
        Row(Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Nav.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            TextField(query, { query = it }, Modifier.weight(1f).focusRequester(focus), placeholder = { Text("Search apps") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Filled.Close, "Clear") } },
                colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent))
        }
    }) { pad ->
        when {
            query.isBlank() -> Box(Modifier.padding(pad)) { Empty("Search by name, description or package name") }
            results.isEmpty() -> Box(Modifier.padding(pad)) { Empty("No apps found for \"$query\"") }
            else -> LazyColumn(Modifier.padding(pad).fillMaxSize().imePadding()) { items(results, key = { it.pkg }) { AppRow(it) } }
        }
    }
}

// ------------------------------------------------------------------------------------------- Updates

/** Installed apps with a newer compatible version, signed by the same key, in an enabled repository. */
fun findUpdates(ctx: Context): List<UpdateItem> {
    val db = Db.get(ctx)
    val installed = Installed.all(ctx).associateBy { it.packageName }
    val known = db.known(installed.keys)
    return known.mapNotNull { pkg ->
        val app = db.app(pkg) ?: return@mapNotNull null
        val info = Installed.info(ctx, pkg) ?: return@mapNotNull null
        val have = Installed.versionCode(info)
        val best = Installed.suggested(app, db.versions(pkg), info) ?: return@mapNotNull null
        if (best.vc > have) UpdateItem(app, info.versionName ?: "$have", have, best) else null
    }.sortedBy { it.app.name.lowercase() }
}

/** System Replacements apps that aren't installed, with the version to install. The old App manager is left out. */
fun missingSystemReplacements(ctx: Context): List<Pair<App, Version>> {
    val db = Db.get(ctx)
    return db.systemReplacements().filter { it.pkg != ctx.packageName && it.pkg != "org.sysreplace.appmanager" && Installed.info(ctx, it.pkg) == null }
        .mapNotNull { a -> Installed.suggested(a, db.versions(a.pkg), null)?.let { a to it } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdatesTab() {
    val ctx = LocalContext.current
    val updates by produceState<List<UpdateItem>?>(null, Sync.version, Installed.version, Prefs.unstable()) {
        value = withContext(Dispatchers.IO) { findUpdates(ctx) }
    }
    val missing by produceState(emptyList<Pair<App, Version>>(), Sync.version, Installed.version, Prefs.unstable()) {
        value = withContext(Dispatchers.IO) { runCatching { missingSystemReplacements(ctx) }.getOrDefault(emptyList()) }
    }
    PullToRefreshBox(isRefreshing = false, onRefresh = { Sync.start(ctx) }, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            SyncBanner()
            NotifyCard()
            val list = updates
            when {
                list == null -> {}
                list.isEmpty() && missing.isEmpty() -> Empty("All apps are up to date.")
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    if (list.isEmpty()) item {
                        Text("All apps are up to date.", Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 20.dp),
                            textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (list.isNotEmpty()) item {
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (list.size == 1) "1 update" else "${list.size} updates", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            val pending = list.filter { it.app.pkg !in Installer.tasks }
                            Button(onClick = { pending.forEach { Installer.install(ctx, it.app, it.version) } }, enabled = pending.isNotEmpty()) { Text("Update all") }
                        }
                    }
                    items(list, key = { it.app.pkg }) { u ->
                        Column {
                            AppRow(u.app.copy(summary = if (u.installedName == u.version.vn) "${u.installedName} (${u.installedVc}) → ${u.version.vn} (${u.version.vc})" else "${u.installedName} → ${u.version.vn}")) {
                                Spacer(Modifier.width(8.dp))
                                TaskButton(u.app, u.version, "Update")
                            }
                            TaskProgress(u.app.pkg)
                        }
                    }
                    // System Replacements apps this phone doesn't have yet.
                    if (missing.isNotEmpty()) {
                        item {
                            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp)) {
                                Text("More System Replacements apps", style = MaterialTheme.typography.titleMedium)
                                Text("Not on this phone yet", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        items(missing, key = { "sr:" + it.first.pkg }) { (a, v) ->
                            Column {
                                AppRow(a) {
                                    Spacer(Modifier.width(8.dp))
                                    TaskButton(a, v, "Install")
                                }
                                TaskProgress(a.pkg)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Update/Install button, or a cancel button while downloading. */
@Composable
private fun TaskButton(app: App, v: Version, label: String) {
    val ctx = LocalContext.current
    when (Installer.tasks[app.pkg]) {
        null -> FilledTonalButton(onClick = { Installer.install(ctx, app, v) }) { Text(label) }
        is Task.Downloading -> IconButton(onClick = { Installer.cancel(app.pkg) }) { Icon(Icons.Filled.Close, "Cancel") }
        Task.Installing -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
    }
}

@Composable
private fun TaskProgress(pkg: String) {
    val ctx = LocalContext.current
    when (val t = Installer.tasks[pkg]) {
        is Task.Downloading -> Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            if (t.total > 0) LinearProgressIndicator({ (t.done.toFloat() / t.total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Downloading ${Formatter.formatShortFileSize(ctx, t.done)}" + (if (t.total > 0) " of ${Formatter.formatShortFileSize(ctx, t.total)}" else ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Task.Installing -> Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Installing", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        null -> {}
    }
}

// ------------------------------------------------------------------------------------------- app page

private val ANTI = mapOf(
    "Ads" to "Has advertising", "Tracking" to "Tracks or reports your activity", "NonFreeNet" to "Promotes or depends on non-free network services",
    "NonFreeAdd" to "Promotes non-free add-ons", "NonFreeDep" to "Depends on non-free software", "NonFreeAssets" to "Has non-free assets",
    "UpstreamNonFree" to "The developer's own version is not fully free", "KnownVuln" to "Has a known security vulnerability",
    "NoSourceSince" to "Source code is no longer available", "DisabledAlgorithm" to "Signed with a weak algorithm", "NSFW" to "Contains content for adults",
    "TetheredNet" to "Depends on servers run by the developer", "ApplicationDebuggable" to "Built for debugging",
)

private data class PageData(val app: App?, val versions: List<Version>, val repos: List<Repo>)

@Composable
fun AppScreen(pkg: String, repo: Long?) {
    val ctx = LocalContext.current
    val data by produceState<PageData?>(null, pkg, repo, Sync.version) {
        value = withContext(Dispatchers.IO) {
            val db = Db.get(ctx)
            val app = db.app(pkg, repo)
            PageData(app, if (app != null) db.versions(pkg, app.repo) else emptyList(), db.reposOf(pkg))
        }
    }
    val installed = remember(pkg, Installed.version) { Installed.info(ctx, pkg) }
    val d = data
    val app = d?.app
    Scaffold(topBar = {
        BackBar("")
    }) { pad ->
        when {
            d == null -> {}
            app == null -> Box(Modifier.padding(pad)) {
                Empty(if (Sync.running) "Looking for $pkg… the app lists are still downloading." else "$pkg isn't in any of your repositories.")
            }
            else -> AppPage(app, d.versions, d.repos, installed, Modifier.padding(pad))
        }
    }
}

@Composable
private fun AppPage(app: App, versions: List<Version>, repos: List<Repo>, installed: android.content.pm.PackageInfo?, modifier: Modifier) {
    val ctx = LocalContext.current
    val suggested = remember(versions, installed, Prefs.unstable()) { Installed.suggested(app, versions, installed) }
    val haveVc = installed?.let { Installed.versionCode(it) }
    val description = remember(app.description) {
        Html.fromHtml(app.description.replace("\n", if (app.description.contains("<")) " " else "<br>"), Html.FROM_HTML_MODE_COMPACT).toString().trim()
    }
    val repoName = repos.firstOrNull { it.id == app.repo }?.name ?: ""
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        // Header: icon, name, author.
        item {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                AppIcon(app.url(app.icon), 72.dp)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(app.name, style = MaterialTheme.typography.headlineSmall)
                    if (app.author.isNotBlank()) Text("by ${app.author}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { Nav.go(Screen.Author(app.author)) }.padding(vertical = 2.dp))
                    Text(listOfNotNull(suggested?.let { "Version ${it.vn}" }, app.updated.takeIf { it > 0 }?.let { "updated ${ago(it)}" }).joinToString(", "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        // Buttons: Uninstall on the left, Install / Update / Open on the right.
        item {
            val task = Installer.tasks[app.pkg]
            Column(Modifier.padding(horizontal = 16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (installed != null) OutlinedButton(onClick = { Installer.uninstall(ctx, app.pkg) }, Modifier.weight(1f), enabled = task == null) { Text("Uninstall") }
                    when {
                        task is Task.Downloading -> OutlinedButton(onClick = { Installer.cancel(app.pkg) }, Modifier.weight(1f)) { Text("Cancel") }
                        task == Task.Installing -> Button(onClick = {}, Modifier.weight(1f), enabled = false) { Text("Installing…") }
                        suggested != null && (haveVc == null || suggested.vc > haveVc) ->
                            Button(onClick = { Installer.install(ctx, app, suggested) }, Modifier.weight(1f)) { Text(if (installed == null) "Install" else "Update") }
                        installed != null -> Button(onClick = { Installer.open(ctx, app.pkg) }, Modifier.weight(1f),
                            enabled = ctx.packageManager.getLaunchIntentForPackage(app.pkg) != null) { Text("Open") }
                        else -> Button(onClick = {}, Modifier.weight(1f), enabled = false) { Text("Not available") }
                    }
                }
                if (suggested == null && installed == null) versions.firstOrNull()?.let { v ->
                    Text(Installed.incompatibleReason(v) ?: "No version for this phone", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp))
                }
                if (installed != null && suggested == null && versions.isNotEmpty())
                    Text("The versions here are signed by a different key than the installed app, so they can't update it.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
            Box(Modifier.padding(top = 4.dp)) { TaskProgress(app.pkg) }
        }
        if (app.summary.isNotBlank()) item {
            Text(app.summary, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp))
        }
        if (description.isNotBlank()) item {
            var more by remember { mutableStateOf(false) }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).animateContentSize()) {
                Text(description, style = MaterialTheme.typography.bodyMedium, maxLines = if (more) Int.MAX_VALUE else 6, overflow = TextOverflow.Ellipsis)
                if (description.length > 300 || description.count { it == '\n' } > 5)
                    TextButton(onClick = { more = !more }, contentPadding = PaddingValues(0.dp)) { Text(if (more) "Less" else "More") }
            }
        }
        if (app.antiFeatures.isNotEmpty()) item {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.WarningAmber, null, tint = MaterialTheme.colorScheme.onErrorContainer)
                        Spacer(Modifier.width(8.dp))
                        Text("Anti-features", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                    app.antiFeatures.forEach { Text("• ${ANTI[it] ?: it}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer) }
                }
            }
        }
        if (app.screenshots.isNotEmpty()) item {
            val px = with(LocalDensity.current) { 360.dp.roundToPx() }
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(app.screenshots) { s -> NetImage(app.url(s)!!, px, Modifier.height(320.dp).width(180.dp), scale = androidx.compose.ui.layout.ContentScale.Fit) }
            }
        }
        if (app.whatsNew.isNotBlank()) item {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text("What's new" + (suggested?.let { " in ${it.vn}" } ?: ""), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(app.whatsNew.trim(), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        item {
            Expandable("Links") {
                LinkRow("Source code", app.source)
                LinkRow("Issue tracker", app.issues)
                LinkRow("Website", app.web)
                LinkRow("Changelog", app.changelog)
                LinkRow("Donate", app.donate)
                if (app.license.isNotBlank()) InfoRow("License", app.license)
                InfoRow("Package", app.pkg)
            }
        }
        val perms = suggested?.permissions ?: versions.firstOrNull()?.permissions ?: emptyList()
        if (perms.isNotEmpty()) item {
            Expandable("Permissions (${perms.size})") {
                perms.sorted().forEach { p ->
                    Text(p.substringAfterLast('.').replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
                }
            }
        }
        item {
            Expandable("Versions (${versions.size})") {
                versions.forEach { v -> VersionRow(app, v, haveVc, installed) }
            }
        }
        item {
            var choose by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().clickable(enabled = repos.size > 1) { choose = true }.padding(16.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Repository", style = MaterialTheme.typography.titleSmall)
                    Text(repoName + if (repos.size > 1) " (also in ${repos.size - 1} more)" else "", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (repos.size > 1) Icon(Icons.Filled.ExpandMore, "Choose")
                DropdownMenu(choose, { choose = false }) {
                    repos.forEach { r ->
                        DropdownMenuItem(text = { Text(r.name) }, onClick = {
                            choose = false
                            if (r.id != app.repo) { Nav.back(); Nav.go(Screen.AppPage(app.pkg, r.id)) }
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun Expandable(title: String, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null)
        }
        if (open) Column(Modifier.padding(bottom = 8.dp), content = content)
    }
}

@Composable
private fun LinkRow(label: String, url: String) {
    if (url.isBlank()) return
    val ctx = LocalContext.current
    Column(Modifier.fillMaxWidth().clickable { openUrl(ctx, url) }.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        Text(url.removePrefix("https://"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun VersionRow(app: App, v: Version, haveVc: Long?, installed: android.content.pm.PackageInfo?) {
    val ctx = LocalContext.current
    val reason = Installed.incompatibleReason(v)
    val signer = remember(installed) { installed?.let { Installed.signer(it) } }
    val wrongKey = signer != null && v.signer.isNotEmpty() && !v.signer.equals(signer, true)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Version ${v.vn}" + if (v.vc == haveVc) " · installed" else "", style = MaterialTheme.typography.bodyLarge)
            Text(listOfNotNull(v.added.takeIf { it > 0 }?.let { ago(it) }, v.size.takeIf { it > 0 }?.let { Formatter.formatShortFileSize(ctx, it) },
                "Android ${Installed.androidName(v.minSdk)}+").joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val note = reason ?: if (wrongKey) "Signed by a different key than the installed app" else null
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        // Android doesn't let a store install an older version over a newer one, so only newer ones get a button.
        if (reason == null && !wrongKey && (haveVc == null || v.vc > haveVc) && Installer.tasks[app.pkg] == null)
            TextButton(onClick = { Installer.install(ctx, app, v) }) { Text(if (haveVc == null) "Install" else "Update") }
    }
}

/** Asks once (Android 13+) for notifications, for the hourly System Replacements update check. */
@Composable
private fun NotifyCard() {
    val ctx = LocalContext.current
    var allowed by remember { mutableStateOf(UpdateJob.allowed(ctx)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        allowed = ok
        if (!ok) SRSettings.set(ASKED_NOTIFY, true)
        UpdateJob.schedule(ctx)
    }
    if (allowed || !SRSettings.bool(Prefs.NOTIFY, true) || SRSettings.bool(ASKED_NOTIFY, false)) return
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 4.dp)) {
            Text("Get notified about System Replacements updates?", style = MaterialTheme.typography.titleSmall)
            Text("Store checks every hour and tells you when one of its apps has a new version. You can turn it off in Settings.",
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp, end = 8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { SRSettings.set(ASKED_NOTIFY, true) }) { Text("Not now") }
                TextButton(onClick = { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Allow") }
            }
        }
    }
}

private const val ASKED_NOTIFY = "st_notify_asked"
