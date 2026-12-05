package com.xiangqi.coach.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import com.xiangqi.coach.chess.BoardState
import com.xiangqi.coach.chess.Piece
import com.xiangqi.coach.chess.Side
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 改进版轻量级纯 Kotlin 象棋棋盘与棋子识别器：
 * 1. 纯墨迹通道提取 + 字符墨迹重心自适应居中（彻底剔除木纹底色与棋子边框干扰，免疫轻微网格偏移）；
 * 2. 严格开局校验：仅当 32 枚棋子全部位于标准开局格且无多余子时才采集模板，彻底杜绝中局误校准；
 * 3. 模板持久化到本地文件：只需在开局盘面校准一次，重启后永久生效；
 * 4. 内置宋体字形兜底模板：即使尚未开局校准，中局也能直接较准确识别；
 * 5. 全局合法子数约束匹配（每方最多 1 将/帅、2 车马炮士象、5 兵卒），杜绝「车数量超出上限」。
 */
class BoardRecognizer(private val context: Context) {

    private val templateSize = 24
    private val templates = mutableMapOf<Piece, FloatArray>()
    private val fallbackTemplates = mutableMapOf<Piece, FloatArray>()
    private val cacheFile: File get() = File(context.filesDir, "piece_templates_v2.bin")

    init {
        buildFallbackFontTemplates()
        loadTemplatesFromDisk()
    }

    data class RecognitionResult(
        val board: BoardState,
        val confidence: Float,
        val calibrated: Boolean
    )

    fun hasTemplates(): Boolean = templates.size >= 14

    /**
     * 预生成标准衬线字体兜底模板（繁体/常见象棋字体），未校准时也能直接使用。
     */
    private fun buildFallbackFontTemplates() {
        val charMap = mapOf(
            Piece.RED_KING to "帥",
            Piece.RED_ADVISOR to "仕",
            Piece.RED_BISHOP to "相",
            Piece.RED_KNIGHT to "馬",
            Piece.RED_ROOK to "車",
            Piece.RED_CANNON to "炮",
            Piece.RED_PAWN to "兵",
            Piece.BLACK_KING to "將",
            Piece.BLACK_ADVISOR to "士",
            Piece.BLACK_BISHOP to "象",
            Piece.BLACK_KNIGHT to "馬",
            Piece.BLACK_ROOK to "車",
            Piece.BLACK_CANNON to "炮",
            Piece.BLACK_PAWN to "卒"
        )
        val bmp = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 36f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.SERIF
            isFakeBoldText = true
        }
        val fm = paint.fontMetrics
        val baseY = 24f - (fm.ascent + fm.descent) / 2f

