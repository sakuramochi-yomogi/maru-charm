package jp.maruclaude.charm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 5.3: 撫で・引っ張り反応 (丸画面とL字表示で共通)。
 *
 * 判定はなぞり距離と向きの反転で行い、短いタップ (通話開始/終了) と
 * 競合しない:
 * - 撫で: なぞった総距離が伸び、途中で向きが反転する (行って戻る)
 *   動き。一定距離ごとに喜び反応を返す。
 * - 引っ張り: 反転せず一方向へ大きく引く動き。アバターが指について
 *   伸び、離すとバネで戻る。強く引いて離すと転ぶこともある。
 *
 * 座標は呼び出し側のView座標。unitPx は「丸画面466pxを1とする倍率」で、
 * L字の大きな四角でも同じ体感になるようしきい値を比例させる。
 */
class PetGestureTracker(
    private val onPet: (x: Float, y: Float, first: Boolean) -> Unit,
    private val onPullRelease: (distancePx: Float, dirX: Float) -> Unit,
) {
    enum class Mode { NONE, PET, PULL }

    var mode: Mode = Mode.NONE
        private set
    /** ジェスチャが成立してタップを抑止すべきか。 */
    val consumed: Boolean get() = mode != Mode.NONE

    // 引っ張りでアバターをずらす量 (表示側のstepMotionが合成する)
    var pullX = 0f
        private set
    var pullY = 0f
        private set
    private var pullTargetX = 0f
    private var pullTargetY = 0f
    private var pulling = false

    // 喜び跳ねの開始時刻。表示側が hopY() で上下動に変換する。
    private var joyStartedAtMs = 0L
    var petCount = 0
        private set
    var pullCount = 0
        private set

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var pathPx = 0f
    private var reversals = 0
    private var lastDirX = 0f
    private var lastDirY = 0f
    private var nextPetAtPathPx = 0f
    private var tracking = false

    fun onTouch(event: MotionEvent, unitPx: Float) {
        val unit = if (unitPx > 0f) unitPx else 1f
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = true
                mode = Mode.NONE
                downX = event.x; downY = event.y
                lastX = event.x; lastY = event.y
                pathPx = 0f
                reversals = 0
                lastDirX = 0f; lastDirY = 0f
                nextPetAtPathPx = PET_FIRST_PATH * unit
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return
                val dx = event.x - lastX
                val dy = event.y - lastY
                val seg = hypot(dx, dy)
                if (seg < 2f * unit) return
                pathPx += seg
                // 向きの反転 (行って戻る = 撫で) を数える
                val dirX = dx / seg
                val dirY = dy / seg
                if ((lastDirX != 0f || lastDirY != 0f) &&
                    dirX * lastDirX + dirY * lastDirY < -0.35f) {
                    reversals++
                }
                lastDirX = dirX; lastDirY = dirY
                lastX = event.x; lastY = event.y
                val netX = event.x - downX
                val netY = event.y - downY
                val net = hypot(netX, netY)
                when (mode) {
                    Mode.NONE -> {
                        when {
                            // 撫で: 反転ありで十分なぞった
                            reversals >= 1 && pathPx >= PET_FIRST_PATH * unit ->
                                enterPet(event.x, event.y, unit)
                            // 引っ張り: 反転なしで一方向へ大きく引いた
                            reversals == 0 && net >= PULL_START * unit ->
                                enterPull(netX, netY, unit)
                            // 反転は無いが長くなぞった (円を描く撫で等)
                            pathPx >= PET_LONG_PATH * unit && net < pathPx * 0.7f ->
                                enterPet(event.x, event.y, unit)
                        }
                    }
                    Mode.PET -> {
                        if (pathPx >= nextPetAtPathPx) {
                            nextPetAtPathPx = pathPx + PET_REPEAT_PATH * unit
                            petCount++
                            joyStartedAtMs = System.currentTimeMillis()
                            onPet(event.x, event.y, false)
                        }
                    }
                    Mode.PULL -> updatePullTarget(netX, netY, unit)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (tracking && mode == Mode.PULL) {
                    val netX = event.x - downX
                    val netY = event.y - downY
                    val net = hypot(netX, netY)
                    pullCount++
                    joyStartedAtMs = System.currentTimeMillis()
                    onPullRelease(net / unit, if (netX >= 0f) 1f else -1f)
                }
                tracking = false
                pulling = false
                pullTargetX = 0f
                pullTargetY = 0f
                // modeはタップ抑止のため少し残し、次のDOWNで初期化する
            }
        }
    }

    private fun enterPet(x: Float, y: Float, unit: Float) {
        mode = Mode.PET
        nextPetAtPathPx = pathPx + PET_REPEAT_PATH * unit
        petCount++
        joyStartedAtMs = System.currentTimeMillis()
        onPet(x, y, true)
    }

    private fun enterPull(netX: Float, netY: Float, unit: Float) {
        mode = Mode.PULL
        pulling = true
        updatePullTarget(netX, netY, unit)
    }

    private fun updatePullTarget(netX: Float, netY: Float, unit: Float) {
        // 指の移動量をそのままではなく、少し抵抗のある追従にする
        val maxPull = PULL_MAX * unit
        var tx = netX * 0.55f
        var ty = netY * 0.55f
        val mag = hypot(tx, ty)
        if (mag > maxPull && mag > 0f) {
            tx *= maxPull / mag
            ty *= maxPull / mag
        }
        pullTargetX = tx
        pullTargetY = ty
    }

    /** 表示フレームごとに呼ぶ。引っ張りの追従/バネ戻り。 */
    fun update(dtSec: Float) {
        val k = if (pulling) 18f else 10f
        val lerp = (1f - kotlin.math.exp(-dtSec * k)).coerceIn(0f, 1f)
        pullX += (pullTargetX - pullX) * lerp
        pullY += (pullTargetY - pullY) * lerp
        if (!pulling && abs(pullX) < 0.5f && abs(pullY) < 0.5f) {
            pullX = 0f; pullY = 0f
        }
    }

    /** 喜び跳ねの上下量 (px)。unitPx比例、通話中は呼び出し側で弱める。 */
    fun hopY(nowMs: Long, unitPx: Float): Float {
        if (joyStartedAtMs == 0L) return 0f
        val t = (nowMs - joyStartedAtMs) / 480f
        if (t >= 1f) return 0f
        return -sin(t * Math.PI.toFloat()) * 16f * unitPx
    }

    /** 引っ張り量に応じた伸び倍率 (1.0〜約1.16)。 */
    fun stretch(unitPx: Float): Float {
        val mag = hypot(pullX, pullY) / (if (unitPx > 0f) unitPx else 1f)
        return 1f + min(0.16f, mag / 520f)
    }

    /** 6.15: 短いタップへの喜び跳ね (L字表示で使う)。 */
    fun tapJoy() {
        joyStartedAtMs = System.currentTimeMillis()
    }

    fun reset() {
        tracking = false
        pulling = false
        mode = Mode.NONE
        pullX = 0f; pullY = 0f
        pullTargetX = 0f; pullTargetY = 0f
        joyStartedAtMs = 0L
    }

    companion object {
        // しきい値は丸画面466px基準のpx。タップ (ほぼ動かない) とは
        // 明確に離し、通話開始タップを邪魔しない。
        private const val PET_FIRST_PATH = 130f
        private const val PET_LONG_PATH = 260f
        private const val PET_REPEAT_PATH = 110f
        private const val PULL_START = 95f
        private const val PULL_MAX = 95f
        /** この距離 (466基準px) 以上引いて離すと転ぶ。 */
        const val PULL_FALL_DISTANCE = 210f
    }
}

