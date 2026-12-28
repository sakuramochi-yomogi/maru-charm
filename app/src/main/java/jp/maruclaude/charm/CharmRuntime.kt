package jp.maruclaude.charm

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import jp.nuits.muse.video.AndroidH264SurfaceDecoder
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.AvatarSync
import jp.nuits.muse.protocol.DeviceDescription
import jp.nuits.muse.protocol.GadgetService
import jp.nuits.muse.protocol.GadgetStateStore
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** アプリ全体で共有する状態。トークン類・会話内容はログに出さない。 */
object CharmRuntime {
    enum class ConnState { UNPAIRED, CONNECTING, CONNECTED, DISCONNECTED, ERROR, STOPPED }
    enum class CallPhase { IDLE, CONNECTING, LISTENING, THINKING, SPEAKING }

    @Volatile var callPhase: CallPhase = CallPhase.IDLE; private set
    @Volatile var callStatus: String = ""; private set
    @Volatile var transcript: String = ""; private set
    /** 通話で認識された自分の発話 (購読イベントから。画面表示のみ)。 */
    @Volatile var userTranscript: String = ""; private set
    /** 字幕購読の診断 (状態・件数のみ。本文は含めない)。 */
    @Volatile var subtitleDiag: String = "まだ購読してないよ"; private set
    @Volatile var hangupSeconds: Int = 0; private set
    val inCall: Boolean get() = callPhase != CallPhase.IDLE

    fun setCall(phase: CallPhase, status: String) {
        callPhase = phase; callStatus = status
        if (phase == CallPhase.IDLE) hangupSeconds = 0
        notifyListeners()
    }
    fun setCallPhase(phase: CallPhase) { if (inCall) { callPhase = phase; notifyListeners() } }
    fun setTranscript(value: String) { transcript = value; notifyListeners() }
    fun setUserTranscript(value: String) { userTranscript = value; notifyListeners() }
    fun setSubtitleDiag(value: String) { subtitleDiag = value; notifyListeners() }
    fun setHangupSeconds(value: Int) { if (hangupSeconds != value) { hangupSeconds = value; notifyListeners() } }

