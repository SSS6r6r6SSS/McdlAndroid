package hk.xbu.mcdl

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import coil.compose.AsyncImage
import org.json.JSONArray
import java.security.MessageDigest
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private val BASE_URL get() = SiteNodes.origin.removeSuffix("/")
private const val BRAND = "小布のMC版本库"
private val Blue = Color(0xFF4F9DFF)
private val LightColors = lightColorScheme(
    primary = Blue, onPrimary = Color(0xFF002F6C),
    primaryContainer = Color(0xFFD4E9FF), onPrimaryContainer = Color(0xFF002F6C),
    background = Color(0xFFF7F9FC), onBackground = Color(0xFF1A1B22),
    surface = Color(0xFFFDFBFF), onSurface = Color(0xFF1A1B22),
    surfaceVariant = Color(0xFFE1E2EC), onSurfaceVariant = Color(0xFF44474F)
)
private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4FF), onPrimary = Color(0xFF002F6C),
    primaryContainer = Color(0xFF004A77), onPrimaryContainer = Color(0xFFD4E9FF),
    background = Color(0xFF121318), onBackground = Color(0xFFE1E2EC),
    surface = Color(0xFF1A1B22), onSurface = Color(0xFFE1E2EC),
    surfaceVariant = Color(0xFF44474F), onSurfaceVariant = Color(0xFFC4C6D0)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiteNodes.initialize(applicationContext)
        enableEdgeToEdge()
        setContent {
            val systemDark = isSystemInDarkTheme()
            val preferences = remember { getSharedPreferences("appearance", Context.MODE_PRIVATE) }
            var theme by rememberSaveable { mutableStateOf(preferences.getString("theme", "system") ?: "system") }
            val dark = if (theme == "system") systemDark else theme == "dark"
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            MaterialTheme(colorScheme = if (dark) DarkColors else LightColors) {
                McdlApp(theme = theme, onTheme = {
                    theme = it
                    preferences.edit().putString("theme", it).apply()
                })
            }
        }
    }
}

data class Version(
    val version: String, val date: String, val wiki: String, val platforms: List<String>,
    val packages: List<PackageOption>
)
data class AppData(
    val title: String, val subtitle: String,
    val stable: List<Version>, val beta: List<Version>,
    val bdsStable: List<Version>, val bdsBeta: List<Version>,
    val brandIcon: String, val announcement: String,
    val homeNotices: String, val homeChangelog: String, val homeSiteLinks: String,
    val aboutOwner: String, val aboutMcName: String, val aboutStatement: String,
    val archTable: String, val friendLinks: String, val sidebarLinks: String,
    val contactList: String, val footerText: String
) {
    internal val contacts: List<ContactEntry> get() = parseContacts(contactList)
    fun versions(section: Section): List<Version> = when (section) {
        Section.BE_STABLE -> stable
        Section.BE_BETA -> beta
        Section.BDS_STABLE -> bdsStable
        Section.BDS_BETA -> bdsBeta
        else -> emptyList()
    }
}

enum class Section(val label: String, val route: String) {
    HOME("首页", "/"), ABOUT("关于", "/about"),
    BE_STABLE("BE 正式版", "/be/stable"), BE_BETA("BE 测试版", "/be/beta"),
    BDS_STABLE("BDS 正式版", "/bds/stable"), BDS_BETA("BDS 测试版", "/bds/beta");

    fun websiteUrl(version: String? = null): String =
        "$BASE_URL/#$route" + if (version == null) "" else "?v=${Uri.encode(version)}"
}

data class PublicComment(val id: String, val parentId: String?, val nickname: String, val avatar: String, val content: String, val createdAt: String, val reply: Boolean)

class McdlViewModel : ViewModel() {
    var comments by mutableStateOf<List<PublicComment>>(emptyList()); private set
    var commentsLoading by mutableStateOf(false); private set
    var commentsError by mutableStateOf(""); private set
    var data by mutableStateOf<AppData?>(null); private set
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf(""); private set
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()

