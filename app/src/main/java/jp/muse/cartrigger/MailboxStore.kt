package jp.muse.cartrigger

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 目的地送信のペアリングコードと重複抑止の管理。
 *
 * v0.9 で通知メールボックス方式用に追加し、v0.10 の画面ウォッチ方式でも
 * そのまま使う（設計: MAILBOX_DESIGN.md）。保持先の SharedPreferences
 * （"mailbox"）は変えていないため、ペアリングコードは v0.9 から
 * 上書きインストールでも引き継がれる。
 *
 * Muse がチャットに送るマーカー行
 *   `POI送信:<ペアリングコード>|<名称>|<緯度>|<経度>`
 * のうち、コードがここで保持するものと一致したものだけを受理する。
 * コードは MyMazda の資格情報ではなく、漏れても確認なしに送信操作はできない
 * 低権限トークン。再生成すると旧コードは即座に無効になる。
 *
 * 重複抑止は「内容ハッシュ＋10分ウィンドウ」で行う（画面ウォッチでは
 * フロー完了後もマーカーが画面に残るため、同じマーカーを二重に
 * 処理しないために必要）。
 */
object MailboxStore {

    private const val PREFS_NAME = "mailbox"
    private const val KEY_CODE = "pairing_code"
    private const val KEY_LAST_HASH = "last_marker_hash"
    private const val KEY_LAST_TIME_MS = "last_marker_time_ms"

    /** 重複抑止ウィンドウ: 同一内容は10分間は再受理しない */
    const val DEDUP_WINDOW_MS = 10 * 60 * 1000L

    private const val CODE_LENGTH = 8

    // 紛らわしい文字（0/O、1/I/l）を除いた英数字
    private const val CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 保持中のペアリングコードを返す。未生成なら初回生成して保持する
     * （アプリの初回起動時に MainActivity から呼ばれる想定）。
     */
    fun code(context: Context): String {
        val existing = prefs(context).getString(KEY_CODE, null)
        if (!existing.isNullOrEmpty()) return existing
        val generated = generateCode()
        prefs(context).edit().putString(KEY_CODE, generated).apply()
        AppLog.log("目的地送信: ペアリングコードを生成しました（画面の「目的地送信（画面ウォッチ）」欄に表示しています）")
        return generated
    }

    /** ペアリングコードを再生成する。旧コードは無効になる。 */
    fun regenerate(context: Context): String {
        val generated = generateCode()
        prefs(context).edit().putString(KEY_CODE, generated).apply()
        AppLog.log("目的地送信: ペアリングコードを再生成しました（旧コードは無効です）")
        return generated
    }

    private fun generateCode(): String {
        val random = SecureRandom()
        return buildString {
            repeat(CODE_LENGTH) { append(CODE_CHARS[random.nextInt(CODE_CHARS.length)]) }
        }
    }

    /** マーカー内容（名称・緯度・経度）から重複判定用のハッシュを作る */
    fun markerHash(name: String, lat: Double, lon: Double): String {
        val raw = "$name|$lat|$lon"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 同一内容がウィンドウ内に受理済みなら true */
    fun isDuplicate(context: Context, hash: String): Boolean {
        val p = prefs(context)
        if (p.getString(KEY_LAST_HASH, null) != hash) return false
        val lastMs = p.getLong(KEY_LAST_TIME_MS, 0L)
        return System.currentTimeMillis() - lastMs < DEDUP_WINDOW_MS
    }

    /** 受理したマーカーを重複抑止用に記録する */
    fun recordAccepted(context: Context, hash: String) {
        prefs(context).edit()
            .putString(KEY_LAST_HASH, hash)
            .putLong(KEY_LAST_TIME_MS, System.currentTimeMillis())
            .apply()
    }
}
