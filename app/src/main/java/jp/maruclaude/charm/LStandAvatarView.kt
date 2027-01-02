package jp.maruclaude.charm

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import jp.nuits.muse.protocol.AvatarAssets
import java.io.File

/**
 * L字スタンドモード専用のアバター表示 (メイン画面 displayId=0)。
 *
 * 丸サブ画面 (displayId=2) 専用の RoundCharmActivity とは完全に別にし、
 * 閉じたときの丸画面の表示・倍率・復帰動作へ影響させない。
 * 公式同期アバター (待機/起床/作業動画・静止画)、通話中ライブ映像、
 * 通話状態リング、字幕、転倒エフェクトを、上半分の大きさに追従する
 * 大きな四角 (角丸) の中に表示する (4.0: 実機スクショで
 * 円の中に四角い映像と白い角が残ったため、無理に丸くせず四角表示に
 * した。表示倍率でできる余白はアバター端の色で埋める)。
 *
 * カメラボタン用に、四角の中へ背面カメラのプレビューを出し、撮影は
 * ギャラリー (Pictures/まるチャーム) へローカル保存する (Museへ送らない)。
 */
class LStandAvatarView(context: Context) : FrameLayout(context) {
    /** カメラプレビューの開閉が変わったとき (下半分ボタンの表示更新用)。 */
    var onCameraStateChanged: ((Boolean) -> Unit)? = null
    /** 保存結果などをメイン画面へ伝える (トースト表示用)。 */
    var onStatusMessage: ((String) -> Unit)? = null

