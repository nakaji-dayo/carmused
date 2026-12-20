package jp.muse.cartrigger

import android.content.Context
import android.os.SystemClock

/**
 * v0.7: MyMazda自動フローの状態管理。
 *
 * ユーザーの普段の手順（Googleマップ等で検索 → 共有で MyMazda のお気に入りに
 * 登録 → お気に入り一覧から送信）を一気通貫で自動化する試み。
 * v0.6 の実機調査で確定した事実:
 *  - 共有D（place形式URL）を POIShareActivity（com.interrait.mymazda）へ
 *    ACTION_SEND すると SDMPOIShareActivity が開き、「お気に入りに登録」
 *    ボタンを押すと登録完了ダイアログ（「お気に入り登録の完了」＋「OK」）が出る。
 *  - ホーム画面（CVNavActivity）には「マップ検索」の行がある。
 *  - マップ画面（SDMCVMapActivity）の下部タブに「お気に入り」がある。
 *
 * このオブジェクトは「アーム」状態（現在ステップ・全体期限・ステップ期限）を
 * 保持するだけで、実際のノード探索とタップは MuseAccessibilityService 側の
 * ポーリング（約500ms間隔）が行う。誤操作防止のため:
 *  - 全体制限 90 秒、各ステップ制限 15 秒。超過したらダンプを残して停止する。
 *  - MyMazda 以外のパッケージが前面に来たら中断する（ステップ3の
 *    「MyMazda を開き直す」遷移だけは例外として扱う。サービス側で判定）。
 *  - v0.11: 中断判定には猶予（グレース）がある。ステップ0の共有送信後は
 *    MyMazda が前面に来るまで最大5秒待ち、それ以外でも他アプリの前面化が
 *    約3秒継続した場合のみ中断する（サービス側で判定）。猶予はステップ
 *    制限の内側に収まり、制限時間は延長されない。
 */
object MyMazdaAutoFlow {

    /** 自動化の対象アプリ */
    const val TARGET_PACKAGE = "com.interrait.mymazda"

    /** フロー全体の制限時間 */
    const val TOTAL_TIMEOUT_MS = 90_000L

    /** 各ステップの制限時間 */
    const val STEP_TIMEOUT_MS = 15_000L

    enum class Step(val label: String) {
        IDLE("未実行"),
        REGISTER("ステップ1: 「お気に入りに登録」ボタン"),
        REGISTER_OK("ステップ2: 登録完了ダイアログの「OK」"),
        GO_HOME("ステップ3: ホーム画面の「マップ検索」"),
        MAP_FAVORITES("ステップ4: マップ画面の「お気に入り」タブ"),
        FAVORITE_ITEM("ステップ5: お気に入り一覧の対象項目"),
        DETAIL_SEND("ステップ6: 詳細画面の送信ボタン"),
        CONFIRM("ステップ7: 確認ダイアログの確定")
    }

    @Volatile
    var step: Step = Step.IDLE
        private set

    /** フロー開始時刻（起動直後の前面遷移の猶予判定に使う） */
    @Volatile
    var startedMs: Long = 0L
        private set

    @Volatile
    private var flowDeadlineMs: Long = 0L

    @Volatile
    private var stepDeadlineMs: Long = 0L

    /** ステップ3で MyMazda のランチャー起動を最後に試みた時刻（連投防止） */
    @Volatile
    var lastRelaunchMs: Long = 0L

    // ---- v0.9: 対象目的地のパラメータ化（目的地パラメータ対応） ----
    // 手動の「自動フロー実行」ではサンプル（東京駅）が入り、画面ウォッチ
    // 経由ではマーカーの名称・緯度・経度が入る。ステートマシン側
    // （MuseAccessibilityService）はこの値を参照して項目を照合する。

    @Volatile
    var targetName: String = MyMazdaProbe.SAMPLE_NAME
        private set

    @Volatile
    var targetLat: Double = MyMazdaProbe.SAMPLE_LAT
        private set

    @Volatile
    var targetLon: Double = MyMazdaProbe.SAMPLE_LON
        private set

    /** 画面ウォッチ経由で開始したフローか（TTS 読み上げの対象判定に使う）。v0.9 では通知メールボックス経由だった */
    @Volatile
    var fromMailbox: Boolean = false
        private set

    val isArmed: Boolean
        get() = step != Step.IDLE && SystemClock.uptimeMillis() < flowDeadlineMs

    val isFlowExpired: Boolean
        get() = step != Step.IDLE && SystemClock.uptimeMillis() >= flowDeadlineMs

    val isStepExpired: Boolean
        get() = step != Step.IDLE && SystemClock.uptimeMillis() >= stepDeadlineMs

    fun statusLabel(): String {
        if (step == Step.IDLE) return "未実行"
        val remainSec =
            ((flowDeadlineMs - SystemClock.uptimeMillis()) / 1000).coerceAtLeast(0)
        return "${step.label}（全体残り約${remainSec}秒）"
    }

