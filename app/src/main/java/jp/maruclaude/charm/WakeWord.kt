package jp.maruclaude.charm

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService

/**
 * Hey Muse ウェイクワード検出 (2.4 試作、2.5で読み込み修正、
 * 2.6で閉じたまま聞き取れるよう起床維持などを追加)。
 *
 * 公式 muse-gadget-sdk のランナー (microfrontend + int8 MixedNet モデル
 * hey_muse.pte、Apache-2.0) を NDK で Android 向けにビルドした
 * libmaru_wake.so を JNI で呼ぶ。検出はすべて端末内で行い、検出前の
 * 音声は保存も送信もしない (AudioRecord のバッファをそのまま捨てる)。
 *
 * 4.8: 実機でスコアピーク0.05と境目に届かなかったため、入力へ
 * 自動増幅をかけてから流す。
 * 4.9: 入力ピーク表示が1秒リセットで環境音 (127) を出していたのを
 * 直近10秒・最大に修正。音源は音声認識用 (端末の音量調整が効く) を
 * 優先し、端末側AGCは切らずに活かす。増幅上限も20倍へ。
 * 感度は3段階: 0=低 (cutoff 0.26) / 1=標準 (0.22) / 2=高。
 * 検出は「直近5回 (30msごと) のスコア平均が境目を超えたら」で、
 * ピーク単体では起動しない。5.0実機 (MIC最大11617・ピーク0.13) で
 * 平均が公式の高0.13に届かなかったため、高だけ主境目を0.10にし、
 * 平均0.08超えが続いた場合も拾う持続条件を足した (JNI側で判定。
 * 低・標準は公式どおり)。下げすぎによる誤検出を避けるため、
 * 一瞬の山だけでは起動しない。
 * 公式評価 (合成音声) では標準で検出率約74%、誤検出は約0.4回/時。
 *
 * 5.2: 日本語方式 (Vosk) を追加し、デフォルトにした。公式モデルは
 * 英語発音向けで、日本語の声だとスコアが境目に届きにくかったため。
 * Vosk (Apache-2.0) + 日本語小型モデルを単語限定 (Grammar) で回し、
 * 「ねえミューズ」等の呼びかけだけを拾う。静かな間は音量ピークだけ
 * 見て Vosk へ流さない無音ゲートで電池消費を抑える。検出後の動作
 * (丸画面起動・L字中は起こさない・オフライン時はローカル音声・
 * 不応期) は公式方式と共通 (LinkForegroundService.onWakeWordDetected)。
 */
object WakeWordEngine {
    @Volatile private var loaded = false
    @Volatile var loadError: String = ""
        private set

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("maru_wake")
            loaded = true
            true
        } catch (e: Throwable) {
            // 2.5: 例外名だけでなく理由 (不足ライブラリ名など) とABIも残す
            loadError = e.javaClass.simpleName + ": " + (e.message ?: "") +
                " [ABI=" + android.os.Build.SUPPORTED_ABIS.joinToString(",") + "]"
            false
        }
    }

    external fun nativeCreate(sensitivity: Int): Long
    external fun nativeDestroy(handle: Long)
    external fun nativeFeed(handle: Long, pcm: ShortArray, frames: Int): Int
    external fun nativeReset(handle: Long)
    external fun nativeOk(handle: Long): Boolean
    external fun nativeLastScore(handle: Long): Float
    external fun nativePeakScore(handle: Long): Float
    external fun nativeMeanScore(handle: Long): Float
}

/**
 * マイクを聞き続けて "Hey Muse" を検出する常駐リスナー。
 * LinkForegroundService が所有し、条件 (ON/OFF・充電中のみ・通話中は
 * 停止・写真質問中は停止) を満たす間だけ AudioRecord を開く。
 *
 * 電池配慮: 検出は 16kHz モノラルを 20ms ごとに小さなモデルへ流すだけ
 * (公式Linux版で1コアの約0.4%)。ただしマイクとCPUは起き続けるので、
 * デフォルトOFF、充電中のみも選べるようにする。
 */
