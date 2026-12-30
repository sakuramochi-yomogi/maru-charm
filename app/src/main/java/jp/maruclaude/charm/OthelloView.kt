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
import kotlin.math.cos
import kotlin.math.min
import kotlin.random.Random

/**
 * 6.0: L字モード下半分のミニゲーム「ミューズとオセロ」。
 * 子供=白、ミューズ=黒 (CPU、弱め)。合法手ヒント、石数、
 * リセット、先手切替、待った (undo) 付き。通信は使わない。
 */
class OthelloView(context: Context) : View(context) {

    companion object {
        const val EMPTY = 0
        const val BLACK = 1 // ミューズ (CPU)
        const val WHITE = 2 // 子供
    }

    /** 状態文言 (石数・手番・結果) が変わったら呼ばれる。 */
    var onStateChanged: ((String) -> Unit)? = null

    private val board = IntArray(64)
    private var turn = WHITE
    private var childFirst = true
    private var gameOver = false
    private var cpuThinking = false
    private var lastMove = -1
    private var lastMoveBy = EMPTY
    private val history = mutableListOf<IntArray>() // undo用 (盤+手番)
    private val handler = Handler(Looper.getMainLooper())
    // 6.2: ひっくり返りアニメーション。対戦してる感が出るよう、
    // 置いた石が弾み、裏返る石が順に回転して色が変わる。
    private var animFlips: List<Int> = emptyList()
    private var animPlaced = -1
    private var animColor = EMPTY
    private var animStartMs = 0L
    private val animating: Boolean get() = animPlaced >= 0
    private val random = Random(System.currentTimeMillis())

