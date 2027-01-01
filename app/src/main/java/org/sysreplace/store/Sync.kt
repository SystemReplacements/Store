package org.sysreplace.store

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.util.JsonReader
import android.util.JsonToken
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.sysreplace.common.SRSettings
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.jar.JarFile

data class DefaultRepo(val name: String, val address: String, val fingerprint: String, val enabled: Boolean, val description: String)

/** The repositories Store starts with. Fingerprints checked against each project's own page. */
val DEFAULT_REPOS = listOf(
    DefaultRepo("F-Droid", "https://f-droid.org/repo", "43238D512C1E5EB2D6569F4A3AFBF5523418B82E0A3ED1552770ABB9A9C9CCAB", true,
        "The official F-Droid repository: free and open source apps, built from source by F-Droid."),
    DefaultRepo("System Replacements", "https://raw.githubusercontent.com/SystemReplacements/SystemReplacements/fdroid/repo",
        "9B33DF9B6F7C7E2A0180B2B9B7A68FFDC9E9A68BA366ADB3BBCB088EE787CA8D", true,
        "Simple, open source replacements for the system apps."),
    DefaultRepo("IzzyOnDroid", "https://apt.izzysoft.de/fdroid/repo", "3BF0D6ABFEAE2F401707B6D966BE743BF0EEE49C2561B9BA39073711F628937A", true,
        "Open source apps as their developers publish them, checked by IzzyOnDroid."),
    DefaultRepo("microG", "https://microg.org/fdroid/repo", "9BD06727E62796C0130EB6DAB39B73157451582CBD138E86C468ACC395D14165", true,
        "microG Services and related apps."),
    DefaultRepo("Guardian Project", "https://guardianproject.info/fdroid/repo", "B7C2EEFD8DAC7806AF67DFCD92EB18126BC08312A7F2D6F3862E46013C7A6135", true,
        "Privacy and security apps from the Guardian Project."),
)

/** Store's own settings. */
object Prefs {
    const val UNSTABLE = "st_unstable"
    const val HIDE_ANTI = "st_hide_anti"
    const val AUTO_REFRESH = "st_refresh"
    const val REFRESH_DEFAULT = "open2h"
    val REFRESH_CHOICES = listOf("open2h" to "Every time Store opens, and every 2 hours", "always" to "Every time Store opens",
        "day" to "Once a day", "never" to "Only when I pull down to refresh")
    /** How old the app lists may get while Store is open ("open2h"). */
    const val TWO_HOURS = 2 * 3600_000L
    fun unstable() = SRSettings.bool(UNSTABLE, false)
    fun hideAnti() = SRSettings.bool(HIDE_ANTI, false)
    /** A notification when a System Replacements app has an update, checked every hour. */
    const val NOTIFY = "st_notify"
}