class WakeWordListener(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onWake: () -> Unit,
) {
    private var job: Job? = null
    @Volatile private var sensitivityInUse: Int = -1
    @Volatile private var micSourceInUse: Int = -1
    @Volatile private var methodInUse: Int = -1
    // 5.4: オフライン時のローカル音声コマンド聞き取り。
    // 端末内 SpeechRecognizer は実機で「声が聞こえなかった」になったため、
    // 呼びかけ検出で実績のある Vosk + AudioRecord の経路で
    // コマンド語だけを単語限定で聞く。結果は (聞き取れた言葉 or null,
    // Vosk経路が使えたか)。使えなかった場合は呼び出し側が従来の
    // SpeechRecognizer へ落とす。
    @Volatile private var commandCallback: ((String?, Boolean) -> Unit)? = null
    // 5.7: コマンド聞き取りの世代。前回のコマンドループが終了処理中
    // (jobがまだactive) のときに次のシャッター待ちが来ると、
    // 「既にコマンド聞き取り中」と誤判定して新しいループを始めず、
    // シャッター待ちが消える競合があった。
    @Volatile private var commandGeneration: Long = 0
    @Volatile private var commandJobGeneration: Long = -1
    // 5.5: シャッター待ちでは合図音を鳴らさない (繰り返し聞くため)
    @Volatile private var commandQuiet: Boolean = false
    // 5.8: 聞き取り上限。シャッター待ちは長く聞き続けて、
    // 開き直しの隙間 (マイク解放待ち等) で声を落とさない。
    @Volatile private var commandListenMs: Long = COMMAND_LISTEN_MS
    // 5.8: 通常コマンドとシャッター待ちで文法・判定を完全分離する
    @Volatile private var commandShutter: Boolean = false
    // 開き直しの世代。古いループの後始末が新しい聞き取り状態を
    // 上書きしないようにする。
    @Volatile private var generation: Long = 0

    /**
     * 5.4: ローカル音声コマンドを1回だけ聞き取る (Vosk、単語限定)。
     * 呼びかけ検出直後に呼ぶ想定で、聞き取り開始の合図に短い音を出す
     * (いつ話せばいいか分かるように)。充電中のみ等のウェイク条件は
     * 関係なく、呼び出し側が要否を決める。
     */
    @Synchronized
    fun startLocalCommandListening(
        quiet: Boolean = false,
        listenMs: Long = COMMAND_LISTEN_MS,
        shutter: Boolean = false,
        callback: (String?, Boolean) -> Unit,
    ) {
        commandCallback = callback
        commandQuiet = quiet
        commandListenMs = listenMs
        commandShutter = shutter
        commandGeneration++
        methodInUse = -1
        refresh()
    }

    /** 5.4: ローカル音声コマンド聞き取りを取り消す (結果は返さない)。 */
    @Synchronized
    fun cancelLocalCommandListening() {
        if (commandCallback == null) return
        commandCallback = null
        stopInternal()
        refresh()
    }

    /** 設定や状態が変わったときに呼ぶ。条件を満たせば聞き取りを始める。 */
    @Synchronized
    fun refresh() {
        // 5.4: コマンド聞き取り中はウェイク条件 (localActive等) で
        // 止めない。定期refreshでも開き直さない。
        if (commandCallback != null) {
            if (job?.isActive == true && methodInUse == METHOD_COMMAND &&
                commandJobGeneration == commandGeneration) return
            stopInternal()
            methodInUse = METHOD_COMMAND
            commandJobGeneration = commandGeneration
            val gen = ++generation
            job = scope.launch(Dispatchers.IO) { listenLoopVoskCommand(gen) }
            return
        }
        val sensitivity = CharmRuntime.wakeSensitivity(context)
        val micSource = CharmRuntime.wakeMicSource(context)
        val method = CharmRuntime.wakeMethod(context)
        val shouldRun = shouldListen()
        if (shouldRun && job?.isActive == true && sensitivity == sensitivityInUse &&
            micSource == micSourceInUse && method == methodInUse) {
            return
        }
        stopInternal()
        if (!shouldRun) {
            CharmRuntime.setWakeStatus(describeStopped())
            return
        }
        sensitivityInUse = sensitivity
        micSourceInUse = micSource
        methodInUse = method
        val gen = ++generation
        job = scope.launch(Dispatchers.IO) {
            if (method == 0) listenLoopVosk(gen)
            else listenLoop(sensitivity, gen)
        }
    }

    @Synchronized
    fun stop() {
        commandCallback = null
        stopInternal()
        CharmRuntime.setWakeStatus(describeStopped())
    }

    /**
     * 画面OFF/ON (本体を閉じた/開いた) のときに AudioRecord を開き直す。
     * 2.5実機では開いていると反応するのに閉じると反応しなかった。
     * 画面OFFの瞬間に既存の録音が無音化・停止される端末があるため、
     * 閉じた直後に新しい録音として開き直して常駐型 (microphone) の
     * 下で聞き取りを続ける。
     */
    @Synchronized
    fun restart(reason: String) {
        // 5.4: コマンド聞き取り中は画面ON/OFFで開き直さない
        if (commandCallback != null) return
        if (!CharmRuntime.wakeEnabled(context)) return
        CharmRuntime.noteWakeEvent("聞き取りを開き直す ($reason)")
        stopInternal()
        scope.launch {
            delay(RESTART_DELAY_MS)
            refresh()
        }
    }

    private fun stopInternal() {
        generation++
        job?.cancel()
        job = null
        sensitivityInUse = -1
        micSourceInUse = -1
        methodInUse = -1
    }

    private fun shouldListen(): Boolean {
        if (!CharmRuntime.wakeEnabled(context)) return false
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        // 通話中・写真質問中はマイクを競合させない。
        // 3.3: ローカル音声コマンドの聞き取り中・ローカルカメラ中も止める。
        if (CharmRuntime.inCall || CharmRuntime.photoBusy) return false
        if (CharmRuntime.localActive || CharmRuntime.localCameraSessionActive()) {
            return false
        }
        if (CharmRuntime.wakeChargingOnly(context) && !isCharging()) return false
        return true
    }

    private fun describeStopped(): String {
        val head = if (CharmRuntime.wakeMethod(context) == 0)
            "日本語ウェイク" else "Hey Muse"
        return when {
        !CharmRuntime.wakeEnabled(context) -> "$head: OFFだよ"
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED ->
            "$head: マイクの許可がいるよ。メイン画面で許可してね"
        CharmRuntime.inCall -> "$head: 通話中は止めてるよ"
        CharmRuntime.photoBusy -> "$head: 写真質問中は止めてるよ"
        CharmRuntime.localActive -> "$head: ローカル音声コマンドを聞いてるよ"
        CharmRuntime.localCameraSessionActive() ->
            "$head: ローカルカメラ中は止めてるよ"
        CharmRuntime.wakeChargingOnly(context) && !isCharging() ->
            "$head: 充電中だけ聞き取る設定だよ (いまは充電してないよ)"
        else -> "$head: 止まってるよ"
        }
    }

    private fun isCharging(): Boolean {
        val intent = context.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    private suspend fun listenLoop(sensitivity: Int, gen: Long) {
        if (!WakeWordEngine.ensureLoaded()) {
            CharmRuntime.setWakeStatus(
                "Hey Muse: 検出部品を読み込めなかったよ (${WakeWordEngine.loadError})")
            return
        }
        val handle = WakeWordEngine.nativeCreate(sensitivity)
        if (handle == 0L || !WakeWordEngine.nativeOk(handle)) {
            if (handle != 0L) WakeWordEngine.nativeDestroy(handle)
            CharmRuntime.setWakeStatus("Hey Muse: 検出モデルを起動できなかったよ")
            return
        }
        // 2.6 本丸: 聞き取り中はCPUを起こし続ける。
        // 2.5までは接続できている間ウェイクアップが無く、本体を閉じると
        // 端末がスリープして AudioRecord の読み取り自体が止まっていた
        // (開いている間だけ反応したのはこのためとみられる)。
        // 聞き取りを止めたら必ず解除する。充電中のみがデフォルトなのは
        // この電池消費のため。
        val wakeLock = runCatching {
            context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "maru-charm:hey-muse")
                ?.apply { setReferenceCounted(false) }
        }.getOrNull()
        var record: AudioRecord? = null
        var recordingCallback: AudioManager.AudioRecordingCallback? = null
        var audioEffects: List<android.media.audiofx.AudioEffect> = emptyList()
        try {
            runCatching { wakeLock?.acquire() }
            if (gen == generation) {
                CharmRuntime.setWakeLockHeld(wakeLock?.isHeld == true)
            }
            record = openRecord()
            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                CharmRuntime.setWakeStatus(
                    "Hey Muse: マイクを開けなかったよ。他のアプリが使ってるかも")
                return
            }
            // システムにマイクを無音化されていないか監視する (診断用)。
            // 無音化されると読み取りは全部ゼロになり、検出できない。
            val audioManager = context.getSystemService(AudioManager::class.java)
            val sessionId = record.audioSessionId
            recordingCallback = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(
                    configs: MutableList<AudioRecordingConfiguration>?,
                ) {
                    val mine = configs?.firstOrNull {
                        it.clientAudioSessionId == sessionId
                    }
                    if (mine != null) {
                        val silenced = mine.isClientSilenced
                        if (CharmRuntime.wakeMicSilenced != silenced) {
                            CharmRuntime.setWakeMicSilenced(silenced)
                            CharmRuntime.noteWakeEvent(
                                if (silenced) "マイクが無音化された"
                                else "マイク無音化が解けた")
                        }
                    }
                }
            }
            runCatching {
                audioManager?.registerAudioRecordingCallback(
                    recordingCallback, Handler(Looper.getMainLooper()))
            }
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                CharmRuntime.setWakeStatus(
                    "Hey Muse: マイクの録音を始められなかったよ" +
                        " (状態=${record.recordingState})")
                return
            }
            // 4.9: エコー除去/ノイズ抑制は声を削る疑いがあるので切るが、
            // 自動音量 (AGC) は小さい入力を持ち上げる味方なので有効化する
            // (4.8で切ったのが逆効果だった可能性がある)。
            val agc = runCatching { AutomaticGainControl.create(sessionId) }.getOrNull()
            audioEffects = listOfNotNull(
                runCatching { AcousticEchoCanceler.create(sessionId) }.getOrNull(),
                runCatching { NoiseSuppressor.create(sessionId) }.getOrNull(),
                agc,
            )
            audioEffects.forEach { runCatching { it.enabled = it === agc } }
            if (gen == generation) CharmRuntime.setWakeListening(true)
            CharmRuntime.setWakeStatus(
                "Hey Muse: 聞き取り中だよ「Hey Muse」と言ってね" +
                    " (感度=${CharmRuntime.wakeSensitivityLabel(context)}" +
                    if (CharmRuntime.wakeChargingOnly(context)) "・充電中のみ" else "・常時" +
                    "。閉じたままでも聞き取るよ。検出前の音声は端末の外に出ないよ)")
            val buffer = ShortArray(CHUNK_FRAMES)
            var lastScoreShownAt = 0L
            var totalFrames = 0L
            var zeroFrames = 0L
            var readErrors = 0
            var lastReadError = 0
            var lastNonZeroAtMs = SystemClock.elapsedRealtime()
            // 4.8 自動増幅 (AGC): 声のピークが目標付近になるよう
            // 1〜10倍で持ち上げる。無音時は倍率を保ち、ノイズだけを
            // 際限なく持ち上げない。急な大声はソフトクリップで歪みを抑える。
            var gain = 1.5f
            var envelope = 0f
            var inputPeakRecent = 0
            var inputPeakRecentAtMs = 0L
            var inputPeakMax = 0
            val startedAtMs = lastNonZeroAtMs
            while (scope.isActive && job?.isActive == true) {
                // 条件が崩れたら (通話開始・充電終了など) すぐ止める
                if (!shouldListen()) break
                // 非ブロッキング読み取り: 画面OFFで読み取りが止まっても
                // 条件判定と停止が効くようにする
                val read = record!!.read(
                    buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                if (read < 0) {
                    readErrors++
                    lastReadError = read
                    if (readErrors >= MAX_READ_ERRORS) {
                        CharmRuntime.setWakeStatus(
                            "Hey Muse: マイク読み取りが止まったよ" +
                                " (エラー=$read)。開き直すね")
                        CharmRuntime.noteWakeEvent("読み取りエラーで開き直す")
                        scope.launch {
                            delay(RESTART_DELAY_MS)
                            refresh()
                        }
                        break
                    }
                    delay(50)
                    continue
                }
                if (read == 0) {
                    delay(10)
                    continue
                }
                readErrors = 0
                totalFrames += read
                var peak = 0
                for (i in 0 until read) {
                    val v = kotlin.math.abs(buffer[i].toInt())
                    if (v > peak) peak = v
                }
                if (peak == 0) {
                    zeroFrames += read
                } else {
                    lastNonZeroAtMs = SystemClock.elapsedRealtime()
                }
                // 4.9: ピークは直近10秒と最大を保持する (1秒リセットだと
                // 診断コピー時点の環境音しか出ず、声の大きさが分からない)
                val nowMs = SystemClock.elapsedRealtime()
                if (peak >= inputPeakRecent || nowMs - inputPeakRecentAtMs > 10_000) {
                    inputPeakRecent = peak; inputPeakRecentAtMs = nowMs
                }
                if (peak > inputPeakMax) inputPeakMax = peak
                // 声らしい大きさのときだけ包絡と倍率を更新する
                if (peak > NOISE_FLOOR_PEAK) {
                    envelope = maxOf(peak.toFloat(), envelope * 0.92f)
                    val target = (TARGET_PEAK / envelope).coerceIn(1f, MAX_GAIN)
                    // 5.0: 入力が大きいときは増幅をすぐ下げる。4.9は
                    // 下げるのが遅く (0.05)、MIC最大11617でも20倍のまま
                    // ソフトクリップで歪み、スコアが伸びなかった疑い。
                    gain += (target - gain) * if (target > gain) 0.35f else 0.6f
                    // この塊自体が大きい場合も、歪む前に倍率へ上限をかける
                    val instantCap = (TARGET_PEAK * 1.25f / peak).coerceAtLeast(1f)
                    if (gain > instantCap) gain = instantCap
                } else {
                    envelope *= 0.98f
                }
                if (gain > 1.01f) {
                    for (i in 0 until read) {
                        val amplified = buffer[i] * gain
                        buffer[i] = when {
                            amplified > SOFT_CLIP -> (SOFT_CLIP +
                                (amplified - SOFT_CLIP) * 0.25f)
                                .coerceAtMost(32767f).toInt().toShort()
                            amplified < -SOFT_CLIP -> (-SOFT_CLIP +
                                (amplified + SOFT_CLIP) * 0.25f)
                                .coerceAtLeast(-32768f).toInt().toShort()
                            else -> amplified.toInt().toShort()
                        }
                    }
                }
                val event = WakeWordEngine.nativeFeed(handle, buffer, read)
                // スコアと読み取り統計は診断用に間引いて反映する
                val now = System.currentTimeMillis()
                if (now - lastScoreShownAt > 1_000) {
                    lastScoreShownAt = now
                    CharmRuntime.setWakeInputDiag(
                        inputPeakRecent, gain, inputPeakMax, audioSourceName)
                    CharmRuntime.setWakeScores(
                        WakeWordEngine.nativeLastScore(handle),
                        WakeWordEngine.nativePeakScore(handle),
                        WakeWordEngine.nativeMeanScore(handle),
                    )
                    val elapsedSec =
                        (SystemClock.elapsedRealtime() - startedAtMs) / 1000
                    val silentSec =
                        (SystemClock.elapsedRealtime() - lastNonZeroAtMs) / 1000
                    CharmRuntime.setWakeAudioDiag(
                        "音源=$audioSourceName / 読み取り=${totalFrames}フレーム" +
                            " (無音=${zeroFrames}) / 直近ピーク=$peak / 増幅=${"%.1f".format(gain)}倍" +
                            " / 無音継続=${silentSec}秒 / 経過=${elapsedSec}秒" +
                            " / 読み取りエラー=${readErrors}回" +
                            if (lastReadError != 0) " (直近=$lastReadError)" else "")
                }
                if (event == EVENT_WAKE && inputPeakRecent < MIN_WAKE_PEAK) {
                    // 5.0 誤検出対策: 増幅で持ち上げただけの小さい音
                    // (直近10秒ピークが小さい) では起動しない。
                    CharmRuntime.noteWakeEvent(
                        "音量が小さいので見送った (ピーク=$inputPeakRecent)")
                    WakeWordEngine.nativeReset(handle)
                } else if (event == EVENT_WAKE) {
                    CharmRuntime.noteWakeDetected()
                    CharmRuntime.noteWakeEvent("Hey Museを検出した")
                    onWake()
                    // 通話が始まるまで少し待ってから条件を再判定する。
                    // 検出器自体にも2秒の不応期がある。
                    delay(1_500)
                    WakeWordEngine.nativeReset(handle)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            CharmRuntime.setWakeStatus(
                "Hey Muse: 聞き取りでエラーが出たよ (${e.javaClass.simpleName})")
        } finally {
            if (gen == generation) CharmRuntime.setWakeListening(false)
            recordingCallback?.let { callback ->
                runCatching {
                    context.getSystemService(AudioManager::class.java)
                        ?.unregisterAudioRecordingCallback(callback)
                }
            }
            if (gen == generation) CharmRuntime.setWakeMicSilenced(null)
            audioEffects.forEach { runCatching { it.release() } }
            runCatching { record?.stop() }
            runCatching { record?.release() }
            WakeWordEngine.nativeDestroy(handle)
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
            if (gen == generation) CharmRuntime.setWakeLockHeld(false)
            // 自分で止まった場合だけ理由を表示する (refresh/stop が
            // 次の状態を書く場合はそちらを優先する)
            if (gen == generation && job?.isActive != true) {
                CharmRuntime.setWakeStatus(describeStopped())
            }
        }
    }


    // --- 5.2 日本語方式 (Vosk) ---

    /**
     * 日本語呼びかけの聞き取りループ。無音ゲート付き:
     * 静かな間は音量ピークだけ見て Vosk へ流さず、声レベルの音量を
     * 超えたら直前約0.3秒分 (プリロール) から流し始め、その後約2.5秒
     * (声が続く間は延長) だけ認識させる。無音に戻ったら最終結果を
     * 確認して reset() し、待機に戻る。
     * 認識は単語限定 (Grammar) なので、呼びかけ以外の言葉は
     * "[unk]" に落ちて誤反応しにくい。音声は端末の外に出ない。
     */
    private suspend fun listenLoopVosk(gen: Long) {
        val model = VoskWakeEngine.ensureModel(context) { message ->
            if (gen == generation) CharmRuntime.setWakeStatus(message)
        }
        if (model == null) return
        val recognizer = runCatching {
            Recognizer(model, SAMPLE_RATE.toFloat(), VoskWakeEngine.GRAMMAR)
        }.getOrNull()
        if (recognizer == null) {
            CharmRuntime.setWakeStatus("日本語ウェイク: 認識部品を起動できなかったよ")
            return
        }
        // 公式方式と同じく、閉じたまま聞き取るためCPUを起こし続ける
        val wakeLock = runCatching {
            context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "maru-charm:ja-wake")
                ?.apply { setReferenceCounted(false) }
        }.getOrNull()
        var record: AudioRecord? = null
        var recordingCallback: AudioManager.AudioRecordingCallback? = null
        var audioEffects: List<android.media.audiofx.AudioEffect> = emptyList()
        try {
            runCatching { wakeLock?.acquire() }
            if (gen == generation) {
                CharmRuntime.setWakeLockHeld(wakeLock?.isHeld == true)
            }
            record = openRecord()
            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                CharmRuntime.setWakeStatus(
                    "日本語ウェイク: マイクを開けなかったよ。他のアプリが使ってるかも")
                return
            }
            val audioManager = context.getSystemService(AudioManager::class.java)
            val sessionId = record.audioSessionId
            recordingCallback = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(
                    configs: MutableList<AudioRecordingConfiguration>?,
                ) {
                    val mine = configs?.firstOrNull {
                        it.clientAudioSessionId == sessionId
                    }
                    if (mine != null) {
                        val silenced = mine.isClientSilenced
                        if (CharmRuntime.wakeMicSilenced != silenced) {
                            CharmRuntime.setWakeMicSilenced(silenced)
                            CharmRuntime.noteWakeEvent(
                                if (silenced) "マイクが無音化された"
                                else "マイク無音化が解けた")
                        }
                    }
                }
            }
            runCatching {
                audioManager?.registerAudioRecordingCallback(
                    recordingCallback, Handler(Looper.getMainLooper()))
            }
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                CharmRuntime.setWakeStatus(
                    "日本語ウェイク: マイクの録音を始められなかったよ" +
                        " (状態=${record.recordingState})")
                return
            }
            // 公式方式と同じ方針: エコー除去/ノイズ抑制は切る、AGCは活かす
            val agc = runCatching { AutomaticGainControl.create(sessionId) }.getOrNull()
            audioEffects = listOfNotNull(
                runCatching { AcousticEchoCanceler.create(sessionId) }.getOrNull(),
                runCatching { NoiseSuppressor.create(sessionId) }.getOrNull(),
                agc,
            )
            audioEffects.forEach { runCatching { it.enabled = it === agc } }
            if (gen == generation) CharmRuntime.setWakeListening(true)
            CharmRuntime.setWakeStatus(
                "日本語ウェイク: 聞き取り中だよ「ねえミューズ」と言ってね" +
                    if (CharmRuntime.wakeChargingOnly(context)) " (充電中のみ" else " (常時" +
                    "。閉じたままでも聞き取るよ。音声は端末の外に出ないよ)")
            val buffer = ShortArray(CHUNK_FRAMES)
            // プリロール: ゲートが開く直前の音も認識へ渡す (声の頭を落とさない)
            val preRoll = ArrayDeque<Pair<ShortArray, Int>>()
            var gateUntilMs = 0L
            var lastDetectAtMs = 0L
            var inputPeakRecent = 0
            var inputPeakRecentAtMs = 0L
            var inputPeakMax = 0
            var lastDiagAtMs = 0L
            var readErrors = 0
            while (scope.isActive && job?.isActive == true) {
                if (!shouldListen()) break
                val read = record!!.read(
                    buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                if (read < 0) {
                    readErrors++
                    if (readErrors >= MAX_READ_ERRORS) {
                        CharmRuntime.setWakeStatus(
                            "日本語ウェイク: マイク読み取りが止まったよ" +
                                " (エラー=$read)。開き直すね")
                        CharmRuntime.noteWakeEvent("読み取りエラーで開き直す")
                        scope.launch {
                            delay(RESTART_DELAY_MS)
                            refresh()
                        }
                        break
                    }
                    delay(50)
                    continue
                }
                if (read == 0) {
                    delay(10)
                    continue
                }
                readErrors = 0
                var peak = 0
                for (i in 0 until read) {
                    val v = kotlin.math.abs(buffer[i].toInt())
                    if (v > peak) peak = v
                }
                val nowMs = SystemClock.elapsedRealtime()
                if (peak >= inputPeakRecent || nowMs - inputPeakRecentAtMs > 10_000) {
                    inputPeakRecent = peak; inputPeakRecentAtMs = nowMs
                }
                if (peak > inputPeakMax) inputPeakMax = peak
                if (nowMs - lastDiagAtMs > 1_000) {
                    lastDiagAtMs = nowMs
                    CharmRuntime.setWakeInputDiag(
                        inputPeakRecent, 1f, inputPeakMax, audioSourceName)
                    CharmRuntime.setWakeAudioDiag(
                        "音源=$audioSourceName / 入力ピーク直近10秒=$inputPeakRecent" +
                            " 最大=$inputPeakMax / 無音ゲート=" +
                            if (nowMs < gateUntilMs) "開" else "閉")
                }
                val gateOpen = nowMs < gateUntilMs
                if (!gateOpen && peak <= GATE_PEAK) {
                    // 無音ゲート閉: プリロールだけ保持して Vosk へは流さない
                    preRoll.addLast(buffer.copyOf(read) to read)
                    while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()
                    continue
                }
                if (!gateOpen) {
                    // 声レベルを超えた: プリロールから流し始める
                    while (preRoll.isNotEmpty()) {
                        val (chunk, len) = preRoll.removeFirst()
                        recognizer.acceptWaveForm(chunk, len)
                    }
                }
                if (peak > GATE_PEAK) gateUntilMs = nowMs + GATE_HOLD_MS
                val endpoint = recognizer.acceptWaveForm(buffer, read)
                val heard = if (endpoint) {
                    parseVoskText(recognizer.result, "text")
                } else {
                    parseVoskText(recognizer.partialResult, "partial")
                }
                if (heard.isNotEmpty()) CharmRuntime.setWakeHeard(heard)
                if (VoskWakeEngine.isWakePhrase(heard) &&
                    nowMs - lastDetectAtMs >= WAKE_REFRACTORY_MS
                ) {
                    lastDetectAtMs = nowMs
                    CharmRuntime.noteWakeDetected()
                    CharmRuntime.noteWakeEvent("日本語ウェイクを検出した ($heard)")
                    gateUntilMs = 0L
                    preRoll.clear()
                    runCatching { recognizer.reset() }
                    onWake()
                    // 通話が始まるまで少し待ってから条件を再判定する
                    delay(1_500)
                } else if (endpoint || nowMs >= gateUntilMs) {
                    // 発話の区切り / ゲート終了: 最終結果を見て待機へ戻る
                    val finalText = parseVoskText(recognizer.finalResult, "text")
                    if (finalText.isNotEmpty()) CharmRuntime.setWakeHeard(finalText)
                    if (VoskWakeEngine.isWakePhrase(finalText) &&
                        nowMs - lastDetectAtMs >= WAKE_REFRACTORY_MS
                    ) {
                        lastDetectAtMs = nowMs
                        CharmRuntime.noteWakeDetected()
                        CharmRuntime.noteWakeEvent(
                            "日本語ウェイクを検出した ($finalText)")
                        gateUntilMs = 0L
                        preRoll.clear()
                        runCatching { recognizer.reset() }
                        onWake()
                        delay(1_500)
                    } else {
                        gateUntilMs = 0L
                        runCatching { recognizer.reset() }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            CharmRuntime.setWakeStatus(
                "日本語ウェイク: 聞き取りでエラーが出たよ (${e.javaClass.simpleName})")
        } finally {
            if (gen == generation) CharmRuntime.setWakeListening(false)
            recordingCallback?.let { callback ->
                runCatching {
                    context.getSystemService(AudioManager::class.java)
                        ?.unregisterAudioRecordingCallback(callback)
                }
            }
            if (gen == generation) CharmRuntime.setWakeMicSilenced(null)
            audioEffects.forEach { runCatching { it.release() } }
            runCatching { record?.stop() }
            runCatching { record?.release() }
            runCatching { recognizer.close() }
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
            if (gen == generation) CharmRuntime.setWakeLockHeld(false)
            if (gen == generation && job?.isActive != true) {
                CharmRuntime.setWakeStatus(describeStopped())
            }
        }
    }

    /**
     * 5.4: オフライン時のローカル音声コマンド聞き取り (Vosk)。
     * 呼びかけと同じマイク経路で、コマンド語だけを単語限定で聞く。
     * 無音ゲートは使わず最大 [COMMAND_LISTEN_MS] だけ流し続ける
     * (短時間なので電池影響は小さい)。動詞まで聞き取れたら即確定し、
     * 「カメラ」「写真」だけの場合は発話の区切りか時間切れで確定する。
     */
    private suspend fun listenLoopVoskCommand(gen: Long) {
        fun finish(text: String?, voskOk: Boolean) {
            val callback = synchronized(this) {
                if (gen != generation) return
                val cb = commandCallback
                commandCallback = null
                cb
            } ?: return
            // 結果処理はメインスレッドで (従来の SpeechRecognizer と同じ)
            Handler(Looper.getMainLooper()).post { callback(text, voskOk) }
        }
        val model = VoskWakeEngine.ensureModel(context) { message ->
            if (gen == generation) CharmRuntime.setWakeStatus(message)
        }
        if (model == null) {
            finish(null, voskOk = false)
            return
        }
        val shutterMode = commandShutter
        val recognizer = runCatching {
            Recognizer(
                model, SAMPLE_RATE.toFloat(),
                if (shutterMode) VoskWakeEngine.SHUTTER_GRAMMAR
                else VoskWakeEngine.COMMAND_GRAMMAR,
            )
        }.getOrNull()
        if (recognizer == null) {
            finish(null, voskOk = false)
            return
        }
        val wakeLock = runCatching {
            context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "maru-charm:local-cmd")
                ?.apply { setReferenceCounted(false) }
        }.getOrNull()
        var record: AudioRecord? = null
        var audioEffects: List<android.media.audiofx.AudioEffect> = emptyList()
        var resultText: String? = null
        var voskOk = true
        try {
            runCatching { wakeLock?.acquire(commandListenMs + 5_000) }
            // 5.7: 直前の聞き取り (呼びかけ/前回コマンド) の
            // AudioRecord 解放を待ってから開く。すぐ開くと無音化/
            // 開けないことがあり、コマンドが拾えなかった。
            delay(250)
            if (gen != generation) return
            record = openRecord()
            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                voskOk = false
                return
            }
            val sessionId = record.audioSessionId
            val agc = runCatching { AutomaticGainControl.create(sessionId) }.getOrNull()
            audioEffects = listOfNotNull(
                runCatching { AcousticEchoCanceler.create(sessionId) }.getOrNull(),
                runCatching { NoiseSuppressor.create(sessionId) }.getOrNull(),
                agc,
            )
            audioEffects.forEach { runCatching { it.enabled = it === agc } }
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                voskOk = false
                return
            }
            if (gen == generation) CharmRuntime.setWakeListening(true)
            if (shutterMode) {
                CharmRuntime.setShutterDiag("● シャッター待ち中…「シャッター」と言ってね")
            }
            // 聞き取り開始の合図。呼びかけの直後に言い始めた言葉は
            // 拾い損ねることがあるので、この音のあとに言ってもらう。
            if (!commandQuiet) EarconPlayer.playReadyChime()
            val buffer = ShortArray(CHUNK_FRAMES)
            val deadlineMs = SystemClock.elapsedRealtime() + commandListenMs
            var lastHeard = ""
            // 5.8: 発話の区切り (endpoint) で確定した断片を積み上げる。
            // 従来は区切りが来た時点で聞き取りを終えていたため、
            // 「ライト」と「付けて」の間に区切りが入ると「ライト」
            // だけで判定に回り、ライトが反応しなかった。
            var accumulated = ""
            var lastCombined = ""
            // 5.8: シャッター待ち中のマイク入力ピーク診断と、
            // ピーク0が続いた場合の音源切り替え保険用
            var peakRecent = 0
            var lastPeakDiagAtMs = 0L
            var lastNonZeroAtMs = SystemClock.elapsedRealtime()
            var retriedVoiceRecognition = false
            while (scope.isActive && job?.isActive == true &&
                commandCallback != null &&
                SystemClock.elapsedRealtime() < deadlineMs
            ) {
                val read = record!!.read(
                    buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                if (read < 0) {
                    delay(50)
                    continue
                }
                if (read == 0) {
                    delay(10)
                    continue
                }
                var peak = 0
                for (i in 0 until read) {
                    val v = kotlin.math.abs(buffer[i].toInt())
                    if (v > peak) peak = v
                }
                if (peak > peakRecent) peakRecent = peak
                val nowMs = SystemClock.elapsedRealtime()
                if (peak > 0) lastNonZeroAtMs = nowMs
                if (shutterMode && nowMs - lastPeakDiagAtMs > 2_000) {
                    lastPeakDiagAtMs = nowMs
                    CharmRuntime.setLocalDiag(
                        "コマンド=シャッター待ち / 聞き取り中" +
                            " / 入力ピーク=$peakRecent" +
                            " / 認識=「${lastCombined.ifBlank { "なし" }}」" +
                            " / 音源=$audioSourceName")
                    // 5.9: 丸画面にも小さく出す (動いているか一目で分かる)
                    CharmRuntime.setShutterDiag(
                        "● シャッター待ち中 ピーク=$peakRecent" +
                            " 認識=「${lastCombined.ifBlank { "なし" }}」")
                    peakRecent = 0
                }
                if (shutterMode && !retriedVoiceRecognition &&
                    nowMs - lastNonZeroAtMs > 4_000
                ) {
                    // 5.8: ピーク0が続く = マイクが無音化されている疑い。
                    // 音声認識用音源 (VOICE_RECOGNITION) で開き直す保険。
                    retriedVoiceRecognition = true
                    CharmRuntime.noteWakeEvent(
                        "シャッター待ちで入力ピーク0が続いたので" +
                            "VOICE_RECOGNITIONで開き直す")
                    CharmRuntime.setLocalDiag(
                        "コマンド=シャッター待ち / 入力ピーク=0が継続" +
                            " / VOICE_RECOGNITIONで開き直す")
                    audioEffects.forEach { runCatching { it.release() } }
                    audioEffects = emptyList()
                    runCatching { record?.stop() }
                    runCatching { record?.release() }
                    delay(250)
                    if (gen != generation) return
                    record = openRecord(
                        forceSource =
                            MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    if (record == null ||
                        record!!.state != AudioRecord.STATE_INITIALIZED
                    ) {
                        voskOk = false
                        return
                    }
                    val retrySessionId = record!!.audioSessionId
                    val retryAgc = runCatching {
                        AutomaticGainControl.create(retrySessionId)
                    }.getOrNull()
                    audioEffects = listOfNotNull(
                        runCatching {
                            AcousticEchoCanceler.create(retrySessionId)
                        }.getOrNull(),
                        runCatching {
                            NoiseSuppressor.create(retrySessionId)
                        }.getOrNull(),
                        retryAgc,
                    )
                    audioEffects.forEach {
                        runCatching { it.enabled = it === retryAgc }
                    }
                    record!!.startRecording()
                    if (record!!.recordingState !=
                        AudioRecord.RECORDSTATE_RECORDING
                    ) {
                        voskOk = false
                        return
                    }
                    runCatching { recognizer.reset() }
                    accumulated = ""
                    lastCombined = ""
                    lastNonZeroAtMs = SystemClock.elapsedRealtime()
                    continue
                }
                val endpoint = recognizer.acceptWaveForm(buffer, read)
                val heard = if (endpoint) {
                    parseVoskText(recognizer.result, "text")
                } else {
                    parseVoskText(recognizer.partialResult, "partial")
                }
                // 6.5: "[unk] [unk]" のような未知語だけの結果を
                // 直近認識として残さない (正規化後に空なら捨てる)。
                if (VoskWakeEngine.normalizeHeard(heard).isNotEmpty()) {
                    lastHeard = heard
                }
                val combined = listOf(accumulated, heard)
                    .filter { it.isNotBlank() }.joinToString(" ")
                if (VoskWakeEngine.normalizeHeard(combined).isNotEmpty()) {
                    lastCombined = combined
                    CharmRuntime.setHeardText(combined)
                }
                when {
                    (if (shutterMode) {
                        VoskWakeEngine.isShutterPhrase(combined)
                    } else {
                        VoskWakeEngine.isCommandPhrase(combined)
                    }) -> {
                        resultText = combined
                        break
                    }
                    endpoint -> {
                        // 区切りで確定した断片を積み上げて聞き続ける。
                        // 「カメラ」「写真」単体だけは従来どおり
                        // 区切りで確定する (カメラ起動成功経路を守る)。
                        val segment = VoskWakeEngine.normalizeHeard(heard)
                        if (segment.isNotEmpty()) {
                            accumulated = listOf(accumulated, segment)
                                .filter { it.isNotBlank() }.joinToString(" ")
                        }
                        if (!shutterMode &&
                            (accumulated == "カメラ" || accumulated == "写真")
                        ) {
                            resultText = accumulated
                            break
                        }
                        runCatching { recognizer.reset() }
                    }
                }
            }
            if (resultText == null && lastCombined.isNotEmpty()) {
                resultText = lastCombined
            } else if (resultText == null && lastHeard.isNotEmpty()) {
                resultText = lastHeard
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 取り消し時は結果を返さない (呼び出し側が後始末する)
            throw e
        } catch (e: Throwable) {
            CharmRuntime.noteWakeEvent(
                "ローカル音声コマンドでエラー (${e.javaClass.simpleName})")
            voskOk = false
        } finally {
            if (gen == generation) CharmRuntime.setWakeListening(false)
            if (shutterMode) CharmRuntime.setShutterDiag("")
            audioEffects.forEach { runCatching { it.release() } }
            runCatching { record?.stop() }
            runCatching { record?.release() }
            runCatching { recognizer.close() }
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
        finish(resultText, voskOk)
    }

    private fun parseVoskText(json: String?, key: String): String =
        runCatching { JSONObject(json ?: "").optString(key, "").trim() }
            .getOrDefault("")

    @Volatile private var audioSourceName: String = "未定"

    /**
     * AudioRecord を開く。5.0: 実機でMICの方が入力が大きかった
     * (最大11617 対 VOICE_RECOGNITION 1163) ため、自動はMIC優先に
     * 戻した。設定で固定にも切り替えられる。
     * 形式は検出器の期待どおり 16kHz / モノラル / PCM16。
     */
    private fun openRecord(forceSource: Int? = null): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val sources = if (forceSource != null) {
            listOf(
                forceSource to
                    if (forceSource ==
                        MediaRecorder.AudioSource.VOICE_RECOGNITION
                    ) {
                        "VOICE_RECOGNITION"
                    } else {
                        "MIC"
                    },
            )
        } else when (CharmRuntime.wakeMicSource(context)) {
            2 -> listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC")
            else -> listOf(
                MediaRecorder.AudioSource.MIC to "MIC",
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION")
        }
        for ((source, name) in sources) {
            val candidate = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, SAMPLE_RATE), // 1秒分。読み遅れで落とさない
                )
            }.getOrNull()
            if (candidate != null &&
                candidate.state == AudioRecord.STATE_INITIALIZED
            ) {
                audioSourceName = name
                return candidate
            }
            runCatching { candidate?.release() }
        }
        return null
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_FRAMES = 320 // 20ms
        private const val EVENT_WAKE = 1 // ww_event_t: WW_EVENT_WAKE
        // 画面OFF/ON後に AudioRecord を開き直すまでの待ち
        private const val RESTART_DELAY_MS = 600L
        // 読み取りエラーが続いたら開き直すしきい値
        private const val MAX_READ_ERRORS = 20
        // 4.8 自動増幅: 声ピークの目標・最大倍率・ノイズ床・ソフトクリップ
        private const val TARGET_PEAK = 16000f
        // 5.2: 端末側AGCと二重になって歪みやすいため上限を20→8倍へ
        private const val MAX_GAIN = 8f
        private const val NOISE_FLOOR_PEAK = 120
        private const val SOFT_CLIP = 24000f
        // 5.0: これ未満の入力ピーク (直近10秒) では検出しても起動しない
        private const val MIN_WAKE_PEAK = 400
        // 5.2 日本語方式の無音ゲート: 声レベルと判定するピーク、
        // ゲートを開けておく時間、プリロール (20ms×15=約0.3秒)、不応期
        private const val GATE_PEAK = 600
        private const val GATE_HOLD_MS = 2_500L
        private const val PRE_ROLL_CHUNKS = 15
        private const val WAKE_REFRACTORY_MS = 2_000L
        // 5.4: ローカル音声コマンド聞き取りの方式番号と上限時間
        private const val METHOD_COMMAND = 2
        private const val COMMAND_LISTEN_MS = 9_000L
    }
}

