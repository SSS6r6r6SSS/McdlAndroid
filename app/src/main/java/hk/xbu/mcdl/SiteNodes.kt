package hk.xbu.mcdl

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.URI

internal const val MAIN_ORIGIN = "https://mcdl.xbu.hk/"
internal data class SiteNode(val name: String, val origin: String)
internal fun nodeOrigin(raw: String): String? = runCatching {
    if (raw.isBlank() || raw.any { it.isWhitespace() || it.isISOControl() } || '\\' in raw) return null
    val uri = URI(raw)
    if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
        uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in listOf("", "/") ||
        uri.port !in listOf(-1, 443)) return null
    "https://${uri.host.lowercase()}/"
}.getOrNull()
internal fun parseNodes(text: String): List<SiteNode> = buildList {
    add(SiteNode("主站（默认） -天翼云盘节点", MAIN_ORIGIN))
    text.lineSequence().take(200).forEach { line ->
        if (line.count { it == '|' } != 1) return@forEach
        val origin = nodeOrigin(line.substringAfter('|').trim()) ?: return@forEach
        val name = line.substringBefore('|').replace(Regex("!?\\[([^]]*)]\\([^)]*\\)"), "$1")
            .replace(Regex("<[^>]*>"), "").replace(Regex("[*_`~#]"), "")
            .filterNot { it.isISOControl() }.trim().take(80).ifBlank { URI(origin).host }
        val displayName = if (origin == "https://mcdl.xbwf.top/" && !name.contains("-移动云盘节点")) "$name -移动云盘节点" else name
        if (none { it.origin == origin }) add(SiteNode(displayName, origin))
    }
}
internal class NodeSelection(initial: String) {
    var current = initial; private set
    fun select(candidate: String, trusted: List<SiteNode>, probe: (String) -> Unit, save: (String) -> Unit) {
        require(trusted.any { it.origin == candidate } && nodeOrigin(candidate) == candidate)
        probe(candidate)
        save(candidate)
        current = candidate
    }
}
internal object SiteNodes {
    private var prefs: android.content.SharedPreferences? = null
    var origin by mutableStateOf(MAIN_ORIGIN); private set
    var nodes by mutableStateOf(parseNodes("")); private set
    fun initialize(context: Context) {
        if (prefs != null) return
        val p = context.getSharedPreferences("site_nodes", Context.MODE_PRIVATE)
        prefs = p
        nodes = parseNodes(p.getString("trusted", "").orEmpty())
        origin = p.getString("selected", MAIN_ORIGIN)?.takeIf { saved -> nodes.any { it.origin == saved } } ?: MAIN_ORIGIN
    }
    fun acceptMainList(text: String) {
        val parsed = parseNodes(text)
        check(prefs!!.edit().putString("trusted", parsed.drop(1).joinToString("\n") { "${it.name}|${it.origin}" }).commit())
        nodes = parsed
    }
    fun selectValidated(candidate: String) {
        val selection = NodeSelection(origin)
        selection.select(candidate, nodes, {}, { check(prefs!!.edit().putString("selected", it).commit()) })
        origin = selection.current
    }
}
