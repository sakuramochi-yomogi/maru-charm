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
import android.content.ContentValues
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
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.provider.MediaStore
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
    // 2.7: アバター (静止画/待機動画/ライブ映像) をまとめる外側コンテナ。
    // 加速度センサーの動きはこのコンテナの平行移動/回転だけで付け、
    // 内側の動画transform (縦横比・倍率) や字幕・ボタンには触らない。
    private lateinit var avatarContainer: FrameLayout
    // 3.2: 転んだときだけ頭上・周囲に出す転倒エフェクト (案A)。
    // 顔のパーツには重ねないので二重目やズレが起きない。
    private lateinit var fallEffectView: FallEffectView
    // 5.3: 撫で・引っ張りの喜びエフェクト (ハート/星)
    private lateinit var petEffectView: PetEffectView
    private var lastPetVibrateAtMs = 0L
    private var suppressTapUntilMs = 0L
    private val petTracker = PetGestureTracker(
        onPet = { x, y, first -> onPetStroke(x, y, first) },
        onPullRelease = { distance, dirX -> onPullReleased(distance, dirX) },
    )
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
    private lateinit var tubeButton: TextView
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
    // 3.3: ローカル保存カメラ (音声で起動/シャッター、Museへ送らない)。
    // localSaveMode の間、撮影はギャラリー保存になり質問送信はしない。
    private var localSaveMode = false
    private var pendingAutoCapture = false
    private var localShutterListener: LocalVoiceListener? = null
    private var localShutterDeadlineMs = 0L
    // 5.9: プレビュー中に一瞬裏へ行っても即閉じない。短時間の
    // onPause は状態を保持し、復帰でプレビュー/シャッター待ちを
    // 再開する。保持期限を過ぎたら閉じる。
    private var previewSuspended = false
    private val previewSuspendTimeout = Runnable {
        if (previewSuspended && !resumed &&
            cameraMode == CameraMode.PREVIEW) {
            previewSuspended = false
            closeCameraMode("onPause保持期限切れ (裏のままだった)")
        }
    }
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var lastSpokenReply = ""
    private var resumed = false
    // 6.8: 前面復帰直後にシステムが一時的にバーを出すことがあるため、
    // 少し遅らせてもう一度隠すための予約。前面のときだけ実行する。
    private val hideSystemBarsAgain = Runnable {
        if (resumed && !isFinishing && !isDestroyed) hideSystemBars()
    }
    private var faceDownRegistered = false

    // --- アバターの動き (2.7 加速度センサー) ---
    // 傾き (重力成分) でその方向へ走り、強い揺れ (重力を除いた加速度) で
    // 転ぶ。センサー登録とアニメーションは丸画面表示中だけ (電池配慮)。
    private var motionRegistered = false
    private var motionFrameRunning = false
    private var gravityX = 0f
    private var gravityY = 9.81f
    private var gravityZ = 0f
    private var gravityReady = false
    // 表示座標系へ直した傾き (診断・判定用)。display rotationで補正する。
    private var tiltX = 0f
    private var tiltY = 9.81f
    private var tiltZ = 0f
    private var motionPosX = 0f
    private var motionVelX = 0f
    private var bouncePhase = 0f
    private var bounceAmp = 0f
    private var fallStartedAtMs = 0L
    private var fallDirection = 1f
    private var fallCount = 0
    private var lastMotionFrameAtMs = 0L
    private var motionDiag = "まだ動いてないよ"
    // 6.14: スプリング反応の開始時刻と、省電力フレーム間隔の現在値
    private var springStartedAtMs = 0L
    private var frameIntervalMs = 16L
    private var lastWakeTiltX = 0f

    /**
     * 5.3: 撫で・引っ張りの検出。タップ自体は止めずに観察だけし、
     * なぞり距離でジェスチャが成立したら指離しのタップを抑止する。
     * ボタン (ライト/戻る/再試行) の上から始まったタッチと、
     * カメラ/写真画面では無効。
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // 6.14: 省電力で間引いていてもタッチで即座に通常頻度へ戻す
        if (event.actionMasked == MotionEvent.ACTION_DOWN ||
            event.actionMasked == MotionEvent.ACTION_MOVE) wakeMotionFrame()
        if (CharmRuntime.petTouchEnabled(this) &&
            cameraMode == CameraMode.OFF &&
            !CharmRuntime.photoBusy && !CharmRuntime.photoFailed &&
            CharmRuntime.photoReply.isEmpty()) {
            val onButton = event.actionMasked == MotionEvent.ACTION_DOWN &&
                listOf(backButton, torchButton, tubeButton, retryButton).any { btn ->
                    btn.visibility == View.VISIBLE &&
                        event.x >= btn.left && event.x <= btn.right &&
                        event.y >= btn.top && event.y <= btn.bottom
                }
            if (!onButton) {
                val unit = (rootView.width.takeIf { it > 0 } ?: ROUND_PX)
                    .toFloat() / ROUND_PX
                petTracker.onTouch(event, unit)
                if (petTracker.consumed) {
                    suppressTapUntilMs = System.currentTimeMillis() + 450
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun onPetStroke(x: Float, y: Float, first: Boolean) {
        val unit = (rootView.width.takeIf { it > 0 } ?: ROUND_PX)
            .toFloat() / ROUND_PX
        // 通話中は控えめ: ハート少なめ、音なし、振動も弱く間引く
        petEffectView.burst(x, y, unit,
            count = if (CharmRuntime.inCall) 3 else 6)
        val now = System.currentTimeMillis()
        if (now - lastPetVibrateAtMs > 350) {
            lastPetVibrateAtMs = now
            vibrateShort()
        }
        if (first && !CharmRuntime.inCall) EarconPlayer.playPetChime()
    }

    private fun onPullReleased(distancePx: Float, dirX: Float) {
        val unit = (rootView.width.takeIf { it > 0 } ?: ROUND_PX)
            .toFloat() / ROUND_PX
        val cx = rootView.width / 2f
        val cy = rootView.height * 0.38f
        petEffectView.burst(cx, cy, unit,
            count = if (CharmRuntime.inCall) 4 else 8)
        vibrateShort()
        if (!CharmRuntime.inCall) {
            EarconPlayer.playPetChime()
            // 強く引っぱって離すと転ぶ (転倒エフェクトも出る)
            if (distancePx >= PetGestureTracker.PULL_FALL_DISTANCE &&
                System.currentTimeMillis() - fallStartedAtMs > 2600) {
                fallStartedAtMs = System.currentTimeMillis()
                fallDirection = dirX
                fallCount++
            }
        }
    }

    private val runtimeListener: () -> Unit = {
        runOnUiThread { if (::ringView.isInitialized) refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 2.6: Hey Muse 検出時にロック画面の上へ丸画面を出し、画面も点ける
        // (マニフェストの showWhenLocked / turnScreenOn と二重に指定する)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        // 6.1: 外画面だけスリープして会話が続く問題対策。丸画面表示中は点灯維持。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        launchRoute = intent?.getStringExtra(EXTRA_ROUTE) ?: "direct"
        // 小さいウィンドウ表示に引きずられないよう全画面を明示する。
        // (0.5まるガジェットで問題になった setDecorFitsSystemWindows(false) は使わない)
        applyRoundWindow()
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

        // 2.7: アバター一式の外側コンテナ。動きはここだけに付ける。
        // カメラ・写真・円マスク・リング・字幕・ボタンは外に置いたまま。
        avatarContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(avatarContainer)

        stillView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        avatarContainer.addView(stillView)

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
                    // 4.7: サイズ確定のたびに設定倍率を強制的に当て直す
                    applyVideoTransform(force = true)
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
        avatarContainer.addView(videoView)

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
        avatarContainer.addView(liveVideoView)

        // 3.2: 転倒中だけ表示する転倒エフェクト (Gemini監査の案A)。
        // 2.8〜3.1は >< 表情を顔へ重ねていたが、動く動画の顔に
        // 静止座標のテキストを重ねる構造そのものが二重目・ズレの
        // 原因だったため、顔には触らず頭上・周囲へ回る星 (ピヨピヨ)・
        // 汗マーク・衝撃線をCanvas描画する方式へ変えた。タップは透過。
        // avatarContainer の中ではなく root 直下。後から足す
        // カメラ・写真・円マスク・字幕・ボタンより下、アバターより上。
        fallEffectView = FallEffectView(this).apply {
            alpha = 0f
            visibility = View.INVISIBLE
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(fallEffectView)

        // 5.3: 撫で・引っ張りのハート/星。転倒エフェクトの上、
        // カメラ・字幕・ボタンより下。タップは透過する。
        petEffectView = PetEffectView(this).apply {
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(petEffectView)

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

        // まるチューブ入口 (6.6)。待機画面だけ、ライトボタンの下に小さく出す。
        // 相手アプリが入っていない端末では出さない。通話中・カメラ中は隠す
        // (表示切替は refresh 側)。
        tubeButton = TextView(this).apply {
            text = "まるチューブ"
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
            ).apply { topMargin = 96 }
            visibility = View.GONE
            setOnClickListener {
                vibrateShort()
                if (!TubeLink.open(this@RoundCharmActivity)) {
                    // 失敗しても短いお知らせだけ。通話・登録には影響させない
                    CharmRuntime.setNotice("まるチューブを開けなかったよ")
                    refresh()
                }
            }
        }
        root.addView(tubeButton)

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
            // 5.3: 撫で・引っ張りが成立したジェスチャの指離しでは
            // 通話開始/終了タップとして扱わない。
            if (System.currentTimeMillis() < suppressTapUntilMs) return@setOnClickListener
            when {
                CharmRuntime.photoReply.isNotEmpty() -> {
                    // 返信のあとそのまま話せる。通話も写真と同じ専用
                    // サブチャットなので、文脈が噛み合う (1.5)。
                    vibrateShort()
                    stopTts()
                    closePhotoUi()
                    triggerSpring()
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
                    if (!CharmRuntime.inCall) triggerSpring()
                    CharmRuntime.ensureConnected(this, force = true)
                    LinkForegroundService.toggleCall(this)
                }
            }
        }
        root.setOnLongClickListener {
            if (petTracker.consumed ||
                System.currentTimeMillis() < suppressTapUntilMs) {
                return@setOnLongClickListener true
            }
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
        // 3.3: ローカルカメラ依頼 (オフライン音声 / camera.* コマンド) を
        // 受け取る。表示中だけ処理し、受け取ったら1回で消える。
        if (resumed) {
            CharmRuntime.consumeLocalCameraAction(forLStand = false)
                ?.let { action ->
                handleLocalCameraAction(action)
            }
        }
        ringView.state = CharmRuntime.connState
        ringView.callPhase = CharmRuntime.callPhase
        ringView.hangupSeconds = CharmRuntime.hangupSeconds
        // 6.14: リングの状態連動アニメーション用
        ringView.motionEnabled = CharmRuntime.motionEnabled(this)
        ringView.micLevel = CharmRuntime.micLevel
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
                cameraMode == CameraMode.PREVIEW && localSaveMode ->
                    "「シャッター」で撮影 / 音量下でも撮影 / ×で戻る (保存は端末の中だけ)"
                cameraMode == CameraMode.PREVIEW -> "音量下で撮影 / ×か音量下長押しで戻る"
                cameraMode == CameraMode.ASKING ->
                    "質問を話してね / タップで送る / ×で戻る"
                CharmRuntime.photoFailed -> "送れなかったよ / タップで再試行 / ×で戻る"
                CharmRuntime.photoBusy -> CharmRuntime.photoStatus.ifBlank { "送ってるよ…" }
                CharmRuntime.photoReply.isNotEmpty() -> "タップで続けて話す / ×で閉じる"
                CharmRuntime.photoStatus.isNotEmpty() -> CharmRuntime.photoStatus
                CharmRuntime.noticeText.isNotEmpty() -> "タップでお知らせを消す"
                CharmRuntime.localActive ->
                    "ローカルで聞いてるよ…「ライト付けて」「カメラ起動」"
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
            if (::tubeButton.isInitialized) {
                // 待機中だけ表示 (通話中・カメラ/写真UI中は隠す)。
                // 相手が入っていない端末では常に出さない。
                tubeButton.visibility =
                    if (!photoUi && !CharmRuntime.inCall &&
                        TubeLink.isInstalled(this)) View.VISIBLE else View.GONE
            }
            retryButton.visibility =
                if (CharmRuntime.photoFailed && !CharmRuntime.photoBusy)
                    View.VISIBLE else View.GONE
            val heard = CharmRuntime.heardText.trim()
            // 送信直後に消えると「話した言葉が表示されない」になるため、
            // 送信中・返信・失敗の間も聞き取れた言葉を残す (1.5)。
            // 5.9: シャッター待ちが動いているか丸画面に小さく出す
            val shutterDiag = CharmRuntime.shutterDiag
            heardView.textSize = if (shutterDiag.isNotEmpty() &&
                cameraMode == CameraMode.PREVIEW && localSaveMode) 15f else 20f
            heardView.text = when {
                cameraMode == CameraMode.PREVIEW && localSaveMode &&
                    shutterDiag.isNotEmpty() -> shutterDiag
                cameraMode == CameraMode.PREVIEW && localSaveMode ->
                    "● シャッター待ちを始めてるよ…"
                heard.isNotEmpty() &&
                    (cameraMode == CameraMode.ASKING || CharmRuntime.localActive ||
                        localSaveMode) -> "あなた: 「$heard」"
                cameraMode == CameraMode.ASKING -> "聞いてるよ…話してね"
                CharmRuntime.localActive -> "ローカルで聞いてるよ…話してね"
                else -> ""
            }
            heardView.visibility =
                if (cameraMode == CameraMode.ASKING || CharmRuntime.photoBusy ||
                    CharmRuntime.photoFailed || CharmRuntime.photoReply.isNotEmpty() ||
                    CharmRuntime.localActive ||
                    (cameraMode == CameraMode.PREVIEW && localSaveMode))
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
        updateMotionRegistration()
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
        // 6.14: 通話開始の瞬間に弾む (ウェイク検出・タップ・音声いずれも)
        if (!wasInCall && inCallNow) triggerSpring()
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
            else -> {
                // 6.9/6.12: 通話外の待機中、音楽再生中ならヘッドホン姿を
                // 優先する。公式 playing_music があれば公式、無ければ
                // ローカル動画 (今のアバターに合わせて自動/手動選択)。
                val music = if (!CharmRuntime.inCall &&
                    CharmCommands.isMusicPlaying(this)
                ) CharmRuntime.musicClip(this).file else null
                if (music != null) "音楽" to music
                else "待機" to assets.idleClip
            }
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
                    // 4.6: 静止画だけのときも設定倍率を掛ける。1.0のままだと
                    // 中央クロップでアップに見えた (4.5実機「引きじゃなくて
                    // アップになる」)。
                    val zoom = CharmRuntime.liveZoomFactor(this)
                    stillView.scaleX = zoom
                    stillView.scaleY = zoom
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
                    // 4.7: 映像サイズが分かった直後に設定倍率を強制適用
                    applyVideoTransform(force = true)
                    recordDiagnostics()
                }
            }
            mp.setOnInfoListener { infoPlayer, what, _ ->
                if (player === infoPlayer &&
                    what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    // 最初のフレームが出たら下敷きの静止画を引く
                    setVis(stillView, View.GONE)
                    applyVideoTransform(force = true)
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
                // 4.7: 準備完了直後に設定倍率を強制適用 (アップ化防止)
                applyVideoTransform(force = true)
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
                            val zoom = CharmRuntime.liveZoomFactor(
                                this@RoundCharmActivity)
                            stillView.scaleX = zoom
                            stillView.scaleY = zoom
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
        // ただし0.7はアップになって端が切れたため(実機)、全体に
        // 設定倍率(全体0.60/小0.75/中0.85/大1.0、デフォルト中)を掛けて、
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
                appendLine("まるチャーム診断 ${CharmRuntime.appVersion(this@RoundCharmActivity)}")
                appendLine("起動経路: $launchRoute")
                appendLine("丸画面起動: ${CharmRuntime.roundLaunchDiag}")
                appendLine("カメラ依頼: ${CharmRuntime.pendingLocalCameraDiag()}")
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
                appendLine(CharmRuntime.extraAvatarDiag(this@RoundCharmActivity))
                appendLine("通話: ${CharmRuntime.callPhase} / ${CharmRuntime.callStatus}" +
                    " / 音の優先権: ${CharmRuntime.callAudioFocusDiag}")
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
                appendLine("ローカル音声: 設定=" +
                    "${if (CharmRuntime.localVoiceEnabled(this@RoundCharmActivity)) "ON" else "OFF"}" +
                    " / 聞き取り中=${CharmRuntime.localActive}" +
                    " / ローカルカメラ=${CharmRuntime.localCameraSessionActive()}" +
                    " / ${CharmRuntime.localStatus}" +
                    " / 直近=${CharmRuntime.localDiag}")
                appendLine("Hey Muse: ${CharmRuntime.wakeDiag(this@RoundCharmActivity)}")
                appendLine(CharmRuntime.lStandDiag(this@RoundCharmActivity))
                appendLine("アバターの動き: $motionDiag")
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
     * 5.7: 丸画面ウィンドウを466x466全画面へ明示的に戻す。
     * onCreate だけでなく onResume / onNewIntent でも呼ぶ。5.6で
     * CLEAR_TASK を外したあと、閉じた状態で四角枠 (小さい矩形
     * ウィンドウ状態) が残りやすくなったため、タスクが保持した
     * 古いウィンドウ状態を前面復帰のたびに上書きする。あわせて
     * アバターの移動/回転/伸縮 (傾き・引っ張りの残像) も中央へ
     * 戻し、円形表示から始める。
     */
    private fun applyRoundWindow() {
        window.addFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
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
        if (::avatarContainer.isInitialized) {
            avatarContainer.translationX = 0f
            avatarContainer.translationY = 0f
            avatarContainer.rotation = 0f
            avatarContainer.scaleX = 1f
            avatarContainer.scaleY = 1f
            motionPosX = 0f
            motionVelX = 0f
        }
        if (::rootView.isInitialized) {
            rootView.setBackgroundColor(Color.BLACK)
            rootView.requestLayout()
            rootView.invalidate()
        }
        if (::maskView.isInitialized) maskView.invalidate()
        if (::ringView.isInitialized) ringView.invalidate()
    }

    /**
     * システムバー(上部の通知領域など)を隠す。0.3実機で全画面466x466には
     * なったが上部に暗い帯が残ったため、InsetsControllerで隠し、色も透明化。
     * setDecorFitsSystemWindows(false) 単独は使わない(まるガジェット0.5の教訓)。
     * バーが再表示されることがあるので、フォーカス取得時とonResumeでも呼ぶ。
     */
    private fun hideSystemBars() {
        // 6.8: 透明バーの背後にシステムが付ける暗い影 (scrim) を消す。
        // 別アプリ (まるチューブ) から前面へ戻った直後に、丸画面上部の
        // 通知領域が暗い帯として残る実機報告への対策。
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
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

    /**
     * 6.8: 前面復帰の直後は、hideSystemBars() の後にシステムがバーを
     * 一時的に出し直すことがある (別アプリからの移動で上部が暗くなった
     * 実機報告)。300ms / 800ms 後にもう一度隠す。実行は前面のときだけ
     * (hideSystemBarsAgain 側で判定)。表示状態そのものには触らない。
     */
    private fun scheduleHideSystemBarsAgain() {
        mainHandler.removeCallbacks(hideSystemBarsAgain)
        mainHandler.postDelayed(hideSystemBarsAgain, 300)
        mainHandler.postDelayed(hideSystemBarsAgain, 800)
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
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 5.7: 四角枠の残像対策と、時計のまま問題の切り分け診断
        applyRoundWindow()
        CharmRuntime.setRoundLaunchDiag(
            "丸画面が前面に出た (経路=$launchRoute" +
                " / displayId=${display?.displayId}" +
                " / decor=${window.decorView.width}x${window.decorView.height})")
        CharmRuntime.noteWakeEvent("丸画面が前面に出た ($launchRoute)")
        // 4.7: 音声カメラ依頼側が「丸画面が前面か」を判定できるように
        CharmRuntime.setRoundResumed(true)
        // 4.6: 丸画面が前面に出ている間はL字スタンド表示中ではない。
        // L字のまま閉じたときに残ったフラグをここでも必ず下ろす
        // (音声カメラの宛先・Hey Muse の丸画面起動のため)。
        CharmRuntime.setLStandState(false, CharmRuntime.hingeAngleDeg, null)
        // 4.6: 閉じた直後は表示倍率を強制的に当て直す (アップ化防止)
        applyVideoTransform(force = true)
        applyLiveVideoTransform(force = true)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        updateFaceDownRegistration()
        updateMotionRegistration()
        hideSystemBars()
        scheduleHideSystemBarsAgain()
        // onPauseで外したライブ映像Surfaceを付け直す
        if (::liveVideoView.isInitialized) {
            liveVideoView.surfaceTexture?.let { st ->
                if (liveSurface == null) liveSurface = Surface(st)
                CharmRuntime.attachVideoSurface(liveSurface)
            }
        }
        CharmRuntime.ensureConnected(this, force = true)
        // 5.9: onPauseで保持していたプレビューを復帰で再開する
        if (previewSuspended && cameraMode == CameraMode.PREVIEW) {
            previewSuspended = false
            mainHandler.removeCallbacks(previewSuspendTimeout)
            cameraView.visibility = View.VISIBLE
            if (localSaveMode) {
                CharmRuntime.setLocalCameraSession(true)
                localShutterDeadlineMs =
                    System.currentTimeMillis() + 90_000
                CharmRuntime.setLocalDiag(
                    "コマンド=カメラ / 結果=復帰でプレビュー再開")
            }
            if (cameraView.isAvailable) startCamera()
            if (localSaveMode) startLocalShutterListening()
        }
        refresh()
        // 1.7: 表示中だけ待機動画の見張りを回す
        mainHandler.removeCallbacks(playerWatchdog)
        mainHandler.postDelayed(playerWatchdog, 1000)
        scheduleFullscreenCheck()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        launchRoute = intent.getStringExtra(EXTRA_ROUTE) ?: launchRoute
        // 5.7: 既存タスクへ届いたときもウィンドウ状態を戻す
        applyRoundWindow()
        hideSystemBars()
        scheduleHideSystemBarsAgain()
        CharmRuntime.setRoundLaunchDiag(
            "丸画面へ新しい起動が届いた (経路=$launchRoute" +
                " / 前面=$resumed / displayId=${display?.displayId})")
        // 4.6: 既に丸画面が前面のときの音声カメラ依頼等をここで受ける
        if (resumed) refresh()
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
            val rootW = if (::rootView.isInitialized) rootView.width else 0
            val rootH = if (::rootView.isInitialized) rootView.height else 0
            if (bounds.width() < ROUND_PX - 6 ||
                bounds.height() < ROUND_PX - 6 ||
                (rootW in 1 until ROUND_PX - 6) ||
                (rootH in 1 until ROUND_PX - 6)) {
                // 5.7: まずウィンドウ状態を当て直し、それでも小さい
                // 場合だけ起動し直す (四角枠の残像対策)。診断にも残す。
                CharmRuntime.setRoundLaunchDiag(
                    "小さいウィンドウだった (bounds=" +
                        "${bounds.width()}x${bounds.height()}" +
                        " / root=${rootW}x${rootH} / 経路=$launchRoute)")
                applyRoundWindow()
                hideSystemBars()
                // 当て直しで戻るか少し待ってから、それでも小さい
                // 場合だけ起動し直す
                Handler(Looper.getMainLooper()).postDelayed({
                    if (isFinishing || isDestroyed) return@postDelayed
                    val b2 = windowManager.currentWindowMetrics.bounds
                    if (b2.width() >= ROUND_PX - 6 &&
                        b2.height() >= ROUND_PX - 6) {
                        CharmRuntime.setRoundLaunchDiag(
                            "ウィンドウを当て直して全画面に戻った " +
                                "(${b2.width()}x${b2.height()})")
                        return@postDelayed
                    }
                    startActivity(
                        Intent(this, RoundCharmActivity::class.java).apply {
                            putExtra(EXTRA_ROUTE,
                                "$launchRoute/relaunch${attempt + 1}")
                            putExtra(EXTRA_ATTEMPT, attempt + 1)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        }, roundLaunchOptions().toBundle())
                    finishAndRemoveTask()
                }, 700)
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
    /**
     * カメラプレビューを開く。localSave=true は3.3のローカル保存モード
     * (音声起動・シャッター、ギャラリー保存、Museへ送らない)。
     * autoCapture=true はプレビュー準備後に自動で1枚撮る (「写真撮って」)。
     */
    private fun openCameraMode(
        localSave: Boolean = false,
        autoCapture: Boolean = false,
    ) {
        if (checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            CharmRuntime.setPhoto("カメラの許可がいるよ。本体を開いてメイン画面で許可してね")
            if (localSave) {
                CharmRuntime.setLocalStatus(
                    "ローカル音声: カメラの許可がいるよ。メイン画面で許可してね")
                CharmRuntime.setLocalDiag(
                    "コマンド=カメラ起動 / 結果=失敗 / 理由=カメラ許可なし")
                CharmRuntime.setLocalCameraSession(false)
            }
            refresh()
            return
        }
        CharmRuntime.clearPhoto()
        localSaveMode = localSave
        pendingAutoCapture = autoCapture
        if (localSave) {
            CharmRuntime.setLocalCameraSession(true)
            localShutterDeadlineMs = System.currentTimeMillis() + 90_000
        }
        cameraMode = CameraMode.PREVIEW
        cameraView.visibility = View.VISIBLE
        photoView.visibility = View.GONE
        if (localSave) {
            CharmRuntime.setLocalDiag(
                "コマンド=カメラ起動 / 結果=丸画面でプレビュー表示" +
                    if (autoCapture) " (自動撮影)" else "")
        }
        refresh()
        if (cameraView.isAvailable) startCamera()
        // 5.7: プレビュー準備完了を待たず、開いた時点でシャッター
        // 待ちを始める。準備完了前に「シャッター」と言われても
        // capturePhoto 側で準備完了まで保留する。
        if (localSave) startLocalShutterListening()
    }

    /** ローカルカメラ依頼 ("open" / "photo" / "shutter") を処理する (3.3)。 */
    private fun handleLocalCameraAction(action: String) {
        if (CharmRuntime.photoBusy) {
            // 写真送信中は開けない。4.5からは依頼時点でセッションを
            // 立てないので、ここで下ろす必要もない。
            CharmRuntime.setLocalStatus(
                "ローカル音声: 写真を送ってる間はカメラを開けないよ")
            return
        }
        when (action) {
            "open" -> {
                if (cameraMode == CameraMode.PREVIEW) {
                    // 質問用プレビューでもローカル保存モードへ切り替える
                    localSaveMode = true
                    CharmRuntime.setLocalCameraSession(true)
                    localShutterDeadlineMs =
                        System.currentTimeMillis() + 90_000
                    startLocalShutterListening()
                    refresh()
                } else {
                    openCameraMode(localSave = true)
                }
            }
            "photo", "shutter" -> {
                if (cameraMode == CameraMode.PREVIEW) {
                    // 質問用プレビューでも、音声シャッターはローカル保存にする
                    localSaveMode = true
                    CharmRuntime.setLocalCameraSession(true)
                    capturePhoto()
                } else {
                    openCameraMode(localSave = true, autoCapture = true)
                }
            }
        }
    }

    /**
     * ローカルプレビュー中、「シャッター」「撮って」を端末内認識で待つ。
     * 通話中は通話マイクと競合するので始めない (シャッターは
     * camera.shutter コマンドかタップ/音量下で切る)。
     */
    private var localShutterVoskActive = false

    private fun startLocalShutterListening() {
        if (!localSaveMode || cameraMode != CameraMode.PREVIEW) return
        if (CharmRuntime.inCall) return
        if (localShutterListener != null || localShutterVoskActive) return
        if (System.currentTimeMillis() > localShutterDeadlineMs) return
        // 5.5: シャッター待ちも呼びかけ/コマンドで実績のある Vosk
        // 経路で聞く。従来の端末内 SpeechRecognizer は実機で
        // 「声が聞こえなかった」になり、シャッターが切れなかった。
        val started = LinkForegroundService.startShutterListening { text, voskOk ->
            localShutterVoskActive = false
            if (!localSaveMode || cameraMode != CameraMode.PREVIEW) {
                return@startShutterListening
            }
            if (!voskOk) {
                startLocalShutterListeningFallback()
                return@startShutterListening
            }
            val command = text?.let {
                LocalCommandParser.parse(it, inCameraPreview = true)
            } ?: LocalCommand.NONE
            when (command) {
                LocalCommand.SHUTTER -> {
                    CharmRuntime.setLocalDiag(
                        "コマンド=シャッター / 結果=撮影 / 認識=端末内認識(Vosk)" +
                            " / 聞き取り=「${text ?: "なし"}」判定=$command")
                    capturePhoto()
                }
                LocalCommand.CLOSE -> {
                    CharmRuntime.setLocalDiag(
                        "コマンド=閉じる / 結果=カメラを閉じた" +
                            " / 聞き取り=「${text ?: "なし"}」判定=$command")
                    CharmRuntime.setLocalStatus("ローカル音声: カメラを閉じたよ")
                    closeCameraMode("音声で閉じた")
                }
                else -> {
                    // 5.8: 何が聞こえてなぜ判定できなかったかを診断に残す
                    CharmRuntime.setLocalDiag(
                        "コマンド=シャッター待ち / 理由=判定できなかった" +
                            " / 聞き取り=「${text ?: "なし(時間切れ)"}」判定=$command")
                    mainHandler.postDelayed({
                        startLocalShutterListening()
                    }, 100)
                }
            }
        }
        if (started) {
            localShutterVoskActive = true
            return
        }
        startLocalShutterListeningFallback()
    }

    private fun startLocalShutterListeningFallback() {
        if (!localSaveMode || cameraMode != CameraMode.PREVIEW) return
        if (CharmRuntime.inCall) return
        if (localShutterListener != null) return
        if (System.currentTimeMillis() > localShutterDeadlineMs) return
        val listener = LocalVoiceListener(
            context = this,
            timeoutMs = 8_000,
            onPartial = { text -> CharmRuntime.setHeardText(text) },
            onResult = { text, errorCode, onDevice ->
                localShutterListener = null
                if (!localSaveMode || cameraMode != CameraMode.PREVIEW) {
                    return@LocalVoiceListener
                }
                val command = text?.let {
                    LocalCommandParser.parse(it, inCameraPreview = true)
                } ?: LocalCommand.NONE
                when (command) {
                    LocalCommand.SHUTTER -> {
                        CharmRuntime.setLocalDiag(
                            "コマンド=シャッター / 結果=撮影" +
                                " / 認識=${if (onDevice) "端末内認識" else "通常認識"}")
                        capturePhoto()
                    }
                    LocalCommand.CLOSE -> {
                        CharmRuntime.setLocalStatus(
                            "ローカル音声: カメラを閉じたよ")
                        closeCameraMode("音声で閉じた")
                    }
                    else -> {
                        // 3.5: 自動リトライは「声が聞こえなかった /
                        // 聞き取れなかった」だけに絞る。端末内日本語
                        // データ未導入・権限・ネットワーク系エラーで
                        // 90秒間ループし続けないよう、それ以外は即止めて
                        // 手動シャッターへ案内する
                        val retryable =
                            errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                                errorCode == SpeechRecognizer.ERROR_NO_MATCH
                        if (errorCode != 0) {
                            CharmRuntime.setLocalDiag(
                                "コマンド=シャッター待ち / 理由=" +
                                    LocalVoiceListener.errorLabel(errorCode) +
                                    if (retryable) "" else " / 音声待ち受け停止")
                        }
                        if (retryable) {
                            mainHandler.postDelayed({
                                startLocalShutterListening()
                            }, 400)
                        } else {
                            CharmRuntime.setHeardText("")
                            CharmRuntime.setNotice(
                                "音声シャッターを使えないよ。" +
                                    "音量下か画面タップで撮れるよ")
                            CharmRuntime.setLocalStatus(
                                "ローカル音声: 音声シャッターを止めたよ。" +
                                    "音量下か画面タップで撮れるよ")
                        }
                    }
                }
            },
        )
        localShutterListener = listener
        listener.start()
    }

    private fun stopLocalShutterListening() {
        if (localShutterVoskActive) {
            localShutterVoskActive = false
            LinkForegroundService.cancelShutterListening()
        }
        localShutterListener?.cancel()
        localShutterListener = null
    }

    /**
     * カメラプレビューを閉じる。4.7: 閉じた/エラーになった理由を
     * 診断 (localDiag) に残す。音声カメラが開かない・すぐ閉じる
     * 問題の切り分け用 (本文・画像は含めない)。
     */
    private fun closeCameraMode(reason: String = "手動/通常終了") {
        previewSuspended = false
        mainHandler.removeCallbacks(previewSuspendTimeout)
        CharmRuntime.setShutterDiag("")
        if (cameraMode == CameraMode.PREVIEW) {
            CharmRuntime.setLocalDiag(
                "コマンド=カメラ / 結果=閉じた / 理由=$reason")
        }
        stopRecognizer()
        stopLocalShutterListening()
        closeCamera()
        cameraMode = CameraMode.OFF
        localSaveMode = false
        pendingAutoCapture = false
        CharmRuntime.setLocalCameraSession(false)
        cameraView.visibility = View.GONE
        photoView.visibility = View.GONE
        CharmRuntime.clearPhoto()
        refresh()
    }

    /** カメラ・写真・返信・失敗画面から戻る (×ボタン / 音量下長押し / タップ)。 */
    private fun closePhotoUi() {
        previewSuspended = false
        mainHandler.removeCallbacks(previewSuspendTimeout)
        CharmRuntime.setShutterDiag("")
        stopTts()
        stopRecognizer()
        stopLocalShutterListening()
        closeCamera()
        cameraMode = CameraMode.OFF
        localSaveMode = false
        pendingAutoCapture = false
        CharmRuntime.setLocalCameraSession(false)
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
            closeCameraMode("エラー: カメラが見つからない")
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
            closeCameraMode("エラー: カメラのサイズが取れない")
            return
        }
        // 5.8: cameraThread/cameraHandler を先に用意する。従来は
        // imageReader のリスナー登録 (cameraHandler 使用) のあとで
        // 初期化していたため、初回は handler が null のまま登録され、
        // 撮影結果の受け取りスレッドが不定になっていた。
        if (cameraThread == null) {
            cameraThread = HandlerThread("maru-charm-camera").also { it.start() }
            cameraHandler = Handler(cameraThread!!.looper)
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
                        closeCameraMode("エラー: カメラデバイス ($error)")
                    }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            CharmRuntime.setPhoto("カメラを開けなかったよ (${e.javaClass.simpleName})")
            closeCameraMode("エラー: カメラを開けない (${e.javaClass.simpleName})")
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
                        // 3.3: ローカル保存モードでは「シャッター」待ちを始め、
                        // 「写真撮って」の場合は少し待って自動で撮る。
                        runOnUiThread {
                            if (localSaveMode &&
                                cameraMode == CameraMode.PREVIEW) {
                                if (pendingAutoCapture) {
                                    pendingAutoCapture = false
                                    mainHandler.postDelayed({
                                        if (localSaveMode &&
                                            cameraMode == CameraMode.PREVIEW) {
                                            capturePhoto()
                                        }
                                    }, 900)
                                } else {
                                    startLocalShutterListening()
                                }
                            }
                        }
                    } catch (_: Exception) { }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runOnUiThread {
                        CharmRuntime.setPhoto("カメラプレビューを作れなかったよ")
                        closeCameraMode("エラー: プレビュー作成失敗")
                    }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            CharmRuntime.setPhoto("カメラプレビューを作れなかったよ (${e.javaClass.simpleName})")
            closeCameraMode(
                "エラー: プレビュー作成失敗 (${e.javaClass.simpleName})")
        }
    }

    private fun capturePhoto() {
        stopLocalShutterListening()
        val device = cameraDevice
        val session = cameraSession
        val readerSurface = imageReader?.surface
        if (device == null || session == null || readerSurface == null) {
            // 5.7: 準備前にシャッターと言われたら捨てずに保留し、
            // プレビュー準備完了 (onConfigured) で撮る
            if (localSaveMode && cameraMode == CameraMode.PREVIEW) {
                pendingAutoCapture = true
                CharmRuntime.setLocalDiag(
                    "コマンド=シャッター / 結果=カメラ準備待ち (保留)")
                CharmRuntime.setNotice("カメラの準備ができたら撮るよ")
            } else {
                CharmRuntime.setPhoto("カメラの準備中だよ。少し待ってね")
            }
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

    /**
     * 撮影画像を処理する。質問用は縮小・回転してメモリに保持し音声質問を
     * 聞く (保存しない)。3.3のローカル保存モードではギャラリーへ保存し、
     * Museへは送らない。
     */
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
        if (localSaveMode) {
            savePhotoLocally(rotated)
            return
        }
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

    /**
     * 写真をギャラリー (Pictures/まるチャーム) へ保存する (3.3)。
     * MediaStore 経由なので追加の権限は要らない (Android 10+)。
     * Museへは送らない。保存先と結果を丸画面のお知らせに出す。
     * カメラスレッドから呼ばれる。
     */
    private fun savePhotoLocally(bitmap: Bitmap) {
        val stamp = java.text.SimpleDateFormat(
            "yyyyMMdd_HHmmss", java.util.Locale.JAPAN).format(java.util.Date())
        val fileName = "maru-charm_$stamp.jpg"
        val relativePath =
            Environment.DIRECTORY_PICTURES + "/まるチャーム"
        val result = runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("保存先を作れなかった")
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                } ?: error("保存先を開けなかった")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                runCatching { contentResolver.delete(uri, null, null) }
                throw e
            }
            fileName
        }
        runOnUiThread {
            closeCamera()
            cameraMode = CameraMode.OFF
            localSaveMode = false
            pendingAutoCapture = false
            CharmRuntime.setLocalCameraSession(false)
            cameraView.visibility = View.GONE
            if (result.isSuccess) {
                EarconPlayer.playLocalDoneChime()
                vibrateShort()
                val message = "写真を保存したよ ($relativePath/$fileName)"
                CharmRuntime.setLocalStatus("ローカル音声: $message")
                CharmRuntime.setLocalDiag(
                    "コマンド=写真保存 / 結果=成功 / 保存先=$relativePath")
                CharmRuntime.setNotice(message)
                photoView.setImageBitmap(bitmap)
                photoView.visibility = View.VISIBLE
                // 撮れた写真を少し見せてからアバターへ戻す
                mainHandler.postDelayed({
                    if (cameraMode == CameraMode.OFF &&
                        CharmRuntime.photoReply.isEmpty()) {
                        photoView.visibility = View.GONE
                        refresh()
                    }
                }, 3_500)
            } else {
                val reason = "写真を保存できなかったよ " +
                    "(${result.exceptionOrNull()?.javaClass?.simpleName})"
                CharmRuntime.setLocalStatus("ローカル音声: $reason")
                CharmRuntime.setLocalDiag(
                    "コマンド=写真保存 / 結果=失敗 " +
                        "(${result.exceptionOrNull()?.javaClass?.simpleName})")
                CharmRuntime.setNotice(reason)
                photoView.visibility = View.GONE
            }
            refresh()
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
            closeCameraMode("送る写真がない")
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

    // --- アバターの動き (2.7) ---
    // 傾けるとその方向へ走るように移動+傾き+上下バウンドし、強く振ると
    // 転んで起き上がる。静止すれば中央へ戻る。動きは avatarContainer の
    // 平行移動/回転だけで付け、動画transform・余白色・字幕・ボタンは
    // 一切変えない。通話中は控えめ (3割)、カメラ/写真中は止めて中央へ。
    private val motionListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values.getOrNull(0) ?: return
            val y = event.values.getOrNull(1) ?: return
            val z = event.values.getOrNull(2) ?: return
            if (!gravityReady) {
                gravityX = x; gravityY = y; gravityZ = z; gravityReady = true
            }
            // 重力を除いた揺れ (転ぶ判定用) は更新前の重力で測る
            val linearX = x - gravityX
            val linearY = y - gravityY
            val linearZ = z - gravityZ
            // 重力成分をゆっくり追う (傾き判定用)
            val alpha = 0.15f
            gravityX += alpha * (x - gravityX)
            gravityY += alpha * (y - gravityY)
            gravityZ += alpha * (z - gravityZ)
            val (dispGravityX, dispGravityY) =
                toDisplayVector(gravityX, gravityY)
            tiltX = dispGravityX; tiltY = dispGravityY; tiltZ = gravityZ
            // 6.14: 傾きが変わったら省電力間引きから即復帰
            if (kotlin.math.abs(tiltX - lastWakeTiltX) > 0.35f) {
                lastWakeTiltX = tiltX
                wakeMotionFrame()
            }
            val (dispLinearX, dispLinearY) = toDisplayVector(linearX, linearY)
            val shake = kotlin.math.sqrt(
                dispLinearX * dispLinearX + dispLinearY * dispLinearY +
                    linearZ * linearZ)
            val threshold = when (CharmRuntime.motionStrength(
                this@RoundCharmActivity)) { 0 -> 20f; 2 -> 12.5f; else -> 16f }
            val now = System.currentTimeMillis()
            val photoUi = cameraMode != CameraMode.OFF ||
                CharmRuntime.photoBusy || CharmRuntime.photoFailed ||
                CharmRuntime.photoReply.isNotEmpty()
            if (shake > threshold && resumed && !CharmRuntime.inCall &&
                !photoUi && now - fallStartedAtMs > 2600) {
                fallStartedAtMs = now
                fallCount++
                wakeMotionFrame()
                fallDirection = when {
                    kotlin.math.abs(dispLinearX) > 3f ->
                        if (dispLinearX > 0) 1f else -1f
                    motionPosX != 0f -> if (motionPosX > 0) 1f else -1f
                    else -> 1f
                }
                vibrateShort()
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /**
     * センサー値 (端末の自然な向き基準) を丸画面の表示座標系へ直す。
     * 閉じた状態では表示が回転していることがあるため、display rotation
     * で補正しないと走る方向が逆になる。
     */
    private fun toDisplayVector(x: Float, y: Float): Pair<Float, Float> =
        when (display?.rotation) {
            Surface.ROTATION_90 -> Pair(y, -x)
            Surface.ROTATION_180 -> Pair(-x, -y)
            Surface.ROTATION_270 -> Pair(-y, x)
            else -> Pair(x, y)
        }

    private val motionFrame = object : Runnable {
        override fun run() {
            if (!motionFrameRunning) return
            // 6.14: 動きが無いときは間隔を落として省電力にする。
            // センサー変化・タッチ・通話開始で wakeMotionFrame() が
            // 即座に通常頻度へ戻すので反応は遅れない。
            frameIntervalMs = stepMotion()
            mainHandler.postDelayed(this, frameIntervalMs)
        }
    }

    /** 省電力間引き中でも次のフレームをすぐ回す。 */
    private fun wakeMotionFrame() {
        if (!motionFrameRunning) return
        if (frameIntervalMs <= 16L) return
        frameIntervalMs = 16L
        mainHandler.removeCallbacks(motionFrame)
        mainHandler.post(motionFrame)
    }

    /** 6.14: スプリング反応を開始する (動き設定OFFでは何もしない)。 */
    private fun triggerSpring() {
        if (!CharmRuntime.motionEnabled(this)) return
        springStartedAtMs = System.currentTimeMillis()
        wakeMotionFrame()
    }

    /** 丸画面表示中かつ設定ONのときだけセンサーとアニメーションを回す。 */
    private fun updateMotionRegistration() {
        if (!::avatarContainer.isInitialized) return
        // 5.3: 撫で・引っ張りのアニメーションも同じフレームで回すため、
        // 動きOFFでも撫で反応ONならフレームだけ動かす (センサーは動きON時のみ)。
        val motionOn = CharmRuntime.motionEnabled(this)
        val shouldRegister = resumed && (motionOn || CharmRuntime.petTouchEnabled(this))
        if (shouldRegister && !motionRegistered) {
            if (motionOn) {
                sensorManager = sensorManager
                    ?: getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                    sensorManager?.registerListener(
                        motionListener, it, SensorManager.SENSOR_DELAY_UI)
                }
            }
            motionRegistered = true
            if (!motionFrameRunning) {
                motionFrameRunning = true
                lastMotionFrameAtMs = System.currentTimeMillis()
                mainHandler.post(motionFrame)
            }
        } else if (!shouldRegister && motionRegistered) {
            sensorManager?.unregisterListener(motionListener)
            motionRegistered = false
            motionFrameRunning = false
            mainHandler.removeCallbacks(motionFrame)
            resetMotionTransform()
        }
    }

    private fun resetMotionTransform() {
        motionPosX = 0f; motionVelX = 0f; bounceAmp = 0f
        fallStartedAtMs = 0L
        springStartedAtMs = 0L
        if (::avatarContainer.isInitialized) {
            avatarContainer.translationX = 0f
            avatarContainer.translationY = 0f
            avatarContainer.rotation = 0f
            avatarContainer.scaleX = 1f
            avatarContainer.scaleY = 1f
        }
        if (::fallEffectView.isInitialized) fallEffectView.clear()
        petTracker.reset()
        if (::petEffectView.isInitialized) petEffectView.clear()
    }

    /** 1フレーム進め、次フレームまでの間隔(ms)を返す (6.14省電力)。 */
    private fun stepMotion(): Long {
        if (!::avatarContainer.isInitialized) return 500L
        val now = System.currentTimeMillis()
        val dt = ((now - lastMotionFrameAtMs) / 1000f).coerceIn(0.008f, 0.05f)
        lastMotionFrameAtMs = now
        val strength = when (CharmRuntime.motionStrength(this)) {
            0 -> 0.55f; 2 -> 1.45f; else -> 1f
        }
        val photoUi = cameraMode != CameraMode.OFF ||
            CharmRuntime.photoBusy || CharmRuntime.photoFailed ||
            CharmRuntime.photoReply.isNotEmpty()
        val factor = when {
            photoUi -> 0f
            CharmRuntime.inCall -> 0.3f
            else -> 1f
        }
        val scale = (avatarContainer.width.takeIf { it > 0 } ?: ROUND_PX)
            .toFloat() / ROUND_PX
        // 右へ傾けると表示座標系の重力Xはマイナスになる。下り坂=右へ走る。
        val tiltRun = -tiltX
        val beyondDeadzone = if (kotlin.math.abs(tiltRun) < 0.8f) 0f
            else tiltRun - 0.8f * kotlin.math.sign(tiltRun)
        val normalized = (beyondDeadzone / 4.5f).coerceIn(-1f, 1f)
        val targetX = normalized * 52f * strength * factor * scale
        val prevPosX = motionPosX
        val lerp = 1f - kotlin.math.exp(-dt * 5.5f)
        motionPosX += (targetX - motionPosX) * lerp
        val instantVel = (motionPosX - prevPosX) / dt
        motionVelX += (instantVel - motionVelX) * 0.25f
        // 走っている間だけ上下に弾む
        val speedNorm = (kotlin.math.abs(normalized) * 0.8f +
            kotlin.math.abs(motionVelX) / 260f).coerceIn(0f, 1f) *
            if (photoUi) 0f else 1f
        bounceAmp += (speedNorm - bounceAmp) * (1f - kotlin.math.exp(-dt * 6f))
        if (bounceAmp > 0.03f) bouncePhase += dt * (6f + 9f * bounceAmp)
        val bobY = -kotlin.math.abs(kotlin.math.sin(bouncePhase)) *
            11f * strength * factor * bounceAmp * scale
        var rotation = (normalized * 13f + motionVelX * 0.015f)
            .coerceIn(-16f, 16f) * strength * factor
        var shiftX = 0f
        var dropY = 0f
        var squashY = 1f
        // 転ぶ: 倒れる → 少し寝転がる → 起き上がる (行き過ぎて戻る)
        val fallT = if (fallStartedAtMs == 0L) 1f
            else (now - fallStartedAtMs) / 1500f
        if (fallT < 1f && !photoUi) {
            when {
                fallT < 0.32f -> {
                    val p = fallT / 0.32f
                    val eased = p * p
                    rotation = 82f * fallDirection * eased
                    dropY = 24f * eased * scale
                    shiftX = 18f * fallDirection * eased * scale
                    squashY = 1f - 0.08f * eased
                }
                fallT < 0.58f -> {
                    val p = (fallT - 0.32f) / 0.26f
                    rotation = 82f * fallDirection +
                        kotlin.math.sin(p * kotlin.math.PI.toFloat() * 2f) *
                        4f * fallDirection * (1f - p)
                    dropY = 24f * scale
                    shiftX = 18f * fallDirection * scale
                    squashY = 0.94f
                }
                else -> {
                    val p = (fallT - 0.58f) / 0.42f
                    val c1 = 1.70158f
                    val c3 = c1 + 1f
                    val eased = 1f + c3 * (p - 1f) * (p - 1f) * (p - 1f) +
                        c1 * (p - 1f) * (p - 1f)
                    rotation = 82f * fallDirection * (1f - eased)
                    dropY = 24f * (1f - p) * scale
                    shiftX = 18f * fallDirection * (1f - p) * scale
                    squashY = 0.94f + 0.06f * p
                }
            }
        }
        if (avatarContainer.width > 0) {
            avatarContainer.pivotX = avatarContainer.width / 2f
            avatarContainer.pivotY = avatarContainer.height * 0.70f
        }
        // 5.3: 撫で・引っ張りを合成する。通話中は控えめ (0.4倍)、
        // カメラ/写真中は無効。引っ張り中は引く方向へ傾いて伸びる。
        petTracker.update(dt)
        val petFactor = when {
            photoUi || !CharmRuntime.petTouchEnabled(this) -> 0f
            CharmRuntime.inCall -> 0.4f
            else -> 1f
        }
        val petStretch = 1f + (petTracker.stretch(scale) - 1f) * petFactor
        val pullTilt = (petTracker.pullX / scale * 0.05f)
            .coerceIn(-7f, 7f) * petFactor
        avatarContainer.translationX = motionPosX + shiftX +
            petTracker.pullX * petFactor
        avatarContainer.translationY = bobY + dropY +
            petTracker.pullY * petFactor +
            petTracker.hopY(now, scale) * petFactor
        avatarContainer.rotation = rotation + pullTilt
        // 6.14: スプリング反応と静止画呼吸を既存モーションへ合成する。
        // 呼吸は静止画が見えているときだけ (動画再生中は二重になる)。
        val motionOn = CharmRuntime.motionEnabled(this)
        val spring = if (motionOn && !photoUi)
            SpringMotion.scale(springStartedAtMs, now) else 1f
        val stillShowing = ::stillView.isInitialized &&
            stillView.visibility == View.VISIBLE && !playerPrepared
        val breathX = if (motionOn && stillShowing && !photoUi)
            SpringMotion.breathScaleX(now) else 1f
        val breathY = if (motionOn && stillShowing && !photoUi)
            SpringMotion.breathScaleY(now) else 1f
        avatarContainer.scaleX = petStretch * spring * breathX
        avatarContainer.scaleY = squashY *
            (2f - petStretch).coerceAtLeast(0.9f) * spring * breathY
        // 3.2: 転倒エフェクトは倒れている間だけ。倒れるにつれて現れ、
        // 起き上がるにつれて消える。設定OFF・写真UI中は出さない。
        // 頭上・接地の基準点だけをアバターと同じ変換 (回転の中心=
        // 中央・高さ70%、縦つぶし→回転→平行移動) で写し、星や汗は
        // その周囲に画面座標で描く。顔の位置は一切使わないので、
        // 動画で顔が動いてもアバターが変わってもズレない。
        if (::fallEffectView.isInitialized) {
            val effectAlpha = if (!CharmRuntime.fallEffectEnabled(this) ||
                photoUi || fallT >= 1f) 0f
            else when {
                fallT < 0.32f -> (fallT / 0.32f).coerceIn(0f, 1f)
                fallT < 0.58f -> 1f
                else -> (1f - (fallT - 0.58f) / 0.42f).coerceIn(0f, 1f)
            }
            val containerW = (avatarContainer.width.takeIf { it > 0 }
                ?: ROUND_PX).toFloat()
            val containerH = (avatarContainer.height.takeIf { it > 0 }
                ?: ROUND_PX).toFloat()
            val pivotX = containerW / 2f
            val pivotY = containerH * 0.70f
            val rad = Math.toRadians(rotation.toDouble())
            val cosR = kotlin.math.cos(rad).toFloat()
            val sinR = kotlin.math.sin(rad).toFloat()
            fun anchor(normY: Float): Pair<Float, Float> {
                val dx = 0f
                val dy = (containerH * normY - pivotY) * squashY
                return Pair(
                    pivotX + dx * cosR - dy * sinR +
                        avatarContainer.translationX,
                    pivotY + dx * sinR + dy * cosR +
                        avatarContainer.translationY,
                )
            }
            val head = anchor(0.22f)
            val contact = anchor(0.86f)
            fallEffectView.update(
                effectAlpha = effectAlpha,
                headX = head.first, headY = head.second,
                contactX = contact.first, contactY = contact.second,
                fallT = fallT,
                direction = fallDirection,
                elapsedMs = if (fallStartedAtMs == 0L) 0L
                    else now - fallStartedAtMs,
            )
        }
        motionDiag = "設定=${if (CharmRuntime.motionEnabled(this)) "ON" else "OFF"}" +
            " 強さ=${CharmRuntime.motionStrengthLabel(this)}" +
            " 傾き x=${"%.1f".format(tiltX)} y=${"%.1f".format(tiltY)}" +
            " z=${"%.1f".format(tiltZ)}" +
            " 移動=${"%.0f".format(motionPosX)}px" +
            " 回転=${"%.0f".format(rotation)}度" +
            " 転倒=${fallCount}回" +
            " 転倒エフェクト=${if (CharmRuntime.fallEffectEnabled(this)) "ON" else "OFF"}" +
            " 撫で=${if (CharmRuntime.petTouchEnabled(this)) "ON" else "OFF"}" +
            "(${petTracker.petCount}回/引っ張り${petTracker.pullCount}回)" +
            " 表示回転=${display?.rotation}" +
            " フレーム=${frameIntervalMs}ms" +
            if (frameIntervalMs > 16L) "(省電力)" else ""
        // 6.14: 何か動いている間は通常頻度、静止画呼吸だけなら
        // 低頻度、それ以外は大きく間引く。復帰は wakeMotionFrame()。
        val petActive = petTracker.consumed ||
            kotlin.math.abs(petTracker.pullX) > 0.5f ||
            kotlin.math.abs(petTracker.pullY) > 0.5f ||
            petTracker.hopY(now, scale) != 0f
        val moving = kotlin.math.abs(targetX - motionPosX) > 0.6f ||
            bounceAmp > 0.03f || fallT < 1f || petActive ||
            SpringMotion.active(springStartedAtMs, now)
        return when {
            moving -> 16L
            motionOn && stillShowing && !photoUi -> 100L
            else -> 500L
        }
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
        mainHandler.removeCallbacks(hideSystemBarsAgain)
        CharmRuntime.setRoundResumed(false)
        // 5.7: 時計へ戻されたのか切り分けられるよう残す
        CharmRuntime.setRoundLaunchDiag(
            "丸画面が裏へ行った (経路=$launchRoute" +
                " / displayId=${display?.displayId}" +
                " / カメラ=$cameraMode / 通話=${CharmRuntime.callPhase})")
        mainHandler.removeCallbacks(volumeDownLongPress)
        volumeDownPressed = false
        volumeDownLongHandled = false
        // 画面OFFでは見張りも再生も止めて電池を守る
        mainHandler.removeCallbacks(playerWatchdog)
        updateFaceDownRegistration()
        // 画面OFFでは動きのセンサーも止めて中央へ戻す (電池配慮)
        updateMotionRegistration()
        stopRecognizer()
        stopLocalShutterListening()
        if (cameraMode == CameraMode.PREVIEW) {
            // 5.9: 即閉じない。カメラ実体だけ止めて状態を保持し、
            // 15秒以内に復帰したらプレビュー/シャッター待ちを再開。
            // 閉じた直後のフルスクリーン通知等で一瞬裏へ行く経路で
            // 開いた直後のカメラが消えるのを防ぐ。
            previewSuspended = true
            closeCamera()
            CharmRuntime.setLocalDiag(
                "コマンド=カメラ / 結果=onPauseで保持中" +
                    " / 15秒以内の復帰で再開")
            mainHandler.removeCallbacks(previewSuspendTimeout)
            mainHandler.postDelayed(previewSuspendTimeout, 15_000)
        } else closeCamera()
        if (cameraMode == CameraMode.ASKING) {
            CharmRuntime.setPhoto("タップで送るか、×か音量下長押しで戻ってね")
        }
        stopPlayer()
        CharmRuntime.attachVideoSurface(null)
        super.onPause()
    }

    override fun onDestroy() {
        previewSuspended = false
        mainHandler.removeCallbacks(previewSuspendTimeout)
        CharmRuntime.setShutterDiag("")
        CharmRuntime.setRoundResumed(false)
        motionFrameRunning = false
        mainHandler.removeCallbacks(motionFrame)
        if (motionRegistered) {
            sensorManager?.unregisterListener(motionListener)
            motionRegistered = false
        }
        mainHandler.removeCallbacks(playerWatchdog)
        mainHandler.removeCallbacks(volumeDownLongPress)
        stopTts()
        runCatching { tts?.shutdown() }
        tts = null; ttsReady = false
        stopRecognizer()
        stopLocalShutterListening()
        CharmRuntime.setLocalCameraSession(false)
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

    /**
     * 3.2: 転倒エフェクト (Gemini監査の案A)。顔のパーツは上書きせず、
     * 頭上で回る星 (ピヨピヨ)・汗マーク・接地の衝撃線をCanvasで描く。
     * 基準点 (頭上・接地) は stepMotion() がアバターの変換で写して
     * 渡すので転倒の移動・回転に追従し、描画自体は画面座標なので
     * 動画の顔の動きやアバターの絵柄に左右されない。
     */
    private class FallEffectView(context: Context) : View(context) {
        private var effectAlpha = 0f
        private var headX = 0f
        private var headY = 0f
        private var contactX = 0f
        private var contactY = 0f
        private var fallT = 1f
        private var direction = 1f
        private var elapsedMs = 0L
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        fun update(
            effectAlpha: Float, headX: Float, headY: Float,
            contactX: Float, contactY: Float, fallT: Float,
            direction: Float, elapsedMs: Long,
        ) {
            val wasVisible = visibility == View.VISIBLE
            this.effectAlpha = effectAlpha
            this.headX = headX; this.headY = headY
            this.contactX = contactX; this.contactY = contactY
            this.fallT = fallT; this.direction = direction
            this.elapsedMs = elapsedMs
            // 3.5: 透明度は描画色側の alpha 乗算だけで付ける。
            // View.alpha にも掛けると二重掛けで薄くなりすぎるため固定
            alpha = 1f
            visibility = if (effectAlpha > 0.02f) View.VISIBLE
                else View.INVISIBLE
            if (effectAlpha > 0.02f || wasVisible) invalidate()
        }

        fun clear() {
            effectAlpha = 0f
            alpha = 1f
            visibility = View.INVISIBLE
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (effectAlpha <= 0.02f || width == 0 || height == 0) return
            val unit = minOf(width, height).toFloat() / ROUND_PX
            val t = elapsedMs / 1000f
            // 倒れ切って頭が画面端へ寄っても、星が円の外へ消えないよう
            // 描画中心だけ内側へ寄せる (周囲の演出なので多少の寄せは
            // ズレとして見えない)。
            val cx = headX.coerceIn(width * 0.24f, width * 0.76f)
            val cy = headY.coerceIn(height * 0.15f, height * 0.85f)
            drawImpactLines(canvas, unit)
            drawSweat(canvas, cx, cy, unit, t)
            drawStars(canvas, cx, cy, unit, t)
        }

        /** 頭上を回る星3つ (ピヨピヨ)。 */
        private fun drawStars(
            canvas: Canvas, cx: Float, cy: Float, unit: Float, t: Float,
        ) {
            val orbitX = 92f * unit
            val orbitY = 30f * unit
            for (i in 0 until 3) {
                val angle = t * 4.4f * direction + i * 2.094f
                val x = cx + kotlin.math.cos(angle) * orbitX
                val y = cy + kotlin.math.sin(angle) * orbitY -
                    14f * unit
                val r = (16f + 3f * kotlin.math.sin(angle * 2f)) * unit
                val path = Path()
                for (k in 0 until 10) {
                    val a = -kotlin.math.PI.toFloat() / 2f +
                        k * kotlin.math.PI.toFloat() / 5f + t * 2.2f
                    val rr = if (k % 2 == 0) r else r * 0.45f
                    val px = x + kotlin.math.cos(a) * rr
                    val py = y + kotlin.math.sin(a) * rr
                    if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                fillPaint.color = Color.argb(
                    (235 * effectAlpha).toInt(), 255, 213, 79)
                canvas.drawPath(path, fillPaint)
                strokePaint.color = Color.argb(
                    (220 * effectAlpha).toInt(), 109, 76, 0)
                strokePaint.strokeWidth = 3f * unit
                canvas.drawPath(path, strokePaint)
            }
        }

        /** 頭の両脇で弾ける汗マーク。 */
        private fun drawSweat(
            canvas: Canvas, cx: Float, cy: Float, unit: Float, t: Float,
        ) {
            for (side in intArrayOf(-1, 1)) {
                val fly = (kotlin.math.sin(t * 7f + side) * 0.5f + 0.5f)
                val x = cx + side * (108f + 20f * fly) * unit
                val y = cy + (26f - 12f * fly) * unit
                val r = 13f * unit
                val path = Path().apply {
                    moveTo(0f, -r * 1.5f)
                    cubicTo(r * 0.9f, -r * 0.4f, r, r * 0.3f, r, r * 0.6f)
                    arcTo(RectF(-r, -r * 0.4f, r, r * 1.6f),
                        0f, 180f, false)
                    cubicTo(-r, r * 0.3f, -r * 0.9f, -r * 0.4f,
                        0f, -r * 1.5f)
                    close()
                }
                canvas.save()
                canvas.translate(x, y)
                canvas.rotate(side * 24f)
                fillPaint.color = Color.argb(
                    (225 * effectAlpha).toInt(), 129, 212, 250)
                canvas.drawPath(path, fillPaint)
                strokePaint.color = Color.argb(
                    (210 * effectAlpha).toInt(), 2, 119, 189)
                strokePaint.strokeWidth = 3f * unit
                canvas.drawPath(path, strokePaint)
                canvas.restore()
            }
        }

        /** 倒れた場所から広がる衝撃線。着地 (fallT≈0.36) で最も強い。 */
        private fun drawImpactLines(canvas: Canvas, unit: Float) {
            val d = (fallT - 0.36f) / 0.17f
            val intensity = kotlin.math.exp(-d * d)
            if (intensity < 0.05f) return
            val cx = contactX.coerceIn(width * 0.18f, width * 0.82f)
            val cy = contactY.coerceIn(height * 0.18f, height * 0.88f)
            for (i in -3..3) {
                val angle = Math.toRadians((-90 + i * 26).toDouble())
                val inner = 36f * unit
                val outer = (36f + 52f * intensity) * unit
                val x1 = cx + kotlin.math.cos(angle).toFloat() * inner
                val y1 = cy + kotlin.math.sin(angle).toFloat() * inner
                val x2 = cx + kotlin.math.cos(angle).toFloat() * outer
                val y2 = cy + kotlin.math.sin(angle).toFloat() * outer
                strokePaint.color = Color.argb(
                    (200 * effectAlpha * intensity).toInt(), 255, 255, 255)
                strokePaint.strokeWidth = 10f * unit
                canvas.drawLine(x1, y1, x2, y2, strokePaint)
                strokePaint.color = Color.argb(
                    (230 * effectAlpha * intensity).toInt(), 62, 48, 40)
                strokePaint.strokeWidth = 4.5f * unit
                canvas.drawLine(x1, y1, x2, y2, strokePaint)
            }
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

}