/**
 * 5.2: Vosk 日本語モデルの保持と呼びかけ判定。
 * モデル (約99MB展開) の読み込みは重いのでプロセス内で1つだけ持ち、
 * 画面ON/OFFの開き直しでは再読み込みしない。assets/model-ja から
 * StorageService.sync で端末内へ展開する (uuid が同じ間は再コピーしない)。
 */
object VoskWakeEngine {
    /**
     * 単語限定 (Grammar) の呼びかけ候補。"[unk]" で未知語を弾く。
     * 「さくらもち」はモデルの辞書に単語として無いため「さくら もち」
     * に分けている (words.txt で確認済み)。
     */
    val PHRASES = listOf(
        "ねえ ミューズ", "ねー ミューズ", "ヘイ ミューズ",
        "ミューズ", "ねえ さくら もち",
    )
    val GRAMMAR: String =
        (PHRASES + "[unk]").joinToString(prefix = "[\"", separator = "\", \"", postfix = "\"]")

    @Volatile private var model: Model? = null

    @Synchronized
    fun ensureModel(context: Context, onStatus: (String) -> Unit): Model? {
        model?.let { return it }
        return try {
            onStatus("日本語ウェイク: モデルを準備してるよ (初回だけ少し待ってね)")
            val path = StorageService.sync(
                context.applicationContext, "model-ja", "vosk")
            Model(path).also { model = it }
        } catch (e: Throwable) {
            onStatus(
                "日本語ウェイク: モデルを読み込めなかったよ" +
                    " (${e.javaClass.simpleName}: ${e.message ?: ""})")
            null
        }
    }

