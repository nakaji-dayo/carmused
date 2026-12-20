package jp.muse.cartrigger

import android.content.Context

/** 起動モード（アシスタント起動のみ / Muse起動＋ボイスボタン自動タップ）の保存。 */
object LaunchModeStore {

    const val MODE_ASSISTANT_ONLY = "assistant_only"
    const val MODE_AUTO_TAP = "auto_tap"

    private const val PREFS = "settings"
    private const val KEY = "launch_mode"

    fun get(context: Context): String {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, MODE_ASSISTANT_ONLY) ?: MODE_ASSISTANT_ONLY
    }

    fun set(context: Context, mode: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, mode)
            .apply()
        AppLog.log(
            "起動モードを変更: " +
                if (mode == MODE_AUTO_TAP) "Muse起動＋ボイスボタン自動タップ（方式F）"
                else "アシスタント起動のみ（方式E/C系）"
        )
    }

    fun isAutoTap(context: Context): Boolean = get(context) == MODE_AUTO_TAP
}
