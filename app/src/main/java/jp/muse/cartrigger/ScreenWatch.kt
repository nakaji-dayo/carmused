package jp.muse.cartrigger

import android.content.Context

/**
 * v0.10: 目的地送信の「画面ウォッチ方式」。
 *
 * 背景（ユーザー判断で v0.9 の通知メールボックス方式から変更）:
 * Muse アプリはボイスモードやチャットでフォアグラウンドに来がちで、
 * その状態では新しいメッセージの通知が立たず、通知リスナーでは検知
 * できなかった。代わりに、裏で常駐するユーザー補助サービス
 * （MuseAccessibilityService）が、フォアにある Muse（com.facebook.aura）
 * のチャット画面のノードテキストを走査してマーカー行を検出する。
 * 方式Fの実績で、Muse のメッセージ本文がノードとして読めることは
 * 確認済み。通知チャネルとの併用はしない（通知リスナーは撤去済み）。
 *
 * プロトコルは v0.9 と同一:
 *   `POI送信:<ペアリングコード>|<名称>|<緯度>|<経度>`
 * ペアリングコードの保持と重複抑止（内容ハッシュ＋10分ウィンドウ）は
 * MailboxStore をそのまま使う（コードは上書きインストールでも引き継がれる）。
 *
 * プライバシー配慮: 走査はマーカーのパターン照合のみ。マーカー以外の
 * テキストはログにも保存にも残さない。
 */
object ScreenWatch {

    /** 走査対象（Muse アプリ） */
    const val TARGET_PACKAGE = "com.facebook.aura"

    private const val PREFS_NAME = "screen_watch"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_DETECTED_MS = "last_detected_ms"
    private const val KEY_LAST_DETECTED_NAME = "last_detected_name"

    // POI送信:<コード>|<名称>|<緯度>|<経度>
    private val MARKER_REGEX = Regex(
        """POI送信:([A-Za-z0-9]+)\|([^|]+)\|(-?\d{1,3}(?:\.\d+)?)\|(-?\d{1,3}(?:\.\d+)?)"""
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 画面ウォッチが有効か（既定 ON） */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        AppLog.log("画面ウォッチ: ${if (enabled) "ON" else "OFF"} にしました")
    }

    /** 最終検知の表示用ラベル（未検知なら null） */
    fun lastDetectedLabel(context: Context): String? {
        val p = prefs(context)
        val name = p.getString(KEY_LAST_DETECTED_NAME, null) ?: return null
        val ms = p.getLong(KEY_LAST_DETECTED_MS, 0L)
        if (ms <= 0L) return null
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.JAPAN)
            .format(java.util.Date(ms))
        return "$name（$time）"
    }

    private fun recordDetected(context: Context, name: String) {
        prefs(context).edit()
            .putString(KEY_LAST_DETECTED_NAME, name)
            .putLong(KEY_LAST_DETECTED_MS, System.currentTimeMillis())
            .apply()
    }

    /**
     * Muse のウィンドウから集めたノードテキスト群を走査する。
     * マーカーが見つかり、コードが一致し、内容が妥当で、重複でなければ
     * 受理して自動送信パイプライン（MyMazdaAutoFlow.startFromMailbox）を呼ぶ。
     * テキストの内容は、マーカーとして受理した名称・座標以外はログに残さない。
     */
    fun scanTexts(context: Context, texts: List<String>) {
        for (text in texts) {
            if (text.isEmpty()) continue
            val match = MARKER_REGEX.find(text) ?: continue

            val code = match.groupValues[1]
            val name = match.groupValues[2].trim()
            val lat = match.groupValues[3].toDoubleOrNull()
            val lon = match.groupValues[4].toDoubleOrNull()

            // ペアリングコード不一致のマーカーは無視する（誤検知・他人の送信防止）。
            // 内容自体はログに残さない。
            val expected = MailboxStore.code(context)
            if (code != expected) {
                AppLog.log("画面ウォッチ: マーカーを検出しましたが、ペアリングコードが一致しないため無視します")
                return
            }
            if (name.isEmpty() || lat == null || lon == null ||
                lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0
            ) {
                AppLog.log("画面ウォッチ: マーカーの内容が不正なため無視します")
                return
            }

            // 重複抑止（同一内容＋10分ウィンドウ）。フロー完了後もマーカーが
            // 画面に残り続けるため、これがないと再検知してしまう。
            val hash = MailboxStore.markerHash(name, lat, lon)
            if (MailboxStore.isDuplicate(context, hash)) {
                return
            }

            AppLog.log("画面ウォッチ: 目的地を受信（$name、緯度=$lat、経度=$lon）。自動送信を開始します")
            PoiSpeaker.init(context)
            // v0.16: 重複抑止への記録は、自動送信が実際に開始できた場合だけにする。
            // 以前は開始前に記録していたため、ユーザー補助未接続・宛先未保持・
            // 実行中といった開始失敗でも10分間は同じマーカーを再検知できなかった。
            val started = MyMazdaAutoFlow.startFromMailbox(context, name, lat, lon)
            if (started) {
                MailboxStore.recordAccepted(context, hash)
                recordDetected(context, name)
            } else {
                AppLog.log("画面ウォッチ: 自動送信を開始できなかったため、重複抑止には記録しません（同じマーカーを再検知できます）")
            }
            return
        }
    }
}