    /**
     * 自動フローを開始する（手動ボタン用。対象はサンプル目的地＝東京駅）。
     */
    fun start(context: Context): Boolean =
        startInternal(
            context,
            MyMazdaProbe.SAMPLE_NAME,
            MyMazdaProbe.SAMPLE_LAT,
            MyMazdaProbe.SAMPLE_LON,
            fromMailbox = false
        )

    /**
     * v0.9: 通知マーカー経由の開始口として追加。v0.10 では画面ウォッチ経由で呼ばれる（経路名は互換のため据え置き）。
     * 前提チェック（ユーザー補助接続・宛先保持）を満たさない場合は、
     * 理由をログに残し、TTS でも知らせて開始しない。
     */
    fun startFromMailbox(context: Context, name: String, lat: Double, lon: Double): Boolean {
        if (!MuseAccessibilityService.isConnected) {
            AppLog.log("目的地送信: 自動送信を開始できません（ユーザー補助サービスが未接続です。設定で一度オフ→オンし直してください）")
            PoiSpeaker.speakFailureWithReason(name, "ユーザー補助が接続されていません")
            return false
        }
        if (MyMazdaProbe.storedPackage(context) == null ||
            MyMazdaProbe.storedComponent(context) == null
        ) {
            AppLog.log("目的地送信: 自動送信を開始できません（共有の宛先 POIShareActivity が未保持です。先に「MyMazda候補を探す」を実行してください）")
            PoiSpeaker.speakFailureWithReason(name, "送信先の設定ができていません")
            return false
        }
        if (step != Step.IDLE) {
            AppLog.log("目的地送信: 自動フローが既に実行中のため、新しい目的地（$name）は開始しません")
            PoiSpeaker.speakFailureWithReason(name, "別の送信が実行中です")
            return false
        }
        PoiSpeaker.speakStart(name)
        return startInternal(context, name, lat, lon, fromMailbox = true)
    }

    /**
     * 自動フローの開始本体。
     * ステップ0として対象目的地の place 形式 URL を POIShareActivity へ共有し、
     * ステートマシンをアームする。ユーザー補助が未接続、または共有の宛先
     * （POIShareActivity のコンポーネント）が未保持の場合は開始しない。
     */
    private fun startInternal(
        context: Context,
        name: String,
        lat: Double,
        lon: Double,
        fromMailbox: Boolean
    ): Boolean {
        if (!MuseAccessibilityService.isConnected) {
            AppLog.log("自動フロー: ユーザー補助サービスが接続されていません。設定で一度オフ→オンし直してください")
            return false
        }
        if (MyMazdaProbe.storedPackage(context) == null ||
            MyMazdaProbe.storedComponent(context) == null
        ) {
            AppLog.log("自動フロー: 共有の宛先（POIShareActivity）が未保持です。先に「MyMazda候補を探す」を実行してください")
            return false
        }
        if (step != Step.IDLE) {
            AppLog.log("自動フロー: 既に実行中です（${step.label}）")
            return false
        }
        targetName = name
        targetLat = lat
        targetLon = lon
        this.fromMailbox = fromMailbox
        val now = SystemClock.uptimeMillis()
        startedMs = now
        flowDeadlineMs = now + TOTAL_TIMEOUT_MS
        stepDeadlineMs = now + STEP_TIMEOUT_MS
        lastRelaunchMs = 0L
        step = Step.REGISTER
        AppLog.log(
            "自動フロー: 開始します（対象=$TARGET_PACKAGE、全体制限 ${TOTAL_TIMEOUT_MS / 1000}秒、" +
                "各ステップ制限 ${STEP_TIMEOUT_MS / 1000}秒、目的地=$name、緯度=$lat、経度=$lon、" +
                "経由=${if (fromMailbox) "画面ウォッチ" else "手動"}）"
        )
        AppLog.log("自動フロー: ステップ0: 共有D（place形式URL）を POIShareActivity へ送信し、MyMazda自動化をアームしました")
        MyMazdaProbe.sharePlace(context, name, lat, lon)
        return true
    }

    /** 画面ウォッチ経由のフローが成功裏に完了したときの通知（TTS） */
    fun onFlowSucceeded() {
        if (fromMailbox) PoiSpeaker.speakSuccess(targetName)
    }

    /** 画面ウォッチ経由のフローが失敗・中断したときの通知（TTS） */
    fun onFlowFailed() {
        if (fromMailbox) PoiSpeaker.speakFailure(targetName)
    }

    /** 次のステップへ進み、ステップ期限をリセットする */
    fun advance(next: Step) {
        step = next
        stepDeadlineMs = SystemClock.uptimeMillis() + STEP_TIMEOUT_MS
        AppLog.log("自動フロー: 次は ${next.label} を待ちます（ステップ制限 ${STEP_TIMEOUT_MS / 1000}秒）")
    }

    fun disarm(reason: String) {
        if (step != Step.IDLE) {
            AppLog.log("自動フロー: アーム解除（$reason）")
        }
        step = Step.IDLE
        flowDeadlineMs = 0L
        stepDeadlineMs = 0L
    }
}
