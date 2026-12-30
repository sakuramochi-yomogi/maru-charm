package jp.maruclaude.charm

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * オフラインでも使えるローカル音声コマンド (3.3)。
 *
 * Hey Muse 検出後、Museへ接続できていない (オフライン/接続が遅い) ときは
 * 通話開始を待たず、端末内の音声認識で短いコマンドだけを聞き取る。
 * 「ライト付けて/消して」「カメラ起動」「写真撮って/シャッター」を
 * 端末の中だけで処理するので、ネットワークが無くても動く。
 * 接続できているときは従来どおり通話を始める (通常通話を壊さない)。
 * オンラインでカメラを使いたい場合は Muse 側のコマンド
 * (camera.open / camera.shutter) 経由で同じローカル保存に回る。
 *
 * 認識は端末内認識 (on-device、Android 12+) を優先し、使えない/失敗した
 * 場合は通常の SpeechRecognizer にオフライン優先指定で落とす。
 * 認識した言葉は画面表示とコマンド判定だけに使い、診断・ログには
 * 本文を残さない (コマンド種別と結果だけ)。
 */
enum class LocalCommand {
    TORCH_ON, TORCH_OFF, CAMERA_OPEN, PHOTO_NOW, SHUTTER, CLOSE, NONE,
}

object LocalCommandParser {
    /** 空白・句読点を落として判定しやすくする。 */
    private fun normalize(text: String): String =
        text.lowercase().replace("[unk]", "")
            .replace(Regex("[\\s　、。,.!?！？「」『』・ー〜~]"), "")

    /**
     * 聞き取れた言葉からコマンドを判定する。
     * inCameraPreview=true のときは「撮って」等をシャッターとして扱い、
     * 「閉じて/戻る/やめる」でプレビューを閉じる。
     */
    fun parse(text: String, inCameraPreview: Boolean = false): LocalCommand {
        val t = normalize(text)
        if (t.isEmpty()) return LocalCommand.NONE

        val lightWord = listOf("ライト", "懐中電灯", "フラッシュ", "電気", "あかり", "明かり")
            .any { t.contains(it) }
        val onWord = listOf(
            "付けて", "つけて", "点けて", "つけてください", "オン", "on",
            "明るく", "点灯", "付けてほしい",
        ).any { t.contains(it) }
        val offWord = listOf(
            "消して", "けして", "消してください", "オフ", "off", "消灯",
        ).any { t.contains(it) }
        if (lightWord && offWord) return LocalCommand.TORCH_OFF
        if (lightWord && onWord) return LocalCommand.TORCH_ON

        if (inCameraPreview) {
            if (listOf("閉じて", "戻る", "やめる", "やめて", "終わり", "キャンセル")
                    .any { t.contains(it) }
            ) return LocalCommand.CLOSE
            if (listOf(
                    "シャッター", "撮って", "とって", "撮影", "はいチーズ",
                    "チーズ", "パシャ", "撮る", "写真",
                ).any { t.contains(it) }
            ) return LocalCommand.SHUTTER
            return LocalCommand.NONE
        }

        val cameraWord = t.contains("カメラ")
        val photoWord = listOf("写真", "シャッター", "撮影").any { t.contains(it) }
        val shootWord = listOf("撮って", "とって", "撮る", "撮影して", "パシャ")
            .any { t.contains(it) }
        // 「写真撮って」「シャッター切って」は開いてすぐ撮る
        if (photoWord && (shootWord || t.contains("切って") || t.contains("シャッター"))) {
            return LocalCommand.PHOTO_NOW
        }
        if (cameraWord && shootWord) return LocalCommand.PHOTO_NOW
        if (cameraWord) return LocalCommand.CAMERA_OPEN
        if (photoWord) return LocalCommand.CAMERA_OPEN
        return LocalCommand.NONE
    }
}

