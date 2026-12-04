package hk.xbu.mcdl

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class TransferFailure(message: String, val errorCode: String = "TRANSFER_ERROR") : IOException(message)
internal data class ResumeInfo(val url: String, val etag: String = "", val modified: String = "", val total: Long = -1) {
    val validator get() = etag.takeIf { it.isNotEmpty() && !it.startsWith("W/") } ?: modified
}

internal class FileTransfer(private val client: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    .connectTimeout(20, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS)
    .callTimeout(110, TimeUnit.MINUTES).build(),
    private val totalTimeoutMillis: Long = TimeUnit.MINUTES.toMillis(110),
    private val origin: String = MAIN_ORIGIN) {
    private val headers = downloadHeaders(origin)
    private val cancelled = AtomicBoolean(false)
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    fun cancel() { cancelled.set(true); calls.forEach { it.cancel() } }
    private fun checkCancelled() { if (cancelled.get()) throw TransferFailure("已取消", "CANCELLED") }
    fun download(file: File, saved: ResumeInfo, retries: Int, threads: Int,
                 metadata: (ResumeInfo, String?, String?) -> Unit,
                 progress: (Long, Long, Int) -> Unit,
                 failure: (DownloadRetry) -> Unit = {}) {
        require(totalTimeoutMillis > 0 && retries in 0..10 && threads in 1..8)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMillis)
        fun checkTime() {
            checkCancelled()
            if (System.nanoTime() >= deadline) throw TransferFailure("下载总时间已超过限制", "TOTAL_TIMEOUT")
        }
        var info = saved
        fun request(url: String, offset: Long?, end: Long? = null): Pair<Response, String> {
            var current = url
            for (redirect in 0..8) {
                checkTime()
                val parsed = current.toHttpUrl()
                if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
                    (parsed.host in listOf(MAIN_ORIGIN.toHttpUrl().host, origin.toHttpUrl().host) &&
                        (parsed.encodedPath.startsWith("/api/") || parsed.encodedPath == "/")))
                    throw TransferFailure("已阻止重复授权或原站页面跳转")
                val req = Request.Builder().url(parsed).get().apply {
                    headers.forEach { (k, v) -> header(k, v) }
                    header("Accept-Encoding", "identity")
                    if (offset != null) {
                        header("Range", "bytes=$offset-${end ?: ""}")
                        header("If-Range", info.validator)
                    }
                }.build()
                val call = client.newCall(req)
                call.timeout().deadlineNanoTime(deadline)
                calls.add(call)
                try {
                    checkTime()
                    val response = call.execute()
                    if (response.code in listOf(301, 302, 303, 307, 308)) {
                        response.use {
                            if (redirect == 8) throw TransferFailure("文件重定向过多")
                            current = response.header("Location")?.let { parsed.resolve(it) }?.toString()
                                ?: throw TransferFailure("文件重定向地址无效")
                        }
                        calls.remove(call)
                    } else return response to current
                } catch (e: Exception) { calls.remove(call); throw e }
            }
            throw TransferFailure("文件重定向过多")
        }
        fun validate(response: Response) {
            if (response.code in 500..599 || response.code == 408) throw IOException("HTTP ${response.code}：暂时无法传输")
            if (response.code !in listOf(200, 206)) throw TransferFailure(
                if (response.code == 403) "HTTP 403：文件授权被拒绝或已过期；请手动重新验证" else "HTTP ${response.code}：文件服务器响应失败", "HTTP_${response.code}")
            val mime = response.header("Content-Type").orEmpty().substringBefore(';')
            if (mime.equals("text/html", true) || mime.equals("application/json", true)) throw TransferFailure("服务器返回网页或错误信息，不是文件")
            if (response.header("Content-Encoding")?.let { !it.equals("identity", true) } == true) throw TransferFailure("文件服务器返回压缩传输，无法安全续传")
        }
        fun range(response: Response, start: Long, end: Long? = null): Long {
            val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(response.header("Content-Range").orEmpty())
                ?: throw TransferFailure("续传响应缺少有效 Content-Range", "INVALID_RANGE")
            val (a, b, total) = match.destructured
            if (a.toLong() != start || b.toLong() < start || b.toLong() >= total.toLong() ||
                (end != null && b.toLong() != end) || (info.total >= 0 && total.toLong() != info.total) ||
                (info.etag.isNotEmpty() && response.header("ETag") != info.etag) ||
                (info.etag.isEmpty() && info.modified.isNotEmpty() && response.header("Last-Modified") != info.modified))
                throw TransferFailure("文件版本或续传范围变化；保留暂存文件，请重新创建下载", "RESOURCE_CHANGED")
            return total.toLong()
        }
        for (currentRetry in 0..retries) {
            val retry = DownloadRetry(currentRetry, retries)
            val attempt = retry.attempt
            try {
                checkTime()
                if (info.validator.isEmpty() && file.length() > 0) RandomAccessFile(file, "rw").use { it.setLength(0) }
                val offset = file.length()
                if (offset > 0 && offset == info.total) { progress(offset, offset, attempt); return }
                val (response, finalUrl) = request(info.url, offset.takeIf { it > 0 })
                response.use {
                    validate(response)
                    val body = response.body ?: throw TransferFailure("文件响应为空")
                    val resumed = response.code == 206
                    if (resumed) range(response, offset)
                    else if (offset > 0) RandomAccessFile(file, "rw").use { it.setLength(0) }
                    val total = if (resumed) range(response, offset) else body.contentLength()
                    info = ResumeInfo(finalUrl, response.header("ETag").orEmpty().takeUnless { it.startsWith("W/") }.orEmpty(),
                        response.header("Last-Modified").orEmpty(), total)
                    metadata(info, response.header("Content-Disposition"), response.header("Content-Type")?.substringBefore(';'))
                    var parallel = threads > 1 && total > 1 && info.validator.isNotEmpty() && response.header("Accept-Ranges").equals("bytes", true)
                    if (!parallel && threads > 1 && total > 1 && info.validator.isNotEmpty()) {
                        // 不少网盘支持Range却不返回Accept-Ranges，使用实际206响应确认。
                        val (probe, _) = request(info.url, 0L, 0L)
                        probe.use {
                            validate(probe)
                            if (probe.code == 206) { range(probe, 0L, 0L); parallel = true }
                        }
                    }
                    if (!parallel) {
                        RandomAccessFile(file, "rw").use { sink ->
                            if (!resumed) sink.setLength(0)
                            sink.seek(sink.length())
                            progress(sink.length(), total, attempt)
                            body.byteStream().use { source ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    checkTime()
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    if (total >= 0 && sink.filePointer + count > total) throw TransferFailure("响应超出文件大小")
                                    sink.write(buffer, 0, count)
                                    progress(sink.filePointer, total, attempt)
                                }
                            }
                            sink.fd.sync()
                            if (total >= 0 && sink.length() != total) throw IOException("文件传输不完整")
                        }
                    }
                    // 已获得最终地址与校验器，不再消费授权；仅对支持 Range 的文件服务器分段请求。
                    if (parallel) response.close()
                    if (parallel) {
                        try {
                            while (file.length() < total) {
                                val pool = Executors.newFixedThreadPool(threads)
                                checkTime()
                                val base = file.length()
                                val transferred = java.util.concurrent.atomic.AtomicLong(base)
                                val progressLock = Any()
                                val spans = (0 until threads).mapNotNull { index ->
                                    val start = base + index * 4L * 1024 * 1024
                                    if (start >= total) null else start to minOf(total - 1, start + 4L * 1024 * 1024 - 1)
                                }
                                val parts = spans.mapIndexed { index, span ->
                                    val part = File(file.parentFile, "${file.name}.part$index")
                                    part to pool.submit<Unit> {
                                        val (r, _) = request(info.url, span.first, span.second)
                                        r.use {
                                            validate(r)
                                            if (r.code != 206) throw TransferFailure("服务器不支持安全分块，请关闭多线程后继续", "RANGE_UNSUPPORTED")
                                            range(r, span.first, span.second)
                                            part.outputStream().use { sink ->
                                                val source = r.body?.byteStream() ?: throw IOException("空响应")
                                                val buffer = ByteArray(64 * 1024)
                                                var count = 0L
                                                while (true) {
                                                    checkTime(); val n = source.read(buffer); if (n < 0) break
                                                    count += n
                                                    if (count > span.second - span.first + 1) throw TransferFailure("分块超出范围")
                                                    sink.write(buffer, 0, n)
                                                    synchronized(progressLock) {
                                                        progress(transferred.addAndGet(n.toLong()), total, attempt)
                                                    }
                                                }
                                                if (count != span.second - span.first + 1) throw IOException("分块不完整")
                                            }
                                        }
                                    }
                                }
                                try {
                                    parts.forEach { it.second.get() }
                                    RandomAccessFile(file, "rw").use { sink ->
                                        sink.seek(base)
                                        try {
                                            parts.forEach { (part, _) -> part.inputStream().use { source ->
                                                val buffer = ByteArray(64 * 1024)
                                                while (true) { checkTime(); val n = source.read(buffer); if (n < 0) break; sink.write(buffer, 0, n) }
                                            } }
                                            sink.fd.sync()
                                        } catch (e: Exception) { sink.setLength(base); throw e }
                                    }
                                    progress(file.length(), total, attempt)
                                } finally {
                                    parts.forEach { it.second.cancel(true) }
                                    calls.forEach { it.cancel() }
                                    // 等线程结束后再清理，避免仍在写入的分块失去归属。
                                    pool.shutdownNow()
                                    pool.awaitTermination(40, TimeUnit.SECONDS)
                                    calls.clear()
                                    parts.forEach { it.first.delete() }
                                }
                            }
                        } catch (e: java.util.concurrent.ExecutionException) {
                            throw (e.cause as? IOException ?: IOException("分块下载失败", e.cause))
                        }
                    }
                }
                checkTime()
                if (file.length() == 0L) throw TransferFailure("文件为空")
                progress(file.length(), file.length(), attempt)
                return
            } catch (e: TransferFailure) {
                if (e.errorCode != "CANCELLED") failure(retry)
                throw e
            }
            catch (e: IOException) {
                checkTime()
                failure(retry)
                if (!retry.canRetry) throw TransferFailure("网络传输失败（超时或断流），${retry.failureText}，已用完重试；可手动继续", "NETWORK_IO")
            } finally { calls.clear() }
        }
    }
}
