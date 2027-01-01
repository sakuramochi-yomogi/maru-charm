package jp.maruclaude.charm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.SweepGradient
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * 6.14: Wear OS風モーションの共通部品。
 * - 外周リングの状態連動アニメーション (丸画面=円 / L字=角丸四角)
 * - スプリング反応と静止画呼吸の倍率計算
 * アニメーションは通話中 (聞き取り/思考/発話) だけ自走し、
 * 待機中は従来の静的リングのまま。動き設定OFFでも静的表示。
 */
class StatusRingView(
    context: Context,
    private val roundedRect: Boolean = false,
) : View(context) {
    var state: CharmRuntime.ConnState = CharmRuntime.ConnState.DISCONNECTED
    var callPhase: CharmRuntime.CallPhase = CharmRuntime.CallPhase.IDLE
    var hangupSeconds: Int = 0
    /** 動き設定。OFFなら通話中も静的リング (従来通り)。 */
    var motionEnabled: Boolean = true
    /** 聞き取り中のマイク音量 0..1 (表示側がrefreshで渡す)。 */
    var micLevel: Float = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    // 聞き取りの脈打ちを滑らかにするための平滑化した音量
    private var smoothLevel = 0f
    private var lastDrawAtMs = 0L

    private val animating: Boolean
        get() = motionEnabled && isShown && when (callPhase) {
            CharmRuntime.CallPhase.LISTENING,
            CharmRuntime.CallPhase.THINKING,
            CharmRuntime.CallPhase.SPEAKING -> true
            else -> false
        }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dtMs = if (lastDrawAtMs == 0L) 16L else (now - lastDrawAtMs).coerceIn(1, 100)
        lastDrawAtMs = now
        // 音量は速く上がってゆっくり下がる (声に反応しつつチラつかない)
        val target = micLevel.coerceIn(0f, 1f)
        val rate = if (target > smoothLevel) 0.35f else 0.08f
        smoothLevel += (target - smoothLevel) *
            (1f - exp(-dtMs / 1000f * rate * 60f)).coerceIn(0f, 1f)
        if (kotlin.math.abs(target - smoothLevel) < 0.005f) smoothLevel = target

        val baseColor = when (callPhase) {
            CharmRuntime.CallPhase.CONNECTING -> Color.rgb(52, 152, 219)
            CharmRuntime.CallPhase.LISTENING -> Color.rgb(0, 206, 201)
            CharmRuntime.CallPhase.THINKING -> Color.rgb(155, 89, 182)
            CharmRuntime.CallPhase.SPEAKING -> Color.rgb(46, 204, 113)
            CharmRuntime.CallPhase.IDLE -> when (state) {
                CharmRuntime.ConnState.CONNECTED -> Color.rgb(46, 204, 113)
                CharmRuntime.ConnState.CONNECTING -> Color.rgb(52, 152, 219)
                CharmRuntime.ConnState.DISCONNECTED -> Color.rgb(243, 156, 18)
                CharmRuntime.ConnState.ERROR -> Color.rgb(231, 76, 60)
                CharmRuntime.ConnState.UNPAIRED -> Color.GRAY
                CharmRuntime.ConnState.STOPPED -> Color.DKGRAY
            }
        }
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val baseStroke = (size * 10f / 466f).coerceAtLeast(4f)
        // 太さが増えても枠からはみ出さないよう inset を太さ分だけ広げる
        fun rectFor(stroke: Float): RectF {
            val inset = stroke / 2f + size * 4f / 466f
            return RectF(
                width / 2f - size / 2f + inset,
                height / 2f - size / 2f + inset,
                width / 2f + size / 2f - inset,
                height / 2f + size / 2f - inset,
            )
        }
        val radius = size * CORNER_RATIO
        fun drawRing(rect: RectF, p: Paint, startDeg: Float = -90f, sweepDeg: Float = 360f) {
            if (!roundedRect) {
                canvas.drawArc(rect, startDeg, sweepDeg, false, p)
            } else if (sweepDeg >= 360f) {
                canvas.drawRoundRect(rect, radius, radius, p)
            } else {
                // 角丸四角の部分描画は PathMeasure で切り取る。
                // 開始位置は上辺中央 (丸画面の-90度とそろえる)。
                val path = Path().apply {
                    addRoundRect(rect, radius, radius, Path.Direction.CW)
                }
                val measure = PathMeasure(path, false)
                val total = measure.length
                val startDist = total * ((startDeg + 90f) / 360f)
                val sweepDist = total * (sweepDeg / 360f)
                val segment = Path()
                if (startDist + sweepDist <= total) {
                    measure.getSegment(startDist, startDist + sweepDist, segment, true)
                } else {
                    measure.getSegment(startDist, total, segment, true)
                    val rest = Path()
                    measure.getSegment(0f, startDist + sweepDist - total, rest, true)
                    segment.addPath(rest)
                }
                canvas.drawPath(segment, p)
            }
        }

        paint.shader = null
        paint.alpha = 255
        when {
            animating && callPhase == CharmRuntime.CallPhase.LISTENING -> {
                // 声の大きさで太さと光彩が脈打つ
                val level = smoothLevel
                val stroke = baseStroke * (1f + 0.9f * level)
                glowPaint.color = baseColor
                glowPaint.alpha = (40 + 110 * level).toInt().coerceIn(0, 255)
                glowPaint.strokeWidth = stroke * 2.2f
                drawRing(rectFor(glowPaint.strokeWidth), glowPaint)
                paint.color = baseColor
                paint.strokeWidth = stroke
                drawRing(rectFor(stroke), paint)
            }
            animating && callPhase == CharmRuntime.CallPhase.THINKING -> {
                // 薄い全周 + 明るい光の弧が回る
                paint.color = baseColor
                paint.alpha = 70
                paint.strokeWidth = baseStroke
                drawRing(rectFor(baseStroke), paint)
                val angle = (now % 1600L) / 1600f * 360f
                val cx = width / 2f
                val cy = height / 2f
                val gradient = SweepGradient(
                    cx, cy,
                    intArrayOf(
                        Color.argb(0, 155, 89, 182),
                        Color.argb(255, 190, 130, 230),
                        Color.argb(0, 155, 89, 182),
                    ),
                    floatArrayOf(0f, 0.5f, 1f),
                )
                val matrix = Matrix()
                matrix.setRotate(angle - 90f, cx, cy)
                gradient.setLocalMatrix(matrix)
                paint.shader = gradient
                paint.alpha = 255
                paint.strokeWidth = baseStroke * 1.15f
                if (!roundedRect) {
                    drawRing(rectFor(paint.strokeWidth), paint)
                } else {
                    // 角丸四角では弧の切り取りで回す (グラデーションは使わない)
                    paint.shader = null
                    paint.color = Color.rgb(190, 130, 230)
                    drawRing(rectFor(paint.strokeWidth), paint,
                        startDeg = angle - 90f, sweepDeg = 110f)
                }
                paint.shader = null
            }
            animating && callPhase == CharmRuntime.CallPhase.SPEAKING -> {
                // 呼吸: 太さと明るさがゆっくり揺れ、外へ波紋が広がる
                val t = now / 1000f
                val breath = (sin(t * 2f * PI.toFloat() / 1.7f) + 1f) / 2f
                val stroke = baseStroke * (1f + 0.35f * breath)
                glowPaint.color = baseColor
                glowPaint.alpha = (30 + 70 * breath).toInt()
                glowPaint.strokeWidth = stroke * (2f + 0.8f * breath)
                drawRing(rectFor(glowPaint.strokeWidth), glowPaint)
                paint.color = baseColor
                paint.alpha = (205 + 50 * breath).toInt().coerceIn(0, 255)
                paint.strokeWidth = stroke
                drawRing(rectFor(stroke), paint)
                paint.alpha = 255
            }
            else -> {
                paint.color = baseColor
                paint.strokeWidth = baseStroke
                // 丸画面は従来の inset (8/466) に寄せる
                val rect = if (roundedRect) rectFor(baseStroke) else {
                    val inset = size * 8f / 466f
                    RectF(
                        width / 2f - size / 2f + inset,
                        height / 2f - size / 2f + inset,
                        width / 2f + size / 2f - inset,
                        height / 2f + size / 2f - inset,
                    )
                }
                drawRing(rect, paint)
            }
        }
        if (hangupSeconds > 0) {
            // 無音カウントダウン: アンバーで残量を重ねる (従来通り)
            paint.shader = null
            paint.alpha = 255
            paint.color = Color.rgb(243, 156, 18)
            paint.strokeWidth = baseStroke
            drawRing(
                rectFor(baseStroke), paint,
                startDeg = -90f, sweepDeg = 360f * hangupSeconds / 5f,
            )
        }
        if (animating) postInvalidateOnAnimation()
    }

    companion object {
        // L字の角丸半径比 (従来の CORNER_RATIO と同じ)
        private const val CORNER_RATIO = 0.06f
    }
}

/** 6.14: スプリング反応の倍率。開始直後に約1.06まで弾んで約0.9秒で収まる。 */
object SpringMotion {
    const val DURATION_MS = 900L

    fun scale(startedAtMs: Long, nowMs: Long): Float {
        if (startedAtMs == 0L) return 1f
        val t = (nowMs - startedAtMs) / 1000f
        if (t < 0f || t * 1000f >= DURATION_MS) return 1f
        // 減衰振動: 最初の山で約+6%、小さく行き過ぎて戻る
        return 1f + 0.085f * sin(2f * PI.toFloat() * 1.8f * t) * exp(-4f * t)
    }

    fun active(startedAtMs: Long, nowMs: Long): Boolean =
        startedAtMs != 0L && nowMs - startedAtMs in 0 until DURATION_MS

    /** 静止画の呼吸 (約3.6秒周期、scaleY ±1%)。 */
    fun breathScaleY(nowMs: Long): Float =
        1f + 0.01f * sin(nowMs / 1000f * 2f * PI.toFloat() / 3.6f)

    fun breathScaleX(nowMs: Long): Float =
        1f + 0.005f * sin(nowMs / 1000f * 2f * PI.toFloat() / 3.6f)
}
