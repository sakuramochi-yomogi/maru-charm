package jp.maruclaude.charm

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.audio.AndroidPcm24kTrack
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.LiveReplies
import jp.nuits.muse.protocol.LiveUsers
import jp.nuits.muse.protocol.subscribeChat
import jp.nuits.muse.protocol.RealtimeCall
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.protocol.withCallSession
import jp.nuits.muse.rtc.RealtimeVideoCall
import jp.nuits.muse.rtc.VideoCallEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Phase 2/3 リアルタイム音声/動画通話。動画モードでは RealtimeVideoCall +
 * AndroidH264SurfaceDecoder でアバター映像を丸画面へ直接描く (字幕は来ない)。
 * echo-muse の CallCoordinator / AudioCaptureLoop 相当を丸画面向けに簡略化したもの。
 * - 通話専用の未登録接続 (withCallSession) を使うので、常駐の制御接続とは別。
 * - マイクは AndroidMic24kCapture (24kHz PCM16LE)、再生は AndroidPcm24kTrack。
 * - 割り込み (barge-in) は RealtimeVoiceCall 内部のゲートが発話検知で再生を止める。
 * - 字幕は TranscriptDelta/Done をためて CharmRuntime へ。ログには出さない。
 */
class CallController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private var job: Job? = null
    private var subtitleJob: Job? = null
    @Volatile private var call: RealtimeCall? = null
    private val responses = linkedMapOf<String, String>()
    private var anonymous = 0L

    val active: Boolean get() = job?.isActive == true || CharmRuntime.inCall

    fun toggle() {
        if (active) hangup("user_hangup") else start()
    }

    fun start() {
        if (active) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            CharmRuntime.setCall(
                CharmRuntime.CallPhase.IDLE,
                "マイクの許可がいるよ。本体を開いてメイン画面で許可してね",
            )
            return
        }
        val store = CharmRuntime.store(context)
        val pairing = runCatching { store.loadPairing() }.getOrNull()
        val vmId = CharmRuntime.gadgetService?.session?.vmId
        if (pairing == null) {
            CharmRuntime.setCall(CharmRuntime.CallPhase.IDLE, "未登録だよ。メイン画面でサインインしてね")
            return
        }
        if (CharmRuntime.connState != CharmRuntime.ConnState.CONNECTED || vmId.isNullOrBlank()) {
            // 常駐側のトークン更新・再接続と通話開始を直列化する。
            // refreshトークンは単回使用のため、接続が安定してから通話用接続を開く。
            CharmRuntime.ensureConnected(context, force = true)
            CharmRuntime.setCall(
                CharmRuntime.CallPhase.IDLE,
                "まだ接続中だよ。リングが緑になったらもう一度タップしてね",
            )
            return
        }
        responses.clear(); anonymous = 0
        CharmRuntime.setTranscript("")
        CharmRuntime.setUserTranscript("")
        CharmRuntime.clearMicLevel()
        CharmRuntime.setHangupSeconds(0)
        CharmRuntime.setCall(CharmRuntime.CallPhase.CONNECTING, "通話をつないでるよ…")
        EarconPlayer.playWakeChime()
        startSubtitleSubscription()
        job = scope.launch {
            var mic: AndroidMic24kCapture? = null
            var track: AndroidPcm24kTrack? = null
            try {
                val silenceTimer = CallSilenceTimer { seconds ->
                    CharmRuntime.setHangupSeconds(seconds)
                }
                val useVideo = CharmRuntime.videoModeEnabled(context)
                if (useVideo) CharmRuntime.resetLiveVideo()
                store.withCallSession(vmId) { session ->
                    val realtimeCall: RealtimeCall = if (useVideo) {
                        RealtimeVideoCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            // 写真質問と同じ専用サブチャットで会話する (1.5)。
                            // 以前は通話だけメインチャットで、写真の文脈と噛み合わなかった。
                            threadId = CharmRuntime.chatSessionId(context),
                            videoSink = CharmRuntime.h264Decoder,
                            halfDuplex = CharmRuntime.halfDuplexEnabled(context),
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = 300.0,
                            onEvent = { event -> onVideoEvent(event) },
                        )
                    } else {
                        RealtimeVoiceCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            silenceTimer = silenceTimer,
                            threadId = CharmRuntime.chatSessionId(context),
                            screen = true,
                            halfDuplex = CharmRuntime.halfDuplexEnabled(context),
                            overallTimeoutSec = 300.0,
                            onEvent = { event -> onEvent(event, silenceTimer) },
                        )
                    }
                    call = realtimeCall
                    if (realtimeCall is RealtimeVideoCall) {
                        CharmRuntime.onVideoSurfaceAttached =
                            { realtimeCall.requestKeyframe() }
                    }
                    mic = AndroidMic24kCapture()
                    track = AndroidPcm24kTrack()
                    realtimeCall.run(mic!!, track!!)
                }
                CharmRuntime.setCall(CharmRuntime.CallPhase.IDLE, "通話を終わったよ")
            } catch (e: CancellationException) {
                CharmRuntime.setCall(CharmRuntime.CallPhase.IDLE, "通話を終わったよ")
                throw e
            } catch (e: Throwable) {
                CharmRuntime.setCall(
                    CharmRuntime.CallPhase.IDLE,
                    "通話でエラーが出たよ (${e.javaClass.simpleName})。もう一度タップしてみてね",
                )
            } finally {
                subtitleJob?.cancel(); subtitleJob = null
                CharmRuntime.clearMicLevel()
                call = null
                CharmRuntime.onVideoSurfaceAttached = null
                CharmRuntime.resetLiveVideo()
                runCatching { mic?.close() }
                runCatching { track?.close() }
                EarconPlayer.playEndChime()
            }
        }
    }


    /**
     * 1.8: 自分の発話とMuse返答の字幕を、専用サブチャットの購読から拾う。
     * リアルタイム通話のイベントにはユーザー発話テキストが来ず、動画モードは
     * 字幕イベント自体が無いため、常駐セッションで /chat/subscribe を裏で開き
     * LiveUsers / LiveReplies で両方を下部ピルへ出す。
     * 購読開始直後の過去イベント再生を拾わないよう、開いてから2秒は無視する。
     * 失敗しても通話自体は止めない (診断に状態だけ残す)。
     */
    private fun startSubtitleSubscription() {
        subtitleJob?.cancel()
        val session = CharmRuntime.gadgetService?.session
        if (session?.isReadyAndOpen != true) {
            CharmRuntime.setSubtitleDiag("購読できなかったよ (常駐接続なし)")
            return
        }
        val sessionId = CharmRuntime.chatSessionId(context)
        val liveUsers = LiveUsers(sessionId)
        val liveReplies = LiveReplies(sessionId)
        var openedAtMs = Long.MAX_VALUE
        val video = CharmRuntime.videoModeEnabled(context)
        subtitleJob = scope.launch {
            var userCount = 0
            var replyCount = 0
            var ignored = 0
            try {
                CharmRuntime.setSubtitleDiag("購読を開始してるよ…")
                session.subscribeChat(sessionId, onOpen = {
                    openedAtMs = System.currentTimeMillis()
                    CharmRuntime.setSubtitleDiag("購読中 (自分の発話=0件 / 返答=0件)")
                }) { event ->
                    // 購読開始直後の再生イベントは過去の会話なので拾わない
                    if (System.currentTimeMillis() - openedAtMs < 2_000) {
                        ignored++
                        return@subscribeChat
                    }
                    val users = liveUsers.feed(event)
                    if (users.isNotEmpty()) {
                        userCount += users.size
                        CharmRuntime.setUserTranscript(users.last().takeLast(120))
                        // 4.5: 音声で会話終了。通話中はマイクを通話が
                        // 使っているため端末内認識は並行できない。代わりに
                        // 字幕購読で届く自分の発話から終了の言葉を拾う。
                        // Muse側の call.hangup コマンドとも二重に効くが、
                        // hangup は冪等なので問題ない。
                        if (CharmRuntime.inCall &&
                            users.any { isHangupPhrase(it) }) {
                            CharmRuntime.setLocalDiag(
                                "コマンド=会話終了 / 結果=通話終了 / 認識=字幕購読")
                            hangup("voice_hangup")
                        }
                    }
                    val reply = liveReplies.feed(event)
                    if (reply != null && reply.text.isNotBlank()) {
                        replyCount++
                        // 音声モードは通話イベントの字幕を優先し、
                        // 動画モード (字幕イベントなし) は購読の返答を出す
                        if (video) CharmRuntime.setTranscript(reply.text.takeLast(240))
                    }
                    if (users.isNotEmpty() || reply != null) {
                        CharmRuntime.setSubtitleDiag(
                            "購読中 (自分の発話=${userCount}件 / 返答=${replyCount}件" +
                                " / 開始直後の再生を無視=${ignored}件)")
                    }
                }
                CharmRuntime.setSubtitleDiag(
                    "購読が終わったよ (自分の発話=${userCount}件 / 返答=${replyCount}件)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                CharmRuntime.setSubtitleDiag(
                    "購読でエラー (${e.javaClass.simpleName})。" +
                        "自分の発話=${userCount}件 / 返答=${replyCount}件")
            }
        }
    }


    /**
     * 自分の発話が通話終了の合図か (4.5)。誤爆を避けるため、
     * 短い発話の末尾が終了フレーズのときだけ true にする
     * (「会話終了って言ったらどうなる？」のような言及では切らない)。
     * 本文は診断・ログに出さない。
     */
    private fun isHangupPhrase(text: String): Boolean {
        val t = text.lowercase()
            .replace(Regex("[\\s　、。,.!?！？「」『』・ー〜~]"), "")
        if (t.isEmpty() || t.length > 24) return false
        val phrases = listOf(
            "会話を終了して", "通話を終了して",
            "会話を終わりにして", "通話を終わりにして",
            "会話終了して", "通話終了して",
            "会話を終了", "通話を終了",
            "会話終了", "通話終了",
            "会話終わり", "通話終わり",
            "会話おしまい", "おしまいにしよう", "おしまいにして",
            "電話を切って", "電話切って",
            "通話を切って", "通話切って", "会話を切って",
            // 5.2: 単体の「おしまい」は誤爆しやすいので外した
            // (「会話おしまい」等の明確な表現だけ残す)
        )
        return phrases.any { t == it || t.endsWith(it) }
    }

    fun hangup(reason: String = "user_hangup") {
        val current = call
        if (current != null) {
            // 終了通知が通るまで transport は生かす (echo-muse と同じ方針)
            current.requestHangup(reason)
            CharmRuntime.setCall(CharmRuntime.CallPhase.IDLE, "通話を終わってるよ…")
        } else {
            job?.cancel()
            CharmRuntime.setCall(CharmRuntime.CallPhase.IDLE, "通話を終わったよ")
        }
    }

    fun bargeIn() {
        val current = call ?: return
        scope.launch { runCatching { current.bargeIn() } }
    }

    private fun onVideoEvent(event: VideoCallEvent) {
        if (!CharmRuntime.inCall) return
        when (event) {
            is VideoCallEvent.Connected -> {
                EarconPlayer.playReadyChime()
                CharmRuntime.setCall(CharmRuntime.CallPhase.LISTENING, "話してね")
            }
            is VideoCallEvent.AudioLevel -> {
                CharmRuntime.setMicLevel(event.micRms)
                when {
                event.speaking -> CharmRuntime.setCallPhase(CharmRuntime.CallPhase.SPEAKING)
                CharmRuntime.callPhase == CharmRuntime.CallPhase.SPEAKING ->
                    CharmRuntime.setCallPhase(CharmRuntime.CallPhase.LISTENING)
                }
            }
            is VideoCallEvent.VideoFrame -> Unit // サイズはデコーダ側で記録
        }
    }

    private fun onEvent(event: VoiceCallEvent, silenceTimer: CallSilenceTimer) {
        if (!CharmRuntime.inCall) return
        when (event) {
            is VoiceCallEvent.Ready -> {
                EarconPlayer.playReadyChime()
                CharmRuntime.setCall(CharmRuntime.CallPhase.LISTENING, "話してね")
            }
            is VoiceCallEvent.WorkingChanged -> {
                if (event.working && CharmRuntime.callPhase != CharmRuntime.CallPhase.SPEAKING) {
                    CharmRuntime.setCallPhase(CharmRuntime.CallPhase.THINKING)
                } else if (!event.working &&
                    CharmRuntime.callPhase == CharmRuntime.CallPhase.THINKING
                ) {
                    CharmRuntime.setCallPhase(CharmRuntime.CallPhase.LISTENING)
                }
            }
            is VoiceCallEvent.TranscriptDelta -> {
                val text = updateTranscript(event.responseId, sanitize(event.text), final = false)
                silenceTimer.reply(text.takeLast(32))
                CharmRuntime.setTranscript(text)
                CharmRuntime.setCallPhase(CharmRuntime.CallPhase.SPEAKING)
            }
            is VoiceCallEvent.TranscriptDone -> {
                val cleaned = sanitize(event.text)
                if (cleaned.isNotEmpty()) {
                    silenceTimer.reply(cleaned)
                    CharmRuntime.setTranscript(
                        updateTranscript(event.responseId, cleaned, final = true))
                }
            }
            is VoiceCallEvent.AudioLevel -> {
                CharmRuntime.setMicLevel(event.micRms)
                when {
                    event.speaking -> CharmRuntime.setCallPhase(CharmRuntime.CallPhase.SPEAKING)
                    CharmRuntime.callPhase == CharmRuntime.CallPhase.SPEAKING ->
                        CharmRuntime.setCallPhase(CharmRuntime.CallPhase.LISTENING)
                }
            }
            is VoiceCallEvent.PlaybackFlushed ->
                CharmRuntime.setCallPhase(CharmRuntime.CallPhase.LISTENING)
            else -> Unit
        }
    }

    private fun updateTranscript(id: String?, text: String, final: Boolean): String {
        val key = id?.let { "id:$it" } ?: "anonymous:$anonymous"
        responses[key] = (if (final) text else responses[key].orEmpty() + text).takeLast(2400)
        if (id == null && final) anonymous++
        while (responses.size > 1 && responses.values.drop(1).sumOf { it.length + 2 } >= 2400) {
            responses.remove(responses.keys.first())
        }
        return responses.values.joinToString("\n\n").takeLast(2400)
    }

    private fun sanitize(raw: String): String = buildString(raw.length) {
        for (ch in raw) if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
    }
}