    /**
     * 5.4: オフライン時のローカル音声コマンド候補 (単語限定)。
     * 単語はすべてモデルの辞書 (words.txt) にあることを確認済み。
     * 判定自体は LocalCommandParser が行うので、ここは聞き取りの
     * 候補を絞るだけ。
     */
    // 5.8: 決まった言い方 (フレーズ) ではなく単語単位で聞く。
    // フレーズ限定だと「ライト」と「付けて」の間に区切りや [unk] が
    // 入っただけで候補から外れ、ライト/シャッターが反応しなかった
    // (実機5.7機内モード)。単語単位なら語順の揺れや [unk] 混じり
    // でも単語が拾え、判定は LocalCommandParser が吸収する。
    // 単語はすべてモデルの辞書 (words.txt) にあることを確認済み。
    // 5.8: 通常コマンドとシャッター待ちの文法を完全分離する。
    // 通常側に「シャッター」「撮って」「閉じて」「やめて」を入れると、
    // プレビュー前の言葉やノイズで誤確定したり、逆に候補が多すぎて
    // 本命の単語が拾えなくなったりするため。
    val COMMAND_WORDS = listOf(
        "ライト", "電気", "つけて", "付けて", "消して", "けして",
        "点灯", "消灯", "オン", "オフ",
        "カメラ", "起動", "写真",
    )
    val COMMAND_GRAMMAR: String =
        (COMMAND_WORDS + "[unk]")
            .joinToString(prefix = "[\"", separator = "\", \"", postfix = "\"]")

