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

/**
 * Hey Muse ウェイクワード検出 (2.4 試作、2.5で読み込み修正、
 * 2.6で閉じたまま聞き取れるよう起床維持などを追加)。
 *
 * 公式 muse-gadget-sdk のランナー (microfrontend + int8 MixedNet モデル
 * hey_muse.pte、Apache-2.0) を NDK で Android 向けにビルドした
 * libmaru_wake.so を JNI で呼ぶ。検出はすべて端末内で行い、検出前の
 * 音声は保存も送信もしない (AudioRecord のバッファをそのまま捨てる)。
 *
 * 感度は公式モデルの3段階: 0=低 (cutoff 0.26) / 1=標準 (0.22) /
 * 2=高 (0.13)。公式評価 (合成音声) では標準で検出率約74%、
 * 誤検出は約0.4回/時。実声での評価は未測定と公式に明記されている。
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
    // 開き直しの世代。古いループの後始末が新しい聞き取り状態を
    // 上書きしないようにする。
    @Volatile private var generation: Long = 0

    /** 設定や状態が変わったときに呼ぶ。条件を満たせば聞き取りを始める。 */
    @Synchronized
    fun refresh() {
        val sensitivity = CharmRuntime.wakeSensitivity(context)
        val shouldRun = shouldListen()
        if (shouldRun && job?.isActive == true && sensitivity == sensitivityInUse) {
            return
        }
        stopInternal()
        if (!shouldRun) {
            CharmRuntime.setWakeStatus(describeStopped())
            return
        }
        sensitivityInUse = sensitivity
        val gen = ++generation
        job = scope.launch(Dispatchers.IO) { listenLoop(sensitivity, gen) }
    }

    @Synchronized
    fun stop() {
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
    }

    private fun shouldListen(): Boolean {
        if (!CharmRuntime.wakeEnabled(context)) return false
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        // 通話中・写真質問中はマイクを競合させない
        if (CharmRuntime.inCall || CharmRuntime.photoBusy) return false
        if (CharmRuntime.wakeChargingOnly(context) && !isCharging()) return false
        return true
    }

    private fun describeStopped(): String = when {
        !CharmRuntime.wakeEnabled(context) -> "Hey Muse: OFFだよ"
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED ->
            "Hey Muse: マイクの許可がいるよ。メイン画面で許可してね"
        CharmRuntime.inCall -> "Hey Muse: 通話中は止めてるよ"
        CharmRuntime.photoBusy -> "Hey Muse: 写真質問中は止めてるよ"
        CharmRuntime.wakeChargingOnly(context) && !isCharging() ->
            "Hey Muse: 充電中だけ聞き取る設定だよ (いまは充電してないよ)"
        else -> "Hey Muse: 止まってるよ"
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
            val startedAtMs = lastNonZeroAtMs
            while (scope.isActive && job?.isActive == true) {
                // 条件が崩れたら (通話開始・充電終了など) すぐ止める
                if (!shouldListen()) break
                // 非ブロッキング読み取り: 画面OFFで読み取りが止まっても
                // 条件判定と停止が効くようにする
                val read = record.read(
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
                val event = WakeWordEngine.nativeFeed(handle, buffer, read)
                // スコアと読み取り統計は診断用に間引いて反映する
                val now = System.currentTimeMillis()
                if (now - lastScoreShownAt > 1_000) {
                    lastScoreShownAt = now
                    CharmRuntime.setWakeScores(
                        WakeWordEngine.nativeLastScore(handle),
                        WakeWordEngine.nativePeakScore(handle),
                    )
                    val elapsedSec =
                        (SystemClock.elapsedRealtime() - startedAtMs) / 1000
                    val silentSec =
                        (SystemClock.elapsedRealtime() - lastNonZeroAtMs) / 1000
                    CharmRuntime.setWakeAudioDiag(
                        "音源=$audioSourceName / 読み取り=${totalFrames}フレーム" +
                            " (無音=${zeroFrames}) / 直近ピーク=$peak" +
                            " / 無音継続=${silentSec}秒 / 経過=${elapsedSec}秒" +
                            " / 読み取りエラー=${readErrors}回" +
                            if (lastReadError != 0) " (直近=$lastReadError)" else "")
                }
                if (event == EVENT_WAKE) {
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

    @Volatile private var audioSourceName: String = "未定"

    /**
     * AudioRecord を開く。音源は素のマイク (MIC) を優先する。
     * VOICE_RECOGNITION は端末によって画面OFF時に処理・無音化の対象に
     * なる場合があり、公式モデルも素のマイク入力で学習されているため。
     * 開けなければ VOICE_RECOGNITION へ落とす。
     */
    private fun openRecord(): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        for ((source, name) in listOf(
            MediaRecorder.AudioSource.MIC to "MIC",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
        )) {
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
    }
}
