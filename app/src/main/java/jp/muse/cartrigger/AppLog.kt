package jp.muse.cartrigger

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Logcat と画面上の簡易ログ表示の両方へ出すための小さなロガー。
 * アプリは単一プロセスなので、サービスと Activity でこのオブジェクトを共有する。
 */
object AppLog {
    private const val TAG = "MuseCarTrigger"
    // v0.5: MyMazda調査モードのノードダンプ（最大150行/画面）が複数画面分
    // 残せるよう、保持行数を増やす
    private const val MAX_LINES = 1000

    private val lines = CopyOnWriteArrayList<String>()
    @Volatile
    var listener: (() -> Unit)? = null

    fun log(message: String) {
        Log.i(TAG, message)
        val time = SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(Date())
        lines.add("[$time] $message")
        while (lines.size > MAX_LINES) lines.removeAt(0)
        listener?.invoke()
    }

    fun all(): String = lines.joinToString("\n")

    /** v0.16: 直近 [count] 行だけを返す（長大なダンプで全文コピーが途中で切れる場合の分割用） */
    fun recent(count: Int): String {
        if (count <= 0) return ""
        return lines.takeLast(count).joinToString("\n")
    }

    /**
     * v0.16: 保持行をすべて消し、「ログをクリアしました」の1行だけを新たに記録する。
     * この1行は log() 経由で残すため、画面表示（listener）も従来どおり更新される。
     */
    fun clear() {
        lines.clear()
        log("ログをクリアしました")
    }
}
