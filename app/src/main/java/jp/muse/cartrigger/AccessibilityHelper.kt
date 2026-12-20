package jp.muse.cartrigger

import android.content.ComponentName
import android.content.Context
import android.provider.Settings

/**
 * ユーザー補助サービス（MuseAccessibilityService）が設定上「有効」に
 * なっているかを Settings.Secure の文字列から判定する（参考表示用）。
 *
 * v0.4以降、本判定は方式Fの可否判断には使わない。設定で有効でも
 * サービスが実際には接続されていない（アプリ更新で外れた等）ケースが
 * あるため、可否は MuseAccessibilityService.isConnected（実態）で見る。
 * こちらは「設定では有効なのに未接続」という状態の切り分け表示にのみ使う。
 */
object AccessibilityHelper {

    /** Settings.Secure の ENABLED_ACCESSIBILITY_SERVICES に自サービスが含まれるか（参考用） */
    fun isEnabledInSettings(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val myComponent = ComponentName(context, MuseAccessibilityService::class.java)
        // ENABLED_ACCESSIBILITY_SERVICES は "pkg/class:pkg/class" 形式のフラット文字列
        return enabled.split(':').any { entry ->
            val cn = ComponentName.unflattenFromString(entry.trim())
            cn == myComponent
        }
    }

    /** 旧名の互換用。新規コードでは isEnabledInSettings を使うこと。 */
    fun isServiceEnabled(context: Context): Boolean = isEnabledInSettings(context)
}
