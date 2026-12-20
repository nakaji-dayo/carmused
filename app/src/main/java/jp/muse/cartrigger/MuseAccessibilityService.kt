package jp.muse.cartrigger

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 方式F用ユーザー補助サービス（v0.4で実態ベース＋ポーリング方式に改修）。
 *
 * v0.3の問題点:
 * - 有効判定が Settings.Secure の文字列照合頼みで実態と合わず、サービスが
 *   接続していないのにタップ処理以前で止まっているケースを切り分けられなかった。
 * - タップ試行が AccessibilityEvent 駆動のみで、イベントが来なければ何も起きなかった。
 *
 * v0.4:
 * - 接続状態はこのサービスの実インスタンスで判定する
 *   （onServiceConnected で立て、onUnbind / onDestroy で下ろす静的フラグ）。
 * - アーム中は Handler で約400ms間隔に rootInActiveWindow をポーリングし、
 *   ウィンドウのパッケージが対象（com.facebook.aura）の間だけ処理する。
 * - 初回検出時にノードツリーをダンプし、候補をタップする。
 *   同一候補への連打はしない（2秒に1回まで）。
 * アーム中以外は何もしない（誤タップ防止）。
 *
 * タップ対象は、方式B（ACTION_ASSIST）で始まる「音声入力（アシスタント
 * セッション）」ではなく、Museメイン（チャット）画面の右上にある電話ボタン
 * から始まる「ボイスモード（ライブ音声会話）」である。候補の優先順位:
 *  1. ボイスモード系ラベル（通話/電話/ボイス/音声通話/voice call/call）を持ち、
 *     ヘッダー領域（画面高さの上位15%）にあるノード
 *  2. ヘッダー領域の右側（画面幅の右側25%）にあるクリック可能なアイコン系ノード
 * ダンプではヘッダー領域のノードを「ヘッダー候補」として先に出力する。
 */
class MuseAccessibilityService : AccessibilityService() {

    companion object {
        // 目的は「音声入力（アシスタントセッション）」ではなく、Museメイン画面
        // 右上の電話ボタンから始まる「ボイスモード（ライブ音声会話）」。
        // そのためキーワードに単独の「音声」は含めない（音声入力ボタンと誤認するため）。
        private val KEYWORDS = listOf("通話", "電話", "ボイス", "音声通話", "voice call", "call")
        private const val POLL_INTERVAL_MS = 400L
        private const val MAX_DUMP_NODES = 120
        private const val SAME_CANDIDATE_THROTTLE_MS = 2_000L
        /** ヘッダー領域: 画面高さの上位15% */
        private const val HEADER_HEIGHT_RATIO = 0.15
        /** ヘッダー右側: 画面幅の右側25% */
        private const val HEADER_RIGHT_RATIO = 0.75

        // v0.5: MyMazda調査モード用
        private const val SURVEY_MAX_DUMP_NODES = 150
        private const val SURVEY_DEBOUNCE_MS = 1_500L
        /** 調査ダンプの対象外（自アプリと Muse） */
        private val SURVEY_EXCLUDED_PACKAGES = setOf("jp.muse.cartrigger", "com.facebook.aura")

        // v0.7: MyMazda自動フロー用
        private const val MAZDA_POLL_INTERVAL_MS = 500L
        private const val MAZDA_MAX_DUMP_NODES = 150
        /** ステップ3で MyMazda を開き直す試行の間隔 */
        private const val MAZDA_RELAUNCH_INTERVAL_MS = 4_000L

        // v0.11: 「他アプリが前面に出たら中断」判定への猶予（グレース）
        /**
         * ステップ0の共有インテント送信後、MyMazda が前面に来るまで待つ時間。
         * v0.10 の通しテストで、共有画面への遷移が完了する前に中断判定が
         * 発火する競合が起きたため、この間は中断判定を始めない。
         */
        private const val MAZDA_START_WAIT_MS = 5_000L
        /**
         * 他アプリの前面化を検知してから中断するまでの継続時間。
         * この間に MyMazda が前面へ戻ればフローは継続する。ユーザーが
         * 本当に別アプリへ切り替えた場合は、この時間の経過後に中断される。
         */
        private const val MAZDA_OTHER_APP_GRACE_MS = 3_000L

        // v0.10: 画面ウォッチ方式用
        private const val WATCH_POLL_INTERVAL_MS = 1_000L

        /** 接続中のサービスインスタンス（実態ベースの接続判定に使う） */
        @Volatile
        var connectedInstance: MuseAccessibilityService? = null
            private set

        val isConnected: Boolean
            get() = connectedInstance != null
    }

    private val handler = Handler(Looper.getMainLooper())

    // v0.5: 調査ダンプのデバウンス用（同一画面の連続イベントをまとめる）
    private var lastSurveyKey: String? = null
    private var lastSurveyMs: Long = 0L