    /**
     * 5.8: プレビュー中のシャッター待ち専用文法。
     * 6.5: 単独の「はい」「切って」は入れない。LocalCommandParser
     * 側では単独だと NONE になるのに、ここで即確定すると
     * 「はいチーズ」「シャッター切って」の途中で誤確定して
     * 撮影できずやり直しになるため。「チーズ」「シャッター」
     * 「撮って」で十分拾える。
     */
    val SHUTTER_WORDS = listOf(
        "シャッター", "撮って", "撮る", "撮影", "チーズ",
        "閉じて", "やめて", "戻る", "終わり",
    )
    val SHUTTER_GRAMMAR: String =
        (SHUTTER_WORDS + "[unk]")
            .joinToString(prefix = "[\"", separator = "\", \"", postfix = "\"]")

    /**
     * 認識結果の正規化。空白の揺れを吸収し、未知語 "[unk]" の
     * トークンを落とす (5.6)。Vosk は "[unk] シャッター" のように
     * ノイズや前の語へ [unk] をくっつけて返すことがあり、そのまま
     * 完全一致で比べると即確定できず反応しづらくなるため。
     */
    fun normalizeHeard(heard: String): String =
        heard.replace(Regex("[\\s　]+"), " ").trim()
            .split(" ")
            .filter { it.isNotEmpty() && it != "[unk]" }
            .joinToString(" ")

