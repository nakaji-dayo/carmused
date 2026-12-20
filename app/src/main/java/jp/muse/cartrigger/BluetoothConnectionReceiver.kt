package jp.muse.cartrigger

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Bluetooth の ACL 接続/切断を検知する補助レシーバ。
 * 接続時にサービス開始を試みるが、Android 12+ ではバックグラウンドからの
 * フォアグラウンドサービス開始が制限されるため、失敗する場合がある。
 * その場合は MainActivity からの手動開始（主経路）を使うこと。
 */
class BluetoothConnectionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val deviceName = deviceName(intent)
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                AppLog.log("Bluetooth接続を検知: $deviceName → サービス開始を試みます")
                try {
                    val serviceIntent = Intent(context, TriggerService::class.java).apply {
                        action = TriggerService.ACTION_START
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                } catch (e: Exception) {
                    AppLog.log(
                        "Bluetooth連動のサービス開始に失敗（バックグラウンド開始制限の可能性）: " +
                            "${e.javaClass.simpleName}: ${e.message}"
                    )
                }
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                AppLog.log("Bluetooth切断を検知: $deviceName（サービスは継続します。停止はアプリから行ってください）")
            }
        }
    }

    private fun deviceName(intent: Intent): String {
        val device: BluetoothDevice? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
        val name = try {
            device?.name
        } catch (e: SecurityException) {
            null // BLUETOOTH_CONNECT 未許可
        }
        return name ?: device?.address ?: "不明なデバイス"
    }
}
