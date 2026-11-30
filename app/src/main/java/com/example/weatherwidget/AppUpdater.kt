package com.example.weatherwidget

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * アプリ自身の更新（設定画面の「更新を確認」から）。GitHub の最新リリース（タグ「v1.22」など。タグは versionName と同じにする決まり）を見て、
 * 今の版より新しければ添付の APK を落として中身を確かめ、端末のインストール画面に渡す。
 */
object AppUpdater {
    private const val TAG = "AppUpdater"
    private const val LATEST = "https://api.github.com/repos/tapeinooo/weather-widget/releases/latest"
    private const val PREFS = "app_update"
    private const val KEY_STATUS = "status"

    class Release(val tag: String, val version: String, val apkUrl: String)

    /** v1.22 で登録した自動更新の予定を取り消す（自動更新はやめた）。 */
    fun cancelAutoUpdate(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork("app_update_periodic")
    }

    fun currentVersion(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"

    /** "1.10" と "1.9" を数としてくらべる（a が新しければ true）。 */
    fun isNewer(a: String, b: String): Boolean {
        val x = a.split(".").map { it.toIntOrNull() ?: 0 }
        val y = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** 最後の結果（入れたあとの失敗など、画面の外で起きたことも含む）。 */
    fun status(context: Context): String? = prefs(context).getString(KEY_STATUS, null)

    fun clearStatus(context: Context) = prefs(context).edit().remove(KEY_STATUS).apply()

    private fun setStatus(context: Context, text: String) = prefs(context).edit().putString(KEY_STATUS, text).apply()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "tapei-weather")
        setRequestProperty("Accept", "application/vnd.github+json")
    }

    suspend fun latest(): Release = withContext(Dispatchers.IO) {
        val conn = open(LATEST)
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = json.getString("tag_name")
            val assets = json.getJSONArray("assets")
            // 添付の名前は変わることがあるので、.apk で終わるものを使う
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") }
                ?: throw IOException("$tag に APK が添付されていません")
            Release(tag, tag.removePrefix("v"), apk.getString("browser_download_url"))
        } finally {
            conn.disconnect()
        }
    }

    /** 新しい版があれば入れる。結果を文章で返す（画面に出す）。 */
    suspend fun check(context: Context): String {
        val app = context.applicationContext
        val message = try {
            val release = latest()
            val current = currentVersion(app)
            if (isNewer(release.version, current)) install(app, release) else "最新の版です（v$current）"
        } catch (e: Exception) {
            Log.w(TAG, "更新を確認できませんでした", e)
            "更新を確認できませんでした：${e.message ?: e}"
        }
        setStatus(app, message)
        return message
    }

    private suspend fun install(context: Context, release: Release): String {
        val file = withContext(Dispatchers.IO) {
            // 端末のインストール画面に渡すので、FileProvider で渡せる場所（cache/update/）に落とす
            val dir = File(context.cacheDir, "update").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, "tapei-weather-${release.version}.apk")
            val conn = open(release.apkUrl)
            try {
                if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("ダウンロード：HTTP ${conn.responseCode}")
                conn.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
            } finally {
                conn.disconnect()
            }
            file
        }

        // 入れる前に中身を確かめる（古い APK が添付されていると、入れても版が上がらない）
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val archive = pm.getPackageArchiveInfo(file.path, 0) ?: throw IOException("APK を読めませんでした")
        val installed = pm.getPackageInfo(context.packageName, 0)
        if (archive.packageName != context.packageName) throw IOException("別のアプリの APK です（${archive.packageName}）")
        @Suppress("DEPRECATION")
        val newCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archive.longVersionCode else archive.versionCode.toLong()
        @Suppress("DEPRECATION")
        val oldCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) installed.longVersionCode else installed.versionCode.toLong()
        if (newCode <= oldCode) throw IOException("${release.tag} の APK の中身が新しくありません（版番号 $newCode）")

        // 端末のインストール画面（ブラウザから落とした APK を入れるときと同じもの）で入れる。
        // PackageInstaller を直接使うと、HyperOS では「Permission denied」で止められた
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return "${release.tag} のインストール画面を開きました"
    }
}
