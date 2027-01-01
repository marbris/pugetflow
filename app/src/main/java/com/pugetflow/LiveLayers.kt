package com.pugetflow

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import net.osmand.aidlapi.IOsmAndAidlInterface
import net.osmand.aidlapi.gpx.ImportGpxParams
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Live layers": GPX files generated on the Pi (livemap service) are downloaded and imported
 * into OsmAnd's tracks folder as tracks/live/<name>.gpx through the AIDL importGpx call with
 * show=true. OsmAnd re-reads an already-visible track in that case, so the map, the waypoint
 * list (My Places → Tracks → live) and the tap menus update without touching OsmAnd.
 *
 * Only layers whose sha1 in the server's index.json changed are re-imported.
 * OsmAnd asks once for the "Edit tracks" API permission for PugetFlow.
 */
object LiveLayers {
    const val DEFAULT_SERVER = "http://10.0.0.90:5481"
    private const val PREFS = "live_layers"
    private const val WORK_PERIODIC = "live_layers_periodic"
    private const val AIDL_SERVICE = "net.osmand.aidl.OsmandAidlServiceV2"
    private val OSMAND_PACKAGES = listOf("net.osmand.plus", "net.osmand", "net.osmand.dev")

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun server(c: Context): String = prefs(c).getString("server", DEFAULT_SERVER) ?: DEFAULT_SERVER
    fun setServer(c: Context, url: String) = prefs(c).edit().putString("server", url.trimEnd('/')).apply()
    fun autoSync(c: Context): Boolean = prefs(c).getBoolean("auto", false)
    fun lastStatus(c: Context): String = prefs(c).getString("status", "never synced") ?: ""

    fun setAutoSync(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("auto", on).apply()
        val wm = WorkManager.getInstance(c)
        if (on) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            wm.enqueueUniquePeriodicWork(WORK_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
        } else {
            wm.cancelUniqueWork(WORK_PERIODIC)
        }
    }

    fun syncNowInBackground(c: Context) {
        WorkManager.getInstance(c).enqueue(OneTimeWorkRequestBuilder<SyncWorker>().build())
    }

    /** Forget stored hashes so the next sync re-imports everything. */
    fun forceNext(c: Context) {
        val p = prefs(c)
        p.edit().apply { p.all.keys.filter { it.startsWith("sha1.") }.forEach { remove(it) } }.apply()
    }

    class SyncWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
        override fun doWork(): Result {
            val msg = try {
                sync(applicationContext)
            } catch (e: Exception) {
                "failed: ${e.javaClass.simpleName}: ${e.message}"
            }
            prefs(applicationContext).edit()
                .putString("status", "${java.text.SimpleDateFormat("MMM d HH:mm").format(java.util.Date())}  $msg")
                .apply()
            return Result.success()
        }
    }

    /** Blocking; run off the main thread. Returns a one-line status. */
    fun sync(c: Context): String {
        val base = server(c)
        val index = JSONObject(httpGet("$base/index.json").decodeToString())
        val layers = index.getJSONObject("layers")
        val p = prefs(c)
        val changed = layers.keys().asSequence().filter { name ->
            layers.getJSONObject(name).optString("sha1") != p.getString("sha1.$name", null)
        }.toList()
        if (changed.isEmpty()) return "up to date (${layers.length()} layers)"

        val api = bindOsmAnd(c) ?: return "OsmAnd not installed or didn't connect"
        val pkg = osmandPackage(c)!!
        val dir = File(c.cacheDir, "live").apply { mkdirs() }
        val done = ArrayList<String>()
        try {
            for (name in changed) {
                val meta = layers.getJSONObject(name)
                val fileName = meta.getString("file")
                val f = File(dir, fileName)
                f.writeBytes(httpGet("$base/$fileName"))
                val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", f)
                c.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                // Uri variant: OsmAnd creates tracks/live/ itself (the raw-data variant doesn't).
                val ok = api.importGpx(ImportGpxParams(uri, "live/$fileName", "", true))
                if (ok) {
                    p.edit().putString("sha1.$name", meta.optString("sha1")).apply()
                    done.add("$name ${meta.optInt("count")}")
                } else {
                    done.add("$name REFUSED (allow PugetFlow 'Edit tracks' in OsmAnd?)")
                }
            }
        } finally {
            unbind(c)
        }
        return "updated " + done.joinToString(", ")
    }

    private fun httpGet(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        try {
            if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode} for $url")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    // --- minimal blocking AIDL bind, separate from the river layer's OsmAndBridge

    private var connection: ServiceConnection? = null

    private fun osmandPackage(c: Context): String? = OSMAND_PACKAGES.firstOrNull {
        try {
            c.packageManager.getPackageInfo(it, 0); true
        } catch (_: Exception) {
            false
        }
    }

    private fun bindOsmAnd(c: Context): IOsmAndAidlInterface? {
        val pkg = osmandPackage(c) ?: return null
        val latch = CountDownLatch(1)
        var api: IOsmAndAidlInterface? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                api = IOsmAndAidlInterface.Stub.asInterface(service)
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                api = null
            }
        }
        var flags = Context.BIND_AUTO_CREATE
        if (Build.VERSION.SDK_INT >= 34) flags = flags or Context.BIND_ALLOW_ACTIVITY_STARTS
        if (!c.applicationContext.bindService(Intent(AIDL_SERVICE).setPackage(pkg), conn, flags)) return null
        connection = conn
        latch.await(20, TimeUnit.SECONDS)
        return api
    }

    private fun unbind(c: Context) {
        connection?.let {
            try {
                c.applicationContext.unbindService(it)
            } catch (_: Exception) {
            }
        }
        connection = null
    }
}
