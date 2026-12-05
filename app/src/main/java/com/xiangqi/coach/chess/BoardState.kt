package com.xiangqi.coach.chess

/**
 * 标准中国象棋 10 行 x 9 列棋盘数据结构。
 *
 * 内部统一采用标准 UCI / FEN 视角存储：
 * - row = 0 对应黑方底线 (rank 9)
 * - row = 9 对应红方底线 (rank 0)
 * - col = 0..8 对应 a..i 列
 *
 * 当屏幕上黑方在下方时 (blackAtBottom = true)，仅在识别和迷你棋盘绘制时做 180° 坐标翻转，
 * 引擎通信与记谱逻辑始终保持标准视角，彻底避免坐标错乱。
 */
enum class Side(val fenChar: Char, val displayName: String) {
    RED('w', "红"),
    BLACK('b', "黑");

    fun opposite(): Side = if (this == RED) BLACK else RED
}

enum class Piece(val fenChar: Char, val side: Side, val chineseName: String) {
    RED_KING('K', Side.RED, "帅"),
    RED_ADVISOR('A', Side.RED, "仕"),
    RED_BISHOP('B', Side.RED, "相"),
    RED_KNIGHT('N', Side.RED, "马"),
    RED_ROOK('R', Side.RED, "车"),
    RED_CANNON('C', Side.RED, "炮"),
    RED_PAWN('P', Side.RED, "兵"),

    BLACK_KING('k', Side.BLACK, "将"),
    BLACK_ADVISOR('a', Side.BLACK, "士"),
    BLACK_BISHOP('b', Side.BLACK, "象"),
    BLACK_KNIGHT('n', Side.BLACK, "马"),
    BLACK_ROOK('r', Side.BLACK, "车"),
    BLACK_CANNON('c', Side.BLACK, "炮"),
    BLACK_PAWN('p', Side.BLACK, "卒");

    companion object {
        fun fromFenChar(c: Char): Piece? = entries.firstOrNull { it.fenChar == c }
    }
}

data class Square(val row: Int, val col: Int) {
    fun toUci(): String {
        val file = ('a'.code + col).toChar()
        val rank = 9 - row
        return "$file$rank"
    }

    companion object {
        fun fromUci(uci: String): Square? {
            if (uci.length != 2) return null
            val col = uci[0] - 'a'
            val rank = uci[1] - '0'
            val row = 9 - rank
            if (col !in 0..8 || row !in 0..9) return null
            return Square(row, col)
        }
    }
}

