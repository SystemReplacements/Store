package org.sysreplace.store

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** A repository: where app lists and APKs come from, and the key its app list must be signed with. */
data class Repo(
    val id: Long, val name: String, val address: String, val fingerprint: String, val enabled: Boolean, val prio: Int,
    val description: String, val lastSync: Long, val timestamp: Long, val error: String?, val apps: Int = 0,
)

/** One app as a repository describes it (text in the phone's language where the repository has it). */
data class App(
    val repo: Long, val pkg: String, val name: String, val summary: String, val description: String, val icon: String?,
    val categories: List<String>, val antiFeatures: List<String>, val license: String, val author: String,
    val source: String, val issues: String, val web: String, val changelog: String, val donate: String,
    val added: Long, val updated: Long, val suggestedVc: Long, val whatsNew: String, val screenshots: List<String>,
    val feature: String?, val address: String,
) {
    /** Full URL for a path inside the repository. */
    fun url(path: String?) = path?.let { "$address/$it" }
}

/** One APK of an app. */
data class Version(
    val repo: Long, val pkg: String, val vc: Long, val vn: String, val apk: String, val hash: String, val size: Long,
    val minSdk: Int, val maxSdk: Int, val targetSdk: Int, val abis: List<String>, val added: Long, val signer: String,
    val permissions: List<String>, val address: String,
)

/** Everything Store knows, in one SQLite file. The app lists are only a copy: a refresh downloads them again. */
class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "store.db", null, 1) {
    companion object {
        @Volatile private var instance: Db? = null
        fun get(ctx: Context) = instance ?: synchronized(this) { instance ?: Db(ctx.applicationContext).also { instance = it } }
        const val SEP = "\u001f"
    }

