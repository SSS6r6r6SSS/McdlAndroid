package hk.xbu.mcdl

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.method.LinkMovementMethod
import android.webkit.*
import android.widget.TextView
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.noties.markwon.Markwon
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.RenderProps
import io.noties.markwon.html.HtmlPlugin
import io.noties.markwon.html.HtmlTag
import io.noties.markwon.html.tag.SimpleTagHandler
import android.text.style.RelativeSizeSpan
import android.text.style.UnderlineSpan
import android.text.style.StyleSpan
import org.commonmark.node.SoftLineBreak
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.UUID

internal val ORIGIN get() = SiteNodes.origin
internal class ApiFailure(message: String) : IOException(message)
internal object Api {
    // 单次授权请求禁止透明重试和跟随重定向，也不安装任何日志拦截器。
    val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", DOWNLOAD_AGENT).build())
        }.callTimeout(35, java.util.concurrent.TimeUnit.SECONDS).build()
    suspend fun json(path: String, body: JSONObject? = null, origin: String = SiteNodes.origin): JSONObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(origin + path.removePrefix("/")).header("Referer", origin)
        if (body != null) request.post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        client.newCall(request.build()).execute().use { response ->
            val result = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrElse { JSONObject() }
            if (!response.isSuccessful || result.optBoolean("ok", true).not()) {
                val message = when (response.code) {
                    429 -> "操作过于频繁，请稍后再试；重试需要重新验证。"
                    403 -> "人机验证未通过，请重新验证。"
                    404, 410 -> "包体或授权已失效，请刷新版本并重新验证。"
                    400 -> "提交内容不符合要求，请检查昵称、邮箱、内容或所选包体。"
                    else -> "服务暂不可用（HTTP ${response.code}），请稍后重新验证。"
                }
                throw ApiFailure(message)
            }
            result
        }
    }
    suspend fun downloadUrl(meta: DownloadMeta, token: String, origin: String): String {
        val result = json("api/turnstile/verify", JSONObject().put("response", token).put("meta", meta.json()), origin)
        val base = origin.toHttpUrl()
        val suppliedGate = base.resolve(result.optString("gate")) ?: throw ApiFailure("下载授权地址无效，请重新验证。")
        val main = MAIN_ORIGIN.toHttpUrl()
        if (suppliedGate.scheme != "https" || suppliedGate.port != 443 ||
            suppliedGate.host !in listOf(base.host, main.host)) throw ApiFailure("下载授权地址不受信任。")
        // 节点会转发主站授权；只在发起验证的节点消费一次，不跟随 gate 重定向重放令牌。
        val gate = suppliedGate.newBuilder().host(base.host).port(base.port).build()
        if (gate.scheme != "https" || gate.host != base.host || gate.port != base.port ||
            gate.encodedPath != "/api/dl-gate" || gate.username.isNotEmpty() || gate.password.isNotEmpty() ||
            gate.fragment != null || gate.queryParameter("token").isNullOrBlank()) throw ApiFailure("下载授权地址不受信任。")
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(gate).header("Referer", origin).build()).execute().use { response ->
                if (response.code !in listOf(301, 302, 303, 307, 308)) throw ApiFailure("下载授权失效，请重新验证。")
                val target = response.header("Location")?.let { gate.resolve(it) }
                    ?: throw ApiFailure("下载响应缺少有效地址。")
                if (target.scheme !in listOf("http", "https") || target.username.isNotEmpty() || target.password.isNotEmpty() ||
                    (target.host in listOf(base.host, main.host) && (target.encodedPath.startsWith("/api/") || target.encodedPath == "/")))
                    throw ApiFailure("已阻止无效的文件地址，请重新验证。")
                target.toString()
            }
        }
    }
}

internal fun safePublicUrl(value: String): String? {
    if (value.isBlank() || value.any { it.isISOControl() } || '\\' in value) return null
    val url = runCatching { ORIGIN.toHttpUrl().resolve(value.trim()) }.getOrNull() ?: return null
    return url.takeIf { it.scheme in listOf("http", "https") && it.username.isEmpty() && it.password.isEmpty() }?.toString()
}

