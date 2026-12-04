package hk.xbu.mcdl

import org.junit.Assert.*
import org.junit.Test

class SiteNodesTest {
    @Test fun strictOrigins() {
        listOf("http://node.test", "https://u:p@node.test", "https://node.test/?q=1", "https://node.test/#x",
            "https://node.test/api", "https://node.test:8443", "https://node.test\\evil", "https://node.test\n").forEach {
            assertNull(it, nodeOrigin(it))
        }
        assertEquals("https://node.test/", nodeOrigin("https://NODE.test:443/"))
    }
    @Test fun onlyMainAndTrustedListWithPlainNames() {
        assertEquals(listOf(SiteNode("主站（默认） -天翼云盘节点", MAIN_ORIGIN)), parseNodes(""))
        val nodes = parseNodes("**中国香港** [节点](https://node.test)|https://node.test\n重复|https://node.test/\n非法|http://bad.test\n主站|$MAIN_ORIGIN")
        assertEquals(2, nodes.size)
        assertEquals("中国香港 节点", nodes[1].name)
        assertFalse(nodes.any { it.origin.contains("xbwf") })
    }
    @Test fun failedProbeOrSaveNeverChangesSelection() {
        val nodes = parseNodes("节点|https://node.test/")
        val selection = NodeSelection(MAIN_ORIGIN)
        var saved = false
        try { selection.select(nodes[1].origin, nodes, { error("离线") }, { saved = true }); fail() } catch (_: IllegalStateException) { }
        assertFalse(saved); assertEquals(MAIN_ORIGIN, selection.current)
        try { selection.select(nodes[1].origin, nodes, {}, { error("保存失败") }); fail() } catch (_: IllegalStateException) { }
        assertEquals(MAIN_ORIGIN, selection.current)
        selection.select(nodes[1].origin, nodes, {}, { saved = true })
        assertTrue(saved); assertEquals(nodes[1].origin, selection.current)
        try { selection.select("https://untrusted.test/", nodes, {}, {}); fail() } catch (_: IllegalArgumentException) { }
        assertEquals(nodes[1].origin, selection.current)
    }
    @Test fun downloadHeaderSnapshotDoesNotTrackSelection() {
        var selected = "https://node.test/"
        val snapshot = downloadHeaders(selected)
        selected = MAIN_ORIGIN
        assertEquals("https://node.test/", snapshot["Referer"])
        assertEquals(MAIN_ORIGIN, selected)
        assertEquals("https://node.test/", fileRequest("https://file.test/a.apk", origin = snapshot.getValue("Referer")).header("Referer"))
    }
}
