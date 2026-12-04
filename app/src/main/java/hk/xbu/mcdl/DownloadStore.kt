package hk.xbu.mcdl

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.UUID

internal data class DownloadStatus(val id: Long, val title: String, val status: Int, val bytes: Long,
    val total: Long, val reason: Int, val meta: DownloadMeta?, val speed: Long = 0,
    val detail: String = "", val uri: String = "", val mime: String = "application/octet-stream",
    val owned: Boolean = false, val currentRetry: Int = 0, val retryLimit: Int = 0) {
    val active get() = status in listOf(1, 2)
}

internal object DownloadStore {
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    private data class LiveProgress(val bytes: Long, val total: Long, val speed: Long)
    private val live = java.util.concurrent.ConcurrentHashMap<Long, LiveProgress>()
    fun publishProgress(id: Long, bytes: Long, total: Long, speed: Long) {
        live[id] = LiveProgress(bytes, total, speed)
        synchronized(changes) { changes.value = changes.value + 1 }
    }
    private fun prefs(c: Context) = c.getSharedPreferences("managed_downloads", Context.MODE_PRIVATE)
    private fun legacy(c: Context) = c.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    @Synchronized private fun write(c: Context, id: Long, value: JSONObject) {
        check(prefs(c).edit().putString(id.toString(), value.toString()).commit()) { "无法保存下载状态" }
    }
    @Synchronized fun update(c: Context, id: Long, change: (JSONObject) -> Unit) {
        val raw = prefs(c).getString(id.toString(), null) ?: return
        val value = JSONObject(raw); change(value); write(c, id, value)
        if (value.optInt("status") != 2) live.remove(id)
        synchronized(changes) { changes.value = changes.value + 1 }
    }
    @Synchronized fun enqueue(c: Context, url: String, meta: DownloadMeta, origin: String = SiteNodes.origin) {
        var id = -System.currentTimeMillis()
        while (prefs(c).contains(id.toString())) id--
        val settings = DownloadSettings.load(c)
        val row = JSONObject().put("title", "${meta.version} · ${meta.arch}").put("meta", meta.json())
            .put("url", url).put("status", 1).put("bytes", 0).put("total", -1).put("detail", "等待下载")
            .put("currentRetry", 0).put("origin", origin)
        settings.saveTask(row)
        write(c, id, row)
        try { ContextCompat.startForegroundService(c, Intent(c, DownloadService::class.java).putExtra("id", id)) }
        catch (_: RuntimeException) {
            update(c, id) { it.put("status", 16).put("detail", "前台服务启动失败，请回到应用后重试").remove("url") }
            throw ApiFailure("无法启动前台下载，任务已记录；未重复请求授权。")
        }
    }
    fun row(c: Context, id: Long): JSONObject? = prefs(c).getString(id.toString(), null)?.let(::JSONObject)
    fun metadata(c: Context, id: Long): DownloadMeta = DownloadMeta.from(row(c, id)!!.getJSONObject("meta"))
    fun query(c: Context): List<DownloadStatus> {
        val own = prefs(c).all.mapNotNull { (key, raw) ->
            val id = key.toLongOrNull() ?: return@mapNotNull null
            val r = JSONObject(raw as String)
            DownloadStatus(id, r.getString("title"), r.getInt("status"), r.optLong("bytes"), r.optLong("total", -1),
                0, DownloadMeta.from(r.getJSONObject("meta")), r.optLong("speed"), r.optString("detail"),
                r.optString("uri"), r.optString("mime", "application/octet-stream"), true,
                r.optInt("currentRetry", 0), r.optInt("retryLimit", 0)).let { item ->
                val current = live[id]
                val shown = if (item.status == 2 && current != null) item.copy(bytes = current.bytes, total = current.total, speed = current.speed) else item
                val code = r.optString("errorCode")
                if (code.isEmpty()) shown else shown.copy(detail = "${shown.detail}（错误码：$code）")
            }
        }
        val p = legacy(c)
        val ids = p.getStringSet("ids", emptySet()).orEmpty().mapNotNull(String::toLongOrNull)
        val old = mutableMapOf<Long, DownloadStatus>()
        if (ids.isNotEmpty()) c.getSystemService(DownloadManager::class.java)
            .query(DownloadManager.Query().setFilterById(*ids.toLongArray()))?.use { cursor ->
                fun long(name: String) = cursor.getLong(cursor.getColumnIndexOrThrow(name))
                while (cursor.moveToNext()) {
                    val id = long(DownloadManager.COLUMN_ID)
                    old[id] = DownloadStatus(id, cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)),
                        long(DownloadManager.COLUMN_STATUS).toInt(), long(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
                        long(DownloadManager.COLUMN_TOTAL_SIZE_BYTES), long(DownloadManager.COLUMN_REASON).toInt(), null)
                }
            }
        return own.sortedBy { it.id } + ids.sortedDescending().map { id ->
            val meta = p.getString("meta_$id", null)?.let { DownloadMeta.from(JSONObject(it)) }
            (old[id] ?: DownloadStatus(id, "旧系统任务 $id", if (p.getBoolean("cancelled_$id", false)) -1 else -2, 0, -1, 0, meta)).copy(meta = meta)
        }
    }
    fun stage(c: Context, id: Long) = File(c.filesDir, "download-$id.tmp")
    @Synchronized fun pause(c: Context, id: Long) {
        if (row(c, id)?.optInt("status") !in listOf(1, 2)) return
        update(c, id) { it.put("status", 4).put("speed", 0).put("detail", "已暂停") }
        DownloadService.cancel(id)
    }
    @Synchronized fun resume(c: Context, id: Long) {
        check(!DownloadService.isActive(id)) { "请等待任务停止" }
        check(!row(c, id)?.optString("url").isNullOrEmpty()) { "授权地址已清除，请重新验证" }
        update(c, id) { it.put("status", 1).put("detail", "等待继续下载").remove("errorCode") }
        try { ContextCompat.startForegroundService(c, Intent(c, DownloadService::class.java).putExtra("id", id)) }
        catch (e: RuntimeException) { update(c, id) { it.put("status", 4).put("detail", "无法启动服务，请回到应用重试") }; throw e }
    }
    @Synchronized fun cancel(c: Context, id: Long) {
        if (id < 0) {
            if (row(c, id)?.optInt("status") !in listOf(1, 2, 4)) return
            update(c, id) { it.put("status", -1).put("speed", 0).put("detail", "已取消").remove("url") }
            DownloadService.cancel(id)
            if (!DownloadService.isActive(id)) stage(c, id).delete()
        } else {
            c.getSystemService(DownloadManager::class.java).remove(id)
            legacy(c).edit().putBoolean("cancelled_$id", true).apply()
        }
    }
    @Synchronized fun remove(c: Context, item: DownloadStatus, deleteFile: Boolean) {
        if (DownloadService.isActive(item.id) || query(c).firstOrNull { it.id == item.id }?.active == true) throw IllegalStateException("请先确认取消并等待任务结束")
        if (item.owned) {
            if (deleteFile) deleteOwnedFile(c, item.id)
            check(prefs(c).edit().remove(item.id.toString()).commit())
            stage(c, item.id).delete()
            (0..7).forEach { File(c.filesDir, "download-${item.id}.tmp.part$it").delete() }
        } else {
            // 旧 DM 的 remove 会连文件一起删，默认删除历史绝不调用它。
            val p = legacy(c)
            val ids = p.getStringSet("ids", emptySet()).orEmpty().toMutableSet().apply { remove(item.id.toString()) }
            p.edit().putStringSet("ids", ids).remove("meta_${item.id}").remove("cancelled_${item.id}").apply()
        }
    }
    fun content(c: Context, item: DownloadStatus): Pair<Uri, String> = if (item.owned) {
        Uri.parse(item.uri) to item.mime
    } else {
        val dm = c.getSystemService(DownloadManager::class.java)
        (dm.getUriForDownloadedFile(item.id) ?: error("文件不可用")) to (dm.getMimeTypeForDownloadedFile(item.id) ?: "application/octet-stream")
    }
    fun deleteOwnedFile(c: Context, id: Long) {
        val r = row(c, id) ?: return
        val path = r.optString("path")
        if (path.isNotEmpty()) {
            val file = File(path).canonicalFile
            val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Mcdl").canonicalFile
            check(file.parentFile == root && file.name.startsWith("mcdl-${-id}-"))
            if (file.exists()) check(file.delete()) { "无法删除本应用文件" }
        } else if (r.optBoolean("document") && r.optString("uri").isNotEmpty()) {
            check(androidx.documentfile.provider.DocumentFile.fromSingleUri(c, Uri.parse(r.getString("uri")))?.delete() == true) { "无法删除所选文件" }
        } else if (r.optString("uri").isNotEmpty() && Build.VERSION.SDK_INT >= 29) {
            val uri = Uri.parse(r.getString("uri"))
            check(uri.scheme == "content" && uri.authority == "media" && uri.path.orEmpty().startsWith("/external/downloads/"))
            c.contentResolver.delete(uri, null, null)
        }
        update(c, id) { it.remove("uri"); it.remove("path") }
    }
    fun output(c: Context, id: Long, disposition: String?, url: String, contentType: String?): OutputStream {
        deleteOwnedFile(c, id)
        val filename = downloadFilename(disposition, url, metadata(c, id))
        val mime = contentType ?: if (filename.endsWith(".apk", true)) "application/vnd.android.package-archive" else "application/octet-stream"
        val uri: Uri
        var path = ""
        val tree = row(c, id)?.optString("tree").orEmpty()
        if (tree.isNotEmpty()) {
            val folder = androidx.documentfile.provider.DocumentFile.fromTreeUri(c, Uri.parse(tree)) ?: error("下载目录不可用，请重新选择")
            check(folder.canWrite()) { "下载目录权限已失效，请重新选择" }
            uri = folder.createFile(mime, filename)?.uri ?: error("无法创建下载文件")
        } else if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Mcdl")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("无法创建下载文件")
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Mcdl")
            check(dir.isDirectory || dir.mkdirs())
            val file = File(dir, "mcdl-${-id}-${UUID.randomUUID().toString().take(8)}-$filename")
            check(file.createNewFile()); path = file.absolutePath
            uri = FileProvider.getUriForFile(c, "${c.packageName}.files", file)
        }
        update(c, id) { it.put("title", filename).put("mime", mime).put("uri", uri.toString()).put("path", path).put("document", tree.isNotEmpty()) }
        return c.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入下载文件")
    }
    @Synchronized fun complete(c: Context, id: Long) {
        val r = row(c, id) ?: return
        if (r.optInt("status") != 2) throw TransferFailure("任务已停止")
        if (Build.VERSION.SDK_INT >= 29 && !r.optBoolean("document")) c.contentResolver.update(Uri.parse(r.getString("uri")), ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        update(c, id) { it.put("status", 8).put("speed", 0).put("detail", "下载完成").remove("url") }
        stage(c, id).delete()
    }
    fun interruptStale(c: Context) {
        prefs(c).all.keys.mapNotNull(String::toLongOrNull).filter { id ->
            row(c, id)?.optInt("status") in listOf(1, 2, 4) && !DownloadService.isActive(id)
        }.forEach { id ->
            update(c, id) { it.put("status", 4).put("speed", 0).put("detail", "系统中断，已暂停；点击继续恢复") }
        }
    }
}
