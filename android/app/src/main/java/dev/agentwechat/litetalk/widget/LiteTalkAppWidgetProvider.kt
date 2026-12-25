package dev.agentwechat.litetalk.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import dev.agentwechat.litetalk.MainActivity
import dev.agentwechat.litetalk.R
import dev.agentwechat.litetalk.contacts.ContactDirectoryStore
import dev.agentwechat.litetalk.storage.MessageStore
import dev.agentwechat.litetalk.workspace.RouteStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 桌面未读消息与快捷聊天小组件：
 * 读取本地已保存账号与离线 SQLite 会话摘要（不触发网络），展示未读计数与最近 3 条会话，
 * 点击任意会话直接跳转到对应聊天窗口。
 */
class LiteTalkAppWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val pendingResult = goAsync()
        widgetScope.launch {
            try {
                val snapshot = loadSnapshot(context.applicationContext)
                appWidgetIds.forEach { widgetId ->
                    appWidgetManager.updateAppWidget(widgetId, buildRemoteViews(context, snapshot))
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, LiteTalkAppWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                onUpdate(context, manager, ids)
            }
        }
    }

    private data class WidgetRow(
        val threadId: String,
        val title: String,
        val preview: String,
        val unread: Int,
    )

    private data class WidgetSnapshot(
        val accountLabel: String,
        val totalUnread: Int,
        val rows: List<WidgetRow>,
    )

    private fun loadSnapshot(context: Context): WidgetSnapshot {
        val account = runCatching { RouteStore.accepted(context).firstOrNull()?.account }.getOrNull()
        if (account.isNullOrBlank()) {
            return WidgetSnapshot(accountLabel = "未登录", totalUnread = 0, rows = emptyList())
        }
        val names = mutableMapOf<String, String>()
        runCatching {
            ContactDirectoryStore(context, account).use { dir ->
                val snap = dir.snapshot()
                snap.rows.forEach { row ->
                    if (row.title.isNotBlank()) names[row.id] = row.title
                }
            }
        }
        val summaries = runCatching {
            MessageStore(context, account).use { store ->
                store.conversations(limit = 16)
            }
        }.getOrDefault(emptyList())

        val totalUnread = summaries.sumOf { it.unreadCount.coerceAtLeast(0) }
        val topRows = summaries.take(3).map { summary ->
            val title = names[summary.threadID]?.takeIf { it.isNotBlank() } ?: summary.threadID
            val preview = summary.latest.optString("text")
                .ifBlank { summary.latest.optString("summary") }
                .ifBlank { "[消息]" }
                .replace('\n', ' ')
                .take(48)
            WidgetRow(
                threadId = summary.threadID,
                title = title,
                preview = preview,
                unread = summary.unreadCount.coerceAtLeast(0),
            )
        }
        return WidgetSnapshot(
            accountLabel = account,
            totalUnread = totalUnread,
            rows = topRows,
        )
    }

    private fun buildRemoteViews(context: Context, snapshot: WidgetSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_litetalk_inbox)
        val badgeText = when {
            snapshot.totalUnread > 99 -> "99+ 未读"
            snapshot.totalUnread > 0 -> "${snapshot.totalUnread} 条未读"
            snapshot.rows.isEmpty() -> snapshot.accountLabel
            else -> "暂无未读"
        }
        views.setTextViewText(R.id.widget_unread_badge, badgeText)

        // Launch main app when tapping header
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val launchPending = PendingIntent.getActivity(
            context,
            100,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        views.setOnClickPendingIntent(R.id.widget_header, launchPending)

        // Manual refresh action
        val refreshIntent = Intent(context, LiteTalkAppWidgetProvider::class.java).apply {
            action = ACTION_REFRESH
        }
        val refreshPending = PendingIntent.getBroadcast(
            context,
            101,
            refreshIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        views.setOnClickPendingIntent(R.id.widget_refresh_btn, refreshPending)

        if (snapshot.rows.isEmpty()) {
            views.setViewVisibility(R.id.widget_empty_hint, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_empty_hint, View.GONE)
        }

        val rowContainers = intArrayOf(R.id.widget_row_0, R.id.widget_row_1, R.id.widget_row_2)
        val rowTitles = intArrayOf(R.id.widget_row_0_title, R.id.widget_row_1_title, R.id.widget_row_2_title)
        val rowPreviews = intArrayOf(R.id.widget_row_0_preview, R.id.widget_row_1_preview, R.id.widget_row_2_preview)
        val rowBadges = intArrayOf(R.id.widget_row_0_badge, R.id.widget_row_1_badge, R.id.widget_row_2_badge)

        for (index in 0 until 3) {
            val row = snapshot.rows.getOrNull(index)
            if (row == null) {
                views.setViewVisibility(rowContainers[index], View.GONE)
            } else {
                views.setViewVisibility(rowContainers[index], View.VISIBLE)
                views.setTextViewText(rowTitles[index], row.title)
                views.setTextViewText(rowPreviews[index], row.preview)
                if (row.unread > 0) {
                    views.setViewVisibility(rowBadges[index], View.VISIBLE)
                    views.setTextViewText(rowBadges[index], if (row.unread > 99) "99+" else row.unread.toString())
                } else {
                    views.setViewVisibility(rowBadges[index], View.GONE)
                }
                val openThreadIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(MainActivity.EXTRA_OPEN_THREAD_ID, row.threadId)
                }
                val threadPending = PendingIntent.getActivity(
                    context,
                    200 + index,
                    openThreadIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                views.setOnClickPendingIntent(rowContainers[index], threadPending)
            }
        }

        return views
    }

    companion object {
        const val ACTION_REFRESH = "dev.agentwechat.litetalk.widget.ACTION_REFRESH"
        private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun requestUpdate(context: Context) {
            runCatching {
                val intent = Intent(context, LiteTalkAppWidgetProvider::class.java).apply {
                    action = ACTION_REFRESH
                }
                context.sendBroadcast(intent)
            }
        }
    }
}
