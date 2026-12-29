package com.github.wekite.features.items.chat

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.os.postDelayed
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.github.wekite.features.api.core.WeDatabaseApi
import com.github.wekite.features.api.ui.WeChatMessageViewApi
import com.github.wekite.features.api.core.WeMessageApi
import com.github.wekite.features.api.core.WeXmlParserApi
import com.github.wekite.features.api.core.models.MessageInfo
import com.github.wekite.features.api.core.models.MessageType
import com.github.wekite.features.core.ClickableFeature
import com.github.wekite.features.core.Feature
import com.github.wekite.preferences.WePrefs.Companion.prefOption
import com.github.wekite.ui.content.AlertDialogContent
import com.github.wekite.ui.content.Button
import com.github.wekite.ui.content.DefaultColumn
import com.github.wekite.ui.content.TextButton
import com.github.wekite.ui.content.dialogSwitchColors
import com.github.wekite.ui.content.dialogListItemColors
import com.github.wekite.ui.utils.showComposeDialog
import com.github.wekite.ui.utils.toBitmap
import com.github.wekite.utils.HostInfo
import com.github.wekite.utils.HookParam
import com.github.wekite.utils.WeLogger
import com.github.wekite.utils.formatEpoch
import java.util.Collections
import java.util.WeakHashMap
import com.github.wekite.utils.android.getTopMostActivity
import java.util.concurrent.atomic.AtomicInteger

