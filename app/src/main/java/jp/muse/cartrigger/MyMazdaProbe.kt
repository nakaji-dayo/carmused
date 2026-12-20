package jp.muse.cartrigger

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

/**
 * v0.5: MyMazda調査モード用の補助オブジェクト。
 *
 * 目的地送信の方式として「Googleマップ等で検索 → 共有でMyMazdaへ送って
 * お気に入りに登録 → MyMazdaのお気に入り一覧から送信」という
 * ユーザーの普段の手順に乗る設計を検討している。その前提調査として、
 *  - MyMazda のパッケージ名の特定
 *  - 共有（ACTION_SEND / geo: VIEW）の受け口の列挙
 *  - テスト共有の実行
 * を行う。調査モードの ON/OFF はプロセス内フラグで持ち（既定 OFF）、
 * ユーザー補助サービス（MuseAccessibilityService）が参照する。
 */
object MyMazdaSurvey {

    /** 調査モード ON の間、他アプリ画面のノードツリーをダンプする */
    @Volatile
    var enabled: Boolean = false
        set(value) {
            field = value
            AppLog.log("MyMazda調査モード: ${if (value) "ON" else "OFF"}")
        }
}

/**
 * MyMazda のパッケージ特定・共有実行まわり。
 * 特定したパッケージ名は SharedPreferences に保持し、再起動後も共有の宛先に使う。
 */
object MyMazdaProbe {

    private const val PREFS_NAME = "mymazda_probe"
    private const val KEY_PACKAGE = "package_name"
    private const val KEY_COMPONENT = "component_class"

    /** サンプル目的地（東京駅） */
    const val SAMPLE_NAME = "東京駅"
    const val SAMPLE_LAT = 35.681236
    const val SAMPLE_LON = 139.767125
    const val SAMPLE_MAPS_URL =
        "https://www.google.com/maps/search/?api=1&query=%E6%9D%B1%E4%BA%AC%E9%A7%85"

    /** v0.6: 座標入りバリエーション用の定数 */
    const val SAMPLE_COORDS_TEXT = "$SAMPLE_LAT,$SAMPLE_LON"
    const val SAMPLE_ADDRESS = "東京都千代田区丸の内1-9-1"
    const val SAMPLE_COORD_URL =
        "https://www.google.com/maps/search/?api=1&query=$SAMPLE_COORDS_TEXT"
    const val SAMPLE_PLACE_URL =
        "https://www.google.com/maps/place/%E6%9D%B1%E4%BA%AC%E9%A7%85/@$SAMPLE_COORDS_TEXT,17z"

    fun storedPackage(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PACKAGE, null)

    /** 保持中の宛先 Activity のクラス名（コンポーネント未特定なら null） */
    fun storedComponent(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_COMPONENT, null)

