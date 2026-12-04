package hk.xbu.mcdl

import android.Manifest
import android.app.DownloadManager
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.Locale

 data class DownloadMeta(val cat: String, val type: String, val version: String, val arch: String, val label: String) {
    fun json() = JSONObject().put("cat", cat).put("type", type).put("version", version).put("arch", arch).put("label", label)
    companion object {
        fun from(value: JSONObject) = DownloadMeta(value.getString("cat"), value.getString("type"), value.getString("version"), value.getString("arch"), value.optString("label"))
    }
}
data class PackageOption(val arch: String, val platform: String, val labels: List<String>)

@Composable
internal fun PackagePicker(section: Section, version: Version, onSelect: (DownloadMeta) -> Unit, onClose: () -> Unit) {
    var platform by remember { mutableStateOf<PackageOption?>(null) }
    AlertDialog(onDismissRequest = onClose, title = { Text("${version.version} · 选择${if (platform == null) "平台" else "变体"}") }, text = {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            if (platform == null) {
                if (version.packages.isEmpty()) Text("暂无可下载包体，请刷新版本后重试。")
                version.packages.forEach { option -> TextButton(onClick = { platform = option }) { Text(option.platform) } }
            } else {
                TextButton(onClick = { platform = null }) { Text("重新选择平台") }
                platform!!.labels.ifEmpty { listOf("") }.forEach { label ->
                    TextButton(onClick = { onSelect(DownloadMeta(if (section.route.startsWith("/bds")) "bds" else "be",
                        if (section == Section.BE_BETA || section == Section.BDS_BETA) "beta" else "stable", version.version, platform!!.arch, label)) }) {
                        Text("${platform!!.platform} · ${label.ifBlank { "默认包体" }}")
                    }
                }
            }
        }
    }, confirmButton = {}, dismissButton = { TextButton(onClick = onClose) { Text("取消") } })
}

@Composable
internal fun DownloadVerification(meta: DownloadMeta, onClose: () -> Unit, onStarted: () -> Unit) {
    val context = LocalContext.current
    val origin = remember { SiteNodes.origin }
    val scope = rememberCoroutineScope()
    var permissionsReady by remember { mutableStateOf(false) }
    var permissionError by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionsReady = DownloadSettings.load(context).tree.isNotEmpty() || Build.VERSION.SDK_INT > 28 || ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        permissionError = if (permissionsReady) "" else "存储权限未授权；授权后才能验证并下载，不会提前消耗授权。"
    }
    fun requestPermissions() {
        val required = buildList {
            if (Build.VERSION.SDK_INT <= 28 && DownloadSettings.load(context).tree.isEmpty() && ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (required.isEmpty()) permissionsReady = true else launcher.launch(required.toTypedArray())
    }
    LaunchedEffect(Unit) { requestPermissions() }
    AlertDialog(onDismissRequest = { if (!busy) onClose() }, title = { Text("应用内验证 · ${meta.version}") }, text = {
        Column(Modifier.heightIn(max = 450.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("${meta.arch} · ${meta.label.ifBlank { "默认包体" }}")
            Text("使用应用前台服务下载到 Downloads/Mcdl；离开页面仍继续。通知被拒绝不影响启动，可在系统活动应用中查看服务。")
            if (!permissionsReady) {
                Text(permissionError.ifBlank { "正在检查下载权限…" })
                TextButton(onClick = { requestPermissions() }) { Text("授予下载权限") }
            } else if (!busy && error.isEmpty()) key(attempt) {
                Turnstile(origin) { token ->
                    if (!busy) {
                        busy = true
                        scope.launch {
                            try {
                                val url = Api.downloadUrl(meta, token, origin)
                                // 服务必须在可见页面启动；授权只消费一次，不再探测 HEAD/gate。
                                DownloadStore.enqueue(context, url, meta, origin)
                                onStarted()
                            } catch (e: CancellationException) { throw e }
                            catch (e: ApiFailure) { error = e.message.orEmpty() }
                            catch (_: java.io.IOException) { error = "网络请求失败，授权结果可能不明，请到下载中心检查后重新验证。" }
                            catch (_: Exception) { error = "无法创建下载任务，请检查前台服务、存储与权限。" }
                            finally { busy = false }
                        }
                    }
                }
            }
            if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("正在验证授权并创建下载任务，请勿重复操作。") }
            if (error.isNotEmpty()) {
                Text(error, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { error = ""; attempt++ }) { Text("重新验证并重试") }
            }
        }
    }, confirmButton = {}, dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("取消") } })
}