    /** ポーリング対象として見ているアームの期限（変わったらアームセッションが新規） */
    private var seenArmUntilMs: Long = 0L
    private var wasArmed: Boolean = false
    private var lastCandidateKey: String? = null
    private var lastCandidateAttemptMs: Long = 0L

    private val pollRunnable = object : Runnable {
        override fun run() {
            processIfArmed()
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    // v0.7: MyMazda自動フロー用ポーリング（約500ms間隔）
    private val mazdaPollRunnable = object : Runnable {
        override fun run() {
            processMazdaFlow()
            handler.postDelayed(this, MAZDA_POLL_INTERVAL_MS)
        }
    }

    /** ステップ6でタップした送信ボタンの識別キー（ステップ7での二重タップ防止） */
    private var mazdaLastSendKey: String? = null

    // v0.11: 他アプリ前面化の猶予（グレース）判定用
    /** グレース状態を追跡しているフローの開始時刻（フローが変わったら状態をリセットする） */
    private var mazdaGraceFlowStartedMs: Long = 0L
    /** 他アプリが前面にいることを最初に検知した時刻（0 = 猶予中でない） */
    private var mazdaOtherAppSinceMs: Long = 0L
    /** 猶予開始のログを出したか（ポーリングごとのログ氾濫防止） */
    private var mazdaGraceLogEmitted: Boolean = false
    /** ステップ0後の前面待ちのログを出したか */
    private var mazdaStartWaitLogEmitted: Boolean = false

    // v0.10: 画面ウォッチ用ポーリング（約1秒間隔）
    private val watchPollRunnable = object : Runnable {
        override fun run() {
            processScreenWatch()
            handler.postDelayed(this, WATCH_POLL_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connectedInstance = this
        AppLog.log("ユーザー補助サービスが接続されました")
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
        handler.removeCallbacks(mazdaPollRunnable)
        handler.post(mazdaPollRunnable)
        handler.removeCallbacks(watchPollRunnable)
        handler.post(watchPollRunnable)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (connectedInstance === this) connectedInstance = null
        AppLog.log("ユーザー補助サービスがアンバインドされました（接続が切れました）")
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        AppLog.log("ユーザー補助サービスが中断されました")
    }

    override fun onDestroy() {
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacks(mazdaPollRunnable)
        handler.removeCallbacks(watchPollRunnable)
        if (connectedInstance === this) connectedInstance = null
        AppLog.log("ユーザー補助サービスが終了しました（接続が切れました）")
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // v0.5: 調査モードが ON なら、他アプリ画面のノードツリーを記録する
        handleSurveyEvent(event)
        // ポーリングが主経路。イベントが来たら間隔を待たずに一度処理する。
        processIfArmed()
        processMazdaFlow()
        processScreenWatch()
    }

    /**
     * v0.5: MyMazda調査モード。
     * ON の間、TYPE_WINDOW_STATE_CHANGED を監視し、フォアグラウンドが
     * 自アプリ（jp.muse.cartrigger）と Muse（com.facebook.aura）以外のとき、
     * その画面のノードツリーをダンプする。想定用途は MyMazda の各画面
     * （ホーム、お気に入り一覧、詳細、送信確認）の記録。
     * 連続イベントは「パッケージ＋クラス名」単位で 1.5 秒デバウンスする。
     */
    private fun handleSurveyEvent(event: AccessibilityEvent) {
        if (!MyMazdaSurvey.enabled) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg in SURVEY_EXCLUDED_PACKAGES) return
        val className = event.className?.toString().orEmpty()
        val key = "$pkg/$className"
        val now = SystemClock.uptimeMillis()
        if (key == lastSurveyKey && now - lastSurveyMs < SURVEY_DEBOUNCE_MS) return
        lastSurveyKey = key
        lastSurveyMs = now

        AppLog.log("調査ダンプ: package=$pkg class=$className")
        val root = try {
            val active = rootInActiveWindow
            if (active != null && active.packageName?.toString() == pkg) active else event.source
        } catch (e: Exception) {
            AppLog.log("調査ダンプ: ルートノード取得で例外 (${e.javaClass.simpleName}: ${e.message})")
            null
        }
        if (root == null) {
            AppLog.log("調査ダンプ: ルートノードが取得できませんでした（この画面は記録できません）")
            return
        }
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collect(root, nodes)
        AppLog.log("調査ダンプ: 全 ${nodes.size} ノード（上限 $SURVEY_MAX_DUMP_NODES 件まで出力）")
        nodes.take(SURVEY_MAX_DUMP_NODES).forEachIndexed { i, node -> dumpSurveyNode(i, node) }
        if (nodes.size > SURVEY_MAX_DUMP_NODES) {
            AppLog.log("調査ダンプ: ノード数が上限を超えたため、残り ${nodes.size - SURVEY_MAX_DUMP_NODES} 件は省略しました")
        }
    }

    private fun dumpSurveyNode(index: Int, node: AccessibilityNodeInfo) {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        AppLog.log(
            "調査 ノード#$index: text='${node.text}' desc='${node.contentDescription}' " +
                "class=${node.className} bounds=$rect clickable=${node.isClickable} enabled=${node.isEnabled}"
        )
    }

    private fun processIfArmed() {
        if (!AutoTapController.isArmed) {
            if (wasArmed) {
                wasArmed = false
                if (AutoTapController.targetPackage != null) {
                    AppLog.log("方式F: アーム期限（${AutoTapController.ARM_DURATION_MS / 1000}秒）が切れました。ボイスモード（電話ボタン）はタップされませんでした")
                    AutoTapController.disarm("期限切れ")
                }
            }
            return
        }
        wasArmed = true

        // 新しいアームセッションなら候補スロットルの状態をリセット
        if (seenArmUntilMs != AutoTapController.armedUntilMs) {
            seenArmUntilMs = AutoTapController.armedUntilMs
            lastCandidateKey = null
            lastCandidateAttemptMs = 0L
        }

        val target = AutoTapController.targetPackage ?: return
        val root = try {
            rootInActiveWindow
        } catch (e: Exception) {
            AppLog.log("方式F: ルートノード取得で例外 (${e.javaClass.simpleName}: ${e.message})")
            null
        } ?: return
        if (root.packageName?.toString() != target) return

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collect(root, allNodes)

        // 初回検出時: ノードツリーをダンプ（ボタン特定のための診断情報）。
        // 電話ボタンはヘッダー領域にあるため、ヘッダー候補を先に分けて出す。
        if (!AutoTapController.dumpedThisArm) {
            AutoTapController.markDumped()
            AppLog.log(
                "方式F: 対象アプリ（$target）のウィンドウを検出しました。" +
                    "ボイスモード（右上の電話ボタン）を探します"
            )
            val headerNodes = allNodes.filter { isInHeader(it) }
            AppLog.log("方式F: ヘッダー候補（画面上位15%のノード ${headerNodes.size} 件）を先に出力します")
            headerNodes.forEachIndexed { i, node -> dumpNode("ヘッダー候補#$i", node) }
            AppLog.log(
                "方式F: 全体ダンプ（全 ${allNodes.size} ノード、上限 $MAX_DUMP_NODES 件）"
            )
            allNodes.take(MAX_DUMP_NODES).forEachIndexed { i, node -> dumpNode("#$i", node) }
            if (allNodes.size > MAX_DUMP_NODES) {
                AppLog.log("方式F: ノード数が上限を超えたため、残り ${allNodes.size - MAX_DUMP_NODES} 件は省略しました")
            }
        }

        val now = SystemClock.uptimeMillis()

        // 優先1: ボイスモード系のラベルを持ち、ヘッダー領域にあるノード
        val priority1 = allNodes.filter { node ->
            val label = labelOf(node)
            label.isNotEmpty() &&
                KEYWORDS.any { kw -> label.lowercase().contains(kw.lowercase()) } &&
                isInHeader(node)
        }
        if (priority1.isNotEmpty()) {
            AppLog.log("方式F: 優先1候補（ボイスモード系ラベル＋ヘッダー領域）が ${priority1.size} 件見つかりました")
            for (node in priority1) {
                if (tryCandidate(node, now)) return
            }
            return
        }

        // 優先2: ラベルがなくても、ヘッダー領域の右側にあるクリック可能なアイコン系ノード。
        // 複数ある場合は最も右にあるものを選ぶ（電話ボタンは右上端にある想定）。
        val priority2 = allNodes.filter { node ->
            isInHeader(node) && isInHeaderRight(node) && isIconLike(node) &&
                (node.isClickable || findClickableParent(node) != null)
        }
        if (priority2.isNotEmpty()) {
            AppLog.log("方式F: 優先2候補（ヘッダー右側のアイコン系）が ${priority2.size} 件見つかりました")
            priority2.forEach { node ->
                val rect = Rect()
                node.getBoundsInScreen(rect)
                AppLog.log("方式F: 優先2候補: desc='${node.contentDescription}' class=${node.className} bounds=$rect")
            }
            val chosen = priority2.maxByOrNull { node ->
                val rect = Rect()
                node.getBoundsInScreen(rect)
                rect.centerX()
            } ?: return
            tryCandidate(chosen, now)
            return
        }

        // 候補なし: ダンプから特定する方針のため、ここではタップしない
    }

    /** 候補1件へのタップ試行（同一候補は2秒に1回まで）。試行したら true */
    private fun tryCandidate(node: AccessibilityNodeInfo, now: Long): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val key = "${labelOf(node)}@$rect"
        if (key == lastCandidateKey && now - lastCandidateAttemptMs < SAME_CANDIDATE_THROTTLE_MS) {
            return false
        }
        lastCandidateKey = key
        lastCandidateAttemptMs = now
        attemptTap(node, labelOf(node))
        return true
    }

    /** ノードの中心が画面高さの上位15%（ヘッダー領域）にあるか */
    private fun isInHeader(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.height() <= 0) return false
        val headerBottom = (resources.displayMetrics.heightPixels * HEADER_HEIGHT_RATIO).toInt()
        return rect.centerY() <= headerBottom
    }

    /** ノードの中心が画面幅の右側25%にあるか */
    private fun isInHeaderRight(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0) return false
        val rightStart = (resources.displayMetrics.widthPixels * HEADER_RIGHT_RATIO).toInt()
        return rect.centerX() >= rightStart
    }