@Feature(name = "防撤回", categories = ["聊天"], description = "阻止撤回消息")
object AntiMessageRecall : ClickableFeature(), WeXmlParserApi.IAfterParseListener,
    WeChatMessageViewApi.ICreateViewListener {

    private const val TAG = "AntiMessageRecall"

    private var showRecallReminder by prefOption("recall_toast", true)
    /** WeKit 原版样式：在被撤回消息下方插入一条系统提示行。 */
    private var insertSystemNotice by prefOption("recall_system_notice", true)
    /** RT 胶囊样式：保留原消息气泡并挂「已撤回」徽标。 */
    private var showRecallBadge by prefOption("recall_badge", true)
    private var pattern by prefOption("recall_pattern", $$"↑ 「$sender」尝试撤回上一条消息（已阻止）↑")
    private var timeFormat by prefOption("recall_time_format", "yyyy/MM/dd HH:mm:ss")

    private val NAME_REGEX = Regex("([\"「])(.*?)([」\"])")

    /** 持久化标记上限：避免无限增长；旧的先淘汰。 */
    private const val MARK_LIMIT = 2000
    /** 持久化键：`recall_marks` 保存 "talker\u0001msgId" 列表，顺序即插入顺序。 */
    private const val MARKS_KEY = "recall_marks"
    private var persistedMarks by prefOption(MARKS_KEY, LinkedHashSet<String>())

    override fun onEnable() {
        WeXmlParserApi.addListener(this)
        RecallMarks.restore(persistedMarks)
        syncBadgeListener()
    }

    override fun onDisable() {
        WeXmlParserApi.removeListener(this)
        WeChatMessageViewApi.removeListener(RecallMarks)
    }

    /** 徽标监听随开关动态挂载，开关变化不需要重启微信。 */
    private fun syncBadgeListener() {
        if (showRecallBadge) {
            WeChatMessageViewApi.addListener(RecallMarks)
        } else {
            WeChatMessageViewApi.removeListener(RecallMarks)
            RecallMarks.removeAllBadges()
        }
    }

    override fun onCreateView(param: HookParam, view: View) {
        RecallMarks.onCreateView(param, view)
    }

    private const val TYPE_KEY = $$".sysmsg.$type"

    override fun onParse(param: HookParam, result: MutableMap<String, Any?>) {
        val args = param.args
        val xmlContent = args[0] as? String ?: ""
        val rootTag = args[1] as? String ?: ""

        if (rootTag != "sysmsg" || !xmlContent.contains("revokemsg")) {
            return
        }

        if (result[TYPE_KEY] == "revokemsg") {
            val cursor = WeDatabaseApi.rawQuery(
                "SELECT type,content,talker,createTime,lvbuffer,msgId,msgSvrId,isSend FROM message WHERE msgSvrId = ?",
                arrayOf(result[".sysmsg.revokemsg.newmsgid"] as? String? ?: return)
            )

            cursor.use { cursor ->
                if (cursor.moveToFirst()) {
                    val msgId = cursor.getLong(cursor.getColumnIndexOrThrow("msgId"))
                    val msgInfo = MessageInfo(WeMessageApi.convertMsgInfoInstanceFromCursor(cursor))
                    val talker = msgInfo.talker
                    val createTime = msgInfo.createTime

                    if (msgInfo.isSelfSender) {
                        WeLogger.i(TAG, "sender is self; outgoing recall interception is disabled")
                        return
                    }

                    val markKey = RecallMarks.makeKey(talker, msgId)
                    RecallMarks.mark(markKey)
                    persistedMarks = persistedMarks.toCollection(LinkedHashSet()).apply {
                        remove(markKey)
                        add(markKey)
                        while (size > MARK_LIMIT) iterator().remove()
                    }
                    result[TYPE_KEY] = null

                    val replaceMsg = result[".sysmsg.revokemsg.replacemsg"] as? String
                    val match = replaceMsg?.let { NAME_REGEX.find(it) }
                    val senderName = match?.groupValues?.get(2) ?: "对方"

                    // 撤回提醒与样式开关相互独立：只开 RT 徽标时同样弹出。
                    if (showRecallReminder) {
                        RecallReminder.show(
                            reminderText(senderName, msgInfo),
                            talker,
                            senderName,
                        )
                    }

                    if (!insertSystemNotice) {
                        WeLogger.i(TAG, "blocked message revoke")
                        return
                    }

                    val interceptNotice = pattern
                        .replace($$"$sender", senderName)
                        .replace($$"$sendTime", formatEpoch(createTime, timeFormat))
                        .replace($$"$recallTime", formatEpoch(System.currentTimeMillis(), timeFormat))
                        .replace($$"$content", msgInfo.humanReadableRepr)

                    WeMessageApi.createSimpleMsgInfoAndInsert(
                        MessageType.SYSTEM.code,
                        talker,
                        interceptNotice,
                        createTime + 1,
                        afterMsgId = msgId
                    )

                    WeLogger.i(TAG, "blocked message revoke")
                }
            }
        }
    }

    /** 弹出提醒用的文案：与系统提示行共用同一套占位符格式。 */
    private fun reminderText(senderName: String, msgInfo: MessageInfo): String =
        pattern
            .replace($$"$sender", senderName)
            .replace($$"$sendTime", formatEpoch(msgInfo.createTime, timeFormat))
            .replace($$"$recallTime", formatEpoch(System.currentTimeMillis(), timeFormat))
            .replace($$"$content", msgInfo.humanReadableRepr)

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var showRecallReminderInput by remember { mutableStateOf(showRecallReminder) }
            var insertSystemNoticeInput by remember { mutableStateOf(insertSystemNotice) }
            var showRecallBadgeInput by remember { mutableStateOf(showRecallBadge) }
            var patternInput by remember { mutableStateOf(pattern) }
            var timeFormatInput by remember { mutableStateOf(timeFormat) }
            AlertDialogContent(
                title = { Text("防撤回") },
                text = {
                    DefaultColumn {
                        ListItem(
                            colors = dialogListItemColors(),
                            modifier = Modifier.clickable { insertSystemNoticeInput = !insertSystemNoticeInput },
                            trailingContent = {
                                Switch(checked = insertSystemNoticeInput, onCheckedChange = null, colors = dialogSwitchColors())
                            },
                            supportingContent = { Text("WeKit 原版样式：在被撤回消息下方插入一条提示行") },
                            headlineContent = { Text("系统提示行") },
                        )

                        ListItem(
                            colors = dialogListItemColors(),
                            modifier = Modifier.clickable { showRecallBadgeInput = !showRecallBadgeInput },
                            trailingContent = {
                                Switch(checked = showRecallBadgeInput, onCheckedChange = null, colors = dialogSwitchColors())
                            },
                            supportingContent = { Text("RT 胶囊样式：保留原消息气泡并挂「已撤回」徽标") },
                            headlineContent = { Text("已撤回徽标") },
                        )

                        ListItem(
                            colors = dialogListItemColors(),
                            modifier = Modifier.clickable { showRecallReminderInput = !showRecallReminderInput },
                            trailingContent = {
                                Switch(checked = showRecallReminderInput, onCheckedChange = null, colors = dialogSwitchColors())
                            },
                            supportingContent = { Text("前台弹出提醒卡片；后台或锁屏时使用系统通知") },
                            headlineContent = { Text("撤回提醒") },
                        )

                        TextField(
                            label = { Text("提示格式") },
                            supportingText = { Text($$"可使用占位符 $sender, $sendTime, $recallTime, $content") },
                            value = patternInput,
                            onValueChange = { patternInput = it },
                            modifier = Modifier.fillMaxWidth()
                        )

                        TextField(
                            value = timeFormatInput,
                            onValueChange = { timeFormatInput = it },
                            label = { Text("时间格式") },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                dismissButton = { TextButton(onDismiss) { Text("取消") } },
                confirmButton = {
                    Button({
                        showRecallReminder = showRecallReminderInput
                        insertSystemNotice = insertSystemNoticeInput
                        showRecallBadge = showRecallBadgeInput
                        syncBadgeListener()
                        pattern = patternInput
                        timeFormat = timeFormatInput
                        onDismiss()
                    }) { Text("确定") }
                })
        }
    }
}

/** RT-style: keep the recalled bubble and attach the “已撤回” pill. */
private object RecallMarks : WeChatMessageViewApi.ICreateViewListener {
    private const val TAG = "RecallMarks"
    private val marks = Collections.synchronizedSet(LinkedHashSet<String>())

    fun makeKey(talker: String, msgId: Long): String = "$talker\u0001$msgId"

    /** 从持久化记录恢复（模块重新加载 / 微信重启后）。 */
    fun restore(saved: Set<String>) {
        marks.clear()
        marks.addAll(saved)
        WeLogger.i(TAG, "restored ${saved.size} persisted recall marks")
    }
    private val rows = Collections.synchronizedMap(WeakHashMap<View, String>())
    private val badges = Collections.synchronizedMap(WeakHashMap<View, View>())
    private val positionWatchers = Collections.synchronizedMap(
        WeakHashMap<View, ViewTreeObserver.OnPreDrawListener>()
    )
    private val mainHandler = Handler(Looper.getMainLooper())

    fun mark(key: String) {
        marks.add(key)
        val snapshot = synchronized(rows) { rows.entries.toList() }
        for ((row, rowKey) in snapshot) {
            if (rowKey == key) mainHandler.post { attach(row, key) }
        }
    }

    override fun onCreateView(param: HookParam, view: View) {
        val msgInfo = try {
            WeChatMessageViewApi.getMsgInfoFromParam(param)
        } catch (_: Exception) {
            return
        }
        if (msgInfo.id <= 0) return
        val key = RecallMarks.makeKey(msgInfo.talker, msgInfo.id)
        rows[view] = key
        if (msgInfo.typeCode == MessageType.VOICE.code) {
            WeLogger.i(TAG, "voice row msgId=${msgInfo.id} view=${view.javaClass.name} group=${view is ViewGroup}")
        }
        if (marks.contains(key)) {
            mainHandler.post { attach(view, key) }
        } else {
            removeBadge(view)
        }
    }

    private fun removeBadge(row: View) {
        positionWatchers.remove(row)?.let { listener ->
            val observer = row.viewTreeObserver
            if (observer.isAlive) observer.removeOnPreDrawListener(listener)
        }
        badges.remove(row)?.let { badge ->
            (badge.parent as? ViewGroup)?.removeView(badge)
        }
    }

    fun removeAllBadges() {
        val snapshot = synchronized(badges) { badges.keys.toList() }
        for (row in snapshot) {
            mainHandler.post { removeBadge(row) }
        }
    }

    private fun attach(row: View, key: String) {
        val group = row as? ViewGroup ?: return
        if (rows[row] != key) return
        if (badges[row]?.parent != null) return
        removeBadge(row)
        val badge = makeBadge(row)
        val density = row.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val params = when (group) {
            is RelativeLayout -> RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_TOP)
                addRule(RelativeLayout.ALIGN_PARENT_LEFT)
            }
            is FrameLayout -> FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.LEFT,
            )
            else -> {
                WeLogger.w(TAG, "unsupported message row container ${group.javaClass.name}")
                return
            }
        }
        badge.visibility = View.INVISIBLE
        try {
            group.addView(badge, params)
            badges[row] = badge
        } catch (e: Throwable) {
            WeLogger.e(TAG, "add anchored recall badge failed", e)
            return
        }

        // Bind happens before image loading/layout settles. Recompute the badge
        // anchor on every pre-draw so recycled rows and async image-size changes
        // cannot leave it at a stale (or row-corner fallback) coordinate.
        val watcher = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (rows[row] != key || badges[row] !== badge || badge.parent !== group) {
                    positionWatchers.remove(row)
                    row.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
                    return true
                }
                val bubble = findBubble(group)
                if (bubble == null || bubble.width <= 0 || bubble.height <= 0 || row.width <= 0) {
                    badge.visibility = View.INVISIBLE
                    return true
                }
                val bpos = IntArray(2).also { bubble.getLocationOnScreen(it) }
                val rpos = IntArray(2).also { row.getLocationOnScreen(it) }
                val x = bpos[0] - rpos[0] + bubble.width + dp(6)
                val y = bpos[1] - rpos[1] + ((bubble.height - dp(22)) / 2).coerceAtLeast(0)
                when (val lp = badge.layoutParams) {
                    is RelativeLayout.LayoutParams -> {
                        lp.leftMargin = x
                        lp.topMargin = y
                        badge.layoutParams = lp
                    }
                    is FrameLayout.LayoutParams -> {
                        lp.leftMargin = x
                        lp.topMargin = y
                        badge.layoutParams = lp
                    }
                }
                badge.visibility = View.VISIBLE
                return true
            }
        }
        positionWatchers[row] = watcher
        row.viewTreeObserver.addOnPreDrawListener(watcher)
    }

    private fun makeBadge(row: View): TextView {
        val density = row.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        return TextView(row.context).apply {
            text = "已撤回"
            textSize = 11f
            setTextColor(0xFFB27A22.toInt())
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(0xFFFFF5DC.toInt())
                setStroke(dp(1), 0xFFE1AE5C.toInt())
            }
        }
    }

    private fun findBubble(row: ViewGroup): View? {
        fun find(view: View, depth: Int): View? {
            if (depth > 24 || view.visibility != View.VISIBLE) return null
            if (view.javaClass.name.endsWith(".MMNeat7extView")) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    find(view.getChildAt(i), depth + 1)?.let { return it }
                }
            }
            return null
        }
        // Text bubbles have MMNeat7extView, but image/video bubbles do not.
        // Fall back to the largest visible image in this message row; the tiny
        // avatar is intentionally excluded by the size floor.
        find(row, 0)?.let { return it }
        val density = row.resources.displayMetrics.density
        val minSide = (40 * density).toInt()
        val minArea = (56 * density) * (56 * density)
        var best: ImageView? = null
        var bestArea = minArea
        fun findImage(view: View, depth: Int) {
            if (depth > 24 || view.visibility != View.VISIBLE) return
            if (view is ImageView) {
                val width = maxOf(view.width, view.measuredWidth)
                val height = maxOf(view.height, view.measuredHeight)
                val area = width.toFloat() * height.toFloat()
                if (width >= minSide && height >= minSide && area > bestArea) {
                    best = view
                    bestArea = area
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) findImage(view.getChildAt(i), depth + 1)
            }
        }
        findImage(row, 0)
        best?.let { return it }

        // Voice bubbles have no MMNeat7extView and no large ImageView:
        // WeChat builds them as a RelativeLayout holding an AnimImageView
        // (voice icon, a TextView subclass) plus the duration text.
        // Walk up from the icon to the nearest container big enough to be the bubble.
        var voiceIcon: View? = null
        fun findVoiceIcon(view: View, depth: Int) {
            if (voiceIcon != null || depth > 24) return
            if (view.javaClass.name.contains("AnimImageView")) {
                voiceIcon = view
                return
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) findVoiceIcon(view.getChildAt(i), depth + 1)
            }
        }
        findVoiceIcon(row, 0)
        var parent = voiceIcon?.parent as? ViewGroup
        val minVoiceWidth = (40 * density).toInt()
        val minVoiceHeight = (24 * density).toInt()
        while (parent != null && parent !== row) {
            val width = maxOf(parent.width, parent.measuredWidth)
            val height = maxOf(parent.height, parent.measuredHeight)
            if (parent.visibility == View.VISIBLE &&
                width >= minVoiceWidth && height >= minVoiceHeight) return parent
            parent = parent.parent as? ViewGroup
        }

        // Some WeChat renderers draw the voice bubble without an AnimImageView
        // (received voice uses a FrameLayout with a plain ImageView icon).
        // Pick the smallest visible container that holds both an icon image
        // and a text (the duration), which is the bubble, not the row wrapper.
        var bestIconTextGroup: ViewGroup? = null
        var bestIconTextArea = Int.MAX_VALUE
        fun hasIconAndText(root: View, depth: Int): Boolean {
            var hasIcon = false
            var hasText = false
            fun walk(view: View, d: Int) {
                if (d > 24 || view.visibility != View.VISIBLE) return
                if (view is ImageView) hasIcon = true
                if (view.javaClass.name.contains("AnimImageView")) hasIcon = true
                if (view is TextView) hasText = true
                if (view is ViewGroup) {
                    for (i in 0 until view.childCount) walk(view.getChildAt(i), d + 1)
                }
            }
            walk(root, depth)
            return hasIcon && hasText
        }
        fun findIconTextGroup(view: View, depth: Int) {
            if (depth > 24 || view.visibility != View.VISIBLE) return
            if (view is ViewGroup && view !== row) {
                val width = maxOf(view.width, view.measuredWidth)
                val height = maxOf(view.height, view.measuredHeight)
                if (width >= minVoiceWidth && height >= minVoiceHeight &&
                    hasIconAndText(view, depth + 1)) {
                    val area = width * height
                    if (area < bestIconTextArea) {
                        bestIconTextGroup = view
                        bestIconTextArea = area
                    }
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) findIconTextGroup(view.getChildAt(i), depth + 1)
            }
        }
        findIconTextGroup(row, 0)
        bestIconTextGroup?.let { return it }

        // Last resort: the smallest visible backgrounded container in the row.
        var bestGroup: ViewGroup? = null
        var bestGroupArea = Int.MAX_VALUE
        fun findBubbleGroup(view: View, depth: Int) {
            if (depth > 24 || view.visibility != View.VISIBLE) return
            if (view is ViewGroup && view !== row && view.background != null) {
                val width = maxOf(view.width, view.measuredWidth)
                val height = maxOf(view.height, view.measuredHeight)
                if (width >= minVoiceWidth && height >= minVoiceHeight) {
                    val area = width * height
                    if (area < bestGroupArea) {
                        bestGroup = view
                        bestGroupArea = area
                    }
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) findBubbleGroup(view.getChildAt(i), depth + 1)
            }
        }
        findBubbleGroup(row, 0)
        bestGroup?.let { return it }
        return null
    }
}

