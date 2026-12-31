package org.sysreplace.store

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** What an app is doing right now in Store. */
sealed class Task {
    data class Downloading(val done: Long, val total: Long) : Task()
    data object Installing : Task()
}

/** Installed apps, and the versions a repository has for them. */
object Installed {
    /** Goes up when an app is installed, updated or removed. */
    var version by mutableIntStateOf(0)

    fun info(ctx: Context, pkg: String): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= 28) ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        else @Suppress("DEPRECATION") ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
    }.getOrNull()

    fun versionCode(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()

    /** SHA-256 of the installed app's signing certificate, the same way repositories list "signer". */
    fun signer(p: PackageInfo): String? = runCatching {
        val sig = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }?.lastOrNull()
        else @Suppress("DEPRECATION") p.signatures?.firstOrNull()
        sig?.let { Sync.hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())).lowercase() }
    }.getOrNull()

    fun all(ctx: Context): List<PackageInfo> = runCatching { ctx.packageManager.getInstalledPackages(0) }.getOrDefault(emptyList())

    /** Can this phone run [v]? Android version and processor type. */
    fun compatible(v: Version): Boolean {
        if (v.minSdk > Build.VERSION.SDK_INT) return false
        if (v.maxSdk in 1 until Build.VERSION.SDK_INT) return false
        if (v.abis.isNotEmpty() && v.abis.none { it in Sync.abis }) return false
        return true
    }

    /** Why [v] can't be installed, or null when it can. */
    fun incompatibleReason(v: Version): String? = when {
        v.minSdk > Build.VERSION.SDK_INT -> "Needs Android ${androidName(v.minSdk)} or newer"
        v.maxSdk in 1 until Build.VERSION.SDK_INT -> "Only up to Android ${androidName(v.maxSdk)}"
        v.abis.isNotEmpty() && v.abis.none { it in Sync.abis } -> "Not for this processor (${v.abis.joinToString()})"
        else -> null
    }

    /**
     * The version to offer: the newest compatible one, not past the developer's suggested version unless
     * unstable updates are on, and for an installed app only ones signed by the same key (others can't
     * install over it).
     */
    fun suggested(app: App?, versions: List<Version>, installed: PackageInfo?): Version? {
        val signer = installed?.let { signer(it) }
        val ok = versions.filter { compatible(it) && (signer == null || it.signer.isEmpty() || it.signer.equals(signer, true)) }
        val cap = app?.suggestedVc ?: 0
        return (if (!Prefs.unstable() && cap > 0) ok.filter { it.vc <= cap }.ifEmpty { ok } else ok).maxByOrNull { it.vc }
    }

    fun androidName(sdk: Int) = when (sdk) {
        16 -> "4.1"; 17 -> "4.2"; 18 -> "4.3"; 19 -> "4.4"; 20 -> "4.4W"; 21 -> "5.0"; 22 -> "5.1"; 23 -> "6"; 24 -> "7.0"; 25 -> "7.1"; 26 -> "8.0"; 27 -> "8.1"; 28 -> "9"; 29 -> "10"; 30 -> "11"
        31 -> "12"; 32 -> "12L"; 33 -> "13"; 34 -> "14"; 35 -> "15"; 36 -> "16"; else -> "(API $sdk)"
    }
}

/** An installed app with a newer version in a repository. */
data class UpdateItem(val app: App, val installedName: String, val installedVc: Long, val version: Version)

