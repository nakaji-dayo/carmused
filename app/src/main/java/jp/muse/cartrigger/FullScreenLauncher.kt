package jp.muse.cartrigger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 方式E: フルスクリーンインテント通知経由の起動。
 *
 * 高優先度通知に fullScreenIntent を付けると、画面オフ／ロック中でも
 * 対象Activity（AssistantLaunchActivity）が全画面で起動される想定。
 * Android 14 ではアプリごとにフルスクリーンインテントの許可が必要で、
 * 許可されていない場合は通常の通知として表示されるだけになる
 * （その場合は通知をタップすれば中継Activityは起動する）。
 */
object FullScreenLauncher {

    private const val CHANNEL_ID = "assistant_launch"
    private const val NOTIFICATION_ID = 2

    /** 通知の投稿を試みる。投稿できたら true（FSIで実際に全画面起動したかまでは判定できない）。 */
    fun post(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager == null) {
            AppLog.log("方式E: NotificationManager が取得できません")
            return false
        }
        createChannel(manager)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val canUse = try {
                manager.canUseFullScreenIntent()
            } catch (e: Exception) {
                AppLog.log("方式E: canUseFullScreenIntent 確認で例外: ${e.message}")
                false
            }
            AppLog.log(
                if (canUse) "方式E: フルスクリーンインテントは許可されています"
                else "方式E: フルスクリーンインテントが許可されていません（Android 14: 設定で許可が必要な場合があります）。通常通知として投稿します"
            )
        }

        val launchIntent = Intent(context, AssistantLaunchActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle("carmused: アシスタント起動")
            .setContentText("ダブルプレスを検知しました。アシスタントを起動します")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(fullScreenPendingIntent)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setAutoCancel(true)
            .build()
        return try {
            manager.notify(NOTIFICATION_ID, notification)
            AppLog.log("方式E: フルスクリーンインテント通知を投稿しました")
            true
        } catch (e: Exception) {
            AppLog.log("方式E: 通知投稿に失敗 (${e.javaClass.simpleName}: ${e.message})")
            false
        }
    }

    private fun createChannel(manager: NotificationManager) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "アシスタント起動（フルスクリーン）",
            NotificationManager.IMPORTANCE_HIGH
        )
        channel.description = "ダブルプレス検知時にアシスタント起動用Activityを全画面で開くための通知"
        manager.createNotificationChannel(channel)
    }
}
