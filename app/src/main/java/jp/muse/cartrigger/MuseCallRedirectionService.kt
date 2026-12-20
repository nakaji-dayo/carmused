package jp.muse.cartrigger

import android.annotation.TargetApi
import android.net.Uri
import android.os.Build
import android.telecom.CallRedirectionService
import android.telecom.PhoneAccountHandle

/**
 * 発信トリガー（v0.15）: 発信リダイレクトサービス。
 *
 * 車載機などの外部デバイスの音声ダイヤルを含む、端末からの発信すべてが
 * 実際に発信される前にここを通る（Android 10 以降、要
 * RoleManager.ROLE_CALL_REDIRECTION の許可。緊急通報は対象外で
 * システムが直接発信する）。
 *
 * 動作:
 *  - 宛先が設定済みトリガー番号と一致 → 発信をキャンセルし、曲送り
 *    2回押しと同じ入口（VoiceLaunch）でボイスモード起動を試みる
 *  - それ以外 → 即座に通常発信（placeCallUnmodified）
 *
 * 注意:
 *  - ロール未保持の間は本サービス自体が呼ばれないため、トリガー番号への
 *    発信は通常発信として実際にかかる。トリガー番号には自分が管理する
 *    番号を使うこと（MainActivity の案内文にも明記）。
 *  - 応答は5秒以内に必須とされるため、判定は同期・軽量に保ち、
 *    重い処理は VoiceLaunch 側の既存経路に任せる。
 *  - 実車テストで経路を確認できるよう、すべての呼び出しを AppLog に
 *    記録する（宛先・正規化結果・判定結果）。
 */
@TargetApi(Build.VERSION_CODES.Q)
class MuseCallRedirectionService : CallRedirectionService() {

    override fun onPlaceCall(
        handle: Uri,
        initialPhoneAccount: PhoneAccountHandle,
        allowInteractiveResponse: Boolean
    ) {
        val rawNumber = handle.schemeSpecificPart
        val normalized = CallTriggerStore.normalizeNumber(rawNumber)
        val trigger = CallTriggerStore.normalizedTriggerNumber(applicationContext)

        when {
            rawNumber.isNullOrEmpty() -> {
                AppLog.log(
                    "発信リダイレクト: 宛先番号が取得できません（非通知等）→ 通常発信します"
                )
                placeCallUnmodified()
            }
            trigger.isNotEmpty() && normalized == trigger -> {
                AppLog.log(
                    "発信リダイレクト: トリガー番号に一致（宛先=$rawNumber、正規化=$normalized）" +
                        " → 発信をキャンセルしてボイスモードを起動します"
                )
                cancelCall()
                VoiceLaunch.launchAuto(applicationContext, "発信トリガー")
            }
            else -> {
                AppLog.log(
                    "発信リダイレクト: 通常発信（宛先=$rawNumber、正規化=$normalized" +
                        if (trigger.isEmpty()) "、トリガー番号は未設定" else "" +
                        ")"
                )
                placeCallUnmodified()
            }
        }
    }
}