/** Downloads the repositories' app lists. Runs outside any screen, so leaving one doesn't stop it. */
object Sync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var running by mutableStateOf(false); private set
    /** Repository id → what is happening ("Downloading 40%", "Reading 1200 apps"). */
    val status = mutableStateMapOf<Long, String>()
    /** Goes up after every change to the app lists, so screens read them again. */
    var version by mutableIntStateOf(0); private set

    fun bump() { version++ }

    /** Refresh when the chosen setting says so (on opening Store). */
    fun auto(ctx: Context) {
        val repos = Db.get(ctx).repos().filter { it.enabled }
        val never = repos.any { it.lastSync == 0L }
        val due = when (SRSettings.string(Prefs.AUTO_REFRESH, Prefs.REFRESH_DEFAULT)) {
            "always", "open2h" -> true
            "never" -> false
            else -> repos.any { System.currentTimeMillis() - it.lastSync > 20 * 3600_000L }
        }
        if (never || due) start(ctx)
    }

    /** With "every 2 hours": a refresh when Store comes back (or stays open) and the lists are 2 hours old. */
    fun every2h(ctx: Context) {
        if (SRSettings.string(Prefs.AUTO_REFRESH, Prefs.REFRESH_DEFAULT) != "open2h") return
        val repos = Db.get(ctx).repos().filter { it.enabled }
        if (repos.any { System.currentTimeMillis() - it.lastSync >= Prefs.TWO_HOURS }) start(ctx)
    }

    /** Asked for while a refresh was running (a repository just added, say): done right after it. */
    private var pending: ((Repo) -> Boolean)? = null

    fun start(ctx: Context, only: Long? = null) {
        val which: (Repo) -> Boolean = { only == null || it.id == only }
        // The same lock as [now], so two refreshes never run at once; a request meanwhile isn't lost.
        synchronized(this) {
            if (running) {
                val before = pending
                pending = if (before == null) which else { r -> before(r) || which(r) }
                return
            }
            running = true
        }
        val app = ctx.applicationContext
        scope.launch { run(app, which) }
    }

    /** Refreshes these repositories on this thread (the hourly check); false if a refresh was already running. */
    fun now(ctx: Context, which: (Repo) -> Boolean): Boolean {
        synchronized(this) { if (running) return false; running = true }
        run(ctx.applicationContext, which)
        return true
    }

    private fun run(app: Context, which: (Repo) -> Boolean) {
        try {
            val db = Db.get(app)
            db.repos().filter { it.enabled && which(it) }.forEach { r ->
                status[r.id] = "Connecting"
                runCatching { syncRepo(app, db, r) }.onFailure { e ->
                    db.syncFailed(r.id, (e.message ?: e.javaClass.simpleName).take(200))
                }
                status.remove(r.id)
                version++
            }
            db.refreshShown()
        } finally {
            status.clear()
            val next = synchronized(this) { pending.also { pending = null; if (it == null) running = false } }
            version++
            if (next != null) scope.launch { run(app, next) }
        }
    }

    private fun syncRepo(ctx: Context, db: Db, r: Repo) {
        val dir = File(ctx.cacheDir, "index").apply { mkdirs() }
        val jar = File(dir, "${r.id}.jar")
        val conn = (URL("${r.address}/index-v1.jar").openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 30_000
            setRequestProperty("User-Agent", "Store")
            val etag = db.etag(r.id)
            if (etag != null && r.lastSync > 0 && r.error == null) setRequestProperty("If-None-Match", etag)
        }
        try {
            when (conn.responseCode) {
                304 -> { db.syncChecked(r.id); return }
                200 -> {}
                else -> throw IllegalStateException("The server answered ${conn.responseCode}")
            }
            val total = conn.contentLengthLong
            conn.inputStream.use { inp ->
                jar.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1L
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        val pct = if (total > 0) done * 100 / total else done / (1024 * 1024)
                        if (pct != last) { last = pct; status[r.id] = if (total > 0) "Downloading $pct%" else "Downloading $pct MB" }
                    }
                }
            }
            read(db, r, jar, conn.getHeaderField("ETag"))
        } finally {
            conn.disconnect()
            jar.delete()
        }
    }

    /**
     * Reads index-v1.json from the signed jar into the database, all in one transaction that is only kept when
     * the jar turns out to be signed with the repository's key (the signature is known once the entry is read).
     */
    private fun read(db: Db, r: Repo, jarFile: File, etag: String?) {
        JarFile(jarFile, true).use { jar ->
            val entry = jar.getJarEntry("index-v1.json") ?: throw IllegalStateException("No app list in this repository")
            val w = db.writableDatabase
            w.beginTransaction()
            try {
                w.delete("versions", "repo = ?", arrayOf("${r.id}"))
                w.delete("apps", "repo = ?", arrayOf("${r.id}"))
                status[r.id] = "Reading the app list"
                // Read to the very end: only then has the jar checked the signature.
                val info = jar.getInputStream(entry).use { ins ->
                    val keepOpen = object : java.io.FilterInputStream(ins) { override fun close() {} }
                    parse(w, r, keepOpen).also { val buf = ByteArray(8192); while (ins.read(buf) >= 0) Unit }
                }
                val certs = entry.certificates
                if (certs == null || certs.size != 1) throw SecurityException("The app list isn't signed")
                val fp = hex(MessageDigest.getInstance("SHA-256").digest(certs[0].encoded))
                if (r.fingerprint.isNotEmpty() && !fp.equals(r.fingerprint, ignoreCase = true))
                    throw SecurityException("Signed with a different key than this repository's. Nothing was changed.")
                if (r.timestamp > 0 && info.timestamp in 1 until r.timestamp)
                    throw SecurityException("This app list is older than the one Store already had. Nothing was changed.")
                db.syncDone(r.id, info.name, info.description, info.timestamp, etag, if (r.fingerprint.isEmpty()) fp else null)
                w.setTransactionSuccessful()
            } finally {
                w.endTransaction()
            }
        }
    }

    private class RepoInfo(var name: String? = null, var description: String? = null, var timestamp: Long = 0)

    private fun parse(w: SQLiteDatabase, r: Repo, input: InputStream): RepoInfo {
        val info = RepoInfo()
        val appStmt = w.compileStatement("INSERT OR REPLACE INTO apps(repo, pkg, name, summary, description, icon, categories, anti, license, author, " +
            "source, issues, web, changelog, donate, added, updated, suggested, whats_new, shots, feature) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
        val verStmt = w.compileStatement("INSERT INTO versions(repo, pkg, vc, vn, apk, hash, size, min_sdk, max_sdk, target_sdk, abis, added, signer, perms) " +
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
        var apps = 0
        JsonReader(InputStreamReader(input, Charsets.UTF_8).buffered(64 * 1024)).use { j ->
            j.beginObject()
            while (j.hasNext()) when (j.nextName()) {
                "repo" -> {
                    j.beginObject()
                    while (j.hasNext()) when (j.nextName()) {
                        "name" -> info.name = j.str()
                        "description" -> info.description = j.str()
                        "timestamp" -> info.timestamp = j.long()
                        else -> j.skipValue()
                    }
                    j.endObject()
                }
                "apps" -> {
                    j.beginArray()
                    while (j.hasNext()) {
                        readApp(j, r, appStmt)
                        if (++apps % 200 == 0) status[r.id] = "Reading $apps apps"
                    }
                    j.endArray()
                }
                "packages" -> {
                    j.beginObject()
                    while (j.hasNext()) {
                        val pkg = j.nextName()
                        j.beginArray()
                        while (j.hasNext()) readVersion(j, r, pkg, verStmt)
                        j.endArray()
                    }
                    j.endObject()
                }
                else -> j.skipValue()
            }
            j.endObject()
        }
        return info
    }

    private fun readApp(j: JsonReader, r: Repo, st: android.database.sqlite.SQLiteStatement) {
        val f = HashMap<String, Any?>()
        var localized: Map<String, Map<String, Any?>> = emptyMap()
        j.beginObject()
        while (j.hasNext()) when (val k = j.nextName()) {
            "categories", "antiFeatures" -> f[k] = j.strings()
            "localized" -> localized = j.localized()
            "added", "lastUpdated", "suggestedVersionCode" -> f[k] = j.long()
            else -> if (j.peek() == JsonToken.STRING) f[k] = j.nextString() else j.skipValue()
        }
        j.endObject()
        val pkg = f["packageName"] as? String ?: return
        val locKey = pickLocale(localized.keys)
        val loc = localized[locKey] ?: emptyMap()
        fun text(k: String) = (loc[k] as? String)?.takeIf { it.isNotBlank() } ?: (f[k] as? String) ?: ""
        val icon = (loc["icon"] as? String)?.let { "$pkg/$locKey/$it" }
            ?: localized.entries.firstNotNullOfOrNull { (l, m) -> (m["icon"] as? String)?.let { "$pkg/$l/$it" } }
            ?: (f["icon"] as? String)?.let { "icons-640/$it" }
        // Screenshots from the chosen language, else from any language that has them.
        val (shotLoc, shots) = (listOf(locKey) + localized.keys).firstNotNullOfOrNull { l ->
            @Suppress("UNCHECKED_CAST") (localized[l]?.get("phoneScreenshots") as? List<String>)?.takeIf { it.isNotEmpty() }?.let { l to it }
        } ?: (null to emptyList())
        val feature = (loc["featureGraphic"] as? String)?.let { "$pkg/$locKey/$it" }
        st.clearBindings()
        st.bindLong(1, r.id)
        st.bindString(2, pkg)
        st.bindString(3, text("name").ifEmpty { pkg })
        st.bindString(4, text("summary"))
        st.bindString(5, text("description"))
        if (icon != null) st.bindString(6, icon) else st.bindNull(6)
        @Suppress("UNCHECKED_CAST") st.bindString(7, ((f["categories"] as? List<String>) ?: emptyList()).joinToString(Db.SEP))
        @Suppress("UNCHECKED_CAST") st.bindString(8, ((f["antiFeatures"] as? List<String>) ?: emptyList()).joinToString(Db.SEP))
        st.bindString(9, f["license"] as? String ?: "")
        st.bindString(10, f["authorName"] as? String ?: "")
        st.bindString(11, f["sourceCode"] as? String ?: "")
        st.bindString(12, f["issueTracker"] as? String ?: "")
        st.bindString(13, f["webSite"] as? String ?: "")
        st.bindString(14, f["changelog"] as? String ?: "")
        st.bindString(15, (f["donate"] as? String) ?: (f["liberapay"] as? String)?.let { "https://liberapay.com/$it" } ?: "")
        st.bindLong(16, f["added"] as? Long ?: 0)
        st.bindLong(17, f["lastUpdated"] as? Long ?: 0)
        st.bindLong(18, f["suggestedVersionCode"] as? Long ?: 0)
        st.bindString(19, text("whatsNew"))
        st.bindString(20, shots.joinToString(Db.SEP) { "$pkg/$shotLoc/phoneScreenshots/$it" })
        if (feature != null) st.bindString(21, feature) else st.bindNull(21)
        st.executeInsert()
    }

    private fun readVersion(j: JsonReader, r: Repo, pkg: String, st: android.database.sqlite.SQLiteStatement) {
        var vc = 0L; var vn = ""; var apk = ""; var hash = ""; var size = 0L; var min = 1; var max = 0; var target = 0; var added = 0L; var signer = ""
        var hashType = ""
        var abis = emptyList<String>()
        val perms = ArrayList<String>()
        j.beginObject()
        while (j.hasNext()) when (j.nextName()) {
            "versionCode" -> vc = j.long()
            "versionName" -> vn = j.str() ?: ""
            "apkName" -> apk = j.str() ?: ""
            "hash" -> hash = j.str() ?: ""
            "hashType" -> hashType = j.str() ?: ""
            "size" -> size = j.long()
            "minSdkVersion" -> min = j.long().toInt()
            "maxSdkVersion" -> max = j.long().toInt()
            "targetSdkVersion" -> target = j.long().toInt()
            "added" -> added = j.long()
            "signer" -> signer = j.str() ?: ""
            "nativecode" -> abis = j.strings()
            "uses-permission", "uses-permission-sdk-23" -> {
                j.beginArray()
                while (j.hasNext()) {
                    if (j.peek() == JsonToken.BEGIN_ARRAY) {
                        j.beginArray()
                        if (j.hasNext()) j.str()?.let { perms += it }
                        while (j.hasNext()) j.skipValue()
                        j.endArray()
                    } else j.skipValue()
                }
                j.endArray()
            }
            else -> j.skipValue()
        }
        j.endObject()
        if (apk.isEmpty()) return
        // Only SHA-256 is checked when installing: any other kind counts as no checksum (and is refused then).
        if (hashType.isNotEmpty() && !hashType.equals("sha256", true)) hash = ""
        st.clearBindings()
        st.bindLong(1, r.id); st.bindString(2, pkg); st.bindLong(3, vc); st.bindString(4, vn); st.bindString(5, apk); st.bindString(6, hash)
        st.bindLong(7, size); st.bindLong(8, min.toLong()); st.bindLong(9, max.toLong()); st.bindLong(10, target.toLong())
        st.bindString(11, abis.joinToString(Db.SEP)); st.bindLong(12, added); st.bindString(13, signer); st.bindString(14, perms.distinct().joinToString(Db.SEP))
        st.executeInsert()
    }

    /** The phone's language first, then English, then whatever the app has. */
    private fun pickLocale(keys: Set<String>): String? {
        if (keys.isEmpty()) return null
        val l = Locale.getDefault()
        val tag = l.toLanguageTag()
        return keys.firstOrNull { it.equals(tag, true) }
            ?: keys.firstOrNull { it.equals(l.language, true) }
            ?: keys.firstOrNull { it.substringBefore('-').equals(l.language, true) }
            ?: keys.firstOrNull { it == "en-US" } ?: keys.firstOrNull { it == "en" } ?: keys.firstOrNull { it.startsWith("en") }
            ?: keys.first()
    }

    private fun JsonReader.str(): String? = if (peek() == JsonToken.NULL) { nextNull(); null } else if (peek() == JsonToken.STRING || peek() == JsonToken.NUMBER) nextString() else { skipValue(); null }
    private fun JsonReader.long(): Long = when (peek()) {
        JsonToken.NUMBER -> runCatching { nextLong() }.getOrElse { 0L }
        JsonToken.STRING -> nextString().toLongOrNull() ?: 0L
        else -> { skipValue(); 0L }
    }
    private fun JsonReader.strings(): List<String> {
        if (peek() != JsonToken.BEGIN_ARRAY) { skipValue(); return emptyList() }
        val out = ArrayList<String>()
        beginArray(); while (hasNext()) str()?.let { out += it }; endArray()
        return out
    }
    private fun JsonReader.localized(): Map<String, Map<String, Any?>> {
        val out = HashMap<String, Map<String, Any?>>()
        beginObject()
        while (hasNext()) {
            val loc = nextName()
            val m = HashMap<String, Any?>()
            beginObject()
            while (hasNext()) when (val k = nextName()) {
                "name", "summary", "description", "whatsNew", "icon", "featureGraphic" -> m[k] = str()
                "phoneScreenshots" -> m[k] = strings()
                else -> skipValue()
            }
            endObject()
            out[loc] = m
        }
        endObject()
        return out
    }

    fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }

    /** ABIs this phone can run, best first. */
    val abis: List<String> = Build.SUPPORTED_ABIS.toList()
}