    /**
     * 5.4: 動詞まで聞き取れたコマンドか (即確定してよいか)。
     * 「カメラ」「写真」だけの部分結果では確定せず、続きを待つ。
     * 5.6: 1語コマンドも2語コマンドと同じ末尾一致に緩和した
     * ([unk] は正規化で落とすので "[unk] シャッター" でも確定する)。
     */
    fun isCommandPhrase(heard: String): Boolean {
        val tokens = normalizeHeard(heard).split(" ")
            .filter { it.isNotEmpty() }.toSet()
        if (tokens.isEmpty()) return false
        val light = "ライト" in tokens || "電気" in tokens
        val lightVerb = tokens.any {
            it in setOf(
                "つけて", "付けて", "消して", "けして",
                "点灯", "消灯", "オン", "オフ",
            )
        }
        if (light && lightVerb) return true
        if ("カメラ" in tokens && "起動" in tokens) return true
        // 「カメラ」「写真」単体は確定せず続きを待つ
        // (区切りが来たら聞き取り側が確定する)
        return false
    }

    /** 5.8: シャッター待ち専用の即確定判定 (通常コマンドとは分離)。 */
    fun isShutterPhrase(heard: String): Boolean {
        val tokens = normalizeHeard(heard).split(" ")
            .filter { it.isNotEmpty() }.toSet()
        return tokens.any { it in SHUTTER_WORDS }
    }

    /** 認識結果が呼びかけか (空白の揺れと [unk] を吸収して比べる)。 */
    fun isWakePhrase(heard: String): Boolean {
        val normalized = normalizeHeard(heard)
        if (normalized.isEmpty()) return false
        return PHRASES.any { normalized == it || normalized.endsWith(" $it") }
    }
}