internal fun openPublicLink(context: Context, value: String) {
    val url = safePublicUrl(value) ?: return
    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
    catch (_: RuntimeException) { Toast.makeText(context, "没有可打开此链接的浏览器", Toast.LENGTH_LONG).show() }
}

internal fun safeContactUri(value: String): Uri? = runCatching {
    val uri = Uri.parse(value.trim())
    if (value.any { it.isISOControl() } || uri.scheme?.lowercase() !in listOf("https", "http", "mailto", "tel", "tencent")) null
    else if (uri.scheme in listOf("http", "https") && (uri.host.isNullOrBlank() || uri.userInfo != null)) null
    else uri
}.getOrNull()

internal fun openContactLink(context: Context, value: String) {
    val uri = safeContactUri(value) ?: return
    try { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
    catch (_: RuntimeException) { Toast.makeText(context, "没有可打开此联系方式的应用，可复制后使用", Toast.LENGTH_LONG).show() }
}

@Composable
internal fun Markdown(text: String, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val linkColor = MaterialTheme.colorScheme.primary.toArgb()
    AndroidView(modifier = modifier.fillMaxWidth(), factory = { context ->
        TextView(context).apply { textSize = 16f; setTextIsSelectable(true) }
    }, update = { view ->
        view.setTextColor(color)
        val markwon = Markwon.builder(view.context)
            .usePlugin(TablePlugin.create(view.context)).usePlugin(StrikethroughPlugin.create())
            .usePlugin(HtmlPlugin.create { renderer ->
                renderer.excludeDefaults(true).addHandler(object : SimpleTagHandler() {
                    override fun supportedTags() = listOf("big", "small", "u", "b", "strong", "em")
                    override fun getSpans(configuration: MarkwonConfiguration, renderProps: RenderProps, tag: HtmlTag): Any = when (tag.name()) {
                        "big" -> RelativeSizeSpan(1.25f)
                        "small" -> RelativeSizeSpan(0.8f)
                        "u" -> UnderlineSpan()
                        "em" -> StyleSpan(android.graphics.Typeface.ITALIC)
                        else -> StyleSpan(android.graphics.Typeface.BOLD)
                    }
                })
            })
            .usePlugin(object : AbstractMarkwonPlugin() {
                override fun beforeRender(node: org.commonmark.node.Node) {
                    fun sanitize(value: String) = value.replace(Regex("<[^>]*>")) { match ->
                        if (match.value.matches(Regex("</?(big|small|u|br|b|strong|em)\\s*/?>", RegexOption.IGNORE_CASE))) match.value
                        else match.value.replace("<", "&lt;").replace(">", "&gt;")
                    }
                    fun visit(current: org.commonmark.node.Node) {
                        when (current) {
                            is org.commonmark.node.HtmlInline -> current.literal = sanitize(current.literal)
                            is org.commonmark.node.HtmlBlock -> current.literal = sanitize(current.literal)
                        }
                        var child = current.firstChild
                        while (child != null) { visit(child); child = child.next }
                    }
                    visit(node)
                }
                override fun configureVisitor(builder: MarkwonVisitor.Builder) {
                    builder.on(SoftLineBreak::class.java) { visitor, _ -> visitor.forceNewLine() }
                }
                override fun configureTheme(builder: io.noties.markwon.core.MarkwonTheme.Builder) {
                    builder.linkColor(linkColor).isLinkUnderlined(true)
                }
                override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                    builder.linkResolver { widget, link -> openPublicLink(widget.context, link) }
                }
            }).build()
        // 白名单只作用于 HTML 节点，代码块和行内代码保持原文。
        markwon.setMarkdown(view, text)
        view.setLinkTextColor(linkColor)
        view.linksClickable = true
        view.movementMethod = LinkMovementMethod.getInstance()
    })
}