        for ((piece, ch) in charMap) {
            canvas.drawColor(Color.WHITE)
            canvas.drawText(ch, 24f, baseY, paint)
            val raw = FloatArray(48 * 48)
            for (y in 0 until 48) {
                for (x in 0 until 48) {
                    val c = bmp.getPixel(x, y)
                    raw[y * 48 + x] = 255f - Color.red(c)
                }
            }
            fallbackTemplates[piece] = cropAndNormalizeInk(raw, 48, 48)
        }
        bmp.recycle()
    }

    private fun saveTemplatesToDisk() {
        try {
            DataOutputStream(cacheFile.outputStream().buffered()).use { out ->
                out.writeInt(templates.size)
                for ((piece, vec) in templates) {
                    out.writeChar(piece.fenChar.code)
                    out.writeInt(vec.size)
                    for (v in vec) out.writeFloat(v)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun loadTemplatesFromDisk() {
        if (!cacheFile.exists()) return
        try {
            DataInputStream(cacheFile.inputStream().buffered()).use { input ->
                val count = input.readInt()
                if (count < 14 || count > 20) return
                val loaded = mutableMapOf<Piece, FloatArray>()
                repeat(count) {
                    val fenChar = input.readChar()
                    val len = input.readInt()
                    val vec = FloatArray(len) { input.readFloat() }
                    val piece = Piece.fromFenChar(fenChar)
                    if (piece != null && len == templateSize * templateSize) {
                        loaded[piece] = vec
                    }
                }
                if (loaded.size >= 14) {
                    templates.clear()
                    templates.putAll(loaded)
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 检查当前画面是否为严格的「初始开局盘面」（32 枚子全部在起始位，其余 58 格全空）。
     */
    private fun isStrictOpeningBoard(rawSides: Array<Array<Side?>>, blackAtBottom: Boolean): Boolean {
        val initBoard = BoardState.fromFen(BoardState.INITIAL_FEN, blackAtBottom) ?: return false
        var matched = 0
        var mismatched = 0
        for (screenR in 0 until 10) {
            for (screenC in 0 until 9) {
                val stdR = if (blackAtBottom) 9 - screenR else screenR
                val stdC = if (blackAtBottom) 8 - screenC else screenC
                val expectedSide = initBoard.get(stdR, stdC)?.side
                val actualSide = rawSides[screenR][screenC]
                if (expectedSide == actualSide) {
                    if (expectedSide != null) matched++
                } else {
                    mismatched++
                }
            }
        }
        return matched == 32 && mismatched == 0
    }

    /**
     * 在标准开局盘面上自动采集 14 种棋子墨迹模板并持久化。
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

        val blackAtBottom = inferBlackAtBottom(rawSides)
        // 严格校验：必须所有 32 枚子都在开局初始位置，防止中局误校准污染模板
        if (!isStrictOpeningBoard(rawSides, blackAtBottom)) return false

        val initBoard = BoardState.fromFen(BoardState.INITIAL_FEN, blackAtBottom) ?: return false
        val buckets = mutableMapOf<Piece, MutableList<FloatArray>>()

        for (screenR in 0 until 10) {
            for (screenC in 0 until 9) {
                val stdR = if (blackAtBottom) 9 - screenR else screenR
                val stdC = if (blackAtBottom) 8 - screenC else screenC
                val expected = initBoard.get(stdR, stdC) ?: continue
                val (cx, cy, cellR) = intersectionCenter(roi, screenR, screenC)
                val patch = extractInkPatch(bitmap, cx, cy, cellR, expected.side)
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
        saveTemplatesToDisk()
        return true
    }

    /**
     * 识别当前屏幕截图中的棋盘局面（带合法子数约束）。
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

        val blackAtBottom = previousBoard?.blackAtBottom ?: inferBlackAtBottom(detectedSides)

        // 仅在检测到严格 32 子初始开局时才自动采集模板
        if (!hasTemplates() && isStrictOpeningBoard(detectedSides, blackAtBottom)) {
            calibrateFromOpeningFrame(bitmap)
        }

        val activeTemplates = if (hasTemplates()) templates else fallbackTemplates

        data class DetectedCell(val stdR: Int, val stdC: Int, val side: Side, val patch: FloatArray)
        val cells = mutableListOf<DetectedCell>()

        for (screenR in 0 until 10) {
            for (screenC in 0 until 9) {
                val side = detectedSides[screenR][screenC] ?: continue
                val stdR = if (blackAtBottom) 9 - screenR else screenR
                val stdC = if (blackAtBottom) 8 - screenC else screenC
                val (cx, cy, cellR) = intersectionCenter(roi, screenR, screenC)
                val patch = extractInkPatch(bitmap, cx, cy, cellR, side)
                cells.add(DetectedCell(stdR, stdC, side, patch))
            }
        }

        if (cells.size < 2) return null

        // 全局最优分数匹配 + 合法子数上限约束
        val maxCounts = mapOf(
            Piece.RED_KING to 1, Piece.BLACK_KING to 1,
            Piece.RED_ADVISOR to 2, Piece.BLACK_ADVISOR to 2,
            Piece.RED_BISHOP to 2, Piece.BLACK_BISHOP to 2,
            Piece.RED_KNIGHT to 2, Piece.BLACK_KNIGHT to 2,
            Piece.RED_ROOK to 2, Piece.BLACK_ROOK to 2,
            Piece.RED_CANNON to 2, Piece.BLACK_CANNON to 2,
            Piece.RED_PAWN to 5, Piece.BLACK_PAWN to 5
        )

        data class CandidateEdge(val cellIdx: Int, val piece: Piece, val score: Float)
        val edges = mutableListOf<CandidateEdge>()

        for (idx in cells.indices) {
            val cell = cells[idx]
            val legalPieces = Piece.entries.filter {
                it.side == cell.side && isSquareLegalForPiece(it, cell.stdR, cell.stdC)
            }
            for (piece in legalPieces) {
                val tpl = activeTemplates[piece] ?: continue
                var dot = 0f
                for (i in cell.patch.indices) dot += cell.patch[i] * tpl[i]
                edges.add(CandidateEdge(idx, piece, dot))
            }
        }

        edges.sortByDescending { it.score }

        val grid = Array(10) { arrayOfNulls<Piece>(9) }
        val assignedCell = BooleanArray(cells.size)
        val usedCounts = mutableMapOf<Piece, Int>()
        var totalConf = 0f
        var assignedTotal = 0

        for (edge in edges) {
            if (assignedCell[edge.cellIdx]) continue
            val limit = maxCounts[edge.piece] ?: 5
            val used = usedCounts[edge.piece] ?: 0
            if (used >= limit) continue

            val cell = cells[edge.cellIdx]
            grid[cell.stdR][cell.stdC] = edge.piece
            assignedCell[edge.cellIdx] = true
            usedCounts[edge.piece] = used + 1
            totalConf += edge.score.coerceIn(0f, 1f)
            assignedTotal++
        }

        val nextSide = inferSideToMove(previousBoard, grid)
        val board = BoardState(grid, nextSide, blackAtBottom)
        val avgConf = if (assignedTotal > 0) totalConf / assignedTotal else 0f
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

    private fun isSquareLegalForPiece(piece: Piece, r: Int, c: Int): Boolean {
        return when (piece) {
            Piece.RED_KING -> r in 7..9 && c in 3..5
            Piece.BLACK_KING -> r in 0..2 && c in 3..5
            Piece.RED_ADVISOR -> (r == 9 && (c == 3 || c == 5)) || (r == 8 && c == 4) || (r == 7 && (c == 3 || c == 5))
            Piece.BLACK_ADVISOR -> (r == 0 && (c == 3 || c == 5)) || (r == 1 && c == 4) || (r == 2 && (c == 3 || c == 5))
            Piece.RED_BISHOP -> r >= 5 && ((r == 9 || r == 5) && (c == 2 || c == 6) || (r == 7 && (c == 0 || c == 4 || c == 8)))
            Piece.BLACK_BISHOP -> r <= 4 && ((r == 0 || r == 4) && (c == 2 || c == 6) || (r == 2 && (c == 0 || c == 4 || c == 8)))
            Piece.RED_PAWN -> r <= 6 && (r <= 4 || c % 2 == 0)
            Piece.BLACK_PAWN -> r >= 3 && (r >= 5 || c % 2 == 0)
            else -> true
        }
    }

    /**
     * 自动定位屏幕中的木质棋盘外接矩形。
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
                if (hsv[0] in 18f..55f && hsv[1] in 0.12f..0.68f && hsv[2] in 0.42f..0.98f) {
                    warm++
                }
                total++
                x += step
            }
            rowWarmRatio[yIdx] = if (total > 0) warm.toFloat() / total else 0f
        }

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
        if (inkRatio < 0.06f || diskRatio < 0.20f) return null

        return if (redInk > blackInk * 1.15f) Side.RED else Side.BLACK
    }

    /**
     * 提取棋子内部文字的纯墨迹图，并按墨迹外接框自适应居中缩放至 24×24，
     * 消除木纹背景、圆环边框与轻微坐标偏移的影响。
     */
    private fun extractInkPatch(bitmap: Bitmap, cx: Int, cy: Int, radius: Float, side: Side): FloatArray {
        val half = (radius * 0.58f).toInt().coerceAtLeast(8)
        val size = half * 2 + 1
        val ink = FloatArray(size * size)
        var maxVal = 1f

        for (dy in -half..half) {
            val sy = (cy + dy).coerceIn(0, bitmap.height - 1)
            for (dx in -half..half) {
                val idx = (dy + half) * size + (dx + half)
                if (dx * dx + dy * dy > half * half) {
                    ink[idx] = 0f
                    continue
                }
                val sx = (cx + dx).coerceIn(0, bitmap.width - 1)
                val c = bitmap.getPixel(sx, sy)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val v = if (side == Side.RED) {
                    // 红字墨迹在红绿通道差值上最显著，同时比亮木底暗
                    val redness = (r - g * 0.7f - b * 0.3f).coerceAtLeast(0f)
                    val darkness = (210f - g).coerceAtLeast(0f)
                    min(redness * 1.4f, darkness)
                } else {
                    val gray = 0.299f * r + 0.587f * g + 0.114f * b
                    (170f - gray).coerceAtLeast(0f)
                }
                ink[idx] = v
                if (v > maxVal) maxVal = v
            }
        }

        // 轻微去噪：低于峰值 28% 的底纹置零
        val thresh = maxVal * 0.28f
        for (i in ink.indices) {
            if (ink[i] < thresh) ink[i] = 0f
        }
        return cropAndNormalizeInk(ink, size, size)
    }

    private fun cropAndNormalizeInk(ink: FloatArray, w: Int, h: Int): FloatArray {
        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (ink[y * w + x] > 0f) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX <= minX || maxY <= minY) {
            minX = 0; maxX = w - 1; minY = 0; maxY = h - 1
        }
        val bw = (maxX - minX + 1).coerceAtLeast(1)
        val bh = (maxY - minY + 1).coerceAtLeast(1)

        val resized = FloatArray(templateSize * templateSize)
        for (py in 0 until templateSize) {
            val sy = (minY + (py + 0.5f) / templateSize * bh).toInt().coerceIn(0, h - 1)
            for (px in 0 until templateSize) {
                val sx = (minX + (px + 0.5f) / templateSize * bw).toInt().coerceIn(0, w - 1)
                resized[py * templateSize + px] = ink[sy * w + sx]
            }
        }
        return normalizeZeroMeanUnitNorm(resized)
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
