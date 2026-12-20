package jp.muse.cartrigger

import android.content.Context

/**
 * ボイスモード起動パイプラインの共通入口（v0.15）。
 *
 * v0.14 までは TriggerService.launchAssistantAuto() にあった処理を、
 * 発信トリガー（MuseCallRedirectionService）からも同じ入口で使えるよう
 * ここへ切り出した。曲送り2回押しと発信トリガーは、起動モード設定
 * （LaunchModeStore）に従ってまったく同じ経路を通る:
 *  - 方式F（自動タップ）: AutoTapController をアームしてから Muse の
 *    メイン画面を開き、ユーザー補助がボイスボタンを自動タップ
 *  - それ以外: 方式E（フルスクリーン通知経由）を試し、失敗時のみ
 *    直接方式（B → A → C群）にフォールバック
 *
 * v0.17 の変更: 方式Fでも画面点灯のため中継Activity（方式Eの部品）を
 * 経由させるようにした。直接の方式C本命だけでは画面消灯中に Muse の
 * ウィンドウが表示されず自動タップが空振りするため、アーム後に
 * 自動タップ用モードで FullScreenLauncher を投稿し、あわせて従来どおり
 * 直接の launchForAutoTap も実行する（どちらが効いてもよい形）。
 *
 * 呼び出し元はバックグラウンド扱いのコンポーネント（Service）である
 * ことが多いため、直接 startActivity が画面に出ない場合があるのは
 * 従来どおり（方式E/F がその回避策）。
 */
object VoiceLaunch {

    /**
     * @param source ログ用のトリガー名（例: 「曲送り2回押し」「発信トリガー」）
     */
    fun launchAuto(context: Context, source: String) {
        val appContext = context.applicationContext
        AppLog.log("自動起動: トリガー = $source")
        if (LaunchModeStore.isAutoTap(appContext)) {
            AppLog.log("自動起動: 起動モードは方式F（Muse起動＋ボイスボタン自動タップ）です")
            if (AutoTapController.arm(appContext)) {
                // アームは1回だけ。以後の Muse 起動は2経路を併せて実行し、
                // どちらが効いてもよい形にする（起動の重複は無害という前提）。
                // なお arm() はユーザー補助サービス未接続なら false を返す。
                //
                // 経路1（v0.17追加）: 自動タップ用モードの中継Activityを
                // フルスクリーンインテントで起こし、画面点灯・キガード解除の
                // うえで中継側から launchForAutoTap を実行させる。
                // FSI が全画面起動にならず通知化した場合はこの経路は効かない。
                val relayPosted = try {
                    FullScreenLauncher.post(appContext, autoTap = true)
                } catch (e: Exception) {
                    AppLog.log("自動起動: 方式F中継で例外 (${e.javaClass.simpleName}: ${e.message})")
                    false
                }
                AppLog.log(
                    if (relayPosted) "自動起動: 方式F中継の通知を投稿しました（全画面起動したかは判定できません。中継が起動すれば中継側でも launchForAutoTap を実行します）"
                    else "自動起動: 方式F中継の通知は投稿できませんでした（直接経路のみで進みます）"
                )
                // 経路2（従来どおり）: 方式Cの本命（C1、失敗時のみC2）だけで
                // Muse のメイン画面を直接開く（方式Bはメイン画面と邪魔し合うため使わない）。
                AppLog.log("自動起動: 直接経路の launchForAutoTap も併せて実行します")
                AssistantLauncher.launchForAutoTap(appContext)
            }
            return
        }
        AppLog.log("自動起動: まず方式E（フルスクリーン通知経由）を試します")
        val posted = try {
            FullScreenLauncher.post(appContext)
        } catch (e: Exception) {
            AppLog.log("自動起動: 方式Eで例外 (${e.javaClass.simpleName}: ${e.message})")
            false
        }
        if (posted) {
            AppLog.log("自動起動: 方式Eの通知を投稿しました（実際に全画面起動したかは判定できません）")
        } else {
            AppLog.log("自動起動: 方式Eが使えないため、直接方式（B→A→C群）にフォールバックします")
            AssistantLauncher.launchAllDirect(appContext)
        }
    }
}