    private fun isIconLike(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString().orEmpty()
        return cls.contains("ImageButton") || cls.contains("ImageView") ||
            cls.contains("Button") || node.contentDescription != null
    }

    private fun attemptTap(node: AccessibilityNodeInfo, label: String) {
        val clickTarget = if (node.isClickable) node else findClickableParent(node)
        if (clickTarget != null) {
            val rect = Rect()
            clickTarget.getBoundsInScreen(rect)
            val ok = try {
                clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (e: Exception) {
                AppLog.log("方式F: ACTION_CLICK で例外 (${e.javaClass.simpleName}: ${e.message})")
                false
            }
            AppLog.log("方式F: ボイスモード（電話ボタン）のタップ試行（ラベル: '$label'）bounds=$rect -> ACTION_CLICK 結果=$ok")
            if (ok) {
                AutoTapController.disarm("タップ成功")
                return
            }
            AppLog.log("方式F: ACTION_CLICK が false のため、ジェスチャータップにフォールバックします")
        } else {
            AppLog.log("方式F: クリック可能なノード／親が見つからないため、ジェスチャータップを試みます（ボイスモードの電話ボタン候補: '$label'）")
        }
        dispatchGestureTap(node, label)
    }

    private fun dispatchGestureTap(node: AccessibilityNodeInfo, label: String) {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) {
            AppLog.log("方式F: ジェスチャータップ失敗（bounds が空です）: '$label' bounds=$rect")
            return
        }
        val cx = rect.centerX().toFloat()
        val cy = rect.centerY().toFloat()
        val path = Path().apply { moveTo(cx, cy) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 100L))
            .build()
        val accepted = try {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    AppLog.log("方式F: ジェスチャータップ完了（ボイスモードの電話ボタン候補: '$label'）中心=($cx, $cy)")
                    AutoTapController.disarm("タップ成功（ジェスチャー）")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    AppLog.log("方式F: ジェスチャータップがキャンセルされました（ボイスモードの電話ボタン候補: '$label'）")
                }
            }, null)
        } catch (e: Exception) {
            AppLog.log("方式F: dispatchGesture で例外 (${e.javaClass.simpleName}: ${e.message})")
            false
        }
        AppLog.log("方式F: ジェスチャータップを送信しました（受け付け=$accepted、ボイスモードの電話ボタン候補: '$label'）中心=($cx, $cy)")
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collect(child, out)
        }
    }

    private fun findClickableParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current = node.parent
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable) return current
            current = current.parent
            depth++
        }
        return null
    }

    private fun labelOf(node: AccessibilityNodeInfo): String {
        val desc = node.contentDescription?.toString().orEmpty()
        val text = node.text?.toString().orEmpty()
        return listOf(desc, text).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun dumpNode(tag: String, node: AccessibilityNodeInfo) {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        AppLog.log(
            "方式F ノード$tag: text='${node.text}' desc='${node.contentDescription}' " +
                "class=${node.className} bounds=$rect clickable=${node.isClickable} enabled=${node.isEnabled}"
        )
    }

    // =====================================================================
    // v0.10: 画面ウォッチ方式（目的地マーカーの検出）
    //
    // v0.9 の通知メールボックス方式は、Muse アプリがフォアグラウンドに
    // ある状態では通知が立たず検知できないことが判明したため、ユーザー
    // 判断で不採用になった（通知リスナーは撤去済み、併用もしない）。
    // 代わりに、画面ウォッチ有効（既定 ON）かつ自動フロー実行中でなく、
    // 方式Fのアーム中でもないとき、Muse（com.facebook.aura）が
    // フォアグラウンドの間だけ約1秒間隔でそのウィンドウの全ノード
    // テキストを走査し、マーカー行
    //   `POI送信:<ペアリングコード>|<名称>|<緯度>|<経度>`
    // を検出する。照合と受理後の処理は ScreenWatch 側で行う。
    // プライバシー配慮: 走査はパターン照合のみで、マーカー以外の
    // テキストはログにも保存にも残さない。
    // =====================================================================

    private fun processScreenWatch() {
        if (!ScreenWatch.isEnabled(this)) return
        // 自動フロー実行中は MyMazda 側の操作に専念する（誤検出・二重開始防止）
        if (MyMazdaAutoFlow.step != MyMazdaAutoFlow.Step.IDLE) return
        // 方式Fのアーム中はボイスボタンのタップに専念する
        if (AutoTapController.isArmed) return

        val root = try {
            rootInActiveWindow
        } catch (e: Exception) {
            null
        } ?: return
        if (root.packageName?.toString() != ScreenWatch.TARGET_PACKAGE) return

        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collect(root, nodes)
        val texts = ArrayList<String>(nodes.size * 2)
        for (node in nodes) {
            node.text?.toString()?.let { texts.add(it) }
            node.contentDescription?.toString()?.let { texts.add(it) }
        }
        ScreenWatch.scanTexts(applicationContext, texts)
    }

    // =====================================================================
    // v0.7: MyMazda自動フロー（ステートマシン）
    //
    // MyMazdaAutoFlow が保持するステップに従い、MyMazda（com.interrait.mymazda）
    // のウィンドウを約500ms間隔でポーリングし、画面ごとにテキストベースで
    // ノードを探してタップする:
    //   1. 「お気に入りに登録」ボタン
    //   2. 登録完了ダイアログの「OK」
    //   3. ホーム画面の「マップ検索」（前面になければ MyMazda を開き直す）
    //   4. マップ画面の「お気に入り」タブ
    //   5. お気に入り一覧の対象項目（対象目的地名を含む。v0.9でパラメータ化）
    //   6. 詳細画面の送信ボタン（「目的地送信」→「車両に送信」→「送信」）
    //   7. 確認ダイアログの「送信」／「OK」／「はい」
    // 各ステップの制限は15秒・全体は90秒。想定ノードが見つからないまま
    // 制限を超えたら、その画面のノードダンプを残して停止する。
    // 安全策: MyMazda 以外のパッケージが前面に来たら中断するが、v0.11 で
    // 猶予（グレース）を導入した（ステップ3の開き直し遷移と、開始直後の
    // 自アプリ前面は従来どおり例外）:
    //  - ステップ0の共有インテント送信後は、MyMazda が前面に来るまで
    //    最大5秒待ってから中断判定を始める（画面遷移完了前の誤判定防止）。
    //  - それ以外でも、他アプリの前面化が約3秒継続した場合のみ中断する。
    //    その間に MyMazda が前面へ戻れば継続する。
    // 猶予はステップ制限（15秒）の内側に収まる（ステップタイムアウトの
    // 判定が前面判定より先に行われるため、猶予で制限は延長されない）。
    // =====================================================================

    private fun processMazdaFlow() {
        val flow = MyMazdaAutoFlow
        if (flow.step == MyMazdaAutoFlow.Step.IDLE) {
            resetMazdaGrace()
            return
        }
        // 新しいフローが始まっていたら猶予の状態をリセットする
        if (mazdaGraceFlowStartedMs != flow.startedMs) {
            mazdaGraceFlowStartedMs = flow.startedMs
            resetMazdaGrace()
        }

        // 全体タイムアウト
        if (flow.isFlowExpired) {
            AppLog.log("自動フロー: 全体制限時間（${MyMazdaAutoFlow.TOTAL_TIMEOUT_MS / 1000}秒）を超えたため停止します")
            dumpMazdaScreenIfForeground("全体タイムアウト時")
            flow.onFlowFailed()
            flow.disarm("全体タイムアウト")
            return
        }

        val root = try {
            rootInActiveWindow
        } catch (e: Exception) {
            AppLog.log("自動フロー: ルートノード取得で例外 (${e.javaClass.simpleName}: ${e.message})")
            null
        }
        val pkg = root?.packageName?.toString()

        // ステップタイムアウト（前面がどこであっても判定する）
        if (flow.isStepExpired) {
            AppLog.log("自動フロー: ${flow.step.label} の制限時間（${MyMazdaAutoFlow.STEP_TIMEOUT_MS / 1000}秒）を超えたため停止します")
            if (pkg == MyMazdaAutoFlow.TARGET_PACKAGE && root != null) {
                dumpMazdaScreen(root, "ステップタイムアウト時")
            } else {
                AppLog.log("自動フロー: タイムアウト時の前面パッケージは ${pkg ?: "不明"} でした（ダンプ対象外）")
            }
            flow.onFlowFailed()
            flow.disarm("ステップタイムアウト")
            return
        }

        if (root == null || pkg == null) return // 次のポーリングで再試行

        if (pkg != MyMazdaAutoFlow.TARGET_PACKAGE) {
            handleMazdaNotForeground(pkg)
            return
        }

        // v0.11: MyMazda が前面にある。猶予中だった場合は復帰を記録して継続する
        if (mazdaOtherAppSinceMs != 0L) {
            AppLog.log("自動フロー: MyMazdaが前面に復帰したため継続します")
            resetMazdaGrace()
        } else if (mazdaStartWaitLogEmitted) {
            AppLog.log("自動フロー: MyMazdaが前面に来ました（共有画面への遷移を確認）")
            mazdaStartWaitLogEmitted = false
        }

        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collect(root, nodes)

        when (flow.step) {
            MyMazdaAutoFlow.Step.REGISTER -> {
                // 登録完了ダイアログが既に出ていればステップ2へ
                if (findMazdaNode(nodes, "お気に入り登録の完了") != null) {
                    AppLog.log("自動フロー: ステップ1: 登録完了ダイアログが既に表示されています")
                    flow.advance(MyMazdaAutoFlow.Step.REGISTER_OK)
                    return
                }
                val button = findMazdaNode(nodes, "お気に入りに登録")
                if (button != null) {
                    AppLog.log("自動フロー: ステップ1: 「お気に入りに登録」ボタンが見つかりました")
                    tapMazdaNode(button, "「お気に入りに登録」ボタン")
                    flow.advance(MyMazdaAutoFlow.Step.REGISTER_OK)
                }
            }

            MyMazdaAutoFlow.Step.REGISTER_OK -> {
                if (findMazdaNode(nodes, "お気に入り登録の完了") != null) {
                    val ok = findMazdaNode(nodes, "OK")
                    if (ok != null) {
                        AppLog.log("自動フロー: ステップ2: 登録完了ダイアログの「OK」が見つかりました")
                        tapMazdaNode(ok, "登録完了ダイアログの「OK」")
                        flow.advance(MyMazdaAutoFlow.Step.GO_HOME)
                    }
                }
            }

            MyMazdaAutoFlow.Step.GO_HOME -> {
                val row = findMazdaNode(nodes, "マップ検索")
                if (row != null) {
                    AppLog.log("自動フロー: ステップ3: ホーム画面の「マップ検索」が見つかりました")
                    tapMazdaNode(row, "「マップ検索」の行")
                    flow.advance(MyMazdaAutoFlow.Step.MAP_FAVORITES)
                }
                // ホーム以外の MyMazda 画面（スプラッシュ等）なら読み込み待ち
            }

            MyMazdaAutoFlow.Step.MAP_FAVORITES -> {
                val tab = findMazdaNode(nodes, "お気に入り")
                if (tab != null) {
                    AppLog.log("自動フロー: ステップ4: 「お気に入り」タブが見つかりました")
                    tapMazdaNode(tab, "「お気に入り」タブ")
                    flow.advance(MyMazdaAutoFlow.Step.FAVORITE_ITEM)
                }
            }

            MyMazdaAutoFlow.Step.FAVORITE_ITEM -> {
                val item = findMazdaNode(nodes, flow.targetName)
                if (item != null) {
                    AppLog.log(
                        "自動フロー: ステップ5: お気に入り一覧で「${flow.targetName}」を含む項目が見つかりました"
                    )
                    tapMazdaNode(item, "お気に入り項目「${flow.targetName}」")
                    flow.advance(MyMazdaAutoFlow.Step.DETAIL_SEND)
                }
            }

            MyMazdaAutoFlow.Step.DETAIL_SEND -> {
                val button = findMazdaNode(nodes, "目的地送信", "車両に送信", "送信")
                if (button != null) {
                    AppLog.log(
                        "自動フロー: ステップ6: 送信ボタン（'${labelOf(button)}'）が見つかりました"
                    )
                    mazdaLastSendKey = mazdaNodeKey(button)
                    tapMazdaNode(button, "送信ボタン")
                    flow.advance(MyMazdaAutoFlow.Step.CONFIRM)
                }
            }

            MyMazdaAutoFlow.Step.CONFIRM -> {
                // ステップ6で押したのと同じボタンは対象外（二重タップ防止）
                val button = findMazdaNode(nodes, "送信", "OK", "はい", excludeKey = mazdaLastSendKey)
                if (button != null) {
                    AppLog.log(
                        "自動フロー: ステップ7: 確認ダイアログのボタン（'${labelOf(button)}'）が見つかりました"
                    )
                    tapMazdaNode(button, "確認ダイアログのボタン")
                    AppLog.log(
                        "自動フロー: 完了しました（目的地「${flow.targetName}」を送信する一連の操作を終えました）"
                    )
                    flow.onFlowSucceeded()
                    flow.disarm("完了")
                } else if (findMazdaNode(nodes, "マップ検索") != null) {
                    // ダイアログが出ずにホームへ戻った場合は、送信が完了した可能性が高い
                    AppLog.log("自動フロー: ステップ7: 確認ダイアログは表示されず、ホーム画面に戻りました。送信は完了した可能性があります")
                    flow.onFlowSucceeded()
                    flow.disarm("完了（ダイアログなし）")
                }
            }

            MyMazdaAutoFlow.Step.IDLE -> Unit
        }
    }

    /** v0.11: 他アプリ前面化の猶予（グレース）状態をリセットする */
    private fun resetMazdaGrace() {
        mazdaOtherAppSinceMs = 0L
        mazdaGraceLogEmitted = false
        mazdaStartWaitLogEmitted = false
    }

    /**
     * MyMazda が前面にないときの処理。
     * - ステップ3: 共有画面が閉じて前面が自アプリ／ランチャー等に移るのは想定内。
     *   MyMazda のランチャーIntentで開き直す（4秒に1回まで）。
     * - ステップ1で自アプリが前面: 共有画面が開くまでの間は正常として許容する
     *   （開けなければステップ制限（15秒）でタイムアウト停止する）。
     * - ステップ1の開始直後（ステップ0の共有送信から5秒以内）: 共有画面への
     *   遷移待ちとして、どのアプリが前面でも中断判定を始めない（v0.11）。
     *   v0.10 ではこの遷移完了前に中断判定が発火し、共有画面は正常に出て
     *   いたのにフローが中断する競合が起きた。
     * - それ以外: 即座には中断せず、他アプリの前面化が約3秒継続した場合のみ
     *   中断する（v0.11）。その間に MyMazda が前面へ戻れば継続する
     *   （復帰は processMazdaFlow 側で検知してログに残す）。
     * いずれの猶予もステップ制限（15秒）の内側であり、制限は延長されない。
     */
    private fun handleMazdaNotForeground(pkg: String) {
        val flow = MyMazdaAutoFlow
        val now = SystemClock.uptimeMillis()
        when {
            flow.step == MyMazdaAutoFlow.Step.GO_HOME -> {
                if (now - flow.lastRelaunchMs >= MAZDA_RELAUNCH_INTERVAL_MS) {
                    flow.lastRelaunchMs = now
                    relaunchMyMazda()
                }
            }
            flow.step == MyMazdaAutoFlow.Step.REGISTER &&
                pkg == packageName -> {
                // 共有画面が開くまでの間、自アプリが前面なのは正常。
                // 開けなければステップ制限（15秒）でタイムアウト停止する。
                // 自アプリ前面は「他アプリの前面化」ではないため猶予も解除する。
                mazdaOtherAppSinceMs = 0L
                mazdaGraceLogEmitted = false
            }
            flow.step == MyMazdaAutoFlow.Step.REGISTER &&
                now - flow.startedMs < MAZDA_START_WAIT_MS -> {
                // v0.11: ステップ0の共有インテント送信直後は、MyMazda が
                // 前面に来るまで最大5秒待つ。この間は中断判定を始めない。
                if (!mazdaStartWaitLogEmitted) {
                    mazdaStartWaitLogEmitted = true
                    AppLog.log(
                        "自動フロー: 共有画面（MyMazda）が前面に来るのを待っています" +
                            "（最大${MAZDA_START_WAIT_MS / 1000}秒、現在は $pkg が前面）"
                    )
                }
            }
            else -> {
                // v0.11: 一般の猶予（グレース）。他アプリの前面化が約3秒
                // 継続した場合のみ中断する。前面のアプリが途中で別の
                // アプリに変わっても、猶予の起点は最初の検知時刻のまま。
                if (mazdaOtherAppSinceMs == 0L) {
                    mazdaOtherAppSinceMs = now
                }
                if (!mazdaGraceLogEmitted) {
                    mazdaGraceLogEmitted = true
                    AppLog.log(
                        "自動フロー: 他アプリ前面を検知、猶予中（最大${MAZDA_OTHER_APP_GRACE_MS / 1000}秒）: $pkg"
                    )
                }
                if (now - mazdaOtherAppSinceMs >= MAZDA_OTHER_APP_GRACE_MS) {
                    AppLog.log(
                        "自動フロー: 中断します。MyMazda以外のアプリ（$pkg）が前面のまま" +
                            "${MAZDA_OTHER_APP_GRACE_MS / 1000}秒が経過しました"
                    )
                    resetMazdaGrace()
                    flow.onFlowFailed()
                    flow.disarm("他アプリが前面に出たため中断")
                }
                // 猶予中は次のポーリングで再判定する
            }
        }
    }

    /** ステップ3: MyMazda をランチャーIntentで開き直す */
    private fun relaunchMyMazda() {
        try {
            val intent = packageManager.getLaunchIntentForPackage(MyMazdaAutoFlow.TARGET_PACKAGE)
            if (intent == null) {
                AppLog.log("自動フロー: ステップ3: MyMazdaのランチャーIntentが取得できませんでした")
                return
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            AppLog.log("自動フロー: ステップ3: MyMazdaを開き直しました（ホーム画面を待ちます）")
        } catch (e: Exception) {
            AppLog.log("自動フロー: ステップ3: MyMazdaの再起動で例外 (${e.javaClass.simpleName}: ${e.message})")
        }
    }

    /**
     * テキスト／説明にキーワードを含むノードを探す（キーワードの順が優先順位）。
     * bounds が空のノード（画面外要素）は対象外。excludeKey と一致するノードは除く。
     */
    private fun findMazdaNode(
        nodes: List<AccessibilityNodeInfo>,
        vararg keywords: String,
        excludeKey: String? = null
    ): AccessibilityNodeInfo? {
        for (keyword in keywords) {
            val hit = nodes.firstOrNull { node ->
                val rect = Rect()
                node.getBoundsInScreen(rect)
                rect.width() > 0 && rect.height() > 0 &&
                    (excludeKey == null || mazdaNodeKey(node) != excludeKey) &&
                    (node.text?.toString()?.contains(keyword) == true ||
                        node.contentDescription?.toString()?.contains(keyword) == true)
            }
            if (hit != null) return hit
        }
        return null
    }

    private fun mazdaNodeKey(node: AccessibilityNodeInfo): String {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return "${labelOf(node)}@$rect"
    }

    /** 自動フロー用のタップ（ACTION_CLICK → 失敗時はジェスチャータップ） */
    private fun tapMazdaNode(node: AccessibilityNodeInfo, what: String) {
        val clickTarget = if (node.isClickable) node else findClickableParent(node)
        if (clickTarget != null) {
            val ok = try {
                clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (e: Exception) {
                AppLog.log("自動フロー: $what の ACTION_CLICK で例外 (${e.javaClass.simpleName}: ${e.message})")
                false
            }
            AppLog.log("自動フロー: $what をタップしました（ACTION_CLICK 結果=$ok）")
            if (ok) return
            AppLog.log("自動フロー: ACTION_CLICK が false のため、ジェスチャータップにフォールバックします")
        } else {
            AppLog.log("自動フロー: $what にクリック可能なノード／親がないため、ジェスチャータップを試みます")
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) {
            AppLog.log("自動フロー: ジェスチャータップ失敗（bounds が空です）: $what bounds=$rect")
            return
        }
        val cx = rect.centerX().toFloat()
        val cy = rect.centerY().toFloat()
        val path = Path().apply { moveTo(cx, cy) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 100L))
            .build()
        val accepted = try {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    AppLog.log("自動フロー: ジェスチャータップ完了（$what）中心=($cx, $cy)")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    AppLog.log("自動フロー: ジェスチャータップがキャンセルされました（$what）")
                }
            }, null)
        } catch (e: Exception) {
            AppLog.log("自動フロー: dispatchGesture で例外 (${e.javaClass.simpleName}: ${e.message})")
            false
        }
        AppLog.log("自動フロー: $what へジェスチャータップを送信しました（受け付け=$accepted）中心=($cx, $cy)")
    }

    /** 前面が MyMazda のときだけ、その画面をダンプする */
    private fun dumpMazdaScreenIfForeground(reason: String) {
        val root = try {
            rootInActiveWindow
        } catch (e: Exception) {
            null
        } ?: return
        if (root.packageName?.toString() != MyMazdaAutoFlow.TARGET_PACKAGE) return
        dumpMazdaScreen(root, reason)
    }

    private fun dumpMazdaScreen(root: AccessibilityNodeInfo, reason: String) {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collect(root, nodes)
        AppLog.log(
            "自動フロー ダンプ（$reason）: package=${root.packageName} " +
                "全 ${nodes.size} ノード（上限 $MAZDA_MAX_DUMP_NODES 件まで出力）"
        )
        nodes.take(MAZDA_MAX_DUMP_NODES).forEachIndexed { i, node ->
            val rect = Rect()
            node.getBoundsInScreen(rect)
            AppLog.log(
                "自動フロー ノード#$i: text='${node.text}' desc='${node.contentDescription}' " +
                    "class=${node.className} bounds=$rect clickable=${node.isClickable} enabled=${node.isEnabled}"
            )
        }
        if (nodes.size > MAZDA_MAX_DUMP_NODES) {
            AppLog.log("自動フロー ダンプ: ノード数が上限を超えたため、残り ${nodes.size - MAZDA_MAX_DUMP_NODES} 件は省略しました")
        }
    }
}
