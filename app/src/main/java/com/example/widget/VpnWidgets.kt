package com.example.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.model.VpnConnectionState
import com.example.util.AppLocaleManager
import com.example.vpn.VpnConnectionLauncher
import com.example.vpn.VpnRuntimeState

const val ACTION_WIDGET_TOGGLE = "com.example.widget.ACTION_WIDGET_TOGGLE"

open class BaseVpnWidgetProvider(
    private val layoutResId: Int,
    private val isExpanded: Boolean
) : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        VpnRuntimeState.reconcileIfServiceDead()
        val localized = AppLocaleManager.wrapContext(context)
        for (appWidgetId in appWidgetIds) {
            val views = VpnWidgetUpdater.buildViews(localized, this::class.java, layoutResId, isExpanded)
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

}

/**
 * Unexported internal receiver invoked exclusively via our own widget PendingIntent.
 */
class VpnWidgetActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_WIDGET_TOGGLE) return
        VpnRuntimeState.reconcileIfServiceDead()
        val state = VpnRuntimeState.connectionState.value
        when (state) {
            VpnConnectionState.CONNECTED,
            VpnConnectionState.CONNECTING -> {
                VpnConnectionLauncher.stopDisconnect(context)
            }
            VpnConnectionState.DISCONNECTING -> {
                VpnConnectionLauncher.forceReset(context)
            }
            VpnConnectionState.DISCONNECTED,
            VpnConnectionState.ERROR -> {
                val prepareIntent = VpnService.prepare(context)
                if (prepareIntent == null) {
                    VpnConnectionLauncher.startConnect(context, -1L)
                } else {
                    val launchIntent = Intent(context, MainActivity::class.java).apply {
                        action = MainActivity.ACTION_AUTO_CONNECT_VPN
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    }
                    runCatching { context.startActivity(launchIntent) }
                }
            }
        }
        VpnWidgetUpdater.updateAll(context)
    }
}

class VpnCompactWidgetProvider : BaseVpnWidgetProvider(
    layoutResId = R.layout.widget_vbpn_compact,
    isExpanded = false
)

class VpnStatusWidgetProvider : BaseVpnWidgetProvider(
    layoutResId = R.layout.widget_vbpn_status,
    isExpanded = true
)

object VpnWidgetUpdater {

    fun updateAll(context: Context) {
        runCatching {
            val localized = AppLocaleManager.wrapContext(context)
            val manager = AppWidgetManager.getInstance(context)
            updateProvider(localized, manager, VpnCompactWidgetProvider::class.java, R.layout.widget_vbpn_compact, false)
            updateProvider(localized, manager, VpnStatusWidgetProvider::class.java, R.layout.widget_vbpn_status, true)
        }
    }

    private fun updateProvider(
        context: Context,
        manager: AppWidgetManager,
        providerClass: Class<out AppWidgetProvider>,
        layoutResId: Int,
        isExpanded: Boolean
    ) {
        val ids = manager.getAppWidgetIds(ComponentName(context, providerClass))
        if (ids.isEmpty()) return
        val views = buildViews(context, providerClass, layoutResId, isExpanded)
        for (id in ids) {
            manager.updateAppWidget(id, views)
        }
    }

    internal fun buildViews(
        context: Context,
        providerClass: Class<out AppWidgetProvider>,
        layoutResId: Int,
        isExpanded: Boolean
    ): RemoteViews {
        val views = RemoteViews(context.packageName, layoutResId)
        val state = VpnRuntimeState.connectionState.value
        val activeName = VpnRuntimeState.activeProfileName.value
        val stats = VpnRuntimeState.trafficStats.value
        val isActive = state == VpnConnectionState.CONNECTED || state == VpnConnectionState.CONNECTING

        val statusLabel = when (state) {
            VpnConnectionState.CONNECTED -> context.getString(R.string.qs_tile_connected)
            VpnConnectionState.CONNECTING -> context.getString(R.string.status_connecting)
            VpnConnectionState.DISCONNECTING -> context.getString(R.string.status_disconnecting)
            VpnConnectionState.ERROR -> context.getString(R.string.status_error)
            VpnConnectionState.DISCONNECTED -> context.getString(R.string.status_disconnected)
        }

        views.setTextViewText(R.id.widget_status_text, statusLabel)
        views.setTextViewText(
            R.id.widget_profile_text,
            activeName ?: context.getString(R.string.app_name)
        )

        val btnBg = if (isActive) R.drawable.bg_widget_btn_active else R.drawable.bg_widget_btn_idle
        val btnTint = ContextCompat.getColor(
            context,
            if (isActive) R.color.widget_accent_on else R.color.widget_idle_btn_on
        )
        views.setInt(R.id.widget_toggle_button, "setBackgroundResource", btnBg)
        views.setInt(R.id.widget_toggle_button, "setColorFilter", btnTint)

        val badgeTint = ContextCompat.getColor(
            context,
            if (isActive) R.color.widget_accent else R.color.widget_text_secondary
        )
        views.setInt(R.id.widget_badge_icon, "setColorFilter", badgeTint)

        if (isExpanded) {
            views.setTextViewText(
                R.id.widget_transport_badge,
                if (state == VpnConnectionState.CONNECTED) stats.activeTransport else ""
            )
            val detailLine = when (state) {
                VpnConnectionState.CONNECTED -> "↓ ${formatBytesWidget(stats.rxBytes)}  ·  ↑ ${formatBytesWidget(stats.txBytes)}"
                VpnConnectionState.ERROR -> VpnRuntimeState.lastError.value ?: context.getString(R.string.status_error)
                else -> context.getString(R.string.app_brand_full)
            }
            views.setTextViewText(R.id.widget_traffic_text, detailLine)
        }

        // Clicking the card opens VbPN
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            context,
            if (isExpanded) 48501 else 48500,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        views.setOnClickPendingIntent(R.id.widget_root, openPi)

        // Clicking the power button toggles VPN via unexported internal receiver
        val toggleIntent = Intent(context, VpnWidgetActionReceiver::class.java).apply {
            action = ACTION_WIDGET_TOGGLE
        }
        val togglePi = PendingIntent.getBroadcast(
            context,
            if (isExpanded) 48601 else 48600,
            toggleIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        views.setOnClickPendingIntent(R.id.widget_toggle_button, togglePi)

        return views
    }

    private fun formatBytesWidget(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format("%.1f MB", mb)
        return String.format("%.2f GB", mb / 1024.0)
    }
}