/** RT-style transient in-chat reminder with system-notification fallback. */
private object RecallReminder {
    private const val TAG = "RecallReminder"
    // v4: use a fresh high-importance channel so existing installs do not keep
    // the old DEFAULT channel's quiet heads-up policy after the notification
    // layout was changed to match the reference screenshot.
    private const val CHANNEL_ID = "rtwechat_recall_v2"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val notificationIds = AtomicInteger(0x5254)

    fun show(message: String, talker: String, senderName: String) {
        mainHandler.post {
            val activity = getTopMostActivity()
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                if (showInChat(activity, message)) return@post
            }
            showNotification(talker, senderName)
        }
    }

    private fun showInChat(activity: Activity, message: String): Boolean {
        return try {
            val host = activity.window.decorView as? ViewGroup ?: return false
            val density = activity.resources.displayMetrics.density
            fun dp(value: Int) = (value * density + 0.5f).toInt()

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(0xF5F7FA.toInt())
                    setStroke(dp(1), 0xE0E6EE.toInt())
                }
                isClickable = true
            }

            val titleView = TextView(activity).apply {
                text = "撤回提醒"
                textSize = 12f
                setTextColor(0xFF1F6FEB.toInt())
                includeFontPadding = false
                setLineSpacing(dp(1).toFloat(), 1f)
            }
            card.addView(titleView)

            val bodyView = TextView(activity).apply {
                text = message
                textSize = 15f
                setTextColor(0xFF2B2F36.toInt())
                includeFontPadding = false
                setLineSpacing(dp(2).toFloat(), 1f)
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(bodyView)

            val params = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
                topMargin = dp(56)
            }
            host.addView(card, params)
            card.animate().alpha(1f).translationY(0f).setDuration(220).start()
            mainHandler.postDelayed({
                if (card.parent === host) {
                    card.animate().alpha(0f).translationY(-dp(12).toFloat()).setDuration(180)
                        .withEndAction { (card.parent as? ViewGroup)?.removeView(card) }
                        .start()
                }
            }, 4_000)
            true
        } catch (e: Throwable) {
            WeLogger.e(TAG, "failed to display in-chat recall reminder", e)
            false
        }
    }

    private fun showNotification(talker: String, senderName: String) {
        try {
            val context = HostInfo.application
            val manager = NotificationManagerCompat.from(context)
            if (!manager.areNotificationsEnabled()) {
                WeLogger.i(TAG, "notifications are disabled; in-chat reminder was unavailable")
                return
            }
            manager.createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setName("撤回提醒")
                    .setDescription("消息撤回及拦截结果")
                    .build()
            )

            // ChattingUI accepts the same Chat_User extra as微信自身的通知。
            // Keeping this as an explicit activity PendingIntent also works when
            // 微信的 LauncherUI is not currently alive.
            val openChatIntent = Intent().apply {
                component = ComponentName(
                    context.packageName,
                    "com.tencent.mm.ui.chatting.ChattingUI",
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("Chat_User", talker)
                putExtra("finish_direct", true)
            }
            val openChat = PendingIntent.getActivity(
                context,
                talker.hashCode(),
                openChatIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val displayName = senderName.trim().ifEmpty { "对方" }
            val notificationText = "\"$displayName\"撤回了一条消息（已拦截）"
            val appIcon = HostInfo.appInfo.icon.takeIf { it != 0 }
            val largeIcon = runCatching {
                val size = (48 * context.resources.displayMetrics.density).toInt().coerceAtLeast(48)
                context.packageManager.getApplicationIcon(context.applicationInfo).toBitmap(size, size)
            }.getOrNull()
            val notification = NotificationCompat.Builder(context)
                .setChannelId(CHANNEL_ID)
                .setSmallIcon(appIcon ?: android.R.drawable.ic_menu_view)
                .setContentTitle("撤回提醒")
                .setContentText(notificationText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(notificationText))
                .setContentIntent(openChat)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .apply { largeIcon?.let { setLargeIcon(it) } }
                .build()
            manager.notify(notificationIds.incrementAndGet(), notification)
        } catch (e: Throwable) {
            WeLogger.e(TAG, "failed to post recall notification", e)
        }
    }
}
