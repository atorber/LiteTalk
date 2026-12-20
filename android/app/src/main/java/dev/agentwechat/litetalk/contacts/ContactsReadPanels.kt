package dev.agentwechat.litetalk.contacts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import dev.agentwechat.litetalk.i18n.tr

/** Labels are read from Rust; counts cover only profiles whose labelIds have been fetched. */
@Composable
internal fun ContactLabelsBrowser(model: ContactsModel, modifier: Modifier = Modifier, onSelect: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<Long?>(null) }
    var query by remember { mutableStateOf("") }
    var limit by remember(selected, query) { mutableStateOf(100) }
    LaunchedEffect(Unit) { model.loadCachedLabels(); model.readLabels() }
    val pending = model.missingLabelPeers()
    val colors = PyTheme.colors
    val type = PyTheme.type
    val labelId = selected
    LazyColumn(modifier = modifier, contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                model.labelsCachedAt?.let {
                    Text(tr("本机标签缓存 · {0}", DateFormat.getDateTimeInstance().format(Date(it))), style = type.footnote, color = colors.secondaryText)
                }
                Text(
                    tr("标签成员仅统计已读到的归属，尚有 {0} 位普通联系人未读取标签资料。", pending.size),
                    style = type.footnote,
                    color = colors.secondaryText,
                )
                model.notice?.let { Text(it, style = type.footnote, color = colors.destructive) }
                if (model.loading) CircularProgressIndicator(Modifier.padding(vertical = 4.dp).size(24.dp))
            }
        }
        item {
            PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                ContactActionRow(
                    title = tr("刷新标签"),
                    onClick = { scope.launch { model.readLabels() } },
                    enabled = !model.loading,
                    icon = PyIcons.refresh,
                )
                if (pending.isNotEmpty()) {
                    PyRowDivider()
                    ContactActionRow(
                        title = tr("补全一批标签归属（最多12人）"),
                        onClick = { scope.launch { model.readNames(pending) } },
                        enabled = !model.loading,
                        icon = PyIcons.add,
                    )
                }
                if (labelId != null) {
                    PyRowDivider()
                    ContactActionRow(
                        title = tr("返回所有标签"),
                        onClick = { selected = null; query = "" },
                        icon = PyIcons.back,
                    )
                }
            }
        }
        item {
            PySearchField(
                value = query,
                onValueChange = { if (it.length <= 512) query = it },
                placeholder = tr("搜索标签或成员"),
                modifier = Modifier.padding(horizontal = PyDim.pagePadding),
            )
        }
        if (labelId == null) {
            val matches = model.labels.filter { it.name.contains(query, ignoreCase = true) }
            if (matches.isEmpty() && !model.loading) item {
                PyEmptyState(icon = PyIcons.contacts, title = tr("没有已读取的匹配标签"))
            }
            val shown = matches.take(limit)
            itemsIndexed(shown, key = { _, label -> label.id }) { index, label ->
                ContactCardRow(
                    id = label.id.toString(),
                    title = label.name,
                    subtitle = tr("已读 {0} 人", model.membersOfLabel(label.id).size),
                    isFirst = index == 0,
                    isLast = index == shown.lastIndex,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    onClick = { selected = label.id; query = "" },
                )
            }
            if (matches.size > limit) item {
                PySecondaryButton(
                    text = tr("显示更多标签"),
                    onClick = { limit += 100 },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                )
            }
        } else {
            val members = model.membersOfLabel(labelId).filter { it.matches(query) }
            if (members.isEmpty()) item {
                PyEmptyState(icon = PyIcons.search, title = tr("暂无已读取的匹配成员，可继续补全标签归属。"))
            }
            val shown = members.take(limit)
            itemsIndexed(shown, key = { _, member -> member.id }) { index, member ->
                ContactCardRow(
                    id = member.id,
                    title = member.title,
                    subtitle = member.id,
                    isFirst = index == 0,
                    isLast = index == shown.lastIndex,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    onClick = { onSelect(member.id) },
                )
            }
            if (members.size > limit) item {
                PySecondaryButton(
                    text = tr("显示更多成员"),
                    onClick = { limit += 100 },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                )
            }
        }
    }
}

/** Embedded in the detail LazyColumn: bounded rows avoid nesting vertically scrolling lists. */
@Composable
internal fun ContactRosterBrowser(model: ContactsModel, room: String) {
    var roster by remember(room) { mutableStateOf<ContactRoster?>(null) }
    var loading by remember(room) { mutableStateOf(false) }
    var error by remember(room) { mutableStateOf<String?>(null) }
    var query by remember(room) { mutableStateOf("") }
    var limit by remember(room, query) { mutableStateOf(50) }
    var cachedAt by remember(room) { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(room) {
        try { model.cachedRoster(room)?.let { roster = it.roster; cachedAt = it.updatedAt } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = tr("本机群成员缓存无效，请联网刷新。") }
    }
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PySectionHeader(tr("群成员"))
        cachedAt?.let { Text(tr("本机群成员缓存 · {0}", DateFormat.getDateTimeInstance().format(Date(it))), style = type.footnote, color = colors.secondaryText) }
        PyGroupedCard {
            ContactActionRow(
                title = if (loading) tr("正在读取群成员…") else tr("读取／刷新群成员"),
                onClick = {
                    scope.launch {
                        loading = true; error = null
                        try {
                            val fresh = model.roster(room)
                            require(roster == null || fresh.version >= roster!!.version) { tr("群成员版本回退，已保留原资料") }
                            roster = fresh
                            cachedAt = System.currentTimeMillis()
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.message ?: tr("群成员读取失败") }
                        finally { loading = false }
                    }
                },
                enabled = !loading,
                icon = PyIcons.refresh,
            )
        }
        error?.let { Text(it, style = type.footnote, color = colors.destructive) }
        roster?.let { data ->
            Text(
                tr("{0} · {1} 人 · 版本 {2}", if (data.complete) "本次名单完整" else "本次名单不完整", data.members.size, data.version),
                style = type.footnote,
                color = colors.secondaryText,
            )
            PySearchField(
                value = query,
                onValueChange = { if (it.length <= 512) query = it },
                placeholder = tr("搜索群内名称、昵称或账号"),
            )
            val matches = data.members.filter { member ->
                query.trim().split(Regex("\\s+")).all { term -> listOfNotNull(member.id, member.displayName, member.nickname).any { it.contains(term, true) } }
            }
            if (matches.isEmpty()) {
                PyEmptyState(icon = PyIcons.search, title = tr("没有匹配成员"))
            } else {
                val shown = matches.take(limit)
                PyGroupedCard {
                    shown.forEachIndexed { index, member ->
                        val role = when (member.role) { "owner" -> tr(" · 群主"); "admin" -> tr(" · 管理员"); else -> "" }
                        ContactRosterRow(
                            title = "${member.displayName}$role",
                            subtitle = "${member.id}${member.nickname?.let { " · $it" } ?: ""}",
                        )
                        if (index != shown.lastIndex) PyRowDivider()
                    }
                }
                if (matches.size > limit) {
                    PySecondaryButton(
                        text = tr("显示更多成员"),
                        onClick = { limit += 50 },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/** 群成员行（卡片内非懒加载，最多 [ContactRosterBrowser] 的 limit 条）。 */
@Composable
private fun ContactRosterRow(title: String, subtitle: String) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(title, style = type.body, color = colors.primaryText)
        Text(subtitle, style = type.footnote, color = colors.secondaryText)
    }
}
