package jp.muse.cartrigger

import android.content.Context

/**
 * ボイスモード起動パイプラインの共通入口（v0.15）。
 *
 * v0.14 までは TriggerService.launchAssistantAuto() にあった処理を、
 * 発信トリガー（MuseCallRedirectionService）からも同じ入口で使えるよう
 * ここへ切り出した。曲送り2回押しと発信トリガーは、起動モード設定
 * （LaunchModeStore）に従ってまったく同じ経路を通る:
 *  - 方式F（自動タップ）: AutoTapController をアームしてから方式C本命で
 *    Muse のメイン画面を開き、ユーザー補助がボイスボタンを自動タップ
 *  - それ以外: 方式E（フルスクリーン通知経由）を試し、失敗時のみ
 *    直接方式（B → A → C群）にフォールバック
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
                // アーム後は方式Cの本命（C1、失敗時のみC2）だけで
                // Muse のメイン画面を開く（方式Bはメイン画面と邪魔し合うため使わない）。
                // なお arm() はユーザー補助サービス未接続なら false を返す。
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
