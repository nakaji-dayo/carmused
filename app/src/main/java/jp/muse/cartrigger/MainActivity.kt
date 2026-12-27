package jp.muse.cartrigger

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 検証用メイン画面。
 * サービスの開始/停止、状態表示、Next シミュレート、簡易ログ表示を持つ。
 */
class MainActivity : Activity() {

    companion object {
        private const val REQUEST_CODE_CALL_REDIRECTION = 2001
    }

    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var accessibilityStatusText: TextView
    private lateinit var myMazdaStatusText: TextView
    private lateinit var keepAliveStatusText: TextView
    private lateinit var screenWatchStatusText: TextView
    private lateinit var callRedirectStatusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRuntimePermissions()
        // v0.10: ペアリングコードの初回生成と TTS の初期化
        // （コードは SharedPreferences に保持され、上書きインストールでも引き継がれる）
        MailboxStore.code(this)
        PoiSpeaker.init(this)
        buildUi()
        AppLog.log("アプリ画面を開きました")
        if (MuseAccessibilityService.isConnected) {
            AppLog.log("ユーザー補助サービスが接続されました")
        }
    }

    override fun onResume() {
        super.onResume()
        AppLog.listener = { runOnUiThread { refreshLog(); refreshStatus() } }
        TriggerService.stateListener = { runOnUiThread { refreshStatus() } }
        refreshStatus()
        refreshLog()
    }

    override fun onPause() {
        AppLog.listener = null
        TriggerService.stateListener = null
        super.onPause()
    }

    private fun buildUi() {
        val padding = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }

        val title = TextView(this).apply {
            text = "carmused（プロトタイプ）"
            textSize = 20f
        }
        root.addView(title)

        val description = TextView(this).apply {
            text = """
                外部デバイスのBluetooth「曲送り（Next）」ボタン2回押しで、デフォルトアシスタント
                （Museアプリ）を起動する検証用アプリです。

                ・判定間隔: 1回目のNextから ${TriggerService.DOUBLE_PRESS_WINDOW_MS}ms 以内に
                  2回目が来ればダブルプレス成立としてアシスタントを起動します。
                ・1回だけの場合は、シングルNextとして通常の曲送りの中継を試みます
                  （中継はベストエフォートで、届かない場合があります）。
                ・音楽再生中は音楽アプリがメディアボタンを握るため、
                  取りこぼす場合があります（既知の制約）。
            """.trimIndent()
            textSize = 13f
        }
        root.addView(description)

        statusText = TextView(this).apply {
            textSize = 15f
            setPadding(0, padding, 0, padding)
        }
        root.addView(statusText)

        val startButton = Button(this).apply {
            text = "サービス開始"
            setOnClickListener {
                startTriggerService(TriggerService.ACTION_START)
            }
        }
        root.addView(startButton, matchWrap())

        val stopButton = Button(this).apply {
            text = "サービス停止"
            setOnClickListener {
                val intent = Intent(this@MainActivity, TriggerService::class.java).apply {
                    action = TriggerService.ACTION_STOP
                }
                // 停止はサービス自身に届ける必要があるため startService で送る
                try {
                    startService(intent)
                } catch (e: Exception) {
                    AppLog.log("停止リクエスト送信に失敗: ${e.message}")
                }
            }
        }
        root.addView(stopButton, matchWrap())

        val simulateButton = Button(this).apply {
            text = "テスト: Next押下をシミュレート"
            setOnClickListener {
                startTriggerService(TriggerService.ACTION_SIMULATE_NEXT)
            }
        }
        root.addView(simulateButton, matchWrap())

        // ---- v0.8: メディアボタン受信の強化（無音再生キープアライブ） ----
        val keepAliveLabel = TextView(this).apply {
            text = """
                メディアボタン受信の強化（v0.8）
                実機で「待機中（ミュート表示）なのに曲送りが届かない」事象があったため、
                受信経路のログを増やしました（全コールバック＋生のキーイベント）。
                下のキープアライブを ON にすると、無音オーディオをループ再生して
                AudioFocus を保持し、「再生中セッション」として接続先デバイス側から
                transport コマンドを受けられる状態を作ります（既定は OFF）。
                他のアプリが再生を始めると AudioFocus を失い、自動で停止します。
            """.trimIndent()
            textSize = 13f
            setPadding(0, padding, 0, 0)
        }
        root.addView(keepAliveLabel)

        keepAliveStatusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, padding / 2, 0, 0)
        }
        root.addView(keepAliveStatusText)

        val keepAliveSwitch = android.widget.Switch(this).apply {
            text = "無音再生キープアライブ"
            textSize = 14f
            isChecked = KeepAliveStore.isEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                KeepAliveStore.set(this@MainActivity, checked)
                applyKeepAlive(checked)
                refreshStatus()
            }
        }
        root.addView(keepAliveSwitch, matchWrap())

        val launchTestLabel = TextView(this).apply {
            text = """
                アシスタント起動方式テスト（v0.4）
                推奨順: 方式B → 方式C群 → 方式F の順に試してください。
                方式Fの前に、下の「ユーザー補助」が「接続中」になっていることを確認してください。
                ログの「例外なし」は画面表示の保証ではありません。
            """.trimIndent()
            textSize = 13f
            setPadding(0, padding, 0, 0)
        }
        root.addView(launchTestLabel)

        val buttonB = Button(this).apply {
            text = "方式B: ACTION_ASSIST（推奨: まずこれ）"
            setOnClickListener {
                AppLog.log("テストボタン: 方式B を実行します")
                AssistantLauncher.launchB(this@MainActivity)
            }
        }
        root.addView(buttonB, matchWrap())

        val buttonA = Button(this).apply {
            text = "方式A: ACTION_VOICE_COMMAND"
            setOnClickListener {
                AppLog.log("テストボタン: 方式A を実行します")
                AssistantLauncher.launchA(this@MainActivity)
            }
        }
        root.addView(buttonA, matchWrap())

        val buttonC = Button(this).apply {
            text = "方式C群: Museアプリ自体を開く（C1〜C4を全部試す）"
            setOnClickListener {
                AppLog.log("テストボタン: 方式C群 を実行します")
                AssistantLauncher.launchCAll(this@MainActivity)
            }
        }
        root.addView(buttonC, matchWrap())

        val buttonD = Button(this).apply {
            text = "方式D: 方式B → 1.5秒後 → 方式C群"
            setOnClickListener {
                AppLog.log("テストボタン: 方式D を実行します")
                AssistantLauncher.launchD(this@MainActivity)
            }
        }
        root.addView(buttonD, matchWrap())

        val buttonE = Button(this).apply {
            text = "方式E: フルスクリーン通知経由で起動"
            setOnClickListener {
                AppLog.log("テストボタン: 方式E を実行します")
                FullScreenLauncher.post(this@MainActivity)
            }
        }
        root.addView(buttonE, matchWrap())

        val modeLabel = TextView(this).apply {
            text = "起動モード（ダブルプレス検知時に使用）"
            textSize = 15f
            setPadding(0, padding, 0, 0)
        }
        root.addView(modeLabel)

        val modeGroup = android.widget.RadioGroup(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val radioAssistantOnly = android.widget.RadioButton(this).apply {
            text = "アシスタント起動のみ（方式E → B/A/C群）"
            id = 101
        }
        val radioAutoTap = android.widget.RadioButton(this).apply {
            text = "Muse起動＋ボイスボタン自動タップ（方式F）"
            id = 102
        }
        modeGroup.addView(radioAssistantOnly)
        modeGroup.addView(radioAutoTap)
        modeGroup.check(
            if (LaunchModeStore.isAutoTap(this)) 102 else 101
        )
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            LaunchModeStore.set(
                this@MainActivity,
                if (checkedId == 102) LaunchModeStore.MODE_AUTO_TAP
                else LaunchModeStore.MODE_ASSISTANT_ONLY
            )
        }
        root.addView(modeGroup, matchWrap())

        accessibilityStatusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, padding / 2, 0, 0)
        }
        root.addView(accessibilityStatusText)

        val accessibilitySettingsButton = Button(this).apply {
            text = "ユーザー補助設定を開く"
            setOnClickListener {
                try {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (e: Exception) {
                    AppLog.log("ユーザー補助設定を開けませんでした: ${e.message}")
                }
            }
        }
        root.addView(accessibilitySettingsButton, matchWrap())

        val buttonF = Button(this).apply {
            text = "方式F: Muse起動＋ボイスボタン自動タップ"
            setOnClickListener {
                AppLog.log("テストボタン: 方式F を実行します")
                if (!MuseAccessibilityService.isConnected) {
                    // v0.4: 実態ベースの事前チェック。未接続ならアームしない
                    AppLog.log("方式F: ユーザー補助サービスが接続されていません。設定で一度オフ→オンし直してください")
                    Toast.makeText(
                        this@MainActivity,
                        "ユーザー補助が接続されていません。設定で一度オフ→オンし直してください",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                if (AutoTapController.arm(this@MainActivity)) {
                    AppLog.log("テストボタン: 方式F アーム後に方式C（本命）でMuseのメイン画面を開きます")
                    AssistantLauncher.launchForAutoTap(this@MainActivity)
                }
            }
        }
        root.addView(buttonF, matchWrap())

        // ---- v0.5: MyMazda調査セクション ----
        val myMazdaLabel = TextView(this).apply {
            text = """
                MyMazda調査・自動フロー（v0.7）
                目的地送信の調査と自動化の検証用です。手順:
                ①「MyMazda候補を探す」で宛先（POIShareActivity）を確認
                ②調査モードを ON にすると他アプリ画面が記録されます（自動フローの実行には不要）
                ③テスト共有C→D→E→Fで受け付け可能な形式を特定（v0.6で D が有効と判明）
                ④「自動フロー実行」で 共有D→お気に入り登録→お気に入り一覧→送信 を一気通貫で試行
                ⑤「ログをコピー」で全文を報告してください
            """.trimIndent()
            textSize = 13f
            setPadding(0, padding, 0, 0)
        }
        root.addView(myMazdaLabel)

        myMazdaStatusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, padding / 2, 0, 0)
        }
        root.addView(myMazdaStatusText)

        val findMazdaButton = Button(this).apply {
            text = "MyMazda候補を探す"
            setOnClickListener {
                MyMazdaProbe.findCandidates(this@MainActivity)
                refreshStatus()
            }
        }
        root.addView(findMazdaButton, matchWrap())

        val shareAButton = Button(this).apply {
            text = "テスト共有A: Maps URLのみを共有"
            setOnClickListener {
                MyMazdaProbe.shareTest(this@MainActivity, "A")
            }
        }
        root.addView(shareAButton, matchWrap())

        val shareBButton = Button(this).apply {
            text = "テスト共有B: 名称＋URLを共有"
            setOnClickListener {
                MyMazdaProbe.shareTest(this@MainActivity, "B")
            }
        }
        root.addView(shareBButton, matchWrap())

        // ---- v0.6: 座標入り形式のバリエーション ----
        val shareCButton = Button(this).apply {
            text = "テスト共有C: 座標入りURLのみを共有"
            setOnClickListener {
                MyMazdaProbe.shareTest(this@MainActivity, "C")
            }
        }
        root.addView(shareCButton, matchWrap())

        val shareDButton = Button(this).apply {
            text = "テスト共有D: place形式URLのみを共有"
            setOnClickListener {
                MyMazdaProbe.shareTest(this@MainActivity, "D")
            }
        }
        root.addView(shareDButton, matchWrap())

        val shareEButton = Button(this).apply {
            text = "テスト共有E: 名称＋座標テキストを共有"
            setOnClickListener {
                MyMazdaProbe.shareTest(this@MainActivity, "E")
            }
        }
        root.addView(shareEButton, matchWrap())

        val shareFButton = Button(this).apply {
            text = "テスト共有F: 名称＋住所＋座標URLを共有"
            setOnClickListener {
                MyMazdaProbe.shareTest(this@MainActivity, "F")
            }
        }
        root.addView(shareFButton, matchWrap())

        // ---- v0.7: MyMazda自動フロー ----
        val autoFlowButton = Button(this).apply {
            text = "自動フロー実行（v0.7）: 共有D→お気に入り登録→送信"
            setOnClickListener {
                AppLog.log("テストボタン: MyMazda自動フロー を実行します")
                if (!MuseAccessibilityService.isConnected) {
                    AppLog.log("自動フロー: ユーザー補助サービスが接続されていません。設定で一度オフ→オンし直してください")
                    Toast.makeText(
                        this@MainActivity,
                        "ユーザー補助が接続されていません。設定で一度オフ→オンし直してください",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                MyMazdaAutoFlow.start(this@MainActivity)
                refreshStatus()
            }
        }
        root.addView(autoFlowButton, matchWrap())

        val surveySwitch = android.widget.Switch(this).apply {
            text = "MyMazda調査モード（他アプリ画面のノード記録）"
            textSize = 14f
            isChecked = MyMazdaSurvey.enabled
            setOnCheckedChangeListener { _, checked ->
                MyMazdaSurvey.enabled = checked
                refreshStatus()
            }
        }
        root.addView(surveySwitch, matchWrap())

        // ---- v0.10: 目的地送信（画面ウォッチ方式） ----
        val mailboxLabel = TextView(this).apply {
            text = """
                目的地送信（画面ウォッチ）（v0.10）
                Muse との会話で「○○を送って」と伝えると、Muse が
                チャットにマーカー付きメッセージを送ります。Muse アプリが
                前面にある間、ユーザー補助がその画面を走査してマーカーを
                検出し、自動フローで MyMazda から送信します
                （設計: MAILBOX_DESIGN.md）。
                ※ v0.9 の通知方式は、Muse が前面だと通知が立たず検知
                  できないため不採用になりました（併用もしません）。
                手順:
                ①下に表示されるペアリングコードを Muse に一度だけ伝える
                ②下の「画面ウォッチ」が ON になっていることを確認する
                ③あとは会話で目的地を伝えるだけです。開始・完了・失敗は
                  音声（TTS）でも読み上げます
                ※ コードを再生成すると、Muse に新しいコードを伝え直す
                  必要があります（旧コードのマーカーは無視されます）。
            """.trimIndent()
            textSize = 13f
            setPadding(0, padding, 0, 0)
        }
        root.addView(mailboxLabel)

        screenWatchStatusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, padding / 2, 0, 0)
        }
        root.addView(screenWatchStatusText)

        val copyCodeButton = Button(this).apply {
            text = "ペアリングコードをコピー"
            setOnClickListener {
                val clipboard = getSystemService(ClipboardManager::class.java)
                if (clipboard == null) {
                    AppLog.log("目的地送信: コードのコピーに失敗（ClipboardManager が取得できません）")
                    return@setOnClickListener
                }
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("ペアリングコード", MailboxStore.code(this@MainActivity))
                )
                Toast.makeText(
                    this@MainActivity,
                    "ペアリングコードをコピーしました。Muse に伝えてください",
                    Toast.LENGTH_SHORT
                ).show()
                AppLog.log("目的地送信: ペアリングコードをクリップボードにコピーしました")
            }
        }
        root.addView(copyCodeButton, matchWrap())

        val regenerateCodeButton = Button(this).apply {
            text = "ペアリングコードを再生成（旧コードは無効になります）"
            setOnClickListener {
                MailboxStore.regenerate(this@MainActivity)
                Toast.makeText(
                    this@MainActivity,
                    "新しいコードを生成しました。Muse に伝え直してください",
                    Toast.LENGTH_LONG
                ).show()
                refreshStatus()
            }
        }
        root.addView(regenerateCodeButton, matchWrap())

        val screenWatchSwitch = android.widget.Switch(this).apply {
            text = "画面ウォッチ（Muse のチャット画面でマーカーを検出）"
            textSize = 14f
            isChecked = ScreenWatch.isEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                ScreenWatch.setEnabled(this@MainActivity, checked)
                refreshStatus()
            }
        }
        root.addView(screenWatchSwitch, matchWrap())

        // v0.18: 重複抑止（受理履歴）の手動リセット。同じ目的地へ正規に
        // 再送したい場合に履歴を消去する。消去自体は MailboxStore がログに残す。
        val resetDedupButton = Button(this).apply {
            text = "重複抑止をリセット（同じ目的地を再送できるようにする）"
            setOnClickListener {
                MailboxStore.clearHistory(this@MainActivity)
                Toast.makeText(
                    this@MainActivity,
                    "重複抑止をリセットしました",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        root.addView(resetDedupButton, matchWrap())

        // ---- v0.15: 発信トリガー（CallRedirectionService） ----
        val callTriggerLabel = TextView(this).apply {
            text = """
                発信トリガー（v0.15）
                外部デバイスの音声ダイヤルなどで専用番号へ発信すると、
                その発信を実際に接続される前に取り消し、曲送り2回押しと
                同じ経路で Muse のボイスモードを起動します。通常の番号への
                発信はそのまま行われます。メディアボタンを使わないため、
                音楽再生とも競合しません。
                手順:
                ①下のボタンで「発信リダイレクト」を許可する（Android 10以降）
                ②トリガー番号に電話番号を入力して保存する
                ③その番号を電話帳に専用連絡先として登録し、音声ダイヤルで
                  その連絡先へ発信する
                ※ 許可が外れている間は、トリガー番号へ実際に発信されます。
                  必ず自分が管理する電話番号を使ってください。
                ※ 緊急通報は対象外です（システムの仕様で直接発信されます）。
            """.trimIndent()
            textSize = 13f
            setPadding(0, padding, 0, 0)
        }
        root.addView(callTriggerLabel)

        callRedirectStatusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, padding / 2, 0, 0)
        }
        root.addView(callRedirectStatusText)

        val requestRoleButton = Button(this).apply {
            text = "発信リダイレクトの許可を求める"
            setOnClickListener {
                requestCallRedirectionRole()
            }
        }
        root.addView(requestRoleButton, matchWrap())

        val triggerNumberEdit = android.widget.EditText(this).apply {
            hint = "トリガー番号（例: 09012345678）"
            textSize = 14f
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(CallTriggerStore.triggerNumber(this@MainActivity))
        }
        root.addView(triggerNumberEdit, matchWrap())

        val saveTriggerNumberButton = Button(this).apply {
            text = "トリガー番号を保存"
            setOnClickListener {
                CallTriggerStore.setTriggerNumber(
                    this@MainActivity,
                    triggerNumberEdit.text.toString()
                )
                Toast.makeText(
                    this@MainActivity,
                    "トリガー番号を保存しました",
                    Toast.LENGTH_SHORT
                ).show()
                refreshStatus()
            }
        }
        root.addView(saveTriggerNumberButton, matchWrap())

        val logLabel = TextView(this).apply {
            text = "ログ"
            textSize = 15f
            setPadding(0, padding, 0, 0)
        }
        root.addView(logLabel)

        val copyLogButton = Button(this).apply {
            text = "ログをコピー"
            setOnClickListener {
                copyLogToClipboard()
            }
        }
        root.addView(copyLogButton, matchWrap())

        // v0.16: 長大なダンプを含む全文コピーは貼り付け先で途中で切れることがあるため、
        // 直近100行だけのコピーも用意する
        val copyRecentLogButton = Button(this).apply {
            text = "直近100行をコピー"
            setOnClickListener {
                copyRecentLogToClipboard()
            }
        }
        root.addView(copyRecentLogButton, matchWrap())

        // v0.16: ログリセット。保持行を空にし、「ログをクリアしました」の1行だけが残る
        val clearLogButton = Button(this).apply {
            text = "ログをクリア"
            setOnClickListener {
                AppLog.clear()
                Toast.makeText(this@MainActivity, "ログをクリアしました", Toast.LENGTH_SHORT).show()
                refreshLog()
            }
        }
        root.addView(clearLogButton, matchWrap())

        logText = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        // ログ欄は固定高＋内部スクロール。長くなっても他のボタンを押し出さない。
        val logHeight = (280 * resources.displayMetrics.density).toInt()
        val logScroll = ScrollView(this).apply { addView(logText) }
        root.addView(
            logScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, logHeight
            )
        )

        // ボタンの押しやすさ確保（最低高さ）とセクション間の余白
        val minButtonHeight = (52 * resources.displayMetrics.density).toInt()
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is Button) child.minHeight = minButtonHeight
        }

        root.gravity = Gravity.TOP
        // 画面全体をスクロール可能にし、全コンテンツへ到達できるようにする
        val pageScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                root,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        setContentView(pageScroll)
        refreshStatus()
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply {
        topMargin = (4 * resources.displayMetrics.density).toInt()
    }

    // ---- v0.15: 発信リダイレクトのロール管理 ----

    /** ROLE_CALL_REDIRECTION を保持しているか（Android 10 未満では常に false） */
    private fun isCallRedirectionRoleHeld(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val roleManager = getSystemService(android.app.role.RoleManager::class.java)
            ?: return false
        return roleManager.isRoleAvailable(android.app.role.RoleManager.ROLE_CALL_REDIRECTION) &&
            roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_CALL_REDIRECTION)
    }

    private fun requestCallRedirectionRole() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            AppLog.log("発信トリガー: Android 10 未満のため発信リダイレクトは使えません")
            Toast.makeText(
                this,
                "発信リダイレクトは Android 10 以降で利用できます",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val roleManager = getSystemService(android.app.role.RoleManager::class.java)
        if (roleManager == null) {
            AppLog.log("発信トリガー: RoleManager が取得できませんでした")
            return
        }
        if (!roleManager.isRoleAvailable(android.app.role.RoleManager.ROLE_CALL_REDIRECTION)) {
            AppLog.log("発信トリガー: この端末では発信リダイレクトのロールが利用できません")
            Toast.makeText(
                this,
                "この端末では発信リダイレクトを利用できません",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_CALL_REDIRECTION)) {
            AppLog.log("発信トリガー: 発信リダイレクトは既に許可されています")
            Toast.makeText(this, "既に許可されています", Toast.LENGTH_SHORT).show()
            return
        }
        AppLog.log("発信トリガー: 発信リダイレクトの許可リクエストを表示します")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(
                roleManager.createRequestRoleIntent(
                    android.app.role.RoleManager.ROLE_CALL_REDIRECTION
                ),
                REQUEST_CODE_CALL_REDIRECTION
            )
        } catch (e: Exception) {
            AppLog.log("発信トリガー: 許可リクエストの表示に失敗: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @Deprecated("ロール許可リクエストの結果受け取りに使用")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_CALL_REDIRECTION) {
            val held = isCallRedirectionRoleHeld()
            AppLog.log(
                "発信トリガー: 許可リクエスト結果 (resultCode=$resultCode) → " +
                    if (held) "許可されました" else "許可されていません"
            )
            refreshStatus()
        }
    }

    private fun startTriggerService(action: String) {
        val intent = Intent(this, TriggerService::class.java).apply { this.action = action }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            AppLog.log("サービス開始に失敗: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun applyKeepAlive(enabled: Boolean) {
        // OFF への切り替えでサービスが止まっている場合は送る先がない
        // （次回サービス開始時も設定 OFF のため自動開始しない）
        if (!enabled && !TriggerService.isRunning) return
        val intent = Intent(this, TriggerService::class.java).apply {
            action = TriggerService.ACTION_SET_KEEPALIVE
            putExtra(TriggerService.EXTRA_KEEPALIVE_ENABLED, enabled)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            AppLog.log("キープアライブ切替の送信に失敗: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun copyLogToClipboard() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard == null) {
            AppLog.log("ログコピーに失敗: ClipboardManager が取得できません")
            return
        }
        clipboard.setPrimaryClip(
            ClipData.newPlainText("carmused ログ", AppLog.all())
        )
        Toast.makeText(this, "ログをコピーしました", Toast.LENGTH_SHORT).show()
        AppLog.log("ログをクリップボードにコピーしました")
    }

    /** v0.16: 直近100行だけをコピーする（全文コピーが貼り付け先で途中で切れる場合の分割用） */
    private fun copyRecentLogToClipboard() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard == null) {
            AppLog.log("ログコピーに失敗: ClipboardManager が取得できません")
            return
        }
        clipboard.setPrimaryClip(
            ClipData.newPlainText("carmused ログ（直近100行）", AppLog.recent(100))
        )
        Toast.makeText(this, "直近100行をコピーしました", Toast.LENGTH_SHORT).show()
        AppLog.log("ログ（直近100行）をクリップボードにコピーしました")
    }

    private fun refreshStatus() {
        if (!::statusText.isInitialized) return
        statusText.text =
            "状態: " + if (TriggerService.isRunning) "待機中（サービス実行中）" else "停止中"
        if (::keepAliveStatusText.isInitialized) {
            val settingOn = KeepAliveStore.isEnabled(this)
            keepAliveStatusText.text =
                "無音再生キープアライブ（v0.8）: 設定=" +
                    (if (settingOn) "ON" else "OFF（既定）") +
                    " / 状態=" + when {
                        TriggerService.isKeepAlivePlaying -> "無音再生中（PlaybackState=PLAYING）"
                        TriggerService.isRunning -> "停止中"
                        else -> "サービス停止中のため未開始"
                    }
        }
        if (::accessibilityStatusText.isInitialized) {
            // v0.4: 判定は実態（サービス接続中かどうか）を主にし、
            // 設定上の有効/無効は切り分け用の参考として添える
            val connected = MuseAccessibilityService.isConnected
            val enabledInSettings = AccessibilityHelper.isEnabledInSettings(this)
            accessibilityStatusText.text = when {
                connected ->
                    "ユーザー補助（方式F用）: 接続中"
                enabledInSettings ->
                    "ユーザー補助（方式F用）: 未接続（設定では有効ですが接続されていません。設定で一度オフ→オンし直してください）"
                else ->
                    "ユーザー補助（方式F用）: 未接続（方式Fには設定での有効化が必要です）"
            }
        }
        if (::myMazdaStatusText.isInitialized) {
            val targetLabel = MyMazdaProbe.storedTargetLabel(this)
            myMazdaStatusText.text =
                "MyMazda調査: 宛先=$targetLabel / 調査モード=" +
                    (if (MyMazdaSurvey.enabled) "ON" else "OFF（既定）") +
                    " / 自動フロー=" + MyMazdaAutoFlow.statusLabel()
        }
        if (::screenWatchStatusText.isInitialized) {
            val lastDetected = ScreenWatch.lastDetectedLabel(this)
            screenWatchStatusText.text =
                "ペアリングコード: " + MailboxStore.code(this) +
                    " / 画面ウォッチ: " +
                    (if (ScreenWatch.isEnabled(this)) "ON（既定）" else "OFF") +
                    (if (lastDetected != null) " / 最終検知: $lastDetected" else " / 最終検知: なし")
        }
        if (::callRedirectStatusText.isInitialized) {
            val trigger = CallTriggerStore.normalizedTriggerNumber(this)
            callRedirectStatusText.text = when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ->
                    "発信トリガー（v0.15）: Android 10 以降が必要です"
                else ->
                    "発信トリガー（v0.15）: 許可=" +
                        (if (isCallRedirectionRoleHeld()) "許可済み" else "未許可") +
                        " / トリガー番号=" +
                        (if (trigger.isEmpty()) "未設定" else trigger)
            }
        }
    }

    private fun refreshLog() {
        if (!::logText.isInitialized) return
        logText.text = AppLog.all()
    }

    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 1)
        }
    }
}
