package jp.muse.cartrigger

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * デフォルトアシスタント（Muse アプリ）の起動方式を個別に試せる起動ユーティリティ（v0.3）。
 *
 * 方式A: ACTION_VOICE_COMMAND
 * 方式B: ACTION_ASSIST（v0.3で最優先に再編）
 * 方式C: Muse アプリ自体を開く試み。サブ方式 C1〜C4 を順に全部試す
 *   C1: getLaunchIntentForPackage
 *   C2: ACTION_MAIN + CATEGORY_LAUNCHER を queryIntentActivities し、
 *       対象パッケージの Activity を明示コンポーネントで起動
 *   C3: ACTION_MAIN（カテゴリなし）+ setPackage で startActivity
 *   C4: queryIntentActivities(ACTION_MAIN, setPackage) の先頭の exported Activity を明示起動
 * 方式D: 方式B の後、1.5秒待ってから方式C群を試す複合方式
 * （方式Eはフルスクリーンインテント通知経由で、FullScreenLauncher が担当）
 *
 * v0.3 の重要な変更点（実機ログで判明した原因への対策）:
 * - v0.2 では resolveActivity が null の場合に startActivity 自体を試行しなかったが、
 *   Android 11+ のパッケージ可視性により、<queries> 宣言のないアプリからは
 *   他アプリのハンドラが見えず resolveActivity が null を返すことがある。
 *   そのため「受け手なし」で実際の起動までブロックしてしまっていた。
 *   v0.3 では resolveActivity は参考ログに留め、null でも startActivity を必ず試行する。
 *   あわせてマニフェストに <queries> を追加した。
 * - 実機で確認済みのデフォルトアシスタントは
 *   パッケージ com.facebook.aura（サービスは HatchVoiceInteractionService）。
 *   このパッケージには標準の LAUNCHER エントリがなく、
 *   getLaunchIntentForPackage は null を返す（方式C1が失敗する理由）。
 *
 * 注意: ここで言う「例外なし」は startActivity が例外を投げなかったという意味でしかない。
 * 受け手が無言で処理し画面に何も出ないケースでも例外は出ないため、
 * 実際に画面に何が出たかは目視で確認する必要がある。
 */
object AssistantLauncher {

    private const val COMPOSITE_DELAY_MS = 1500L

    data class AttemptResult(
        val method: String,
        val receiverPackage: String?,
        val exception: Exception?,
        /** startActivity を実際に試行したか（Intentが作れなかった場合は false） */
        val attempted: Boolean = true
    ) {
        /** startActivity を試行し、例外が出なかった */
        val noException: Boolean get() = attempted && exception == null
        fun describe(): String = when {
            !attempted ->
                "$method: 起動を試行できませんでした（Intentを生成できませんでした）"
            exception != null ->
                "$method: 例外あり (${exception.javaClass.simpleName}: ${exception.message}) 受け手(resolve参考)=$receiverPackage"
            else ->
                "$method: startActivity 例外なし（画面表示は保証されません） 受け手(resolve参考)=$receiverPackage"
        }
    }

