package jp.muse.cartrigger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent

/**
 * フォアグラウンドサービス。
 * MediaSession をアクティブに保持し、接続先デバイス（AVRCP）からのメディアボタン、
 * 特に「曲送り（SkipToNext）」の2回押しを検知してデフォルトアシスタントを起動する。
 *
 * 判定方式:
 *  - Next 1回目: 700ms の遅延処理を登録するだけ（即座に曲送りしない）
 *  - 700ms 以内に 2回目: 遅延処理をキャンセルし、アシスタント起動（ダブルプレス成立）
 *  - 700ms 経過: シングル Next として AudioManager.dispatchMediaKeyEvent で中継を試みる
 *    中継が自セッションへループバックしないよう、中継後 500ms 以内の受信は無視する
 *
 * v0.8 のメディアボタン受信強化:
 *  - PlaybackState の actions に主要 transport 操作をすべて含め、状態遷移と actions をログ出力
 *  - MediaSession.Callback の全コールバックをログ出力
 *  - onMediaButtonEvent を override して生のキーイベントをログし、MEDIA_NEXT は
 *    2回押し判定へ合流（onSkipToNext との二重発火はタイムスタンプで抑止）
 *  - 無音再生キープアライブ（トグル、既定OFF）: 無音WAVをループ再生して
 *    AudioFocus を保持し、PlaybackState を STATE_PLAYING にすることで、
 *    「再生中セッション」として接続先デバイス側から transport コマンドを受けられる状態を作る
 */
class TriggerService : Service() {

