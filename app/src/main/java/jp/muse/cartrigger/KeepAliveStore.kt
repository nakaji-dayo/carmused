package jp.muse.cartrigger

import android.content.Context

/**
 * v0.8: 無音再生キープアライブの ON/OFF 保存。
 * 既定は OFF。ON の間は TriggerService が無音オーディオをループ再生し、
 * 「再生中セッション」として接続先デバイス側から transport コマンドを受けられる状態を作る。
 */
object KeepAliveStore {

    private const val PREFS = "settings"
    private const val KEY = "silent_keepalive"

    fun isEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY, false)
    }

    fun set(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY, enabled)
            .apply()
        AppLog.log("無音再生キープアライブ設定を変更: ${if (enabled) "ON" else "OFF"}")
    }
}
