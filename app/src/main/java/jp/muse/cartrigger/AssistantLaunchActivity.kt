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
 * フォアグラウンド扱いになる onCreate から自動起動シーケンスを実行して
 * finish する。
 *
 * v0.4: ロック画面対策として setShowWhenLocked / setTurnScreenOn を有効化し、
 * onCreate でキガード解除を要求する。Extend Unlock で解除状態が維持されて
 * いる場合やスワイプのみのロックの場合はキガードを越えて処理を進められる。
 * ただし PIN/指紋等のセキュアなロックは解除できない（READMEの制約参照）。
 *
 * v0.17: 方式F（自動タップ）もこの中継を経由できるよう、自動タップ用モード
 * （EXTRA_AUTO_TAP）を追加した。方式Fの直接起動だけでは画面消灯中に
 * Muse のウィンドウが表示されず自動タップが空振りするため、画面点灯と
 * キガード解除をこの中継で済ませてから方式Fの起動処理へ進む。
 * キガード解除は KeyguardDismissCallback で受け、成功・エラー・キャンセルの
 * いずれでも後段の起動処理へ進む（キガードがロックされていない場合は
 * コールバックを待たず即時に進む）。この進め方は方式Eモードでも共通にした。
 */
class AssistantLaunchActivity : Activity() {

    companion object {
        /** true のとき自動タップ用モード（方式F）として起動する Intent extra のキー */
        const val EXTRA_AUTO_TAP = "jp.muse.cartrigger.extra.AUTO_TAP"
    }

    /** 後段の起動処理を既に実行したか（二重実行防止） */
    private var proceeded = false

    private val autoTapMode: Boolean
        get() = intent?.getBooleanExtra(EXTRA_AUTO_TAP, false) == true

    /** ログ用のモード名プレフィックス */
    private fun logTag(): String = if (autoTapMode) "方式F中継" else "方式E"

    override fun onCreate(savedInstanceState: Bundle?) {
        // ロック画面の上に表示し、画面が消えていれば点灯させる（API 27+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        super.onCreate(savedInstanceState)
        val tag = logTag()
        AppLog.log("$tag: AssistantLaunchActivity が起動しました（自動タップ用モード=${autoTapMode}、画面点灯を要求）")
        // スワイプのみ／Extend Unlock 維持中のキガードなら解除できる。
        // セキュアなロック（PIN/指紋等）の場合はシステム側で認証が求められ、
        // 解除なしには先へ進めない。
        val keyguard = try {
            getSystemService(KeyguardManager::class.java)
        } catch (e: Exception) {
            AppLog.log("$tag: KeyguardManager の取得で例外 (${e.javaClass.simpleName}: ${e.message})")
            null
        }
        val locked = keyguard?.isKeyguardLocked ?: false
        val secure = keyguard?.isDeviceSecure ?: false
        AppLog.log("$tag: キガード状態（ロック中=$locked、セキュアなロック=$secure）")
        if (keyguard == null || !locked) {
            // ロックされていない（または状態が取れない）場合はコールバックを待たず即時に進む
            AppLog.log("$tag: キガードはロックされていないため、解除を待たずに起動処理へ進みます")
            proceedToLaunch()
            return
        }
        try {
            AppLog.log("$tag: キガード解除を要求します（結果はコールバックで受けます）")
            keyguard.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        AppLog.log("$tag: キガード解除コールバック: 成功（onDismissSucceeded）")
                        proceedToLaunch()
                    }

                    override fun onDismissError() {
                        AppLog.log("$tag: キガード解除コールバック: エラー（onDismissError）。起動処理へ進みます")
                        proceedToLaunch()
                    }

                    override fun onDismissCancelled() {
                        AppLog.log("$tag: キガード解除コールバック: キャンセル（onDismissCancelled）。起動処理へ進みます")
                        proceedToLaunch()
                    }
                }
            )
        } catch (e: Exception) {
            AppLog.log("$tag: キガード解除の要求で例外 (${e.javaClass.simpleName}: ${e.message})。起動処理へ進みます")
            proceedToLaunch()
        }
    }

    /**
     * 後段の起動処理（モードで分岐）: 方式Eモードは B → A → C群（従来どおり）、
     * 自動タップ用モードは方式Fの方式C本命のみ。実行後に finish する。
     */
    private fun proceedToLaunch() {
        if (proceeded) return
        proceeded = true
        val tag = logTag()
        try {
            if (autoTapMode) {
                AppLog.log("$tag: 方式Fの起動処理（launchForAutoTap）を実行します")
                AssistantLauncher.launchForAutoTap(applicationContext)
            } else {
                AppLog.log("$tag: 方式Eの起動処理（B → A → C群）を実行します")
                AssistantLauncher.launchAllDirect(applicationContext)
            }
        } catch (e: Exception) {
            AppLog.log("$tag: 起動処理で例外 (${e.javaClass.simpleName}: ${e.message})")
        }
        finish()
    }
}
