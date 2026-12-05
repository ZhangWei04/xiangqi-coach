package com.xiangqi.coach.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.xiangqi.coach.chess.BoardState
import com.xiangqi.coach.chess.Side
import com.xiangqi.coach.chess.Square
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 右侧迷你棋盘预览视图：绘制木质棋盘、楚河汉界、棋子与推荐走法箭头。
 */
class MiniBoardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var boardState: BoardState? = BoardState.fromFen(BoardState.DEMO_FEN, blackAtBottom = true)
    private var bestMoveUci: String? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E8C894")
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5C4024")
        strokeWidth = 1.6f
        style = Paint.Style.STROKE
    }
    private val pieceFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5DFB3")
        style = Paint.Style.FILL
    }
    private val pieceStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6E4A24")
        strokeWidth = 1.5f
        style = Paint.Style.STROKE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val arrowOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC1A202C")
        strokeWidth = 8.5f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val arrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    fun updateBoard(state: BoardState?, bestMove: String?) {
        boardState = state
        bestMoveUci = bestMove
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 绘制圆角木质棋盘底板
        canvas.drawRoundRect(RectF(0f, 0f, w, h), 14f, 14f, bgPaint)

        val padX = w * 0.085f
        val padY = h * 0.075f
        val cellW = (w - padX * 2f) / 8f
        val cellH = (h - padY * 2f) / 9f

        // 10 条横线
        for (r in 0 until 10) {
            val y = padY + r * cellH
            canvas.drawLine(padX, y, w - padX, y, linePaint)
        }
        // 9 条竖线（楚河汉界断开中间 7 条）
        for (c in 0 until 9) {
            val x = padX + c * cellW
            if (c == 0 || c == 8) {
                canvas.drawLine(x, padY, x, h - padY, linePaint)
            } else {
                canvas.drawLine(x, padY, x, padY + 4 * cellH, linePaint)
                canvas.drawLine(x, padY + 5 * cellH, x, h - padY, linePaint)
            }
        }
        // 九宫斜线
        canvas.drawLine(padX + 3 * cellW, padY, padX + 5 * cellW, padY + 2 * cellH, linePaint)
        canvas.drawLine(padX + 5 * cellW, padY, padX + 3 * cellW, padY + 2 * cellH, linePaint)
        canvas.drawLine(padX + 3 * cellW, padY + 7 * cellH, padX + 5 * cellW, padY + 9 * cellH, linePaint)
        canvas.drawLine(padX + 5 * cellW, padY + 7 * cellH, padX + 3 * cellW, padY + 9 * cellH, linePaint)

        val state = boardState ?: return
        val pieceRadius = min(cellW, cellH) * 0.44f
        textPaint.textSize = pieceRadius * 1.28f

        // 绘制棋子
        for (r in 0 until 10) {
            for (c in 0 until 9) {
                val piece = state.get(r, c) ?: continue
                val drawR = if (state.blackAtBottom) 9 - r else r
                val drawC = if (state.blackAtBottom) 8 - c else c
                val cx = padX + drawC * cellW
                val cy = padY + drawR * cellH

                canvas.drawCircle(cx, cy, pieceRadius, pieceFillPaint)
                canvas.drawCircle(cx, cy, pieceRadius, pieceStrokePaint)

                textPaint.color = if (piece.side == Side.RED) {
                    Color.parseColor("#B91C1C")
                } else {
                    Color.parseColor("#1F2937")
                }
                val fm = textPaint.fontMetrics
                val textY = cy - (fm.ascent + fm.descent) / 2f
                canvas.drawText(piece.chineseName, cx, textY, textPaint)
            }
        }

        // 绘制推荐着法箭头
        val move = bestMoveUci ?: return
        if (move.length >= 4) {
            val from = Square.fromUci(move.substring(0, 2)) ?: return
            val to = Square.fromUci(move.substring(2, 4)) ?: return
            val fromR = if (state.blackAtBottom) 9 - from.row else from.row
            val fromC = if (state.blackAtBottom) 8 - from.col else from.col
            val toR = if (state.blackAtBottom) 9 - to.row else to.row
            val toC = if (state.blackAtBottom) 8 - to.col else to.col

            val startX = padX + fromC * cellW
            val startY = padY + fromR * cellH
            val endX = padX + toC * cellW
            val endY = padY + toR * cellH
            drawArrow(canvas, startX, startY, endX, endY)
        }
    }

    private fun drawArrow(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val headLen = 15f
        val lineEndX = (x2 - headLen * 0.65f * cos(angle)).toFloat()
        val lineEndY = (y2 - headLen * 0.65f * sin(angle)).toFloat()

        canvas.drawLine(x1, y1, lineEndX, lineEndY, arrowOutlinePaint)
        canvas.drawLine(x1, y1, lineEndX, lineEndY, arrowFillPaint)

        val path = Path().apply {
            moveTo(x2, y2)
            lineTo(
                (x2 - headLen * cos(angle - Math.PI / 6)).toFloat(),
                (y2 - headLen * sin(angle - Math.PI / 6)).toFloat()
            )
            lineTo(
                (x2 - headLen * cos(angle + Math.PI / 6)).toFloat(),
                (y2 - headLen * sin(angle + Math.PI / 6)).toFloat()
            )
            close()
        }
        canvas.drawPath(path, arrowOutlinePaint)
        canvas.drawPath(path, arrowHeadPaint)
    }
}
