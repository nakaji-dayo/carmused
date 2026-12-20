package jp.muse.cartrigger

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * 目的地送信の TTS 読み上げ（v0.9 で通知メールボックス方式用に追加、v0.10 の画面ウォッチ方式でも使用）。
 *
 * 画面を見ずに結果が分かるよう、自動送信の開始・完了・失敗を
 * 日本語で読み上げる。TTS の初期化は非同期なので、準備完了前に来た
 * 読み上げ要求は保留し、初期化成功時にまとめて読み上げる。
 * 初期化に失敗した場合や日本語データがない場合はログのみで諦める
 * （読み上げは補助機能であり、送信フロー自体は止めない）。
 */
object PoiSpeaker {

    private var tts: TextToSpeech? = null

    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var initFailed: Boolean = false

    private val pending = mutableListOf<String>()

    /** TTS を初期化する（冪等）。MainActivity と画面ウォッチから呼ばれる。 */
    @Synchronized
    fun init(context: Context) {
        if (tts != null || initFailed) return
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts
                    if (engine == null) {
                        initFailed = true
                        AppLog.log("目的地送信: TTS の初期化に失敗しました（エンジンが取得できません）")
                        return@TextToSpeech
                    }
                    val langResult = engine.setLanguage(Locale.JAPANESE)
                    if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                        langResult == TextToSpeech.LANG_NOT_SUPPORTED
                    ) {
                        initFailed = true
                        AppLog.log("目的地送信: TTS の日本語が利用できないため、読み上げは無効です")
                        return@TextToSpeech
                    }
                    ready = true
                    AppLog.log("目的地送信: TTS の準備ができました")
                    val queued: List<String>
                    synchronized(PoiSpeaker) {
                        queued = pending.toList()
                        pending.clear()
                    }
                    queued.forEach { speakNow(it) }
                } else {
                    initFailed = true
                    AppLog.log("目的地送信: TTS の初期化に失敗しました（status=$status）。読み上げは無効です")
                }
            }
        } catch (e: Exception) {
            initFailed = true
            AppLog.log("目的地送信: TTS の初期化で例外 (${e.javaClass.simpleName}: ${e.message})")
        }
    }

    /** 任意のテキストを読み上げる（未初期化・失敗時はログのみ） */
    fun speak(text: String) {
        if (initFailed) {
            AppLog.log("目的地送信: TTS 無効のため読み上げをスキップしました: $text")
            return
        }
        if (!ready) {
            synchronized(this) { pending.add(text) }
            AppLog.log("目的地送信: TTS 準備中のため読み上げを保留しました: $text")
            return
        }
        speakNow(text)
    }

    private fun speakNow(text: String) {
        val engine = tts
        if (engine == null) {
            AppLog.log("目的地送信: TTS エンジンがないため読み上げできませんでした: $text")
            return
        }
        val result = try {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "poi-${System.currentTimeMillis()}")
        } catch (e: Exception) {
            AppLog.log("目的地送信: TTS 読み上げで例外 (${e.javaClass.simpleName}: ${e.message})")
            TextToSpeech.ERROR
        }
        AppLog.log(
            if (result == TextToSpeech.SUCCESS) "目的地送信: 読み上げ: $text"
            else "目的地送信: 読み上げに失敗しました: $text"
        )
    }

    /** 自動送信の開始時 */
    fun speakStart(name: String) = speak("${name}への送信を開始します")

    /** 自動送信の完了時 */
    fun speakSuccess(name: String) = speak("${name}を送信しました")

    /** 自動送信の失敗時 */
    fun speakFailure(name: String) = speak("${name}の送信ができませんでした")

    /** 前提条件を満たさず開始できなかったとき（理由つき） */
    fun speakFailureWithReason(name: String, reason: String) =
        speak("${name}の送信ができませんでした。$reason")
}