    var nodesBusy by mutableStateOf(false); private set
    var nodesError by mutableStateOf(""); private set
    init { reload(); reloadComments(); refreshNodes() }

    fun refreshNodes() {
        if (nodesBusy) return
        viewModelScope.launch {
            nodesBusy = true; nodesError = ""
            try {
                val main = withContext(Dispatchers.IO) { fetch(MAIN_ORIGIN) }
                SiteNodes.acceptMainList(main.homeSiteLinks)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { nodesError = "主站节点列表获取失败，仅显示默认节点与上次可信缓存。" }
            finally { nodesBusy = false }
        }
    }

    fun selectNode(origin: String) {
        if (nodesBusy || loading || commentsLoading) return
        viewModelScope.launch {
            nodesBusy = true; nodesError = ""
            try {
                require(SiteNodes.nodes.any { it.origin == origin })
                val candidate = withContext(Dispatchers.IO) { fetch(origin) }
                SiteNodes.selectValidated(origin)
                data = candidate
                comments = emptyList(); commentsError = ""
                nodesBusy = false
                reloadComments()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { nodesError = "节点不可用、响应格式异常或保存失败，已保留原节点，请稍后重试。" }
            finally { nodesBusy = false }
        }
    }

    fun reloadComments() {
        if (commentsLoading || nodesBusy) return
        viewModelScope.launch {
            commentsLoading = true
            commentsError = ""
            try {
                comments = withContext(Dispatchers.IO) {
                    val request = Request.Builder().url("$BASE_URL/api/comments").build()
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                        val array = JSONObject(response.body?.string() ?: throw IOException("空响应")).getJSONArray("comments")
                        buildList {
                            fun append(items: JSONArray, reply: Boolean) {
                                for (i in 0 until items.length()) {
                                    val item = items.optJSONObject(i) ?: continue
                                    val rawTime = item.optString("time").ifBlank { item.optString("createdAt") }
                                    val time = rawTime.toLongOrNull()?.let { java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) } ?: rawTime
                                    add(PublicComment(item.optString("id"), item.optString("parentId").takeUnless { it.isBlank() || it == "null" }, item.optString("nickname"), item.optString("avatar"), item.optString("content"), time, reply))
                                    item.optJSONArray("replies")?.let { append(it, true) }
                                }
                            }
                            append(array, false)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                commentsError = "评论加载失败，请检查网络后刷新。"
            } finally {
                commentsLoading = false
            }
        }
    }

    fun reload() {
        if (loading || nodesBusy) return
        viewModelScope.launch {
            loading = true
            error = ""
            try {
                data = withContext(Dispatchers.IO) { fetch() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                error = "暂时无法连接版本库，请检查网络后重试，也可访问原站（浏览器）。"
            } catch (e: Exception) {
                error = "版本数据暂不可用，请稍后重试或访问原站。"
            } finally {
                loading = false
            }
        }
    }

    private fun fetch(origin: String = SiteNodes.origin): AppData {
        val request = Request.Builder().url("${origin}api/data").build()
        val root = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            JSONObject(response.body?.string() ?: throw IOException("空响应"))
        }
        // 仅解析公开展示字段；不读取下载地址或验证令牌。
        val settings = root.getJSONObject("settings")
        val schema = root.getJSONObject("versions")
        require(schema.optJSONArray("stable") != null && schema.optJSONArray("beta") != null)
        val bdsSchema = schema.getJSONObject("bds")
        require(bdsSchema.optJSONArray("stable") != null && bdsSchema.optJSONArray("beta") != null)
        fun setting(key: String) = settings?.optString(key)?.takeUnless { it == "null" }.orEmpty()
        val versions = root.getJSONObject("versions")
        fun list(obj: JSONObject?, key: String): List<Version> {
            val array = obj?.optJSONArray(key) ?: return emptyList()
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val version = item.optString("version").trim()
                if (version.isEmpty()) return@mapNotNull null
                val available = item.optJSONObject("avail")
                val platforms = listOf(
                    "v7a" to "ARMv7", "v8a" to "ARMv8", "win" to "Windows",
                    "ios" to "iOS", "linux" to "Linux"
                ).filter { available?.optBoolean(it.first) == true }.map { it.second }
                val packages = listOf("v7a" to "ARMv7", "v8a" to "ARMv8", "win" to "Windows", "ios" to "iOS", "linux" to "Linux")
                    .filter { available?.optBoolean(it.first) == true }.map { (arch, platform) ->
                        val files = item.optJSONArray(arch + "Files")
                        val labels = if (files == null) emptyList() else (0 until files.length()).mapNotNull { i ->
                            files.optJSONObject(i)?.optString("label")?.takeIf { it.isNotBlank() }
                        }.distinct()
                        PackageOption(arch, platform, labels)
                    }
                Version(version, item.optString("date"), item.optString("wiki"), platforms, packages)
            }
        }
        val bds = versions.optJSONObject("bds")
        return AppData(
            settings?.optString("siteTitle")?.ifBlank { BRAND } ?: BRAND,
            settings?.optString("subtitle") ?: "",
            list(versions, "stable"), list(versions, "beta"), list(bds, "stable"), list(bds, "beta"),
            setting("brandIcon"), setting("announcement"), setting("homeNotices"),
            setting("homeChangelog"), setting("homeSiteLinks"), setting("aboutOwner"),
            setting("aboutMcName"), setting("aboutStatement"), setting("archTable"),
            setting("friendLinks"), setting("sidebarLinks"), setting("contactList"), setting("footerText")
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McdlApp(
    theme: String, onTheme: (String) -> Unit,
    vm: McdlViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
) {
    var section by rememberSaveable { mutableStateOf(Section.HOME) }
    var category by rememberSaveable { mutableStateOf("be") }
    var beta by rememberSaveable { mutableStateOf(false) }
    var themeMenu by remember { mutableStateOf(false) }
    var settingsPage by rememberSaveable { mutableStateOf(false) }
    var downloadCenter by rememberSaveable { mutableStateOf(false) }
    var picked by remember { mutableStateOf<Pair<Section, Version>?>(null) }
    var verification by remember { mutableStateOf<DownloadMeta?>(null) }
    val context = LocalContext.current
    AnnouncementDialog(vm.data?.announcement.orEmpty())
    picked?.let { (target, version) -> PackagePicker(target, version, onSelect = { picked = null; verification = it }, onClose = { picked = null }) }
    verification?.let { meta -> DownloadVerification(meta, onClose = { verification = null }, onStarted = { verification = null; downloadCenter = true }) }
    val openPage: (String) -> Unit = { openPublicLink(context, it) }
    val selectDownload: (Section, Version) -> Unit = { target, version -> picked = target to version }
    fun navigate(target: Section) {
        settingsPage = false
        downloadCenter = false
        section = target
        if (target != Section.HOME && target != Section.ABOUT) {
            category = if (target.route.startsWith("/bds")) "bds" else "be"
            beta = target == Section.BE_BETA || target == Section.BDS_BETA
        }
    }
    BackHandler(enabled = settingsPage || downloadCenter || section != Section.HOME) { navigate(Section.HOME) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BrandBlock(vm.data?.brandIcon.orEmpty())
                        Column {
                            Text(vm.data?.title ?: BRAND, fontWeight = FontWeight.Bold, fontSize = 20.sp, maxLines = 1)
                            Text(vm.data?.subtitle.orEmpty().ifBlank { "小布 · Minecraft" }, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { themeMenu = true }) { Icon(Icons.Default.Contrast, "切换深浅主题") }
                        DropdownMenu(expanded = themeMenu, onDismissRequest = { themeMenu = false }) {
                            listOf("system" to "跟随系统", "light" to "浅色主题", "dark" to "深色主题").forEach { (value, label) ->
                                DropdownMenuItem(text = { Text(label + if (theme == value) " · 当前" else "") },
                                    onClick = { onTheme(value); themeMenu = false })
                            }
                        }
                    }
                    IconButton(onClick = { settingsPage = true; downloadCenter = false }) { Icon(Icons.Default.Settings, "设置") }
                    IconButton(onClick = { settingsPage = false; downloadCenter = true }) { Icon(Icons.Default.Download, "下载中心") }
                    IconButton(onClick = vm::reload, enabled = !vm.loading) { Icon(Icons.Default.Refresh, "刷新版本") }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                listOf("home" to "首页", "be" to "客户端", "bds" to "服务端", "about" to "关于").forEach { (key, label) ->
                    val selected = when (key) {
                        "home" -> section == Section.HOME
                        "about" -> section == Section.ABOUT
                        else -> section.route.startsWith("/$key/")
                    }
                    NavigationBarItem(selected = selected && !downloadCenter && !settingsPage, onClick = {
                        navigate(when (key) {
                            "home" -> Section.HOME
                            "about" -> Section.ABOUT
                            "be" -> if (beta) Section.BE_BETA else Section.BE_STABLE
                            else -> if (beta) Section.BDS_BETA else Section.BDS_STABLE
                        })
                    }, icon = {
                        Icon(when (key) {
                            "home" -> Icons.Default.Home
                            "about" -> Icons.Default.Info
                            "be" -> Icons.Default.PhoneAndroid
                            else -> Icons.Default.Storage
                        }, null)
                    }, label = { Text(label) })
                }
                NavigationBarItem(selected = downloadCenter && !settingsPage, onClick = { settingsPage = false; downloadCenter = true }, icon = { Icon(Icons.Default.Download, null) }, label = { Text("下载") })
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (vm.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (vm.error.isNotEmpty() && vm.data != null) {
                Text(vm.error, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error)
            }
            when {
                settingsPage -> SettingsPage(vm)
                downloadCenter -> DownloadPage(onRetry = { verification = it })
                section == Section.ABOUT -> About(vm.data, openPage)
                vm.data == null && vm.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("正在加载公开版本信息…") }
                vm.data == null -> Column(
                    Modifier.fillMaxSize().padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Default.CloudOff, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(16.dp))
                    Text(vm.error.ifBlank { "暂时没有版本数据" })
                    Button(onClick = vm::reload, modifier = Modifier.padding(top = 16.dp)) { Text("重新加载") }
                    TextButton(onClick = { openPage(section.websiteUrl()) }) { Text("访问原站（浏览器）") }
                }
                section == Section.HOME -> Home(vm.data!!, ::navigate, openPage, vm)
                else -> {
                    val sections = if (category == "bds") listOf(Section.BDS_STABLE, Section.BDS_BETA)
                        else listOf(Section.BE_STABLE, Section.BE_BETA)
                    TabRow(selectedTabIndex = if (beta) 1 else 0) {
                        sections.forEachIndexed { index, target ->
                            Tab(selected = section == target, onClick = { navigate(target) }, text = { Text(if (index == 0) "正式版" else "测试版") })
                        }
                    }
                    key(section) { VersionList(section, vm.data!!.versions(section), openPage, selectDownload) }
                }
            }
        }
    }
}

@Composable
private fun BrandBlock(icon: String = "") {
    Box(Modifier.size(40.dp).background(Blue, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
        Text("MC", color = Color(0xFF002F6C), fontWeight = FontWeight.ExtraBold)
        publicUrl(icon)?.let { AsyncImage(model = it, contentDescription = "网站标志", modifier = Modifier.fillMaxSize()) }
    }
}

@Composable
private fun Home(data: AppData, navigate: (Section) -> Unit, openPage: (String) -> Unit, vm: McdlViewModel) {
    var composing by remember { mutableStateOf(false) }
    var replyTo by remember { mutableStateOf<PublicComment?>(null) }
    if (composing) CommentForm(replyTo, onClose = { composing = false }, onSuccess = { composing = false; vm.reloadComments() })
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer), shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.fillMaxWidth().padding(22.dp)) {
                    Text("MINECRAFT BEDROCK", style = MaterialTheme.typography.labelMedium)
                    Text(data.title, Modifier.padding(vertical = 10.dp), fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
                    Markdown(data.subtitle.ifBlank { "发现基岩版与 BDS 服务端的历史和最新版本" })
                    Button(onClick = { navigate(Section.BE_STABLE) }, modifier = Modifier.padding(top = 18.dp)) { Text("浏览基岩版") }
                }
            }
        }
        item { Text("版本库总览", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        items(listOf(Section.BE_STABLE, Section.BE_BETA, Section.BDS_STABLE, Section.BDS_BETA)) { section ->
            val versions = data.versions(section)
            Card(onClick = { navigate(section) }, shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.fillMaxWidth().padding(18.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(section.label, fontWeight = FontWeight.Bold)
                        Text("${versions.size} 个版本", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(versions.firstOrNull()?.version ?: "暂无版本", Modifier.padding(top = 12.dp), fontSize = 24.sp,
                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    Text("查看版本列表 →", Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item { PublicTextCard("公告", data.announcement) }
        item { PublicLinksCard("本站地址", data.homeSiteLinks, openPage) }
        item { PublicLinesCard("注意事项", data.homeNotices) }
        item { PublicTextCard("版本库更新日志", data.homeChangelog) }
        item { ArchitectureCard(data.archTable) }
        item { PublicLinksCard("友情链接", data.friendLinks, openPage, quads = true) }
        item { PublicLinksCard("更多链接", data.sidebarLinks, openPage, quads = true) }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("评论区", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = vm::reloadComments, enabled = !vm.commentsLoading) { Text("刷新评论") }
            }
            Button(onClick = { replyTo = null; composing = true }) { Text("发表评论") }
            if (vm.commentsLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (vm.commentsError.isNotBlank()) Text(vm.commentsError, color = MaterialTheme.colorScheme.error)
            if (!vm.commentsLoading && vm.commentsError.isBlank() && vm.comments.isEmpty()) Text("暂无评论")
        }
        items(vm.comments) { comment ->
            Card(Modifier.fillMaxWidth().padding(start = if (comment.reply) 20.dp else 0.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row {
                        publicUrl(comment.avatar)?.let { AsyncImage(model = it, contentDescription = "评论头像", modifier = Modifier.size(32.dp)) }
                        Text((if (comment.reply) "回复 · " else "") + comment.nickname, fontWeight = FontWeight.Bold)
                    }
                    Text(comment.createdAt, style = MaterialTheme.typography.labelSmall)
                    Markdown(comment.content)
                    TextButton(enabled = comment.id.isNotBlank(), onClick = { replyTo = comment; composing = true }) { Text("回复") }
                }
            }
        }
        item { Markdown(data.footerText) }
    }
}

@Composable
private fun About(data: AppData?, openPage: (String) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        item { BrandBlock(data?.brandIcon.orEmpty()) }
        item { Text("关于版本库", fontSize = 28.sp, fontWeight = FontWeight.ExtraBold) }
        item { Text(data?.title ?: BRAND, style = MaterialTheme.typography.titleLarge) }
        item { PublicTextCard("关于站长", data?.aboutOwner.orEmpty()) }
        item { PublicTextCard("Minecraft 名称", data?.aboutMcName.orEmpty()) }
        item { PublicLinesCard("声明", data?.aboutStatement.orEmpty(), numbered = true) }
        item { ContactCard(data?.contactList.orEmpty()) }
        item { FilledTonalButton(onClick = { openPage(ORIGIN) }, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.AutoMirrored.Filled.OpenInNew, null); Spacer(Modifier.width(8.dp)); Text("访问原站")
        } }
        item { AppUpdateControl() }
        item { Text("Android · ${BuildConfig.VERSION_NAME}", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Text(
                "粤ICP备2026092731号-2A",
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

@Composable
private fun VersionList(section: Section, versions: List<Version>, openPage: (String) -> Unit, selectDownload: (Section, Version) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val shown = remember(query, versions) {
        val text = query.trim()
        versions.filter { it.version.contains(text, true) || it.date.contains(text, true) }
    }
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val showTop by remember { derivedStateOf { state.firstVisibleItemIndex >= 5 || state.firstVisibleItemScrollOffset > 600 } }
    LaunchedEffect(query) { state.scrollToItem(0) }
    var toolServer by remember { mutableStateOf<Boolean?>(null) }
    toolServer?.let { ToolBrowser(it, onClose = { toolServer = null }) }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Text(section.label, Modifier.padding(top = 16.dp), fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
        FilledTonalButton(
            onClick = { toolServer = section.route.startsWith("/bds/") },
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
        ) {
            Icon(Icons.Default.Build, null)
            Spacer(Modifier.width(8.dp))
            Text(if (section.route.startsWith("/bds/")) "服务端实用工具" else "客户端实用工具")
        }
        OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            label = { Text("搜索版本号 / 日期") }, singleLine = true, shape = RoundedCornerShape(16.dp),
            leadingIcon = { Icon(Icons.Default.Search, null) }, trailingIcon = {
                if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "清空搜索") }
            })
        Text("${shown.size} / ${versions.size} 个版本", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        Box(Modifier.weight(1f)) {
        LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(top = 12.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (shown.isEmpty()) item { Text(if (versions.isEmpty()) "当前分类暂无版本" else "没有匹配版本，试试其他版本号或日期。", Modifier.padding(vertical = 24.dp)) }
            items(shown) { version -> VersionCard(section, version, openPage, selectDownload) }
        }
        if (showTop) FloatingActionButton(onClick = { scope.launch { state.animateScrollToItem(0) } }, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
            Icon(Icons.Default.ArrowUpward, "回到顶部")
        }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VersionCard(section: Section, version: Version, openPage: (String) -> Unit, selectDownload: (Section, Version) -> Unit) {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(18.dp)) {
            Text(version.version, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (version.date.isNotBlank()) Text(version.date, Modifier.padding(top = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (version.platforms.isNotEmpty()) FlowRow(
                Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                version.platforms.forEach { platform ->
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer, shape = RoundedCornerShape(8.dp)) {
                        Text(platform, Modifier.padding(horizontal = 10.dp, vertical = 5.dp), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            if (version.wiki.isNotBlank()) TextButton(onClick = { openPage(version.wiki) }) { Text("查看 Wiki / 更新说明") }
            Button(onClick = { selectDownload(section, version) }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp)); Text("应用内下载")
            }
        }
    }
}

private fun publicUrl(value: String): String? = runCatching {
    if (value.isBlank()) return null
    val uri = java.net.URI(BASE_URL).resolve(value.trim())
    if (uri.scheme !in listOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null) null else uri.toString()
}.getOrNull()

@Composable
private fun PublicTextCard(title: String, text: String) {
    if (text.isBlank()) return
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Markdown(text)
        }
    }
}

@Composable
private fun PublicLinksCard(title: String, text: String, openPage: (String) -> Unit, quads: Boolean = false) {
    if (text.isBlank()) return
    val pairs = parsePairs(text)
    val mine = pairs.indexOfFirst { publicUrl(it.second)?.let { url -> Uri.parse(url).host == "mcdl.xbu.hk" } == true }.let { if (it < 0) 0 else it }
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            parseQuads(text).forEachIndexed { index, parts ->
                val name = if (quads) parts[0] else pairs[index].first
                val target = if (quads) parts[1] else pairs[index].second
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (quads) publicUrl(parts[2])?.let { AsyncImage(it, null, Modifier.size(32.dp)) }
                    Markdown(name, Modifier.weight(1f))
                    publicUrl(target)?.let { url -> TextButton(onClick = { openPage(url) }) { Text("访问") } }
                    if (title == "本站地址" && index == mine) Text("本站", color = MaterialTheme.colorScheme.primary)
                }
                if (quads && parts[3].isNotBlank()) Markdown(parts[3])
            }
        }
    }
}

internal fun parseLines(text: String) = text.lines().map(String::trim).filter(String::isNotEmpty)
internal fun parsePairs(text: String) = parseLines(text).map { it.substringBefore('|') to it.substringAfter('|', "") }
internal fun parseQuads(text: String) = parseLines(text).map { line -> line.split('|').let { parts -> List(4) { parts.getOrElse(it) { "" } } } }

@Composable
private fun PublicLinesCard(title: String, text: String, numbered: Boolean = false) {
    if (text.isBlank()) return
    if (!numbered && text.lines().any { it.trimStart().startsWith("```") || it.trimStart().startsWith("~~~") || it.contains('|') || it.matches(Regex("\\s*(?:[-*+] |[0-9]+[.)] ).*")) }) {
        PublicTextCard(title, text)
        return
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            parseLines(text).forEachIndexed { i, line ->
                Row { Text(if (numbered) "${i + 1}. " else "• "); Markdown(line, Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun ArchitectureCard(text: String) {
    if (text.isBlank()) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("架构说明", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Row { Text("架构", Modifier.weight(1f)); Text("适用情况", Modifier.weight(2f)) }
            parsePairs(text).forEach { (arch, description) ->
                HorizontalDivider()
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Markdown(arch, Modifier.weight(1f)); Markdown(description, Modifier.weight(2f))
                }
            }
        }
    }
}

internal data class ContactEntry(val name: String, val value: String, val link: String, val icon: String?)
internal fun parseContacts(text: String): List<ContactEntry> {
    val array = if (text.trimStart().startsWith("[")) runCatching { JSONArray(text) }.getOrNull() else null
    if (array != null) return (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.let {
        ContactEntry(it.optString("name").ifBlank { it.optString("label") }, it.optString("value"),
            it.optString("link").ifBlank { it.optString("url") }, publicUrl(it.optString("icon")))
    } }
    return parseQuads(text).map { ContactEntry(it[0], it[1], it[2], publicUrl(it[3])) }
}

@Composable
private fun ContactCard(text: String) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("联系方式", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        parseContacts(text).forEach { contact ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val fallback = rememberVectorPainter(Icons.Default.ContactMail)
                        AsyncImage(
                            model = contact.icon,
                            contentDescription = null,
                            modifier = Modifier.size(32.dp),
                            contentScale = ContentScale.Fit,
                            error = fallback,
                            fallback = fallback
                        )
                        Markdown(contact.name, Modifier.weight(1f))
                    }
                    Markdown(contact.value)
                    Row {
                        if (safeContactUri(contact.link) != null) TextButton(onClick = { openContactLink(context, contact.link) }) { Text("打开") }
                        TextButton(onClick = {
                            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("联系方式", contact.value))
                        }) { Text("复制") }
                    }
                }
            }
        }
    }
}

@Composable
private fun AnnouncementDialog(text: String) {
    if (text.isBlank()) return
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("announcements", Context.MODE_PRIVATE) }
    val hash = remember(text) { MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) } }
    var dismissed by rememberSaveable(hash) { mutableStateOf(false) }
    var suppress by rememberSaveable(hash) { mutableStateOf(false) }
    if (dismissed || prefs.getString("suppressedHash", null) == hash) return
    fun dismiss() {
        if (suppress) prefs.edit().putString("suppressedHash", hash).apply()
        else prefs.edit().remove("suppressedHash").apply()
        dismissed = true
    }
    AlertDialog(onDismissRequest = { dismiss() }, title = { Text("网站公告") }, text = {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            Markdown(text)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = suppress, onCheckedChange = { suppress = it })
                Text("下次公告更新前不再展示")
            }
        }
    }, confirmButton = { TextButton(onClick = { dismiss() }) { Text("我知道了") } })
}