    // Readers (the screens) don't wait for a refresh's long write transaction, and writes are cheaper.
    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE repos(id INTEGER PRIMARY KEY, name TEXT, address TEXT UNIQUE, fingerprint TEXT, enabled INTEGER,
            prio INTEGER, description TEXT DEFAULT '', last_sync INTEGER DEFAULT 0, timestamp INTEGER DEFAULT 0, etag TEXT, error TEXT)""")
        db.execSQL("""CREATE TABLE apps(repo INTEGER, pkg TEXT, name TEXT, summary TEXT, description TEXT, icon TEXT, categories TEXT,
            anti TEXT, license TEXT, author TEXT, source TEXT, issues TEXT, web TEXT, changelog TEXT, donate TEXT, added INTEGER,
            updated INTEGER, suggested INTEGER, whats_new TEXT, shots TEXT, feature TEXT, shown INTEGER DEFAULT 0, PRIMARY KEY(repo, pkg))""")
        db.execSQL("""CREATE TABLE versions(repo INTEGER, pkg TEXT, vc INTEGER, vn TEXT, apk TEXT, hash TEXT, size INTEGER, min_sdk INTEGER,
            max_sdk INTEGER, target_sdk INTEGER, abis TEXT, added INTEGER, signer TEXT, perms TEXT)""")
        db.execSQL("CREATE INDEX apps_pkg ON apps(pkg)")
        db.execSQL("CREATE INDEX apps_updated ON apps(shown, updated)")
        db.execSQL("CREATE INDEX versions_pkg ON versions(pkg, repo)")
        DEFAULT_REPOS.forEachIndexed { i, r ->
            db.insert("repos", null, ContentValues().apply {
                put("name", r.name); put("address", r.address); put("fingerprint", r.fingerprint); put("enabled", if (r.enabled) 1 else 0)
                put("prio", i); put("description", r.description)
            })
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    // ------------------------------------------------------------------------------------------- repos

    fun repos(): List<Repo> = readableDatabase.rawQuery(
        "SELECT id, name, address, fingerprint, enabled, prio, description, last_sync, timestamp, error, " +
            "(SELECT COUNT(*) FROM apps a WHERE a.repo = r.id) FROM repos r ORDER BY prio", null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(Repo(c.getLong(0), c.getString(1), c.getString(2), c.getString(3) ?: "", c.getInt(4) == 1, c.getInt(5),
                c.getString(6) ?: "", c.getLong(7), c.getLong(8), c.getString(9), c.getInt(10)))
        }
    }

    fun etag(id: Long): String? = readableDatabase.rawQuery("SELECT etag FROM repos WHERE id = ?", arrayOf("$id")).use { if (it.moveToFirst()) it.getString(0) else null }

    fun addRepo(address: String, fingerprint: String): Long {
        val prio = readableDatabase.rawQuery("SELECT COALESCE(MAX(prio), 0) + 1 FROM repos", null).use { it.moveToFirst(); it.getInt(0) }
        return writableDatabase.insert("repos", null, ContentValues().apply {
            put("name", address.substringAfter("://").substringBefore('/')); put("address", address); put("fingerprint", fingerprint)
            put("enabled", 1); put("prio", prio)
        })
    }

    fun setEnabled(id: Long, on: Boolean) {
        writableDatabase.execSQL("UPDATE repos SET enabled = ? WHERE id = ?", arrayOf(if (on) 1 else 0, id))
        refreshShown()
    }

    fun deleteRepo(id: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("versions", "repo = ?", arrayOf("$id"))
            db.delete("apps", "repo = ?", arrayOf("$id"))
            db.delete("repos", "id = ?", arrayOf("$id"))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        refreshShown()
    }

    fun syncDone(id: Long, name: String?, description: String?, timestamp: Long, etag: String?, fingerprint: String?) {
        writableDatabase.update("repos", ContentValues().apply {
            // The starting repositories keep their short names; added ones take the name the repository gives itself.
            val address = readableDatabase.rawQuery("SELECT address FROM repos WHERE id = ?", arrayOf("$id")).use { if (it.moveToFirst()) it.getString(0) else "" }
            if (!name.isNullOrBlank() && DEFAULT_REPOS.none { it.address == address }) put("name", name)
            if (description != null) put("description", description)
            put("timestamp", timestamp); put("last_sync", System.currentTimeMillis()); put("etag", etag); putNull("error")
            if (fingerprint != null) put("fingerprint", fingerprint)
        }, "id = ?", arrayOf("$id"))
    }

    fun syncChecked(id: Long) = writableDatabase.execSQL("UPDATE repos SET last_sync = ?, error = NULL WHERE id = ?", arrayOf(System.currentTimeMillis(), id))
    fun syncFailed(id: Long, error: String) = writableDatabase.execSQL("UPDATE repos SET error = ? WHERE id = ?", arrayOf(error, id))

    /**
     * An app in several repositories shows from the first one in the list (the same order F-Droid uses
     * for repository priority). Worked out once after each change instead of on every query.
     */
    fun refreshShown() {
        writableDatabase.execSQL("""UPDATE apps SET shown = (repo = (SELECT a2.repo FROM apps a2 JOIN repos r2 ON r2.id = a2.repo
            WHERE a2.pkg = apps.pkg AND r2.enabled = 1 ORDER BY r2.prio LIMIT 1))""")
    }

    // ------------------------------------------------------------------------------------------- apps

    private val appCols = "a.repo, a.pkg, a.name, a.summary, a.description, a.icon, a.categories, a.anti, a.license, a.author, a.source, " +
        "a.issues, a.web, a.changelog, a.donate, a.added, a.updated, a.suggested, a.whats_new, a.shots, a.feature, r.address"

    private fun Cursor.app() = App(getLong(0), getString(1), getString(2) ?: getString(1), getString(3) ?: "", getString(4) ?: "", getString(5),
        split(getString(6)), split(getString(7)), getString(8) ?: "", getString(9) ?: "", getString(10) ?: "", getString(11) ?: "",
        getString(12) ?: "", getString(13) ?: "", getString(14) ?: "", getLong(15), getLong(16), getLong(17), getString(18) ?: "",
        split(getString(19)), getString(20), getString(21))

    private fun split(s: String?) = if (s.isNullOrEmpty()) emptyList() else s.split(SEP)

    private fun apps(where: String, args: Array<String>, order: String, limit: Int): List<App> = readableDatabase.rawQuery(
        "SELECT $appCols FROM apps a JOIN repos r ON r.id = a.repo WHERE a.shown = 1 ${if (where.isNotEmpty()) "AND $where" else ""} " +
            "${hideAnti()} ORDER BY $order LIMIT $limit", args,
    ).use { c -> buildList { while (c.moveToNext()) add(c.app()) } }

    private fun hideAnti() = if (Prefs.hideAnti()) "AND (a.anti IS NULL OR a.anti = '')" else ""

    fun category(name: String, limit: Int = 2000) = apps("(a.categories = ? OR a.categories LIKE ? OR a.categories LIKE ? OR a.categories LIKE ?)",
        arrayOf(name, "$name$SEP%", "%$SEP$name", "%$SEP$name$SEP%"), "a.updated DESC", limit)

    /** Every System Replacements app in the lists, by name. */
    fun systemReplacements() = apps("a.pkg LIKE 'org.sysreplace.%'", emptyArray(), "a.name COLLATE NOCASE", 200)

    /** Every app by [name] (same author name, any letter case), newest first. */
    fun byAuthor(name: String, limit: Int = 2000) = apps("a.author = ? COLLATE NOCASE", arrayOf(name.trim()), "a.updated DESC", limit)

    /** Every category with its app count, most apps first. */
    fun categories(): List<Pair<String, Int>> {
        val count = HashMap<String, Int>()
        readableDatabase.rawQuery("SELECT a.categories FROM apps a WHERE a.shown = 1 ${hideAnti()}", null).use { c ->
            while (c.moveToNext()) split(c.getString(0)).forEach { count[it] = (count[it] ?: 0) + 1 }
        }
        return count.entries.sortedBy { it.key.lowercase() }.map { it.key to it.value }
    }

    fun search(q: String, limit: Int = 300): List<App> {
        val t = q.trim()
        if (t.isEmpty()) return emptyList()
        val like = "%" + t.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        return apps("(a.name LIKE ? ESCAPE '\\' OR a.summary LIKE ? ESCAPE '\\' OR a.pkg LIKE ? ESCAPE '\\' OR a.description LIKE ? ESCAPE '\\')",
            arrayOf(like, like, like, like, t.lowercase(), "${t.lowercase()}%", like, like),
            "CASE WHEN lower(a.name) = ? THEN 0 WHEN lower(a.name) LIKE ? THEN 1 WHEN a.name LIKE ? ESCAPE '\\' THEN 2 " +
                "WHEN a.summary LIKE ? ESCAPE '\\' THEN 3 ELSE 4 END, a.updated DESC", limit)
    }

    /** The app as shown (from its first repository), or from [repo] when given. */
    fun app(pkg: String, repo: Long? = null): App? = readableDatabase.rawQuery(
        "SELECT $appCols FROM apps a JOIN repos r ON r.id = a.repo WHERE a.pkg = ? AND " +
            (if (repo != null) "a.repo = $repo" else "r.enabled = 1 ORDER BY a.shown DESC, r.prio") + " LIMIT 1", arrayOf(pkg),
    ).use { c -> if (c.moveToFirst()) c.app() else null }

    /** Repositories that have [pkg], first one first. */
    fun reposOf(pkg: String): List<Repo> = repos().filter { r -> r.enabled &&
        readableDatabase.rawQuery("SELECT 1 FROM apps WHERE repo = ? AND pkg = ?", arrayOf("${r.id}", pkg)).use { it.moveToFirst() } }

    fun versions(pkg: String, repo: Long? = null): List<Version> = readableDatabase.rawQuery(
        "SELECT v.repo, v.pkg, v.vc, v.vn, v.apk, v.hash, v.size, v.min_sdk, v.max_sdk, v.target_sdk, v.abis, v.added, v.signer, v.perms, r.address " +
            "FROM versions v JOIN repos r ON r.id = v.repo WHERE v.pkg = ? AND r.enabled = 1 ${if (repo != null) "AND v.repo = $repo" else ""} " +
            "ORDER BY v.vc DESC, r.prio", arrayOf(pkg),
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(Version(c.getLong(0), c.getString(1), c.getLong(2), c.getString(3) ?: "", c.getString(4), c.getString(5) ?: "",
                c.getLong(6), c.getInt(7), c.getInt(8), c.getInt(9), split(c.getString(10)), c.getLong(11), c.getString(12) ?: "",
                split(c.getString(13)), c.getString(14)))
        }
    }

    /** Packages that some enabled repository has, from the given set. */
    fun known(pkgs: Collection<String>): Set<String> {
        val out = HashSet<String>()
        pkgs.chunked(400).forEach { chunk ->
            readableDatabase.rawQuery("SELECT DISTINCT a.pkg FROM apps a JOIN repos r ON r.id = a.repo WHERE r.enabled = 1 AND a.pkg IN (" +
                chunk.joinToString(",") { "?" } + ")", chunk.toTypedArray()).use { c -> while (c.moveToNext()) out += c.getString(0) }
        }
        return out
    }
}
