package jp.maruclaude.charm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.Manifest
import android.os.IBinder
import android.os.PowerManager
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
    private var watchdogJob: Job? = null
    // 2.1: CONNECTING のまま止まった場合の見張りと、閉じたまま
    // (スリープ/Doze) でも再接続が進むための部分ウェイクアップ。
    private var connectingWatchdogJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        registerWakeTriggers()
    }

    /** 画面ON・ロック解除・ネットワーク復帰で、待機中なら即再接続する。 */
    private fun registerWakeTriggers() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON ->
                        kickReconnect("画面が点いたので")
                    Intent.ACTION_USER_PRESENT ->
                        kickReconnect("ロックが解けたので")
                    Intent.ACTION_SCREEN_OFF ->
                        // 本体を閉じた直後にも、切れていれば復帰を試みる
                        kickReconnect("画面が消えたので")
                }
            }
        }
        runCatching {
            registerReceiver(receiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_OFF)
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
                device = CharmRuntime.deviceDescription(store),
                commands = { CharmCommands.create(this@LinkForegroundService) },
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
                        "接続が終わったよ。メイン画面の「再接続」を押すか、" +
                            "長く続くようなら再サインインを試してね(SDKトークンは残ってるよ)",
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!stoppedByUser && isActive && generation == sessionGeneration) {
                    CharmRuntime.setState(
                        CharmRuntime.ConnState.ERROR,
                        "接続でエラーが出たよ (${e.javaClass.simpleName})。メイン画面の「再接続」を試してね",
                    )
                }
            } finally {
                if (gadget === service) {
                    gadget = null
                    if (CharmRuntime.gadgetService === service) CharmRuntime.gadgetService = null
                }
            }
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
                    delay(AVATAR_RESYNC_MS)
                } else {
                    delay(3_000)
                }
            }
        }
    }

    private fun onServiceEvent(event: ServiceEvent) {
        val (state, text) = when (event) {
            is ServiceEvent.Unpaired ->
                CharmRuntime.ConnState.UNPAIRED to
                    "未登録: サインインが必要だよ。メイン画面でコードを送って登録してね"
            is ServiceEvent.SdkTokenChanged ->
                CharmRuntime.ConnState.ERROR to
                    "SDKトークンが変わったよ。メイン画面で再サインインしてね"
            is ServiceEvent.TokenRefused ->
                CharmRuntime.ConnState.ERROR to
                    "登録が拒否されたよ。SDKトークンは残ってるから、メイン画面で再サインインしてね"
            is ServiceEvent.Connecting -> {
                acquireWakeLock()
                CharmRuntime.ConnState.CONNECTING to "接続中…"
            }
            is ServiceEvent.Registered -> {
                consecutiveWaiting = 0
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
                CharmRuntime.ConnState.DISCONNECTED to "切断されたよ。再接続を試みてるね"
            }
            is ServiceEvent.CommandsOmitted ->
                CharmRuntime.connState to "一部のコマンドが省略されたよ"
            is ServiceEvent.Waiting -> {
                acquireWakeLock()
                consecutiveWaiting++
                waitingGeneration++
                scheduleWaitingWatchdog(event.delayMs)
                val seconds = (minOf(event.delayMs, MAX_WAIT_MS) + 999) / 1000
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
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        startForeground(NOTIFICATION_ID, buildNotification(CharmRuntime.status), type)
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
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "link"
        private const val NOTIFICATION_ID = 4204
        private const val AVATAR_RESYNC_MS = 10 * 60_000L
        // 再試行間隔の上限 (実質)。core内部の待機がこれを超えたら起こし直す。
        private const val MAX_WAIT_MS = 15_000L
        // 起こし直しの間引き (refreshトークン単回使用の競合を減らす)。
        private const val KICK_THROTTLE_MS = 10_000L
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

        fun stop(context: Context) {
            context.startService(
                Intent(context, LinkForegroundService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