/** Downloads APKs, checks them against the repository's hash and hands them to Android's package installer. */
object Installer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloads = Semaphore(2)
    private val jobs = HashMap<String, Job>()
    private val main = Handler(Looper.getMainLooper())
    /** A SHA-256 checksum as repositories write it. */
    private val HASH = Regex("[0-9a-fA-F]{64}")

    val tasks = mutableStateMapOf<String, Task>()
    /** Android's "Do you want to install…?" screen, waiting for Store to be in front to show it. */
    var confirm by mutableStateOf<Intent?>(null)

    fun cleanUp(ctx: Context) {
        val pi = ctx.packageManager.packageInstaller
        pi.mySessions.forEach { runCatching { pi.abandonSession(it.sessionId) } }
        File(ctx.cacheDir, "apk").deleteRecursively()
    }

    fun install(ctx: Context, app: App, v: Version) {
        val pkg = app.pkg
        if (pkg in tasks) return
        val app0 = ctx.applicationContext
        tasks[pkg] = Task.Downloading(0, v.size)
        jobs[pkg] = scope.launch {
            try {
                val file = downloads.withPermit { download(pkg, v, File(app0.cacheDir, "apk").apply { mkdirs() }) }
                if (!isActive) return@launch
                tasks[pkg] = Task.Installing
                commit(app0, pkg, file)
            } catch (e: Exception) {
                tasks.remove(pkg)
                if (e !is kotlinx.coroutines.CancellationException) toast(app0, "${app.name}: ${e.message ?: "download failed"}")
            } finally {
                jobs.remove(pkg)
            }
        }
    }

    fun cancel(pkg: String) {
        jobs.remove(pkg)?.cancel()
        tasks.remove(pkg)
    }

    private fun download(pkg: String, v: Version, dir: File): File {
        // No (or an unknown kind of) checksum: the file couldn't be verified, so it isn't even downloaded.
        if (!HASH.matches(v.hash)) throw SecurityException("the repository gives no SHA-256 checksum for this file, so it can't be checked")
        val file = File(dir, "${pkg}_${v.vc}.apk")
        val conn = (URL("${v.address}/${v.apk}").openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 30_000; setRequestProperty("User-Agent", "Store")
        }
        try {
            if (conn.responseCode != 200) throw IllegalStateException("the server answered ${conn.responseCode}")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: v.size
            val md = MessageDigest.getInstance("SHA-256")
            conn.inputStream.use { inp ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var shown = 0L
                    while (true) {
                        if (pkg !in tasks) throw kotlinx.coroutines.CancellationException()
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n); done += n
                        if (done - shown > 128 * 1024 || done == total) { shown = done; tasks[pkg] = Task.Downloading(done, total) }
                    }
                }
            }
            if (!Sync.hex(md.digest()).equals(v.hash, true)) {
                file.delete()
                throw SecurityException("the downloaded file doesn't match the repository (wrong checksum)")
            }
            return file
        } catch (e: Exception) {
            file.delete(); throw e
        } finally {
            conn.disconnect()
        }
    }

    private fun commit(ctx: Context, pkg: String, file: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setSize(file.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            if (Build.VERSION.SDK_INT >= 26) setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER)
        }
        val id = pi.createSession(params)
        try {
            pi.openSession(id).use { s ->
                file.inputStream().use { inp -> s.openWrite("base.apk", 0, file.length()).use { out -> inp.copyTo(out); s.fsync(out) } }
                val intent = Intent(ctx, InstallReceiver::class.java).putExtra("pkg", pkg).putExtra("file", file.absolutePath)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { pi.abandonSession(id) }
            file.delete()
            throw e
        }
    }

    fun uninstall(ctx: Context, pkg: String) {
        runCatching { ctx.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    fun open(ctx: Context, pkg: String) {
        ctx.packageManager.getLaunchIntentForPackage(pkg)?.let { runCatching { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            ?: toast(ctx, "This app has nothing to open")
    }

    fun toast(ctx: Context, text: String) = main.post { Toast.makeText(ctx, text, Toast.LENGTH_LONG).show() }

    internal fun finished(ctx: Context, intent: Intent) {
        val pkg = intent.getStringExtra("pkg") ?: return
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmIntent = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm = confirmIntent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                toast(ctx, when (status) {
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "Not installed: it conflicts with the installed app (signed by a different key?)"
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Not installed: not compatible with this phone"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Not installed: not enough storage"
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "Not installed: blocked by the phone"
                    else -> "Not installed" + (msg?.let { ": $it" } ?: "")
                })
            }
        }
        intent.getStringExtra("file")?.let { File(it).delete() }
        tasks.remove(pkg)
        Installed.version++
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Installer.finished(context, intent)
}