    var cameraOpen: Boolean = false
        private set
    private var active = false
    // 4.5: ローカルカメラセッション (Hey Muse停止) を自分が立てたか。
    // 実際にカメラが開いたときだけ立て、閉じるときに自分が立てた分だけ
    // 下ろす (丸画面側のセッションを誤って消さない)。
    private var cameraSessionOwned = false
    // 4.5: 音声シャッターの自動撮影リトライ残り回数
    private var pendingAutoCaptureAttempts = 0
    // 5.5: プレビュー中の音声シャッター待ち (Vosk経路)
    private var shutterListening = false
    private var shutterDeadlineMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    // 4.4: avatarContainerは固定の枠 (余白色の背景ごと動かさない)。
    // 傾き・転倒の変形は内側のmotionContainer (アバター映像だけ) に
    // かける。枠・背景・リング・字幕は固定され、映像は枠内に収まる。
    private val avatarContainer = FrameLayout(context).apply {
        clipChildren = true
        clipToPadding = true
    }
    private val motionContainer = FrameLayout(context)
    private val stillView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }
    // 4.2: TextureViewは既定で不透明な黒面になるため、映像が描かれる前は
    // 下に敷いた静止画が見えるよう透明化する (真っ黒防止)。
    private val videoView = TextureView(context).apply {
        isOpaque = false
        alpha = 0f
    }
    private val liveVideoView = TextureView(context).apply {
        visibility = GONE
        isOpaque = false
    }
    private val cameraView = TextureView(context).apply { visibility = GONE }
    private val photoView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        visibility = GONE
    }
    // 6.14: 共通リング (L字は角丸四角)。通話中だけ状態連動で動く
    private val ringView = StatusRingView(context, roundedRect = true)
    private val fallEffectView = FallEffectView(context).apply {
        visibility = INVISIBLE
        isClickable = false
        isFocusable = false
    }
    // 5.3: 撫で・引っ張りの喜びエフェクト (ハート/星)。タップ透過。
    private val petEffectView = PetEffectView(context).apply {
        isClickable = false
        isFocusable = false
    }
    private var lastPetVibrateAtMs = 0L
    // 6.15: 短いタップ判定用 (指を置いた位置と時刻)
    private var tapDownX = 0f
    private var tapDownY = 0f
    private var tapDownAtMs = 0L
    private val petTracker = PetGestureTracker(
        onPet = { x, y, first -> onPetStroke(x, y, first) },
        onPullRelease = { distance, dirX -> onPullReleased(distance, dirX) },
    )
    private val messageView = TextView(context).apply {
        textSize = 18f
        setTextColor(Color.DKGRAY)
        gravity = Gravity.CENTER
    }
    private val statusView = TextView(context).apply {
        textSize = 16f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(28, 12, 28, 12)
        background = GradientDrawable().apply {
            setColor(Color.argb(140, 0, 0, 0))
            cornerRadius = 40f
        }
        visibility = GONE
    }
    private val subtitleView = TextView(context).apply {
        textSize = 18f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.START
        setPadding(36, 16, 36, 16)
        background = GradientDrawable().apply {
            setColor(Color.argb(170, 0, 0, 0))
            cornerRadius = 44f
        }
        visibility = GONE
    }

    // 四角表示の配置 (onLayoutで確定)。転倒エフェクトの基準点計算にも使う。
    // 変数名の circle は旧・正円表示の名残で、いまは四角の一辺を指す。
    private var circleLeft = 0
    private var circleTop = 0
    private var circleSize = 0

    // --- アバター動画 ---
    private var player: MediaPlayer? = null
    private var playingFileKey: String? = null
    private var avatarSurface: Surface? = null
    private var surfaceReady = false
    private var playerPrepared = false
    private var playerRetryAt = 0L
    private var lastPlayerPosition = -1
    private var lastPlayerPositionAt = 0L
    private var lastPlayerHealthAt = 0L
    private var videoWidth = 0
    private var videoHeight = 0
    private var appliedVideoTransformKey: String? = null
    private var appliedLiveTransformKey: String? = null
    private var lastLiveVideoWidth = 0
    private var lastLiveVideoHeight = 0
    private val clipSizeCache = mutableMapOf<String, Pair<Int, Int>>()
    private var cachedStillKey: String? = null
    private var cachedStillBitmap: Bitmap? = null
    private var liveSurface: Surface? = null
    private var photoShowingUntilMs = 0L
    // 余白色: 表示倍率で四角の中にできる余白をアバター背景に近い色で
    // 埋める (丸画面0.9と同じ考え方)。初期値は淡い色。
    /** 直近のL字表示エラー (診断・状態文言用。握りつぶさない)。 */
    @Volatile var lastError: String? = null
        private set
    private var backdropColor: Int = Color.rgb(250, 246, 244)
    private var sampledBackdropKey: String? = null

    private val watchdog = object : Runnable {
        override fun run() {
            if (!active) return
            refresh()
            mainHandler.postDelayed(this, 1000)
        }
    }

    // --- アバターの動き (丸画面と同じ考え方。表示中だけ登録) ---
    private var sensorManager: SensorManager? = null
    private var motionRegistered = false
    private var motionFrameRunning = false
    private var gravityX = 0f
    private var gravityY = 9.81f
    private var gravityZ = 0f
    private var gravityReady = false
    private var tiltX = 0f
    private var motionPosX = 0f
    private var motionVelX = 0f
    private var bouncePhase = 0f
    private var bounceAmp = 0f
    private var fallStartedAtMs = 0L
    private var fallDirection = 1f
    private var lastMotionFrameAtMs = 0L
    // 6.14: スプリング反応・省電力フレーム間隔・通話開始検出
    private var springStartedAtMs = 0L
    private var frameIntervalMs = 16L
    private var lastWakeTiltX = 0f
    private var wasInCall = false

    private val motionListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values.getOrNull(0) ?: return
            val y = event.values.getOrNull(1) ?: return
            val z = event.values.getOrNull(2) ?: return
            if (!gravityReady) {
                gravityX = x; gravityY = y; gravityZ = z; gravityReady = true
            }
            val linearX = x - gravityX
            val linearY = y - gravityY
            val linearZ = z - gravityZ
            val alpha = 0.15f
            gravityX += alpha * (x - gravityX)
            gravityY += alpha * (y - gravityY)
            gravityZ += alpha * (z - gravityZ)
            tiltX = gravityX
            // 6.14: 傾きが変わったら省電力間引きから即復帰
            if (kotlin.math.abs(tiltX - lastWakeTiltX) > 0.35f) {
                lastWakeTiltX = tiltX
                wakeMotionFrame()
            }
            val shake = kotlin.math.sqrt(
                linearX * linearX + linearY * linearY + linearZ * linearZ)
            val threshold = when (CharmRuntime.motionStrength(context)) {
                0 -> 20f; 2 -> 12.5f; else -> 16f
            }
            val now = System.currentTimeMillis()
            if (shake > threshold && active && !CharmRuntime.inCall &&
                !cameraOpen && now - fallStartedAtMs > 2600) {
                fallStartedAtMs = now
                wakeMotionFrame()
                fallDirection = when {
                    kotlin.math.abs(linearX) > 3f ->
                        if (linearX > 0) 1f else -1f
                    motionPosX != 0f -> if (motionPosX > 0) 1f else -1f
                    else -> 1f
                }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val motionFrame = object : Runnable {
        override fun run() {
            if (!motionFrameRunning) return
            // 6.14: 動きが無いときは間隔を落として省電力にする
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
        if (!CharmRuntime.motionEnabled(context)) return
        springStartedAtMs = System.currentTimeMillis()
        wakeMotionFrame()
    }

    // --- カメラ (ローカル保存) ---
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var cameraSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var sensorOrientation = 0
    private var previewWidth = 0
    private var previewHeight = 0

    init {
        setBackgroundColor(Color.BLACK)
        avatarContainer.setBackgroundColor(backdropColor)
        // 4.3: cameraViewはTextureView。setBackgroundColor()は
        // UnsupportedOperationExceptionを投げるため呼ばない(親背景が黒)。
        photoView.setBackgroundColor(Color.BLACK)
        motionContainer.addView(stillView, matchParent())
        motionContainer.addView(videoView, matchParent())
        motionContainer.addView(liveVideoView, matchParent())
        avatarContainer.addView(motionContainer, matchParent())
        addView(avatarContainer)
        addView(cameraView)
        addView(photoView)
        // 4.2: 四角表示ではマスクは不要。全面を黒で覆う経路を断つため
        // マスクView自体を置かない (角は四角のまま)。
        addView(ringView)
        addView(fallEffectView)
        addView(petEffectView)
        addView(messageView)
        addView(statusView)
        addView(subtitleView)

        videoView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                surfaceReady = true
                applyVideoTransform(force = true)
                if (active) refresh()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                applyVideoTransform()
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                surfaceReady = false
                stopPlayer()
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        liveVideoView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                liveSurface?.release()
                val surf = Surface(st)
                liveSurface = surf
                if (active) CharmRuntime.attachVideoSurface(surf, owner = OWNER)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                applyLiveVideoTransform()
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                CharmRuntime.attachVideoSurface(null, owner = OWNER)
                liveSurface?.release()
                liveSurface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        cameraView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (cameraOpen) startCamera()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                applyCameraTransform()
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                closeCameraDevice()
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun matchParent() = LayoutParams(
        LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        // 上半分の幅・高さ両方から一辺を決める (回転/マルチウィンドウ
        // でもはみ出さない)。幅いっぱいに近く大きく取る。
        val diameter = squareSide(w, h)
        val squareSpec = MeasureSpec.makeMeasureSpec(diameter, MeasureSpec.EXACTLY)
        avatarContainer.measure(squareSpec, squareSpec)
        cameraView.measure(squareSpec, squareSpec)
        photoView.measure(squareSpec, squareSpec)
        ringView.measure(squareSpec, squareSpec)
        fallEffectView.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
        petEffectView.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
        val pillWidth = (diameter * 0.92f).toInt().coerceAtLeast(0)
        val pillSpec = MeasureSpec.makeMeasureSpec(pillWidth, MeasureSpec.AT_MOST)
        val wrapSpec = MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST)
        messageView.measure(pillSpec, wrapSpec)
        statusView.measure(pillSpec, wrapSpec)
        subtitleView.measure(pillSpec, wrapSpec)
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        circleSize = squareSide(w, h)
        circleLeft = (w - circleSize) / 2
        circleTop = (h - circleSize) / 2
        // 4.1: onLayout内でのtextSize変更はrequestLayoutを誘発して
        // レイアウトが収束しない恐れがあるため行わない (3.9相当)。
        val right = circleLeft + circleSize
        val bottom = circleTop + circleSize
        avatarContainer.layout(circleLeft, circleTop, right, bottom)
        cameraView.layout(circleLeft, circleTop, right, bottom)
        photoView.layout(circleLeft, circleTop, right, bottom)
        ringView.layout(circleLeft, circleTop, right, bottom)
        fallEffectView.layout(0, 0, w, h)
        petEffectView.layout(0, 0, w, h)
        // 案内文は四角の中央、状態・字幕は四角の下部 (字幕が一番下)
        messageView.layout(
            (w - messageView.measuredWidth) / 2,
            circleTop + (circleSize - messageView.measuredHeight) / 2,
            (w + messageView.measuredWidth) / 2,
            circleTop + (circleSize + messageView.measuredHeight) / 2,
        )
        // 字幕は四角の下端から少し内側に置き、下で切れないようにする
        val subtitleBottom = bottom - (circleSize * 0.03f).toInt()
            .coerceAtLeast(12)
        subtitleView.layout(
            (w - subtitleView.measuredWidth) / 2,
            subtitleBottom - subtitleView.measuredHeight,
            (w + subtitleView.measuredWidth) / 2,
            subtitleBottom,
        )
        val statusBottom = if (subtitleView.visibility == VISIBLE) {
            subtitleView.top - (circleSize * 0.02f).toInt()
        } else {
            subtitleBottom
        }
        statusView.layout(
            (w - statusView.measuredWidth) / 2,
            statusBottom - statusView.measuredHeight,
            (w + statusView.measuredWidth) / 2,
            statusBottom,
        )
        if (changed) {
            applyVideoTransform()
            applyLiveVideoTransform()
            applyCameraTransform()
        }
    }

    /** 四角の一辺。上半分の幅・高さの小さい方に余白分を残して収める。 */
    private fun squareSide(w: Int, h: Int): Int {
        if (w <= 0 || h <= 0) return 0
        val pad = (minOf(w, h) * 0.03f).toInt().coerceAtLeast(8)
        return (minOf(w, h) - pad * 2).coerceAtLeast(0)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 画面サイズが変わったら映像transformを当て直す。
        // 4.1: ここでrequestLayoutするとレイアウト中再入の恐れがあるため
        // 行わない (配置は通常のレイアウトで追従する)。
        if (w != oldw || h != oldh) {
            post {
                applyVideoTransform(force = true)
                applyLiveVideoTransform(force = true)
                applyCameraTransform()
            }
        }
    }

    /**
     * 5.3: 撫で・引っ張りの検出 (丸画面と同じ判定)。
     * 下半分の操作ボタンはこのViewの外にあるので競合しない。
     * カメラ中は無効。
     *
     * 6.15: 以前はジェスチャ成立時だけタッチを消費していたため、
     * ACTION_DOWN で false を返してしまい、なぞりの ACTION_MOVE が
     * このViewへ二度と届かず、L字では撫で・引っ張りが一切
     * 成立しなかった (丸画面は Activity の dispatchTouchEvent で
     * 観察するため動いていた)。アバター面にはクリック処理が
     * 無いので、検出中はジェスチャ全体を消費して MOVE/UP を
     * 受け取る。短いタップ (ほぼ動かずすぐ離す) には喜び反応を
     * 返す。通話開始/終了は下半分のボタンのままで変えない。
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 6.14: 省電力で間引いていてもタッチで即復帰
        if (event.actionMasked == MotionEvent.ACTION_DOWN ||
            event.actionMasked == MotionEvent.ACTION_MOVE) wakeMotionFrame()
        if (!active || cameraOpen || !CharmRuntime.petTouchEnabled(context)) {
            return super.onTouchEvent(event)
        }
        val unit = (circleSize.takeIf { it > 0 } ?: 466).toFloat() / 466f
        petTracker.onTouch(event, unit)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tapDownX = event.x
                tapDownY = event.y
                tapDownAtMs = System.currentTimeMillis()
            }
            MotionEvent.ACTION_UP -> {
                val movedPx = kotlin.math.hypot(
                    event.x - tapDownX, event.y - tapDownY)
                val heldMs = System.currentTimeMillis() - tapDownAtMs
                if (!petTracker.consumed && heldMs <= 350 &&
                    movedPx <= 28f * unit) {
                    petTracker.tapJoy()
                    onPetStroke(event.x, event.y, first = true)
                }
            }
        }
        return true
    }

    private fun petUnit(): Float =
        (circleSize.takeIf { it > 0 } ?: 466).toFloat() / 466f

    private fun onPetStroke(x: Float, y: Float, first: Boolean) {
        petEffectView.burst(x, y, petUnit(),
            count = if (CharmRuntime.inCall) 3 else 6)
        val now = System.currentTimeMillis()
        if (now - lastPetVibrateAtMs > 350) {
            lastPetVibrateAtMs = now
            vibrateShort()
        }
        if (first && !CharmRuntime.inCall) EarconPlayer.playPetChime()
    }

    private fun onPullReleased(distancePx: Float, dirX: Float) {
        petEffectView.burst(
            circleLeft + circleSize / 2f,
            circleTop + circleSize * 0.38f,
            petUnit(),
            count = if (CharmRuntime.inCall) 4 else 8,
        )
        vibrateShort()
        if (!CharmRuntime.inCall) {
            EarconPlayer.playPetChime()
            if (distancePx >= PetGestureTracker.PULL_FALL_DISTANCE &&
                System.currentTimeMillis() - fallStartedAtMs > 2600) {
                fallStartedAtMs = System.currentTimeMillis()
                fallDirection = dirX
            }
        }
    }

    private fun vibrateShort() {
        runCatching {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= 31) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                    as? android.os.VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE)
                    as? android.os.Vibrator
            }
            vibrator?.vibrate(
                android.os.VibrationEffect.createOneShot(
                    25, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    /** L字表示開始。センサー・再生・ライブ映像は表示中だけ動かす。 */
    fun start() {
        if (active) {
            // 既に開始済みでも、表示が崩れていたら立て直す
            post { requestLayout(); refresh() }
            return
        }
        active = true
        // 4.2: 前回の変形・不可視状態を引きずらない
        avatarContainer.visibility = VISIBLE
        avatarContainer.alpha = 1f
        resetMotionTransform()
        liveSurface?.let { CharmRuntime.attachVideoSurface(it, owner = OWNER) }
        refresh()
        // ルートがVISIBLEになった直後はサイズ未確定のことがあるため、
        // レイアウト確定後にもう一度描き直す
        post { requestLayout(); refresh(); invalidate() }
        mainHandler.removeCallbacks(watchdog)
        mainHandler.postDelayed(watchdog, 1000)
    }

    /** L字表示終了。丸画面側へ影響を残さないよう全部止める。 */
    fun stop() {
        if (!active && !cameraOpen) return
        active = false
        mainHandler.removeCallbacks(watchdog)
        closeCameraMode()
        updateMotionRegistration()
        stopPlayer()
        CharmRuntime.attachVideoSurface(null, owner = OWNER)
        fallEffectView.clear()
        resetMotionTransform()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    fun refresh() {
        if (!active) return
        // 4.5: L字表示中の音声カメラ依頼 (camera.open / camera.shutter /
        // オフライン音声カメラ) はここで受け取る。依頼時点で
        // CharmRuntime がリスナーへ通知するので、メイン画面の
        // runtimeListener 経由ですぐ refresh が呼ばれる。
        runCatching {
            CharmRuntime.consumeLocalCameraAction(forLStand = true)
                ?.let { handleLocalCameraAction(it) }
        }
        // 4.1: L字表示側の例外でアプリ全体を落とさない。
        // 4.2: ただし握りつぶさず、理由を状態文言と診断に残す。
        runCatching { refreshInner() }
            .onSuccess { lastError = null }
            .onFailure { e ->
                lastError = "${e.javaClass.simpleName}: ${e.message}"
                statusView.text = "L字表示でエラー: $lastError"
                statusView.visibility = VISIBLE
                messageView.text = "アバターを表示できなかったよ\n下のボタンは使えるよ"
                messageView.visibility = VISIBLE
                requestLayout()
            }
    }

    /** 診断用1行: サイズ・各レイヤーの表示状態・直近エラー。 */
    fun diagText(): String {
        fun vis(v: View) = when (v.visibility) {
            VISIBLE -> "表示"; INVISIBLE -> "不可視"; else -> "なし"
        }
        val playing = runCatching { player?.isPlaying == true }
            .getOrDefault(false)
        return "L字表示: 画面=${width}x$height 四角=$circleSize" +
            " 静止画=${vis(stillView)} 動画=${vis(videoView)}" +
            "(alpha=${"%.1f".format(videoView.alpha)})" +
            " ライブ=${vis(liveVideoView)} カメラ=${vis(cameraView)}" +
            " 状態文言=${vis(statusView)}" +
            " surface=$surfaceReady prepared=$playerPrepared" +
            " playing=$playing" +
            " フレーム=${frameIntervalMs}ms" +
            (if (frameIntervalMs > 16L) "(省電力)" else "") +
            " 撫で=${if (CharmRuntime.petTouchEnabled(context)) "ON" else "OFF"}" +
            "(${petTracker.petCount}回/引っ張り${petTracker.pullCount}回)" +
            " エラー=${lastError ?: "なし"}"
    }

    private fun refreshInner() {
        ringView.state = CharmRuntime.connState
        ringView.callPhase = CharmRuntime.callPhase
        ringView.hangupSeconds = CharmRuntime.hangupSeconds
        // 6.14: リングの状態連動アニメーション用
        ringView.motionEnabled = CharmRuntime.motionEnabled(context)
        ringView.micLevel = CharmRuntime.micLevel
        ringView.invalidate()
        // 6.14: 通話開始の瞬間に弾む
        val inCallNow = CharmRuntime.inCall
        if (!wasInCall && inCallNow) triggerSpring()
        wasInCall = inCallNow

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
        val subtitleVis = if (CharmRuntime.inCall && !cameraOpen) VISIBLE else GONE
        if (subtitleView.visibility != subtitleVis) {
            subtitleView.visibility = subtitleVis
            requestLayout()
        }

        val label = when {
            cameraOpen -> "カメラプレビュー中 / シャッターで撮影して端末へ保存"
            CharmRuntime.hangupSeconds > 0 ->
                "無音で終わるまで ${CharmRuntime.hangupSeconds}秒"
            CharmRuntime.inCall -> when (CharmRuntime.callPhase) {
                CharmRuntime.CallPhase.CONNECTING -> "つないでるよ…"
                CharmRuntime.CallPhase.LISTENING -> "聞いてるよ"
                CharmRuntime.CallPhase.THINKING -> "考えてるよ…"
                CharmRuntime.CallPhase.SPEAKING -> "話してるよ"
                CharmRuntime.CallPhase.IDLE -> ""
            }
            CharmRuntime.localActive ->
                "ローカルで聞いてるよ…「ライト付けて」「カメラ起動」"
            CharmRuntime.callStatus.isNotEmpty() -> CharmRuntime.callStatus
            CharmRuntime.wakeListening -> "Hey Muse 聞き取り中"
            else -> "L字スタンド / 下のボタンで操作してね"
        }
        if (statusView.text.toString() != label) {
            statusView.text = label
            requestLayout()
        }
        statusView.visibility = if (label.isEmpty()) GONE else VISIBLE

        setVis(liveVideoView,
            if (!cameraOpen && CharmRuntime.videoModeEnabled(context) &&
                CharmRuntime.inCall) VISIBLE else GONE)
        applyLiveVideoTransform()
        updateMotionRegistration()
        // 4.3: 起動不良の真因はTextureViewへのsetBackgroundColorだったため、
        // 4.1で止めていた余白色サンプリングを戻す。
        updateBackdrop(CharmRuntime.avatarAssets)
        showAssets(CharmRuntime.avatarAssets)
    }

    private fun setVis(view: View, visibility: Int) {
        if (view.visibility != visibility) view.visibility = visibility
    }

    private fun fileKey(file: File): String =
        "${file.absolutePath}:${file.lastModified()}:${file.length()}"

    private fun stillBitmap(file: File): Bitmap? {
        val key = fileKey(file)
        if (key == cachedStillKey) return cachedStillBitmap
        val bitmap = BitmapFactory.decodeFile(file.absolutePath)
        cachedStillKey = key
        cachedStillBitmap = bitmap
        return bitmap
    }

    /**
     * L字表示の実効倍率。丸画面の設定倍率 (全体0.60/小0.75/中0.85/大1.0) を
     * そのまま使うと四角の中で映像が小さく見えるため、1.0との中間に
     * 寄せて大きく見せる。残る余白は余白色で埋める。
     */
    private fun effectiveZoom(): Float =
        (CharmRuntime.liveZoomFactor(context) + 1f) / 2f

    /**
     * 余白色をアバター静止画の端の色から決める。静止画が無いときは
     * 映像フレームの端から1回だけ取る。アバターが変わったときだけ
     * 取り直し、定期サンプリングはしない (丸画面2.0の教訓)。
     */
    private fun updateBackdrop(assets: AvatarAssets) {
        val still = assets.stillFile?.takeIf { it.isFile }
        val key = when {
            cameraOpen -> "camera"
            still != null -> "still:" + fileKey(still)
            else -> "texture:" + (playingFileKey ?: "none") + ":" +
                CharmRuntime.liveVideoActive
        }
        if (key == sampledBackdropKey) return
        val sampled = when {
            cameraOpen -> Color.BLACK
            still != null -> sampleStillEdgeColor(still)
            videoView.visibility == VISIBLE -> sampleTextureEdgeColor(videoView)
            liveVideoView.visibility == VISIBLE ->
                sampleTextureEdgeColor(liveVideoView)
            else -> null
        }
        if (sampled != null) {
            backdropColor = sampled
            sampledBackdropKey = key
            avatarContainer.setBackgroundColor(backdropColor)
        }
    }

    private fun sampleStillEdgeColor(file: File): Int? = runCatching {
        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: return null
        try {
            averageEdgeColor(bmp)
        } finally {
            bmp.recycle()
        }
    }.getOrNull()

    private fun sampleTextureEdgeColor(view: TextureView): Int? = runCatching {
        if (!view.isAvailable) return null
        val bmp = view.getBitmap(48, 48) ?: return null
        try {
            averageEdgeColor(bmp)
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
        val luminance = (Color.red(color) * 299 + Color.green(color) * 587 +
            Color.blue(color) * 114) / 1000
        return if (luminance >= 40) color else null
    }

    private fun showAssets(assets: AvatarAssets) {
        if (cameraOpen || System.currentTimeMillis() < photoShowingUntilMs) {
            stopPlayer()
            setVis(videoView, INVISIBLE)
            setVis(stillView, GONE)
            setVis(messageView, GONE)
            return
        }
        setVis(photoView, GONE)
        if (CharmRuntime.liveVideoActive && CharmRuntime.inCall) {
            stopPlayer()
            setVis(videoView, INVISIBLE)
            setVis(stillView, GONE)
            setVis(messageView, GONE)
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
                // 6.12: L字でも音楽再生中はヘッドホン姿 (公式優先、
                // 無ければローカル動画)。丸画面と同じ選択を使う。
                val music = if (!CharmRuntime.inCall &&
                    CharmCommands.isMusicPlaying(context)
                ) CharmRuntime.musicClip(context).file else null
                if (music != null) "音楽" to music
                else "待機" to assets.idleClip
            }
        }
        val clip = clipFile?.takeIf { it.isFile }
        val still = assets.stillFile?.takeIf { it.isFile }
        when {
            clip != null -> {
                setVis(messageView, GONE)
                // 4.2: 静止画は常時下に敷く。動画が描かれるまでは
                // videoView alpha=0 なので静止画が見え、真っ黒にならない。
                // TextureViewはGONEにするとサーフェスが作られないため、
                // clipがある間は必ずVISIBLEにする (丸画面1.8の教訓)。
                if (still != null) {
                    stillBitmap(still)?.let {
                        if (stillView.drawable == null ||
                            cachedStillKey != stillView.tag) {
                            stillView.setImageBitmap(it)
                            stillView.tag = cachedStillKey
                        }
                        val zoom = effectiveZoom()
                        stillView.scaleX = zoom
                        stillView.scaleY = zoom
                        setVis(stillView, VISIBLE)
                    }
                } else {
                    setVis(stillView, GONE)
                }
                setVis(videoView, VISIBLE)
                if (surfaceReady) ensureClipPlaying(clip, kind)
            }
            still != null -> {
                stopPlayer()
                setVis(videoView, INVISIBLE)
                val bitmap = stillBitmap(still)
                if (bitmap != null) {
                    stillView.setImageBitmap(bitmap)
                    stillView.tag = cachedStillKey
                    stillView.scaleX = 1f
                    stillView.scaleY = 1f
                    setVis(stillView, VISIBLE)
                    setVis(messageView, GONE)
                } else {
                    showMessage()
                }
            }
            else -> showMessage()
        }
    }

    private fun showMessage() {
        setVis(stillView, GONE)
        setVis(videoView, INVISIBLE)
        setVis(messageView, VISIBLE)
        messageView.text = when (CharmRuntime.connState) {
            CharmRuntime.ConnState.UNPAIRED ->
                "まだ登録できてないよ。\nL字を閉じてメイン画面でサインインしてね"
            CharmRuntime.ConnState.CONNECTED -> "アバターを同期してるよ…\n少し待ってね"
            else -> "接続中…\n${CharmRuntime.status}"
        }
    }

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
            if (now - lastPlayerPositionAt > 5000) playClip(file, kind)
            return
        }
        val playing = runCatching { mp.isPlaying }.getOrDefault(false)
        val position = runCatching { mp.currentPosition }.getOrDefault(-1)
        if (!playing) {
            val started = runCatching { mp.start(); true }.getOrDefault(false)
            if (started) {
                lastPlayerPosition = position
                lastPlayerPositionAt = now
            } else {
                playClip(file, kind)
            }
            return
        }
        if (position != lastPlayerPosition) {
            if (position > 0) videoView.alpha = 1f
            lastPlayerPosition = position
            lastPlayerPositionAt = now
        } else if (now - lastPlayerPositionAt > 6000) {
            playClip(file, kind)
        }
    }

    private fun playClip(file: File, kind: String) {
        stopPlayer()
        videoView.alpha = 0f
        playingFileKey = fileKey(file)
        playerPrepared = false
        lastPlayerPosition = -1
        lastPlayerPositionAt = System.currentTimeMillis()
        val surfaceTexture = videoView.surfaceTexture
        if (surfaceTexture == null) {
            playingFileKey = null
            return
        }
        try {
            readVideoMetadata(file)
            applyVideoTransform()
            val mp = MediaPlayer()
            player = mp
            mp.setDataSource(file.absolutePath)
            mp.setOnVideoSizeChangedListener { changed, w, h ->
                if (player !== changed) return@setOnVideoSizeChangedListener
                if (w > 0 && h > 0 && (w != videoWidth || h != videoHeight)) {
                    videoWidth = w; videoHeight = h
                    clipSizeCache[fileKey(file)] = w to h
                    applyVideoTransform()
                }
            }
            mp.setOnInfoListener { infoPlayer, what, _ ->
                if (player === infoPlayer &&
                    what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    // 実際に描かれ始めてから動画面を見せる (それまでは静止画)
                    videoView.alpha = 1f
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
                lastPlayerPosition = runCatching { it.currentPosition }.getOrDefault(0)
                lastPlayerPositionAt = System.currentTimeMillis()
            }
            mp.setOnCompletionListener {
                if (player !== it) return@setOnCompletionListener
                runCatching { it.seekTo(0); it.start() }
                    .onFailure { playClip(file, kind) }
            }
            mp.setOnErrorListener { failed, _, _ ->
                if (player === failed) {
                    playerRetryAt = System.currentTimeMillis() + 2000
                    stopPlayer()
                    val still = CharmRuntime.avatarAssets.stillFile
                        ?.takeIf { it.isFile }
                    if (still != null) {
                        setVis(videoView, INVISIBLE)
                        stillBitmap(still)?.let {
                            stillView.setImageBitmap(it)
                            stillView.tag = cachedStillKey
                            setVis(stillView, VISIBLE)
                        }
                    } else {
                        showMessage()
                    }
                }
                true
            }
            mp.prepareAsync()
        } catch (_: Exception) {
            playerRetryAt = System.currentTimeMillis() + 2000
            stopPlayer()
            showMessage()
        }
    }

    private fun readVideoMetadata(file: File) {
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
            } finally {
                retriever.release()
            }
        }
    }

    private fun stopPlayer() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playingFileKey = null
        playerPrepared = false
        runCatching { avatarSurface?.release() }
        avatarSurface = null
    }

    /** 縦横比を保って中央クロップ (丸画面と同じ方式・同じ表示倍率設定)。 */
    private fun applyCenterCrop(
        view: TextureView, videoW: Int, videoH: Int,
        appliedKey: String?, force: Boolean,
    ): String? {
        val viewW = view.width
        val viewH = view.height
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) {
            if (appliedKey == null) {
                view.setTransform(Matrix())
                return "identity"
            }
            return appliedKey
        }
        val zoom = effectiveZoom()
        val key = "$viewW,$viewH,$videoW,$videoH,$zoom"
        if (!force && key == appliedKey) return appliedKey
        val viewAspect = viewW.toFloat() / viewH
        val videoAspect = videoW.toFloat() / videoH
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = videoAspect / viewAspect * zoom
            scaleY = zoom
        } else {
            scaleX = zoom
            scaleY = viewAspect / videoAspect * zoom
        }
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        view.setTransform(matrix)
        return key
    }

    private fun applyVideoTransform(force: Boolean = false) {
        appliedVideoTransformKey = applyCenterCrop(
            videoView, videoWidth, videoHeight, appliedVideoTransformKey, force)
    }

    private fun applyLiveVideoTransform(force: Boolean = false) {
        if (CharmRuntime.liveVideoWidth > 0 && CharmRuntime.liveVideoHeight > 0) {
            lastLiveVideoWidth = CharmRuntime.liveVideoWidth
            lastLiveVideoHeight = CharmRuntime.liveVideoHeight
        }
        appliedLiveTransformKey = applyCenterCrop(
            liveVideoView, lastLiveVideoWidth, lastLiveVideoHeight,
            appliedLiveTransformKey, force)
    }

    private fun applyCameraTransform() {
        if (previewWidth <= 0 || previewHeight <= 0) return
        // センサー向きが90/270度なら、表示上の縦横は入れ替わる
        val swapped = sensorOrientation == 90 || sensorOrientation == 270
        val effW = if (swapped) previewHeight else previewWidth
        val effH = if (swapped) previewWidth else previewHeight
        val viewW = cameraView.width
        val viewH = cameraView.height
        if (viewW <= 0 || viewH <= 0) return
        val viewAspect = viewW.toFloat() / viewH
        val videoAspect = effW.toFloat() / effH
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        }
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        cameraView.setTransform(matrix)
    }

    // --- 動き・転倒エフェクト ---

    private fun updateMotionRegistration() {
        // 5.3: 撫で・引っ張りのアニメーションも同じフレームで回す。
        val motionOn = CharmRuntime.motionEnabled(context)
        val shouldRegister = active && !cameraOpen &&
            (motionOn || CharmRuntime.petTouchEnabled(context))
        if (shouldRegister && !motionRegistered) {
            if (motionOn) {
                sensorManager = sensorManager
                    ?: context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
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
        motionContainer.translationX = 0f
        motionContainer.translationY = 0f
        motionContainer.rotation = 0f
        motionContainer.scaleX = 1f
        motionContainer.scaleY = 1f
        fallEffectView.clear()
        petTracker.reset()
        petEffectView.clear()
    }

    /** 1フレーム進め、次フレームまでの間隔(ms)を返す (6.14省電力)。 */
    private fun stepMotion(): Long {
        val now = System.currentTimeMillis()
        val dt = ((now - lastMotionFrameAtMs) / 1000f).coerceIn(0.008f, 0.05f)
        lastMotionFrameAtMs = now
        val strength = when (CharmRuntime.motionStrength(context)) {
            0 -> 0.55f; 2 -> 1.45f; else -> 1f
        }
        val factor = if (CharmRuntime.inCall) 0.3f else 1f
        val scale = (circleSize.takeIf { it > 0 } ?: 466).toFloat() / 466f
        val tiltRun = -tiltX
        val beyondDeadzone = if (kotlin.math.abs(tiltRun) < 0.8f) 0f
            else tiltRun - 0.8f * kotlin.math.sign(tiltRun)
        val normalized = (beyondDeadzone / 4.5f).coerceIn(-1f, 1f)
        // 4.4: L字では枠内だけの動きに弱める (移動は四角の約3.5%まで)
        val maxShiftX = minOf(52f * scale,
            (circleSize.takeIf { it > 0 } ?: 466) * 0.035f)
        val targetX = normalized * maxShiftX * strength * factor
        val prevPosX = motionPosX
        val lerp = 1f - kotlin.math.exp(-dt * 5.5f)
        motionPosX += (targetX - motionPosX) * lerp
        val instantVel = (motionPosX - prevPosX) / dt
        motionVelX += (instantVel - motionVelX) * 0.25f
        val speedNorm = (kotlin.math.abs(normalized) * 0.8f +
            kotlin.math.abs(motionVelX) / 260f).coerceIn(0f, 1f)
        bounceAmp += (speedNorm - bounceAmp) * (1f - kotlin.math.exp(-dt * 6f))
        if (bounceAmp > 0.03f) bouncePhase += dt * (6f + 9f * bounceAmp)
        val bobY = -kotlin.math.abs(kotlin.math.sin(bouncePhase)) *
            11f * strength * factor * bounceAmp * scale
        // 4.4: 傾きの回転も弱める (転倒時だけ大きく倒れる)
        var rotation = (normalized * 6f + motionVelX * 0.008f)
            .coerceIn(-7f, 7f) * strength * factor
        var shiftX = 0f
        var dropY = 0f
        var squashY = 1f
        var fallFit = 1f
        val fallT = if (fallStartedAtMs == 0L) 1f
            else (now - fallStartedAtMs) / 1500f
        if (fallT < 1f) {
            when {
                fallT < 0.32f -> {
                    val p = fallT / 0.32f
                    val eased = p * p
                    rotation = 82f * fallDirection * eased
                    dropY = 24f * eased * scale
                    shiftX = 18f * fallDirection * eased * scale
                    squashY = 1f - 0.08f * eased
                    fallFit = 1f - 0.15f * eased
                }
                fallT < 0.58f -> {
                    val p = (fallT - 0.32f) / 0.26f
                    rotation = 82f * fallDirection +
                        kotlin.math.sin(p * kotlin.math.PI.toFloat() * 2f) *
                        4f * fallDirection * (1f - p)
                    dropY = 24f * scale
                    shiftX = 18f * fallDirection * scale
                    squashY = 0.94f
                    fallFit = 0.85f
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
                    fallFit = 0.85f + 0.15f * p
                }
            }
        }
        if (motionContainer.width > 0) {
            motionContainer.pivotX = motionContainer.width / 2f
            motionContainer.pivotY = motionContainer.height * 0.70f
        }
        // 5.3: 撫で・引っ張りを合成。枠内に収めるため引っ張り移動は
        // 丸画面より弱め、通話中はさらに控えめ。カメラ中は無効
        // (updateMotionRegistrationでフレーム自体が止まる)。
        petTracker.update(dt)
        val petFactor = when {
            !CharmRuntime.petTouchEnabled(context) -> 0f
            CharmRuntime.inCall -> 0.25f
            else -> 0.55f
        }
        val petStretch = 1f + (petTracker.stretch(scale) - 1f) *
            (petFactor / 0.55f).coerceAtMost(1f)
        val pullTilt = (petTracker.pullX / scale * 0.05f)
            .coerceIn(-7f, 7f) * (petFactor / 0.55f).coerceAtMost(1f)
        motionContainer.translationX = motionPosX + shiftX +
            petTracker.pullX * petFactor
        motionContainer.translationY = bobY + dropY +
            petTracker.pullY * petFactor +
            petTracker.hopY(now, scale) * (petFactor / 0.55f).coerceAtMost(1f)
        motionContainer.rotation = rotation + pullTilt
        // 6.14: スプリング反応と静止画呼吸を合成する。
        // 呼吸は静止画が見えているときだけ (動画再生中は入れない)。
        val motionOn = CharmRuntime.motionEnabled(context)
        val spring = if (motionOn)
            SpringMotion.scale(springStartedAtMs, now) else 1f
        val stillShowing = stillView.visibility == VISIBLE &&
            videoView.alpha == 0f
        val breathX = if (motionOn && stillShowing)
            SpringMotion.breathScaleX(now) else 1f
        val breathY = if (motionOn && stillShowing)
            SpringMotion.breathScaleY(now) else 1f
        motionContainer.scaleX = fallFit * petStretch * spring * breathX
        motionContainer.scaleY = squashY * fallFit *
            (2f - petStretch).coerceAtLeast(0.9f) * spring * breathY
        // 転倒エフェクト (案A): 顔には重ねず頭上・周囲へ星/汗/衝撃線
        val effectAlpha = if (!CharmRuntime.fallEffectEnabled(context) ||
            fallT >= 1f) 0f
        else when {
            fallT < 0.32f -> (fallT / 0.32f).coerceIn(0f, 1f)
            fallT < 0.58f -> 1f
            else -> (1f - (fallT - 0.58f) / 0.42f).coerceIn(0f, 1f)
        }
        val containerW = (circleSize.takeIf { it > 0 } ?: 466).toFloat()
        val containerH = containerW
        val pivotX = containerW / 2f
        val pivotY = containerH * 0.70f
        val rad = Math.toRadians(rotation.toDouble())
        val cosR = kotlin.math.cos(rad).toFloat()
        val sinR = kotlin.math.sin(rad).toFloat()
        fun anchor(normY: Float): Pair<Float, Float> {
            val dy = (containerH * normY - pivotY) * squashY * fallFit
            return Pair(
                circleLeft + pivotX - dy * sinR + motionContainer.translationX,
                circleTop + pivotY + dy * cosR + motionContainer.translationY,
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
            elapsedMs = if (fallStartedAtMs == 0L) 0L else now - fallStartedAtMs,
            unitPx = scale,
        )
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
            motionOn && stillShowing -> 100L
            else -> 500L
        }
    }

    // --- カメラ (ローカル保存) ---

    /** カメラプレビューを開く。開けた (既に開いている含む) ら true。 */
    fun openCameraMode(): Boolean {
        if (cameraOpen) return true
        if (context.checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            onStatusMessage?.invoke("カメラの許可がいるよ。L字を閉じてメイン画面で許可してね")
            CharmRuntime.setLocalStatus(
                "ローカル音声: カメラの許可がいるよ。メイン画面で許可してね")
            return false
        }
        cameraOpen = true
        // 4.5: 実際に開いたタイミングでセッションを立てる
        // (依頼時点では立てない。起動失敗で Hey Muse が止まらない)
        cameraSessionOwned = true
        CharmRuntime.setLocalCameraSession(true)
        photoShowingUntilMs = 0L
        setVis(photoView, GONE)
        cameraView.visibility = VISIBLE
        stopPlayer()
        resetMotionTransform()
        updateMotionRegistration()
        onCameraStateChanged?.invoke(true)
        refresh()
        if (cameraView.isAvailable) startCamera()
        // 5.5: L字プレビューでも「シャッター」で撮れるよう聞き取る
        // (従来はL字に音声シャッター待ち自体が無かった)。
        // 通話中は通話マイクと競合するので始めない。
        shutterDeadlineMs = System.currentTimeMillis() + 90_000
        startShutterListening()
        return true
    }

    /**
     * 音声カメラ依頼 ("open" / "photo" / "shutter") をL字画面で処理する
     * (4.5)。photo / shutter はプレビュー開始後に少し待って自動撮影する
     * (準備が間に合わなければ数回リトライする)。
     */
    fun handleLocalCameraAction(action: String) {
        when (action) {
            "open" -> {
                if (openCameraMode()) {
                    CharmRuntime.setLocalDiag(
                        "コマンド=カメラ起動 / 結果=L字画面でプレビュー表示")
                }
            }
            "photo", "shutter" -> {
                if (!openCameraMode()) return
                CharmRuntime.setLocalDiag(
                    "コマンド=${if (action == "photo") "写真撮影" else "シャッター"}" +
                        " / 結果=L字画面で撮影待ち")
                pendingAutoCaptureAttempts = 10
                mainHandler.postDelayed({ tryAutoCapture() }, 900)
            }
        }
    }

    private fun tryAutoCapture() {
        if (!cameraOpen || pendingAutoCaptureAttempts <= 0) return
        if (capturePhoto()) {
            pendingAutoCaptureAttempts = 0
            return
        }
        pendingAutoCaptureAttempts--
        if (pendingAutoCaptureAttempts > 0) {
            mainHandler.postDelayed({ tryAutoCapture() }, 500)
        } else {
            onStatusMessage?.invoke("カメラの準備が間に合わなかったよ。シャッターを押してね")
            CharmRuntime.setLocalDiag(
                "コマンド=シャッター / 結果=L字画面で準備待ち時間切れ")
        }
    }

    private fun startShutterListening() {
        if (!cameraOpen || shutterListening) return
        if (CharmRuntime.inCall) return
        if (System.currentTimeMillis() > shutterDeadlineMs) return
        val started = LinkForegroundService.startShutterListening { text, voskOk ->
            shutterListening = false
            if (!cameraOpen) return@startShutterListening
            if (!voskOk) return@startShutterListening
            val command = text?.let {
                LocalCommandParser.parse(it, inCameraPreview = true)
            } ?: LocalCommand.NONE
            when (command) {
                LocalCommand.SHUTTER -> {
                    CharmRuntime.setLocalDiag(
                        "コマンド=シャッター / 結果=L字画面で撮影" +
                            " / 認識=端末内認識(Vosk)" +
                            " / 聞き取り=「${text ?: "なし"}」判定=$command")
                    capturePhoto()
                }
                LocalCommand.CLOSE -> {
                    CharmRuntime.setLocalDiag(
                        "コマンド=閉じる / 結果=L字カメラを閉じた" +
                            " / 聞き取り=「${text ?: "なし"}」判定=$command")
                    CharmRuntime.setLocalStatus("ローカル音声: カメラを閉じたよ")
                    closeCameraMode()
                }
                else -> {
                    CharmRuntime.setLocalDiag(
                        "コマンド=シャッター待ち / 理由=判定できなかった" +
                            " / 聞き取り=「${text ?: "なし(時間切れ)"}」判定=$command")
                    mainHandler.postDelayed({ startShutterListening() }, 100)
                }
            }
        }
        if (started) shutterListening = true
    }

    private fun stopShutterListening() {
        if (shutterListening) {
            shutterListening = false
            LinkForegroundService.cancelShutterListening()
        }
    }

    fun closeCameraMode() {
        stopShutterListening()
        pendingAutoCaptureAttempts = 0
        if (cameraSessionOwned) {
            cameraSessionOwned = false
            CharmRuntime.setLocalCameraSession(false)
        }
        if (!cameraOpen) {
            closeCameraDevice()
            return
        }
        cameraOpen = false
        closeCameraDevice()
        cameraView.visibility = GONE
        onCameraStateChanged?.invoke(false)
        if (active) refresh()
    }

    private fun startCamera() {
        if (cameraDevice != null) return
        val manager = context.getSystemService(Context.CAMERA_SERVICE)
            as? CameraManager ?: return
        val cameraId = runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
        }.getOrNull() ?: run {
            onStatusMessage?.invoke("カメラが見つからなかったよ")
            closeCameraMode()
            return
        }
        val characteristics = manager.getCameraCharacteristics(cameraId)
        sensorOrientation =
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val map = characteristics.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        val captureSize = jpegSizes.filter { it.width <= 1920 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: jpegSizes.minByOrNull { it.width.toLong() * it.height }
        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)
            ?.toList().orEmpty()
        val previewSize = previewSizes.filter { it.width <= 1280 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: previewSizes.firstOrNull()
        if (captureSize == null || previewSize == null) {
            onStatusMessage?.invoke("カメラのサイズが取れなかったよ")
            closeCameraMode()
            return
        }
        previewWidth = previewSize.width
        previewHeight = previewSize.height
        imageReader = ImageReader.newInstance(
            captureSize.width, captureSize.height, ImageFormat.JPEG, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage()
                ?: return@setOnImageAvailableListener
            try {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                onPhotoCaptured(bytes)
            } finally {
                image.close()
            }
        }, cameraHandler)
        cameraView.surfaceTexture?.setDefaultBufferSize(
            previewSize.width, previewSize.height)
        applyCameraTransform()
        if (cameraThread == null) {
            cameraThread = HandlerThread("maru-charm-lstand-camera")
                .also { it.start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    createPreviewSession()
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    mainHandler.post {
                        onStatusMessage?.invoke("カメラでエラーが出たよ ($error)")
                        closeCameraMode()
                    }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            onStatusMessage?.invoke(
                "カメラを開けなかったよ (${e.javaClass.simpleName})")
            closeCameraMode()
        }
    }

    private fun createPreviewSession() {
        val device = cameraDevice ?: return
        val texture = cameraView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewWidth, previewHeight)
        val previewSurface = Surface(texture)
        val targets = listOfNotNull(previewSurface, imageReader?.surface)
        try {
            device.createCaptureSession(targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        cameraSession = session
                        runCatching {
                            val request = device.createCaptureRequest(
                                CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(previewSurface)
                                set(CaptureRequest.CONTROL_AF_MODE,
                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }
                            session.setRepeatingRequest(
                                request.build(), null, cameraHandler)
                        }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        mainHandler.post {
                            onStatusMessage?.invoke(
                                "カメラプレビューを作れなかったよ")
                            closeCameraMode()
                        }
                    }
                }, cameraHandler)
        } catch (_: Exception) {
            mainHandler.post {
                onStatusMessage?.invoke("カメラプレビューを作れなかったよ")
                closeCameraMode()
            }
        }
    }

    /** 撮影を開始できたら true。準備中なら false (自動撮影のリトライ用)。 */
    fun capturePhoto(): Boolean {
        val device = cameraDevice
        val session = cameraSession
        val readerSurface = imageReader?.surface
        if (!cameraOpen || device == null || session == null ||
            readerSurface == null) {
            // 自動撮影のリトライ中は毎回トーストを出さない
            if (pendingAutoCaptureAttempts <= 0) {
                onStatusMessage?.invoke("カメラの準備中だよ。少し待ってね")
            }
            return false
        }
        return try {
            val request = device.createCaptureRequest(
                CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(readerSurface)
                set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
            }
            session.capture(request.build(), null, cameraHandler)
            true
        } catch (e: Exception) {
            onStatusMessage?.invoke(
                "撮影できなかったよ (${e.javaClass.simpleName})")
            false
        }
    }

    private fun onPhotoCaptured(jpeg: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        if (bitmap == null) {
            mainHandler.post {
                onStatusMessage?.invoke("写真を読み取れなかったよ。もう一度撮ってね")
            }
            return
        }
        val rotated = if (sensorOrientation != 0) {
            val matrix = Matrix().apply {
                postRotate(sensorOrientation.toFloat())
            }
            Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } else bitmap
        savePhotoLocally(rotated)
    }

    /** ギャラリーへローカル保存。Museへは送らない。 */
    private fun savePhotoLocally(bitmap: Bitmap) {
        val stamp = java.text.SimpleDateFormat(
            "yyyyMMdd_HHmmss", java.util.Locale.JAPAN).format(java.util.Date())
        val fileName = "maru-charm_$stamp.jpg"
        val relativePath = Environment.DIRECTORY_PICTURES + "/まるチャーム"
        val result = runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("保存先を作れなかった")
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                } ?: error("保存先を開けなかった")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                throw e
            }
            fileName
        }
        mainHandler.post {
            closeCameraMode()
            if (result.isSuccess) {
                EarconPlayer.playLocalDoneChime()
                val message = "写真を保存したよ ($relativePath/$fileName)"
                CharmRuntime.setLocalStatus("ローカル音声: $message")
                CharmRuntime.setLocalDiag(
                    "コマンド=L字カメラ写真保存 / 結果=成功 / 保存先=$relativePath")
                onStatusMessage?.invoke(message)
                photoView.setImageBitmap(bitmap)
                photoView.visibility = VISIBLE
                photoShowingUntilMs = System.currentTimeMillis() + 3500
                mainHandler.postDelayed({
                    if (System.currentTimeMillis() >= photoShowingUntilMs) {
                        photoView.visibility = GONE
                        if (active) refresh()
                    }
                }, 3600)
            } else {
                val reason = "写真を保存できなかったよ " +
                    "(${result.exceptionOrNull()?.javaClass?.simpleName})"
                CharmRuntime.setLocalStatus("ローカル音声: $reason")
                CharmRuntime.setLocalDiag(
                    "コマンド=L字カメラ写真保存 / 結果=失敗 " +
                        "(${result.exceptionOrNull()?.javaClass?.simpleName})")
                onStatusMessage?.invoke(reason)
            }
            if (active) refresh()
        }
    }

    private fun closeCameraDevice() {
        runCatching { cameraSession?.close() }
        cameraSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }


    /**
     * 転倒エフェクト (3.2案A)。顔には重ねず、頭上の星・汗・衝撃線だけ。
     * 丸画面版と同じ描画で、大きさは円の直径に比例させる。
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
        private var unitPx = 1f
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
            direction: Float, elapsedMs: Long, unitPx: Float,
        ) {
            val wasVisible = visibility == VISIBLE
            this.effectAlpha = effectAlpha
            this.headX = headX; this.headY = headY
            this.contactX = contactX; this.contactY = contactY
            this.fallT = fallT; this.direction = direction
            this.elapsedMs = elapsedMs
            this.unitPx = unitPx
            alpha = 1f
            visibility = if (effectAlpha > 0.02f) VISIBLE else INVISIBLE
            if (effectAlpha > 0.02f || wasVisible) invalidate()
        }

        fun clear() {
            effectAlpha = 0f
            alpha = 1f
            visibility = INVISIBLE
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (effectAlpha <= 0.02f || width == 0 || height == 0) return
            val unit = unitPx
            val t = elapsedMs / 1000f
            val cx = headX.coerceIn(width * 0.24f, width * 0.76f)
            val cy = headY.coerceIn(height * 0.12f, height * 0.88f)
            drawImpactLines(canvas, unit)
            drawSweat(canvas, cx, cy, unit, t)
            drawStars(canvas, cx, cy, unit, t)
        }

        private fun drawStars(
            canvas: Canvas, cx: Float, cy: Float, unit: Float, t: Float,
        ) {
            val orbitX = 92f * unit
            val orbitY = 30f * unit
            for (i in 0 until 3) {
                val angle = t * 4.4f * direction + i * 2.094f
                val x = cx + kotlin.math.cos(angle) * orbitX
                val y = cy + kotlin.math.sin(angle) * orbitY - 14f * unit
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
                    arcTo(RectF(-r, -r * 0.4f, r, r * 1.6f), 0f, 180f, false)
                    cubicTo(-r, r * 0.3f, -r * 0.9f, -r * 0.4f, 0f, -r * 1.5f)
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

        private fun drawImpactLines(canvas: Canvas, unit: Float) {
            val d = (fallT - 0.36f) / 0.17f
            val intensity = kotlin.math.exp(-d * d)
            if (intensity < 0.05f) return
            val cx = contactX.coerceIn(width * 0.18f, width * 0.82f)
            val cy = contactY.coerceIn(height * 0.12f, height * 0.9f)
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

    private companion object {
        const val OWNER = "lstand"
        /** 四角表示の角丸半径の割合 (一辺に対して)。 */
        const val CORNER_RATIO = 0.06f
    }
}
