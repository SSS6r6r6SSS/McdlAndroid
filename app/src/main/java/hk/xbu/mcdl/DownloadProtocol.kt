package hk.xbu.mcdl

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.net.URLDecoder

internal const val DOWNLOAD_AGENT = "McdlAndroid/1.6"
internal data class DownloadRetry(val currentRetry: Int, val retryLimit: Int) {
    init { require(retryLimit in 0..10 && currentRetry in 0..retryLimit) }
    val canRetry get() = currentRetry < retryLimit
    val attempt get() = currentRetry + 1
    val failureText get() = "第${attempt}次失败，共${retryLimit}次重试"
    val progressText get() = if (currentRetry == 0) "首次尝试 · 最多额外重试${retryLimit}次"
        else "第${currentRetry}次重试，共${retryLimit}次重试"
}
internal fun downloadHeaders(origin: String) = mapOf("Referer" to origin, "User-Agent" to DOWNLOAD_AGENT)
internal fun fileRequest(url: String, range: Boolean = false, origin: String = MAIN_ORIGIN): Request = Request.Builder().url(url).apply {
        downloadHeaders(origin).forEach { (name, value) -> header(name, value) }
        if (range) header("Range", "bytes=0-0").header("Accept-Encoding", "identity") else head()
    }.build()

internal fun downloadFilename(disposition: String?, url: String, meta: DownloadMeta): String {
    fun safe(value: String): String = value.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("[\\p{Cntrl}:*?\"<>|#]"), "_").trim().trim('.').take(180)
    val extended = Regex("(?:^|;)\\s*filename\\*\\s*=\\s*(?:\"([^\"]*)\"|([^;]*))", RegexOption.IGNORE_CASE)
        .find(disposition.orEmpty())?.let { it.groupValues[1].ifBlank { it.groupValues[2] }.trim() }
        ?.let { value ->
            val parts = value.split('\'', limit = 3)
            if (parts.size == 3 && parts[0].equals("UTF-8", true)) runCatching {
                URLDecoder.decode(parts[2].replace("+", "%2B"), "UTF-8")
            }.getOrNull() else null
        }
    val normal = Regex("(?:^|;)\\s*filename\\s*=\\s*(?:\"([^\"]*)\"|([^;]*))", RegexOption.IGNORE_CASE)
        .find(disposition.orEmpty())?.let { it.groupValues[1].ifBlank { it.groupValues[2] }.trim() }
    listOfNotNull(extended, normal).forEach { safe(it).takeIf { name -> name.isNotBlank() }?.let { name -> return name } }
    val segment = runCatching { url.toHttpUrl().pathSegments.last() }.getOrDefault("")
    val fromUrl = safe(segment)
    if (fromUrl.matches(Regex(".+\\.[A-Za-z0-9]{1,12}")) && !fromUrl.matches(Regex("\\d+_?\\.bin", RegexOption.IGNORE_CASE))) return fromUrl
    val labelFile = safe(meta.label)
    if (labelFile.matches(Regex(".+\\.(apk|apks|xapk|appx|msix|appxbundle|msixbundle|zip|7z|ipa|bak)", RegexOption.IGNORE_CASE))) return labelFile
    val extension = when {
        meta.cat == "be" && meta.arch in listOf("v7a", "v8a") -> ".apk"
        meta.cat == "bds" -> ".zip"
        meta.arch == "ios" -> ".ipa"
        else -> ""
    }
    return safe("Minecraft-${meta.cat}-${meta.version}-${meta.arch}" + meta.label.takeIf { it.isNotBlank() }?.let { "-$it" }.orEmpty()) + extension
}
