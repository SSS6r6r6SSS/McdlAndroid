package hk.xbu.mcdl

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

@Composable
internal fun SettingsPage(vm: McdlViewModel) {
    val c = LocalContext.current
    var settings by remember { mutableStateOf(DownloadSettings.load(c)) }
    var error by remember { mutableStateOf("") }
    fun save(value: DownloadSettings) {
        try { value.save(c); settings = value } catch (_: Exception) { error = "设置保存失败" }
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) try {
            c.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            check(androidx.documentfile.provider.DocumentFile.fromTreeUri(c, uri)?.canWrite() == true)
            save(settings.copy(tree = uri.toString()))
        } catch (_: Exception) { error = "无法保留此目录的写入权限，请重新选择" }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("设置", style = MaterialTheme.typography.headlineSmall)
        Text("访问节点", style = MaterialTheme.typography.titleLarge)
        Text("节点列表仅由主站提供，验证可用后才切换；已有下载继续使用创建时节点。", style = MaterialTheme.typography.bodySmall)
        SiteNodes.nodes.forEach { node ->
            OutlinedButton(enabled = !vm.nodesBusy && !vm.loading && !vm.commentsLoading && node.origin != SiteNodes.origin,
                onClick = { vm.selectNode(node.origin) }, modifier = Modifier.fillMaxWidth()) {
                Column { Text(node.name + if (node.origin == SiteNodes.origin) " · 当前" else ""); Text(node.origin, style = MaterialTheme.typography.bodySmall) }
            }
        }
        if (vm.nodesBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (vm.nodesError.isNotBlank()) Text(vm.nodesError, color = MaterialTheme.colorScheme.error)
        TextButton(enabled = !vm.nodesBusy, onClick = vm::refreshNodes) { Text("从主站刷新节点列表") }
        HorizontalDivider()
        Row { Text("多线程下载", Modifier.weight(1f)); Switch(settings.multi, { save(settings.copy(multi = it)) }) }
        SettingNumber("下载线程数量", settings.threads, 1..8) { save(settings.copy(threads = it)) }
        SettingNumber("同时下载文件数", settings.concurrent, 1..5) { save(settings.copy(concurrent = it)) }
        SettingNumber("失败重试次数", settings.retries, 0..10) { save(settings.copy(retries = it)) }
        Text("下载目录：" + if (settings.tree.isEmpty()) "Downloads/Mcdl" else Uri.parse(settings.tree).lastPathSegment.orEmpty())
        TextButton(onClick = { folder.launch(settings.tree.takeIf { it.isNotEmpty() }?.let(Uri::parse)) }) { Text("选择下载文件夹") }
        TextButton(onClick = { save(settings.copy(tree = "")) }) { Text("恢复默认 Downloads/Mcdl") }
        Text("失败重试次数不含首次请求：设为 N 时最多额外重试 N 次，0 表示不自动重试。新任务固定保存线程、重试和目录配置；更改设置不影响已有任务。同时下载文件数按当前设置调度。无安全校验器或不支持 Range 时使用单连接。", style = MaterialTheme.typography.bodySmall)
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        AppUpdateControl()
    }
}

@Composable
private fun SettingNumber(title: String, value: Int, range: IntRange, change: (Int) -> Unit) {
    Row {
        Text("$title：$value", Modifier.weight(1f).padding(top = 12.dp))
        TextButton(enabled = value > range.first, onClick = { change(value - 1) }) { Text("−") }
        TextButton(enabled = value < range.last, onClick = { change(value + 1) }) { Text("＋") }
    }
}

internal data class AppRelease(val version: String, val code: Long, val url: String?, val log: String, val previous: List<Pair<String, String>>, val origin: String) {
    companion object {
        fun parse(root: JSONObject, origin: String): AppRelease {
            val r = root.optJSONObject("release") ?: root.optJSONObject("data") ?: root
            val version = r.optString("version").takeUnless { it.isBlank() || it == "null" } ?: throw ApiFailure("更新数据尚未发布")
            val raw = r.optString("downloadUrl")
            val url = runCatching { origin.toHttpUrl().resolve(raw) }.getOrNull()?.takeIf {
                raw.isNotBlank() && it.scheme == "https" && it.username.isEmpty() && it.password.isEmpty() &&
                    it.encodedPath != "/api/dl-gate" && it.encodedPath != "/"
            }?.toString()
            val array = r.optJSONArray("previousVersions")
            val history = if (array == null) emptyList() else (0 until minOf(array.length(), 100)).mapNotNull { i ->
                array.optJSONObject(i)?.let { it.optString("version") to it.optString("changelog") }
            }
            return AppRelease(version, r.optLong("versionCode", -1), url, r.optString("changelog"), history, origin)
        }
    }
}

@Composable
internal fun AppUpdateControl() {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<AppRelease?>(null) }
    var error by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    TextButton(enabled = !busy, onClick = {
        busy = true; error = ""
        val origin = SiteNodes.origin
        scope.launch {
            try {
                var release: AppRelease? = null
                for (path in listOf("api/app-download", "api/app-release")) {
                    try { release = AppRelease.parse(Api.json(path, origin = origin), origin); break }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { }
                }
                result = release ?: throw ApiFailure("更新信息暂不可用或尚未发布，请稍后重试。")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "检查更新失败" }
            finally { busy = false }
        }
    }) { Text(if (busy) "正在检查…" else "检查App更新") }
    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
    result?.let { release ->
        AlertDialog(onDismissRequest = { result = null }, title = { Text("App ${release.version}") }, text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (release.code > BuildConfig.VERSION_CODE) "发现新版本" else if (release.code >= 0) "当前已是最新版本" else "当前版本 ${BuildConfig.VERSION_NAME}；服务端尚未提供版本编号")
                Markdown(release.log.ifBlank { "暂无更新日志" })
                release.previous.forEach { (version, log) -> Text("历史版本 $version"); Markdown(log) }
                Text("下载由应用前台服务管理，不自动打开或安装；完成后请在下载中心主动打开文件。若下载要求验证，将提示失败，不会绕过验证。")
            }
        }, confirmButton = {
            if (release.url != null && release.code > BuildConfig.VERSION_CODE) TextButton(onClick = { confirm = true }) { Text("下载更新") }
        }, dismissButton = { TextButton(onClick = { result = null }) { Text("关闭") } })
        if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("确认下载更新？") }, text = { Text("下载 App ${release.version} 到已设置的目录，不会自动安装。") },
            confirmButton = { TextButton(onClick = {
                val needed = buildList {
                    if (android.os.Build.VERSION.SDK_INT <= 28 && DownloadSettings.load(c).tree.isEmpty() &&
                        androidx.core.content.ContextCompat.checkSelfPermission(c, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                        add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
                if (needed.isNotEmpty()) { permission.launch(needed.toTypedArray()); return@TextButton }
                confirm = false
                try {
                    DownloadStore.enqueue(c, release.url!!, DownloadMeta("app", "stable", release.version, "android", "McdlAndroid-${release.version}.apk"), release.origin)
                    result = null
                } catch (_: Exception) { error = "无法启动更新下载，请检查下载权限与前台服务。" }
            }) { Text("开始下载") } }, dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } })
    }
}