    private fun storeTarget(context: Context, pkg: String, componentClass: String?) {
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PACKAGE, pkg)
        if (componentClass != null) {
            editor.putString(KEY_COMPONENT, componentClass)
        } else {
            editor.remove(KEY_COMPONENT)
        }
        editor.apply()
    }

    /** 画面表示用: 保持中の宛先（パッケージ名＋コンポーネントクラス名） */
    fun storedTargetLabel(context: Context): String {
        val pkg = storedPackage(context) ?: return "未特定"
        val comp = storedComponent(context)
        return if (comp != null) "$pkg / $comp" else "$pkg（コンポーネント未特定）"
    }

    /**
     * MyMazda候補の探索:
     *  1. インストール済みパッケージから名前に "mazda" を含むものを列挙
     *  2. ACTION_SEND(text/plain) と ACTION_VIEW(geo:) の受け手を列挙し、
     *     ラベルに Mazda／マツダ を含むものを明示
     * 宛先の選定優先順位（v0.5.1で変更）:
     *  最優先: ACTION_SEND(text/plain) の受け手のうち Mazda 系のもの。
     *          パッケージ名と Activity のコンポーネント名の両方を保持する。
     *  次点:   名前に mazda を含むパッケージ（コンポーネントなし、setPackage のみ）。
     * （v0.5 では次点のロジックだけで選んでしまい、無関係な
     *   jp.co.mazda.MazdaDriveViewer を宛先に保持するバグがあった。
     *   実機の正しい宛先は com.interrait.mymazda の POIShareActivity）
     */
    fun findCandidates(context: Context) {
        val pm = context.packageManager
        AppLog.log("MyMazda候補の探索を開始します")

        // --- 1. インストール済みパッケージ列挙 ---
        val mazdaPackages = mutableListOf<String>()
        try {
            val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
            AppLog.log("MyMazda探索: 可視パッケージは ${packages.size} 件でした")
            for (info in packages) {
                val pkg = info.packageName
                if (pkg.lowercase().contains("mazda")) {
                    val label = try {
                        pm.getApplicationLabel(info.applicationInfo).toString()
                    } catch (e: Exception) {
                        "(ラベル取得失敗)"
                    }
                    mazdaPackages.add(pkg)
                    AppLog.log("MyMazda探索: パッケージ候補: $pkg（ラベル: $label）")
                }
            }
            if (mazdaPackages.isEmpty()) {
                AppLog.log("MyMazda探索: 名前に mazda を含むパッケージは見つかりませんでした（パッケージ可視性の影響の可能性があります）")
            }
        } catch (e: Exception) {
            AppLog.log("MyMazda探索: パッケージ列挙で例外 (${e.javaClass.simpleName}: ${e.message})")
        }

        // --- 2. 共有の受け手列挙 ---
        val sendIntent = Intent(Intent.ACTION_SEND).apply { type = "text/plain" }
        val sendMazdaHandler = logHandlers(pm, sendIntent, "ACTION_SEND(text/plain)")

        val geoIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("geo:$SAMPLE_LAT,$SAMPLE_LON?q=$SAMPLE_NAME")
        )
        logHandlers(pm, geoIntent, "ACTION_VIEW(geo:)")

        // --- 宛先の決定と保持 ---
        if (sendMazdaHandler != null) {
            // 最優先: ACTION_SEND の Mazda 系受け手（パッケージ＋コンポーネント）
            storeTarget(context, sendMazdaHandler.first, sendMazdaHandler.second)
            AppLog.log(
                "MyMazda探索: 宛先として保持しました: " +
                    "${sendMazdaHandler.first}/${sendMazdaHandler.second}" +
                    "（テスト共有でコンポーネントを明示指定します）"
            )
        } else {
            // 次点: 名前に mazda を含むパッケージ（コンポーネントなし）
            val chosen = mazdaPackages.firstOrNull()
            if (chosen != null) {
                storeTarget(context, chosen, null)
                AppLog.log(
                    "MyMazda探索: 宛先パッケージとして保持しました: $chosen" +
                        "（コンポーネント未特定のため、テスト共有はパッケージ指定のみ）"
                )
            } else {
                AppLog.log("MyMazda探索: 宛先パッケージは未特定です。テスト共有は共有シート経由になります")
            }
        }
    }

    /**
     * 指定 Intent の受け手を列挙してログに出す。
     * 戻り値: Mazda 系と判定した最初の受け手の（パッケージ名, Activityクラス名）。
     * 該当がなければ null。
     */
    private fun logHandlers(
        pm: PackageManager,
        intent: Intent,
        kind: String
    ): Pair<String, String>? {
        try {
            val handlers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            AppLog.log("MyMazda探索: $kind の受け手は ${handlers.size} 件")
            var firstMazda: Pair<String, String>? = null
            for (resolve in handlers) {
                val activityInfo = resolve.activityInfo ?: continue
                val label = try {
                    resolve.loadLabel(pm).toString()
                } catch (e: Exception) {
                    "(ラベル取得失敗)"
                }
                val isMazda = label.contains("Mazda", ignoreCase = true) ||
                    label.contains("マツダ") ||
                    activityInfo.packageName.lowercase().contains("mazda") ||
                    activityInfo.packageName.lowercase().contains("mymazda")
                if (isMazda) {
                    if (firstMazda == null) {
                        firstMazda = activityInfo.packageName to activityInfo.name
                    }
                    AppLog.log(
                        "MyMazda探索: ★ $kind の受け手に Mazda 系がいます: " +
                            "$label (${activityInfo.packageName}/${activityInfo.name})"
                    )
                }
            }
            if (firstMazda == null) {
                AppLog.log("MyMazda探索: $kind の受け手に Mazda／マツダ を含むものはありませんでした")
            }
            return firstMazda
        } catch (e: Exception) {
            AppLog.log("MyMazda探索: $kind の受け手列挙で例外 (${e.javaClass.simpleName}: ${e.message})")
            return null
        }
    }

    /**
     * テスト共有を実行する。
     * variant A: 本文 = Google Maps URL のみ（query=東京駅、名称のみ）
     * variant B: 本文 = 「東京駅」+ 改行 + A の URL（Googleマップの共有文面に近い形式）
     * variant C: 本文 = 座標を query に入れた search URL のみ（v0.6）
     * variant D: 本文 = place 形式 URL のみ（v0.6）
     * variant E: 本文 = 「東京駅」+ 改行 + 座標テキスト（v0.6）
     * variant F: 本文 = 「東京駅」+ 改行 + 住所風テキスト + 改行 + C の URL（v0.6、複合形式）
     *
     * v0.5.1 の実機テストでは、A（名称のみの検索URL）は POIShareActivity に
     * 届いたものの「無効な地点。」となり受け付けられなかった。座標を復元できる
     * 形式が必要と推測し、v0.6 で C〜F を追加して受け付け可能な形式を特定する。
     *
     * 宛先の指定方法（v0.5.1）:
     *  コンポーネントまで保持されていれば setComponent で明示指定（本命）、
     *  パッケージのみなら setPackage、未特定なら通常の共有シートを開く。
     * ログには実際の宛先（パッケージ＋コンポーネント）と、形式名・本文を出す
     * （形式ごとの成否を後から対応付けできるように）。
     */
    fun shareTest(context: Context, variant: String) {
        val description: String
        val text = when (variant) {
            "A" -> {
                description = "Maps URLのみ（query=名称）"
                SAMPLE_MAPS_URL
            }
            "C" -> {
                description = "Maps URLのみ（query=座標）"
                SAMPLE_COORD_URL
            }
            "D" -> {
                description = "place形式URLのみ"
                SAMPLE_PLACE_URL
            }
            "E" -> {
                description = "名称＋座標テキスト"
                "$SAMPLE_NAME\n$SAMPLE_COORDS_TEXT"
            }
            "F" -> {
                description = "名称＋住所＋座標URL（複合形式）"
                "$SAMPLE_NAME\n$SAMPLE_ADDRESS\n$SAMPLE_COORD_URL"
            }
            else -> {
                description = "名称＋Maps URL（query=名称）"
                "$SAMPLE_NAME\n$SAMPLE_MAPS_URL"
            }
        }
        sendShareText(context, text, "テスト共有$variant", description)
    }

    /**
     * v0.9: 任意の目的地を place 形式 URL（共有D形式）で POIShareActivity へ共有する。
     * 画面ウォッチ方式の自動送信と、手動の自動フロー（一般化後）の両方から使う。
     * place URL は名称（Uri.encode でエンコード）と座標から生成する:
     *   https://www.google.com/maps/place/<名称>/@<緯度>,<経度>,17z
     */
    fun sharePlace(context: Context, name: String, lat: Double, lon: Double) {
        val placeUrl = "https://www.google.com/maps/place/${Uri.encode(name)}/@$lat,$lon,17z"
        // v0.16: 目的地共有でのみタスクリセット付きで開く（下記 sendShareText の clearTask 参照）。
        sendShareText(context, placeUrl, "目的地共有", "place形式URLのみ（名称=$name）", clearTask = true)
    }

    /**
     * ACTION_SEND(text/plain) を保持済みの POIShareActivity へ送る共通処理。
     * 宛先の指定方法は shareTest と同じ（コンポーネント明示指定→パッケージ指定→
     * 共有シート）。通知リスナー等のサービス文脈からでも起動できるよう、
     * NEW_TASK フラグを常に付ける。
     */
    private fun sendShareText(
        context: Context,
        text: String,
        logPrefix: String,
        description: String,
        clearTask: Boolean = false
    ) {
        val target = storedPackage(context)
        val componentClass = storedComponent(context)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (clearTask) {
                // v0.16: 目的地共有（sharePlace）でのみ付与する。
                // 実機確認で、1回目の送信後に MyMazda のタスクへ前回POIのマップ画面が
                // 残っていると、2回目の共有で POIShareActivity の登録画面が前面に出ず、
                // 自動フローのステップ1がタイムアウトした。そのため NEW_TASK と併用して
                // FLAG_ACTIVITY_CLEAR_TASK を付け、相手側タスクをリセットしてから
                // 共有画面を開く。テスト共有A〜Fには付けない（従来どおりの挙動で比較できるように）。
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            when {
                target != null && componentClass != null ->
                    component = ComponentName(target, componentClass)
                target != null -> setPackage(target)
            }
        }
        val destLabel = when {
            target != null && componentClass != null ->
                "$target/$componentClass（コンポーネント明示指定）"
            target != null -> "$target（パッケージ指定のみ）"
            else -> "未特定のため共有シート"
        }
        AppLog.log(
            "$logPrefix: ACTION_SEND(text/plain) を実行します【形式: $description】（宛先=$destLabel）"
        )
        AppLog.log("$logPrefix: 本文=${text.replace("\n", "\\n")}")
        try {
            if (target != null) {
                context.startActivity(intent)
            } else {
                val chooser = Intent.createChooser(intent, "MyMazdaへ共有").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
            }
            AppLog.log("$logPrefix: startActivity 例外なし")
        } catch (e: Exception) {
            AppLog.log("$logPrefix: 例外 (${e.javaClass.simpleName}: ${e.message})")
        }
    }
}
