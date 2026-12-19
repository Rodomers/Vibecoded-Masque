package com.example.vpn

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.example.MainActivity
import com.example.R
import com.example.data.model.VpnConnectionState
import com.example.util.AppLocaleManager

class VpnQuickSettingsTileService : TileService() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocaleManager.wrapContext(newBase))
    }

    override fun onStartListening() {
        super.onStartListening()
        VpnRuntimeState.reconcileIfServiceDead()
        syncTileVisuals()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        syncTileVisuals()
    }

    override fun onClick() {
        super.onClick()
        VpnRuntimeState.reconcileIfServiceDead()
        val state = VpnRuntimeState.connectionState.value
        when (state) {
            VpnConnectionState.CONNECTED,
            VpnConnectionState.CONNECTING -> {
                MasqueVpnService.startDisconnect(this)
            }
            VpnConnectionState.DISCONNECTING -> {
                VpnRuntimeState.forceResetToDisconnected()
                MasqueVpnService.startDisconnect(this)
            }
            VpnConnectionState.DISCONNECTED,
            VpnConnectionState.ERROR -> {
                val prepareIntent = VpnService.prepare(this)
                if (prepareIntent == null) {
                    MasqueVpnService.startConnect(this, -1L)
                } else {
                    openAppForAutoConnect()
                }
            }
        }
        syncTileVisuals()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openAppForAutoConnect() {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_AUTO_CONNECT_VPN
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                48410,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun syncTileVisuals() {
        val tile = qsTile ?: return
        val state = VpnRuntimeState.connectionState.value
        val activeProfile = VpnRuntimeState.activeProfileName.value

        tile.label = getString(R.string.app_name)
        tile.state = when (state) {
            VpnConnectionState.CONNECTED,
            VpnConnectionState.CONNECTING -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (state) {
                VpnConnectionState.CONNECTED -> activeProfile ?: getString(R.string.qs_tile_connected)
                VpnConnectionState.CONNECTING -> getString(R.string.status_connecting)
                VpnConnectionState.DISCONNECTING -> getString(R.string.status_disconnecting)
                VpnConnectionState.ERROR -> getString(R.string.status_error)
                VpnConnectionState.DISCONNECTED -> getString(R.string.status_disconnected)
            }
        }
        tile.updateTile()
    }

    companion object {
        fun requestSync(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, VpnQuickSettingsTileService::class.java)
                )
            }
        }
    }
}
