package jp.muse.cartrigger

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle

/**
 * 方式E（フルスクリーンインテント通知）の中継Activity。
 *
 * バックグラウンドのサービスから直接 startActivity すると Android の
 * バックグラウンド起動制限で表示されないケースがあるため、
 * 高優先度通知の fullScreenIntent からこの透明Activityを起動し、
 * フォアグラウンド扱いになる onCreate から自動起動シーケンス
 * （v0.3: B → A → C群、全試行）を実行して finish する。
 *
 * v0.4: ロック画面対策として setShowWhenLocked / setTurnScreenOn を有効化し、
 * onCreate でキガード解除を要求する。Extend Unlock で解除状態が維持されて
 * いる場合やスワイプのみのロックの場合はキガードを越えて処理を進められる。
 * ただし PIN/指紋等のセキュアなロックは解除できない（READMEの制約参照）。
 */
class AssistantLaunchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // ロック画面の上に表示し、画面が消えていれば点灯させる（API 27+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        super.onCreate(savedInstanceState)
        // スワイプのみ／Extend Unlock 維持中のキガードなら、そのまま解除を要求する。
        // セキュアなロック（PIN/指紋等）の場合はシステム側で認証が求められ、
        // 解除なしには先へ進めない。
        try {
            val keyguard = getSystemService(KeyguardManager::class.java)
            AppLog.log("方式E: キガード解除を要求します（ロック状態=${keyguard?.isKeyguardLocked}、セキュアなロック=${keyguard?.isDeviceSecure}）")
            keyguard?.requestDismissKeyguard(this, null)
        } catch (e: Exception) {
            AppLog.log("方式E: キガード解除の要求で例外 (${e.javaClass.simpleName}: ${e.message})")
        }
        AppLog.log("方式E: AssistantLaunchActivity が起動しました（フォアグラウンドから B → A → C群 を実行）")
        try {
            AssistantLauncher.launchAllDirect(applicationContext)
        } catch (e: Exception) {
            AppLog.log("方式E: 起動処理で例外 (${e.javaClass.simpleName}: ${e.message})")
        }
        finish()
    }
}
