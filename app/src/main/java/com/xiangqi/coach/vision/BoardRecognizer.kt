package com.xiangqi.coach.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.xiangqi.coach.chess.BoardState
import com.xiangqi.coach.chess.Piece
import com.xiangqi.coach.chess.Side
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 轻量级纯 Kotlin 象棋棋盘与棋子识别器（无 OpenCV 体积依赖）。
 *
 * 工作流：
 * 1. 自动检测木质棋盘区域（暖色调棋盘包围盒）并映射到 9×10 交叉点；
 * 2. 在每个交叉点提取局部块，基于圆形边缘对比度与 HSV 红/黑墨色判断是否有子与阵营；
 * 3. 使用归一化互相关 (NCC) 匹配已采集的棋子模板；
 *    支持「一键开局校准」：在开局盘面自动采集当前象棋软件的 14 种棋子模板并持久化，
 *    从而自适应任意象棋 App 的棋盘皮肤。
 */
class BoardRecognizer(private val context: Context) {

    private val templateSize = 24
    private val templates = mutableMapOf<Piece, FloatArray>()

    data class RecognitionResult(
        val board: BoardState,
        val confidence: Float,
        val calibrated: Boolean
    )

    fun hasTemplates(): Boolean = templates.size >= 14

    /**
     * 在标准开局盘面上自动采集 14 种棋子模板（支持红在下或黑在下）。
     */
    fun calibrateFromOpeningFrame(bitmap: Bitmap): Boolean {
        val roi = detectBoardRect(bitmap) ?: return false
        val rawSides = Array(10) { arrayOfNulls<Side>(9) }

        for (r in 0 until 10) {
            for (c in 0 until 9) {
                val (cx, cy, cellR) = intersectionCenter(roi, r, c)
                rawSides[r][c] = detectPieceSide(bitmap, cx, cy, cellR)
            }
        }

        // 判断下方是红方还是黑方（比较第 9 行底线红子数与黑子数）
        var bottomRed = 0
        var bottomBlack = 0
        for (c in 0 until 9) {
            when (rawSides[9][c]) {
                Side.RED -> bottomRed++
                Side.BLACK -> bottomBlack++
                null -> Unit
            }
        }
        val blackAtBottom = bottomBlack > bottomRed
        val initBoard = BoardState.fromFen(BoardState.INITIAL_FEN, blackAtBottom) ?: return false

        val buckets = mutableMapOf<Piece, MutableList<FloatArray>>()
        for (r in 0 until 10) {
            for (c in 0 until 9) {
                val stdR = if (blackAtBottom) 9 - r else r
                val stdC = if (blackAtBottom) 8 - c else c
                val expected = initBoard.get(stdR, stdC) ?: continue
                val (cx, cy, cellR) = intersectionCenter(roi, r, c)
                val patch = extractNormalizedPatch(bitmap, cx, cy, (cellR * 0.72f).toInt())
                buckets.getOrPut(expected) { mutableListOf() }.add(patch)
            }
        }

        if (buckets.size < 14) return false

        templates.clear()
        for ((piece, patches) in buckets) {
            val avg = FloatArray(templateSize * templateSize)
            for (p in patches) {
                for (i in avg.indices) avg[i] += p[i]
            }
            for (i in avg.indices) avg[i] /= patches.size
            templates[piece] = normalizeZeroMeanUnitNorm(avg)
        }
        return true
    }

    /**
     * 识别当前屏幕截图中的棋盘局面。
     */
    fun recognize(bitmap: Bitmap, previousBoard: BoardState?): RecognitionResult? {
        val roi = detectBoardRect(bitmap) ?: return null
        val detectedSides = Array(10) { arrayOfNulls<Side>(9) }

        for (r in 0 until 10) {
            for (c in 0 until 9) {
                val (cx, cy, cellR) = intersectionCenter(roi, r, c)
                detectedSides[r][c] = detectPieceSide(bitmap, cx, cy, cellR)
            }
        }

        // 判断视角：优先沿用上一局视角，否则根据上下半区阵营分布判断
        val blackAtBottom = previousBoard?.blackAtBottom ?: inferBlackAtBottom(detectedSides)

        // 若尚未校准模板且当前恰好像开局（约 32 枚子），自动完成一次开局校准
        if (!hasTemplates()) {
            val totalPieces = detectedSides.sumOf { row -> row.count { it != null } }
            if (totalPieces in 30..32) {
                calibrateFromOpeningFrame(bitmap)
            }
        }

        val grid = Array(10) { arrayOfNulls<Piece>(9) }
        var totalConf = 0f
        var pieceCount = 0

        for (screenR in 0 until 10) {
            for (screenC in 0 until 9) {
                val side = detectedSides[screenR][screenC] ?: continue
                val stdR = if (blackAtBottom) 9 - screenR else screenR
                val stdC = if (blackAtBottom) 8 - screenC else screenC

                val (cx, cy, cellR) = intersectionCenter(roi, screenR, screenC)
                val (piece, conf) = if (hasTemplates()) {
                    val patch = extractNormalizedPatch(bitmap, cx, cy, (cellR * 0.72f).toInt())
                    matchTemplate(patch, side, stdR, stdC)
                } else {
                    // 未校准时的保底占位，提示用户先在开局盘面校准
                    fallbackPiece(side, stdR, stdC) to 0.3f
                }

                grid[stdR][stdC] = piece
                totalConf += conf
                pieceCount++
            }
        }

        val nextSide = inferSideToMove(previousBoard, grid)
        val board = BoardState(grid, nextSide, blackAtBottom)
        val avgConf = if (pieceCount > 0) totalConf / pieceCount else 0f
        return RecognitionResult(board, avgConf, hasTemplates())
    }

