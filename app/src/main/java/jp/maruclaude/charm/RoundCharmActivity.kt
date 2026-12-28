package jp.maruclaude.charm

import android.Manifest
import android.app.Activity
import android.app.ActivityOptions
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Build
import android.os.HandlerThread
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale
import java.io.ByteArrayOutputStream
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Surface
import android.view.TextureView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import jp.nuits.muse.protocol.AvatarAssets
import java.io.File

/**
 * 466x466 丸画面。同期した自分のアバターを円形クリップで全面表示し、
 * 外周に接続状態のステータスリングを描く(Phase 1)。
 * 待機動画(idleClip)があればループ再生、無ければ静止画、それも無ければ案内文。
 */
class RoundCharmActivity : Activity() {
    private lateinit var stillView: ImageView
    private lateinit var videoView: TextureView
    private lateinit var liveVideoView: TextureView
    private var liveSurface: Surface? = null
    private lateinit var messageView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var callStatusView: TextView
    private var sensorManager: SensorManager? = null
    private var faceDownSince = 0L
    private lateinit var ringView: StatusRingView
    private lateinit var rootView: FrameLayout
    private lateinit var maskView: CircleMaskView
    // ライブ映像の余白を埋める色(映像の端からサンプリング)。初期値は淡い色
    private var backdropColor: Int = Color.rgb(250, 246, 244)
    private var lastBackdropSampleAt = 0L
    private var sampledStillKey: String? = null
    // 2.1: 静止画の色は専用キャッシュで返す (1.9まではキー一致で現在の
    // backdropColorを返し、古い色で固定されることがあった)。
    private var sampledStillColor: Int? = null
    private var player: MediaPlayer? = null
    private var playingFile: File? = null
    // 1.7: 同じパスでもアバター再同期で中身が差し替わるため、更新時刻と
    // サイズまで含めて「同じ動画か」を判定する。パスだけで判定すると、
    // 差し替え後に古い/壊れた再生のまま止まって見える。
    private var playingFileKey: String? = null
    private var avatarSurface: Surface? = null
    private var playerPrepared = false
    private var playerState = "停止"
    private var playerKind = "-"
    private var playerRestartCount = 0
    private var playerErrorCount = 0
    private var playerRetryAt = 0L
    private var lastPlayerPosition = -1
    private var lastPlayerPositionAt = 0L
    private var lastPlayerHealthAt = 0L
    private var watchdogTicks = 0
    // Handlerは1つ作って使い回す (毎秒生成しない。Gemini再監査)
    private val mainHandler = Handler(Looper.getMainLooper())
    // 2.2: 音量下は短押し=音量調整 (カメラプレビュー中だけシャッター)、
    // 長押し=カメラ起動/戻る。短押しと長押しを分けるため押下を少し預かる。
    private var volumeDownPressed = false
    private var volumeDownLongHandled = false
    private val volumeDownLongPress = Runnable {
        if (!volumeDownPressed || volumeDownLongHandled) return@Runnable
        volumeDownLongHandled = true
        vibrateShort()
        when {
            cameraMode != CameraMode.OFF || CharmRuntime.photoBusy ||
                CharmRuntime.photoFailed ||
                CharmRuntime.photoReply.isNotEmpty() -> closePhotoUi()
            !CharmRuntime.inCall -> openCameraMode()
            else -> Unit
        }
    }
    private val playerWatchdog = object : Runnable {
        override fun run() {
            if (!resumed) return
            // 丸画面表示中だけ1秒ごとに見張る。画面OFF(onPause)で止める。
            showAssets(CharmRuntime.avatarAssets)
            watchdogTicks++
            if (watchdogTicks % 5 == 0) recordDiagnostics()
            mainHandler.postDelayed(this, 1000)
        }
    }
    private var surfaceReady = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var videoRotation = 0
    // 1.9: 表示の安定化。同じtransformを何度も適用しない (冪等化)、
    // サイズ不明の瞬間に恒等変換へ戻さない (潰れまんじゅう/アップ・引きの
    // 点滅対策)、クリップごとの動画サイズを覚えて最初のフレームから当てる。
    private var appliedVideoTransformKey: String? = null
    private var appliedLiveTransformKey: String? = null
    private var videoScaleX = 1f
    private var videoScaleY = 1f
    private var transformApplyCount = 0
    private var transformSkipCount = 0
    private val clipSizeCache = mutableMapOf<String, Pair<Int, Int>>()
    private var lastLiveVideoWidth = 0
    private var lastLiveVideoHeight = 0
    private var cachedStillKey: String? = null
    private var cachedStillBitmap: Bitmap? = null
    private var wasInCall = false
    private var hangupRedrawPending = false
    private var launchRoute = "direct"
    // --- カメラで見せながら質問 (1.0) ---
    private enum class CameraMode { OFF, PREVIEW, ASKING }
    private var cameraMode = CameraMode.OFF
    private lateinit var cameraView: TextureView
    private lateinit var photoView: ImageView
    private lateinit var photoReplyView: TextView
    private lateinit var noticeView: TextView
    private lateinit var backButton: TextView
    private lateinit var torchButton: TextView
    private lateinit var retryButton: TextView
    private lateinit var heardView: TextView
    private lateinit var micView: TextView
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var cameraSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var sensorOrientation = 0
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var lastSpokenReply = ""
    private var resumed = false
    private var faceDownRegistered = false

    private val runtimeListener: () -> Unit = {
        runOnUiThread { if (::ringView.isInitialized) refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 2.6: Hey Muse 検出時にロック画面の上へ丸画面を出し、画面も点ける
        // (マニフェストの showWhenLocked / turnScreenOn と二重に指定する)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        launchRoute = intent?.getStringExtra(EXTRA_ROUTE) ?: "direct"
        // 小さいウィンドウ表示に引きずられないよう全画面を明示する。
        // (0.5まるガジェットで問題になった setDecorFitsSystemWindows(false) は使わない)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        // 0.2診断: windowが319x420の小さい矩形になった。小さいウィンドウ状態を
        // タスクが保持している疑いがあるため、丸画面では466x466を明示する。
        if (display?.displayId == 2) {
            window.setGravity(Gravity.TOP or Gravity.START)
            window.attributes = window.attributes.apply {
                width = ROUND_PX
                height = ROUND_PX
                x = 0
                y = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        // 上部の暗い帯(ステータスバー領域)対策: バーの色を透明にし、
        // ウィンドウ背景を画面背景(黒)とそろえる。
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.setBackgroundDrawableResource(android.R.color.black)
        CharmRuntime.loadCachedAvatar(this)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        rootView = root
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // viewサイズ確定後に映像の倍率を合わせ直す
            applyVideoTransform()
            applyLiveVideoTransform()
            recordDiagnostics(root.width, root.height)
        }

        stillView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(stillView)

        videoView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    surfaceReady = true
                    // 1.9: サーフェス再生成直後はtransformを強制的に当て直す
                    applyVideoTransform(force = true)
                    refresh()
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    applyVideoTransform()
                    recordDiagnostics()
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    surfaceReady = false
                    stopPlayer()
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        root.addView(videoView)

        // Phase 3 動画通話: H.264映像を直接描くTextureView (アバター動画の上)
        liveVideoView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    liveSurface?.release()
                    val surf = Surface(st)
                    liveSurface = surf
                    CharmRuntime.attachVideoSurface(surf)
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    applyLiveVideoTransform()
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    CharmRuntime.attachVideoSurface(null)
                    liveSurface?.release()
                    liveSurface = null
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        root.addView(liveVideoView)

        // カメラプレビュー (音量下長押しで開く)。アバター映像の上に置く
        cameraView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    if (cameraMode == CameraMode.PREVIEW) startCamera()
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    closeCamera()
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        root.addView(cameraView)

        // 撮影した写真の表示 (送信待ち・返信待ちの間)
        photoView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        root.addView(photoView)

        // 円形クリップ: 四隅を背景色で塗るマスクを最前面に置く
        maskView = CircleMaskView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(maskView)

        ringView = StatusRingView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(ringView)

        messageView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.DKGRAY)
            gravity = Gravity.CENTER
            setPadding(70, 0, 70, 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        root.addView(messageView)

        // 状態文言は顔(おでこ)に被らないよう下部へ。字幕の上に積む。
        callStatusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(20, 8, 20, 8)
            background = GradientDrawable().apply {
                setColor(Color.argb(140, 0, 0, 0))
                cornerRadius = 32f
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = 44 }
            visibility = View.GONE
        }
        root.addView(callStatusView)

        subtitleView = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.START
            setPadding(28, 14, 28, 14)
            background = GradientDrawable().apply {
                setColor(Color.argb(170, 0, 0, 0))
                cornerRadius = 36f
            }
            layoutParams = FrameLayout.LayoutParams(
                320, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = 34 }
            visibility = View.GONE
        }
        root.addView(subtitleView)

        // カメラ質問の返信 (中央寄り、最大8行)
        photoReplyView = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 8
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(36, 24, 36, 24)
            background = GradientDrawable().apply {
                setColor(Color.argb(190, 0, 0, 0))
                cornerRadius = 40f
            }
            layoutParams = FrameLayout.LayoutParams(
                360, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
            visibility = View.GONE
        }
        root.addView(photoReplyView)

        // Muse側からのお知らせ (display.card)。下部のカードに表示し、
        // 字幕・状態文言より上に積む。タップで消える (通話中でないとき)。
        noticeView = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(30, 18, 30, 18)
            background = GradientDrawable().apply {
                setColor(Color.argb(200, 16, 42, 38))
                cornerRadius = 40f
                setStroke(3, Color.rgb(46, 204, 170))
            }
            layoutParams = FrameLayout.LayoutParams(
                340, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = 118 }
            visibility = View.GONE
        }
        root.addView(noticeView)

