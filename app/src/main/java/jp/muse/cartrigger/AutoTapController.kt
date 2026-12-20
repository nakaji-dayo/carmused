package jp.muse.cartrigger

import android.content.Context
import android.os.SystemClock

/**
 * 方式F（Muse起動＋ボイスボタン自動タップ）の「武装（アーム）」状態を共有する。
 *
 * 誤タップ防止のため、タップ試行はアームされている間（v0.4から15秒間）だけ有効。
 * アームするのは、方式Fテストボタン押下時、またはダブルプレス検知時に
 * 起動モードが「Muse起動＋ボイスボタン自動タップ」の場合のみ。
 * アプリは単一プロセスなので、Activity / Service / AccessibilityService で
 * このオブジェクトを共有できる。
 *
 * v0.4: ユーザー補助の接続判定は MuseAccessibilityService の実インスタンス
 * （接続中フラグ）で行う。未接続ならアームしない。
 */
object AutoTapController {

    const val ARM_DURATION_MS = 15_000L

    @Volatile
    var armedUntilMs: Long = 0L
        private set

    @Volatile
    var targetPackage: String? = null
        private set

    /** ダンプ（ノードツリーのログ出力）をこのアームで既に行ったか */
    @Volatile
    var dumpedThisArm: Boolean = false
        private set

    val isArmed: Boolean
        get() = SystemClock.uptimeMillis() < armedUntilMs && targetPackage != null

    /**
     * デフォルトアシスタントのパッケージを対象としてアームする。
     * 対象が特定できない場合、またはユーザー補助サービスが接続されていない
     * 場合はアームしない。
     */
    fun arm(context: Context): Boolean {
        val pkg = AssistantLauncher.defaultAssistantPackage(context)
        if (pkg == null) {
            AppLog.log("方式F: デフォルトアシスタントのパッケージが特定できないためアームできません")
            return false
        }
        if (!MuseAccessibilityService.isConnected) {
            AppLog.log("方式F: ユーザー補助サービスが接続されていません。設定で一度オフ→オンし直してください")
            return false
        }
        targetPackage = pkg
        armedUntilMs = SystemClock.uptimeMillis() + ARM_DURATION_MS
        dumpedThisArm = false
        AppLog.log("方式F: アームしました（対象=$pkg、${ARM_DURATION_MS / 1000}秒間タップを試行します）")
        return true
    }

    fun disarm(reason: String) {
        if (targetPackage != null) {
            AppLog.log("方式F: アーム解除（$reason）")
        }
        armedUntilMs = 0L
        targetPackage = null
    }

    fun markDumped() {
        dumpedThisArm = true
    }
}
