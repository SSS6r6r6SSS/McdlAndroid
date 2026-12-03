package hk.xbu.mcdl

import android.content.Context
import org.json.JSONObject

internal data class DownloadSettings(val multi: Boolean = false, val threads: Int = 3,
    val concurrent: Int = 2, val retries: Int = 2, val tree: String = "") {
    companion object {
        fun fromTask(row: JSONObject, fallback: DownloadSettings): DownloadSettings = fallback.copy(
            retries = row.optInt("retryLimit", fallback.retries).coerceIn(0, 10),
            multi = row.optBoolean("multi", fallback.multi),
            threads = row.optInt("threads", fallback.threads).coerceIn(1, 8),
            tree = row.optString("tree", fallback.tree))
        fun load(c: Context): DownloadSettings = c.getSharedPreferences("download_settings", Context.MODE_PRIVATE).let {
            DownloadSettings(it.getBoolean("multi", false), it.getInt("threads", 3).coerceIn(1, 8),
                it.getInt("concurrent", 2).coerceIn(1, 5), it.getInt("retries", 2).coerceIn(0, 10), it.getString("tree", "").orEmpty())
        }
    }
    fun saveTask(row: JSONObject): JSONObject = row.put("retryLimit", retries).put("multi", multi)
        .put("threads", threads).put("tree", tree)
    fun save(c: Context) {
        check(c.getSharedPreferences("download_settings", Context.MODE_PRIVATE).edit().putBoolean("multi", multi)
            .putInt("threads", threads).putInt("concurrent", concurrent).putInt("retries", retries).putString("tree", tree).commit())
    }
}
