package com.xiangqi.coach.chess

import kotlin.math.abs

/**
 * 将引擎输出的 UCI 走法（如 "h2e2"）转换为标准中文象棋纵线记谱（如 "炮二平五" / "炮2平3"）。
 */
object XiangqiNotation {

    private val RED_NUMS = arrayOf("", "一", "二", "三", "四", "五", "六", "七", "八", "九")
    private val BLACK_NUMS = arrayOf("", "1", "2", "3", "4", "5", "6", "7", "8", "9")

    private fun fileNumber(side: Side, col: Int): Int {
        // 红方从右往左 1..9 (col 8 -> 1, col 0 -> 9)
        // 黑方从左往右 1..9 (col 0 -> 1, col 8 -> 9)
        return if (side == Side.RED) 9 - col else col + 1
    }

    private fun formatNum(side: Side, num: Int): String {
        return if (side == Side.RED) RED_NUMS[num] else BLACK_NUMS[num]
    }

    fun uciToChinese(board: BoardState, uciMove: String): String {
        if (uciMove.length < 4) return uciMove
        val from = Square.fromUci(uciMove.substring(0, 2)) ?: return uciMove
        val to = Square.fromUci(uciMove.substring(2, 4)) ?: return uciMove
        val piece = board.get(from.row, from.col) ?: return uciMove

        val side = piece.side
        val fromFile = fileNumber(side, from.col)
        val toFile = fileNumber(side, to.col)

        // 检查同列是否有同类棋子（前/后 消歧）
        val sameColRows = mutableListOf<Int>()
        for (r in 0 until 10) {
            if (board.get(r, from.col) == piece) {
                sameColRows.add(r)
            }
        }

        val prefix = if (sameColRows.size == 2) {
            val isFront = if (side == Side.RED) {
                from.row < sameColRows.first { it != from.row }
            } else {
                from.row > sameColRows.first { it != from.row }
            }
            (if (isFront) "前" else "后") + piece.chineseName
        } else {
            piece.chineseName + formatNum(side, fromFile)
        }

        val isDiagonalPiece = piece in setOf(
            Piece.RED_KNIGHT, Piece.BLACK_KNIGHT,
            Piece.RED_BISHOP, Piece.BLACK_BISHOP,
            Piece.RED_ADVISOR, Piece.BLACK_ADVISOR
        )

        val deltaRow = to.row - from.row
        val action: String
        val target: String

        if (deltaRow == 0) {
            action = "平"
            target = formatNum(side, toFile)
        } else {
            val isForward = if (side == Side.RED) deltaRow < 0 else deltaRow > 0
            action = if (isForward) "进" else "退"
            target = if (isDiagonalPiece) {
                formatNum(side, toFile)
            } else {
                formatNum(side, abs(deltaRow))
            }
        }

        return "$prefix$action$target"
    }

    /**
     * 将连续的 UCI PV 序列转为可读的中文着法列表。
     */
    fun pvToChineseList(startBoard: BoardState, pvMoves: List<String>, maxCount: Int = 3): List<String> {
        val result = mutableListOf<String>()
        var current = startBoard
        for (move in pvMoves.take(maxCount)) {
            result.add(uciToChinese(current, move))
            current = current.applyUciMove(move) ?: break
        }
        return result
    }

    /**
     * 格式化引擎分数（输入为当前走棋方视角 centipawns，输出统一转为红/黑视角）。
     */
    fun formatScore(sideToMove: Side, scoreCp: Int?, mateIn: Int?): Pair<String, Boolean> {
        if (mateIn != null) {
            val redAdvantage = if (sideToMove == Side.RED) mateIn > 0 else mateIn < 0
            val steps = abs(mateIn)
            val label = if (redAdvantage) "红胜 M$steps" else "黑胜 M$steps"
            return label to redAdvantage
        }
        val cp = scoreCp ?: 0
        val redCp = if (sideToMove == Side.RED) cp else -cp
        return when {
            abs(redCp) < 15 -> "均势 0.00" to true
            redCp > 0 -> String.format("红优 %.2f", redCp / 100.0) to true
            else -> String.format("黑优 %.2f", abs(redCp) / 100.0) to false
        }
    }
}