    /** 方式B: ACTION_ASSIST（v0.3の最優先方式） */
    fun launchB(context: Context): AttemptResult =
        attempt(context, "方式B ACTION_ASSIST") {
            Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** 方式A: ACTION_VOICE_COMMAND */
    fun launchA(context: Context): AttemptResult =
        attempt(context, "方式A ACTION_VOICE_COMMAND") {
            Intent(Intent.ACTION_VOICE_COMMAND).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** 方式C群: C1〜C4 を順に全部試し、結果を全て返す */
    fun launchCAll(context: Context): List<AttemptResult> {
        val pkg = defaultAssistantPackage(context)
        if (pkg == null) {
            AppLog.log("方式C群: デフォルトアシスタントのパッケージが特定できません（Settings.Secure \"assistant\" が空）")
            return listOf(
                AttemptResult("方式C群", null, null, attempted = false)
            )
        }
        val flat = Settings.Secure.getString(context.contentResolver, "assistant")
        val component = flat?.let { ComponentName.unflattenFromString(it) }
        AppLog.log("方式C群: 対象パッケージ = $pkg（サービス=${component?.className}）")
        AppLog.log("方式C群: C1 → C2 → C3 → C4 の順に全て試行します")
        val results = listOf(
            launchC1(context, pkg),
            launchC2(context, pkg),
            launchC3(context, pkg),
            launchC4(context, pkg)
        )
        val ok = results.filter { it.noException }.map { it.method }
        AppLog.log(
            if (ok.isEmpty()) "方式C群: 例外なしのサブ方式はありませんでした"
            else "方式C群: 例外なしだったサブ方式: ${ok.joinToString(", ")}（画面表示は未確認）"
        )
        return results
    }

    /** C1: getLaunchIntentForPackage（従来方式。Museアプリでは LAUNCHER エントリがなく null になる） */
    private fun launchC1(context: Context, pkg: String): AttemptResult =
        attempt(context, "方式C1 getLaunchIntentForPackage") {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (intent == null) {
                AppLog.log("方式C1: $pkg の起動Intentが取得できませんでした（LAUNCHERエントリがないパッケージでは null になります）")
            }
            intent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** C2: ACTION_MAIN + CATEGORY_LAUNCHER で列挙し、対象パッケージの Activity を明示起動 */
    private fun launchC2(context: Context, pkg: String): AttemptResult =
        attempt(context, "方式C2 LAUNCHER列挙→明示起動") {
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val infos = queryActivities(context, query)
            val mine = infos.filter { it.activityInfo.packageName == pkg }
            val names = mine.map { it.activityInfo.name }
            AppLog.log(
                "方式C2: LAUNCHER列挙で対象パッケージのActivity ${mine.size}件: " +
                    if (names.isEmpty()) "（なし）" else names.joinToString(", ")
            )
            val target = mine.firstOrNull { it.activityInfo.exported } ?: mine.firstOrNull()
            if (target == null) {
                AppLog.log("方式C2: 対象パッケージのActivityが列挙できませんでした")
                null
            } else {
                Intent().setComponent(
                    ComponentName(pkg, target.activityInfo.name)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

    /** C3: ACTION_MAIN（カテゴリなし）+ setPackage で startActivity */
    private fun launchC3(context: Context, pkg: String): AttemptResult =
        attempt(context, "方式C3 ACTION_MAIN+setPackage") {
            Intent(Intent.ACTION_MAIN)
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** C4: queryIntentActivities(ACTION_MAIN, setPackage) の先頭の exported Activity を明示起動 */
    private fun launchC4(context: Context, pkg: String): AttemptResult =
        attempt(context, "方式C4 MAIN列挙→先頭exported明示起動") {
            val query = Intent(Intent.ACTION_MAIN).setPackage(pkg)
            val infos = queryActivities(context, query)
            val names = infos.map {
                "${it.activityInfo.name}(exported=${it.activityInfo.exported})"
            }
            AppLog.log(
                "方式C4: ACTION_MAIN列挙 ${infos.size}件: " +
                    if (names.isEmpty()) "（なし）" else names.joinToString(", ")
            )
            val target = infos.firstOrNull { it.activityInfo.exported }
            if (target == null) {
                AppLog.log("方式C4: exported な Activity が列挙できませんでした")
                null
            } else {
                Intent().setComponent(
                    ComponentName(pkg, target.activityInfo.name)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

    /** 方式D: 方式B の後、1.5秒待ってから方式C群（v0.3で順序を B → C群 に再編） */
    fun launchD(context: Context) {
        AppLog.log("方式D 開始: 方式B → ${COMPOSITE_DELAY_MS}ms 待機 → 方式C群")
        val resultB = launchB(context)
        AppLog.log("方式D: 方式Bの結果: ${resultB.describe()}")
        Handler(Looper.getMainLooper()).postDelayed({
            val resultsC = launchCAll(context)
            AppLog.log("方式D: 方式C群の結果: ${resultsC.joinToString(" / ") { it.describe() }}")
            AppLog.log("方式D 終了")
        }, COMPOSITE_DELAY_MS)
    }

    /**
     * 自動起動（ダブルプレス検知時）の直接 startActivity フォールバック。
     * v0.3 の順序は B → A → C群。「成功で打ち切らず」全方式を試し、
     * どの方式が例外なしだったかを最後に列挙する。
     * （画面に実際に何が出たかはアプリ側では判定できない）
     */
    fun launchAllDirect(context: Context) {
        AppLog.log("自動起動（直接方式）: B → A → C群 の順に全て試行します")
        val results = mutableListOf<AttemptResult>()
        results += launchB(context)
        results += launchA(context)
        results += launchCAll(context)
        val summary = results.joinToString(" / ") { it.describe() }
        AppLog.log("自動起動（直接方式）結果一覧: $summary")
        val ok = results.filter { it.noException }.map { it.method }
        AppLog.log(
            if (ok.isEmpty()) "自動起動（直接方式）: 例外なしの方式はありませんでした"
            else "自動起動（直接方式）: 例外なしだった方式: ${ok.joinToString(", ")}（画面表示は未確認）"
        )
    }

    /**
     * 方式Cの本命のみ: C1 を試し、例外なしならそこで止める。
     * 失敗（例外あり／Intent生成不可）の場合のみ C2 にフォールバックする。
     * 方式F用（v0.4）。ボイスモードの電話ボタンは Muse のメイン画面
     * （チャット画面）にあるため、開くのはメイン画面だけでよい。
     */
    fun launchCPrimary(context: Context): List<AttemptResult> {
        val pkg = defaultAssistantPackage(context)
        if (pkg == null) {
            AppLog.log("方式C（本命）: デフォルトアシスタントのパッケージが特定できません（Settings.Secure \"assistant\" が空）")
            return listOf(AttemptResult("方式C（本命）", null, null, attempted = false))
        }
        AppLog.log("方式C（本命）: 対象パッケージ = $pkg。まず C1 を試します")
        val resultC1 = launchC1(context, pkg)
        if (resultC1.noException) {
            AppLog.log("方式C（本命）: C1 が例外なしのため、C2 は試行しません")
            return listOf(resultC1)
        }
        AppLog.log("方式C（本命）: C1 が失敗したため C2 にフォールバックします")
        val resultC2 = launchC2(context, pkg)
        return listOf(resultC1, resultC2)
    }

    /**
     * 方式F用: アーム後に Muse のメイン画面を開く試み（v0.4で組み替え）。
     * 方式B（アシスタントセッション）はメイン画面と互いに邪魔し合うため
     * Fでは使わず、方式Cの本命（C1、失敗時のみC2）だけで開く。
     */
    fun launchForAutoTap(context: Context) {
        AppLog.log("方式F: 方式C（本命: C1、失敗時のみC2）で Muse のメイン画面を開きます")
        val results = launchCPrimary(context)
        AppLog.log("方式F: メイン画面を開く試行の結果: ${results.joinToString(" / ") { it.describe() }}")
    }

    private fun attempt(
        context: Context,
        method: String,
        factory: () -> Intent?
    ): AttemptResult {
        val intent = try {
            factory()
        } catch (e: Exception) {
            AppLog.log("$method: Intent生成で例外 (${e.javaClass.simpleName}: ${e.message})")
            return AttemptResult(method, null, e, attempted = false)
        }
        if (intent == null) {
            AppLog.log("$method: Intentを生成できなかったため起動を試行できませんでした")
            return AttemptResult(method, null, null, attempted = false)
        }
        // resolveActivity は参考ログ専用。null でも startActivity は必ず試行する
        // （Android 11+ のパッケージ可視性で、見えないだけのことがあるため）。
        val receiver = resolveReceiver(context, intent)
        AppLog.log(
            if (receiver == null)
                "$method: 受け手パッケージ（resolve参考）= null（可視性の影響の可能性。startActivity は試行します）"
            else "$method: 受け手パッケージ（resolve参考）= $receiver"
        )
        return try {
            context.startActivity(intent)
            AppLog.log("$method: startActivity 例外なし（=ログ上の『成功』。画面表示は保証されません）")
            AttemptResult(method, receiver, null)
        } catch (e: Exception) {
            AppLog.log("$method: startActivity 例外 (${e.javaClass.simpleName}: ${e.message})")
            AttemptResult(method, receiver, e)
        }
    }

    private fun resolveReceiver(context: Context, intent: Intent): String? {
        return try {
            @Suppress("DEPRECATION")
            context.packageManager
                .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo
                ?.packageName
        } catch (e: Exception) {
            AppLog.log("resolveActivity で例外: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun queryActivities(
        context: Context,
        intent: Intent
    ): List<android.content.pm.ResolveInfo> {
        return try {
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (e: Exception) {
            AppLog.log("queryIntentActivities で例外: ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        }
    }

    /** Settings.Secure "assistant" からデフォルトアシスタントのパッケージを返す（方式Fの対象判定にも使う） */
    fun defaultAssistantPackage(context: Context): String? {
        val flat = Settings.Secure.getString(context.contentResolver, "assistant")
        if (flat.isNullOrEmpty()) return null
        return ComponentName.unflattenFromString(flat)?.packageName
    }
}