    private fun inferBlackAtBottom(sides: Array<Array<Side?>>): Boolean {
        var bottomRed = 0
        var bottomBlack = 0
        for (r in 6..9) {
            for (c in 0 until 9) {
                when (sides[r][c]) {
                    Side.RED -> bottomRed++
                    Side.BLACK -> bottomBlack++
                    null -> Unit
                }
            }
        }
        return bottomBlack > bottomRed
    }

    private fun inferSideToMove(previous: BoardState?, currentGrid: Array<Array<Piece?>>): Side {
        if (previous == null) return Side.RED
        var movedSide: Side? = null
        for (r in 0 until 10) {
            for (c in 0 until 9) {
                val prev = previous.get(r, c)
                val curr = currentGrid[r][c]
                if (prev != curr && curr != null) {
                    movedSide = curr.side
                }
            }
        }
        return movedSide?.opposite() ?: previous.sideToMove
    }

    private fun matchTemplate(patch: FloatArray, side: Side, stdR: Int, stdC: Int): Pair<Piece, Float> {
        val candidates = Piece.entries.filter { it.side == side && isSquareLegalForPiece(it, stdR, stdC) }
        var bestPiece = candidates.first()
        var bestScore = -1f
        for (candidate in candidates) {
            val tpl = templates[candidate] ?: continue
            var dot = 0f
            for (i in patch.indices) dot += patch[i] * tpl[i]
            if (dot > bestScore) {
                bestScore = dot
                bestPiece = candidate
            }
        }
        return bestPiece to bestScore.coerceIn(0f, 1f)
    }

    private fun isSquareLegalForPiece(piece: Piece, r: Int, c: Int): Boolean {
        return when (piece) {
            Piece.RED_KING -> r in 7..9 && c in 3..5
            Piece.BLACK_KING -> r in 0..2 && c in 3..5
            Piece.RED_ADVISOR -> (r == 9 && (c == 3 || c == 5)) || (r == 8 && c == 4) || (r == 7 && (c == 3 || c == 5))
            Piece.BLACK_ADVISOR -> (r == 0 && (c == 3 || c == 5)) || (r == 1 && c == 4) || (r == 2 && (c == 3 || c == 5))
            Piece.RED_BISHOP -> r >= 5 && ((r == 9 || r == 5) && (c == 2 || c == 6) || (r == 7 && (c == 0 || c == 4 || c == 8)))
            Piece.BLACK_BISHOP -> r <= 4 && ((r == 0 || r == 4) && (c == 2 || c == 6) || (r == 2 && (c == 0 || c == 4 || c == 8)))
            else -> true
        }
    }

    private fun fallbackPiece(side: Side, r: Int, c: Int): Piece {
        return if (side == Side.RED) {
            if (r in 7..9 && c in 3..5) Piece.RED_KING else Piece.RED_PAWN
        } else {
            if (r in 0..2 && c in 3..5) Piece.BLACK_KING else Piece.BLACK_PAWN
        }
    }

    /**
     * 自动定位屏幕中的木质棋盘外接矩形。
     * 针对常见竖屏象棋 App（如上方占屏 60%-75% 的木色棋盘区域）做暖色调像素密度扫描。
     */
    private fun detectBoardRect(bitmap: Bitmap): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        val step = 6
        val rowWarmRatio = FloatArray(h / step)
        val hsv = FloatArray(3)

        for (yIdx in rowWarmRatio.indices) {
            val y = yIdx * step
            var warm = 0
            var total = 0
            var x = w / 12
            while (x < w * 11 / 12) {
                Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                // 木质棋盘常见色相：橙黄/浅棕 (H: 18..55, S: 0.12..0.65, V: 0.45..0.98)
                if (hsv[0] in 18f..55f && hsv[1] in 0.12f..0.68f && hsv[2] in 0.42f..0.98f) {
                    warm++
                }
                total++
                x += step
            }
            rowWarmRatio[yIdx] = if (total > 0) warm.toFloat() / total else 0f
        }