    // --- Phase 3 動画通話 ---
    /** 動画通話モード。デフォルトは音声 (実機確認済みの方を安全側にする。echo-museも同じ)。 */
    fun videoModeEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_VIDEO_MODE, false)

    fun setVideoMode(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_VIDEO_MODE, enabled).apply()
        notifyListeners()
    }

    /**
     * ライブ映像の表示倍率 (0=小, 1=中, 2=大)。デフォルトは中。
     * 0.7の中央クロップ (倍率1.0) はアップになって端が切れたため
     * (実機確認)、中は0.85で全体が収まる寄りにする。
     * 小=0.75 (もっと収まる)、大=1.0 (0.7と同じ中央クロップ)。
     */
    fun liveZoomLevel(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_LIVE_ZOOM, 1).coerceIn(0, 2)

    fun setLiveZoomLevel(context: Context, level: Int) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LIVE_ZOOM, level.coerceIn(0, 2)).apply()
        notifyListeners()
    }

    fun liveZoomFactor(context: Context): Float =
        when (liveZoomLevel(context)) { 0 -> 0.75f; 2 -> 1.0f; else -> 0.85f }

    fun liveZoomLabel(context: Context): String =
        when (liveZoomLevel(context)) { 0 -> "小"; 2 -> "大"; else -> "中" }

    /**
     * 通話の半二重/全二重。デフォルトは半二重 (halfDuplex=true、実機確認済み)。
     * 全二重にすると相手の声を遮って自然に割り込めるが、エコーが回る
     * 可能性があるため設定で試せる形にする (Gemini監査の提案)。
     */
    fun halfDuplexEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_HALF_DUPLEX, true)

    /** 写真返信の読み上げ。デフォルトON (無音で文字だけだと気づきにくいため)。 */
    fun photoReplyTtsEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_PHOTO_TTS, true)

    fun setPhotoReplyTts(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PHOTO_TTS, enabled).apply()
        notifyListeners()
    }

    fun setHalfDuplex(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HALF_DUPLEX, enabled).apply()
        notifyListeners()
    }

    // --- カメラで見せながら質問 (1.0) ---
    /** 撮影直後の画像 (送信待ち)。送信以外に保存・ログしない。 */
    @Volatile var pendingPhoto: ByteArray? = null
    @Volatile var photoStatus: String = ""; private set
    @Volatile var photoReply: String = ""; private set
    @Volatile var photoBusy: Boolean = false; private set
    /** 送信に失敗して再試行できる状態か (写真は保持したまま)。 */
    @Volatile var photoFailed: Boolean = false; private set
    /** 再試行用に保持する質問文 (画面表示のみ。診断・ログには出さない)。 */
    @Volatile var pendingCaption: String = ""
    /** 写真送信の診断 (段階・例外種別・HTTP状態・送信状態。本文は含めない)。 */
    @Volatile var photoDiag: String = "まだ送ってないよ"; private set
    /** 音声認識で聞き取れた言葉 (カメラ質問用。画面表示のみ)。 */
    @Volatile var heardText: String = ""; private set

    fun setPhoto(status: String, reply: String = photoReply, busy: Boolean = photoBusy,
                 failed: Boolean = photoFailed) {
        photoStatus = status; photoReply = reply; photoBusy = busy; photoFailed = failed
        notifyListeners()
    }

    fun setPhotoDiag(value: String) { photoDiag = value; notifyListeners() }
    fun setHeardText(value: String) { heardText = value; notifyListeners() }

    fun clearPhoto() {
        pendingPhoto = null; pendingCaption = ""; photoStatus = ""; photoReply = ""
        photoBusy = false; photoFailed = false; heardText = ""
        notifyListeners()
    }

    // --- 通話中のマイク音量 (自分の声が伝わっているか分かる表示用) ---
    @Volatile var micLevel: Float = 0f; private set
    @Volatile var micActive: Boolean = false; private set

    fun setMicLevel(rms: Int) {
        // RMS (0..32767) を対数で 0..1 に。しきい値超えで「声が届いてる」
        val level = if (rms <= 0) 0f else
            (kotlin.math.ln(1.0 + rms) / kotlin.math.ln(1.0 + 8000.0)).toFloat().coerceIn(0f, 1f)
        val active = rms >= 250
        if (kotlin.math.abs(level - micLevel) > 0.04f || active != micActive) {
            micLevel = level; micActive = active
            notifyListeners()
        }
    }

    fun clearMicLevel() {
        if (micLevel != 0f || micActive) { micLevel = 0f; micActive = false; notifyListeners() }
    }

    /**
     * カメラ質問用の専用チャットID (noBackupに保存、初回生成)。
     * スレッドIDは純粋なUUID形式でなければならない (echo-muse の ChatTargets も
     * UUID として検証する)。1.3までは "maru-charm-<uuid>" という接頭辞付きで
     * 生成していたため、購読 (/chat/subscribe) が404以外で拒否され、
     * 写真送信が NOT_SENT / REFUSED になっていた (1.4で修正)。
     * 旧形式のIDではチャットが作られていないので、新しいUUIDに作り直してよい。
     */
    fun chatSessionId(context: Context): String {
        val file = File(context.noBackupFilesDir, "chat-session-id.txt")
        val existing = runCatching { file.readText().trim() }.getOrNull()
        if (!existing.isNullOrBlank() &&
            runCatching { java.util.UUID.fromString(existing).toString() == existing }
                .getOrDefault(false)
        ) return existing
        val created = java.util.UUID.randomUUID().toString()
        runCatching { file.writeText(created) }
        return created
    }

    // --- スマホのライト (2.3 torch.*) ---
    /** ライトが点いているか (不明な間はnull)。実際の状態はTorchCallbackで追う。 */
    @Volatile var torchOn: Boolean? = null; private set
    /** ライト状態の平易な文言 (画面表示・診断用)。 */
    @Volatile var torchStatus: String = "ライト: まだ確認してないよ"; private set

    fun setTorch(on: Boolean?, status: String) {
        torchOn = on; torchStatus = status
        notifyListeners()
    }

    // --- Hey Muse ウェイクワード (2.4 試作) ---
    /** デフォルトOFF。ONの間だけマイクで "Hey Muse" を聞き取る。 */
    fun wakeEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_WAKE_ENABLED, false)

    fun setWakeEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_WAKE_ENABLED, enabled).apply()
        notifyListeners()
    }

    /** 感度 0=低 / 1=標準 / 2=高。デフォルトは標準 (公式モデルの既定)。 */
    fun wakeSensitivity(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_WAKE_SENSITIVITY, 1).coerceIn(0, 2)

    fun setWakeSensitivity(context: Context, level: Int) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_WAKE_SENSITIVITY, level.coerceIn(0, 2)).apply()
        notifyListeners()
    }

    fun wakeSensitivityLabel(context: Context): String =
        when (wakeSensitivity(context)) { 0 -> "低"; 2 -> "高"; else -> "標準" }

    /** 充電中だけ聞き取るか。デフォルトは充電中のみ (電池配慮)。 */
    fun wakeChargingOnly(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_WAKE_CHARGING_ONLY, true)

    fun setWakeChargingOnly(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_WAKE_CHARGING_ONLY, enabled).apply()
        notifyListeners()
    }

    /** いま実際に聞き取り中か (画面・通知の表示用)。 */
    @Volatile var wakeListening: Boolean = false; private set
    /** Hey Muse の平易な状態文言 (画面表示・診断用)。 */
    @Volatile var wakeStatus: String = "Hey Muse: OFFだよ"; private set
    /** 検出スコアの直近値とピーク (診断用。本文は含めない)。 */
    @Volatile var wakeLastScore: Float = 0f; private set
    @Volatile var wakePeakScore: Float = 0f; private set
    /** 検出回数と直近の検出時刻 (診断用)。 */
    @Volatile var wakeDetectCount: Int = 0; private set
    @Volatile var wakeLastDetectAtMs: Long = 0; private set

    fun setWakeListening(value: Boolean) {
        if (wakeListening != value) {
            wakeListening = value
            noteWakeEvent(if (value) "聞き取り開始" else "聞き取り停止")
            notifyListeners()
        }
    }

    fun setWakeStatus(value: String) {
        if (wakeStatus != value) {
            wakeStatus = value
            noteWakeEvent(value.removePrefix("Hey Muse: ").take(60))
            notifyListeners()
        }
    }

    // --- 2.6: 閉じたまま聞き取れない問題の切り分け用診断 ---
    /** 聞き取り状態の遷移履歴 (時刻つき。本文・音声は含めない)。 */
    private val wakeHistory = ArrayDeque<String>()
    /** 常駐サービスのフォアグラウンド型 (microphone が付いているか)。 */
    @Volatile var wakeFgsDiag: String = "まだ起動してないよ"; private set
    /** Hey Muse 用ウェイクアップ (CPU起床維持) が保持されているか。 */
    @Volatile var wakeLockHeld: Boolean = false; private set
    /** システムにマイクを無音化されているか (null=不明)。 */
    @Volatile var wakeMicSilenced: Boolean? = null; private set
    /** AudioRecord の読み取り統計 (フレーム数・無音・エラー)。 */
    @Volatile var wakeAudioDiag: String = "まだ開いてないよ"; private set

    fun noteWakeEvent(event: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.JAPAN)
            .format(java.util.Date())
        synchronized(wakeHistory) {
            val entry = "$time $event"
            if (wakeHistory.lastOrNull()?.substringAfter(' ') == event) return
            wakeHistory.addLast(entry)
            while (wakeHistory.size > 12) wakeHistory.removeFirst()
        }
    }

    fun setWakeFgsDiag(value: String) { wakeFgsDiag = value }
    fun setWakeLockHeld(value: Boolean) { wakeLockHeld = value }
    fun setWakeMicSilenced(value: Boolean?) { wakeMicSilenced = value }
    fun setWakeAudioDiag(value: String) { wakeAudioDiag = value }

    /**
     * 端末環境の診断 (画面ON/OFF・ロック・充電・電池最適化・省電力)。
     * 「開いてると反応して閉じてると反応しない」の切り分け用。
     */
    fun wakeEnvDiag(context: Context): String {
        val app = context.applicationContext
        val pm = app.getSystemService(PowerManager::class.java)
        val km = app.getSystemService(KeyguardManager::class.java)
        val battery = app.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val chargeStatus = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = chargeStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
            chargeStatus == BatteryManager.BATTERY_STATUS_FULL
        val level = battery?.let {
            val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (l >= 0 && scale > 0) l * 100 / scale else -1
        } ?: -1
        val ignoring = pm?.isIgnoringBatteryOptimizations(app.packageName)
        return "画面=${if (pm?.isInteractive == true) "ON" else "OFF"}" +
            " / ロック=${km?.isKeyguardLocked}" +
            " / 充電=$charging (電池$level%)" +
            " / 電池最適化除外=$ignoring" +
            " / 省電力モード=${pm?.isPowerSaveMode}" +
            " / 常駐型=$wakeFgsDiag" +
            " / CPU起床維持=$wakeLockHeld" +
            " / マイク無音化=$wakeMicSilenced"
    }

    fun setWakeScores(last: Float, peak: Float) {
        wakeLastScore = last; wakePeakScore = peak
    }

    fun noteWakeDetected() {
        wakeDetectCount++
        wakeLastDetectAtMs = System.currentTimeMillis()
        notifyListeners()
    }

    /** Hey Muse の診断文字列 (状態・検出回数・スコア。本文は含めない)。 */
    fun wakeDiag(context: Context): String {
        val last = if (wakeLastDetectAtMs == 0L) "まだないよ"
            else "${(System.currentTimeMillis() - wakeLastDetectAtMs) / 1000}秒前"
        return "設定=${if (wakeEnabled(context)) "ON" else "OFF"}" +
            " / 聞き取り中=$wakeListening" +
            " / 感度=${wakeSensitivityLabel(context)}" +
            " / ${if (wakeChargingOnly(context)) "充電中のみ" else "常時"}" +
            " / 検出=${wakeDetectCount}回 (直近: $last)" +
            " / スコア 直近=${"%.2f".format(wakeLastScore)}" +
            " ピーク=${"%.2f".format(wakePeakScore)}" +
            " / $wakeStatus" +
            "\nHey Muse環境: ${wakeEnvDiag(context)}" +
            "\nHey Muse音声: $wakeAudioDiag" +
            "\nHey Muse遷移: " +
            synchronized(wakeHistory) {
                if (wakeHistory.isEmpty()) "まだないよ"
                else wakeHistory.joinToString(" → ")
            }
    }

    // --- Muse側からのお知らせ (1.1 display.card) ---
    /** display.cardで届いた短いお知らせ。丸画面の下部カードに表示する。 */
    @Volatile var noticeText: String = ""; private set
    @Volatile var noticeAtMs: Long = 0; private set

    fun setNotice(text: String) {
        noticeText = text.trim().take(200)
        noticeAtMs = if (noticeText.isEmpty()) 0 else System.currentTimeMillis()
        notifyListeners()
    }

    fun clearNotice() {
        if (noticeText.isEmpty()) return
        noticeText = ""; noticeAtMs = 0
        notifyListeners()
    }

    @Volatile var liveVideoActive: Boolean = false; private set
    @Volatile var liveVideoWidth: Int = 0; private set
    @Volatile var liveVideoHeight: Int = 0; private set
    @Volatile var onVideoSurfaceAttached: (() -> Unit)? = null

    /** H.264デコーダ。丸画面のTextureView Surfaceへ直接描く。 */
    val h264Decoder: AndroidH264SurfaceDecoder by lazy {
        AndroidH264SurfaceDecoder(
            onFirstFrameRendered = { w, h ->
                if (inCall) {
                    liveVideoActive = true; liveVideoWidth = w; liveVideoHeight = h
                    notifyListeners()
                }
            },
            onVideoSizeChanged = { w, h ->
                if (inCall && (liveVideoWidth != w || liveVideoHeight != h)) {
                    liveVideoWidth = w; liveVideoHeight = h; notifyListeners()
                }
            },
        )
    }

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
        if (surface != null) onVideoSurfaceAttached?.invoke()
    }

    fun resetLiveVideo() {
        liveVideoActive = false; liveVideoWidth = 0; liveVideoHeight = 0
        h264Decoder.resetSession()
        notifyListeners()
    }

    @Volatile var connState: ConnState = ConnState.DISCONNECTED; private set
    @Volatile var status: String = "未接続"; private set
    @Volatile var avatarStatus: String = "アバター未同期"; private set
    @Volatile var avatarAssets: AvatarAssets = AvatarAssets(); private set
    @Volatile var gadgetService: GadgetService? = null
    /** 直近の再接続キックの理由 (診断用。本文・トークンは含めない)。 */
    @Volatile var reconnectInfo: String = "まだないよ"; private set
    // 2.1: 接続状態の遷移と経過時間 (診断用。本文・トークンは含めない)。
    // 状態が変わった時刻だけを記録し、同じ状態内の文言更新では
    // 経過時間をリセットしない (CONNECTINGで止まっているか分かるように)。
    @Volatile private var connStateSinceElapsedMs: Long = SystemClock.elapsedRealtime()
    private val connHistory = ArrayDeque<String>()

    /** 現在の接続状態が何秒続いているか。 */
    fun connStateAgeMs(): Long =
        (SystemClock.elapsedRealtime() - connStateSinceElapsedMs).coerceAtLeast(0)

    /** 接続遷移の診断文字列 (直近の遷移と各状態の滞在秒数)。 */
    fun connDiag(): String {
        val history = synchronized(connHistory) { connHistory.toList() }
        val current = "$connState ${connStateAgeMs() / 1000}秒"
        return if (history.isEmpty()) current
            else history.joinToString(" → ") + " → " + current
    }

    fun setReconnectInfo(value: String) { reconnectInfo = value }

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) { listeners.add(listener); listener() }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
    private fun notifyListeners() { listeners.forEach { runCatching { it() } } }

    fun setState(state: ConnState, value: String) {
        if (state != connState) {
            val stayedSec = connStateAgeMs() / 1000
            synchronized(connHistory) {
                connHistory.addLast("$connState ${stayedSec}秒")
                while (connHistory.size > 8) connHistory.removeFirst()
            }
            connStateSinceElapsedMs = SystemClock.elapsedRealtime()
        }
        connState = state; status = value; notifyListeners()
    }

    fun setAvatarStatus(value: String) { avatarStatus = value; notifyListeners() }

    fun setAvatarAssets(assets: AvatarAssets) {
        avatarAssets = assets
        avatarStatus = if (assets.hasAnyMedia) {
            val kinds = listOfNotNull(
                assets.stillFile?.let { "静止画" },
                assets.idleClip?.let { "待機動画" },
                assets.wakingClip?.let { "起床動画" },
                assets.workingClip?.let { "作業動画" },
            ).joinToString("・")
            "アバター同期済み ($kinds)"
        } else {
            "アバター未同期"
        }
        notifyListeners()
    }

    fun store(context: Context): GadgetStateStore =
        GadgetStateStore(File(context.noBackupFilesDir, "muse"))

    fun storeDir(context: Context): File = File(context.noBackupFilesDir, "muse")

    fun deviceDescription(store: GadgetStateStore): DeviceDescription {
        val identity = store.loadOrCreateIdentity()
        return DeviceDescription(
            nodeId = identity.nodeId,
            displayName = "まるチャーム",
            version = "2.6",
            modelId = "libero-flip-maru-charm",
            modelName = "Libero Flip Maru Charm",
            guide = "Libero Flip の丸いサブディスプレイ (466x466) で動く試作ガジェットです。" +
                "公式アバター同期による自分のアバター表示、丸画面タップでのリアルタイム音声/動画通話、カメラで見せながら質問を行います。" +
                "調べ物や作業が終わったら display.card で丸画面に短いお知らせを出してください (空文字で消去)。" +
                "音楽は media.play / media.pause / media.next / media.previous / media.now_playing で操作できます" +
                " (再生中のプレイヤーがあるときだけ。プレイヤーの起動はできません)。" +
                "スマホのライト (背面フラッシュ) は torch.on で点灯、torch.off で消灯、" +
                "torch.status で状態確認ができます。「ライト付けて」「懐中電灯を消して」のような" +
                "頼まれ方をしたら、このコマンドを使ってください。カメラ使用中は失敗することがあります。",
        )
    }

    /** キャッシュ済みアバターを読み込む(接続前でも表示できるように)。 */
    fun loadCachedAvatar(context: Context) {
        val store = store(context)
        val ownerKey = runCatching { store.loadPairing()?.pairingId }.getOrNull().orEmpty()
        if (ownerKey.isBlank()) return
        val (_, cached) = AvatarSync.reconcileAndLoadCache(storeDir(context)) { ownerKey }
        if (cached.hasAnyMedia) setAvatarAssets(cached)
    }

    @Volatile private var lastEnsureAtMs: Long = 0

    fun ensureConnected(context: Context, force: Boolean = false): Boolean {
        val app = context.applicationContext
        // 画面ライフサイクルからの連打で常駐サービスを起こし直さない
        // (refreshトークン単回使用のため、接続の出入り自体を減らす)。
        val now = System.currentTimeMillis()
        if (!force && now - lastEnsureAtMs < 3_000) return true
        lastEnsureAtMs = now
        if (runCatching { store(app).loadPairing() }.getOrNull() == null) {
            setState(ConnState.UNPAIRED, "未登録: メイン画面でサインインしてね")
            return false
        }
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (force) {
            prefs.edit().putBoolean(KEY_USER_STOPPED, false).apply()
        } else if (prefs.getBoolean(KEY_USER_STOPPED, false)) {
            setState(ConnState.STOPPED, "接続を止めてるよ。メイン画面の「接続する」で再開できるよ")
            return false
        }
        return try {
            LinkForegroundService.start(app)
            true
        } catch (e: Exception) {
            setState(
                ConnState.ERROR,
                "接続サービスを起こせなかったよ (${e.javaClass.simpleName})。" +
                    "本体を開いてメイン画面の「接続する」を押してね",
            )
            false
        }
    }

    fun markUserStopped(context: Context, stopped: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_USER_STOPPED, stopped).apply()
    }

    fun saveDiagnostics(context: Context, text: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DIAGNOSTICS, text).apply()
    }

    fun loadDiagnostics(context: Context): String =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DIAGNOSTICS, null)
            ?: "丸画面の診断はまだないよ。先に丸画面を開いてね"

    private const val PREFS = "maru-charm"
    private const val KEY_DIAGNOSTICS = "round_diagnostics"
    private const val KEY_USER_STOPPED = "user_stopped_connection"
    private const val KEY_VIDEO_MODE = "video_call_mode"
    private const val KEY_LIVE_ZOOM = "live_video_zoom_level"
    private const val KEY_HALF_DUPLEX = "call_half_duplex"
    private const val KEY_PHOTO_TTS = "photo_reply_tts"
    private const val KEY_WAKE_ENABLED = "wake_word_enabled"
    private const val KEY_WAKE_SENSITIVITY = "wake_word_sensitivity"
    private const val KEY_WAKE_CHARGING_ONLY = "wake_word_charging_only"
}