/**
 * 1回だけ聞き取る音声認識。メインスレッドで使うこと。
 * 結果は (聞き取れた言葉 or null, エラーコード or 0, 端末内認識か) で返す。
 * タイムアウトしたらキャンセルしてエラー扱いで返す (無言で止まらない)。
 */
class LocalVoiceListener(
    private val context: Context,
    private val timeoutMs: Long = 7_000,
    private val onPartial: (String) -> Unit = {},
    private val onResult: (text: String?, errorCode: Int, onDevice: Boolean) -> Unit,
) {
    private var recognizer: SpeechRecognizer? = null
    private var finished = false
    private var triedFallback = false
    private var usingOnDevice = false
    private val handler = Handler(Looper.getMainLooper())
    private val timeoutRunnable = Runnable {
        finish(null, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
    }

    fun start() {
        if (finished) return
        val onDeviceAvailable = runCatching {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        }.getOrDefault(false)
        if (!onDeviceAvailable &&
            !SpeechRecognizer.isRecognitionAvailable(context)
        ) {
            finish(null, SpeechRecognizer.ERROR_CLIENT)
            return
        }
        startInternal(preferOnDevice = onDeviceAvailable)
        handler.postDelayed(timeoutRunnable, timeoutMs)
    }

    private fun startInternal(preferOnDevice: Boolean) {
        usingOnDevice = preferOnDevice
        val rec = runCatching {
            if (preferOnDevice) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        }.getOrNull()
        if (rec == null) {
            if (preferOnDevice && !triedFallback) {
                triedFallback = true
                startInternal(preferOnDevice = false)
            } else {
                finish(null, SpeechRecognizer.ERROR_CLIENT)
            }
            return
        }
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    finish(text, 0)
                } else {
                    finish(null, SpeechRecognizer.ERROR_NO_MATCH)
                }
            }

            override fun onError(error: Int) {
                // 端末内認識が言語未対応などで失敗したら、通常認識へ
                // 一度だけ落とす (オフライン優先指定付き)。
                if (usingOnDevice && !triedFallback && !finished &&
                    error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT &&
                    error != SpeechRecognizer.ERROR_NO_MATCH
                ) {
                    triedFallback = true
                    runCatching { recognizer?.destroy() }
                    recognizer = null
                    startInternal(preferOnDevice = false)
                    return
                }
                finish(null, error)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) onPartial(text)
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // ネットワークが無い状態でも端末内の認識で済ませる指定。
            // 端末内認識エンジンではこの指定自体が不要だが害はない。
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                1_200L,
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                900L,
            )
        }
        runCatching { rec.startListening(intent) }
            .onFailure { finish(null, SpeechRecognizer.ERROR_CLIENT) }
    }

    fun cancel() {
        if (finished) return
        finished = true
        handler.removeCallbacks(timeoutRunnable)
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun finish(text: String?, errorCode: Int) {
        if (finished) return
        finished = true
        handler.removeCallbacks(timeoutRunnable)
        runCatching { recognizer?.destroy() }
        recognizer = null
        onResult(text, errorCode, usingOnDevice)
    }

    companion object {
        /** エラーコードを平易な文言にする (診断・画面表示用)。 */
        fun errorLabel(errorCode: Int): String = when (errorCode) {
            0 -> "なし"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ネットワーク待ち時間切れ"
            SpeechRecognizer.ERROR_NETWORK -> "ネットワークエラー"
            SpeechRecognizer.ERROR_AUDIO -> "マイクのエラー"
            SpeechRecognizer.ERROR_SERVER -> "認識サーバーのエラー"
            SpeechRecognizer.ERROR_CLIENT -> "認識を使えなかった"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "声が聞こえなかった"
            SpeechRecognizer.ERROR_NO_MATCH -> "聞き取れなかった"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "認識が混んでいた"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "マイク許可不足"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "日本語の端末内認識が未対応"
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "日本語の認識データが無い"
            else -> "エラー$errorCode"
        }
    }
}
