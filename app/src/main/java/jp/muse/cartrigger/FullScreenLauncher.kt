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
 *
 * v0.17: autoTap 引数を追加。true のときは中継Activityを自動タップ用モード
 * （方式F）で起動し、画面点灯・キガード解除のうえで方式Fの起動処理へ進ませる。
 * ログと PendingIntent の requestCode はモードごとに分けて区別できるようにする。
 */
object FullScreenLauncher {

    private const val CHANNEL_ID = "assistant_launch"
    private const val NOTIFICATION_ID = 2

    /**
     * 通知の投稿を試みる。投稿できたら true（FSIで実際に全画面起動したかまでは判定できない）。
     * @param autoTap true なら中継Activityを自動タップ用モード（方式F）で起動する
     */
    fun post(context: Context, autoTap: Boolean = false): Boolean {
        val tag = if (autoTap) "方式F中継" else "方式E"
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager == null) {
            AppLog.log("$tag: NotificationManager が取得できません")
            return false
        }
        createChannel(manager)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val canUse = try {
                manager.canUseFullScreenIntent()
            } catch (e: Exception) {
                AppLog.log("$tag: canUseFullScreenIntent 確認で例外: ${e.message}")
                false
            }
            AppLog.log(
                if (canUse) "$tag: フルスクリーンインテントは許可されています"
                else "$tag: フルスクリーンインテントが許可されていません（Android 14: 設定で許可が必要な場合があります）。通常通知として投稿します"
            )
        }

        val launchIntent = Intent(context, AssistantLaunchActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AssistantLaunchActivity.EXTRA_AUTO_TAP, autoTap)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            context,
            if (autoTap) 1 else 0,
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
            AppLog.log("$tag: フルスクリーンインテント通知を投稿しました（自動タップ用モード=$autoTap）")
            true
        } catch (e: Exception) {
            AppLog.log("$tag: 通知投稿に失敗 (${e.javaClass.simpleName}: ${e.message})")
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
