package jp.maruclaude.charm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * 6.2: L字ミニゲーム「ブロック崩し」。
 * 指でなぞってパドルを動かす。スコア・残りボール・リセット付き。
 * 通信は使わない。表示中だけアニメーションを回す。
 */
class BreakoutView(context: Context) : View(context) {

    /** スコア等の状態文言が変わったら呼ばれる。 */
    var onStateChanged: ((String) -> Unit)? = null

    private val cols = 6
    private val rows = 4
    private val bricks = BooleanArray(cols * rows) { true }
    private var score = 0
    private var lives = 3
    private var running = false
    private var started = false
    private var gameOver = false
    private var cleared = false

    // 座標は 0..1 の正規化座標で持つ (画面サイズが変わっても壊れない)
    private var paddleX = 0.5f
    private val paddleW = 0.28f
    private val paddleY = 0.92f
    private var ballX = 0.5f
    private var ballY = 0.80f
    private var ballVx = 0.28f // 1秒あたり (幅に対する割合)
    private var ballVy = -0.42f
    private val ballR = 0.018f
    private var lastTickMs = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            step()
            invalidate()
            handler.postDelayed(this, 16)
        }
    }

    private val bgPaint = Paint().apply { color = Color.rgb(18, 20, 34) }
    private val paddlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(250, 210, 220)
    }
    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val brickPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val brickColors = intArrayOf(
        Color.rgb(244, 150, 170), Color.rgb(250, 200, 120),
        Color.rgb(170, 220, 150), Color.rgb(140, 190, 240),
    )
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }

    init {
        isClickable = true
        reset()
    }

    fun reset() {
        bricks.fill(true)
        score = 0
        lives = 3
        started = false
        gameOver = false
        cleared = false
        stopLoop()
        resetBall()
        notifyState()
        invalidate()
    }

    /** スタート/一時停止の切り替え。 */
    fun toggleStart() {
        if (gameOver || cleared) {
            reset()
        }
        if (running) {
            stopLoop()
        } else {
            started = true
            running = true
            lastTickMs = System.currentTimeMillis()
            handler.removeCallbacks(tick)
            handler.post(tick)
        }
        notifyState()
        invalidate()
    }

    fun pause() {
        if (running) {
            stopLoop()
            notifyState()
            invalidate()
        }
    }

    private fun stopLoop() {
        running = false
        handler.removeCallbacks(tick)
    }

    private fun resetBall() {
        paddleX = 0.5f
        ballX = 0.5f
        ballY = 0.80f
        ballVx = if ((score + lives) % 2 == 0) 0.28f else -0.28f
        ballVy = -0.42f
    }

    private fun step() {
        val now = System.currentTimeMillis()
        val dt = ((now - lastTickMs).coerceIn(0, 50)) / 1000f
        lastTickMs = now
        if (dt <= 0f) return
        ballX += ballVx * dt
        ballY += ballVy * dt
        // 6.5: 描画半径は幅基準 (ballR * width) なので、縦方向の
        // 当たり判定はアスペクト比で補正する。横長の下半分パネルで
        // 見た目のボールがパドルにめり込んでから跳ね返る・下端より
        // 手前で消えるズレをなくす。
        val ballRy = if (height > 0) ballR * width / height else ballR
        // 壁
        if (ballX < ballR) { ballX = ballR; ballVx = abs(ballVx) }
        if (ballX > 1f - ballR) { ballX = 1f - ballR; ballVx = -abs(ballVx) }
        if (ballY < ballRy) { ballY = ballRy; ballVy = abs(ballVy) }
        // パドル
        if (ballVy > 0f && ballY + ballRy >= paddleY && ballY < paddleY + 0.03f &&
            abs(ballX - paddleX) <= paddleW / 2f + ballR
        ) {
            ballY = paddleY - ballRy
            val offset = ((ballX - paddleX) / (paddleW / 2f)).coerceIn(-1f, 1f)
            ballVx = offset * 0.45f
            // 6.5: パドル中央で横速度がほぼ0になると真上に往復して
            // 残りのブロックを壊せなくなるため下限を付ける。
            if (abs(ballVx) < 0.08f) {
                ballVx = if (ballVx < 0f || offset < 0f) -0.08f else 0.08f
            }
            ballVy = -abs(ballVy).coerceAtLeast(0.40f)
        }
        // ブロック (上部 0.06〜0.42 の帯)
        val brickTop = 0.06f
        val brickH = 0.09f
        val brickW = 1f / cols
        if (ballY in brickTop..(brickTop + brickH * rows)) {
            val col = (ballX / brickW).toInt().coerceIn(0, cols - 1)
            val row = ((ballY - brickTop) / brickH).toInt().coerceIn(0, rows - 1)
            val idx = row * cols + col
            if (bricks[idx]) {
                bricks[idx] = false
                score += 10
                ballVy = -ballVy
                // 少しずつ速くする
                ballVy *= 1.02f
                if (bricks.none { it }) {
                    cleared = true
                    stopLoop()
                }
                notifyState()
            }
        }
        // 落とした
        if (ballY - ballRy > 1f) {
            lives--
            if (lives <= 0) {
                gameOver = true
                stopLoop()
            } else {
                resetBall()
                stopLoop()
                started = false
            }
            notifyState()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (width > 0) {
                    paddleX = (event.x / width).coerceIn(paddleW / 2f, 1f - paddleW / 2f)
                    if (!started && !gameOver && !cleared) ballX = paddleX
                    invalidate()
                }
                return true
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val brickTop = 0.06f * h
        val brickH = 0.09f * h
        val brickW = w / cols
        for (row in 0 until rows) for (col in 0 until cols) {
            if (!bricks[row * cols + col]) continue
            brickPaint.color = brickColors[row % brickColors.size]
            canvas.drawRoundRect(
                col * brickW + 4f, brickTop + row * brickH + 4f,
                (col + 1) * brickW - 4f, brickTop + (row + 1) * brickH - 4f,
                12f, 12f, brickPaint,
            )
        }
        // パドル
        canvas.drawRoundRect(
            (paddleX - paddleW / 2f) * w, paddleY * h,
            (paddleX + paddleW / 2f) * w, paddleY * h + h * 0.022f,
            16f, 16f, paddlePaint,
        )
        // ボール
        canvas.drawCircle(ballX * w, ballY * h, ballR * w, ballPaint)
        textPaint.textSize = h * 0.045f
        val message = when {
            cleared -> "全部消したよ! スコア $score"
            gameOver -> "おわり! スコア $score"
            !running && !started -> "指でなぞってパドルを動かしてね"
            !running -> "一時停止中だよ"
            else -> null
        }
        if (message != null) {
            canvas.drawText(message, w / 2f, h * 0.62f, textPaint)
        }
    }

    private fun notifyState() {
        val text = when {
            cleared -> "ブロック崩し: 全部消したよ! スコア=$score"
            gameOver -> "ブロック崩し: おわり スコア=$score"
            running -> "ブロック崩し: スコア=$score / 残りボール=$lives"
            started -> "ブロック崩し: 一時停止中 スコア=$score / 残りボール=$lives"
            else -> "ブロック崩し: スコア=$score / 残りボール=$lives / スタートを押してね"
        }
        onStateChanged?.invoke(text)
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }
}
