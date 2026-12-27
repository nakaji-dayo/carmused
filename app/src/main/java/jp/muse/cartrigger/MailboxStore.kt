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
 * 重複抑止は v0.18 から履歴方式: 受理したマーカーの内容ハッシュと受理時刻を
 * 複数件（上限50件・保持72時間）保持し、履歴内に同一ハッシュがあれば重複と
 * みなす。画面ウォッチではフロー完了後もマーカーが画面に残るため、同じ
 * マーカーを二重に処理しないために必要。v0.17 までの「直近1件＋10分
 * ウィンドウ」では、10分経過後の再検知や A→B→A の順の再送を防げなかった。
 * 同じ目的地へ正規に再送したい場合は、MainActivity の「重複抑止をリセット」
 * で履歴を消去できる。
 */
object MailboxStore {

    private const val PREFS_NAME = "mailbox"
    private const val KEY_CODE = "pairing_code"
    private const val KEY_HISTORY = "accepted_history"
    // v0.17 までの直近1件方式のキー（移行用に読み取り、取り込み後に削除する）
    private const val KEY_LAST_HASH = "last_marker_hash"
    private const val KEY_LAST_TIME_MS = "last_marker_time_ms"

    /** 重複抑止の保持期間: 受理から72時間は同一内容を再受理しない */
    const val DEDUP_RETENTION_MS = 72 * 60 * 60 * 1000L

    /** 重複抑止の保持件数の上限（古いものから破棄） */
    const val DEDUP_MAX_ENTRIES = 50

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

    // ---- 重複抑止（履歴方式） ----
    // 保持形式: KEY_HISTORY に「<ハッシュ>:<受理時刻ms>」を改行で連結した文字列。
    // 読み書きのたびに期限切れを掃除し、旧方式（直近1件）のキーが残っていれば
    // 初回に履歴へ取り込んで削除する。

    /** 履歴を読み、移行と期限切れ掃除を行ったうえで（ハッシュ, 時刻）の列を返す */
    private fun loadHistory(context: Context): List<Pair<String, Long>> {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val entries = mutableListOf<Pair<String, Long>>()
        val raw = p.getString(KEY_HISTORY, null)
        if (!raw.isNullOrEmpty()) {
            for (line in raw.split("\n")) {
                val sep = line.lastIndexOf(':')
                if (sep <= 0) continue
                val ms = line.substring(sep + 1).toLongOrNull() ?: continue
                if (now - ms < DEDUP_RETENTION_MS) {
                    entries.add(line.substring(0, sep) to ms)
                }
            }
        }
        // 旧方式（直近1件＋10分ウィンドウ）からの移行
        val lastHash = p.getString(KEY_LAST_HASH, null)
        val editor = p.edit()
        var migrated = false
        if (!lastHash.isNullOrEmpty()) {
            val lastMs = p.getLong(KEY_LAST_TIME_MS, 0L)
            if (lastMs > 0L && now - lastMs < DEDUP_RETENTION_MS &&
                entries.none { it.first == lastHash }
            ) {
                entries.add(lastHash to lastMs)
                migrated = true
            }
            editor.remove(KEY_LAST_HASH).remove(KEY_LAST_TIME_MS)
        }
        saveHistory(editor, entries)
        editor.apply()
        if (migrated) {
            AppLog.log("目的地送信: 重複抑止を旧方式（直近1件）から履歴方式へ移行しました")
        }
        return entries
    }

    private fun saveHistory(
        editor: android.content.SharedPreferences.Editor,
        entries: List<Pair<String, Long>>
    ) {
        val kept = entries.sortedBy { it.second }.takeLast(DEDUP_MAX_ENTRIES)
        if (kept.isEmpty()) {
            editor.remove(KEY_HISTORY)
        } else {
            editor.putString(
                KEY_HISTORY,
                kept.joinToString("\n") { "${it.first}:${it.second}" }
            )
        }
    }

    /** 履歴内に同一内容の未期限切れエントリがあれば true（重複） */
    fun isDuplicate(context: Context, hash: String): Boolean {
        val hit = loadHistory(context).any { it.first == hash }
        if (hit) {
            AppLog.log("画面ウォッチ: 履歴による重複抑止のため、このマーカーは処理しません（同じ目的地を再送したい場合は「重複抑止をリセット」を押してください）")
        }
        return hit
    }

    /** 受理したマーカーを重複抑止の履歴に記録する */
    fun recordAccepted(context: Context, hash: String) {
        val now = System.currentTimeMillis()
        val entries = loadHistory(context)
            .filterNot { it.first == hash }
            .toMutableList()
        entries.add(hash to now)
        val editor = prefs(context).edit()
        saveHistory(editor, entries)
        editor.apply()
    }

    /** 重複抑止の履歴を全消去する（同じ目的地への正規の再送用） */
    fun clearHistory(context: Context) {
        prefs(context).edit()
            .remove(KEY_HISTORY)
            .remove(KEY_LAST_HASH)
            .remove(KEY_LAST_TIME_MS)
            .apply()
        AppLog.log("目的地送信: 重複抑止の履歴をリセットしました（同じ目的地を再送できます）")
    }
}