data class BoardState(
    val grid: Array<Array<Piece?>>,
    val sideToMove: Side = Side.RED,
    val blackAtBottom: Boolean = false
) {
    fun get(row: Int, col: Int): Piece? = grid[row][col]

    fun copyGrid(): Array<Array<Piece?>> = Array(10) { r -> grid[r].copyOf() }

    /**
     * 导出标准中国象棋 FEN 字符串。
     */
    fun toFen(): String {
        val sb = StringBuilder()
        for (r in 0 until 10) {
            var empty = 0
            for (c in 0 until 9) {
                val p = grid[r][c]
                if (p == null) {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(p.fenChar)
                }
            }
            if (empty > 0) sb.append(empty)
            if (r < 9) sb.append('/')
        }
        sb.append(' ').append(sideToMove.fenChar).append(" - - 0 1")
        return sb.toString()
    }

    /**
     * 执行一步 UCI 走法（如 "h2e2"），返回新局面。
     */
    fun applyUciMove(uciMove: String): BoardState? {
        if (uciMove.length < 4) return null
        val from = Square.fromUci(uciMove.substring(0, 2)) ?: return null
        val to = Square.fromUci(uciMove.substring(2, 4)) ?: return null
        val moving = grid[from.row][from.col] ?: return null
        val next = copyGrid()
        next[from.row][from.col] = null
        next[to.row][to.col] = moving
        return BoardState(next, sideToMove.opposite(), blackAtBottom)
    }

    /**
     * 局面合法性校验（适配 Pikafish 2026+ 严格 FEN 检查，防止非法局面导致引擎退出）。
     */
    fun validateForPikafish(): String? {
        var redKing: Square? = null
        var blackKing: Square? = null
        val counts = mutableMapOf<Piece, Int>()

        for (r in 0 until 10) {
            for (c in 0 until 9) {
                val p = grid[r][c] ?: continue
                counts[p] = (counts[p] ?: 0) + 1
                when (p) {
                    Piece.RED_KING -> {
                        if (r !in 7..9 || c !in 3..5) return "红帅不在九宫内"
                        redKing = Square(r, c)
                    }
                    Piece.BLACK_KING -> {
                        if (r !in 0..2 || c !in 3..5) return "黑将不在九宫内"
                        blackKing = Square(r, c)
                    }
                    else -> Unit
                }
            }
        }

        if ((counts[Piece.RED_KING] ?: 0) != 1) return "红帅数量必须为 1"
        if ((counts[Piece.BLACK_KING] ?: 0) != 1) return "黑将数量必须为 1"

        val maxLimits = mapOf(
            Piece.RED_ROOK to 2, Piece.BLACK_ROOK to 2,
            Piece.RED_KNIGHT to 2, Piece.BLACK_KNIGHT to 2,
            Piece.RED_CANNON to 2, Piece.BLACK_CANNON to 2,
            Piece.RED_ADVISOR to 2, Piece.BLACK_ADVISOR to 2,
            Piece.RED_BISHOP to 2, Piece.BLACK_BISHOP to 2,
            Piece.RED_PAWN to 5, Piece.BLACK_PAWN to 5
        )
        for ((piece, max) in maxLimits) {
            if ((counts[piece] ?: 0) > max) return "${piece.chineseName}数量超出上限"
        }

        // 检查将帅照面
        if (redKing != null && blackKing != null && redKing.col == blackKing.col) {
            var piecesBetween = 0
            for (r in (blackKing.row + 1) until redKing.row) {
                if (grid[r][redKing.col] != null) piecesBetween++
            }
            if (piecesBetween == 0) return "将帅照面，局面不合法"
        }
        return null
    }

    /**
     * 简易指纹，用于判断相邻两帧棋盘是否发生变化。
     */
    fun boardSignature(): String {
        val sb = StringBuilder(90)
        for (r in 0 until 10) {
            for (c in 0 until 9) {
                sb.append(grid[r][c]?.fenChar ?: '.')
            }
        }
        return sb.toString()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BoardState) return false
        return sideToMove == other.sideToMove &&
            blackAtBottom == other.blackAtBottom &&
            grid.contentDeepEquals(other.grid)
    }

    override fun hashCode(): Int {
        var result = grid.contentDeepHashCode()
        result = 31 * result + sideToMove.hashCode()
        result = 31 * result + blackAtBottom.hashCode()
        return result
    }

    companion object {
        const val INITIAL_FEN =
            "rnbakabnr/9/1c5c1/p1p1p1p1p/9/9/P1P1P1P1P/1C5C1/9/RNBAKABNR w - - 0 1"

        // 对应示例截图中的开局：红方先进三兵，轮到黑方走（黑方在下方）
        const val DEMO_FEN =
            "rnbakabnr/9/1c5c1/p1p1p1p1p/9/6P2/P1P1P3P/1C5C1/9/RNBAKABNR b - - 0 1"

        fun fromFen(fen: String, blackAtBottom: Boolean = false): BoardState? {
            val parts = fen.trim().split(Regex("\\s+"))
            if (parts.isEmpty()) return null
            val rows = parts[0].split('/')
            if (rows.size != 10) return null
            val grid = Array(10) { arrayOfNulls<Piece>(9) }
            for (r in 0 until 10) {
                var c = 0
                for (ch in rows[r]) {
                    if (ch in '1'..'9') {
                        c += (ch - '0')
                    } else {
                        val piece = Piece.fromFenChar(ch) ?: return null
                        if (c >= 9) return null
                        grid[r][c] = piece
                        c++
                    }
                }
                if (c != 9) return null
            }
            val side = if (parts.size > 1 && parts[1] == "b") Side.BLACK else Side.RED
            return BoardState(grid, side, blackAtBottom)
        }
    }
}
