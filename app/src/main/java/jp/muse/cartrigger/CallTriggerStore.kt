package jp.muse.cartrigger

import android.content.Context

/**
 * 発信トリガー（v0.15）用のトリガー番号の保存と比較用正規化。
 *
 * トリガー番号は SharedPreferences（"settings"）に保持し、上書き
 * インストールでも引き継がれる。初期値は空で、空の間は発信トリガーは
 * 一切発動せず、すべての発信が通常発信になる。
 *
 * 正規化は日本の番号形式の揺れを吸収するためのもので、保存時の入力と
 * 発信時の宛先番号の両方に同じ関数を適用して比較する:
 *  - 全角数字・全角記号を半角化
 *  - ハイフン・空白・括弧などの区切り文字を除去
 *  - 先頭の "+"（国際形式）を除去
 *  - 先頭の国番号 "81" を "0" に変換（例: 8190xxxx → 090xxxx）
 */
object CallTriggerStore {

    private const val PREFS = "settings"
    private const val KEY = "call_trigger_number"

    /** 保存されているトリガー番号（未加工の入力値）。未設定なら空文字。 */
    fun triggerNumber(context: Context): String {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "") ?: ""
    }

    fun setTriggerNumber(context: Context, raw: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, raw.trim())
            .apply()
        val normalized = normalizeNumber(raw)
        if (normalized.isEmpty()) {
            AppLog.log("発信トリガー: トリガー番号をクリアしました（発信トリガーは無効です）")
        } else {
            AppLog.log("発信トリガー: トリガー番号を保存しました（正規化後=$normalized）")
        }
    }

    /** 保存済みトリガー番号を正規化したもの。未設定なら空文字。 */
    fun normalizedTriggerNumber(context: Context): String =
        normalizeNumber(triggerNumber(context))

    /**
     * 電話番号を比較用に正規化する。null や数字を含まない入力は空文字になる。
     * 先頭の "00"（国際プレフィックス）も "81" と同様に処理する。
     */
    fun normalizeNumber(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        // 全角→半角（数字・プラス・ハイフン等）
        val halfWidth = buildString {
            for (ch in raw) {
                append(
                    when (ch) {
                        in '０'..'９' -> '0' + (ch - '０')
                        '＋' -> '+'
                        '－', 'ー', '−' -> '-'
                        '（' -> '('
                        '）' -> ')'
                        '　' -> ' '
                        else -> ch
                    }
                )
            }
        }
        // 区切り文字を除去し、数字と先頭の + だけを残す
        val digits = halfWidth.filter { it.isDigit() || it == '+' }
            .removePrefix("+")
        if (digits.isEmpty()) return ""
        // 国際プレフィックス "00" を取り除く
        val noIntlPrefix = if (digits.startsWith("00")) digits.substring(2) else digits
        // 日本の国番号 81 → 0（例: 8190... → 090...）。国内番号は 0 始まりで
        // "81" から始まることはないため、この変換で国内形式に統一できる
        return if (noIntlPrefix.startsWith("81") && noIntlPrefix.length >= 10) {
            "0" + noIntlPrefix.substring(2)
        } else {
            noIntlPrefix
        }
    }
}
