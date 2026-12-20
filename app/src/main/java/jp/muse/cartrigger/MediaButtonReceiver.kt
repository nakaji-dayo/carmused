package jp.muse.cartrigger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.KeyEvent

/**
 * v0.8: レガシー経路（ACTION_MEDIA_BUTTON ブロードキャスト）の有無を確認するための
 * フォールバック受信機。受信したらキーコードをログに残すだけで、処理の本流は
 * TriggerService の MediaSession 側にある。
 *
 * Android 5.0 以降、メディアボタンは原則としてアクティブな MediaSession へ
 * 配信されるため、このレシーバに届かないこと自体も切り分け材料になる。
 */
class MediaButtonReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON) return
        val keyEvent: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }
        if (keyEvent == null) {
            AppLog.log("MediaButtonReceiver: ACTION_MEDIA_BUTTON を受信（KeyEvent なし）")
            return
        }
        val actionName = when (keyEvent.action) {
            KeyEvent.ACTION_DOWN -> "DOWN"
            KeyEvent.ACTION_UP -> "UP"
            else -> "action=${keyEvent.action}"
        }
        AppLog.log(
            "MediaButtonReceiver: ACTION_MEDIA_BUTTON を受信 " +
                "keyCode=${keyEvent.keyCode} (${KeyEvent.keyCodeToString(keyEvent.keyCode)}) " +
                "$actionName repeat=${keyEvent.repeatCount}（レガシー経路の確認用ログのみ）"
        )
    }
}
