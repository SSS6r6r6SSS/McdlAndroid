package hk.xbu.mcdl

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun CommentForm(replyTo: PublicComment?, onClose: () -> Unit, onSuccess: () -> Unit) {
    val origin = remember { SiteNodes.origin }
    // 邮箱与验证结果只在当前表单内存中使用，不进入持久状态或日志。
    var nickname by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var verify by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!busy) onClose() }, title = { Text(if (replyTo == null) "发表评论" else "回复 ${replyTo.nickname}") }, text = {
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!verify) {
                OutlinedTextField(nickname, { nickname = it.take(40) }, label = { Text("昵称（最多40字）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(email, { email = it.take(100) }, label = { Text("邮箱（不公开）") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(content, { content = it.take(2000) }, label = { Text("内容（支持 Markdown，最多2000字）") }, minLines = 4, modifier = Modifier.fillMaxWidth())
            } else if (!busy && error.isEmpty()) key(attempt) {
                Turnstile(origin, purpose = "comment") { token ->
                    if (!busy) {
                        busy = true
                        scope.launch {
                            try {
                                Api.json("api/comments", JSONObject().put("nickname", nickname.trim()).put("email", email.trim())
                                    .put("content", content.trim()).put("parentId", replyTo?.id ?: JSONObject.NULL).put("cfResponse", token), origin)
                                email = ""; content = ""
                                android.widget.Toast.makeText(context, "评论发表成功，正在刷新评论。", android.widget.Toast.LENGTH_SHORT).show()
                                onSuccess()
                            } catch (e: CancellationException) { throw e }
                            catch (e: ApiFailure) { error = e.message.orEmpty() }
                            catch (_: java.io.IOException) { error = "网络请求失败，发表结果可能不明；请先刷新评论，避免重复发表。" }
                            catch (_: Exception) { error = "评论提交失败，请重新验证；若结果不明，请先刷新评论，避免重复发表。" }
                            finally { busy = false }
                        }
                    }
                }
            }
            if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("正在提交评论…") }
            if (error.isNotBlank()) {
                Text(error, color = MaterialTheme.colorScheme.error)
                if (verify) TextButton(onClick = { error = ""; attempt++; verify = false }) { Text("返回表单后重新验证") }
            }
        }
    }, confirmButton = {
        if (!verify) TextButton(onClick = {
            error = when {
                nickname.trim().isEmpty() || content.trim().isEmpty() -> "请填写昵称和内容。"
                !email.trim().matches(Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) -> "请填写有效邮箱。"
                else -> ""
            }
            if (error.isEmpty()) verify = true
        }) { Text("验证并发布") }
    }, dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("取消") } })
}
