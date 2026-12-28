package com.jaydocoder.plateview.feature.admin

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.jaydocoder.plateview.data.network.AppErrorMapper
import com.jaydocoder.plateview.domain.admin.PassageCandidate
import com.jaydocoder.plateview.domain.admin.PassageCandidatePage
import com.jaydocoder.plateview.domain.admin.WechatSyncSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal typealias LoadPassageCandidates = suspend (String, String, Int) -> PassageCandidatePage

@Composable
internal fun PassageSenderPicker(
    sources: List<WechatSyncSource>, existing: Set<String>, load: LoadPassageCandidates,
    onAdd: (List<PassageCandidate>) -> Unit, onDismiss: () -> Unit,
) {
    var source by remember { mutableStateOf(sources.singleOrNull()?.sourceKey) }
    var menu by remember { mutableStateOf(false) }
    var query by remember(source) { mutableStateOf("") }
    val selected = remember(source) { mutableStateMapOf<String, PassageCandidate>() }
    val loader by rememberUpdatedState(load)
    AlertDialog(onDismissRequest = onDismiss, title = { Text("从群里添加放行者") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("从已采集的群发言人中选择。添加后对所有已接入群生效。")
            Box {
                OutlinedButton(onClick = { menu = true }, enabled = sources.isNotEmpty()) { Text(sources.firstOrNull { it.sourceKey == source }?.displayName ?: if (sources.isEmpty()) "暂无已接入群" else "选择微信群") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    sources.forEach { item -> DropdownMenuItem(text = { Text(item.displayName) }, onClick = { source = item.sourceKey; menu = false }) }
                }
            }
            val group = source
            if (group != null) {
                OutlinedTextField(value = query, onValueChange = { query = it.take(100) }, label = { Text("搜索昵称或微信账号") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                key(group, query.trim()) {
                    var offset by remember { mutableIntStateOf(0) }
                    var retry by remember { mutableIntStateOf(0) }
                    var rows by remember { mutableStateOf(emptyList<PassageCandidate>()) }
                    var more by remember { mutableStateOf(false) }
                    var loading by remember { mutableStateOf(true) }
                    var error by remember { mutableStateOf<String?>(null) }
                    var nextOffset by remember { mutableIntStateOf(0) }
                    LaunchedEffect(offset, retry) {
                        loading = true; error = null
                        try {
                            if (offset == 0 && query.isNotBlank()) delay(250)
                            val page = loader(group, query.trim(), offset)
                            rows = (rows + page.items).distinctBy { it.senderUsername }
                            nextOffset = offset + page.items.size
                            more = page.hasMore && page.items.isNotEmpty()
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = AppErrorMapper.map("读取群发言人", e).message }
                        finally { loading = false }
                    }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                        items(rows, key = { it.senderUsername }) { person ->
                            val added = person.senderUsername in existing
                            val checked = added || person.senderUsername in selected
                            Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !added, role = Role.Checkbox) { value ->
                                if (value) selected[person.senderUsername] = person else selected.remove(person.senderUsername)
                            }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = checked, onCheckedChange = null, enabled = !added)
                                Column(Modifier.padding(start = 8.dp)) {
                                    Text(person.displayName + if (added) "（已添加）" else "")
                                    Text(person.senderUsername, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        item {
                            when {
                                loading -> Text("正在读取发言人…")
                                error != null -> Column { Text(error.orEmpty()); TextButton(onClick = { retry++ }) { Text("重试") } }
                                rows.isEmpty() -> Text(if (query.isBlank()) "该群暂无已采集的发言人" else "没有匹配的发言人")
                                more -> TextButton(onClick = { offset = nextOffset }) { Text("加载更多") }
                            }
                        }
                    }
                }
            }
        }
    }, confirmButton = {
        val pending = selected.values.filterNot { it.senderUsername in existing }
        Button(enabled = pending.isNotEmpty(), onClick = { onAdd(pending) }) { Text("添加（${pending.size}）") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
