package com.taizi.data.notifications

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class StatusBarNotificationIcon(
    val key: String,
    val packageName: String,
    val icon: Bitmap,
    val postTime: Long
)

/**
 * Mirrors active Android status-bar notification icons into Taizi's custom top
 * bar so notifications stay visible while the system status bar is hidden.
 * Requires the user to grant Notification Access in Android Settings.
 */
class TaiziNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        refreshActive()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _icons.value = emptyList()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshActive()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshActive()
    }

    private fun refreshActive() {
        val active = runCatching { activeNotifications }.getOrNull() ?: return
        val result = active
            .asSequence()
            .filter { sbn ->
                sbn.packageName != packageName &&
                    (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
            }
            .sortedByDescending { it.postTime }
            .distinctBy { it.packageName }
            .mapNotNull { sbn ->
                val bmp = loadSmallIconBitmap(this, sbn) ?: return@mapNotNull null
                StatusBarNotificationIcon(
                    key = sbn.key,
                    packageName = sbn.packageName,
                    icon = bmp,
                    postTime = sbn.postTime
                )
            }
            .toList()
        _icons.value = result
    }

    private fun loadSmallIconBitmap(context: Context, sbn: StatusBarNotification): Bitmap? {
        return runCatching {
            val drawable = sbn.notification.smallIcon?.loadDrawable(context) ?: return null
            val sizePx = 48
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, sizePx, sizePx)
            drawable.draw(canvas)
            bitmap
        }.getOrNull()
    }

    companion object {
        private val _icons = MutableStateFlow<List<StatusBarNotificationIcon>>(emptyList())
        val icons: StateFlow<List<StatusBarNotificationIcon>> = _icons.asStateFlow()

        fun isAccessGranted(context: Context): Boolean {
            return NotificationManagerCompat
                .getEnabledListenerPackages(context)
                .contains(context.packageName)
        }
    }
}
