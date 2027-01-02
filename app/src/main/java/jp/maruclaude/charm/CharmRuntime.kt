package jp.maruclaude.charm

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioManager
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
import org.json.JSONObject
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

    /**
     * 実際のアプリ版 (versionName)。表示・診断・登録情報は固定文字列に
     * せず必ずここから取る (6.7。固定文字列の更新漏れで診断が古い版を
     * 表示し続けたため)。
     */
    fun appVersion(context: Context): String = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "不明"

    /** 通話の音の優先権 (AudioFocus) の状態 (診断用、要点のみ)。 */
    @Volatile var callAudioFocusDiag: String = "未宣言"; private set
    fun setCallAudioFocusDiag(value: String) { callAudioFocusDiag = value }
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
     * ライブ映像・アバター動画の表示倍率。デフォルトは中。
     * 0=小0.75 / 1=中0.85 / 2=大1.0 (0.7と同じ中央クロップ) /
     * 3=全体0.60 (4.7追加。全体像が丸の中に余裕をもって収まる引き)。
     * 既存ユーザーの保存値の意味を変えないため、全体は末尾の3に足した
     * (切り替え順は 全体→小→中→大)。
     */
    fun liveZoomLevel(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_LIVE_ZOOM, 1).coerceIn(0, 3)

    fun setLiveZoomLevel(context: Context, level: Int) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LIVE_ZOOM, level.coerceIn(0, 3)).apply()
        notifyListeners()
    }

    fun liveZoomFactor(context: Context): Float =
        when (liveZoomLevel(context)) {
            3 -> 0.60f; 0 -> 0.75f; 2 -> 1.0f; else -> 0.85f
        }

    fun liveZoomLabel(context: Context): String =
        when (liveZoomLevel(context)) {
            3 -> "全体"; 0 -> "小"; 2 -> "大"; else -> "中"
        }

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
    /** 6.1: チャット選択。基本は「いつものチャット」(従来の専用ID)。
     *  L字の一覧から名前付きサブチャット枠を選ぶと、通話・写真質問・
     *  字幕購読の宛先がその枠のUUIDへ切り替わる。枠は端末内に保存。 */
    fun chatChoices(context: Context): List<Pair<String, String>> {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val slots = prefs.getString(KEY_CHAT_SLOTS, "").orEmpty()
            .lines().mapNotNull { line ->
                val parts = line.split("\t")
                if (parts.size == 2 && parts[0].isNotBlank()) parts[0] to parts[1]
                else null
            }
        return listOf("いつものチャット" to defaultChatSessionId(context)) + slots
    }

    fun activeChatLabel(context: Context): String {
        val id = chatSessionId(context)
        return chatChoices(context).firstOrNull { it.second == id }?.first
            ?: "いつものチャット"
    }

    fun selectChat(context: Context, id: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_CHAT_ACTIVE, id).commit()
        notifyListeners()
    }

    fun createSubChat(context: Context): String {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = chatChoices(context)
        val label = "サブチャット${existing.size}"
        val id = java.util.UUID.randomUUID().toString()
        val slots = existing.drop(1) + (label to id)
        prefs.edit()
            .putString(KEY_CHAT_SLOTS,
                slots.joinToString("\n") { "${it.first}\t${it.second}" })
            .putString(KEY_CHAT_ACTIVE, id)
            .commit()
        notifyListeners()
        return label
    }

    /** 6.3: 既存サブチャットをID指定で追加する。
     *  調査結果: core v0.4.0 の ChatKt には /chat/stream・/chat/history・
     *  /chat/subscribe・openSideChat しか無く、一覧取得の口が無い。
     *  公式SDK (ESP32) の Settings > Chat もメイン/最後のサブ/新規のみで
     *  一覧は無い。よって一覧表示はできず、IDが分かっている場合の
     *  手入力追加が代替案。UUIDでなければ null。 */
    fun addExistingChat(context: Context, rawId: String): String? {
        val id = runCatching {
            java.util.UUID.fromString(rawId.trim()).toString()
        }.getOrNull() ?: return null
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = chatChoices(context)
        existing.firstOrNull { it.second == id }?.let {
            selectChat(context, id)
            return it.first
        }
        val label = "既存チャット${existing.size}"
        val slots = existing.drop(1) + (label to id)
        prefs.edit()
            .putString(KEY_CHAT_SLOTS,
                slots.joinToString("\n") { "${it.first}\t${it.second}" })
            .putString(KEY_CHAT_ACTIVE, id)
            .commit()
        notifyListeners()
        return label
    }

    fun chatSessionId(context: Context): String {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val active = prefs.getString(KEY_CHAT_ACTIVE, null)
        if (!active.isNullOrBlank() &&
            chatChoices(context).any { it.second == active }) return active
        return defaultChatSessionId(context)
    }

    private fun defaultChatSessionId(context: Context): String {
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

    // --- L字オセロ (6.0 game.state) ---
    /** 盤面の詳細 (石配置・石数・直近手・合法手)。Muse側が
     *  game.state コマンドで読んで盤面を理解できるようにする。 */
    @Volatile var othelloState: String = "オセロはまだ始まってないよ"; private set
    @Volatile var othelloPlaying: Boolean = false; private set
    /** 6.1: 直近手・石数・手番の短い要約 (字幕/ステータス表示用)。 */
    @Volatile var othelloSummary: String = ""; private set
    @Volatile var othelloUpdatedAtMs: Long = 0L; private set

    fun setOthelloState(state: String, playing: Boolean, summary: String = "") {
        othelloState = state
        othelloPlaying = playing
        if (summary.isNotBlank()) othelloSummary = summary
        othelloUpdatedAtMs = System.currentTimeMillis()
        notifyListeners()
    }

    // --- ウェイクワード (2.4 Hey Muse 試作、5.2 日本語方式を追加) ---
    /**
     * ウェイクワード方式 0=日本語 (Vosk、「ねえミューズ」等) /
     * 1=公式 (Hey Muse)。デフォルトは日本語 (5.2)。公式モデルは
     * 英語発音向けで日本語だと反応が不安定だったため。
     */
    fun wakeMethod(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_WAKE_METHOD, 0).coerceIn(0, 1)

    fun setWakeMethod(context: Context, method: Int) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_WAKE_METHOD, method.coerceIn(0, 1)).apply()
        notifyListeners()
    }

    fun wakeMethodLabel(context: Context): String =
        if (wakeMethod(context) == 1) "公式(Hey Muse)" else "日本語(Vosk)"

    /** デフォルトOFF。ONの間だけマイクで呼びかけを聞き取る。 */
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

    /** 感度ごとの検出境目 (直近5回平均に対する cutoff)。5.0で高は0.10
     *  (平均0.08超えが続いた場合も拾う持続条件あり。低・標準は従来どおり)。 */
    fun wakeCutoff(context: Context): Float =
        when (wakeSensitivity(context)) { 0 -> 0.26f; 2 -> 0.10f; else -> 0.22f }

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
    /** 直近5回平均スコア (5.0)。境目と比較されるのはこちら。 */
    @Volatile var wakeMeanScore: Float = 0f; private set
    /** 検出回数と直近の検出時刻 (診断用)。 */
    /** マイク入力ピーク直近10秒・最大 (0..32767) と増幅倍率・音源 (4.9)。 */
    @Volatile var wakeInputPeak: Int = 0; private set
    @Volatile var wakeInputPeakMax: Int = 0; private set
    @Volatile var wakeGain: Float = 1f; private set
    @Volatile var wakeSourceName: String = "未定"; private set
    @Volatile var wakeDetectCount: Int = 0; private set
    @Volatile var wakeLastDetectAtMs: Long = 0; private set
    /** 日本語方式 (Vosk) の直近の認識結果 (テスト表示用。呼びかけ語のみ)。 */
    @Volatile var wakeLastHeard: String = ""; private set

    fun setWakeHeard(value: String) {
        if (wakeLastHeard != value) {
            wakeLastHeard = value
            notifyListeners()
        }
    }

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
            noteWakeEvent(
                value.removePrefix("Hey Muse: ")
                    .removePrefix("日本語ウェイク: ").take(60))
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
            " / マイク無音化=$wakeMicSilenced" +
            // 5.6: 未許可だと閉じた消灯・ロック状態から丸画面
            // (カメラ含む) が前面に出られないため診断にも出す
            " / フルスクリーン通知=${if (canUseFullScreenIntent(context)) "許可" else "未許可"}"
    }

    /**
     * 5.6: フルスクリーン通知の許可状態 (Android 14+ は要許可)。
     * 未許可だと閉じた消灯・ロック状態からの丸画面起動が
     * 前面に出ず、音声カメラ依頼も受け取れない。
     */
    fun canUseFullScreenIntent(context: Context): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 34) return true
        val nm = context.applicationContext
            .getSystemService(NotificationManager::class.java)
        return nm?.canUseFullScreenIntent() == true
    }

    fun setWakeScores(last: Float, peak: Float, mean: Float = 0f) {
        wakeLastScore = last; wakePeakScore = peak; wakeMeanScore = mean
        // 4.8: メイン画面のテスト表示を約1秒ごとに更新するため通知する
        notifyListeners()
    }

    fun setWakeInputDiag(peak: Int, gain: Float, peakMax: Int, source: String) {
        wakeInputPeak = peak; wakeGain = gain
        wakeInputPeakMax = peakMax; wakeSourceName = source
    }

    /** マイク音源 0=自動(MIC優先、5.0) / 1=MIC固定 / 2=VOICE_RECOGNITION固定。 */
    fun wakeMicSource(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_WAKE_MIC_SOURCE, 0).coerceIn(0, 2)

    fun setWakeMicSource(context: Context, value: Int) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_WAKE_MIC_SOURCE, value.coerceIn(0, 2)).apply()
        notifyListeners()
    }

    fun wakeMicSourceLabel(context: Context): String =
        when (wakeMicSource(context)) {
            1 -> "MIC固定"; 2 -> "音声認識用固定"; else -> "自動(MIC優先)"
        }

    fun noteWakeDetected() {
        wakeDetectCount++
        wakeLastDetectAtMs = System.currentTimeMillis()
        notifyListeners()
    }

    /**
     * Hey Muse の診断文字列 (状態・検出回数・スコア。本文は含めない)。
     * 3.7: 通常は要点だけ (環境1行+直近遷移5件、音声詳細なし)。
     * detailed=true で音声詳細も出す。遷移はどちらも直近5件まで
     * (古い遷移は切る)。
     */
    fun wakeDiag(context: Context, detailed: Boolean = false): String {
        val last = if (wakeLastDetectAtMs == 0L) "まだないよ"
            else "${(System.currentTimeMillis() - wakeLastDetectAtMs) / 1000}秒前"
        return "設定=${if (wakeEnabled(context)) "ON" else "OFF"}" +
            " / 方式=${wakeMethodLabel(context)}" +
            " / 聞き取り中=$wakeListening" +
            " / 感度=${wakeSensitivityLabel(context)}" +
            " / ${if (wakeChargingOnly(context)) "充電中のみ" else "常時"}" +
            " / 検出=${wakeDetectCount}回 (直近: $last)" +
            " / スコア 直近=${"%.2f".format(wakeLastScore)}" +
            " ピーク=${"%.2f".format(wakePeakScore)}" +
            " 平均5回=${"%.2f".format(wakeMeanScore)}" +
            " 境目=${"%.2f".format(wakeCutoff(context))}" +
            " / 音源=$wakeSourceName 入力ピーク直近10秒=$wakeInputPeak" +
            " 最大=$wakeInputPeakMax 増幅=${"%.1f".format(wakeGain)}倍" +
            (if (wakeMethod(context) == 0)
                " / 直近認識=${wakeLastHeard.ifEmpty { "まだないよ" }}" else "") +
            " / $wakeStatus" +
            " / ローカルカメラ中=${localCameraSessionActive()}" +
            " / L字表示中=${isLStandShowing()}" +
            "\nHey Muse環境: ${wakeEnvDiag(context)}" +
            (if (detailed) "\nHey Muse音声: $wakeAudioDiag" else "") +
            "\nHey Muse遷移(直近5件): " +
            synchronized(wakeHistory) {
                if (wakeHistory.isEmpty()) "まだないよ"
                else wakeHistory.takeLast(5).joinToString(" → ")
            }
    }

    // --- アバターの動き (2.7 加速度センサー) ---
    /**
     * 傾けるとアバターがその方向へ走り、強く振ると転ぶ動き。
     * デフォルトONだが、丸画面表示中だけセンサーを登録し、
     * 通話中は控えめ・カメラ/写真中は止まる (RoundCharmActivity)。
     */
    fun motionEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_MOTION_ENABLED, true)

    fun setMotionEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_MOTION_ENABLED, enabled).apply()
        notifyListeners()
    }

    /** 動きの強さ 0=弱 / 1=標準 / 2=強。デフォルトは標準。 */
    fun motionStrength(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_MOTION_STRENGTH, 1).coerceIn(0, 2)

    fun setMotionStrength(context: Context, level: Int) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_MOTION_STRENGTH, level.coerceIn(0, 2)).apply()
        notifyListeners()
    }

    fun motionStrengthLabel(context: Context): String =
        when (motionStrength(context)) { 0 -> "弱"; 2 -> "強"; else -> "標準" }

    /**
     * 転んだときに頭上・周囲へ転倒エフェクト (回る星・汗・衝撃線) を
     * 出すか (3.2、Gemini監査の案A)。デフォルトON。顔のパーツには
     * 重ねないので、アバターが変わっても動画で顔が動いてもズレない。
     */
    fun fallEffectEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_FALL_EFFECT_ENABLED, true)

    fun setFallEffectEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_FALL_EFFECT_ENABLED, enabled).apply()
        notifyListeners()
    }

    /**
     * 撫で・引っ張り反応 (5.3)。丸画面とL字表示でアバターをなぞると
     * ハート/星と跳ねで喜び、一方向へ引っぱると伸びて、離すと戻る。
     * デフォルトON。通話中は控えめ (音なし・小さめ)、カメラ/写真中は
     * 無効。短いタップ (通話開始/終了) とはなぞり距離で分ける。
     */
    fun petTouchEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_PET_TOUCH_ENABLED, true)

    fun setPetTouchEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PET_TOUCH_ENABLED, enabled).apply()
        notifyListeners()
    }

    // --- オフライン音声コマンド (3.3 ローカル処理) ---
    /**
     * Hey Muse 検出後、接続できていないとき端末内音声認識で
     * 「ライト付けて/消して」「カメラ起動」「写真撮って」を
     * ローカル処理するか。デフォルトON。接続できているときは
     * 従来どおり通話を始めるので、通常通話には影響しない。
     * オンライン時の camera.open / camera.shutter コマンドも
     * この設定で止められる。
     */
    fun localVoiceEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOCAL_VOICE_ENABLED, true)

    fun setLocalVoiceEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_LOCAL_VOICE_ENABLED, enabled).apply()
        notifyListeners()
    }

    /** ローカル音声コマンドの聞き取り中か (Hey Museリスナーと競合させない)。 */
    @Volatile var localActive: Boolean = false; private set
    /** ローカル処理の平易な状態文言 (画面表示用)。 */
    @Volatile var localStatus: String = "ローカル音声: まだ使ってないよ"; private set
    /** ローカル処理の診断 (コマンド種別・結果・認識方式。本文は含めない)。 */
    @Volatile var localDiag: String = "まだないよ"; private set

    fun setLocalActive(value: Boolean) {
        if (localActive != value) { localActive = value; notifyListeners() }
    }

    fun setLocalStatus(value: String) { localStatus = value; notifyListeners() }
    fun setLocalDiag(value: String) { localDiag = value }

    /** 5.9: シャッター待ちが実際に動いているかの画面表示用診断。 */
    @Volatile var shutterDiag: String = ""; private set

    fun setShutterDiag(value: String) {
        if (shutterDiag != value) { shutterDiag = value; notifyListeners() }
    }

    /**
     * ローカル保存カメラのセッション中か (プレビュー表示中)。
     * Hey Muse リスナーを止めてマイク競合を避ける。丸画面が
     * 受け取れなかった場合に備え、古いセッションは無効扱いにする。
     */
    @Volatile private var localCameraSessionSinceMs: Long = 0

    fun setLocalCameraSession(active: Boolean) {
        localCameraSessionSinceMs =
            if (active) System.currentTimeMillis() else 0
        notifyListeners()
    }

    fun localCameraSessionActive(): Boolean =
        localCameraSessionSinceMs != 0L &&
            System.currentTimeMillis() - localCameraSessionSinceMs < 180_000

    /**
     * ローカルカメラ依頼 ("open" / "photo" / "shutter")。
     * サービス/Museコマンドから置き、表示中の画面が1回だけ受け取る。
     * 4.5: L字スタンド表示中はメイン画面 (LStandAvatarView) 宛て、
     * それ以外は丸画面宛てに振り分ける (依頼時点の表示状態で決める)。
     * あわせて、依頼時点で setLocalCameraSession(true) を立てるのを
     * やめた。実際にカメラが開いた画面側が立てる。起動に失敗しても
     * Hey Muse が最長3分止まったままにならないため (Gemini指摘)。
     * 受け手が現れなかった依頼は30秒で捨てる (後から画面を開いた
     * ときに突然カメラが開かないように)。
     */
    @Volatile private var pendingLocalCameraAction: String? = null
    @Volatile private var pendingLocalCameraForLStand: Boolean = false
    @Volatile private var pendingLocalCameraAtMs: Long = 0

    fun requestLocalCamera(action: String) {
        pendingLocalCameraAction = action
        pendingLocalCameraForLStand = isLStandShowing()
        pendingLocalCameraAtMs = System.currentTimeMillis()
        notifyListeners()
    }

    /** 5.5: ローカルカメラ依頼がまだ受け取られていないか (再起動試行用)。 */
    fun hasPendingLocalCamera(): Boolean =
        pendingLocalCameraAction != null &&
            System.currentTimeMillis() - pendingLocalCameraAtMs <= 30_000

    /**
     * 丸画面 (RoundCharmActivity) がいま前面 (onResume中) か (4.7)。
     * 音声カメラ依頼で、既に前面の丸画面へフルスクリーン通知+
     * startActivity を投げると onPause が一瞬走り、開いた直後の
     * カメラプレビューを onPause 側が閉じてしまう。前面のときは
     * 起動通知を投げず、依頼だけ置いて画面側に受け取らせる。
     */
    @Volatile var roundResumed: Boolean = false; private set

    fun setRoundResumed(value: Boolean) { roundResumed = value }

    /**
     * 5.7: メイン画面が前面か。ウェイク検出後の丸画面前面確認で、
     * 本体を開いてメイン画面を見ているときに丸画面へ引き戻さない
     * ための判定に使う。
     */
    @Volatile var mainResumed: Boolean = false; private set

    fun setMainResumed(value: Boolean) { mainResumed = value }

    /**
     * 5.7: 丸画面起動の直近結果 (診断用)。「ねえミューズで時計の
     * まま」の切り分け用に、起動を投げた条件と、前面に出た/裏へ
     * 行った時刻・経路・ウィンドウサイズを残す。本文は含めない。
     */
    @Volatile var roundLaunchDiag: String = "まだないよ"; private set

    fun setRoundLaunchDiag(value: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.JAPAN)
            .format(java.util.Date())
        roundLaunchDiag = "$time $value"
    }

    /** 5.7: ローカルカメラ依頼の診断 (宛先・経過)。 */
    fun pendingLocalCameraDiag(): String {
        val action = pendingLocalCameraAction ?: return "依頼なし"
        val ageSec = (System.currentTimeMillis() - pendingLocalCameraAtMs) / 1000
        return "依頼=$action / 宛先=${if (pendingLocalCameraForLStand) "L字" else "丸画面"}" +
            " / ${ageSec}秒前 / L字表示中=${isLStandShowing()}" +
            " / 丸画面前面=$roundResumed"
    }

    /** 依頼の宛先が自分 (forLStand) のときだけ受け取る。 */
    fun consumeLocalCameraAction(forLStand: Boolean = false): String? {
        val action = pendingLocalCameraAction ?: return null
        if (System.currentTimeMillis() - pendingLocalCameraAtMs > 30_000) {
            pendingLocalCameraAction = null
            return null
        }
        // 4.6: 宛先は依頼時点ではなく「いま表示している画面」で判定する。
        // L字のまま本体を閉じると依頼時点の宛先が古くなり、丸画面で
        // 受け取れず音声カメラが開かなかった (4.5実機)。
        if (isLStandShowing() != forLStand) return null
        pendingLocalCameraAction = null
        return action
    }

    // --- L字スタンドモード (3.9) ---
    /**
     * 本体をL字 (約90度) で置いたとき、メイン画面の上半分へ
     * 丸型チャームを表示するか。デフォルトON。開閉角度の監視は
     * MainActivity が前面にある間だけ行い、WakeLockは使わない。
     */
    fun lStandEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_L_STAND_ENABLED, true)

    fun setLStandEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_L_STAND_ENABLED, enabled).apply()
        notifyListeners()
    }

    /** L字スタンド表示中か (診断・画面表示用)。 */
    @Volatile var lStandActive: Boolean = false; private set
    /** 直近の開閉角度 (度)。未取得・センサー無しはnull。 */
    @Volatile var hingeAngleDeg: Float? = null; private set
    /** 開閉角度センサーがあるか (null=未確認)。 */
    @Volatile var hingeSensorPresent: Boolean? = null; private set

    fun setLStandState(active: Boolean, angleDeg: Float?, sensorPresent: Boolean?) {
        val changed = lStandActive != active ||
            hingeSensorPresent != sensorPresent ||
            (angleDeg == null) != (hingeAngleDeg == null) ||
            (angleDeg != null && hingeAngleDeg != null &&
                kotlin.math.abs(angleDeg - hingeAngleDeg!!) >= 1f)
        lStandActive = active
        if (angleDeg != null) hingeAngleDeg = angleDeg
        if (sensorPresent != null) hingeSensorPresent = sensorPresent
        if (changed) notifyListeners()
    }

    /**
     * いま実際にL字スタンドが正面に出ているか (4.6)。
     * lStandActive は MainActivity が前面でなくなっても残ることが
     * あった (L字のまま本体を閉じると角度イベントが止まり、終了判定を
     * 通らない)。そのまま使うと音声カメラの宛先がL字画面になり、
     * Hey Muse 検出時も丸画面を起こさなくなる。角度が終了範囲なら
     * 表示中でないものとして扱う。あわせて MainActivity.onPause と
     * RoundCharmActivity.onResume でもフラグ自体を下ろす。
     */
    fun isLStandShowing(): Boolean {
        if (!lStandActive) return false
        val angle = hingeAngleDeg ?: return true
        return angle > 35f && angle < 145f
    }

    /** L字スタンドの診断1行 (設定・現在角度・表示中か)。 */
    fun lStandDiag(context: Context): String =
        "L字スタンド: 設定=${if (lStandEnabled(context)) "ON" else "OFF"}" +
            " / 角度=" + (hingeAngleDeg?.let { "%.0f度".format(it) }
                ?: if (hingeSensorPresent == false) "センサーなし" else "未取得") +
            " / 表示中=$lStandActive"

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
    // 3.9: ライブ映像Surfaceの所有者。丸画面(displayId=2)と
    // L字スタンド(メイン画面)で付け外しが競合しないよう、
    // 外すのは付けた側だけにする。
    @Volatile private var videoSurfaceOwner: String? = null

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

    fun attachVideoSurface(surface: Surface?, owner: String = "round") {
        if (surface == null && videoSurfaceOwner != null &&
            videoSurfaceOwner != owner) return
        videoSurfaceOwner = if (surface == null) null else owner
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
    /** 6.9: identity の video_variants キー一覧 (診断用、キー名のみ)。未取得は null。 */
    @Volatile var avatarVariantKeys: List<String>? = null; private set
    /** 6.10: 全種類の動画 kind -> file (playing_music 等、表示割当は後付け用)。 */
    @Volatile var extraAvatarClips: Map<String, File> = emptyMap(); private set
    /** 6.10: 静止画系のキー一覧と取得済み kind -> file。 */
    @Volatile var avatarStillKeys: List<String>? = null; private set
    @Volatile var extraAvatarStills: Map<String, File> = emptyMap(); private set
    /** 6.10: 含まれていたが取得できなかった種類 (診断用)。 */
    @Volatile var extraAvatarUnavailable: List<String> = emptyList(); private set

    fun setExtraAvatar(result: ExtraAvatarSync.Result) {
        if (result.variantKeys != null) avatarVariantKeys = result.variantKeys
        if (result.stillKeys != null) avatarStillKeys = result.stillKeys
        extraAvatarClips = result.clips
        extraAvatarStills = result.stills
        extraAvatarUnavailable = result.unavailable
        notifyListeners()
    }

    // --- 6.12 音楽再生中のローカル動画 ---
    // 公式 playing_music は申告 (6.11) でも生成されなかったため、
    // 生成済みの個人アバター動画2本 (ブラッキー/ニンフィア) を
    // assets/local-music/ に同梱し、公式が無いときだけ使う。
    // 個人アバター姿のため公開リポジトリには動画を入れない。
    // 動画なしビルド (GitHub Actions製など) では asset が開けず、
    // ローカル動画なしとして従来通り待機表示になる。
    // 設定: 0=自動 (静止画の色で判定) / 1=ブラッキー / 2=ニンフィア / 3=使わない
    // 6.14差し替え版: 個人アバター姿の動画が別の利用者へ勝手に出ないよう、
    // 未設定時の既定は「使わない」(3)。保存済みの選択はそのまま優先する。
    // 公式 playing_music は musicClip() で設定より先に確認するため、
    // 既定が切でも公式動画が取得できれば従来通り表示する。
    fun localMusicMode(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_LOCAL_MUSIC_MODE, 3).coerceIn(0, 3)

    fun setLocalMusicMode(context: Context, mode: Int) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LOCAL_MUSIC_MODE, mode.coerceIn(0, 3)).apply()
        notifyListeners()
    }

    fun localMusicModeLabel(context: Context): String =
        when (localMusicMode(context)) {
            1 -> "ブラッキー"; 2 -> "ニンフィア"; 3 -> "使わない"; else -> "自動"
        }

    /** 音楽用動画の選択結果。source は診断用の短い出所表示。 */
    data class MusicClipChoice(val file: File?, val source: String)

    /**
     * 音楽再生中に表示する動画を選ぶ。公式 playing_music が
     * 取得できていれば常に公式を優先し、無い場合だけ
     * ローカル動画 (設定と静止画判定による) を使う。
     */
    fun musicClip(context: Context): MusicClipChoice {
        extraAvatarClips["playing_music"]?.takeIf { it.isFile }?.let {
            return MusicClipChoice(it, "公式")
        }
        val mode = localMusicMode(context)
        if (mode == 3) return MusicClipChoice(null, "なし (設定: 使わない)")
        val (kind, judgement) = when (mode) {
            1 -> "umbreon" to "設定: ブラッキー"
            2 -> "sylveon" to "設定: ニンフィア"
            else -> {
                val detected = detectAvatarKind()
                if (detected == null) {
                    // 姿が合わない動画を出すより待機表示の方がよい
                    return MusicClipChoice(null, "なし (自動判定: 曖昧)")
                }
                detected to "自動判定: " +
                    if (detected == "umbreon") "ブラッキー" else "ニンフィア"
            }
        }
        val (file, failReason) = extractLocalMusicClip(context, kind)
        if (file == null) {
            return MusicClipChoice(null, "なし ($failReason / $judgement)")
        }
        val label = if (kind == "umbreon") "ブラッキー" else "ニンフィア"
        return MusicClipChoice(file, "ローカル・$label ($judgement)")
    }

    @Volatile private var detectedKindKey: String? = null
    @Volatile private var detectedKind: String? = null

    /**
     * 今のアバター静止画の色から姿を判定する。
     * 白背景を除いた画素のうち、ピンク系が多ければニンフィア、
     * 黒系が多ければブラッキー。実測 (128px縮小) では
     * ニンフィア: ピンク27.5%/黒0.3%、ブラッキー: ピンク0%/黒57.7%
     * と十分に離れているため、しきい値は保守的に置く。
     * どちらとも言えなければ null (表示しない)。
     */
    private fun detectAvatarKind(): String? {
        val still = avatarAssets.stillFile?.takeIf { it.isFile } ?: return null
        val key = "${still.absolutePath}:${still.lastModified()}:${still.length()}"
        if (key == detectedKindKey) return detectedKind
        val result = runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
            val bmp = BitmapFactory.decodeFile(still.absolutePath, opts)
                ?: return@runCatching null
            try {
                var pink = 0; var dark = 0; var nonWhite = 0
                var y = 0
                while (y < bmp.height) {
                    var x = 0
                    while (x < bmp.width) {
                        val px = bmp.getPixel(x, y)
                        val r = Color.red(px); val g = Color.green(px)
                        val b = Color.blue(px)
                        if (!(r > 240 && g > 240 && b > 240)) {
                            nonWhite++
                            if (r > 150 && r > g + 30 && b > g + 10) pink++
                            val lum = (r * 299 + g * 587 + b * 114) / 1000
                            if (lum < 70) dark++
                        }
                        x += 2
                    }
                    y += 2
                }
                if (nonWhite == 0) return@runCatching null
                val pinkRatio = pink.toFloat() / nonWhite
                val darkRatio = dark.toFloat() / nonWhite
                when {
                    pinkRatio > 0.15f && pinkRatio > darkRatio * 3 -> "sylveon"
                    darkRatio > 0.20f && darkRatio > pinkRatio * 3 -> "umbreon"
                    else -> null
                }
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
        detectedKindKey = key
        detectedKind = result
        return result
    }

    /**
     * assets のローカル動画を再生用ファイルへ展開する。
     * 6.13: 圧縮された asset では openFd() が使えず (6.12 の不具合)、
     * assets.open() のストリームコピーで展開する。キャッシュは
     * 版番号+長さを記録したメタと照合し、壊れていれば再展開する。
     * @return ファイルと、失敗時の短い理由 (成功時は空文字)
     */
    private fun extractLocalMusicClip(
        context: Context,
        kind: String,
    ): Pair<File?, String> {
        val assetName = "local-music/playing-music-$kind.mp4"
        val app = context.applicationContext
        val dir = File(app.filesDir, "local-music").apply { mkdirs() }
        val out = File(dir, "playing-music-$kind.mp4")
        val meta = File(dir, "playing-music-$kind.meta")
        val version = appVersion(app)
        // 展開済みキャッシュが今の版のもので長さも合えば再利用する
        runCatching {
            val recorded = meta.readText().trim().split(":")
            if (recorded.size == 2 && recorded[0] == version &&
                out.isFile && out.length() > 0 &&
                out.length() == recorded[1].toLong()
            ) return out to ""
        }
        return runCatching {
            val tmp = File(dir, "playing-music-$kind.mp4.tmp")
            var copied = 0L
            app.assets.open(assetName).use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        copied += n
                    }
                }
            }
            check(copied > 0 && tmp.length() == copied) { "展開サイズ不一致" }
            // MP4 の ftyp ボックスがあるかだけ軽く確認する
            val head = ByteArray(8)
            tmp.inputStream().use { it.read(head) }
            check(String(head, 4, 4, Charsets.US_ASCII) == "ftyp") {
                "動画形式でない"
            }
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = true)
                tmp.delete()
            }
            meta.writeText("$version:${out.length()}")
            out to ""
        }.getOrElse { e ->
            val reason = if (e is java.io.FileNotFoundException) {
                "ローカル動画なし"
            } else {
                "展開失敗 (${e.javaClass.simpleName})"
            }
            null to reason
        }
    }

    /** 音量の診断1行 (音楽/通話の現在値。個人情報なし)。 */
    fun volumeDiag(context: Context): String = runCatching {
        val am = context.applicationContext
            .getSystemService(AudioManager::class.java)
        fun fmt(stream: Int): String =
            "${am.getStreamVolume(stream)}/${am.getStreamMaxVolume(stream)}"
        "音量: 音楽 ${fmt(AudioManager.STREAM_MUSIC)}" +
            " / 通話 ${fmt(AudioManager.STREAM_VOICE_CALL)}" +
            " / 声ゲイン +7dB (6.13)"
    }.getOrDefault("音量: 不明")

    /** 診断用の種類一覧1行 (キー名のみ、長すぎる場合は省略)。 */
    fun extraAvatarDiag(context: Context): String {
        fun fmt(items: List<String>): String {
            if (items.isEmpty()) return "なし"
            val joined = items.joinToString(", ")
            if (joined.length <= 220) return joined
            var out = ""
            var shown = 0
            for (item in items) {
                val next = if (out.isEmpty()) item else "$out, $item"
                if (next.length > 200) break
                out = next; shown++
            }
            return "$out …他${items.size - shown}件"
        }
        val base = "アバター動画の種類: " +
            (avatarVariantKeys?.let { fmt(it) } ?: "未取得") +
            " / 追加取得済み: " + fmt(extraAvatarClips.keys.sorted())
        val still = if (avatarStillKeys.isNullOrEmpty() &&
            extraAvatarStills.isEmpty()
        ) "" else " / 静止画の種類: " +
            (avatarStillKeys?.let { fmt(it) } ?: "未取得") +
            " / 静止画取得済み: " + fmt(extraAvatarStills.keys.sorted())
        val unavail = if (extraAvatarUnavailable.isEmpty()) ""
            else " / 未取得: " + fmt(extraAvatarUnavailable)
        return base + still + unavail +
            "\n申告capabilities: " + declaredCapabilities.joinToString(", ") +
            "\n音楽用動画: " + musicClip(context).source +
            "\n" + volumeDiag(context)
    }
    @Volatile var gadgetService: GadgetService? = null
    /** 直近の再接続キックの理由 (診断用。本文・トークンは含めない)。 */
    @Volatile var reconnectInfo: String = "まだないよ"; private set
    /**
     * 5.7: 直近の切断/エラーの理由 (core の LinkOutcome や例外種別)。
     * 従来は Disconnected イベントの outcome を捨てていたため、
     * 待機を繰り返しても理由が診断に出なかった。
     */
    @Volatile var connReason: String = "まだないよ"; private set

    fun setConnReason(value: String) { connReason = value }
    // 2.1: 接続状態の遷移と経過時間 (診断用。本文・トークンは含めない)。
    // 状態が変わった時刻だけを記録し、同じ状態内の文言更新では
    // 経過時間をリセットしない (CONNECTINGで止まっているか分かるように)。
    @Volatile private var connStateSinceElapsedMs: Long = SystemClock.elapsedRealtime()
    private val connHistory = ArrayDeque<String>()

    /** 現在の接続状態が何秒続いているか。 */
    fun connStateAgeMs(): Long =
        (SystemClock.elapsedRealtime() - connStateSinceElapsedMs).coerceAtLeast(0)

    /** 接続遷移の診断文字列 (直近5件と現在状態。古い遷移は切る)。 */
    fun connDiag(): String {
        val history = synchronized(connHistory) { connHistory.takeLast(5) }
        val current = "$connState ${connStateAgeMs() / 1000}秒"
        val base = if (history.isEmpty()) current
            else history.joinToString(" → ") + " → " + current
        return base + " / 直近理由=$connReason"
    }

    fun setReconnectInfo(value: String) { reconnectInfo = value }

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) { listeners.add(listener); listener() }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
    private fun notifyListeners() { listeners.forEach { runCatching { it() } } }

    /** 外部の状態変化を画面へ反映させる。 */
    fun pokeListeners() = notifyListeners()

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

    /**
     * 6.11 実験: device.guide の capabilities で申告するキー一覧。
     * 公式の追加アバター状態 (playing_music 等) は対応デバイス向けと
     * されるが、ガジェット側の申告経路は未確認のため、既存形式
     * (JSONObject の真偽値マップ) で avatar_extra_states を申告し、
     * サーバーが生成条件に使うか実機診断で確認する。
     */
    val declaredCapabilities: List<String> = listOf("avatar_extra_states")

    fun deviceDescription(context: Context, store: GadgetStateStore): DeviceDescription {
        val identity = store.loadOrCreateIdentity()
        return DeviceDescription(
            nodeId = identity.nodeId,
            displayName = "まるチャーム",
            version = appVersion(context),
            modelId = "libero-flip-maru-charm",
            modelName = "Libero Flip Maru Charm",
            guide = "Libero Flip の丸いサブディスプレイ (466x466) で動く試作ガジェットです。" +
                "公式アバター同期による自分のアバター表示、丸画面タップでのリアルタイム音声/動画通話、カメラで見せながら質問を行います。" +
                "調べ物や作業が終わったら display.card で丸画面に短いお知らせを出してください (空文字で消去)。" +
                "音楽は media.play / media.pause / media.next / media.previous / media.now_playing / " +
                "media.repeat で操作できます (再生中のプレイヤーがあるときだけ。" +
                "プレイヤーの起動はできません)。「繰り返して」は media.repeat の mode=one、" +
                "「全部繰り返して」は mode=all、「繰り返しやめて」は mode=off です。" +
                "スマホのライト (背面フラッシュ) は torch.on で点灯、torch.off で消灯、" +
                "torch.status で状態確認ができます。「ライト付けて」「懐中電灯を消して」のような" +
                "頼まれ方をしたら、このコマンドを使ってください。カメラ使用中は失敗することがあります。" +
                "カメラは camera.open でプレビューを開き、camera.shutter で撮影して" +
                "端末のギャラリー (Pictures/まるチャーム) へローカル保存できます。" +
                "プレビューは、L字スタンド表示中ならメイン画面の上半分に、" +
                "それ以外は丸画面に出ます。" +
                "「カメラ起動」「写真撮って」「シャッター」と頼まれたら使ってください。" +
                "この写真は Muse へは送られません (見せながら質問とは別です)。" +
                "通話中に「会話終了」「通話終了」と言われたら、" +
                "長い返答をせず、すぐに call.hangup で通話を終了してください。" +
                "なお接続できていないときは、端末内のローカル音声コマンドでも" +
                "ライトとカメラを操作できるようになっています。" +
                "本体をL字 (約90度) で置くと、メイン画面の上半分にも" +
                "丸型のアバターが表示されます (L字スタンドモード)。" +
                "L字の下半分では子供とオセロで遊べます (子供=白、" +
                "ミューズ=黒の弱めCPU)。通話しながらでも盤を触れます。" +
                "【重要】オセロ・盤面・石の数・手番・直近手・合法手・" +
                "勝敗について話すときは、推測で答えず、必ずその都度" +
                " game.state コマンドを呼んで最新の盤面を読んでから" +
                "答えてください。盤は端末側のCPUが自動で打つため、" +
                "会話の文脈だけでは盤面は分かりません。子供が一手打つ" +
                "たびに盤面は変わるので、前に読んだ盤面を使い回さない" +
                "でください。子供に声をかけるときは、game.state の" +
                "要約 (直近手・石数・手番) をもとに話してください。",
            capabilities = JSONObject().apply {
                declaredCapabilities.forEach { put(it, true) }
            },
        )
    }

    /** キャッシュ済みアバターを読み込む(接続前でも表示できるように)。 */
    fun loadCachedAvatar(context: Context) {
        val store = store(context)
        val ownerKey = runCatching { store.loadPairing()?.pairingId }.getOrNull().orEmpty()
        if (ownerKey.isBlank()) return
        val (_, cached) = AvatarSync.reconcileAndLoadCache(storeDir(context)) { ownerKey }
        if (cached.hasAnyMedia) setAvatarAssets(cached)
        val extra = ExtraAvatarSync.loadCached(storeDir(context), ownerKey)
        if (extra.clips.isNotEmpty() || extra.stills.isNotEmpty()) {
            setExtraAvatar(extra)
        }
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
    private const val KEY_WAKE_MIC_SOURCE = "wake_word_mic_source"
    private const val KEY_WAKE_METHOD = "wake_word_method"
    private const val KEY_MOTION_ENABLED = "avatar_motion_enabled"
    private const val KEY_MOTION_STRENGTH = "avatar_motion_strength"
    private const val KEY_FALL_EFFECT_ENABLED = "avatar_fall_effect_enabled"
    private const val KEY_PET_TOUCH_ENABLED = "avatar_pet_touch_enabled"
    private const val KEY_LOCAL_VOICE_ENABLED = "local_voice_commands_enabled"
    private const val KEY_L_STAND_ENABLED = "l_stand_mode_enabled"
    private const val KEY_LOCAL_MUSIC_MODE = "local_music_clip_mode"
    private const val KEY_CHAT_ACTIVE = "chat_active_id"
    private const val KEY_CHAT_SLOTS = "chat_slots"
}