/**
 * 撫で・引っ張りの喜びエフェクト。指の位置からハートと星が
 * ふわっと浮かんで消える。顔には重ねない前提ではなく、指の周囲に
 * 小さく出すだけなのでアバターが変わってもズレの問題はない。
 * タップは透過する (isClickable=false で使うこと)。
 */
class PetEffectView(context: Context) : View(context) {
    private data class Particle(
        val startX: Float,
        val startY: Float,
        val driftX: Float,
        val sizePx: Float,
        val heart: Boolean,
        val color: Int,
        val bornAtMs: Long,
        val lifeMs: Long,
    )

    private val particles = mutableListOf<Particle>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val random = java.util.Random()

    /** (x,y) の周囲にハート/星を出す。countは通話中などに減らす。 */
    fun burst(x: Float, y: Float, unitPx: Float, count: Int = 5) {
        val now = System.currentTimeMillis()
        val unit = if (unitPx > 0f) unitPx else 1f
        repeat(count.coerceIn(1, 10)) { i ->
            val heart = i % 2 == 0
            particles.add(
                Particle(
                    startX = x + (random.nextFloat() - 0.5f) * 70f * unit,
                    startY = y + (random.nextFloat() - 0.5f) * 40f * unit,
                    driftX = (random.nextFloat() - 0.5f) * 36f * unit,
                    sizePx = (13f + random.nextFloat() * 11f) * unit,
                    heart = heart,
                    color = if (heart) HEART_COLORS[i % HEART_COLORS.size]
                        else STAR_COLOR,
                    bornAtMs = now + i * 45L,
                    lifeMs = 950L + random.nextInt(350),
                )
            )
        }
        if (particles.size > 60) {
            particles.subList(0, particles.size - 60).clear()
        }
        invalidate()
    }