    private val boardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(24, 110, 72)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(12, 70, 44)
        strokeWidth = 3f
    }
    private val blackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(28, 24, 30)
    }
    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(250, 246, 240)
    }
    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(60, 50, 55)
    }
    private val cheekPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(244, 170, 180)
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 235, 150)
    }
    private val lastPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 140, 170)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    init {
        reset(childFirst = true)
    }

    fun isChildFirst(): Boolean = childFirst

    fun reset(childFirst: Boolean) {
        this.childFirst = childFirst
        board.fill(EMPTY)
        board[3 * 8 + 3] = WHITE
        board[3 * 8 + 4] = BLACK
        board[4 * 8 + 3] = BLACK
        board[4 * 8 + 4] = WHITE
        turn = if (childFirst) WHITE else BLACK
        gameOver = false
        cpuThinking = false
        lastMove = -1
        lastMoveBy = EMPTY
        history.clear()
        animFlips = emptyList(); animPlaced = -1; animColor = EMPTY
        handler.removeCallbacksAndMessages(null)
        notifyState()
        invalidate()
        maybeCpuMove()
    }

    /** 子供の直前の一手まで戻す (CPUの手も一緒に取り消す)。 */
    fun undo() {
        if (cpuThinking || animating) return
        // history には各手の直前の盤が入っている。子供の手番の
        // 状態まで巻き戻す。
        while (history.isNotEmpty()) {
            val snap = history.removeAt(history.size - 1)
            snap.copyInto(board, 0, 0, 64)
            turn = snap[64]
            lastMove = snap[65]
            lastMoveBy = snap[66]
            if (turn == WHITE) break
        }
        gameOver = false
        notifyState()
        invalidate()
        // 6.5: CPU先手で子供がまだ打っていない状態で「待った」を
        // 押すと turn=BLACK に戻る。ここでCPUを再開しないと
        // CPUが永遠に打たずタッチも効かなくなる。
        if (turn == BLACK && !gameOver) maybeCpuMove()
    }

    /**
     * 6.5: 画面復帰・再表示時の再開。アニメ中やCPU思考中に
     * 裏へ回ると遅延コールバックが消え、手番が進まなくなる
     * ことがあるため、アニメ中なら即確定して advance() し、
     * CPUの番で止まっていたら maybeCpuMove() で再開する。
     */
    fun resumeIfNeeded() {
        if (animating) {
            handler.removeCallbacksAndMessages(null)
            animFlips = emptyList(); animPlaced = -1; animColor = EMPTY
            cpuThinking = false
            invalidate()
            advance()
            return
        }
        if (!gameOver && turn == BLACK && !cpuThinking) {
            maybeCpuMove()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resumeIfNeeded()
    }

    // 6.2: 与えられた領域 (L字の下半分) いっぱいに広がり、
    // 盤はその中で中央に正方形で描く。ヒンジ部分にはみ出さない。
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(
            if (w > 0) w else h,
            if (h > 0) h else w,
        )
    }

    private fun boardSize(): Float = min(width, height).toFloat()
    private fun boardOffsetX(): Float = (width - boardSize()) / 2f
    private fun boardOffsetY(): Float = (height - boardSize()) / 2f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = boardSize()
        if (size <= 0f) return
        val cell = size / 8f
        val ox = boardOffsetX()
        val oy = boardOffsetY()
        canvas.drawRect(ox, oy, ox + size, oy + size, boardPaint)
        for (i in 0..8) {
            canvas.drawLine(ox + i * cell, oy, ox + i * cell, oy + size, linePaint)
            canvas.drawLine(ox, oy + i * cell, ox + size, oy + i * cell, linePaint)
        }
        val hints = if (!gameOver && turn == WHITE && !cpuThinking && !animating)
            legalMoves(WHITE) else emptyList()
        // 6.2: アニメーションの進み具合 (置いた石の弾み + 裏返りの回転)
        val animT = if (animating)
            ((System.currentTimeMillis() - animStartMs) / 620f).coerceIn(0f, 1f)
        else 1f
        for (y in 0..7) for (x in 0..7) {
            val idx = y * 8 + x
            val cx = ox + (x + 0.5f) * cell
            val cy = oy + (y + 0.5f) * cell
            var drawColor = board[idx]
            var scaleX = 1f
            var scaleY = 1f
            if (animating && idx == animPlaced) {
                // 置いた瞬間に少し大きく弾んで収まる
                val pop = 1f + 0.35f * (1f - animT) * (1f - animT)
                scaleX = pop; scaleY = pop
            } else if (animating && idx in animFlips) {
                // 置いた石から近い順に、横回転しながら裏返る
                val order = animFlips.indexOf(idx)
                val local = ((animT * 1.6f) - order * 0.08f).coerceIn(0f, 1f)
                scaleX = abs(cos(local * Math.PI)).toFloat().coerceAtLeast(0.08f)
                if (local < 0.5f) {
                    drawColor = if (animColor == BLACK) WHITE else BLACK
                }
            }
            if (drawColor != EMPTY) {
                canvas.save()
                canvas.translate(cx, cy)
                canvas.scale(scaleX, scaleY)
                when (drawColor) {
                    BLACK -> canvas.drawCircle(0f, 0f, cell * 0.42f, blackPaint)
                    WHITE -> {
                        canvas.drawCircle(0f, 0f, cell * 0.42f, whitePaint)
                        // 白石に小さな顔 (Jolly風)
                        val eye = cell * 0.045f
                        canvas.drawCircle(-cell * 0.15f, -cell * 0.05f, eye, facePaint)
                        canvas.drawCircle(cell * 0.15f, -cell * 0.05f, eye, facePaint)
                        canvas.drawCircle(-cell * 0.24f, cell * 0.10f, cell * 0.07f, cheekPaint)
                        canvas.drawCircle(cell * 0.24f, cell * 0.10f, cell * 0.07f, cheekPaint)
                    }
                }
                canvas.restore()
            }
            if (idx in hints) {
                canvas.drawCircle(cx, cy, cell * 0.13f, hintPaint)
            }
            if (idx == lastMove && !animating) {
                canvas.drawCircle(cx, cy, cell * 0.46f, lastPaint)
            }
        }
        if (animating) postInvalidateDelayed(16)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_UP) return true
        if (gameOver || cpuThinking || animating || turn != WHITE) return true
        val size = boardSize()
        if (size <= 0f) return true
        val x = ((event.x - boardOffsetX()) / (size / 8f)).toInt()
        val y = ((event.y - boardOffsetY()) / (size / 8f)).toInt()
        if (x !in 0..7 || y !in 0..7) return true
        val idx = y * 8 + x
        if (flipsFor(idx, WHITE).isEmpty()) return true
        applyMoveAnimated(idx, WHITE)
        return true
    }

    private fun flipsFor(idx: Int, color: Int): List<Int> {
        if (board[idx] != EMPTY) return emptyList()
        val opponent = if (color == BLACK) WHITE else BLACK
        val x0 = idx % 8
        val y0 = idx / 8
        val result = mutableListOf<Int>()
        for (dy in -1..1) for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val line = mutableListOf<Int>()
            var x = x0 + dx
            var y = y0 + dy
            while (x in 0..7 && y in 0..7 && board[y * 8 + x] == opponent) {
                line.add(y * 8 + x)
                x += dx
                y += dy
            }
            if (line.isNotEmpty() && x in 0..7 && y in 0..7 &&
                board[y * 8 + x] == color) {
                result.addAll(line)
            }
        }
        return result
    }

    private fun legalMoves(color: Int): List<Int> =
        (0..63).filter { flipsFor(it, color).isNotEmpty() }

    /** 6.2: 石を置いて裏返りアニメーションを見せてから手番を進める。 */
    private fun applyMoveAnimated(idx: Int, color: Int) {
        val flips = applyMove(idx, color)
        // 置いた石から近い順に裏返す
        animFlips = flips.sortedBy { f ->
            val dx = (f % 8) - (idx % 8)
            val dy = (f / 8) - (idx / 8)
            dx * dx + dy * dy
        }
        animPlaced = idx
        animColor = color
        if (color == BLACK) cpuThinking = true
        animStartMs = System.currentTimeMillis()
        notifyState()
        invalidate()
        handler.postDelayed({
            animFlips = emptyList(); animPlaced = -1; animColor = EMPTY
            cpuThinking = false
            invalidate()
            advance()
        }, 680)
    }

    private fun applyMove(idx: Int, color: Int): List<Int> {
        val snap = IntArray(67)
        board.copyInto(snap, 0, 0, 64)
        snap[64] = turn
        snap[65] = lastMove
        snap[66] = lastMoveBy
        history.add(snap)
        val flips = flipsFor(idx, color)
        board[idx] = color
        flips.forEach { board[it] = color }
        lastMove = idx
        lastMoveBy = color
        return flips
    }

    /** 手番を進め、パス・終局・CPU手番を処理する。 */
    private fun advance() {
        val next = if (turn == WHITE) BLACK else WHITE
        when {
            legalMoves(next).isNotEmpty() -> turn = next
            legalMoves(turn).isNotEmpty() -> {
                // 相手はパス。手番はそのまま。
                notifyState(passed = next)
                invalidate()
                maybeCpuMove()
                return
            }
            else -> {
                gameOver = true
                notifyState()
                invalidate()
                return
            }
        }
        notifyState()
        invalidate()
        maybeCpuMove()
    }

    private fun maybeCpuMove() {
        if (gameOver || turn != BLACK) return
        cpuThinking = true
        notifyState()
        handler.postDelayed({
            cpuThinking = false
            if (gameOver || turn != BLACK) return@postDelayed
            val moves = legalMoves(BLACK)
            if (moves.isEmpty()) {
                advance()
                return@postDelayed
            }
            applyMoveAnimated(chooseCpuMove(moves), BLACK)
        }, 1500) // 6.2: 早すぎたので、考えてる間を長めに置く
    }

    /**
     * 弱めCPU: 子供が楽しめるよう、よくランダムに打ち、
     * 角も半分くらい見逃す。たまに一番多く取れる手も打つ。
     */
    private fun chooseCpuMove(moves: List<Int>): Int {
        val corners = setOf(0, 7, 56, 63)
        val nonCorner = moves.filter { it !in corners }
        val pool = if (nonCorner.isNotEmpty() && random.nextFloat() < 0.6f)
            nonCorner else moves
        return if (random.nextFloat() < 0.45f) {
            pool.random(random)
        } else {
            // 取れる数が多い手に少し寄せる (完全な最善にはしない)
            pool.maxByOrNull { flipsFor(it, BLACK).size + random.nextInt(3) }
                ?: pool.first()
        }
    }

    private fun counts(): Pair<Int, Int> {
        var black = 0
        var white = 0
        for (c in board) when (c) {
            BLACK -> black++
            WHITE -> white++
        }
        return black to white
    }

    private fun notifyState(passed: Int? = null) {
        val (black, white) = counts()
        val text = when {
            gameOver -> when {
                white > black -> "おわり! 白 $white - 黒 $black で きみの勝ち!"
                black > white -> "おわり! 白 $white - 黒 $black で ミューズの勝ち!"
                else -> "おわり! 白 $white - 黒 $black で 引き分け!"
            }
            passed == BLACK -> "ミューズは置けないからパスだよ。白 $white - 黒 $black / きみの番"
            passed == WHITE -> "きみは置けないからパスだよ。白 $white - 黒 $black / ミューズの番"
            cpuThinking || turn == BLACK ->
                "白(きみ) $white - 黒(ミューズ) $black / ミューズが考えてるよ…"
            else -> "白(きみ) $white - 黒(ミューズ) $black / きみの番だよ"
        }
        val lastText = if (lastMove >= 0) {
            val who = if (lastMoveBy == WHITE) "きみ" else "ミューズ"
            "直近: $who が ${coord(lastMove)} に置いたよ / "
        } else ""
        onStateChanged?.invoke(lastText + text)
        CharmRuntime.setOthelloState(detailState(black, white), !gameOver, lastText + text)
    }

    private fun coord(idx: Int): String =
        "${'a' + (idx % 8)}${idx / 8 + 1}"

    /** Muse側が game.state で読む盤面詳細。 */
    private fun detailState(black: Int, white: Int): String {
        val rows = (0..7).joinToString("\n") { y ->
            (0..7).joinToString("") { x ->
                when (board[y * 8 + x]) {
                    BLACK -> "●"
                    WHITE -> "○"
                    else -> "・"
                }
            }
        }
        val turnText = when {
            gameOver -> "終局"
            turn == WHITE -> "子供(白)の番"
            else -> "ミューズ(黒/CPU)の番"
        }
        val lastText = if (lastMove >= 0)
            "${if (lastMoveBy == WHITE) "子供(白)" else "ミューズ(黒)"} ${coord(lastMove)}"
        else "なし"
        val legal = if (gameOver) "なし"
        else legalMoves(turn).joinToString(",") { coord(it) }
            .ifEmpty { "なし(パス)" }
        return "オセロ盤面 (●=黒ミューズ ○=白子供 ・=空き、列a-h/行1-8)\n" +
            rows + "\n石数: 白(子供)=$white 黒(ミューズ)=$black" +
            "\n手番: $turnText / 直近手: $lastText / 合法手: $legal"
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        animFlips = emptyList(); animPlaced = -1; animColor = EMPTY
        cpuThinking = false
        super.onDetachedFromWindow()
    }
}