        // 聞き取れた言葉 (カメラ質問)。話した言葉が文字で見えるようにする。
        heardView = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(28, 14, 28, 14)
            background = GradientDrawable().apply {
                setColor(Color.argb(220, 16, 42, 38))
                cornerRadius = 36f
                setStroke(3, Color.rgb(46, 204, 170))
            }
            layoutParams = FrameLayout.LayoutParams(
                340, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = 118 }
            visibility = View.GONE
        }
        root.addView(heardView)

        // 通話中のマイク音量。自分の声が届いているか分かる表示。
        micView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(18, 6, 18, 6)
            background = GradientDrawable().apply {
                setColor(Color.argb(140, 0, 0, 0))
                cornerRadius = 32f
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = 196 }
            visibility = View.GONE
        }
        root.addView(micView)

        // 戻るボタン (カメラ・写真・返信・失敗画面で常時表示)
        backButton = TextView(this).apply {
            text = "× 戻る"
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(30, 14, 30, 14)
            background = GradientDrawable().apply {
                setColor(Color.argb(200, 0, 0, 0))
                cornerRadius = 44f
                setStroke(3, Color.WHITE)
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = 34 }
            visibility = View.GONE
            setOnClickListener {
                vibrateShort()
                closePhotoUi()
            }
        }
        root.addView(backButton)

        // ライトボタン (2.3)。待機画面の上部に小さく出す。タップで点灯/消灯。
        // 写真UI表示中は戻るボタンと重なるので隠す。
        torchButton = TextView(this).apply {
            text = "ライト"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(26, 10, 26, 10)
            background = GradientDrawable().apply {
                setColor(Color.argb(160, 0, 0, 0))
                cornerRadius = 40f
                setStroke(3, Color.WHITE)
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = 34 }
            setOnClickListener {
                vibrateShort()
                val target = CharmRuntime.torchOn != true
                runCatching { TorchController.setTorch(this@RoundCharmActivity, target) }
                refresh()
            }
        }
        root.addView(torchButton)

        // 写真送信の再試行ボタン (失敗時のみ)
        retryButton = TextView(this).apply {
            text = "もう一度送る"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(36, 16, 36, 16)
            background = GradientDrawable().apply {
                setColor(Color.rgb(16, 90, 76))
                cornerRadius = 48f
                setStroke(3, Color.rgb(46, 204, 170))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply { topMargin = 150 }
            visibility = View.GONE
            setOnClickListener {
                vibrateShort()
                retryPhoto()
            }
        }
        root.addView(retryButton)

        root.setOnClickListener {
            when {
                CharmRuntime.photoReply.isNotEmpty() -> {
                    // 返信のあとそのまま話せる。通話も写真と同じ専用
                    // サブチャットなので、文脈が噛み合う (1.5)。
                    vibrateShort()
                    stopTts()
                    closePhotoUi()
                    CharmRuntime.ensureConnected(this, force = true)
                    LinkForegroundService.toggleCall(this)
                }
                cameraMode == CameraMode.PREVIEW -> {
                    vibrateShort()
                    capturePhoto()
                }
                cameraMode == CameraMode.ASKING -> {
                    // 質問を話さずそのまま送る
                    vibrateShort()
                    stopRecognizer()
                    sendPhoto(CharmRuntime.heardText.ifBlank { "これどう思う？" })
                }
                CharmRuntime.photoFailed -> {
                    // 失敗画面のタップは再試行 (戻るは×ボタン / 音量下長押し)
                    vibrateShort()
                    retryPhoto()
                }
                CharmRuntime.photoBusy -> Unit
                CharmRuntime.noticeText.isNotEmpty() && !CharmRuntime.inCall -> {
                    // お知らせをタップで消す (もう一度タップで通話)
                    vibrateShort()
                    CharmRuntime.clearNotice()
                    refresh()
                }
                CharmRuntime.inCall &&
                    CharmRuntime.callPhase == CharmRuntime.CallPhase.SPEAKING -> {
                    // Museが話している間のタップ: 喋るのを止めてすぐ聞く
                    vibrateShort()
                    LinkForegroundService.bargeInCall(this)
                }
                else -> {
                    // 中央タップで通話開始/終了 (待機・聴取中は終了)
                    vibrateShort()
                    CharmRuntime.ensureConnected(this, force = true)
                    LinkForegroundService.toggleCall(this)
                }
            }
        }
        root.setOnLongClickListener {
            if (CharmRuntime.inCall) {
                // 通話中の長押しは確実に終了 (話している間でも)
                vibrateShort()
                LinkForegroundService.hangupCall(this)
            } else {
                // 長押しはアバター再同期 (Phase 1 の操作を残す)
                CharmRuntime.ensureConnected(this, force = true)
                LinkForegroundService.syncAvatar(this)
            }
            true
        }

        setContentView(root)
        hideSystemBars()
        CharmRuntime.addListener(runtimeListener)
        CharmRuntime.ensureConnected(this, force = true)
        refresh()
    }

    private fun refresh() {
        ringView.state = CharmRuntime.connState
        ringView.callPhase = CharmRuntime.callPhase
        ringView.hangupSeconds = CharmRuntime.hangupSeconds
        ringView.invalidate()
        if (::subtitleView.isInitialized) {
            // 1.8: 自分の発話 (購読イベント) とMuse返答を両方下部ピルへ。
            // 動画モードも購読経由で字幕を出す (通話イベントに字幕が無いため)。
            val userText = CharmRuntime.userTranscript.trim()
            val museText = CharmRuntime.transcript.trim()
            subtitleView.text = when {
                userText.isNotEmpty() && museText.isNotEmpty() ->
                    "あなた: ${userText.takeLast(45)}\nMuse: ${museText.takeLast(60)}"
                userText.isNotEmpty() -> "あなた: ${userText.takeLast(80)}"
                museText.isNotEmpty() -> museText.takeLast(90)
                CharmRuntime.inCall -> "字幕はここに出るよ (あなたの言葉も出るよ)"
                else -> ""
            }
            subtitleView.visibility =
                if (CharmRuntime.inCall) View.VISIBLE else View.GONE
            // 状態文言は字幕が出ている間だけ字幕の上へ逃がす
            (callStatusView.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = if (subtitleView.visibility == View.VISIBLE) 122 else 44
                callStatusView.layoutParams = lp
            }
        }
        if (::liveVideoView.isInitialized) {
            setVis(liveVideoView,
                if (CharmRuntime.videoModeEnabled(this) && CharmRuntime.inCall)
                    View.VISIBLE else View.GONE)
            // 映像サイズが届いた/変わったタイミングでアスペクト比を合わせ直す
            applyLiveVideoTransform()
            if (CharmRuntime.liveVideoWidth != lastDiagLiveWidth ||
                CharmRuntime.liveVideoHeight != lastDiagLiveHeight) {
                lastDiagLiveWidth = CharmRuntime.liveVideoWidth
                lastDiagLiveHeight = CharmRuntime.liveVideoHeight
                recordDiagnostics()
            }
        }
        if (::callStatusView.isInitialized) {
            val label = when {
                CharmRuntime.hangupSeconds > 0 ->
                    "無音で終わるまで ${CharmRuntime.hangupSeconds}秒"
                CharmRuntime.inCall -> when (CharmRuntime.callPhase) {
                    CharmRuntime.CallPhase.CONNECTING -> "つないでるよ…"
                    CharmRuntime.CallPhase.LISTENING ->
                        if (CharmRuntime.videoModeEnabled(this))
                            "聞いてるよ" else "聞いてるよ"
                    CharmRuntime.CallPhase.THINKING -> "考えてるよ…"
                    CharmRuntime.CallPhase.SPEAKING -> "話してるよ"
                    CharmRuntime.CallPhase.IDLE -> ""
                }
                cameraMode == CameraMode.PREVIEW -> "音量下で撮影 / ×か音量下長押しで戻る"
                cameraMode == CameraMode.ASKING ->
                    "質問を話してね / タップで送る / ×で戻る"
                CharmRuntime.photoFailed -> "送れなかったよ / タップで再試行 / ×で戻る"
                CharmRuntime.photoBusy -> CharmRuntime.photoStatus.ifBlank { "送ってるよ…" }
                CharmRuntime.photoReply.isNotEmpty() -> "タップで続けて話す / ×で閉じる"
                CharmRuntime.photoStatus.isNotEmpty() -> CharmRuntime.photoStatus
                CharmRuntime.noticeText.isNotEmpty() -> "タップでお知らせを消す"
                CharmRuntime.callStatus.isNotEmpty() -> CharmRuntime.callStatus
                CharmRuntime.wakeListening ->
                    "Hey Muse 聞き取り中 / タップで話す"
                else -> "タップで話す / 音量下長押しでカメラ"
            }
            callStatusView.text = label
            callStatusView.visibility = if (label.isEmpty()) View.GONE else View.VISIBLE
        }
        if (::photoReplyView.isInitialized) {
            val reply = CharmRuntime.photoReply
            photoReplyView.text = reply
            photoReplyView.visibility = if (reply.isNotEmpty()) View.VISIBLE else View.GONE
            if (reply.isNotEmpty() && reply != lastSpokenReply) {
                lastSpokenReply = reply
                speakPhotoReply(reply)
            }
            if (reply.isEmpty()) lastSpokenReply = ""
        }
        if (::noticeView.isInitialized) {
            val notice = CharmRuntime.noticeText
            noticeView.text = notice
            noticeView.visibility =
                if (notice.isNotEmpty() && cameraMode == CameraMode.OFF &&
                    CharmRuntime.photoReply.isEmpty()) View.VISIBLE else View.GONE
            // 字幕が出ている間は字幕の上へ逃がす
            (noticeView.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin =
                    if (::subtitleView.isInitialized &&
                        subtitleView.visibility == View.VISIBLE) 196 else 118
                noticeView.layoutParams = lp
            }
        }
        if (::backButton.isInitialized) {
            val photoUi = cameraMode != CameraMode.OFF || CharmRuntime.photoBusy ||
                CharmRuntime.photoFailed || CharmRuntime.photoReply.isNotEmpty()
            backButton.visibility = if (photoUi) View.VISIBLE else View.GONE
            if (::torchButton.isInitialized) {
                val torchOn = CharmRuntime.torchOn == true
                torchButton.text = if (torchOn) "ライト 点いてる" else "ライト"
                torchButton.setTextColor(
                    if (torchOn) Color.rgb(255, 220, 90) else Color.WHITE)
                torchButton.visibility = if (photoUi) View.GONE else View.VISIBLE
            }
            retryButton.visibility =
                if (CharmRuntime.photoFailed && !CharmRuntime.photoBusy)
                    View.VISIBLE else View.GONE
            val heard = CharmRuntime.heardText.trim()
            // 送信直後に消えると「話した言葉が表示されない」になるため、
            // 送信中・返信・失敗の間も聞き取れた言葉を残す (1.5)。
            heardView.text = when {
                heard.isNotEmpty() -> "あなた: 「$heard」"
                cameraMode == CameraMode.ASKING -> "聞いてるよ…話してね"
                else -> ""
            }
            heardView.visibility =
                if (cameraMode == CameraMode.ASKING || CharmRuntime.photoBusy ||
                    CharmRuntime.photoFailed || CharmRuntime.photoReply.isNotEmpty())
                    View.VISIBLE else View.GONE
            // マイク音量バー (通話中のみ)。声が届くとバーが伸びて色が付く。
            val bars = (CharmRuntime.micLevel * 8).toInt().coerceIn(0, 8)
            micView.text = "あなたの声 " + "●".repeat(bars) + "○".repeat(8 - bars) +
                if (CharmRuntime.micActive) " 声が届いてるよ" else ""
            micView.setTextColor(
                if (CharmRuntime.micActive) Color.rgb(46, 255, 190) else Color.WHITE)
            micView.visibility = if (CharmRuntime.inCall) View.VISIBLE else View.GONE
            (micView.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin =
                    if (::subtitleView.isInitialized &&
                        subtitleView.visibility == View.VISIBLE) 196 else 118
                micView.layoutParams = lp
            }
        }
        updateFaceDownRegistration()
        showAssets(CharmRuntime.avatarAssets)
        updateBackdrop()
        // 1.9: 通話終了直後はスワイプで直る (再描画で直る) 状態だったため、
        // 終了の遷移で確実にtransformを当て直して再描画する。
        val inCallNow = CharmRuntime.inCall
        if (wasInCall && !inCallNow && !hangupRedrawPending) {
            hangupRedrawPending = true
            mainHandler.post {
                applyVideoTransform(force = true)
                applyLiveVideoTransform(force = true)
                if (::rootView.isInitialized) rootView.invalidate()
                if (::videoView.isInitialized) videoView.invalidate()
                mainHandler.postDelayed({
                    applyVideoTransform(force = true)
                    if (::videoView.isInitialized) videoView.invalidate()
                    // 2.1: 通話終了直後の余白色だけ1回取り直す (軽い縁修正)。
                    // 2.0の定期サンプリングは音・字幕・動きを邪魔した疑いの
                    // ため戻し、ここでの1回だけにする。
                    lastBackdropSampleAt = 0
                    updateBackdrop()
                    if (::rootView.isInitialized) rootView.invalidate()
                    hangupRedrawPending = false
                    recordDiagnostics()
                }, 350)
            }
        }
        wasInCall = inCallNow
    }

    /**
     * ライブ映像の余白を黒ではなくアバター背景に近い色で埋める。
     * 0.8実機: 倍率を下げると縦長・白背景の映像の左右に黒い余白が出て
     * 「横が黒く切れる」ように見えた。映像の端の色をサンプリングして
     * root背景と円マスク(リング外側)の色にし、切れ目を目立たなくする。
     * ライブ映像が無いときは従来どおり黒。
     */
    private fun updateBackdrop() {
        if (!::rootView.isInitialized || !::maskView.isInitialized) return
        val live = CharmRuntime.liveVideoActive && CharmRuntime.inCall
        val avatarClip = ::videoView.isInitialized &&
            videoView.visibility == View.VISIBLE
        if (!live && !avatarClip) {
            rootView.setBackgroundColor(Color.BLACK)
            maskView.maskColor = Color.BLACK
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastBackdropSampleAt > 2000) {
            lastBackdropSampleAt = now
            // 1.6: アバター動画(待機/起床/作業)の余白も背景色で埋める
            val sampled = if (live) sampleLiveEdgeColor()
                else sampleTextureEdgeColor(videoView)
            sampled?.let { backdropColor = it }
                ?: sampleStillEdgeColor()?.let { backdropColor = it }
        }
        rootView.setBackgroundColor(backdropColor)
        maskView.maskColor = backdropColor
    }

    /** ライブ映像フレームの左右端の平均色。暗すぎる(未描画)場合はnull。 */
    private fun sampleLiveEdgeColor(): Int? =
        if (::liveVideoView.isInitialized) sampleTextureEdgeColor(liveVideoView)
        else null

    private fun sampleTextureEdgeColor(view: TextureView): Int? = runCatching {
        if (!view.isAvailable) return null
        val bmp = view.getBitmap(48, 48) ?: return null
        try {
            averageEdgeColor(bmp)
        } finally {
            bmp.recycle()
        }
    }.getOrNull()

    /** 静止画アバターの端の平均色(ファイルが変わったときだけ読み直す)。 */
    private fun sampleStillEdgeColor(): Int? = runCatching {
        val still = CharmRuntime.avatarAssets.stillFile?.takeIf { it.isFile }
            ?: return null
        val key = "${still.absolutePath}:${still.lastModified()}:${still.length()}"
        if (key == sampledStillKey) return sampledStillColor
        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
        val bmp = BitmapFactory.decodeFile(still.absolutePath, opts) ?: return null
        try {
            val color = averageEdgeColor(bmp)
            if (color != null) {
                sampledStillKey = key
                sampledStillColor = color
            }
            color
        } finally {
            bmp.recycle()
        }
    }.getOrNull()

    /** ビットマップ左右端の列の平均色。背景らしい明るさでなければnull。 */
    private fun averageEdgeColor(bmp: Bitmap): Int? {
        if (bmp.width < 4 || bmp.height < 4) return null
        var r = 0L; var g = 0L; var b = 0L; var n = 0
        val xs = intArrayOf(1, bmp.width - 2)
        for (x in xs) {
            var y = bmp.height / 8
            while (y < bmp.height * 7 / 8) {
                val px = bmp.getPixel(x, y)
                r += Color.red(px); g += Color.green(px); b += Color.blue(px); n++
                y += maxOf(1, bmp.height / 16)
            }
        }
        if (n == 0) return null
        val color = Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
        // 黒フレーム等を背景色にしない
        val luminance = (Color.red(color) * 299 + Color.green(color) * 587 +
            Color.blue(color) * 114) / 1000
        return if (luminance >= 40) color else null
    }

    /** 同じvisibilityへの再設定でサーフェス再生成や再描画を誘発しない。 */
    private fun setVis(view: View, visibility: Int) {
        if (view.visibility != visibility) view.visibility = visibility
    }

    /** 静止画はファイルが変わったときだけ読み直す (毎秒のデコード防止)。 */
    private fun stillBitmap(file: File): Bitmap? {
        val key = fileKey(file)
        if (key == cachedStillKey) return cachedStillBitmap
        val bitmap = decodeStillUpright(file)
        cachedStillKey = key
        cachedStillBitmap = bitmap
        return bitmap
    }

    private fun showAssets(assets: AvatarAssets) {
        // 1.8 (Gemini再監査): TextureViewはGONEのままだと描画サーフェスを
        // 作らず onSurfaceTextureAvailable が二度と来ない。clipがあるときは
        // surfaceReady=falseでもvideoViewをVISIBLEにしてサーフェスを作らせ、
        // 隠すときはGONEでなくINVISIBLEにしてサーフェスを生かし続ける。
        // 以前は起動直後に静止画枝へ入ってvideoViewをGONEにし、待機動画が
        // 永久に始まらないデッドロックになっていた。
        if (cameraMode != CameraMode.OFF || CharmRuntime.photoBusy ||
            CharmRuntime.photoFailed || CharmRuntime.photoReply.isNotEmpty()) {
            stopPlayer()
            setVis(videoView, View.INVISIBLE)
            setVis(stillView, View.GONE)
            setVis(messageView, View.GONE)
            return
        }
        if (CharmRuntime.liveVideoActive && CharmRuntime.inCall) {
            // ライブ映像が来ている間はアバター動画を止めて映像だけ見せる
            stopPlayer()
            setVis(videoView, View.INVISIBLE)
            setVis(stillView, View.GONE)
            setVis(messageView, View.GONE)
            return
        }
        val (kind, clipFile) = when (CharmRuntime.callPhase) {
            CharmRuntime.CallPhase.CONNECTING ->
                if (assets.wakingClip?.isFile == true) "起床" to assets.wakingClip
                else "待機" to assets.idleClip
            CharmRuntime.CallPhase.THINKING, CharmRuntime.CallPhase.SPEAKING ->
                if (assets.workingClip?.isFile == true) "作業" to assets.workingClip
                else "待機" to assets.idleClip
            else -> "待機" to assets.idleClip
        }
        val clip = clipFile?.takeIf { it.isFile }
        val still = assets.stillFile?.takeIf { it.isFile }
        when {
            clip != null -> {
                setVis(messageView, View.GONE)
                // サーフェス準備前・再生開始前は静止画を下に敷いておく
                // (真っ黒防止)。videoViewはVISIBLEにしてサーフェス生成を促す。
                // 1.9: 静止画は中央クロップでアップに見え、動画(倍率0.75等)は
                // 引きに見えるため、切り替わりが点滅のように見えた。静止画にも
                // 同じ表示倍率を掛けて構図をそろえる。
                if ((!surfaceReady || !playerPrepared) && still != null) {
                    stillBitmap(still)?.let {
                        if (stillView.drawable == null ||
                            cachedStillKey != stillView.tag) {
                            stillView.setImageBitmap(it)
                            stillView.tag = cachedStillKey
                        }
                        val zoom = CharmRuntime.liveZoomFactor(this)
                        stillView.scaleX = zoom
                        stillView.scaleY = zoom
                        setVis(stillView, View.VISIBLE)
                    }
                } else {
                    setVis(stillView, View.GONE)
                }
                setVis(videoView, View.VISIBLE)
                if (surfaceReady) ensureClipPlaying(clip, kind)
                else playerState = "Surface待ち"
            }
            still != null -> {
                stopPlayer()
                setVis(videoView, View.INVISIBLE)
                val bitmap = stillBitmap(still)
                if (bitmap != null) {
                    stillView.setImageBitmap(bitmap)
                    stillView.tag = cachedStillKey
                    stillView.scaleX = 1f
                    stillView.scaleY = 1f
                    setVis(stillView, View.VISIBLE)
                    setVis(messageView, View.GONE)
                } else {
                    showMessage()
                }
            }
            else -> showMessage()
        }
    }

    private fun showMessage() {
        setVis(stillView, View.GONE)
        setVis(videoView, View.INVISIBLE)
        setVis(messageView, View.VISIBLE)
        messageView.text = when (CharmRuntime.connState) {
            CharmRuntime.ConnState.UNPAIRED ->
                "まだ登録できてないよ。\n本体を開いてメイン画面でサインインしてね"
            CharmRuntime.ConnState.CONNECTED ->
                "アバターを同期してるよ…\n少し待ってね"
            else ->
                "接続中…\n${CharmRuntime.status}"
        }
    }

    private fun fileKey(file: File): String =
        "${file.absolutePath}:${file.lastModified()}:${file.length()}"

    /**
     * 1.7: 待機動画が止まったままにならないよう、再生状態を見張る。
     * - ファイルが差し替わっていたら(同じパスでも)作り直す
     * - 準備完了なのに再生していなければ開始し直す
     * - 再生中表示なのに位置が進まなければ作り直す
     * エラー直後は少し待ってから再試行する(毎秒の失敗ループ防止)。
     */
    private fun ensureClipPlaying(file: File, kind: String) {
        val key = fileKey(file)
        if (player == null || playingFileKey != key) {
            if (System.currentTimeMillis() < playerRetryAt &&
                playingFileKey == key) return
            playClip(file, kind)
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastPlayerHealthAt < 500) return
        lastPlayerHealthAt = now
        val mp = player ?: return
        if (!playerPrepared) {
            // 準備が長引く場合は作り直す
            if (now - lastPlayerPositionAt > 5000) {
                playerRestartCount++
                playClip(file, kind)
            }
            return
        }
        val playing = runCatching { mp.isPlaying }.getOrDefault(false)
        val position = runCatching { mp.currentPosition }.getOrDefault(-1)
        if (!playing) {
            val started = runCatching { mp.start(); true }.getOrDefault(false)
            if (started) {
                playerState = "再生中(再開)"
                lastPlayerPosition = position
                lastPlayerPositionAt = now
            } else {
                playerRestartCount++
                playClip(file, kind)
            }
            return
        }
        playerState = "再生中"
        // 1.9: ループで位置が先頭へ戻るのも「進んでいる」扱いにする。
        // 短いクリップでは位置のサンプリングが偶然同じ値になりやすく、
        // 3秒で作り直すと再起動のたびに構図が跳ねて点滅に見えた。
        if (position != lastPlayerPosition) {
            lastPlayerPosition = position
            lastPlayerPositionAt = now
        } else if (now - lastPlayerPositionAt > 6000) {
            // ループ再生のはずなのに位置が止まっている
            playerRestartCount++
            playClip(file, kind)
        }
    }

    private fun playClip(file: File, kind: String = "待機") {
        stopPlayer()
        playerKind = kind
        playingFile = file
        playingFileKey = fileKey(file)
        playerPrepared = false
        playerState = "準備中"
        lastPlayerPosition = -1
        lastPlayerPositionAt = System.currentTimeMillis()
        val surfaceTexture = videoView.surfaceTexture
        if (surfaceTexture == null) {
            playerState = "Surface待ち"
            playingFile = null
            playingFileKey = null
            return
        }
        try {
            readVideoMetadata(file)
            // 1.6: 最初のフレームから縦横比を保つ(通話開始直後の一瞬の潰れ対策)
            applyVideoTransform()
            val mp = MediaPlayer()
            player = mp
            mp.setDataSource(file.absolutePath)
            mp.setOnVideoSizeChangedListener { changed, w, h ->
                // 1.9: 古いプレイヤー(作業動画など)の遅れた通知で
                // サイズが上書きされると構図が跳ねる。今のプレイヤーだけ受ける。
                if (player !== changed) return@setOnVideoSizeChangedListener
                if (w > 0 && h > 0 && (w != videoWidth || h != videoHeight)) {
                    videoWidth = w; videoHeight = h
                    clipSizeCache[fileKey(file)] = w to h
                    applyVideoTransform()
                    recordDiagnostics()
                }
            }
            mp.setOnInfoListener { infoPlayer, what, _ ->
                if (player === infoPlayer &&
                    what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    // 最初のフレームが出たら下敷きの静止画を引く
                    setVis(stillView, View.GONE)
                    applyVideoTransform()
                }
                false
            }
            avatarSurface = Surface(surfaceTexture)
            mp.setSurface(avatarSurface)
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            mp.setOnPreparedListener {
                if (player !== it) return@setOnPreparedListener
                playerPrepared = true
                if (it.videoWidth > 0) {
                    videoWidth = it.videoWidth; videoHeight = it.videoHeight
                    clipSizeCache[fileKey(file)] = videoWidth to videoHeight
                }
                applyVideoTransform()
                runCatching { it.start() }
                playerState = "再生中"
                lastPlayerPosition = runCatching { it.currentPosition }.getOrDefault(0)
                lastPlayerPositionAt = System.currentTimeMillis()
                recordDiagnostics()
            }
            mp.setOnCompletionListener {
                if (player !== it) return@setOnCompletionListener
                // isLoopingが効かない場合の保険
                playerRestartCount++
                runCatching { it.seekTo(0); it.start() }
                    .onFailure { playClip(file, kind) }
            }
            mp.setOnErrorListener { failed, what, extra ->
                if (player === failed) {
                    playerErrorCount++
                    playerState = "エラー($what/$extra)"
                    playerRetryAt = System.currentTimeMillis() + 2000
                    stopPlayer(keepState = true)
                    // 動画が駄目なら静止画へ。見張りが2秒後に再試行する。
                    val still = CharmRuntime.avatarAssets.stillFile?.takeIf { it.isFile }
                    if (still != null) {
                        setVis(videoView, View.INVISIBLE)
                        stillBitmap(still)?.let {
                            stillView.setImageBitmap(it)
                            stillView.tag = cachedStillKey
                            setVis(stillView, View.VISIBLE)
                        }
                    } else {
                        showMessage()
                    }
                    recordDiagnostics()
                }
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            playerErrorCount++
            playerState = "例外(${e.javaClass.simpleName})"
            playerRetryAt = System.currentTimeMillis() + 2000
            stopPlayer(keepState = true)
            showMessage()
        }
    }

    /** MP4の回転メタデータを読む。TextureViewは自動で回してくれない。 */
    private fun readVideoMetadata(file: File) {
        // 1.9: サイズを0へ戻さない。0の間transformが恒等変換に戻り、
        // 一瞬潰れて見えた。まず前回の既知サイズ/キャッシュで当て、
        // メタデータが取れたら更新する。
        clipSizeCache[fileKey(file)]?.let { (w, h) ->
            videoWidth = w; videoHeight = h
        }
        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val w = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                if (w > 0 && h > 0) {
                    videoWidth = w; videoHeight = h
                    clipSizeCache[fileKey(file)] = w to h
                }
                videoRotation = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            } finally {
                retriever.release()
            }
        }
        // 実機(0.1)でアバターは正立していた(写真の向きの問題)。
        // 回転補正はしない。メタデータは診断記録用に読むだけ。
    }

    /**
     * アバター動画(待機/起床/作業)の縦横比を保って中央クロップ表示する。
     * 1.5までは恒等変換で、非正方形のクリップが466x466へ引き伸ばされて
     * 潰れていた(アバター変更後、通話開始直後の起床動画で一瞬
     * 「潰れまんじゅう」になった)。ライブ映像と同じ方式・同じ表示倍率設定。
     * 回転補正はしない(実機で正立確認済み)。
     */
    private fun applyVideoTransform(force: Boolean = false) {
        if (!::videoView.isInitialized) return
        val viewW = videoView.width
        val viewH = videoView.height
        if (viewW <= 0 || viewH <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            // 1.9: サイズ不明の瞬間に恒等変換へ戻さない (潰れの原因)。
            // 前回のtransformを保持し、サイズが分かった時点で当て直す。
            // まだ一度も当てていない場合だけ恒等変換を一度入れる。
            if (appliedVideoTransformKey == null) {
                videoView.setTransform(Matrix())
                appliedVideoTransformKey = "identity"
            }
            return
        }
        val zoom = CharmRuntime.liveZoomFactor(this)
        // 1.9: 冪等化。refresh/見張り/レイアウト変更から何度呼ばれても、
        // 入力が同じならsetTransformしない (再描画による点滅防止)。
        val key = "$viewW,$viewH,$videoWidth,$videoHeight,$zoom"
        if (!force && key == appliedVideoTransformKey) {
            transformSkipCount++
            return
        }
        val viewAspect = viewW.toFloat() / viewH
        val videoAspect = videoWidth.toFloat() / videoHeight
        if (videoAspect > viewAspect) {
            videoScaleX = videoAspect / viewAspect * zoom
            videoScaleY = zoom
        } else {
            videoScaleX = zoom
            videoScaleY = viewAspect / videoAspect * zoom
        }
        val matrix = Matrix()
        matrix.setScale(videoScaleX, videoScaleY, viewW / 2f, viewH / 2f)
        videoView.setTransform(matrix)
        appliedVideoTransformKey = key
        transformApplyCount++
    }

    // ライブ映像の表示倍率(診断用)
    private var liveScaleX = 1f
    private var liveScaleY = 1f
    private var lastDiagLiveWidth = -1
    private var lastDiagLiveHeight = -1

    /**
     * ライブ映像のアスペクト比を保って中央クロップ表示する。
     * TextureViewはバッファをview全体へ引き伸ばすため、そのままだと
     * 466x466の正方形に潰れて表示される(0.6実機:「潰れまんじゅう」)。
     * 映像の縦横比に合わせて中心を基準に拡大し、はみ出す分は円の外へ
     * 逃がす(顔が潰れないことを最優先。レターボックスだと小さくなる)。
     */
    private fun applyLiveVideoTransform(force: Boolean = false) {
        if (!::liveVideoView.isInitialized) return
        val viewW = liveVideoView.width
        val viewH = liveVideoView.height
        // 1.9: 通話終了でサイズが0に戻っても前回の既知サイズで保持し、
        // 恒等変換へ戻して構図を跳ねさせない。次回通話の最初から当たる。
        if (CharmRuntime.liveVideoWidth > 0 && CharmRuntime.liveVideoHeight > 0) {
            lastLiveVideoWidth = CharmRuntime.liveVideoWidth
            lastLiveVideoHeight = CharmRuntime.liveVideoHeight
        }
        val videoW = lastLiveVideoWidth
        val videoH = lastLiveVideoHeight
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) {
            if (appliedLiveTransformKey == null) {
                liveScaleX = 1f; liveScaleY = 1f
                liveVideoView.setTransform(Matrix())
                appliedLiveTransformKey = "identity"
            }
            return
        }
        val zoomForKey = CharmRuntime.liveZoomFactor(this)
        val key = "$viewW,$viewH,$videoW,$videoH,$zoomForKey"
        if (!force && key == appliedLiveTransformKey) {
            transformSkipCount++
            return
        }
        val viewAspect = viewW.toFloat() / viewH
        val videoAspect = videoW.toFloat() / videoH
        // 表示後の縦横比 = viewAspect * (scaleX / scaleY) が videoAspect になるよう、
        // 短い辺は画面いっぱい(倍率1)、長い辺だけ拡大して中央クロップする。
        // ただし0.7はアップになって端が切れたため(実機確認)、全体に
        // 設定倍率(小0.75/中0.85/大1.0、デフォルト中)を掛けて、
        // フィットとクロップの中間に寄せる。余白は黒背景に馴染む。
        val zoom = CharmRuntime.liveZoomFactor(this)
        if (videoAspect > viewAspect) {
            // 横長映像: 高さを合わせ、左右をはみ出させる
            liveScaleX = videoAspect / viewAspect * zoom
            liveScaleY = zoom
        } else {
            // 縦長映像: 幅を合わせ、上下をはみ出させる
            liveScaleX = zoom
            liveScaleY = viewAspect / videoAspect * zoom
        }
        val matrix = Matrix()
        matrix.setScale(liveScaleX, liveScaleY, viewW / 2f, viewH / 2f)
        liveVideoView.setTransform(matrix)
        appliedLiveTransformKey = key
        transformApplyCount++
    }

    /** 静止画はそのまま表示する(向き補正なし)。 */
    private fun decodeStillUpright(file: File): Bitmap? =
        BitmapFactory.decodeFile(file.absolutePath)

    private fun recordDiagnostics(rootW: Int = -1, rootH: Int = -1) {
        runCatching {
            val d = display
            val metrics = resources.displayMetrics
            val decor = window.decorView
            val text = buildString {
                appendLine("まるチャーム診断 2.6")
                appendLine("起動経路: $launchRoute")
                appendLine("displayId: ${d?.displayId}")
                appendLine("display rotation: ${d?.rotation}")
                appendLine("window(decor): ${decor.width}x${decor.height}")
                if (rootW > 0) appendLine("root: ${rootW}x${rootH}")
                appendLine("densityDpi: ${metrics.densityDpi} density: ${metrics.density}")
                appendLine("config: ${resources.configuration.screenWidthDp}x" +
                    "${resources.configuration.screenHeightDp}dp orientation=" +
                    "${resources.configuration.orientation}")
                appendLine("multiWindow: $isInMultiWindowMode")
                val bars = decor.rootWindowInsets
                    ?.getInsets(WindowInsets.Type.systemBars())
                appendLine("systemBars inset: top=${bars?.top} bottom=${bars?.bottom}")
                appendLine("動画: ${videoWidth}x${videoHeight} rotation=$videoRotation")
                val playerPos = runCatching { player?.currentPosition }.getOrNull()
                val playerDur = runCatching { player?.duration }.getOrNull()
                val playerPlaying = runCatching { player?.isPlaying }.getOrNull()
                appendLine("待機動画: 種類=$playerKind 状態=$playerState" +
                    " 再生中=$playerPlaying 位置=${playerPos}ms/${playerDur}ms" +
                    " ループ=true surface=$surfaceReady 表示中=$resumed" +
                    " 再起動=${playerRestartCount}回 エラー=${playerErrorCount}回")
                appendLine("接続状態: ${CharmRuntime.connState} / ${CharmRuntime.status}")
                appendLine("再接続キック: ${CharmRuntime.reconnectInfo}")
                appendLine("接続遷移: ${CharmRuntime.connDiag()}")
                appendLine("アバター: ${CharmRuntime.avatarStatus}")
                appendLine("通話: ${CharmRuntime.callPhase} / ${CharmRuntime.callStatus}")
                appendLine("通話モード: ${if (CharmRuntime.videoModeEnabled(this@RoundCharmActivity)) "動画" else "音声"}" +
                    " / ライブ映像: ${CharmRuntime.liveVideoActive}" +
                    " ${CharmRuntime.liveVideoWidth}x${CharmRuntime.liveVideoHeight}")
                val liveAspect = if (CharmRuntime.liveVideoHeight > 0)
                    "%.3f".format(CharmRuntime.liveVideoWidth.toFloat() /
                        CharmRuntime.liveVideoHeight) else "-"
                appendLine("ライブ映像アスペクト比: $liveAspect" +
                    " / 表示倍率: ${"%.2f".format(liveScaleX)}x${"%.2f".format(liveScaleY)}" +
                    " (設定: ${CharmRuntime.liveZoomLabel(this@RoundCharmActivity)}" +
                    " ${"%.2f".format(CharmRuntime.liveZoomFactor(this@RoundCharmActivity))})")
                appendLine("余白色: #${"%06X".format(backdropColor and 0xFFFFFF)}")
                appendLine("transform: アバター倍率=" +
                    "${"%.2f".format(videoScaleX)}x${"%.2f".format(videoScaleY)}" +
                    " key=$appliedVideoTransformKey" +
                    " ライブkey=$appliedLiveTransformKey" +
                    " 適用=${transformApplyCount}回 省略=${transformSkipCount}回" +
                    " videoView表示=${if (::videoView.isInitialized) videoView.visibility else -1}" +
                    " 静止画表示=${if (::stillView.isInitialized) stillView.visibility else -1}" +
                    " サイズキャッシュ=${clipSizeCache.size}件")
                appendLine("カメラ: mode=$cameraMode 許可=" +
                    "${checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED}" +
                    " / 写真送信中: ${CharmRuntime.photoBusy}" +
                    " / 失敗: ${CharmRuntime.photoFailed}")
                appendLine("写真送信: ${CharmRuntime.photoDiag}")
                appendLine("字幕購読: ${CharmRuntime.subtitleDiag}")
                appendLine("聞き取り: ${CharmRuntime.heardText.length}文字" +
                    " / 自分の発話字幕: ${CharmRuntime.userTranscript.length}文字" +
                    " / 字幕: ${CharmRuntime.transcript.length}文字" +
                    " / マイク音量: ${"%.2f".format(CharmRuntime.micLevel)}" +
                    " 声検知: ${CharmRuntime.micActive}")
                appendLine("通話の二重方式: ${if (CharmRuntime.halfDuplexEnabled(this@RoundCharmActivity)) "半二重" else "全二重"}")
                appendLine("ライト: ${CharmRuntime.torchStatus}")
                appendLine("Hey Muse: ${CharmRuntime.wakeDiag(this@RoundCharmActivity)}")
                appendLine("お知らせ: ${if (CharmRuntime.noticeText.isNotEmpty()) "表示中" else "なし"}" +
                    " / 音楽連携の通知アクセス: ${CharmCommands.hasMediaAccess(this@RoundCharmActivity)}")
                appendLine("Android: ${android.os.Build.VERSION.RELEASE} " +
                    "(SDK ${android.os.Build.VERSION.SDK_INT})")
                appendLine("端末: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
            }
            CharmRuntime.saveDiagnostics(this, text)
        }
    }

    private fun stopPlayer(keepState: Boolean = false) {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playingFile = null
        playingFileKey = null
        playerPrepared = false
        runCatching { avatarSurface?.release() }
        avatarSurface = null
        if (!keepState) playerState = "停止"
    }

    /**
     * システムバー(上部の通知領域など)を隠す。0.3実機で全画面466x466には
     * なったが上部に暗い帯が残ったため、InsetsControllerで隠し、色も透明化。
     * setDecorFitsSystemWindows(false) 単独は使わない(まるガジェット0.5の教訓)。
     * バーが再表示されることがあるので、フォーカス取得時とonResumeでも呼ぶ。
     */
    private fun hideSystemBars() {
        runCatching {
            window.insetsController?.let { controller ->
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            }
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
            if (resumed) refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        updateFaceDownRegistration()
        hideSystemBars()
        // onPauseで外したライブ映像Surfaceを付け直す
        if (::liveVideoView.isInitialized) {
            liveVideoView.surfaceTexture?.let { st ->
                if (liveSurface == null) liveSurface = Surface(st)
                CharmRuntime.attachVideoSurface(liveSurface)
            }
        }
        CharmRuntime.ensureConnected(this, force = true)
        refresh()
        // 1.7: 表示中だけ待機動画の見張りを回す
        mainHandler.removeCallbacks(playerWatchdog)
        mainHandler.postDelayed(playerWatchdog, 1000)
        scheduleFullscreenCheck()
    }

    /**
     * 小さいウィンドウ(319x420等)のままなら、全画面+bounds指定で自分を
     * 起動し直して古いタスクを捨てる。最大2回まで(ループ防止)。
     */
    private fun scheduleFullscreenCheck() {
        if (display?.displayId != 2) return
        val attempt = intent?.getIntExtra(EXTRA_ATTEMPT, 0) ?: 0
        if (attempt >= 2) return
        Handler(Looper.getMainLooper()).postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val bounds = windowManager.currentWindowMetrics.bounds
            if (bounds.width() < ROUND_PX - 6 || bounds.height() < ROUND_PX - 6) {
                startActivity(Intent(this, RoundCharmActivity::class.java).apply {
                    putExtra(EXTRA_ROUTE, "$launchRoute/relaunch${attempt + 1}")
                    putExtra(EXTRA_ATTEMPT, attempt + 1)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }, roundLaunchOptions().toBundle())
                finishAndRemoveTask()
            }
        }, 600)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            // 音量上などは通常どおりシステムの音量調整に任せる (2.2)。
            return super.onKeyDown(keyCode, event)
        }
        if ((event?.repeatCount ?: 0) > 0) return true
        volumeDownPressed = true
        volumeDownLongHandled = false
        mainHandler.removeCallbacks(volumeDownLongPress)
        mainHandler.postDelayed(volumeDownLongPress, VOLUME_DOWN_LONG_PRESS_MS)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyUp(keyCode, event)
        }
        mainHandler.removeCallbacks(volumeDownLongPress)
        val wasLong = volumeDownLongHandled
        volumeDownPressed = false
        volumeDownLongHandled = false
        if (!wasLong) {
            if (cameraMode == CameraMode.PREVIEW) {
                // カメラプレビュー中の音量下短押しはシャッター。音量は変えない。
                vibrateShort()
                capturePhoto()
            } else {
                // 短押しは通常の音量調整。
                val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                audio?.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI,
                )
            }
        }
        return true
    }

    private fun vibrateShort() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                    ?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    // --- カメラ (Camera2) ---
    private fun openCameraMode() {
        if (checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            CharmRuntime.setPhoto("カメラの許可がいるよ。本体を開いてメイン画面で許可してね")
            refresh()
            return
        }
        CharmRuntime.clearPhoto()
        cameraMode = CameraMode.PREVIEW
        cameraView.visibility = View.VISIBLE
        photoView.visibility = View.GONE
        refresh()
        if (cameraView.isAvailable) startCamera()
    }

    private fun closeCameraMode() {
        stopRecognizer()
        closeCamera()
        cameraMode = CameraMode.OFF
        cameraView.visibility = View.GONE
        photoView.visibility = View.GONE
        CharmRuntime.clearPhoto()
        refresh()
    }

    /** カメラ・写真・返信・失敗画面から戻る (×ボタン / 音量下長押し / タップ)。 */
    private fun closePhotoUi() {
        stopTts()
        stopRecognizer()
        closeCamera()
        cameraMode = CameraMode.OFF
        cameraView.visibility = View.GONE
        photoView.visibility = View.GONE
        CharmRuntime.clearPhoto()
        refresh()
    }

    /** 失敗した写真送信を、保持した写真と質問のまま再試行する。 */
    private fun retryPhoto() {
        if (CharmRuntime.pendingPhoto == null) {
            closePhotoUi()
            return
        }
        CharmRuntime.ensureConnected(this, force = true)
        CharmRuntime.setPhoto("もう一度送ってるよ…", reply = "", busy = true, failed = false)
        LinkForegroundService.askPhoto(
            this, CharmRuntime.pendingCaption.ifBlank { "これどう思う？" })
        refresh()
    }

    private fun startCamera() {
        if (cameraDevice != null) return
        val manager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val cameraId = runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
        }.getOrNull() ?: run {
            CharmRuntime.setPhoto("カメラが見つからなかったよ")
            closeCameraMode()
            return
        }
        val characteristics = manager.getCameraCharacteristics(cameraId)
        sensorOrientation =
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        val captureSize = jpegSizes.filter { it.width <= 1920 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: jpegSizes.minByOrNull { it.width.toLong() * it.height }
        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val previewSize = previewSizes.filter { it.width <= 1280 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: previewSizes.firstOrNull()
        if (captureSize == null || previewSize == null) {
            CharmRuntime.setPhoto("カメラのサイズが取れなかったよ")
            closeCameraMode()
            return
        }
        imageReader = ImageReader.newInstance(
            captureSize.width, captureSize.height, ImageFormat.JPEG, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                onPhotoCaptured(bytes)
            } finally {
                image.close()
            }
        }, cameraHandler)
        cameraView.surfaceTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
        if (cameraThread == null) {
            cameraThread = HandlerThread("maru-charm-camera").also { it.start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    createPreviewSession(previewSize.width, previewSize.height)
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    runOnUiThread {
                        CharmRuntime.setPhoto("カメラでエラーが出たよ ($error)")
                        closeCameraMode()
                    }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            CharmRuntime.setPhoto("カメラを開けなかったよ (${e.javaClass.simpleName})")
            closeCameraMode()
        }
    }

    private fun createPreviewSession(previewW: Int, previewH: Int) {
        val device = cameraDevice ?: return
        val texture = cameraView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewW, previewH)
        val previewSurface = Surface(texture)
        val targets = listOfNotNull(previewSurface, imageReader?.surface)
        try {
            device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    cameraSession = session
                    try {
                        val request = device.createCaptureRequest(
                            CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        session.setRepeatingRequest(request.build(), null, cameraHandler)
                    } catch (_: Exception) { }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runOnUiThread {
                        CharmRuntime.setPhoto("カメラプレビューを作れなかったよ")
                        closeCameraMode()
                    }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            CharmRuntime.setPhoto("カメラプレビューを作れなかったよ (${e.javaClass.simpleName})")
            closeCameraMode()
        }
    }

    private fun capturePhoto() {
        val device = cameraDevice
        val session = cameraSession
        val readerSurface = imageReader?.surface
        if (device == null || session == null || readerSurface == null) {
            CharmRuntime.setPhoto("カメラの準備中だよ。少し待ってね")
            refresh()
            return
        }
        try {
            val request = device.createCaptureRequest(
                CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(readerSurface)
                set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
            }
            session.capture(request.build(), null, cameraHandler)
        } catch (e: Exception) {
            CharmRuntime.setPhoto("撮影できなかったよ (${e.javaClass.simpleName})")
            refresh()
        }
    }

    /** 撮影画像を縮小・回転してメモリに保持し、音声質問を聞く。保存しない。 */
    private fun onPhotoCaptured(jpeg: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        if (bitmap == null) {
            runOnUiThread {
                CharmRuntime.setPhoto("写真を読み取れなかったよ。もう一度撮ってね")
                refresh()
            }
            return
        }
        val rotated = if (sensorOrientation != 0) {
            val matrix = Matrix().apply { postRotate(sensorOrientation.toFloat()) }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } else bitmap
        val maxSide = 1280
        val scale = minOf(1f, maxSide.toFloat() / maxOf(rotated.width, rotated.height))
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                rotated,
                (rotated.width * scale).toInt().coerceAtLeast(1),
                (rotated.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else rotated
        // 送信上限は2MB。超えそうなら品質・大きさを下げて確実に収める。
        var photoBytes: ByteArray
        var quality = 80
        var current = scaled
        while (true) {
            val out = ByteArrayOutputStream()
            current.compress(Bitmap.CompressFormat.JPEG, quality, out)
            photoBytes = out.toByteArray()
            if (photoBytes.size <= 1_600_000 || quality <= 40) break
            quality -= 15
            if (quality < 55 && current.width > 800) {
                current = Bitmap.createScaledBitmap(
                    current, current.width * 3 / 4, current.height * 3 / 4, true)
            }
        }
        CharmRuntime.pendingPhoto = photoBytes
        runOnUiThread {
            cameraMode = CameraMode.ASKING
            closeCamera()
            cameraView.visibility = View.GONE
            photoView.setImageBitmap(scaled)
            photoView.visibility = View.VISIBLE
            CharmRuntime.setPhoto("質問を話してね")
            refresh()
            startQuestionRecognition()
        }
    }

    private fun startQuestionRecognition() {
        CharmRuntime.setHeardText("")
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            CharmRuntime.setPhoto("音声認識が使えないみたい。タップでそのまま送るか、×で戻ってね")
            refresh()
            return
        }
        stopRecognizer()
        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) CharmRuntime.setHeardText(text)
                if (cameraMode == CameraMode.ASKING) {
                    sendPhoto(if (text.isNotEmpty()) text else "これどう思う？")
                }
            }
            override fun onError(error: Int) {
                if (cameraMode == CameraMode.ASKING) {
                    CharmRuntime.setPhoto(
                        "聞き取れなかったよ (エラー$error)。もう一度話すか、" +
                            "タップでそのまま送るか、×で戻ってね")
                    refresh()
                    // 聞き直しを一度だけ自動で始める
                    if (CharmRuntime.heardText.isEmpty()) {
                        Handler(Looper.getMainLooper()).postDelayed({
                            if (cameraMode == CameraMode.ASKING) startQuestionRecognition()
                        }, 600)
                    }
                }
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {
                if (cameraMode == CameraMode.ASKING &&
                    CharmRuntime.heardText.isEmpty()) {
                    CharmRuntime.setHeardText("…")
                }
            }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty() && cameraMode == CameraMode.ASKING) {
                    CharmRuntime.setHeardText(text)
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        runCatching { rec.startListening(intent) }
    }

    /** 写真返信を声でも返す (設定ONのとき。デフォルトON)。 */
    private fun speakPhotoReply(reply: String) {
        if (!CharmRuntime.photoReplyTtsEnabled(this)) return
        val text = reply.take(300)
        val engine = tts
        if (engine != null && ttsReady) {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "photo-reply")
            return
        }
        if (engine == null) {
            tts = TextToSpeech(this) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = Locale.JAPANESE
                    if (CharmRuntime.photoReply.isNotEmpty() &&
                        CharmRuntime.photoReplyTtsEnabled(this)) {
                        tts?.speak(CharmRuntime.photoReply.take(300),
                            TextToSpeech.QUEUE_FLUSH, null, "photo-reply")
                    }
                }
            }
        }
    }

    private fun stopTts() {
        runCatching { tts?.stop() }
    }

    private fun stopRecognizer() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun sendPhoto(caption: String) {
        if (CharmRuntime.pendingPhoto == null) {
            closeCameraMode()
            return
        }
        cameraMode = CameraMode.OFF
        CharmRuntime.setHeardText(caption)
        CharmRuntime.pendingCaption = caption
        CharmRuntime.ensureConnected(this, force = true)
        CharmRuntime.setPhoto("送ってるよ…", reply = "", busy = true, failed = false)
        LinkForegroundService.askPhoto(this, caption)
        refresh()
    }

    private fun closeCamera() {
        runCatching { cameraSession?.close() }
        cameraSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
    }

    private val faceDownListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            // 伏せたら (z が強くマイナス) 通話を止める
            val z = event.values.getOrNull(2) ?: return
            if (z < -7.8f && CharmRuntime.inCall) {
                val now = System.currentTimeMillis()
                if (faceDownSince == 0L) faceDownSince = now
                if (now - faceDownSince > 800) {
                    faceDownSince = 0L
                    LinkForegroundService.hangupCall(this@RoundCharmActivity, "face_down")
                }
            } else {
                faceDownSince = 0L
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /** 伏せ検知は通話中だけ登録する (待機中の電池消費を減らす)。 */
    private fun updateFaceDownRegistration() {
        val shouldRegister = resumed && CharmRuntime.inCall
        if (shouldRegister && !faceDownRegistered) {
            sensorManager = sensorManager
                ?: getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sensorManager?.registerListener(
                    faceDownListener, it, SensorManager.SENSOR_DELAY_NORMAL)
                faceDownRegistered = true
            }
        } else if (!shouldRegister && faceDownRegistered) {
            sensorManager?.unregisterListener(faceDownListener)
            faceDownRegistered = false
            faceDownSince = 0L
        }
    }

    override fun onPause() {
        resumed = false
        mainHandler.removeCallbacks(volumeDownLongPress)
        volumeDownPressed = false
        volumeDownLongHandled = false
        // 画面OFFでは見張りも再生も止めて電池を守る
        mainHandler.removeCallbacks(playerWatchdog)
        updateFaceDownRegistration()
        stopRecognizer()
        if (cameraMode == CameraMode.PREVIEW) closeCameraMode() else closeCamera()
        if (cameraMode == CameraMode.ASKING) {
            CharmRuntime.setPhoto("タップで送るか、×か音量下長押しで戻ってね")
        }
        stopPlayer()
        CharmRuntime.attachVideoSurface(null)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(playerWatchdog)
        mainHandler.removeCallbacks(volumeDownLongPress)
        stopTts()
        runCatching { tts?.shutdown() }
        tts = null; ttsReady = false
        stopRecognizer()
        closeCamera()
        cameraThread?.quitSafely()
        cameraThread = null
        CharmRuntime.removeListener(runtimeListener)
        stopPlayer()
        CharmRuntime.attachVideoSurface(null)
        liveSurface?.release()
        liveSurface = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ROUTE = "launch_route"
        const val EXTRA_ATTEMPT = "relaunch_attempt"
        const val ROUND_PX = 466
        const val VOLUME_DOWN_LONG_PRESS_MS = 500L

        /**
         * 丸画面への起動オプション。displayId=2に加え、466x466のboundsと
         * 全画面ウィンドウモード(1=FULLSCREEN、hidden APIのため反射)を明示し、
         * 小さいウィンドウ状態を引きずらないようにする。
         */
        fun roundLaunchOptions(): ActivityOptions {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(2)
            options.launchBounds = Rect(0, 0, ROUND_PX, ROUND_PX)
            runCatching {
                val method = ActivityOptions::class.java.getMethod(
                    "setLaunchWindowingMode", Int::class.javaPrimitiveType)
                method.invoke(options, 1)
            }
            return options
        }
    }

    /** 円の外側を背景色で塗るマスク。ライブ映像時は余白色に合わせる。 */
    private class CircleMaskView(context: android.content.Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        var maskColor: Int
            get() = paint.color
            set(value) {
                if (paint.color != value) {
                    paint.color = value
                    invalidate()
                }
            }
        override fun onDraw(canvas: Canvas) {
            val size = minOf(width, height).toFloat()
            val cx = width / 2f
            val cy = height / 2f
            val path = Path().apply {
                addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
                addCircle(cx, cy, size / 2f, Path.Direction.CCW)
                fillType = Path.FillType.EVEN_ODD
            }
            canvas.drawPath(path, paint)
        }
    }

    /** 外周ステータスリング。接続状態で色が変わる。 */
    private class StatusRingView(context: android.content.Context) : View(context) {
        var state: CharmRuntime.ConnState = CharmRuntime.ConnState.DISCONNECTED
        var callPhase: CharmRuntime.CallPhase = CharmRuntime.CallPhase.IDLE
        var hangupSeconds: Int = 0
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }

        override fun onDraw(canvas: Canvas) {
            paint.color = when (callPhase) {
                CharmRuntime.CallPhase.CONNECTING -> Color.rgb(52, 152, 219)
                CharmRuntime.CallPhase.LISTENING -> Color.rgb(0, 206, 201)
                CharmRuntime.CallPhase.THINKING -> Color.rgb(155, 89, 182)
                CharmRuntime.CallPhase.SPEAKING -> Color.rgb(46, 204, 113)
                CharmRuntime.CallPhase.IDLE -> when (state) {
                CharmRuntime.ConnState.CONNECTED -> Color.rgb(46, 204, 113)   // エメラルド
                CharmRuntime.ConnState.CONNECTING -> Color.rgb(52, 152, 219)  // スカイブルー
                CharmRuntime.ConnState.DISCONNECTED -> Color.rgb(243, 156, 18) // アンバー
                CharmRuntime.ConnState.ERROR -> Color.rgb(231, 76, 60)        // 赤
                CharmRuntime.ConnState.UNPAIRED -> Color.GRAY
                CharmRuntime.ConnState.STOPPED -> Color.DKGRAY
                }
            }
            val size = minOf(width, height).toFloat()
            // 466px基準で比例させる(windowサイズが変わっても見た目を保つ)
            paint.strokeWidth = size * 10f / 466f
            val inset = size * 8f / 466f
            val rect = RectF(
                width / 2f - size / 2f + inset,
                height / 2f - size / 2f + inset,
                width / 2f + size / 2f - inset,
                height / 2f + size / 2f - inset,
            )
            canvas.drawArc(rect, -90f, 360f, false, paint)
            if (hangupSeconds > 0) {
                // 無音カウントダウン: アンバーで残量を描く
                paint.color = Color.rgb(243, 156, 18)
                canvas.drawArc(rect, -90f, 360f * hangupSeconds / 5f, false, paint)
            }
        }
    }
}