    companion object {
        const val ACTION_START = "jp.muse.cartrigger.START"
        const val ACTION_STOP = "jp.muse.cartrigger.STOP"
        const val ACTION_SIMULATE_NEXT = "jp.muse.cartrigger.SIMULATE_NEXT"
        const val ACTION_SET_KEEPALIVE = "jp.muse.cartrigger.SET_KEEPALIVE"
        const val EXTRA_KEEPALIVE_ENABLED = "keepalive_enabled"

        const val DOUBLE_PRESS_WINDOW_MS = 700L
        const val RELAY_IGNORE_MS = 500L

        /** 生イベント経路とコールバック経路の二重発火を抑止する間隔 */
        private const val NEXT_DEDUPE_MS = 300L

        private const val CHANNEL_ID = "trigger_service"
        private const val NOTIFICATION_ID = 1

        /** セッションが受け付ける transport 操作（接続先デバイス側へ対応可否を伝えるため全部入り） */
        private const val PLAYBACK_ACTIONS: Long =
            PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_FAST_FORWARD or
                PlaybackState.ACTION_REWIND or
                PlaybackState.ACTION_SEEK_TO

        @Volatile
        var isRunning: Boolean = false
            private set

        /** 無音再生キープアライブが現在再生中かどうか（画面表示用） */
        @Volatile
        var isKeepAlivePlaying: Boolean = false
            private set

        @Volatile
        var stateListener: (() -> Unit)? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var mediaSession: MediaSession? = null
    private var pendingSingleNext: Runnable? = null

    /** 中継したキーイベントが自セッションに戻ってきた場合に無視する期限（uptimeMillis） */
    @Volatile
    private var ignoreRelayUntilMs: Long = 0L

    /** Next の二重発火抑止用タイムスタンプ（経路別） */
    @Volatile
    private var lastNextViaCallbackMs: Long = 0L

    @Volatile
    private var lastNextViaRawEventMs: Long = 0L

    // ---- 無音再生キープアライブ ----
    private var keepAlivePlayer: MediaPlayer? = null
    private var keepAliveFocusRequest: AudioFocusRequest? = null

    private val keepAliveFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN ->
                AppLog.log("キープアライブ: AudioFocus を獲得しました")
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                AppLog.log(
                    "キープアライブ: AudioFocus を喪失しました (change=$change)。" +
                        "他アプリの再生を邪魔しないよう無音再生を停止します"
                )
                stopKeepAlivePlayback()
            }
            else ->
                AppLog.log("キープアライブ: AudioFocus 変化 (change=$change)")
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundWithNotification()
        setupMediaSession()
        isRunning = true
        stateListener?.invoke()
        AppLog.log("サービス開始: フォアグラウンドサービスを起動しました")
        // 前回 ON のまま終了していた場合は、サービス開始に合わせてキープアライブも再開する
        if (KeepAliveStore.isEnabled(applicationContext)) {
            AppLog.log("キープアライブ: 設定が ON のため、サービス開始に合わせて無音再生を開始します")
            startKeepAlive()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AppLog.log("サービス停止リクエストを受信")
                stopSelf()
            }
            ACTION_SIMULATE_NEXT -> {
                AppLog.log("テスト: Next押下をシミュレートします")
                handleSkipToNext()
            }
            ACTION_SET_KEEPALIVE -> {
                val enabled = intent.getBooleanExtra(EXTRA_KEEPALIVE_ENABLED, false)
                AppLog.log("キープアライブ切替リクエストを受信: ${if (enabled) "ON" else "OFF"}")
                if (enabled) startKeepAlive() else stopKeepAlive()
            }
            ACTION_START, null -> Unit
            else -> Unit
        }
        return START_STICKY
    }

    override fun onDestroy() {
        pendingSingleNext?.let { handler.removeCallbacks(it) }
        pendingSingleNext = null
        stopKeepAlive()
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        isRunning = false
        stateListener?.invoke()
        AppLog.log("サービス終了: MediaSession を解放しました")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- MediaSession ----

    private fun setupMediaSession() {
        val session = MediaSession(this, "MuseCarTrigger")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                if (isRelayEcho("Play")) return
                AppLog.log("コールバック: onPlay を受信")
                // キープアライブ有効時は「再生」操作で無音再生も再開する
                if (KeepAliveStore.isEnabled(applicationContext) && keepAlivePlayer?.isPlaying != true) {
                    startKeepAlive()
                } else if (keepAlivePlayer?.isPlaying == true) {
                    updatePlaybackState(PlaybackState.STATE_PLAYING)
                }
            }

            override fun onPause() {
                if (isRelayEcho("Pause")) return
                AppLog.log("コールバック: onPause を受信")
                if (keepAlivePlayer?.isPlaying == true) {
                    // 接続先デバイス側からの Pause はキープアライブにも反映する
                    // （再開は Play 操作、またはトグルの切り替え直し）
                    stopKeepAlivePlayback()
                } else {
                    updatePlaybackState(PlaybackState.STATE_PAUSED)
                }
            }

            override fun onStop() {
                AppLog.log("コールバック: onStop を受信")
                if (keepAlivePlayer?.isPlaying == true) {
                    stopKeepAlivePlayback()
                } else {
                    updatePlaybackState(PlaybackState.STATE_PAUSED)
                }
            }

            override fun onSkipToNext() {
                val now = SystemClock.uptimeMillis()
                if (now - lastNextViaRawEventMs < NEXT_DEDUPE_MS) {
                    AppLog.log("コールバック: onSkipToNext は生イベント経路と同一イベントのため二重発火として無視します")
                    return
                }
                lastNextViaCallbackMs = now
                AppLog.log("コールバック: onSkipToNext を受信")
                handleSkipToNext()
            }

            override fun onSkipToPrevious() {
                if (isRelayEcho("Previous")) return
                AppLog.log("コールバック: onSkipToPrevious を受信（中継はベストエフォート）")
                relayKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous")
            }

            override fun onFastForward() {
                AppLog.log("コールバック: onFastForward を受信（ログのみ）")
            }

            override fun onRewind() {
                AppLog.log("コールバック: onRewind を受信（ログのみ）")
            }

            override fun onSeekTo(pos: Long) {
                AppLog.log("コールバック: onSeekTo を受信 (pos=${pos}ms、ログのみ)")
            }

            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val keyEvent: KeyEvent? =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(
                            Intent.EXTRA_KEY_EVENT, KeyEvent::class.java
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                if (keyEvent == null) {
                    AppLog.log("メディアボタン生イベント: KeyEvent が含まれていません（デフォルト処理に委譲）")
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
                val actionName = when (keyEvent.action) {
                    KeyEvent.ACTION_DOWN -> "DOWN"
                    KeyEvent.ACTION_UP -> "UP"
                    else -> "action=${keyEvent.action}"
                }
                AppLog.log(
                    "メディアボタン生イベント: keyCode=${keyEvent.keyCode} " +
                        "(${KeyEvent.keyCodeToString(keyEvent.keyCode)}) $actionName " +
                        "repeat=${keyEvent.repeatCount}"
                )
                if (keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
                    if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                        val now = SystemClock.uptimeMillis()
                        if (now < ignoreRelayUntilMs) {
                            AppLog.log("メディアボタン生イベント: 中継直後のため自セッションへのループバックとして無視します")
                            return true
                        }
                        if (now - lastNextViaCallbackMs < NEXT_DEDUPE_MS) {
                            AppLog.log("メディアボタン生イベント: onSkipToNext と同一イベントのため二重発火として無視します")
                            return true
                        }
                        lastNextViaRawEventMs = now
                        AppLog.log("メディアボタン生イベント: MEDIA_NEXT を2回押し判定へ合流させます")
                        handleSkipToNext()
                    }
                    // NEXT は自前で処理したので、デフォルト dispatch（onSkipToNext 呼び出し）は行わない
                    return true
                }
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
        })
        // v0.14: 接続先デバイス（Mazda Connect 等）のアルバムカバー欄にアプリアイコンを表示するため、
        // ALBUM_ART と DISPLAY_ICON の両方にアイコンの Bitmap を設定する。
        // 接続先デバイスがどちらのキーを参照するかは機種依存のため両方入れる。
        val albumArt: Bitmap? = try {
            BitmapFactory.decodeResource(resources, R.drawable.album_art)
        } catch (e: Exception) {
            AppLog.log("アルバムアート: アイコン画像の読み込みに失敗: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        val metadataBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "carmused")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "待機中: 曲送り2回押しでアシスタントを起動します")
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "carmused")
        if (albumArt != null) {
            metadataBuilder
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, albumArt)
                .putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, albumArt)
            AppLog.log("アルバムアート: アイコン (${albumArt.width}x${albumArt.height}) を ALBUM_ART / DISPLAY_ICON に設定しました")
        }
        session.setMetadata(metadataBuilder.build())
        mediaSession = session
        updatePlaybackState(PlaybackState.STATE_PAUSED)
        session.isActive = true
        AppLog.log("MediaSession を確立しアクティブ化しました")
    }

    /** PlaybackState を actions 全部入りで設定し、状態遷移と actions をログに残す。 */
    private fun updatePlaybackState(state: Int) {
        val session = mediaSession ?: return
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PLAYBACK_ACTIONS)
                .setState(state, 0L, 1.0f)
                .build()
        )
        AppLog.log("PlaybackState 更新: state=${playbackStateName(state)} actions=${playbackActionsDescription()}")
    }

    private fun playbackStateName(state: Int): String = when (state) {
        PlaybackState.STATE_NONE -> "NONE"
        PlaybackState.STATE_STOPPED -> "STOPPED"
        PlaybackState.STATE_PAUSED -> "PAUSED"
        PlaybackState.STATE_PLAYING -> "PLAYING"
        PlaybackState.STATE_FAST_FORWARDING -> "FAST_FORWARDING"
        PlaybackState.STATE_REWINDING -> "REWINDING"
        PlaybackState.STATE_BUFFERING -> "BUFFERING"
        PlaybackState.STATE_ERROR -> "ERROR"
        PlaybackState.STATE_CONNECTING -> "CONNECTING"
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> "SKIPPING_TO_PREVIOUS"
        PlaybackState.STATE_SKIPPING_TO_NEXT -> "SKIPPING_TO_NEXT"
        PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> "SKIPPING_TO_QUEUE_ITEM"
        else -> "unknown($state)"
    }

    private fun playbackActionsDescription(): String {
        val names = mutableListOf<String>()
        if (PLAYBACK_ACTIONS and PlaybackState.ACTION_PLAY != 0L) names.add("PLAY")
        if (PLAYBACK_ACTIONS and PlaybackState.ACTION_PAUSE != 0L) names.add("PAUSE")
        if (PLAYBACK_ACTIONS and PlaybackState.ACTION_PLAY_PAUSE != 0L) names.add("PLAY_PAUSE")
        if (PLAYBACK_ACTIONS and PlaybackState.ACTION_STOP != 0L) names.add("STOP")
        if (PLAYBACK_ACTIONS and PlaybackState.ACTION_SKIP_TO_NEXT != 0L) names.add("SKIP_TO_NEXT")
        if (PLAYBACK_ACTIONS and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L) names.add("SKIP_TO_PREVIOUS")
        if (PLAYBACK_ACTIONS and PlaybackState.ACTION_FAST_FORWARD != 0L) names.add("FAST_FORWARD")
        if (PLAYBACK_ACTIONS and PlaybackState.ACTION_REWIND != 0L) names.add("REWIND")
        if (PLAYBACK_ACTIONS and PlaybackState.ACTION_SEEK_TO != 0L) names.add("SEEK_TO")
        return names.joinToString(prefix = "[", postfix = "]")
    }

    // ---- 無音再生キープアライブ ----

    private fun startKeepAlive() {
        if (keepAlivePlayer?.isPlaying == true) {
            AppLog.log("キープアライブ: すでに無音再生中です")
            return
        }
        val audioManager = getSystemService(AudioManager::class.java)
        if (audioManager == null) {
            AppLog.log("キープアライブ: AudioManager が取得できず開始できません")
            return
        }
        // AudioFocus を要求（USAGE_MEDIA）。取れなければ他アプリ優先で開始しない。
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(keepAliveFocusListener, handler)
            .build()
        keepAliveFocusRequest = focusRequest
        val focusResult = audioManager.requestAudioFocus(focusRequest)
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            AppLog.log("キープアライブ: AudioFocus が取得できませんでした (result=$focusResult)。開始しません")
            keepAliveFocusRequest = null
            return
        }
        try {
            val player = MediaPlayer()
            player.setAudioAttributes(attributes)
            val afd = resources.openRawResourceFd(R.raw.silence)
            if (afd == null) {
                AppLog.log("キープアライブ: 無音リソースを開けませんでした")
                abandonKeepAliveFocus()
                return
            }
            afd.use {
                player.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            player.isLooping = true
            player.setOnErrorListener { _, what, extra ->
                AppLog.log("キープアライブ: MediaPlayer エラー (what=$what extra=$extra)")
                stopKeepAlivePlayback()
                true
            }
            player.prepare()
            player.start()
            keepAlivePlayer = player
            isKeepAlivePlaying = true
            updatePlaybackState(PlaybackState.STATE_PLAYING)
            AppLog.log("キープアライブ: 無音再生を開始しました（AudioFocus 保持、PlaybackState=PLAYING）")
        } catch (e: Exception) {
            AppLog.log("キープアライブ: 無音再生の開始に失敗: ${e.javaClass.simpleName}: ${e.message}")
            abandonKeepAliveFocus()
        }
        stateListener?.invoke()
    }

    /** 無音再生だけを止める（フォーカスも解放し、PlaybackState は PAUSED に戻す）。 */
    private fun stopKeepAlivePlayback() {
        val player = keepAlivePlayer
        keepAlivePlayer = null
        if (player != null) {
            try {
                if (player.isPlaying) player.stop()
            } catch (e: Exception) {
                AppLog.log("キープアライブ: 再生停止時に例外: ${e.javaClass.simpleName}: ${e.message}")
            }
            player.release()
        }
        val wasPlaying = isKeepAlivePlaying
        isKeepAlivePlaying = false
        abandonKeepAliveFocus()
        updatePlaybackState(PlaybackState.STATE_PAUSED)
        if (wasPlaying) {
            AppLog.log("キープアライブ: 無音再生を停止しました（PlaybackState=PAUSED）")
        }
        stateListener?.invoke()
    }

    private fun stopKeepAlive() {
        val hadPlayer = keepAlivePlayer != null
        stopKeepAlivePlayback()
        if (hadPlayer) {
            AppLog.log("キープアライブ: OFF になりました")
        }
    }

    private fun abandonKeepAliveFocus() {
        val request = keepAliveFocusRequest ?: return
        keepAliveFocusRequest = null
        try {
            getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(request)
        } catch (e: Exception) {
            AppLog.log("キープアライブ: AudioFocus 解放時に例外: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ---- 2回押し判定 ----

    private fun handleSkipToNext() {
        if (isRelayEcho("Next")) return

        val pending = pendingSingleNext
        if (pending != null) {
            // 2回目: ダブルプレス成立
            handler.removeCallbacks(pending)
            pendingSingleNext = null
            AppLog.log("Next 2回目: ダブルプレス成立 → アシスタントを起動します")
            launchAssistantAuto()
            return
        }

        // 1回目: シングル確定まで 700ms 待つ
        AppLog.log("Next 1回目: ${DOUBLE_PRESS_WINDOW_MS}ms 以内の2回目を待ちます")
        val runnable = Runnable {
            pendingSingleNext = null
            AppLog.log("Next はシングルと判定: 通常の曲送りとして中継を試みます")
            relayKey(KeyEvent.KEYCODE_MEDIA_NEXT, "Next")
        }
        pendingSingleNext = runnable
        handler.postDelayed(runnable, DOUBLE_PRESS_WINDOW_MS)
    }

    /**
     * ダブルプレス検知時の自動起動（v0.3）。
     * 実処理は v0.15 で VoiceLaunch に切り出した共通入口を使う
     * （発信トリガーと同一のパイプライン）。
     */
    private fun launchAssistantAuto() {
        VoiceLaunch.launchAuto(applicationContext, "曲送り2回押し")
    }

    // ---- 中継（ベストエフォート） ----

    private fun isRelayEcho(name: String): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now < ignoreRelayUntilMs) {
            AppLog.log("$name を受信しましたが、中継直後のため自セッションへのループバックとして無視します")
            return true
        }
        return false
    }

    private fun relayKey(keyCode: Int, name: String) {
        try {
            val audioManager = getSystemService(AudioManager::class.java)
            // 中継後 RELAY_IGNORE_MS 以内の自セッション受信を無視する
            ignoreRelayUntilMs = SystemClock.uptimeMillis() + RELAY_IGNORE_MS
            val downTime = SystemClock.uptimeMillis()
            audioManager?.dispatchMediaKeyEvent(
                KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0)
            )
            audioManager?.dispatchMediaKeyEvent(
                KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0)
            )
            AppLog.log("$name の中継を dispatchMediaKeyEvent で送信しました（届くかは再生側次第）")
        } catch (e: Exception) {
            AppLog.log("$name の中継に失敗: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ---- 通知 / フォアグラウンド ----

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "トリガー待機サービス",
            NotificationManager.IMPORTANCE_LOW
        )
        channel.description = "曲送り2回押しの検知を待機中であることを示します"
        manager?.createNotificationChannel(channel)
    }

    private fun startForegroundWithNotification() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("carmused 待機中")
            .setContentText("曲送りを2回押すとアシスタントを起動します")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