        // 查找最长的连续高暖色行段作为棋盘纵向范围
        var bestStart = -1
        var bestEnd = -1
        var curStart = -1
        for (i in rowWarmRatio.indices) {
            if (rowWarmRatio[i] > 0.48f) {
                if (curStart == -1) curStart = i
                if (i - curStart > bestEnd - bestStart) {
                    bestStart = curStart
                    bestEnd = i
                }
            } else {
                curStart = -1
            }
        }

        if (bestStart == -1 || (bestEnd - bestStart) * step < w * 0.65f) {
            // 兜底：使用默认竖屏棋盘比例
            val top = (h * 0.04f).toInt()
            val boardW = (w * 0.94f).toInt()
            val boardH = (boardW * 1.12f).toInt().coerceAtMost(h - top)
            val left = (w - boardW) / 2
            return Rect(left, top, left + boardW, top + boardH)
        }

        val topY = bestStart * step
        val bottomY = min(h - 1, bestEnd * step)
        val boardH = bottomY - topY
        val estBoardW = min(w - 8, (boardH / 1.11f).toInt())
        val leftX = max(4, (w - estBoardW) / 2)
        return Rect(leftX, topY, leftX + estBoardW, bottomY)
    }

    private data class CellCenter(val cx: Int, val cy: Int, val radius: Float)

    private fun intersectionCenter(roi: Rect, row: Int, col: Int): CellCenter {
        // 标准棋盘外边距约占 0.55 格
        val marginX = roi.width() * 0.062f
        val marginY = roi.height() * 0.056f
        val gridW = roi.width() - marginX * 2f
        val gridH = roi.height() - marginY * 2f
        val stepX = gridW / 8f
        val stepY = gridH / 9f
        val cx = (roi.left + marginX + col * stepX).toInt()
        val cy = (roi.top + marginY + row * stepY).toInt()
        return CellCenter(cx, cy, min(stepX, stepY) * 0.45f)
    }

    /**
     * 判断交叉点是否存在棋子，以及属于红方还是黑方。
     */
    private fun detectPieceSide(bitmap: Bitmap, cx: Int, cy: Int, radius: Float): Side? {
        val r = (radius * 0.65f).toInt().coerceAtLeast(6)
        val hsv = FloatArray(3)
        var redInk = 0
        var blackInk = 0
        var brightDisk = 0
        var samples = 0

        val minY = max(0, cy - r)
        val maxY = min(bitmap.height - 1, cy + r)
        val minX = max(0, cx - r)
        val maxX = min(bitmap.width - 1, cx + r)

        var y = minY
        while (y <= maxY) {
            var x = minX
            while (x <= maxX) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy <= r * r) {
                    val pixel = bitmap.getPixel(x, y)
                    Color.colorToHSV(pixel, hsv)
                    val redHue = hsv[0] < 16f || hsv[0] > 342f
                    if (redHue && hsv[1] > 0.38f && hsv[2] in 0.18f..0.80f) {
                        redInk++
                    } else if (hsv[2] < 0.32f && hsv[1] < 0.45f) {
                        blackInk++
                    } else if (hsv[2] > 0.72f) {
                        brightDisk++
                    }
                    samples++
                }
                x += 2
            }
            y += 2
        }

        if (samples == 0) return null
        val inkRatio = (redInk + blackInk).toFloat() / samples
        val diskRatio = brightDisk.toFloat() / samples
        // 棋子内部通常既有高亮木饼底色，也有明显文字墨迹
        if (inkRatio < 0.06f || diskRatio < 0.20f) return null

        return if (redInk > blackInk * 1.15f) Side.RED else Side.BLACK
    }

    private fun extractNormalizedPatch(bitmap: Bitmap, cx: Int, cy: Int, halfSize: Int): FloatArray {
        val patch = FloatArray(templateSize * templateSize)
        val safeHalf = halfSize.coerceAtLeast(6)
        for (py in 0 until templateSize) {
            val sy = (cy - safeHalf + (py.toFloat() / templateSize) * (safeHalf * 2))
                .toInt().coerceIn(0, bitmap.height - 1)
            for (px in 0 until templateSize) {
                val sx = (cx - safeHalf + (px.toFloat() / templateSize) * (safeHalf * 2))
                    .toInt().coerceIn(0, bitmap.width - 1)
                val c = bitmap.getPixel(sx, sy)
                val gray = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
                patch[py * templateSize + px] = gray
            }
        }
        return normalizeZeroMeanUnitNorm(patch)
    }

    private fun normalizeZeroMeanUnitNorm(vec: FloatArray): FloatArray {
        var mean = 0f
        for (v in vec) mean += v
        mean /= vec.size

        var sqSum = 0f
        val out = FloatArray(vec.size)
        for (i in vec.indices) {
            val d = vec[i] - mean
            out[i] = d
            sqSum += d * d
        }
        val norm = sqrt(sqSum).coerceAtLeast(1e-5f)
        for (i in out.indices) out[i] /= norm
        return out
    }
}
