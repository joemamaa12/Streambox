package app.streambox

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * In-app updates. The app asks one small file on GitHub which version is current; when that is newer
 * than the one installed it downloads the APK from the same repository and hands it to the system
 * installer. Both addresses are fixed here, so a version file can never point the app somewhere else.
 */
object Updater {
    var infoUrl = "https://raw.githubusercontent.com/joemamaa12/streambox/main/version.json"
    var apkUrl = "https://github.com/joemamaa12/streambox/raw/main/Lantern.apk"

    class Info(val code: Int, val name: String, val notes: String)

    fun installedCode(ctx: Context): Int {
        val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 28) p.longVersionCode.toInt() else p.versionCode
    }

    fun installedName(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""

    /** What GitHub says the current version is. */
    fun latest(): Info = Net.get(infoUrl).use { resp ->
        val o = JSONObject(resp.body!!.string())
        Info(o.getInt("versionCode"), o.optString("versionName"), o.optString("notes"))
    }

    fun file(ctx: Context): File {
        // Before Android 7 the installer reads the file directly, so it has to sit somewhere it can reach.
        val base = (if (Build.VERSION.SDK_INT < 24) ctx.externalCacheDir else null) ?: ctx.cacheDir
        return File(File(base, "updates").apply { mkdirs() }, "Lantern.apk")
    }

    /** Downloads the new version, reporting 0-100. The file only appears under its final name once it is complete. */
    fun download(dest: File, progress: (Int) -> Unit) {
        val part = File(dest.parentFile, dest.name + ".part")
        Net.get(apkUrl).use { resp ->
            val total = resp.body!!.contentLength()
            var done = 0L
            var last = -1
            resp.body!!.byteStream().use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != last) { last = pct; progress(pct) }
                        }
                    }
                }
            }
            if (total > 0 && done != total) { part.delete(); throw IOException("the download was cut short") }
        }
        dest.delete()
        if (!part.renameTo(dest)) throw IOException("could not save the update")
        progress(100)
    }

    /** Makes sure the file really is a newer Lantern before the installer is opened. Returns a problem, or null when fine. */
    fun problemWith(ctx: Context, apk: File): String? {
        val p = ctx.packageManager.getPackageArchiveInfo(apk.path, 0) ?: return "the downloaded file is not an app"
        if (p.packageName != ctx.packageName) return "the downloaded file is a different app"
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode.toInt() else p.versionCode
        if (code <= installedCode(ctx)) return "the downloaded file is not newer than what is installed"
        return null
    }

    fun installIntent(ctx: Context, apk: File): Intent {
        val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(ctx, ctx.packageName + ".files", apk)
        else { apk.setReadable(true, false); Uri.fromFile(apk) }
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
