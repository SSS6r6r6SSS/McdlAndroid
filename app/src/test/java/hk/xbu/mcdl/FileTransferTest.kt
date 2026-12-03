package hk.xbu.mcdl

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class FileTransferTest {
    companion object { private val requestForTest = ThreadLocal<String>() }
    private class Server(val reply: (Int, Socket) -> Unit) : AutoCloseable {
        private val server = ServerSocket(0, 20, java.net.InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()
        val url get() = "http://127.0.0.1:${server.localPort}/file"
        private val worker = thread(isDaemon = true) {
            try {
                while (!server.isClosed) server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val lines = mutableListOf<String>()
                    while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break; lines.add(line) }
                    requests.add(lines.joinToString("\n")); requestForTest.set(lines.joinToString("\n")); reply(requests.size, socket)
                }
            } catch (_: java.io.IOException) { }
        }
        override fun close() { server.close(); worker.join(1500) }
    }
    private fun respond(socket: Socket, status: String = "200 OK", headers: String = "", body: String = "data", length: Int = body.length) {
        socket.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Length: $length\r\nConnection: close\r\n$headers\r\n$body").toByteArray())
        socket.getOutputStream().flush()
    }
    private fun fixture(test: (File) -> Unit) {
        val dir = java.nio.file.Files.createTempDirectory("mcdl-test").toFile()
        try { test(File(dir, "file.tmp")) } finally { dir.deleteRecursively() }
    }
    @Test fun redirectedGetPreservesHeadersAndMetadata() = fixture { file ->
        Server { _, s -> respond(s, headers = "Content-Disposition: attachment; filename=final.apk\r\n") }.use { target ->
            Server { _, s -> respond(s, "302 Found", "Location: ${target.url}\r\n", "") }.use { origin ->
                var final = ""
                FileTransfer().download(file, ResumeInfo(origin.url), 2, 1, { info, _, _ -> final = info.url }, { _, _, _ -> })
                assertEquals("data", file.readText()); assertEquals(target.url, final)
                (origin.requests + target.requests).forEach {
                    assertTrue(it.contains("Referer: https://mcdl.xbu.hk/")); assertTrue(it.contains("User-Agent: $DOWNLOAD_AGENT"))
                    assertFalse(it.contains("Authorization:")); assertFalse(it.contains("Range:"))
                }
            }
        }
    }
    @Test fun nodeSnapshotSurvivesRedirectAndRetry() = fixture { file ->
        var selected = "https://node.test/"
        val transfer = FileTransfer(origin = selected)
        selected = MAIN_ORIGIN
        Server { count, s ->
            if (count == 1) respond(s, "503 Service Unavailable", body = "") else respond(s)
        }.use { target ->
            Server { _, s -> respond(s, "302 Found", "Location: ${target.url}\r\n", "") }.use { source ->
                transfer.download(file, ResumeInfo(source.url), 1, 1, { _, _, _ -> }, { _, _, _ -> })
                assertEquals(MAIN_ORIGIN, selected)
                assertEquals(2, target.requests.size)
                (source.requests + target.requests).forEach { assertTrue(it.contains("Referer: https://node.test/")) }
            }
        }
    }
    @Test fun forbiddenAndGateAreNotRetried() = fixture { file ->
        for (gate in listOf(false, true)) Server { _, s ->
            if (gate) respond(s, "302 Found", "Location: https://mcdl.xbu.hk/api/dl-gate?token=offline\r\n", "")
            else respond(s, "403 Forbidden")
        }.use { server ->
            try { FileTransfer().download(file, ResumeInfo(server.url), 2, 1, { _, _, _ -> }, { _, _, _ -> }); fail() }
            catch (_: TransferFailure) { }
            assertEquals(1, server.requests.size)
        }
    }
    @Test fun retryLimitsZeroOneThreeStopAfterExactlyNExtraRequests() = fixture { file ->
        for (limit in listOf(0, 1, 3)) {
            val failures = mutableListOf<DownloadRetry>()
            Server { _, s -> respond(s, "503 Service Unavailable", body = "") }.use { server ->
                try {
                    FileTransfer().download(file, ResumeInfo(server.url), limit, 1,
                        { _, _, _ -> }, { _, _, _ -> }, { failures.add(it) })
                    fail("应当在重试用完后失败")
                } catch (e: TransferFailure) {
                    assertEquals("NETWORK_IO", e.errorCode)
                    assertTrue(e.message!!.contains("共${limit}次重试"))
                }
                assertEquals(limit + 1, server.requests.size)
                assertEquals((0..limit).toList(), failures.map { it.currentRetry })
                assertTrue(failures.all { it.retryLimit == limit })
                assertEquals("第1次失败，共${limit}次重试", failures.first().failureText)
            }
        }
    }
    @Test fun lastAllowedRetryCanSucceedWithoutAnotherRequest() = fixture { file ->
        for (limit in listOf(0, 1, 3)) {
            file.delete()
            val failures = mutableListOf<DownloadRetry>()
            val attempts = mutableListOf<Int>()
            Server { count, s ->
                if (count <= limit) respond(s, "503 Service Unavailable", body = "") else respond(s)
            }.use { server ->
                FileTransfer().download(file, ResumeInfo(server.url), limit, 1,
                    { _, _, _ -> }, { _, _, attempt -> attempts.add(attempt) }, { failures.add(it) })
                assertEquals("data", file.readText())
                assertEquals(limit + 1, server.requests.size)
                assertEquals(limit, failures.size)
                assertTrue(attempts.all { it == limit + 1 })
            }
        }
    }
    @Test fun truncatedWithoutValidatorRestartsWithConfiguredRetryCount() = fixture { file ->
        Server { _, s -> respond(s, body = "partial", length = 100) }.use { server ->
            try { FileTransfer().download(file, ResumeInfo(server.url), 3, 1, { _, _, _ -> }, { _, _, _ -> }); fail() }
            catch (_: TransferFailure) { }
            assertEquals(4, server.requests.size); assertEquals("partial", file.readText())
            server.requests.forEach { assertFalse(it.contains("Range:")) }
        }
    }
    @Test fun resumeAppendsOnlyMatchingRangeAndValidator() = fixture { file ->
        file.writeText("da")
        Server { _, s -> respond(s, "206 Partial Content", "Content-Range: bytes 2-3/4\r\nETag: \"v1\"\r\n", "ta") }.use { server ->
            FileTransfer().download(file, ResumeInfo(server.url, "\"v1\"", total = 4), 0, 1, { _, _, _ -> }, { _, _, _ -> })
            assertEquals("data", file.readText()); assertTrue(server.requests.single().contains("Range: bytes=2-"))
            assertTrue(server.requests.single().contains("If-Range: \"v1\""))
        }
    }
    @Test fun ignoredRangeReplacesInsteadOfAppending() = fixture { file ->
        file.writeText("old")
        Server { _, s -> respond(s, headers = "ETag: \"v2\"\r\n") }.use { server ->
            FileTransfer().download(file, ResumeInfo(server.url, "\"v1\"", total = 10), 0, 1, { _, _, _ -> }, { _, _, _ -> })
            assertEquals("data", file.readText())
        }
    }
    @Test fun changedValidatorAndWrongRangeNeverMerge() = fixture { file ->
        for (header in listOf("Content-Range: bytes 2-3/4\r\nETag: \"v2\"\r\n", "Content-Range: bytes 0-1/4\r\nETag: \"v1\"\r\n")) {
            file.writeText("da")
            Server { _, s -> respond(s, "206 Partial Content", header, "ta") }.use { server ->
                try { FileTransfer().download(file, ResumeInfo(server.url, "\"v1\"", total = 4), 2, 1, { _, _, _ -> }, { _, _, _ -> }); fail() }
                catch (_: TransferFailure) { }
                assertEquals("da", file.readText()); assertEquals(1, server.requests.size)
            }
        }
    }
    @Test fun parallelRangeMergesInOrder() = fixture { file ->
        Server { count, s ->
            if (count == 1) respond(s, headers = "ETag: \"v1\"\r\nAccept-Ranges: bytes\r\n")
            else respond(s, "206 Partial Content", "Content-Range: bytes 0-3/4\r\nETag: \"v1\"\r\n")
        }.use { server ->
            FileTransfer().download(file, ResumeInfo(server.url), 0, 3, { _, _, _ -> }, { _, _, _ -> })
            assertEquals("data", file.readText()); assertEquals(2, server.requests.size)
        }
    }
    @Test fun pausePreservesPrefixThenNewTransferResumes() = fixture { file ->
        var saved: ResumeInfo? = null
        Server { count, s ->
            if (count == 1) respond(s, headers = "ETag: \"v1\"\r\n", body = "data", length = 8)
            else respond(s, "206 Partial Content", "Content-Range: bytes 4-7/8\r\nETag: \"v1\"\r\n", "more")
        }.use { server ->
            val transfer = FileTransfer()
            try { transfer.download(file, ResumeInfo(server.url), 2, 1, { info, _, _ -> saved = info }, { b, _, _ -> if (b > 0) transfer.cancel() }); fail() }
            catch (_: TransferFailure) { }
            assertEquals("data", file.readText())
            FileTransfer().download(file, saved!!, 0, 1, { _, _, _ -> }, { _, _, _ -> })
            assertEquals("datamore", file.readText()); assertEquals(2, server.requests.size)
        }
    }
    @Test fun parallelMergesMultipleBatchesAndThreads() = fixture { file ->
        val chunk = "x".repeat(4 * 1024 * 1024)
        Server { count, s ->
            if (count == 1) respond(s, headers = "ETag: \"v1\"\r\nAccept-Ranges: bytes\r\n", body = "", length = chunk.length * 3)
            else {
                val range = Regex("Range: bytes=(\\d+)-(\\d+)").find(requestForTest.get().orEmpty())
                val start = range?.groupValues?.get(1)?.toLong() ?: 0
                val end = range?.groupValues?.get(2)?.toLong() ?: 0
                respond(s, "206 Partial Content", "Content-Range: bytes $start-$end/${chunk.length * 3}\r\nETag: \"v1\"\r\n", chunk)
            }
        }.use { server ->
            FileTransfer().download(file, ResumeInfo(server.url), 0, 2, { _, _, _ -> }, { _, _, _ -> })
            assertEquals(chunk.length * 3L, file.length())
            assertEquals(4, server.requests.size)
            assertTrue(file.readBytes().all { it == 'x'.code.toByte() })
        }
    }
    @Test fun lastModifiedCanResumeAndHtmlFails() = fixture { file ->
        file.writeText("da")
        Server { _, s -> respond(s, "206 Partial Content", "Content-Range: bytes 2-3/4\r\nLast-Modified: Wed, 01 Jan 2025 00:00:00 GMT\r\n", "ta") }.use { server ->
            FileTransfer().download(file, ResumeInfo(server.url, modified = "Wed, 01 Jan 2025 00:00:00 GMT", total = 4), 0, 1, { _, _, _ -> }, { _, _, _ -> })
            assertEquals("data", file.readText())
        }
        file.delete()
        Server { _, s -> respond(s, headers = "Content-Type: text/html\r\n") }.use { server ->
            try { FileTransfer().download(file, ResumeInfo(server.url), 0, 1, { _, _, _ -> }, { _, _, _ -> }); fail() }
            catch (e: TransferFailure) { assertTrue(e.message!!.contains("不是文件")) }
        }
    }
}
