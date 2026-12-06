package com.xiangqi.coach.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Base64
import com.xiangqi.coach.chess.BoardState
import com.xiangqi.coach.chess.Piece
import com.xiangqi.coach.chess.Side
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 旗舰优化版纯 Kotlin 象棋棋盘与棋子识别器：
 * 1. 内置天天象棋木质棋盘 14 种棋子预训练模板（开箱即用，中局/残局任意时刻打开小窗都能直接精准识别，无需必须从开局启动）；
 * 2. 采用双线性插值缩放 (Bitmap.createScaledBitmap filter=true) 消除细笔画锯齿与漏采样；
 * 3. ±3px 平移不变匹配 + 帧间时序稳定加权（未移动棋子保持身份稳定，杜绝中后期突然跳变）；
 * 4. 亮木色棋盘定位 + 绝对暗度阈值 (gray < 140) 彻底过滤白色发光走子起点圆点。
 */
class BoardRecognizer(private val context: Context) {

    private val templateSize = 24
    private val maskIndices: IntArray
    private val templates = mutableMapOf<Piece, FloatArray>()
    private val builtinTemplates = mutableMapOf<Piece, FloatArray>()
    private val cacheFile: File get() = File(context.filesDir, "piece_templates_v4.bin")

    init {
        val list = mutableListOf<Int>()
        for (y in 0 until templateSize) {
            for (x in 0 until templateSize) {
                val dx = x - 11.5f
                val dy = y - 11.5f
                if (dx * dx + dy * dy <= 10.5f * 10.5f) {
                    list.add(y * templateSize + x)
                }
            }
        }
        maskIndices = list.toIntArray()
        loadBuiltinTemplates()
        loadTemplatesFromDisk()
    }

    data class RecognitionResult(
        val board: BoardState,
        val confidence: Float,
        val calibrated: Boolean
    )

    fun hasTemplates(): Boolean = templates.size >= 14 || builtinTemplates.size >= 14

