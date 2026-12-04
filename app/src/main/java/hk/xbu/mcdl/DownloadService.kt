package hk.xbu.mcdl

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class DownloadApplication : Application() {
    override fun onCreate() { super.onCreate(); DownloadStore.interruptStale(this) }
}

class DownloadService : Service() {
    companion object {
        private val transfers = ConcurrentHashMap<Long, FileTransfer>()
        internal fun cancel(id: Long) { transfers[id]?.cancel() }
        internal fun isActive(id: Long) = transfers.containsKey(id)
        private const val CHANNEL = "managed_downloads"
        private const val NOTIFICATION = 1400
    }
    private val executor = Executors.newCachedThreadPool()
    private val lock = Any()
    private var stopping = false
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "文件下载", NotificationManager.IMPORTANCE_LOW))
    }
    private fun notification(text: String, id: Long? = null): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("MC 版本库 · 下载").setContentText(text).setContentIntent(open).setOngoing(true)
            .apply {
                if (id != null) {
                    val pause = PendingIntent.getService(this@DownloadService, id.hashCode(),
                        Intent(this@DownloadService, DownloadService::class.java).setAction("pause").putExtra("id", id),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    addAction(Notification.Action.Builder(null, "暂停", pause).build())
                }
            }.build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification("准备下载"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIFICATION, notification("准备下载"))
        if (intent?.action == "pause") DownloadStore.pause(this, intent.getLongExtra("id", 0))
        pump()
        return START_NOT_STICKY
    }
    private fun pump() = synchronized(lock) {
        if (stopping) return@synchronized
        val settings = DownloadSettings.load(this)
        val queue = DownloadStore.query(this).filter { it.owned && it.status == 1 && !isActive(it.id) }.sortedByDescending { it.id }
        queue.take((settings.concurrent - transfers.size).coerceAtLeast(0)).forEach { item ->
            val row = DownloadStore.row(this, item.id) ?: return@forEach
            val taskSettings = DownloadSettings.fromTask(row, settings)
            val transfer = FileTransfer(origin = nodeOrigin(row.optString("origin")) ?: MAIN_ORIGIN)
            transfers[item.id] = transfer
            DownloadStore.update(this, item.id) {
                taskSettings.saveTask(it)
                if (it.optInt("status") == 1) it.put("status", 2).put("currentRetry", 0).put("detail", "连接服务器")
            }
            executor.execute { run(item.id, transfer, taskSettings) }
        }
        if (transfers.isEmpty()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    }
    private fun run(id: Long, transfer: FileTransfer, settings: DownloadSettings) {
        var lastTime = SystemClock.elapsedRealtime()
        var lastBytes = DownloadStore.stage(this, id).length()
        var lastLiveTime = 0L
        var currentSpeed = 0L
        try {
            val row = DownloadStore.row(this, id) ?: return
            if (row.optInt("status") != 2 || stopping) transfer.cancel()
            transfer.download(DownloadStore.stage(this, id), ResumeInfo(row.getString("url"), row.optString("etag"), row.optString("modified"), row.optLong("total", -1)),
                settings.retries, if (settings.multi) settings.threads else 1, { info, disposition, mime ->
                    DownloadStore.update(this, id) {
                        it.put("url", info.url).put("etag", info.etag).put("modified", info.modified).put("total", info.total)
                            .put("disposition", disposition ?: "").put("fileMime", mime ?: "application/octet-stream")
                    }
                }, { bytes, total, attempt ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastLiveTime >= 80 || bytes == total) {
                        if (!stopping) DownloadStore.publishProgress(id, bytes, total, currentSpeed)
                        lastLiveTime = now
                    }
                    if (now - lastTime >= 700 || bytes == total) {
                        val speed = if (now > lastTime) ((bytes - lastBytes).coerceAtLeast(0) * 1000 / (now - lastTime)) else 0
                        currentSpeed = speed
                        DownloadStore.update(this, id) {
                            if (it.optInt("status") == 2 && !stopping) it.put("bytes", bytes).put("total", total).put("speed", speed)
                                .put("currentRetry", attempt - 1)
                                .put("detail", "下载中 · ${DownloadRetry(attempt - 1, settings.retries).progressText}")
                        }
                        if (!stopping) getSystemService(NotificationManager::class.java).notify(NOTIFICATION,
                            notification("${transfers.size} 个文件下载中 · ${bytes / 1024} KB · ${speed / 1024} KB/s", id))
                        lastTime = now; lastBytes = bytes
                    }
                }, { retry ->
                    DownloadStore.update(this, id) {
                        if (it.optInt("status") == 2 && !stopping) it.put("currentRetry", retry.currentRetry)
                            .put("speed", 0).put("detail", retry.failureText)
                    }
                })
            val completed = DownloadStore.row(this, id) ?: return
            if (completed.optInt("status") != 2 || stopping) throw TransferFailure("任务已停止")
            DownloadStore.output(this, id, completed.optString("disposition"), completed.getString("url"), completed.optString("fileMime")).use { sink ->
                DownloadStore.stage(this, id).inputStream().use { source ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (stopping || DownloadStore.row(this, id)?.optInt("status") != 2) throw TransferFailure("任务已停止")
                        val n = source.read(buffer); if (n < 0) break; sink.write(buffer, 0, n)
                    }
                }
            }
            synchronized(lock) { DownloadStore.complete(this, id) }
        } catch (e: Exception) {
            runCatching { DownloadStore.deleteOwnedFile(this, id) }
            DownloadStore.update(this, id) {
                if (it.optInt("status") !in listOf(4, -1)) it.put("status", 16).put("errorCode", (e as? TransferFailure)?.errorCode ?: "STORAGE_OR_INTERNAL")
                    .put("detail", if (e is TransferFailure) e.message else "下载或文件写入失败，请检查网络、权限与空间")
                it.put("speed", 0).put("bytes", DownloadStore.stage(this, id).length())
            }
        } finally {
            if (DownloadStore.row(this, id)?.optInt("status") == -1) DownloadStore.stage(this, id).delete()
            synchronized(lock) { transfers.remove(id); pump() }
        }
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopTransfers("后台下载时长配额已用尽，已暂停")
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    private fun stopTransfers(message: String) = synchronized(lock) {
        stopping = true
        DownloadStore.query(this).filter { it.owned && it.active }.forEach { item ->
            DownloadStore.pause(this, item.id)
            DownloadStore.update(this, item.id) { it.put("detail", message) }
        }
    }
    override fun onDestroy() {
        stopTransfers("下载服务停止，已暂停；请手动继续")
        executor.shutdown()
        super.onDestroy()
    }
}
