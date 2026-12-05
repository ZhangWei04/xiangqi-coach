package com.xiangqi.coach.engine

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

data class PvLine(
    val multiPv: Int,
    val scoreCp: Int? = null,
    val mateIn: Int? = null,
    val moves: List<String> = emptyList()
)

data class EngineAnalysis(
    val depth: Int = 0,
    val timeMs: Long = 0L,
    val bestMoveUci: String? = null,
    val pvLines: Map<Int, PvLine> = emptyMap(),
    val isSearching: Boolean = false,
    val statusMessage: String = "未启动",
    val errorMessage: String? = null
)

/**
 * Pikafish UCI 引擎进程管理器。
 *
 * 将官方 Android arm64-v8a 可执行文件重命名为 libpikafish.so 放于 jniLibs/arm64-v8a/，
 * 并将 pikafish.nnue 放于 assets/，即可在免 Root 的常规 Android 手机上直接启动。
 */
class PikafishEngine(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var readerJob: Job? = null

    private val _analysis = MutableStateFlow(EngineAnalysis())
    val analysis: StateFlow<EngineAnalysis> = _analysis.asStateFlow()

    private var currentPvMap = mutableMapOf<Int, PvLine>()
    private var configuredThreads: Int = 2
    private var configuredHashMb: Int = 64

    fun checkBinaryReady(): Pair<Boolean, String> {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libpikafish.so")
        val hasBin = bin.exists() && bin.canExecute()
        val hasNnue = try {
            context.assets.list("")?.contains("pikafish.nnue") == true
        } catch (_: Exception) {
            false
        }
        return when {
            hasBin && hasNnue -> true to "就绪：已检测到 libpikafish.so 与 pikafish.nnue"
            !hasBin && !hasNnue -> false to "缺少 libpikafish.so（jniLibs/arm64-v8a）和 pikafish.nnue（assets）"
            !hasBin -> false to "缺少 libpikafish.so（请放于 app/src/main/jniLibs/arm64-v8a/）"
            else -> false to "缺少 pikafish.nnue（请放于 app/src/main/assets/）"
        }
    }

    @Synchronized
    fun start(threads: Int = 2, hashMb: Int = 64): Boolean {
        configuredThreads = threads.coerceIn(1, 4)
        configuredHashMb = hashMb.coerceIn(16, 256)

        if (process?.isAlive == true) return true

        val binary = File(context.applicationInfo.nativeLibraryDir, "libpikafish.so")
        if (!binary.exists()) {
            _analysis.value = EngineAnalysis(
                statusMessage = "未找到皮卡鱼引擎",
                errorMessage = "请先将 Pikafish Android ARM64 可执行文件重命名为 libpikafish.so 并重新编译"
            )
            return false
        }

        val nnueFile = ensureNnueExtracted() ?: run {
            _analysis.value = EngineAnalysis(
                statusMessage = "未找到 NNUE 权重",
                errorMessage = "请先将 pikafish.nnue 放入 app/src/main/assets/"
            )
            return false
        }

        return try {
            val pb = ProcessBuilder(binary.absolutePath)
            pb.directory(context.filesDir)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            process = proc
            writer = BufferedWriter(OutputStreamWriter(proc.outputStream))

            readerJob?.cancel()
            readerJob = scope.launch {
                val reader = BufferedReader(InputStreamReader(proc.inputStream))
                while (isActive) {
                    val line = reader.readLine() ?: break
                    parseUciLine(line)
                }
            }

            sendCommand("uci")
            sendCommand("setoption name EvalFile value ${nnueFile.absolutePath}")
            sendCommand("setoption name Threads value $configuredThreads")
            sendCommand("setoption name Hash value $configuredHashMb")
            sendCommand("setoption name MultiPV value 3")
            sendCommand("isready")

            _analysis.value = EngineAnalysis(statusMessage = "引擎已就绪")
            true
        } catch (e: Exception) {
            _analysis.value = EngineAnalysis(
                statusMessage = "引擎启动失败",
                errorMessage = e.message ?: "未知错误"
            )
            false
        }
    }

    private fun ensureNnueExtracted(): File? {
        val target = File(context.filesDir, "pikafish.nnue")
        if (target.exists() && target.length() > 1024 * 1024) return target
        return try {
            context.assets.open("pikafish.nnue").use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            target
        } catch (_: Exception) {
            null
        }
    }

    fun analyze(fen: String, moveTimeMs: Int = 1000) {
        if (process?.isAlive != true) {
            if (!start(configuredThreads, configuredHashMb)) return
        }
        currentPvMap.clear()
        _analysis.value = _analysis.value.copy(
            depth = 0,
            timeMs = 0L,
            bestMoveUci = null,
            pvLines = emptyMap(),
            isSearching = true,
            statusMessage = "正在分析...",
            errorMessage = null
        )
        sendCommand("stop")
        sendCommand("position fen $fen")
        sendCommand("go movetime ${moveTimeMs.coerceIn(200, 10000)}")
    }

    fun stopSearch() {
        sendCommand("stop")
        _analysis.value = _analysis.value.copy(
            isSearching = false,
            statusMessage = "已暂停分析"
        )
    }

    @Synchronized
    fun shutdown() {
        try {
            sendCommand("quit")
        } catch (_: Exception) {
        }
        readerJob?.cancel()
        process?.destroy()
        process = null
        writer = null
    }

    @Synchronized
    private fun sendCommand(cmd: String) {
        try {
            writer?.apply {
                write(cmd)
                newLine()
                flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun parseUciLine(line: String) {
        when {
            line.startsWith("info string CRITICAL ERROR") -> {
                _analysis.value = _analysis.value.copy(
                    isSearching = false,
                    statusMessage = "局面校验失败",
                    errorMessage = line
                )
            }

            line.startsWith("info ") && line.contains(" pv ") -> {
                val tokens = line.split(Regex("\\s+"))
                var depth = _analysis.value.depth
                var timeMs = _analysis.value.timeMs
                var multiPv = 1
                var scoreCp: Int? = null
                var mateIn: Int? = null
                var pvIndex = -1

                var i = 1
                while (i < tokens.size) {
                    when (tokens[i]) {
                        "depth" -> depth = tokens.getOrNull(i + 1)?.toIntOrNull() ?: depth
                        "time" -> timeMs = tokens.getOrNull(i + 1)?.toLongOrNull() ?: timeMs
                        "multipv" -> multiPv = tokens.getOrNull(i + 1)?.toIntOrNull() ?: 1
                        "score" -> {
                            val kind = tokens.getOrNull(i + 1)
                            val value = tokens.getOrNull(i + 2)?.toIntOrNull()
                            if (kind == "cp") scoreCp = value
                            else if (kind == "mate") mateIn = value
                        }
                        "pv" -> {
                            pvIndex = i + 1
                            break
                        }
                    }
                    i++
                }

                if (pvIndex > 0 && pvIndex < tokens.size) {
                    val moves = tokens.subList(pvIndex, tokens.size)
                    currentPvMap[multiPv] = PvLine(
                        multiPv = multiPv,
                        scoreCp = scoreCp,
                        mateIn = mateIn,
                        moves = moves
                    )
                    val primaryMove = currentPvMap[1]?.moves?.firstOrNull()
                    _analysis.value = _analysis.value.copy(
                        depth = depth,
                        timeMs = timeMs,
                        bestMoveUci = primaryMove ?: _analysis.value.bestMoveUci,
                        pvLines = currentPvMap.toMap(),
                        isSearching = true,
                        statusMessage = "分析中..."
                    )
                }
            }

            line.startsWith("bestmove ") -> {
                val best = line.split(Regex("\\s+")).getOrNull(1)
                _analysis.value = _analysis.value.copy(
                    bestMoveUci = if (best == "(none)") null else best,
                    isSearching = false,
                    statusMessage = "分析完成"
                )
            }
        }
    }
}