internal class VerificationAttempt {
    var active = true
        private set
    var received = false
        private set
    fun complete(): Boolean {
        if (!active || received) return false
        received = true
        return true
    }
    fun acceptsError() = active && !received
    fun close() { active = false }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun Turnstile(origin: String, purpose: String = "download", onToken: (String) -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var siteKey by remember(origin, purpose, attempt) { mutableStateOf<String?>(null) }
    var error by remember(origin, purpose, attempt) { mutableStateOf("") }
    var received by remember(origin, purpose, attempt) { mutableStateOf(false) }
    val session = remember(origin, purpose, attempt) { VerificationAttempt() }
    DisposableEffect(session) { onDispose { session.close() } }
    val callback by rememberUpdatedState(onToken)
    LaunchedEffect(origin, purpose, attempt) {
        try {
            val config = Api.json("api/turnstile/config", origin = origin)
            val enabledField = if (purpose == "comment") "commentEnabled" else "downloadEnabled"
            // 仅服务端明确返回布尔 false 时免验证；缺字段和格式错误均维持验证。
            if (config.opt(enabledField) == false) {
                if (session.complete()) { received = true; callback("") }
                return@LaunchedEffect
            }
            siteKey = config.optString("siteKey").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,256}")) }
                ?: throw ApiFailure("验证站点配置无效。")
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "无法加载验证配置，请检查网络并重试。" }
    }
    Column {
        Text("仅在应用内加载 Cloudflare 验证组件；若 WebView 不兼容，请更新后重试，不会回退原站。", style = MaterialTheme.typography.bodySmall)
        val key = siteKey
        if (key == null && error.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (key != null) key(attempt) {
            val nonce = remember { UUID.randomUUID().toString() }
            AndroidView(modifier = Modifier.fillMaxWidth().height(110.dp), factory = { context ->
                WebView(context).apply {
                    tag = true
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.setSupportMultipleWindows(false)
                    settings.safeBrowsingEnabled = true
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    addJavascriptInterface(object {
                        @JavascriptInterface fun complete(proof: String, value: String) {
                            if (proof != nonce || value.length !in 1..4096) return
                            post { if (session.complete()) { received = true; error = ""; callback(value) } }
                        }
                        @JavascriptInterface fun failed(proof: String) {
                            if (proof == nonce) post { if (session.acceptsError()) error = "验证失败或 WebView 不兼容，请重新验证。" }
                        }
                    }, "NativeVerification")
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(message: ConsoleMessage?): Boolean = true
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            request.isForMainFrame || request.url.scheme != "https" || request.url.host != "challenges.cloudflare.com"
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                            if (!request.isForMainFrame && request.url.scheme == "https" && request.url.host == "challenges.cloudflare.com") return null
                            return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, err: WebResourceError) {
                            view.post { if (session.acceptsError()) error = "验证资源加载失败，请检查网络或更新 WebView 后重试。" }
                        }
                    }
                    val html = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-$nonce' https://challenges.cloudflare.com; frame-src https://challenges.cloudflare.com; connect-src https://challenges.cloudflare.com; style-src 'unsafe-inline'"></head><body style="margin:4px"><div id="challenge"></div><script nonce="$nonce">function ready(){turnstile.render('#challenge',{sitekey:'$key',theme:'auto',callback:function(t){NativeVerification.complete('$nonce',t)},'error-callback':function(){NativeVerification.failed('$nonce')},'expired-callback':function(){NativeVerification.failed('$nonce')},'timeout-callback':function(){NativeVerification.failed('$nonce')}})}</script><script nonce="$nonce" src="https://challenges.cloudflare.com/turnstile/v0/api.js?onload=ready&amp;render=explicit" async defer></script></body></html>"""
                    loadDataWithBaseURL(origin, html, "text/html", "UTF-8", null)
                }
            }, onRelease = { view ->
                session.close()
                view.tag = false
                view.removeJavascriptInterface("NativeVerification"); view.stopLoading(); view.destroy()
            })
        }
        if (!received && error.isEmpty()) Text(if (key == null) "正在加载验证配置…" else "正在等待 Cloudflare 验证，请按组件提示操作。网络较慢时可继续等待；若长时间无变化，可手动重新加载。", style = MaterialTheme.typography.bodySmall)
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        if (!received) TextButton(onClick = { session.close(); attempt++ }) { Text("重新加载验证") }
    }
}
