package jp.maruclaude.charm

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.KeyguardManager
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.Uri
import android.net.Network
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.Manifest
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import jp.nuits.muse.protocol.AvatarSync
import jp.nuits.muse.protocol.ChatMessage
import jp.nuits.muse.protocol.ChatProblem
import jp.nuits.muse.protocol.ChatSendState
import jp.nuits.muse.protocol.GadgetService
import jp.nuits.muse.protocol.TurnEvent
import jp.nuits.muse.protocol.AgentStatus
import jp.nuits.muse.protocol.sendAndWait
import jp.nuits.muse.protocol.ServiceEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Linkセッションを維持する常駐サービス(まるガジェット0.6の単一セッション方針を踏襲)。
 * 登録が通ったら AvatarSync で自分のアバターを同期し、10分ごとに再同期する。
 * refreshトークンは単回使用のため、セッションは常に1つだけにする。
 */
class LinkForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var avatarJob: Job? = null
    private var gadget: GadgetService? = null
    private val callController by lazy { CallController(this, scope) }
    // 2.4: Hey Muse ウェイクワード。検出したら通話を始める。
    private val wakeListener by lazy {
        WakeWordListener(this, scope) { onWakeWordDetected() }
    }
    @Volatile private var lastWakeAtMs: Long = 0
    private var wakeCallJob: Job? = null
    // 3.3: オフライン時のローカル音声コマンド聞き取り (メインスレッド)。
    private var localVoiceListener: LocalVoiceListener? = null

    @Volatile private var stoppedByUser = false
    private var photoJob: Job? = null
    // セッション世代。古いセッションのイベント (切断・待機) が
    // 新しい接続状態を上書きしないようにする。
    @Volatile private var sessionGeneration: Long = 0

    // 1.2: スリープ明けの再接続。coreの待機 (最大60秒) は止めるまで
    // 割り込めないため、起床・画面ON・ネットワーク復帰・丸画面表示の
    // ときはセッションを直列に起こし直して待機を打ち切る。
    // セッションは常に1つだけ (前のジョブ終了を待ってから次を始める)。
    @Volatile private var lastKickAtMs: Long = 0
    @Volatile private var waitingGeneration: Long = 0
    @Volatile private var consecutiveWaiting: Int = 0
    // 5.4: core の次回再試行時刻 (elapsedRealtime)。再試行が近い間は
    // キックでセッションを打ち切らない (トークン更新の途中で
    // キャンセルすると単回使用トークンを消費しかねないため)。
    @Volatile private var waitingUntilMs: Long = 0
    private var watchdogJob: Job? = null
    // 2.1: CONNECTING のまま止まった場合の見張りと、閉じたまま
    // (スリープ/Doze) でも再接続が進むための部分ウェイクアップ。
    private var connectingWatchdogJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        registerWakeTriggers()
        // Hey Muse の条件 (通話終了・充電開始など) を定期的に見直す。
        // 条件を満たさない間は AudioRecord を開かないので負荷は小さい。
        scope.launch {
            while (isActive) {
                if (!stoppedByUser) wakeListener.refresh()
                delay(WAKE_REFRESH_MS)
            }
        }
    }

    /** 画面ON・ロック解除・ネットワーク復帰で、待機中なら即再接続する。 */
    private fun registerWakeTriggers() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        CharmRuntime.noteWakeEvent("画面ON")
                        kickReconnect("画面が点いたので")
                        // 画面ONの瞬間に録音が無音化される端末対策で開き直す
                        wakeListener.restart("画面ON")
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        CharmRuntime.noteWakeEvent("ロック解除")
                        kickReconnect("ロックが解けたので")
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        CharmRuntime.noteWakeEvent("画面OFF (閉じた)")
                        // 本体を閉じた直後にも、切れていれば復帰を試みる
                        kickReconnect("画面が消えたので")
                        // 2.6 本丸: 閉じた直後に AudioRecord を開き直す。
                        // 画面OFFの瞬間に既存録音が止まる/無音化される
                        // 端末でも、常駐型 (microphone) の下で新しい録音
                        // として聞き取りを続ける。
                        wakeListener.restart("画面OFF")
                    }
                    Intent.ACTION_POWER_CONNECTED -> {
                        CharmRuntime.noteWakeEvent("充電開始")
                        // 充電中のみ聞き取る設定の開始/停止を反映する
                        wakeListener.refresh()
                    }
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        CharmRuntime.noteWakeEvent("充電終了")
                        wakeListener.refresh()
                    }
                }
            }
        }
        runCatching {
            registerReceiver(receiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            })
            wakeReceiver = receiver
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                kickReconnect("ネットワークが戻ったので")
            }
        }
        runCatching {
            cm?.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }
    }

    private fun unregisterWakeTriggers() {
        wakeReceiver?.let { runCatching { unregisterReceiver(it) } }
        wakeReceiver = null
        val cm = getSystemService(ConnectivityManager::class.java)
        networkCallback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        networkCallback = null
    }

    /**
     * Hey Muse を検出した。接続が安定するまで待ってから通話を始める
     * (寝てる時に「Hey Muse、ライト付けて」と続けて言えるように、
     * ロック解除やタップは挟まない)。誤反応の連打は8秒間引く。
     * 通話が始まればリスナーは条件判定で止まる。
     *
     * 3.3: 接続できていない (オフライン/接続が遅い) ときは、通話開始を
     * 待たずに端末内音声認識でローカルコマンド
     * (ライト/カメラ) を先に聞き取る。接続できているときは従来どおり
     * すぐ通話を始めるので、通常通話は変わらない。
     */
    private fun onWakeWordDetected() {
        val now = System.currentTimeMillis()
        if (now - lastWakeAtMs < WAKE_THROTTLE_MS) return
        lastWakeAtMs = now
        if (CharmRuntime.inCall || wakeCallJob?.isActive == true) return
        if (CharmRuntime.localActive) return
        stoppedByUser = false
        CharmRuntime.markUserStopped(this, false)
        // 検出から通話開始まで端末を起こしておく (閉じたまま・ロック中でも
        // 接続待ちでスリープに戻らないように)
        acquireWakeLock()
        // 4.5: L字スタンド表示中はメイン画面が正面なので丸画面は起こさない
        if (!CharmRuntime.isLStandShowing()) {
            showRoundScreenForWake("ウェイク検出")
            // 5.7: 時計のままになることがあるため、前面に出たか確認して
            // 出ていなければ起こし直す (条件は診断に残す)
            scheduleRoundForegroundCheck("ウェイク検出")
        }
        if (job?.isActive != true) launchSession()
        else kickReconnect("Hey Museを聞いたので")
        val connected =
            CharmRuntime.connState == CharmRuntime.ConnState.CONNECTED
        if (!connected && CharmRuntime.localVoiceEnabled(this)) {
            startLocalCommandListening()
        } else {
            startWakeCall()
        }
    }

    /** 接続が安定するまで待ってから通話を始める (従来のHey Muse経路)。 */
    private fun startWakeCall() {
        wakeCallJob = scope.launch {
            val deadline = System.currentTimeMillis() + WAKE_CONNECT_WAIT_MS
            while (isActive &&
                CharmRuntime.connState != CharmRuntime.ConnState.CONNECTED &&
                System.currentTimeMillis() < deadline
            ) {
                delay(400)
            }
            if (!isActive || CharmRuntime.inCall) return@launch
            if (CharmRuntime.connState == CharmRuntime.ConnState.CONNECTED) {
                callController.start()
            } else {
                CharmRuntime.setCall(
                    CharmRuntime.CallPhase.IDLE,
                    "Hey Museは聞こえたけど、まだ接続できてないよ。" +
                        "少し待ってもう一度言ってね",
                )
            }
            // 通話中はリスナーを止め、終わったら再開できるよう判定し直す
            wakeListener.refresh()
        }
    }

    /**
     * オフライン/未接続時のローカル音声コマンド聞き取り (3.3)。
     * Hey Muse リスナー (AudioRecord) を止めてから端末内音声認識を
     * 始める。ライト/カメラとして判定できたら端末の中だけで実行し、
     * 判定できなければ接続を待って通常通話へ回す (言葉は繰り返しに
     * なるが、オフラインで何も起きないよりはよい)。
     */
    private fun startLocalCommandListening(attempt: Int = 0) {
        CharmRuntime.setLocalActive(true)
        CharmRuntime.setLocalStatus(
            if (attempt == 0) {
                "ローカル音声: 接続できてないので端末の中で聞いてるよ。" +
                    "合図の音のあと「ライト付けて」「カメラ起動」" +
                    "「写真撮って」と言ってね"
            } else {
                "ローカル音声: 聞き取れなかったよ。合図の音のあと、" +
                    "もう一度「ライト付けて」「カメラ起動」と言ってね"
            })
        CharmRuntime.setCall(
            CharmRuntime.CallPhase.IDLE,
            "接続できてないので、ローカルで聞いてるよ",
        )
        // 5.4: 端末内 SpeechRecognizer は実機で「声が聞こえなかった」
        // になったため、呼びかけ検出で実績のある Vosk 経路で
        // コマンド語だけを聞く。Vosk が使えない場合だけ従来経路へ落とす。
        wakeListener.startLocalCommandListening { text, voskOk ->
            if (!voskOk) {
                startLocalCommandListeningFallback()
            } else if ((text.isNullOrBlank() ||
                    LocalCommandParser.parse(text) == LocalCommand.NONE) &&
                attempt == 0 &&
                CharmRuntime.connState != CharmRuntime.ConnState.CONNECTED &&
                !CharmRuntime.inCall
            ) {
                // 5.8: 聞き取れなかった場合だけでなく、言葉は拾えたが
                // コマンド判定できなかった場合 (「ライト」だけ等) も、
                // 合図の音を出してもう一度だけ聞く。従来は判定でき
                // なかった時点で通話待ちへ回り、ライトが反応しなかった。
                CharmRuntime.setLocalDiag(
                    "コマンド=なし / 理由=判定できなかったので聞き直す" +
                        " / 聞き取り=「${text ?: "なし"}」")
                CharmRuntime.setHeardText("")
                startLocalCommandListening(attempt = 1)
            } else {
                onLocalCommandResult(
                    text,
                    if (text.isNullOrBlank()) {
                        android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    } else {
                        0
                    },
                    onDevice = true,
                )
            }
        }
    }

    /** 5.4: Vosk 経路が使えない場合の従来経路 (SpeechRecognizer)。 */
    private fun startLocalCommandListeningFallback() {
        if (!CharmRuntime.localActive || CharmRuntime.inCall) {
            CharmRuntime.setLocalActive(false)
            wakeListener.refresh()
            return
        }
        // ウェイクリスナーを止めてマイクを空ける
        wakeListener.refresh()
        Handler(Looper.getMainLooper()).postDelayed({
            if (!CharmRuntime.localActive || CharmRuntime.inCall) {
                CharmRuntime.setLocalActive(false)
                wakeListener.refresh()
                return@postDelayed
            }
            val listener = LocalVoiceListener(
                context = this,
                timeoutMs = LOCAL_LISTEN_TIMEOUT_MS,
                onPartial = { text -> CharmRuntime.setHeardText(text) },
                onResult = { text, errorCode, onDevice ->
                    localVoiceListener = null
                    onLocalCommandResult(text, errorCode, onDevice)
                },
            )
            localVoiceListener = listener
            listener.start()
        }, LOCAL_MIC_RELEASE_DELAY_MS)
    }

    private fun onLocalCommandResult(
        text: String?,
        errorCode: Int,
        onDevice: Boolean,
    ) {
        val command = text?.let { LocalCommandParser.parse(it) }
            ?: LocalCommand.NONE
        val recognizerKind =
            if (onDevice) "端末内認識(Vosk)" else "通常認識(オフライン優先)"
        // 5.8: 認識結果と判定を診断に残す (単語限定の聞き取りなので
        // 出るのはコマンド語と [unk] だけ。会話本文は入らない)
        val heardDiag = " / 聞き取り=「${text ?: "なし"}」判定=$command"
        CharmRuntime.setLocalActive(false)
        // 3.5: ローカルコマンド完了後は聞き取り中テキストを残さない
        CharmRuntime.setHeardText("")
        when (command) {
            LocalCommand.TORCH_ON, LocalCommand.TORCH_OFF -> {
                val on = command == LocalCommand.TORCH_ON
                val result = runCatching { TorchController.setTorch(this, on) }
                if (result.isSuccess) {
                    EarconPlayer.playLocalDoneChime()
                    val message =
                        if (on) "ローカルでライトを点けたよ"
                        else "ローカルでライトを消したよ"
                    CharmRuntime.setLocalStatus("ローカル音声: $message")
                    CharmRuntime.setNotice(message)
                    CharmRuntime.setLocalDiag(
                        "コマンド=${if (on) "ライト点灯" else "ライト消灯"}" +
                            " / 結果=成功 / 認識=$recognizerKind" + heardDiag)
                } else {
                    val reason = result.exceptionOrNull()?.message
                        ?: "ライトを操作できなかったよ"
                    CharmRuntime.setLocalStatus("ローカル音声: $reason")
                    CharmRuntime.setNotice(reason)
                    CharmRuntime.setLocalDiag(
                        "コマンド=${if (on) "ライト点灯" else "ライト消灯"}" +
                            " / 結果=失敗 / 認識=$recognizerKind" + heardDiag)
                }
                // 3.5: ライト操作で完結し通常通話へ進まないため、
                // Hey Muse 検出時に取った wakeLock を即解放する
                // (未接続の再接続用 wakeLock は接続側が取り直す)
                releaseWakeLock()
                wakeListener.refresh()
            }
            LocalCommand.CAMERA_OPEN, LocalCommand.PHOTO_NOW -> {
                EarconPlayer.playLocalDoneChime()
                val action =
                    if (command == LocalCommand.PHOTO_NOW) "photo" else "open"
                CharmRuntime.setLocalStatus(
                    if (action == "photo") {
                        "ローカル音声: カメラを開いて撮るよ (保存は端末の中だけだよ)"
                    } else {
                        "ローカル音声: カメラを開くよ。「シャッター」で撮れるよ"
                    })
                val forLStand = CharmRuntime.isLStandShowing()
                CharmRuntime.setLocalDiag(
                    "コマンド=${if (action == "photo") "写真撮影" else "カメラ起動"}" +
                        " / 結果=${if (forLStand) "L字画面" else "丸画面"}へ依頼" +
                        " / 認識=$recognizerKind" + heardDiag)
                CharmRuntime.requestLocalCamera(action)
                // 4.5: L字表示中は LStandAvatarView が受け取るので
                // 丸画面 (displayId=2) は起動しない。
                // 4.7: 丸画面が既に前面のときも起こさない (onPauseが
                // 一瞬走って開いた直後のカメラを閉じてしまうため)。
                if (!forLStand && !CharmRuntime.roundResumed) {
                    showRoundScreenForWake()
                }
                // 5.5: 閉じた状態で依頼が受け取られていない場合は
                // 少し待って丸画面を起こし直す (前面判定が古い/
                // ロック画面の裏/起動制限で弾かれた場合の保険)。
                if (!forLStand) {
                    scope.launch {
                        for (delayMs in longArrayOf(1_200L, 2_300L)) {
                            delay(delayMs)
                            if (CharmRuntime.hasPendingLocalCamera() &&
                                !CharmRuntime.isLStandShowing()) {
                                CharmRuntime.noteWakeEvent(
                                    "音声カメラ依頼が未受取なので丸画面を起こし直す")
                                showRoundScreenForWake()
                            }
                        }
                    }
                }
                // カメラ中はリスナーを止めたまま (丸画面側が閉じたら再開)
                wakeListener.refresh()
            }
            else -> {
                // ローカルコマンドではなかった。接続できていれば通話へ、
                // まだなら接続待ちの通話経路へ回す。
                val reason = if (text.isNullOrBlank()) {
                    LocalVoiceListener.errorLabel(errorCode)
                } else {
                    "ローカルコマンドではなかった"
                }
                CharmRuntime.setLocalStatus(
                    "ローカル音声: $reason。接続できたら通話を始めるね")
                CharmRuntime.setLocalDiag(
                    "コマンド=なし / 理由=$reason / 認識=$recognizerKind" + heardDiag)
                startWakeCall()
            }
        }
    }

    /**
     * Hey Muse 検出時に丸画面をロック画面へ出す (2.6)。
     * RoundCharmActivity は showWhenLocked / turnScreenOn 付き。
     * バックグラウンドからの画面起動は制限されるため、フルスクリーン
     * 通知 (許可があればロック画面に丸画面が出る) と直接起動の両方を
     * 試みる。どちらも失敗しても通話自体は音声だけで進む。
     */
    /** 5.7: 丸画面起動の試行回数 (通知/PendingIntentを毎回新しくするため)。 */
    @Volatile private var roundLaunchSeq: Int = 0

    /**
     * 5.7: ウェイク検出後に丸画面が前面へ出たか確認し、出ていなければ
     * 起こし直す。実機5.6で「ねえミューズ」のあと時計のままのことが
     * あった。フルスクリーン通知は画面ON・未ロックだとヘッズアップ
     * 止まりになることがあり、直接起動はバックグラウンド起動制限で
     * 無言で弾かれることがあるため、1回投げて終わりにしない。
     * 本体を開いてメイン画面を見ているときは引き戻さない。
     */
    private fun scheduleRoundForegroundCheck(reason: String) {
        scope.launch {
            for (delayMs in longArrayOf(1_200L, 2_300L)) {
                delay(delayMs)
                if (stoppedByUser) return@launch
                if (CharmRuntime.roundResumed) return@launch
                if (CharmRuntime.isLStandShowing() ||
                    CharmRuntime.mainResumed) return@launch
                CharmRuntime.noteWakeEvent(
                    "丸画面が前面に出ていないので起こし直す ($reason)")
                showRoundScreenForWake("$reason/起こし直し")
            }
            if (!CharmRuntime.roundResumed &&
                !CharmRuntime.isLStandShowing() &&
                !CharmRuntime.mainResumed) {
                CharmRuntime.setRoundLaunchDiag(
                    "前面に出なかった ($reason) / " +
                        roundLaunchConditions())
                CharmRuntime.noteWakeEvent(
                    "丸画面が前面に出なかった ($reason)。診断の" +
                        "「丸画面起動」行を見てね")
            }
        }
    }

    /** 5.7: 丸画面起動時の条件 (診断用。本文は含めない)。 */
    private fun roundLaunchConditions(): String {
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        val display2 = runCatching {
            getSystemService(DisplayManager::class.java)?.getDisplay(2)
        }.getOrNull()
        val display2State = when (display2?.state) {
            android.view.Display.STATE_ON -> "ON"
            android.view.Display.STATE_OFF -> "OFF"
            android.view.Display.STATE_DOZE -> "DOZE"
            android.view.Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
            null -> "なし"
            else -> "state=${display2.state}"
        }
        return "画面=${if (pm?.isInteractive == true) "ON" else "OFF"}" +
            " / ロック=${km?.isKeyguardLocked}" +
            " / サブ画面=$display2State" +
            " / 丸画面前面=${CharmRuntime.roundResumed}" +
            " / メイン前面=${CharmRuntime.mainResumed}" +
            " / L字表示中=${CharmRuntime.isLStandShowing()}" +
            " / 角度=${CharmRuntime.hingeAngleDeg?.let { "%.0f度".format(it) } ?: "不明"}" +
            " / フルスクリーン通知=" +
            if (CharmRuntime.canUseFullScreenIntent(this)) "許可" else "未許可"
    }

    private fun showRoundScreenForWake(reason: String = "ウェイク") {
        // 5.6: フルスクリーン通知が未許可だと閉じた消灯・ロック
        // 状態から前面に出られない。原因が診断で分かるよう残す
        // (許可はメイン画面「ロック画面表示を許可する」から)。
        if (!CharmRuntime.canUseFullScreenIntent(this)) {
            CharmRuntime.noteWakeEvent(
                "フルスクリーン通知が未許可だよ。閉じた状態では" +
                    "丸画面が出られないかも (メイン画面で許可してね)")
        }
        val seq = ++roundLaunchSeq
        val intent = Intent(this, RoundCharmActivity::class.java).apply {
            // 5.7: 試行ごとにIntentを別物にする。同じPendingIntent/
            // 同じ通知IDの再通知だと、フルスクリーン通知が再発火
            // しないことがあるため。
            data = Uri.parse("maru-charm://round/wake/$seq")
            putExtra(RoundCharmActivity.EXTRA_ROUTE, "hey-muse")
            // 5.6: FLAG_ACTIVITY_CLEAR_TASK は付けない。前面復帰時に
            // タスクごと作り直されて onPause が走り、開いた直後の
            // カメラを閉じる競合の元になるため。RoundCharmActivity は
            // singleInstance なので既存インスタンスへ onNewIntent が届く。
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            )
        }
        // 5.7: メイン画面ボタンと同じ起動オプション (displayId=2 +
        // 466x466 bounds + 全画面モード) を使う。従来はdisplayId
        // だけだったため、小さい四角ウィンドウ状態を引きずる/
        // 時計に負ける経路があった。
        val options = runCatching {
            RoundCharmActivity.roundLaunchOptions().toBundle()
        }.getOrNull()
        CharmRuntime.setRoundLaunchDiag(
            "起動を投げた ($reason #$seq) / " + roundLaunchConditions())
        // フルスクリーン通知 (ロック画面表示の正式な経路)
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    WAKE_CHANNEL, "Hey Muse検出", NotificationManager.IMPORTANCE_HIGH)
            )
            // 5.7: 前の通知が残っていると再通知でフルスクリーン
            // 通知が発火しないことがあるため、先に消してから出す
            manager.cancel(WAKE_NOTIFICATION_ID)
            val fullScreen = PendingIntent.getActivity(
                this, 1000 + seq, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                options,
            )
            val notification = Notification.Builder(this, WAKE_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("まるチャーム")
                .setContentText("Hey Museを聞いたよ。話してね")
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setFullScreenIntent(fullScreen, true)
                .setAutoCancel(true)
                .build()
            manager.notify(WAKE_NOTIFICATION_ID, notification)
            CharmRuntime.noteWakeEvent("丸画面のフルスクリーン通知を出した")
        }.onFailure {
            CharmRuntime.noteWakeEvent(
                "フルスクリーン通知に失敗 (${it.javaClass.simpleName})")
        }
        // 直接起動も試みる (丸画面表示中・許可がある端末ではこちらが速い)
        runCatching {
            startActivity(intent, options)
            CharmRuntime.noteWakeEvent("丸画面を直接起動した")
        }.onFailure {
            CharmRuntime.noteWakeEvent(
                "丸画面の直接起動は止められた (${it.javaClass.simpleName})")
        }
    }

    /**
     * 待機中 (DISCONNECTED) のとき、待機タイマーを待たずにセッションを
     * 起こし直す。2.1からは CONNECTING のまま長く止まっている場合も
     * 起こし直す (2.0実機: 閉じたままだと復帰せず、開いても遅い。
     * 診断はCONNECTINGで、従来のキックはDISCONNECTED限定のため
     * 画面ONでも何も起きなかった)。接続直後・通話中・未登録・エラー
     * (登録拒否など) では触らない。連打は10秒間引く。
     */
    @Synchronized
    private fun kickReconnect(reason: String): Boolean {
        if (stoppedByUser) return false
        val state = CharmRuntime.connState
        val staleConnecting = state == CharmRuntime.ConnState.CONNECTING &&
            CharmRuntime.connStateAgeMs() >= CONNECTING_STALE_MS
        if (state != CharmRuntime.ConnState.DISCONNECTED && !staleConnecting) {
            return false
        }
        if (CharmRuntime.inCall) return false
        if (job?.isActive != true) return false
        // 5.4: core の再試行が近い (12秒以内) 間は打ち切らない。
        // 実機5.3では CONNECTING→待機 を数秒間隔で繰り返しており、
        // 画面ON/ネットワーク等のキックがそのたびにセッションを
        // 作り直すと、単回使用の更新トークンのローテーションを
        // 途中でキャンセルしかねない。再試行までCPUは起こしておく。
        if (state == CharmRuntime.ConnState.DISCONNECTED) {
            val remainMs = waitingUntilMs - SystemClock.elapsedRealtime()
            if (remainMs in 1..KICK_SKIP_RETRY_WITHIN_MS) {
                acquireWakeLock()
                CharmRuntime.setReconnectInfo(
                    "$reason、再試行まであと約${(remainMs + 999) / 1000}秒" +
                        "なので待つよ (待機${consecutiveWaiting}回目)")
                return false
            }
        }
        val now = System.currentTimeMillis()
        if (now - lastKickAtMs < KICK_THROTTLE_MS) return false
        if (CharmRuntime.store(this).loadPairing() == null) return false
        lastKickAtMs = now
        watchdogJob?.cancel()
        connectingWatchdogJob?.cancel()
        CharmRuntime.setReconnectInfo("$reason、待機を打ち切って再接続したよ")
        CharmRuntime.setState(
            CharmRuntime.ConnState.CONNECTING,
            "接続し直してるよ… ($reason)",
        )
        gadget?.stop()
        job?.cancel()
        launchSession()
        return true
    }

    /**
     * 待機が15秒を超える場合は、15秒の時点で起こし直して
     * 実質の再試行間隔を最大15秒に抑える (core内部の待機は最大60秒)。
     */
    private fun scheduleWaitingWatchdog(delayMs: Long) {
        watchdogJob?.cancel()
        if (delayMs <= MAX_WAIT_MS) return
        val generation = waitingGeneration
        watchdogJob = scope.launch {
            delay(MAX_WAIT_MS)
            if (generation != waitingGeneration) return@launch
            if (!kickReconnect("待機が長かったので")) {
                // 間引きで弾かれたら、間引き明けにもう一度だけ試す
                delay(KICK_THROTTLE_MS)
                if (generation == waitingGeneration) {
                    kickReconnect("待機が長かったので")
                }
            }
        }
    }

    /**
     * CONNECTING のまま一定時間進まなければセッションを起こし直す。
     * スリープ明けに半開きの通信で止まると、core の待機 (Waiting) にも
     * 入らず DISCONNECTED にもならないため、従来は誰も復帰させなかった。
     */
    private fun scheduleConnectingWatchdog(generation: Long) {
        connectingWatchdogJob?.cancel()
        connectingWatchdogJob = scope.launch {
            delay(CONNECTING_TIMEOUT_MS)
            if (generation != sessionGeneration || stoppedByUser) return@launch
            if (CharmRuntime.connState != CharmRuntime.ConnState.CONNECTING) {
                return@launch
            }
            if (CharmRuntime.inCall) return@launch
            synchronized(this@LinkForegroundService) {
                if (generation != sessionGeneration || stoppedByUser) return@launch
                lastKickAtMs = System.currentTimeMillis()
                CharmRuntime.setReconnectInfo(
                    "接続中のまま${CONNECTING_TIMEOUT_MS / 1000}秒進まなかったので、" +
                        "セッションを起こし直したよ")
                gadget?.stop()
                job?.cancel()
                launchSession("接続が止まってたので、接続し直してるよ…")
            }
        }
    }

    /**
     * 未接続の間だけCPUを起こしておく (最大3分で自動解除)。
     * 本体を閉じたままスリープ/Dozeに入ると、常駐サービスがあっても
     * 再接続タイマーや通信が止まり、開くまで復帰しなかったため。
     * 接続できたら即解除するので、通常時の電池消費は増えない。
     */
    private fun acquireWakeLock() {
        runCatching {
            val lock = wakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "maru-charm:link")
                ?.apply { setReferenceCounted(false) }
                .also { wakeLock = it }
            lock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stoppedByUser = true
                localVoiceListener?.cancel()
                localVoiceListener = null
                CharmRuntime.setLocalActive(false)
                wakeListener.stop()
                stopLink()
                CharmRuntime.setState(
                    CharmRuntime.ConnState.STOPPED,
                    "接続を止めてるよ。メイン画面の「接続する」で再開できるよ",
                )
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                // 手動再接続は間引きを無視して即実行し、結果を状態文言に出す。
                // (以前は5秒間引きで無言で無視され、押しても効かないように
                // 見えた。連打しても世代ガードで最後の1回だけが有効になる)
                stoppedByUser = false
                startForegroundCompat()
                watchdogJob?.cancel()
                connectingWatchdogJob?.cancel()
                lastKickAtMs = System.currentTimeMillis()
                if (CharmRuntime.inCall) {
                    runCatching { callController.hangup("manual_reconnect") }
                }
                CharmRuntime.setReconnectInfo("手動で再接続を押したので、即座に接続し直したよ")
                gadget?.stop()
                job?.cancel()
                launchSession("再接続を押したよ。接続し直してるよ…")
                return START_STICKY
            }
            ACTION_TOGGLE_CALL -> {
                stoppedByUser = false
                startForegroundCompat()
                if (job?.isActive != true) launchSession()
                else kickReconnect("通話を始めるので")
                callController.toggle()
                return START_STICKY
            }
            ACTION_BARGE_IN -> {
                // Museが話している間のタップ: 喋るのを止めて聞く
                callController.bargeIn()
                return START_STICKY
            }
            ACTION_HANGUP_CALL -> {
                callController.hangup(intent.getStringExtra(EXTRA_REASON) ?: "user_hangup")
                return START_STICKY
            }
            ACTION_ASK_PHOTO -> {
                stoppedByUser = false
                startForegroundCompat()
                if (job?.isActive != true) launchSession()
                else kickReconnect("写真を送るので")
                askPhoto()
                return START_STICKY
            }
            ACTION_WAKE_REFRESH -> {
                // メイン画面で Hey Muse 設定を変えた直後に反映する
                stoppedByUser = false
                startForegroundCompat()
                if (job?.isActive != true) launchSession()
                wakeListener.refresh()
                updateNotification(CharmRuntime.status)
                return START_STICKY
            }
            ACTION_SYNC_AVATAR -> {
                stoppedByUser = false
                startForegroundCompat()
                if (job?.isActive == true) triggerAvatarSync() else launchSession()
                return START_STICKY
            }
            else -> {
                // 画面表示などからの ensure。待機中なら待たずに再接続する。
                stoppedByUser = false
                startForegroundCompat()
                if (job?.isActive != true) launchSession()
                else if (!kickReconnect("画面を開いたので")) refreshStatusFromSession()
                return START_STICKY
            }
        }
    }

    private fun refreshStatusFromSession() {
        val session = gadget?.session
        if (session?.isReadyAndOpen == true) {
            CharmRuntime.setState(
                CharmRuntime.ConnState.CONNECTED,
                "登録できたよ" + (session.museName?.let { " ($it)" } ?: ""),
            )
        }
    }

    private fun launchSession(statusText: String = "接続中…") {
        val store = CharmRuntime.store(this)
        if (store.loadPairing() == null) {
            CharmRuntime.setState(CharmRuntime.ConnState.UNPAIRED, "未登録: 先にサインインしてね")
            stopSelf()
            return
        }
        val previous = job
        val generation = ++sessionGeneration
        CharmRuntime.setState(CharmRuntime.ConnState.CONNECTING, statusText)
        updateNotification(statusText)
        acquireWakeLock()
        scheduleConnectingWatchdog(generation)
        job = scope.launch {
            // 前のセッションの終了を待つ (単一セッション維持)。
            // 長引く場合はその旨を状態文言に出す (無表示で止まって見えないように)。
            val joinNotice = launch {
                delay(3_000)
                if (generation == sessionGeneration && !stoppedByUser) {
                    CharmRuntime.setState(
                        CharmRuntime.ConnState.CONNECTING,
                        "前の接続の終了を待ってるよ…少し待ってね",
                    )
                }
            }
            // 前の終了待ちは上限付き。通信が半開きで止まっていると
            // join が返らず、新しい接続が永遠に始まらなかったため。
            // 旧セッションは stop+cancel 済みで、世代ガードにより
            // 遅れたイベントは新しい状態を上書きしない。
            val joined = previous == null ||
                withTimeoutOrNull(PREVIOUS_JOIN_TIMEOUT_MS) {
                    previous.join(); true
                } == true
            joinNotice.cancel()
            if (!joined && generation == sessionGeneration && !stoppedByUser) {
                CharmRuntime.setReconnectInfo(
                    "前の接続の終了が${PREVIOUS_JOIN_TIMEOUT_MS / 1000}秒で" +
                        "終わらなかったので、待たずに新しい接続を始めたよ")
            }
            // 連打・キックで新しい世代が始まっていたら、この起動は捨てる
            if (!isActive || stoppedByUser || generation != sessionGeneration) return@launch
            val service = GadgetService(
                store = store,
                device = CharmRuntime.deviceDescription(this@LinkForegroundService, store),
                commands = {
                    CharmCommands.create(this@LinkForegroundService) {
                        // 4.5 call.hangup: 通話中なら音声コマンドで終了
                        if (CharmRuntime.inCall) {
                            callController.hangup("voice_command")
                            true
                        } else {
                            false
                        }
                    }
                },
                onEvent = { event ->
                    if (generation == sessionGeneration) onServiceEvent(event)
                },
            )
            gadget = service
            CharmRuntime.gadgetService = service
            try {
                service.run()
                if (!stoppedByUser && isActive && generation == sessionGeneration) {
                    CharmRuntime.setState(
                        CharmRuntime.ConnState.DISCONNECTED,
                        "接続が終わったよ。約10秒後に自動で接続し直すね。" +
                            "長く続くようなら再サインインを試してね(SDKトークンは残ってるよ)",
                    )
                    // 5.4: run() が戻ったまま誰も起こさない穴を塞ぐ
                    scheduleSessionRelaunch(generation)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!stoppedByUser && isActive && generation == sessionGeneration) {
                    // 5.7: 例外種別 (とHTTP状態だけ) を診断に残す
                    val http = Regex("HTTP (\\d{3})")
                        .find(e.message.orEmpty())?.groupValues?.getOrNull(1)
                    CharmRuntime.setConnReason(
                        "例外 ${e.javaClass.simpleName}" +
                            (http?.let { " / HTTP=$it" } ?: ""))
                    CharmRuntime.setState(
                        CharmRuntime.ConnState.ERROR,
                        "接続でエラーが出たよ (${e.javaClass.simpleName})。" +
                            "約10秒後に自動で接続し直すね",
                    )
                    scheduleSessionRelaunch(generation)
                }
            } finally {
                if (gadget === service) {
                    gadget = null
                    if (CharmRuntime.gadgetService === service) CharmRuntime.gadgetService = null
                }
                // 5.1: 通信がエラー/終了で終わった片付けでも WakeLock を
                // 解放する (AWS Quick監査の中指摘)。登録成功時と停止時
                // だけ解放していたため、エラーが続くと3分タイムアウト
                // まで起こし続ける経路があった。新しい世代の接続が
                // 既に始まっている場合はそちらが保持しているので触らない。
                if (generation == sessionGeneration) releaseWakeLock()
            }
        }
    }

    /**
     * 5.4: セッションが終了/エラーで終わったあとの自動再起動。
     * 世代が変わっていたら (手動再接続やキックで新しいセッションが
     * 始まっていたら) 何もしない。
     */
    private fun scheduleSessionRelaunch(generation: Long) {
        acquireWakeLock()
        scope.launch {
            delay(SESSION_RELAUNCH_DELAY_MS)
            if (stoppedByUser || generation != sessionGeneration) return@launch
            if (job?.isActive == true) return@launch
            CharmRuntime.setReconnectInfo(
                "接続が終わっていたので自動で接続し直したよ")
            launchSession("接続し直してるよ…")
        }
    }

    /**
     * カメラで撮った画像に質問を添えて専用チャットへ送り、返信を丸画面へ出す。
     * 画像はメモリ上のみで、送信以外に保存・ログしない。
     */
    private fun askPhoto() {
        if (photoJob?.isActive == true) {
            CharmRuntime.setPhoto("いま送ってるよ。少し待ってね", busy = true, failed = false)
            return
        }
        val bytes = CharmRuntime.pendingPhoto
        val caption = CharmRuntime.pendingCaption.ifBlank { pendingCaption }
            .ifBlank { "これどう思う？" }
        if (bytes == null) {
            CharmRuntime.setPhotoDiag("段階=送信前 / 写真なし")
            CharmRuntime.setPhoto("写真が無いよ。もう一度撮ってね", busy = false, failed = false)
            return
        }
        photoJob = scope.launch {
            val startedAt = System.currentTimeMillis()
            var stage = "接続待ち"
            fun diag(extra: String = "") {
                val elapsed = (System.currentTimeMillis() - startedAt) / 1000
                CharmRuntime.setPhotoDiag(
                    "段階=$stage / 写真=${bytes.size / 1024}KB / 質問=${caption.length}文字" +
                        " / 接続=${CharmRuntime.connState} / 経過=${elapsed}秒" +
                        if (extra.isNotEmpty()) " / $extra" else "")
            }
            fun fail(message: String, extra: String = "") {
                diag(extra)
                // 写真と質問は保持したまま。丸画面の「もう一度送る」で再試行できる。
                CharmRuntime.setPhoto(message, reply = "", busy = false, failed = true)
            }
            CharmRuntime.setPhoto("送ってるよ…", reply = "", busy = true, failed = false)
            diag()
            try {
                if (bytes.size > 2 * 1024 * 1024) {
                    stage = "送信前チェック"
                    fail("写真が大きすぎて送れなかったよ。もう一度撮ってね",
                        "上限=2MB")
                    return@launch
                }
                // 接続が安定するまで待つ (常駐側の更新と直列化)
                val deadline = System.currentTimeMillis() + 30_000
                var session = gadget?.session
                while (session?.isReadyAndOpen != true) {
                    if (System.currentTimeMillis() > deadline) {
                        fail("まだ接続できてないみたい。リングが緑になったら" +
                            "「もう一度送る」を押してね",
                            "理由=接続待ちタイムアウト")
                        return@launch
                    }
                    delay(500)
                    session = gadget?.session
                }
                stage = "送信・返信待ち"
                diag()
                val image = ChatMessage.Image(
                    bytes = bytes,
                    mimeType = "image/jpeg",
                    caption = caption,
                    filename = "maru-charm-photo.jpg",
                    // voice=true は「返信を音声で」の指定。丸画面では
                    // 文字の返信が欲しいので false にする (1.3で修正)。
                    voice = false,
                )
                val onEvent: (TurnEvent) -> Unit = { event ->
                    if (event is AgentStatus && !event.activityText.isNullOrBlank()) {
                        stage = "返信待ち"
                        diag()
                        CharmRuntime.setPhoto(event.activityText!!, busy = true, failed = false)
                    }
                }
                val result = session.sendAndWait(
                    image,
                    sessionId = CharmRuntime.chatSessionId(this@LinkForegroundService),
                    timeoutMs = 180_000,
                    onEvent = onEvent,
                )
                // 1.5: メインチャットへの再送はしない。写真も通話も同じ
                // 専用サブチャットに統一し、文脈が噛み合うようにする。
                // 失敗したら写真を保持して「もう一度送る」で再試行する。
                val reply = result.reply?.trim().orEmpty()
                val resultInfo = "送信状態=${result.sent} / 問題=${result.problem ?: "なし"}" +
                    " / 終了状態=${result.terminalStatus ?: "-"}"
                when {
                    reply.isNotEmpty() -> {
                        stage = "完了"
                        diag(resultInfo)
                        CharmRuntime.pendingPhoto = null
                        CharmRuntime.pendingCaption = ""
                        CharmRuntime.setPhoto("タップか×で閉じる", reply = reply,
                            busy = false, failed = false)
                    }
                    result.problem == ChatProblem.TIMEOUT ->
                        fail("返信が遅れてるよ。届いてるかもしれないけど、" +
                            "「もう一度送る」もできるよ", resultInfo)
                    result.problem == ChatProblem.REFUSED ->
                        fail("Muse側に受け付けてもらえなかったよ。少し待って「もう一度送る」を押してね。直らない場合は診断情報を送ってね",
                            resultInfo)
                    result.problem == ChatProblem.CONNECTION ->
                        fail("途中で接続が切れたみたい。リングが緑になったら" +
                            "「もう一度送る」を押してね", resultInfo)
                    result.sent == ChatSendState.NOT_SENT ->
                        fail("送れなかったよ。接続を見て「もう一度送る」を押してね",
                            resultInfo)
                    else ->
                        fail("返信が空だったよ。「もう一度送る」で聞き直せるよ",
                            resultInfo)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val http = Regex("HTTP (\\d{3})").find(e.message.orEmpty())
                    ?.groupValues?.getOrNull(1)
                fail("送信でエラーが出たよ (${e.javaClass.simpleName})。" +
                    "「もう一度送る」を押してみてね",
                    "例外=${e.javaClass.simpleName}" +
                        (http?.let { " / HTTP=$it" } ?: ""))
            }
            // 失敗時は pendingPhoto を消さない (再試行のため)。成功時のみ上で消す。
        }
    }

    /** 登録完了後と定期再同期。echo-muse の triggerAvatarSync を簡略化したもの。 */
    @Synchronized
    private fun triggerAvatarSync() {
        if (avatarJob?.isActive == true) return
        avatarJob = scope.launch {
            while (isActive && !stoppedByUser) {
                val store = CharmRuntime.store(this@LinkForegroundService)
                val pairing = store.loadPairing() ?: return@launch
                val session = gadget?.session
                if (session?.isReadyAndOpen == true) {
                    CharmRuntime.setAvatarStatus("アバター同期中…")
                    try {
                        val synced = AvatarSync.sync(
                            session,
                            CharmRuntime.storeDir(this@LinkForegroundService),
                            pairing.pairingId,
                            preferLight = true,
                        ) { updated ->
                            if (store.loadPairing()?.pairingId == pairing.pairingId) {
                                CharmRuntime.setAvatarAssets(updated)
                            }
                        }
                        if (store.loadPairing()?.pairingId == pairing.pairingId) {
                            if (synced.hasAnyMedia) {
                                CharmRuntime.setAvatarAssets(synced)
                            } else {
                                CharmRuntime.setAvatarStatus(
                                    "アバターを取得できなかったよ。少し待って「アバター再同期」を押してね"
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        CharmRuntime.setAvatarStatus(
                            "アバター同期でエラー (${e.javaClass.simpleName})。「アバター再同期」を試してね"
                        )
                    }
                    // 6.9: 追加状態 (playing_music 等) の種類一覧と取得。
                    // 失敗しても既存表示には影響させない。
                    runCatching {
                        val extra = ExtraAvatarSync.sync(
                            session,
                            CharmRuntime.storeDir(this@LinkForegroundService),
                            pairing.pairingId,
                        )
                        if (store.loadPairing()?.pairingId == pairing.pairingId) {
                            CharmRuntime.setExtraAvatar(extra.variantKeys, extra.clips)
                        }
                    }
                    delay(AVATAR_RESYNC_MS)
                } else {
                    delay(3_000)
                }
            }
        }
    }

    private fun onServiceEvent(event: ServiceEvent) {
        val (state, text) = when (event) {
            is ServiceEvent.Unpaired -> {
                CharmRuntime.setConnReason("未登録 (Unpaired)")
                CharmRuntime.ConnState.UNPAIRED to
                    "未登録: サインインが必要だよ。メイン画面でコードを送って登録してね"
            }
            is ServiceEvent.SdkTokenChanged -> {
                CharmRuntime.setConnReason("SDKトークン変更 (SdkTokenChanged)")
                CharmRuntime.ConnState.ERROR to
                    "SDKトークンが変わったよ。メイン画面で再サインインしてね"
            }
            is ServiceEvent.TokenRefused -> {
                CharmRuntime.setConnReason("登録拒否 (TokenRefused)")
                CharmRuntime.ConnState.ERROR to
                    "登録が拒否されたよ。SDKトークンは残ってるから、メイン画面で再サインインしてね"
            }
            is ServiceEvent.Connecting -> {
                waitingUntilMs = 0
                acquireWakeLock()
                CharmRuntime.ConnState.CONNECTING to "接続中…"
            }
            is ServiceEvent.Registered -> {
                // 5.4: 回復条件が後から分かるよう、待機回数を残す
                if (consecutiveWaiting > 0) {
                    CharmRuntime.setReconnectInfo(
                        "待機${consecutiveWaiting}回のあと接続したよ")
                }
                consecutiveWaiting = 0
                CharmRuntime.setConnReason("接続できたよ (Registered)")
                waitingUntilMs = 0
                waitingGeneration++
                watchdogJob?.cancel()
                connectingWatchdogJob?.cancel()
                releaseWakeLock()
                triggerAvatarSync()
                CharmRuntime.ConnState.CONNECTED to
                    ("登録できたよ" + (event.museName?.let { " ($it)" } ?: ""))
            }
            is ServiceEvent.Disconnected -> {
                acquireWakeLock()
                // 5.7: 切断理由 (LinkOutcome) を診断に残す。従来は
                // 捨てていたため、待機を繰り返しても理由が分からなかった。
                val reason = when (event.outcome.name) {
                    "UNREACHABLE" -> "サーバーに届かない (UNREACHABLE)"
                    "AUTH_REJECTED" -> "認証が拒否された (AUTH_REJECTED)"
                    "FORBIDDEN" -> "禁止された (FORBIDDEN)"
                    "UNPAIRED" -> "未登録扱い (UNPAIRED)"
                    "CLOSED" -> "通信が閉じた (CLOSED)"
                    "STOPPED" -> "停止した (STOPPED)"
                    else -> event.outcome.name
                }
                CharmRuntime.setConnReason(reason)
                CharmRuntime.ConnState.DISCONNECTED to
                    "切断されたよ ($reason)。再接続を試みてるね"
            }
            is ServiceEvent.CommandsOmitted ->
                CharmRuntime.connState to "一部のコマンドが省略されたよ"
            is ServiceEvent.Waiting -> {
                acquireWakeLock()
                consecutiveWaiting++
                waitingUntilMs =
                    SystemClock.elapsedRealtime() + event.delayMs
                waitingGeneration++
                scheduleWaitingWatchdog(event.delayMs)
                val seconds = (minOf(event.delayMs, MAX_WAIT_MS) + 999) / 1000
                // 5.7: 待機の理由も直近の切断理由を添えて診断に出す
                CharmRuntime.setReconnectInfo(
                    "待機${consecutiveWaiting}回目 / 理由=${CharmRuntime.connReason}" +
                        " / 次回再試行まで約${(event.delayMs + 999) / 1000}秒")
                val hint = if (consecutiveWaiting >= 4) {
                    "長く続くようなら、メイン画面で再サインインを試してね" +
                        "(SDKトークンは残ってるよ)"
                } else {
                    "画面を点けるか丸画面を開くと、待たずに再接続するよ"
                }
                CharmRuntime.ConnState.DISCONNECTED to
                    "接続が切れてるよ。約${seconds}秒以内に再試行するね。$hint"
            }
        }
        CharmRuntime.setState(state, text)
        updateNotification(text)
    }

    private fun stopLink() {
        connectingWatchdogJob?.cancel()
        watchdogJob?.cancel()
        releaseWakeLock()
        runCatching { callController.hangup("service_stop") }
        CharmRuntime.gadgetService = null
        avatarJob?.cancel()
        gadget?.stop()
        job?.cancel()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        localVoiceListener?.cancel()
        localVoiceListener = null
        CharmRuntime.setLocalActive(false)
        wakeListener.stop()
        unregisterWakeTriggers()
        watchdogJob?.cancel()
        connectingWatchdogJob?.cancel()
        val wasStoppedByUser = stoppedByUser
        stopLink()
        scope.cancel()
        if (!wasStoppedByUser) {
            CharmRuntime.setState(
                CharmRuntime.ConnState.DISCONNECTED,
                "接続サービスが止まったよ。丸画面かメイン画面を開くと再接続するね",
            )
        }
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "まるチャーム接続", NotificationManager.IMPORTANCE_LOW)
        )
        val micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (micGranted) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        // 2.6: microphone型が付いていないと、画面OFF/バックグラウンドで
        // マイクが無音化され Hey Muse が反応しない。型の付与結果を診断に
        // 残し、バックグラウンド起動で型を付けられなかった場合は
        // specialUse だけで常駐を維持する (落とさない)。
        try {
            startForeground(NOTIFICATION_ID, buildNotification(CharmRuntime.status), type)
            CharmRuntime.setWakeFgsDiag(
                if (micGranted) "specialUse+microphone" else "specialUseのみ (マイク未許可)")
        } catch (e: Throwable) {
            CharmRuntime.setWakeFgsDiag(
                "microphone型を付けられなかった (${e.javaClass.simpleName})")
            CharmRuntime.noteWakeEvent(
                "常駐型microphone付与に失敗 (${e.javaClass.simpleName})")
            runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(CharmRuntime.status),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            }
        }
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("まるチャーム")
            .setContentText(
                if (CharmRuntime.wakeListening)
                    "Hey Muse 聞き取り中 / $text" else text)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .build()
    }

    companion object {
        // 5.5: プレビュー中の音声シャッター待ちを画面側から頼むための参照
        @Volatile private var instance: LinkForegroundService? = null

        /**
         * 5.5: プレビュー中の「シャッター」「撮って」「閉じて」を
         * Vosk 経路で1回聞く (合図音なし)。結果は聞き取れた言葉
         * (null=聞き取れず) と Vosk が使えたか。サービスが無い/
         * 通話中は false を返し、呼び出し側は従来経路へ落とす。
         */
        fun startShutterListening(
            callback: (String?, Boolean) -> Unit,
        ): Boolean {
            val service = instance ?: return false
            if (CharmRuntime.inCall) return false
            // 5.8: シャッター待ちは最大90秒、再起動なしの連続1ループで
            // 聞き続ける (9秒ごとの開き直しの隙間で声を落とさない)。
            // 文法・判定もシャッター専用に分離する。
            service.wakeListener.startLocalCommandListening(
                quiet = true, listenMs = 90_000L, shutter = true,
                callback = callback)
            return true
        }

        fun cancelShutterListening() {
            instance?.wakeListener?.cancelLocalCommandListening()
        }

        private const val CHANNEL = "link"
        private const val WAKE_CHANNEL = "hey-muse"
        private const val NOTIFICATION_ID = 4204
        private const val WAKE_NOTIFICATION_ID = 4205
        private const val AVATAR_RESYNC_MS = 10 * 60_000L
        // 再試行間隔の上限 (実質)。core内部の待機がこれを超えたら起こし直す。
        private const val MAX_WAIT_MS = 15_000L
        // 起こし直しの間引き (refreshトークン単回使用の競合を減らす)。
        private const val KICK_THROTTLE_MS = 10_000L
        // 5.4: core の再試行がこの時間以内ならキックで打ち切らない。
        private const val KICK_SKIP_RETRY_WITHIN_MS = 12_000L
        // 5.4: セッション終了/エラー後の自動再起動までの待ち。
        private const val SESSION_RELAUNCH_DELAY_MS = 10_000L
        // CONNECTING がこの時間を超えたら「止まっている」とみなして
        // 画面ON等のキックで起こし直してよい。
        private const val CONNECTING_STALE_MS = 12_000L
        // CONNECTING のまま誰も起こさなくても、この時間で自動で起こし直す。
        private const val CONNECTING_TIMEOUT_MS = 25_000L
        // 前セッション終了待ちの上限。
        private const val PREVIOUS_JOIN_TIMEOUT_MS = 8_000L
        // 未接続時の部分ウェイクアップ上限 (接続できたら即解除)。
        private const val WAKE_LOCK_TIMEOUT_MS = 3 * 60_000L
        const val ACTION_STOP = "jp.maruclaude.charm.STOP"
        const val ACTION_ENSURE = "jp.maruclaude.charm.ENSURE"
        const val ACTION_RESTART = "jp.maruclaude.charm.RESTART"
        const val ACTION_SYNC_AVATAR = "jp.maruclaude.charm.SYNC_AVATAR"
        const val ACTION_TOGGLE_CALL = "jp.maruclaude.charm.TOGGLE_CALL"
        const val ACTION_HANGUP_CALL = "jp.maruclaude.charm.HANGUP_CALL"
        const val ACTION_BARGE_IN = "jp.maruclaude.charm.BARGE_IN"
        const val ACTION_ASK_PHOTO = "jp.maruclaude.charm.ASK_PHOTO"
        const val ACTION_WAKE_REFRESH = "jp.maruclaude.charm.WAKE_REFRESH"
        // Hey Muse 検出の間引き (誤反応で通話を連打しない)。
        private const val WAKE_THROTTLE_MS = 8_000L
        // 検出後、接続が安定するまで通話開始を待つ上限。
        private const val WAKE_CONNECT_WAIT_MS = 20_000L
        // Hey Muse 条件の見直し間隔。
        private const val WAKE_REFRESH_MS = 5_000L
        // ローカル音声コマンドの聞き取り上限 (3.3)。
        private const val LOCAL_LISTEN_TIMEOUT_MS = 7_000L
        // Hey Muse リスナーの AudioRecord 解放を待ってから認識を始める。
        private const val LOCAL_MIC_RELEASE_DELAY_MS = 500L
        const val EXTRA_REASON = "reason"

        fun toggleCall(context: Context) {
            context.startForegroundService(
                Intent(context, LinkForegroundService::class.java).setAction(ACTION_TOGGLE_CALL)
            )
        }

        fun bargeInCall(context: Context) {
            context.startService(
                Intent(context, LinkForegroundService::class.java)
                    .setAction(ACTION_BARGE_IN)
            )
        }

        fun hangupCall(context: Context, reason: String = "user_hangup") {
            context.startService(
                Intent(context, LinkForegroundService::class.java)
                    .setAction(ACTION_HANGUP_CALL).putExtra(EXTRA_REASON, reason)
            )
        }

        fun start(context: Context) {
            context.startForegroundService(
                Intent(context, LinkForegroundService::class.java).setAction(ACTION_ENSURE)
            )
        }

        fun restart(context: Context) {
            context.startForegroundService(
                Intent(context, LinkForegroundService::class.java).setAction(ACTION_RESTART)
            )
        }

        fun syncAvatar(context: Context) {
            context.startForegroundService(
                Intent(context, LinkForegroundService::class.java).setAction(ACTION_SYNC_AVATAR)
            )
        }

        @Volatile private var pendingCaption: String = "これどう思う？"

        fun askPhoto(context: Context, caption: String) {
            pendingCaption = caption.ifBlank { "これどう思う？" }
            CharmRuntime.pendingCaption = pendingCaption
            context.startForegroundService(
                Intent(context, LinkForegroundService::class.java).setAction(ACTION_ASK_PHOTO)
            )
        }

        fun refreshWake(context: Context) {
            context.startForegroundService(
                Intent(context, LinkForegroundService::class.java)
                    .setAction(ACTION_WAKE_REFRESH)
            )
        }


        fun stop(context: Context) {
            context.startService(
                Intent(context, LinkForegroundService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