private fun size(bytes: Long): String = when {
    bytes < 0 -> "未知"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
}

@Composable
fun DownloadPage(onRetry: (DownloadMeta) -> Unit) {
    val context = LocalContext.current
    var downloads by remember { mutableStateOf(emptyList<DownloadStatus>()) }
    var error by remember { mutableStateOf("") }
    var cancel by remember { mutableStateOf<DownloadStatus?>(null) }
    var removal by remember { mutableStateOf<DownloadStatus?>(null) }
    var deleteFile by remember { mutableStateOf(false) }
    var confirmFile by remember { mutableStateOf<DownloadStatus?>(null) }
    var removeAfterCancel by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun remove(item: DownloadStatus, file: Boolean) {
        scope.launch {
            if (DownloadService.isActive(item.id) || item.active) {
                withContext(Dispatchers.IO) { DownloadStore.pause(context, item.id) }
                while (DownloadService.isActive(item.id)) delay(100)
            }
            try { withContext(Dispatchers.IO) { DownloadStore.remove(context, item.copy(status = 4), file) } }
            catch (_: Exception) { error = "删除失败；可能任务尚未结束或文件权限不可用。记录已保留，请重试。" }
        }
    }
    LaunchedEffect(Unit) {
        DownloadStore.changes.collect {
            try { downloads = withContext(Dispatchers.IO) { DownloadStore.query(context) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "无法读取下载记录，请稍后重试。" }
        }
    }
    // 兼容旧系统DownloadManager任务；自管下载由进度事件立即刷新。
    LaunchedEffect(Unit) {
        while (true) {
            delay(2000)
            try { downloads = withContext(Dispatchers.IO) { DownloadStore.query(context) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "无法读取下载记录，请稍后重试。" }
        }
    }
    cancel?.let { item -> AlertDialog(onDismissRequest = { cancel = null }, title = { Text("确认取消${if (removeAfterCancel) "并删除记录" else "下载"}？") },
        text = { Text(if (item.owned) "停止下载并清理未完成文件，不会重新验证或自动重启。" else "这是旧系统任务：取消会调用系统下载管理器移除任务及其部分文件，不会重新下载。") },
        confirmButton = { TextButton(onClick = {
            cancel = null
            val removeRecord = removeAfterCancel
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { DownloadStore.cancel(context, item.id) }
                    // 自管任务由服务清理完成后才允许删记录，避免文件失去归属。
                    if (removeRecord) {
                        while (DownloadService.isActive(item.id)) delay(100)
                        withContext(Dispatchers.IO) { DownloadStore.remove(context, item.copy(status = -1), false) }
                    }
                } catch (_: Exception) { error = "取消或删除失败，请重试。" }
            }
        }) { Text("确认取消") } }, dismissButton = { TextButton(onClick = { cancel = null }) { Text("保留任务") } }) }
    removal?.let { item -> AlertDialog(onDismissRequest = { removal = null }, title = { Text("删除下载历史？") }, text = {
        Column {
            Text("删除记录；进行中的任务会先停止。未完成的私有暂存文件将清理，已完成文件默认保留。")
            if (item.owned) Row {
                Checkbox(checked = deleteFile, onCheckedChange = { deleteFile = it })
                Text("同时删除这条记录对应的本应用文件")
            }
            if (!item.owned) Text("旧系统任务仅删除本应用记录，不触碰已下载文件。")
        }
    }, confirmButton = { TextButton(onClick = { removal = null; if (deleteFile) confirmFile = item else remove(item, false) }) { Text("继续") } },
        dismissButton = { TextButton(onClick = { removal = null }) { Text("取消") } }) }
    confirmFile?.let { item -> AlertDialog(onDismissRequest = { confirmFile = null }, title = { Text("再次确认删除文件") },
        text = { Text("永久删除 ${item.title} 及其记录？仅操作本应用记录的这个文件，不扫描其他目录。") },
        confirmButton = { TextButton(onClick = { confirmFile = null; remove(item, true) }) { Text("删除文件及记录") } },
        dismissButton = { TextButton(onClick = { confirmFile = null }) { Text("保留") } }) }
    Column(Modifier.fillMaxSize()) {
        Text("下载中心", Modifier.padding(16.dp), style = MaterialTheme.typography.headlineSmall)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (error.isNotEmpty()) item { Text(error, color = MaterialTheme.colorScheme.error) }
            if (downloads.isEmpty()) item { Text("暂无下载记录") }
            items(downloads, key = { it.id }) { item ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(item.title, style = MaterialTheme.typography.titleMedium)
                        val status = if (item.owned) item.detail else "旧系统任务 · " + when (item.status) {
                            DownloadManager.STATUS_PENDING -> "系统排队中（reason=${item.reason}）；可手动取消移除"
                            DownloadManager.STATUS_RUNNING -> "下载中"
                            DownloadManager.STATUS_PAUSED -> "已暂停（reason=${item.reason}）"
                            DownloadManager.STATUS_SUCCESSFUL -> "下载完成"
                            DownloadManager.STATUS_FAILED -> "下载失败（reason=${item.reason}）"
                            -1 -> "已取消"
                            else -> "任务已被系统移除"
                        }
                        Text(status)
                        if (item.owned && item.status != 8) Text("已执行额外重试 ${item.currentRetry}/${item.retryLimit} 次（不含首次）", style = MaterialTheme.typography.bodySmall)
                        Text("${size(item.bytes)} / ${size(item.total)}" + if (item.active) " · ${size(item.speed)}/s" else "")
                        if (item.total > 0) LinearProgressIndicator(progress = { (item.bytes.toFloat() / item.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        else if (item.active) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Row {
                            if (item.status == 8) TextButton(onClick = {
                                try {
                                    val (uri, mime) = DownloadStore.content(context, item)
                                    check(uri.scheme == "content")
                                    context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                                        setDataAndType(uri, mime); clipData = ClipData.newRawUri("下载文件", uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    })
                                } catch (_: RuntimeException) { Toast.makeText(context, "文件不可用或没有可打开此格式的应用。", Toast.LENGTH_LONG).show() }
                            }) { Text("打开文件") }
                            if (item.owned && item.active) TextButton(onClick = {
                                scope.launch { withContext(Dispatchers.IO) { DownloadStore.pause(context, item.id) } }
                            }) { Text("暂停") }
                            if (item.owned && item.status in listOf(4, 16)) TextButton(onClick = {
                                scope.launch {
                                    try { withContext(Dispatchers.IO) { DownloadStore.resume(context, item.id) } }
                                    catch (_: Exception) { error = "暂不能继续，请等待任务停止；授权过期需重新验证。" }
                                }
                            }) { Text("继续") }
                            if (item.active) TextButton(onClick = { removeAfterCancel = false; cancel = item }) { Text("取消下载") }
                            else if (item.meta != null && item.meta.cat != "app") TextButton(onClick = { onRetry(item.meta) }) { Text("重新验证下载") }
                        }
                        TextButton(onClick = {
                            if (item.owned) { deleteFile = false; removal = item }
                            else if (item.active) { removeAfterCancel = true; cancel = item }
                            else { deleteFile = false; removal = item }
                        }) { Text("删除历史记录") }
                    }
                }
            }
        }
    }
}