    private fun loadBuiltinTemplates() {
        val encoded = mapOf(
            Piece.RED_ADVISOR to "OyQG8+SthooTwq+ZjIyLhouIiYsd/qCQgYiNjIyMjZGLi7AcG6qPjpKmz+GhlbLe3bm9pyU5Cub3FSs+Nr6hzjJAMx3KphE/RkpNUVNPOMWlzz9LSUo5yqUJQkpKTlVYUzq+lMc/SEdKSzW4pRNBR01TU1BHEaCMvThDREVIJ6qoKUFISEQzFOGkioed0uDxCSYMpawxOQfr17GXhoGGiIuJio+gv/+ntzYls5mMiIiJh4WGhoSFiI2WAqK/Nye6pJeTkpaXo6uimJKPkJAGmME7OvfS3fYHDxUsOScOAfDi1CzL0jdAQT5BRkhLTE1PT0pGQkE9NCs7QEFIS0lKS0xQUE9NTEpKRD8+P0JERkhISkpMTU1LSEhJQEE/QERFRkdJSElLSklHRkFAQkJERkdISUlKSUdGP0FDREdHSUlJSkhFP0NFRUZGR0c=",
            Piece.RED_BISHOP to "zukePC/Qk/ea+Dg+Qz4vy4+moJaPj9EfQEZFL8mXjpGPkqSDko66EzhDLcGQuufzAAeaiYuSl5mm3TQsu4z2PDszKyqHlJCvx6eYzDEpuIzA6trIwreNsu6x4DgkIDRGG6qPl5OMi4uKjMwbGq/sREdJSEoToo6bt8rW192+NT8Sou1DR0hHSQmaoPEzPT84OAdAQBSn8ENFRERA95W8J0VBQTc1Bj8/FLD0Q0FERC7Ji57Cy8a+ws63Pj0Qr/9CRj0X0JGLj46Ig4mEgYM+PhOxB0BDMMiNjJOesbi1qJiQjj8/G8YNQUE5AeP0BBUpMSocCv/vQTklMz5ERUE3QEFEREVBPj08Pz07PD5AQEBAQENGR0VBPz0+PTw7Pj9AQEBBQ0ZHRkI+Pzo5Oz4+P0BBQ0VGREI+Ojw8Pj5AQUNFRURBOz4/P0BEQ0I=",
            Piece.RED_CANNON to "PxW3go223N0VQgC+uZiHh4mLkIeZFzswLjjckbLnBQGqtseYFvokS0wBleE3JPCe4jX8kqIOuLsYRvmWmKmci6YZPSCrhcAQsIu9MuyZh4GOovo3MdrIiqPpHbSTtCbknq/qCx86OvKe2YiVvBsjsZfiMt2V6C8yMBTgm7YaiqHzNzgMADU60437EdylkIaqBT+b3zM8PkdGSCfEi/g2NfvOzRI+QeYrPkFDREhKKcGNxgAFCh0xODo9NUBBQUJERkk0y46Lh4SNpMfd+xpAQEJCQ0VJTEHXiY2KiYaIh4eJlENEQkJERkhKRhf5CQ4A0qSNhISCQUFCQ0ZHSUVAQkJERzwe67qeQkFBQ0RFRkRDQkNERkVBNishQUJCQkRDQ0NDRUZGRURBPjs9QEBBQkJEREVGRENBOjw/QEBBQkRFRUNDOj8+P0JDQ0M=",
            Piece.RED_KING to "oY+/LQmhlpqLiIuQ5Dcap7AJL8ybp77Fzxk/HqrHMETXlgEWJDcxPUZAG6rePUbXmfvp4dLLydPpBDf+pPBESdCX+TqBhYSFiJCbwirXnPpFS8iT9zeThoaKnKCZrQAur5cHRkPKlPQ3MKDQ/RgjEa65KBqcmQ1FQ8yV9DcyuyAzLxjilb0m1Z2iEEVCzZX0NzKmzc3Ioo+It/ydoLwkRUK+lfQ3M5OPiomGhoS0rYytCz5EOKyV9Tk4l5mpvcvY5fzf4xU7RUcunpb6ODzyCB4uMjI3QDY5PUBGRiyamP86PDg9PDs7Ozo/OjtCRUVDMqScBjs8PDw7PD08Pj0/SkZDPkjTxyc5PDo5OTk6Ojo7Oz4/QDwrKTY2OTg3OTk5OTk6PT89OTg0NTY3Njc4ODk6PT49OTc2ODs5OTk5Oj0/PTk4MzY2Njg9Pj4=",
            Piece.RED_KNIGHT to "wdji7MWRn9nK/vbr3MCbipOil56Wm5mYnJ6dj5afuM3U0ruZnMD0Ikg+vpWmHU1KSUYZoqH5MT4yDeWgkZS/wcDCxs3mk5W+u7CYjIGHj4uMioqJiYlKu5WWkY2MjpCQoKelp62tpJ2OjRamlZyrx/AYMEE2QUs+HC8/MzIoC9fxGDckOV9hM9ArV0PSyAg5Uk/6GUtONtDmVljynhhVWBGltNw9O6ohUU0EoNFdUeapIWBgS82cvjH4uD1TTwXBBlxaKRdcX1pgNP4dN7zvUFJSSDxUWzcJBAQEBAMCBfzNnjNYVFNXWFpZKtSfk5OTlI6Rjo+mX1dUWlhaX1dK7amTj5GPjpKbWlhXV1lbXFtaVz8S3bmvr7PCV1ZVWFpbW1laWllWTUJFRVNSVVdZWVhaXFtdW1VTU1NUV1lYWl1fXVxYUVVXVlhcW1s=",
            Piece.RED_PAWN to "qZqGgYKDgoKWj4uMk5ignZKMjY/aqLrgDC02NxS0uO4RDz/ctRNTWVxdU/acvzpRUVVNLcGb0/v59OjRnYWf7AgZMkYK1JGJi4aBgoKCg4OIiYSJstabkYqIh4mPlaa3ureomI+Kh4iKjYmMlZ7C9xgoQE9RSjkqGva4mZCJrdwQK0BGRkZXXlxUSFhbVEMo+LkwREEpEfPV0iVgY0T6ECgqNUJJNSH91aeYlqbKL2FiQ8yfoaOu0wQy45SKjJKiwAxOXl1VDKWMiIaGjarrno6MotofTlhaW1tP+pqKhoiPsgavt+ISQFFWV1pcXVtI/6+Nj6DuLDVHUVdXV1hYWl9eX08p+PMLU1FRU1dYV1dXWlxeXltVTUxSUk9RU1RVVldYWlxbWVVUUk5RUlRVVVdYWVtbWFZST1FSU1RVVlhZWVhUUFBSUlRVV1c=",
            Piece.RED_ROOK to "nam8wqOfxOHcESsoEOmnk8Lv8+6Yr7e3qJyQi5GZmJmVkcOhobPg9/rytqn0OEEuDOjhkrX0DQHy8uWwlsfe3ubq68iYkJOfmJOIj46LkpWPl5GOjorwmpqpzf0ZJC0iy6jhIjEpJhbwux8BIz1ITFFKSDbPn+wlLjU3P0A1Ix0YD/nt3My+q46GnJmcnrbIz9KZm5eQjoeIioaIhYmKh4mDhIWDgY2HjIiXtdbe4eazmN8F89CvkYeImarM8CpOWFtYSd+iDFdaVkIZ5rsPMUhKTVBXW1tK4qQQV15XUUxIPVFVUlFRVVdaWErlrxpaX1pYVVJSVlVUVVhYWVZM6LsqYGBZV1hZV1ZVVlhXV1dUJvdEXlxXVlZWVFRUU1VXVlRVU1tXWFVSU1FRUlRVVFRTVldYVVRQTVBSVVRTVlVXV1RRTVFTUVRWV1Q=",
            Piece.BLACK_ADVISOR to "/OCzjpORu9qcjoqCi42Qjo2PjYuFiIqJiYuNj5GVmZKIiImDhIm259uBlrMJIA7uqoiTpM0AM05XOamJtkNbXlhAEdD7M0pIU1lZRsKWu1FXWlVRT1BJSUZER09WWDu3l8BRV1hQS0xOT09LREJIUFFZOq6SwFBVVE9LTE5NSUdFQ0RGTlQ3qZLBTlJXUExMTUxJSkZFS05NUxaekLEkSlRNS0pSUU5MTklHORv6sYuOkrHBz+PzDDVNRPwI/s+mkoWCiomFh4SEi42VvewZkYaEhYaIiIeIhYOEhIKGh4SNmA+OgYKEiZWhrrbBwbmvpZuPjJDDyZScvewYMTxDTE9HQTkuE/X7NCMlOU1SUE9OTVJUVFNRTkxNSkdKS0tNTU1OUlNTUU9MTUdHSUtLTEtMT09QT01LSUlJS0tKS0xNTk5NSkxMS0tMTE4=",
            Piece.BLACK_BISHOP to "jJanuZ6LkbKZ0QsxT0Lfk6QWYFuVl98bDP7UnoqOyejn6JiNjpeXkIuNjZzW8d+qgYutorfb+gXvtZe0IV5na1hDJjgYNkMm9LypqJec605scmtF0McyEN+1tc4BLiLElJ7MLlYav5Sf4aSSodclST0K1MfRoJa3zsrTASQ7ygUyKf3Jt+02Pu6bl5OqF1VWW1kjCtWmotUWNxHFpq6ZxsG+/0BeYZyZreAbJ/O3rugoFaIZNcmf1i1ZvvgkIuauodApX2gFnyVqIqSWu+tILc6djrwhV2hsQb2dLG5bApaPlN2WiZjkP1xgWzfVmMtLZVdFy4+Nq9AYTFxVK+Ckha0XZF9aWTDHNEZSWEsLzKakvv9YYmBeWFgyVVFRVlRQTk9SZltnY1xeVlNUWFlaW1tcXV5gXlpZVlZYWFhZWltdX15bVldYWVlbXWA=",
            Piece.BLACK_CANNON to "JBsGq4ufvO4ZTEwUrIWQuNTErZiXGkj8y9ajjI2OjJGMl+CSHElHRVPwlb4DJyy6wy06u5Qg/htPWQ6i1SMV6qntQz/9iaMfu7EVVAaelJqRi6wkSCMorYrIJreDtjrzmISImq4GQjbIqMyJo/css5CwKeqasfcnQE9I+ZTTjZfAKzK3nO4+3ZT1KRwcCd2auCWOrQNDQyEVPz3MlAYd4KOOh7ANQqT5Qj1DSEhJLb+PBEtFKAL4JkZE8kRFPkBFR0gqvIrSGCMpND1ARkpBRT8/P0JFSTvCg4eLiYuYsdIAKEJBPz4/QkVIRuKZpJ6ThYGGiY+fQD8/QEFGRkUrGywvGt2dhIaEQkA/P0FGRkNESkpJT0cuBdS0QT4+QERERENDSEdIR0dGRD4+QEJDQ0RERUVFRERCPkFCQkNERERERENDQEJDREREREQ=",
            Piece.BLACK_KING to "V0YtPjKv2uLhSkVRSS/ck56SiqOT7SzP2sark5So1vssQwKF80S5h4yPpvM1WFtXUTJPD4MBWBK6s+QxWVVHPzU36Y0u14EGUFBONioVANu7p5uSjYmzrpCIEivm1LmhmImGjIyMjouMipmsmYcWDIyPlaitutkDDAwK4JOd+jjRiBwov8wSPUVESFVVUkwvprQzTeKSIVU/Mw78697Q2PpHUDaruEFS2ZQjU1D2lpGNkZLLHE9NNae4Qk/Lix1VTRyrnLDTEUJOUEctnbdATMSJFFxTSy4vQE5XWVJJSB6Ws0c6sJEXUVJVUE1PUkxGPzo13I7ZN6qfKVFRTkg5GejJsrO1tZifSu/hPlFMTirtv5iOiY2NipriQjZIR05MSElAKwjx4dLMB0VGSEpLTU9OTVBPSkRERkpLTE1OTk9TUUpIS01NTU5RVVI=",
            Piece.BLACK_KNIGHT to "jY2PlJWQoJyYveQADhzolp7xDQqXw+nw7eDIppKUpJ+foNqVkoeMiIqLiZOj4gQIDAJOwZux4xk8WkvFlLAnWFBOT08Zl6UlWFg+EeKbjI2lnJugpa1c4IeUvbyxoY2DhoeGh4SGhIaJjUivi4mPi46aoqS/xsTCyMrIuKmjDpmQnsbtJD5UWDhPVkMDL1tWU00N1Ak8WDJDbnEztihhTcKx/DxnYuQcXl8/wNtmae2UF2VlGJacykdPpytdWP+O0F9f6bQ0aWxg2aLNR/2/TmFbD8AcXmdZU25xcnhgQFRQtfxiXFtbT2RrO/v48PLz+vkFAMmXY15bX19mbUXfj4mHiY2NioGOY2JfXFtibWRMBcWijo+Ni4mQZGJgYGRmX11fYzoB1r6ztVxbX19fX19hY2VkWEtJXF1fYGBhYWNlZmNhYF5fYGBiY2I=",
            Piece.BLACK_PAWN to "kML1BBIlOO2dj43kTlVSVz7LkI2/jpGMtC1RUUn7mY6Oj72Li42LkNhATwmZjZyajYnKjJPWDeDD2RTRsskJQjjxqY2No/I/U1BMPeuPzEBVVlNLGtbe9SA/RTAD48yejqfV3+f4ES43PCAH8dOxlY2Gh4mLi4uIiYuPna7OmYuFgYSKj5eajYyOmZmUj42Ki4qKi4uSsN0CJBy7lLwdJQTluZyRjJWmzAcySE9QMsKYykJYVEk2Gu22DC9ASUxLTk4hq5LNSFlTTEpJSDRKS0lISUpMThqkj8tHV1NMRkZISkxKSEdISk1QGqOOyEZWUktGRkdKSkhISUpOUBmjjchFVVFKRkZHS0hHSUpMThmijNNJU1BKRkZHRkdHSUlJKrqUC01STEpIR0ZHRkVHRTAsRk5QTEtIRUhGRkhKTU1OTk1KSEZHSExNT08=",
            Piece.BLACK_ROOK to "p52ShoSQkIuNjJm42+KrnN0PCgWb3QgYHg7trJHD6uno7NuUpq2foIiMjJiPhYeFhoM/wKC33wgbJBjEqABAQTUhCsXdhcwfJg75+u2xkbvNy9bn784hnIWNmZKcrrGqlpSfrsK8s56Jje+ZqbjhGC9FUEndpvRJVFdRNAvPSTFKTVdjZ2RZP9OV8yUpM0VWXlgnKBkC++zPxKqYioeOiouQnbrO1YuMjImJioOLhIWIio6OjYaFhYaGgoGFjqnK7P//AMKY6yQY78mul4yLsvImRl5jaWJV4JwPaWliWkYc0S5NYWBhY2VoYlThoBdsb2ZiYV9SYWFfYmNjY2FS5aonbm1mZGFhXV9fXmBgYF9X+Lo6b2tlXl5gXVlZXV5eXlpDDVhpaGFbWVpcW1xeXFxfZGZnY15aW11dXFxcXWJkZWFcXVxbWl1hY2I="
        )
        for ((piece, b64) in encoded) {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            if (bytes.size == maskIndices.size) {
                val vec = FloatArray(bytes.size) { idx -> bytes[idx].toFloat() }
                builtinTemplates[piece] = normalizeZeroMeanUnitNorm(vec)
            }
        }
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
                    if (piece != null && len == maskIndices.size) {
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
     * 可选：如果更换了其他象棋 App 皮肤，可在完整 32 子开局盘面长按「重新识别」采集新皮肤模板。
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
        if (!isStrictOpeningBoard(rawSides, blackAtBottom)) return false

        val initBoard = BoardState.fromFen(BoardState.INITIAL_FEN, blackAtBottom) ?: return false
        val buckets = mutableMapOf<Piece, MutableList<FloatArray>>()

        for (screenR in 0 until 10) {
            for (screenC in 0 until 9) {
                val stdR = if (blackAtBottom) 9 - screenR else screenR
                val stdC = if (blackAtBottom) 8 - screenC else screenC
                val expected = initBoard.get(stdR, stdC) ?: continue
                val (cx, cy, cellR) = intersectionCenter(roi, screenR, screenC)
                val feat = extractGreenCircleBilinear(bitmap, cx, cy, cellR, 0, 0)
                buckets.getOrPut(expected) { mutableListOf() }.add(feat)
            }
        }

        if (buckets.size < 14) return false

        templates.clear()
        for ((piece, feats) in buckets) {
            val avg = FloatArray(maskIndices.size)
            for (f in feats) {
                for (i in avg.indices) avg[i] += f[i]
            }
            for (i in avg.indices) avg[i] /= feats.size
            templates[piece] = normalizeZeroMeanUnitNorm(avg)
        }
        saveTemplatesToDisk()
        return true
    }

    /**
     * 识别当前屏幕截图中的棋盘局面（内置预训练模板 + 双线性插值 + ±3px 平移不变 + 帧间稳定性加权）。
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

        val blackAtBottom = inferBlackAtBottom(detectedSides, previousBoard?.blackAtBottom ?: false)

        // 若正好遇到完整 32 子开局且尚未保存自定义模板，自动采一份当前机型分辨率的精确模板
        if (templates.size < 14 && isStrictOpeningBoard(detectedSides, blackAtBottom)) {
            calibrateFromOpeningFrame(bitmap)
        }

        val activeTemplates = if (templates.size >= 14) templates else builtinTemplates

        data class DetectedCell(
            val stdR: Int,
            val stdC: Int,
            val side: Side,
            val shiftedFeatures: List<FloatArray>
        )

        val cells = mutableListOf<DetectedCell>()
        val shifts = intArrayOf(-3, 0, 3)

        for (screenR in 0 until 10) {
            for (screenC in 0 until 9) {
                val side = detectedSides[screenR][screenC] ?: continue
                val stdR = if (blackAtBottom) 9 - screenR else screenR
                val stdC = if (blackAtBottom) 8 - screenC else screenC
                val (cx, cy, cellR) = intersectionCenter(roi, screenR, screenC)
                val feats = ArrayList<FloatArray>(18)
                // 常规尺度 (0.54R)
                for (dx in shifts) {
                    for (dy in shifts) {
                        feats.add(extractGreenCircleBilinear(bitmap, cx, cy, cellR, dx, dy, 0.54f))
                    }
                }
                // 点击选中放大上浮尺度 (0.63R，向上偏移 2..8px)，彻底解决点中兵/相/马时变大误认成车
                val liftedDx = intArrayOf(-2, 0, 2)
                val liftedDy = intArrayOf(-8, -5, -2)
                for (dx in liftedDx) {
                    for (dy in liftedDy) {
                        feats.add(extractGreenCircleBilinear(bitmap, cx, cy, cellR, dx, dy, 0.63f))
                    }
                }
                cells.add(DetectedCell(stdR, stdC, side, feats))
            }
        }

        if (cells.size < 2) return null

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
            val validPrev = previousBoard?.takeIf { it.blackAtBottom == blackAtBottom && it.validateForPikafish() == null }
            val prevPiece = validPrev?.get(cell.stdR, cell.stdC)
            val legalPieces = Piece.entries.filter {
                it.side == cell.side && isSquareLegalForPiece(it, cell.stdR, cell.stdC)
            }
            for (piece in legalPieces) {
                val tpl = activeTemplates[piece] ?: continue
                var bestDot = -2f
                for (feat in cell.shiftedFeatures) {
                    var dot = 0f
                    for (i in feat.indices) dot += feat[i] * tpl[i]
                    if (dot > bestDot) bestDot = dot
                }
                // 帧间时序稳定加权：同一格同阵营且视觉匹配良好时，优先保持上一帧棋子身份，杜绝中后期跳变
                val temporalBonus = if (prevPiece == piece && bestDot > 0.62f) 0.08f else 0f
                edges.add(CandidateEdge(idx, piece, bestDot + temporalBonus))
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

        val nextSide = detectLastMovedSideByHalo(bitmap, roi, detectedSides)?.opposite() ?: inferSideToMove(previousBoard, grid)
        val board = BoardState(grid, nextSide, blackAtBottom)
        val avgConf = if (assignedTotal > 0) totalConf / assignedTotal else 0f
        return RecognitionResult(board, avgConf, hasTemplates())
    }

    /**
     * 优先根据上下九宫格（将帅与士仕永不出九宫）判断红黑朝向，残局也不会判反；
     * 仅在极端平局时才沿用上一帧方向，彻底杜绝切换 App 时第一帧把方向锁死导致全盘识别错乱。
     */
    private fun inferBlackAtBottom(sides: Array<Array<Side?>>, fallback: Boolean = false): Boolean {
        var palaceScore = 0 // > 0 表示黑在下、红在上；< 0 表示红在下、黑在上
        for (r in 0..2) {
            for (c in 3..5) {
                when (sides[r][c]) {
                    Side.RED -> palaceScore += 2
                    Side.BLACK -> palaceScore -= 2
                    null -> Unit
                }
            }
        }
        for (r in 7..9) {
            for (c in 3..5) {
                when (sides[r][c]) {
                    Side.BLACK -> palaceScore += 2
                    Side.RED -> palaceScore -= 2
                    null -> Unit
                }
            }
        }
        if (palaceScore != 0) return palaceScore > 0

        var bottomRed = 0
        var bottomBlack = 0
        for (r in 5..9) {
            for (c in 0 until 9) {
                when (sides[r][c]) {
                    Side.RED -> bottomRed++
                    Side.BLACK -> bottomBlack++
                    null -> Unit
                }
            }
        }
        return when {
            bottomBlack > bottomRed -> true
            bottomRed > bottomBlack -> false
            else -> fallback
        }
    }

    /**
     * 通过检测「最后落子棋子外圈的白色光圈」直接判断刚刚是谁走了棋（在单帧画面即可准确判断，不受帧间抖动影响）。
     */
    private fun detectLastMovedSideByHalo(
        bitmap: Bitmap,
        roi: Rect,
        detectedSides: Array<Array<Side?>>
    ): Side? {
        val w = bitmap.width
        val h = bitmap.height
        val hsv = FloatArray(3)
        var bestScore = 0f
        var secondScore = 0f
        var bestSide: Side? = null

        for (r in 0 until 10) {
            for (c in 0 until 9) {
                val side = detectedSides[r][c] ?: continue
                val (cx, cy, radius) = intersectionCenter(roi, r, c)
                val r1 = radius * 0.96f
                val r2 = radius * 1.06f
                val r3 = radius * 1.16f
                var white = 0
                var total = 0
                for (k in 0 until 36) {
                    val angle = 2.0 * PI * k / 36.0
                    val ca = cos(angle)
                    val sa = sin(angle)
                    for (rr in floatArrayOf(r1, r2, r3)) {
                        val x = (cx + rr * ca).toInt()
                        val y = (cy + rr * sa).toInt()
                        if (x in 0 until w && y in 0 until h) {
                            Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                            if (hsv[1] < 0.22f && hsv[2] > 0.72f) white++
                            total++
                        }
                    }
                }
                val score = if (total > 0) white.toFloat() / total else 0f
                if (score > bestScore) {
                    secondScore = bestScore
                    bestScore = score
                    bestSide = side
                } else if (score > secondScore) {
                    secondScore = score
                }
            }
        }
        return if (bestScore >= 0.03f && bestScore >= secondScore * 1.8f) bestSide else null
    }

    /**
     * 兜底走棋方推断：只有检测到「真实走子」（某格变空且同阵营有子落到新格）才切换走棋方，
     * 单个棋子原地识别抖动不会再误切走棋方。
     */
    private fun inferSideToMove(previous: BoardState?, currentGrid: Array<Array<Piece?>>): Side {
        if (previous == null) return Side.RED
        val disappearedSides = mutableSetOf<Side>()
        val appearedSides = mutableSetOf<Side>()
        for (r in 0 until 10) {
            for (c in 0 until 9) {
                val prev = previous.get(r, c)
                val curr = currentGrid[r][c]
                if (prev != null && curr == null) {
                    disappearedSides.add(prev.side)
                } else if (curr != null && (prev == null || prev.side != curr.side)) {
                    appearedSides.add(curr.side)
                }
            }
        }
        val movedSides = disappearedSides.intersect(appearedSides)
        return if (movedSides.size == 1) {
            movedSides.first().opposite()
        } else {
            previous.sideToMove
        }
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

    private fun detectBoardRect(bitmap: Bitmap): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        val step = 4
        val rows = h / step
        val rowWarmRatio = FloatArray(rows)
        val hsv = FloatArray(3)

        for (yIdx in 0 until rows) {
            val y = yIdx * step
            var warm = 0
            var total = 0
            var x = w / 12
            while (x < w * 11 / 12) {
                Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                if (hsv[0] in 15f..55f && hsv[1] in 0.12f..0.65f && hsv[2] in 0.60f..0.99f) {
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
        for (i in 0 until rows) {
            if (rowWarmRatio[i] > 0.45f) {
                if (curStart == -1) curStart = i
                if (i - curStart > bestEnd - bestStart) {
                    bestStart = curStart
                    bestEnd = i
                }
            } else {
                curStart = -1
            }
        }

        if (bestStart == -1 || (bestEnd - bestStart) * step < w * 0.55f) {
            return null
        }

        var topIdx = bestStart
        while (topIdx > 0 && rowWarmRatio[topIdx - 1] > 0.30f) {
            topIdx--
        }
        val topY = topIdx * step

        val sampleTop = bestStart * step
        val sampleBottom = min(h - 1, bestEnd * step)
        var leftX = -1
        var rightX = -1
        for (x in 0 until w step 2) {
            var warm = 0
            var total = 0
            var y = sampleTop
            while (y < sampleBottom) {
                Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                if (hsv[0] in 15f..55f && hsv[1] in 0.12f..0.65f && hsv[2] in 0.60f..0.99f) {
                    warm++
                }
                total++
                y += 8
            }
            if (total > 0 && warm.toFloat() / total > 0.45f) {
                if (leftX == -1) leftX = x
                rightX = x
            }
        }

        if (leftX == -1 || rightX - leftX < w * 0.60f) {
            leftX = (w * 0.01f).toInt()
            rightX = w - leftX
        }

        val boardW = rightX - leftX
        val bottomY = min(h - 1, topY + (boardW * 1.108f).toInt())
        return Rect(leftX, topY, rightX, bottomY)
    }

    private data class CellCenter(val cx: Int, val cy: Int, val radius: Float)

    private fun intersectionCenter(roi: Rect, row: Int, col: Int): CellCenter {
        val marginX = roi.width() * 0.064f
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
        // 1. 优先过滤「白色发光走子起点圆点」：白光点中心存在大面积高亮度低饱和纯白像素，真实棋子中心永远为 0%
        val rCore = (radius * 0.26f).toInt().coerceAtLeast(5)
        val hsvCore = FloatArray(3)
        var corePureWhite = 0
        var coreTotal = 0
        var cy0 = max(0, cy - rCore)
        val cy1 = min(bitmap.height - 1, cy + rCore)
        val cx0 = max(0, cx - rCore)
        val cx1 = min(bitmap.width - 1, cx + rCore)
        while (cy0 <= cy1) {
            var x = cx0
            while (x <= cx1) {
                Color.colorToHSV(bitmap.getPixel(x, cy0), hsvCore)
                if (hsvCore[2] > 0.92f && hsvCore[1] < 0.12f) corePureWhite++
                coreTotal++
                x += 2
            }
            cy0 += 2
        }
        if (coreTotal > 0 && corePureWhite.toFloat() / coreTotal > 0.12f) return null

        val r = (radius * 0.62f).toInt().coerceAtLeast(6)
        val minY = max(0, cy - r)
        val maxY = min(bitmap.height - 1, cy + r)
        val minX = max(0, cx - r)
        val maxX = min(bitmap.width - 1, cx + r)

        val grays = ArrayList<Float>(128)
        val reds = ArrayList<Int>(128)
        val greens = ArrayList<Int>(128)
        val blues = ArrayList<Int>(128)

        var sum = 0f
        var y = minY
        while (y <= maxY) {
            var x = minX
            while (x <= maxX) {
                val c = bitmap.getPixel(x, y)
                val rv = Color.red(c)
                val gv = Color.green(c)
                val bv = Color.blue(c)
                val gray = 0.299f * rv + 0.587f * gv + 0.114f * bv
                grays.add(gray)
                reds.add(rv)
                greens.add(gv)
                blues.add(bv)
                sum += gray
                x += 2
            }
            y += 2
        }

        val n = grays.size
        if (n < 10) return null

        val mean = sum / n
        var varSum = 0f
        for (g in grays) {
            val d = g - mean
            varSum += d * d
        }
        val std = sqrt(varSum / n)
        if (std < 22f) return null

        val sorted = grays.sorted()
        val p90 = sorted[(n * 0.90f).toInt().coerceIn(0, n - 1)]

        var inkCount = 0
        var sumRB = 0f
        var sumRG = 0f
        for (i in 0 until n) {
            if (p90 - grays[i] > 55f && grays[i] < 140f) {
                inkCount++
                sumRB += (reds[i] - blues[i])
                sumRG += (reds[i] - greens[i])
            }
        }

        if (inkCount.toFloat() / n < 0.10f) return null

        val avgRB = sumRB / inkCount
        val avgRG = sumRG / inkCount
        return if (avgRB > 55f && avgRG > 35f) Side.RED else Side.BLACK
    }

    /**
     * 使用双线性插值缩放提取 24×24 绿通道内圆特征，避免细笔画采样跳变。
     */
    private fun extractGreenCircleBilinear(
        bitmap: Bitmap,
        cx: Int,
        cy: Int,
        radius: Float,
        dx: Int,
        dy: Int,
        scaleRatio: Float = 0.54f
    ): FloatArray {
        val half = (radius * scaleRatio).toInt().coerceAtLeast(8)
        val cx2 = cx + dx
        val cy2 = cy + dy
        val x0 = max(0, cx2 - half)
        val y0 = max(0, cy2 - half)
        val x1 = min(bitmap.width, cx2 + half + 1)
        val y1 = min(bitmap.height, cy2 + half + 1)
        val cropW = (x1 - x0).coerceAtLeast(1)
        val cropH = (y1 - y0).coerceAtLeast(1)

        val crop = Bitmap.createBitmap(bitmap, x0, y0, cropW, cropH)
        val scaled = Bitmap.createScaledBitmap(crop, templateSize, templateSize, true)
        val pixels = IntArray(templateSize * templateSize)
        scaled.getPixels(pixels, 0, templateSize, 0, 0, templateSize, templateSize)
        if (scaled != crop) scaled.recycle()
        crop.recycle()

        val masked = FloatArray(maskIndices.size)
        for (i in maskIndices.indices) {
            masked[i] = Color.green(pixels[maskIndices[i]]).toFloat()
        }
        return normalizeZeroMeanUnitNorm(masked)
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