    fun clear() {
        particles.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (particles.isEmpty()) return
        val now = System.currentTimeMillis()
        val iter = particles.iterator()
        var alive = false
        while (iter.hasNext()) {
            val p = iter.next()
            val t = (now - p.bornAtMs).toFloat() / p.lifeMs
            if (t >= 1f) {
                iter.remove()
                continue
            }
            if (t < 0f) {
                alive = true
                continue
            }
            alive = true
            val alpha = when {
                t < 0.15f -> t / 0.15f
                t > 0.65f -> 1f - (t - 0.65f) / 0.35f
                else -> 1f
            }.coerceIn(0f, 1f)
            val cx = p.startX + p.driftX * t
            val cy = p.startY - 86f * t * (p.sizePx / 18f)
            val size = p.sizePx * (0.7f + 0.3f * min(1f, t * 3f))
            paint.color = p.color
            paint.alpha = (alpha * 235).toInt()
            if (p.heart) drawHeart(canvas, cx, cy, size)
            else drawStar(canvas, cx, cy, size)
        }
        if (alive) postInvalidateOnAnimation()
    }

    private fun drawHeart(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        val s = size
        path.reset()
        path.moveTo(cx, cy + s * 0.85f)
        path.cubicTo(
            cx - s * 1.15f, cy + s * 0.1f,
            cx - s * 0.72f, cy - s * 0.85f,
            cx, cy - s * 0.28f,
        )
        path.cubicTo(
            cx + s * 0.72f, cy - s * 0.85f,
            cx + s * 1.15f, cy + s * 0.1f,
            cx, cy + s * 0.85f,
        )
        path.close()
        canvas.drawPath(path, paint)
    }

    private fun drawStar(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        val outer = size
        val inner = size * 0.45f
        path.reset()
        for (i in 0 until 10) {
            val r = if (i % 2 == 0) outer else inner
            val angle = -Math.PI / 2 + i * Math.PI / 5
            val px = cx + (r * kotlin.math.cos(angle)).toFloat()
            val py = cy + (r * kotlin.math.sin(angle)).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        canvas.drawPath(path, paint)
    }

    companion object {
        private val HEART_COLORS = intArrayOf(
            Color.rgb(255, 105, 160),
            Color.rgb(255, 138, 184),
            Color.rgb(244, 114, 182),
        )
        private val STAR_COLOR = Color.rgb(255, 204, 64)
    }
}
