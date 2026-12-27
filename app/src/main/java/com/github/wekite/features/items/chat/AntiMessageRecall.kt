package com.github.wekite.features.items.chat

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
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
import com.github.wekite.utils.HostInfo
import com.github.wekite.utils.HookParam
import com.github.wekite.utils.WeLogger
import com.github.wekite.utils.formatEpoch
import com.github.wekite.utils.android.getTopMostActivity
import java.util.concurrent.atomic.AtomicInteger

@Feature(name = "防撤回", categories = ["聊天"], description = "阻止撤回消息")
object AntiMessageRecall : ClickableFeature(), WeXmlParserApi.IAfterParseListener {

    private const val TAG = "AntiMessageRecall"

    private var showRecallReminder by prefOption("recall_toast", true)
    private var pattern by prefOption("recall_pattern", $$"「$sender」撤回了一条消息（已拦截）")
    private var timeFormat by prefOption("recall_time_format", "yyyy/MM/dd HH:mm:ss")

    private val NAME_REGEX = Regex("([\"「])(.*?)([」\"])")

    override fun onEnable() {
        WeXmlParserApi.addListener(this)
    }

    override fun onDisable() {
        WeXmlParserApi.removeListener(this)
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

                    result[TYPE_KEY] = null

                    val replaceMsg = result[".sysmsg.revokemsg.replacemsg"] as? String?
                        ?: return
                    val match = NAME_REGEX.find(replaceMsg)
                    val senderName = match?.groupValues?.get(2) ?: return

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

                    if (showRecallReminder) {
                        RecallReminder.show(interceptNotice)
                    }

                    WeLogger.i(TAG, "blocked message revoke")
                }
            }
        }
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var showRecallReminderInput by remember { mutableStateOf(showRecallReminder) }
            var patternInput by remember { mutableStateOf(pattern) }
            var timeFormatInput by remember { mutableStateOf(timeFormat) }
            AlertDialogContent(
                title = { Text("防撤回") },
                text = {
                    DefaultColumn {
                        ListItem(
                            colors = dialogListItemColors(),
                            modifier = Modifier.clickable { showRecallReminderInput = !showRecallReminderInput },
                            trailingContent = {
                                Switch(checked = showRecallReminderInput, onCheckedChange = null, colors = dialogSwitchColors())
                            },
                            supportingContent = { Text("前台显示 RT 风格提醒；后台或锁屏时使用系统通知") },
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
                        pattern = patternInput
                        timeFormat = timeFormatInput
                        onDismiss()
                    }) { Text("确定") }
                })
        }
    }
}

/** RT-style transient in-chat reminder with system-notification fallback. */
private object RecallReminder {
    private const val TAG = "RecallReminder"
    private const val CHANNEL_ID = "rtwechat_recall"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val notificationIds = AtomicInteger(0x5254)

    fun show(message: String) {
        mainHandler.post {
            val activity = getTopMostActivity()
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                if (showInChat(activity, message)) return@post
            }
            showNotification(message)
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

    private fun showNotification(message: String) {
        try {
            val context = HostInfo.application
            val manager = NotificationManagerCompat.from(context)
            if (!manager.areNotificationsEnabled()) {
                WeLogger.i(TAG, "notifications are disabled; in-chat reminder was unavailable")
                return
            }
            manager.createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName($$"撤回提醒")
                    .setDescription("消息撤回及拦截结果")
                    .build()
            )
            val notification = NotificationCompat.Builder(context)
                .setChannelId(CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle($$"撤回提醒")
                .setContentText($$"$message")
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .build()
            manager.notify(notificationIds.incrementAndGet(), notification)
        } catch (e: Throwable) {
            WeLogger.e(TAG, "failed to post recall notification", e)
        }
    }
}
