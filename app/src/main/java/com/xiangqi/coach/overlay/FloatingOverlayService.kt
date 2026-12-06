package com.xiangqi.coach.overlay

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.xiangqi.coach.MainActivity
import com.xiangqi.coach.R
import com.xiangqi.coach.capture.ScreenCaptureManager
import com.xiangqi.coach.chess.BoardState
import com.xiangqi.coach.chess.Side
import com.xiangqi.coach.chess.XiangqiNotation
import com.xiangqi.coach.engine.EngineAnalysis
import com.xiangqi.coach.engine.PikafishEngine
import com.xiangqi.coach.vision.BoardRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 悬浮窗前台服务：管理可拖动小窗、收起/展开、截屏识别循环（带两帧防抖）与 Pikafish 实时分析展示。
 */
class FloatingOverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_DEMO_MODE = "extra_demo_mode"
        const val EXTRA_MOVE_TIME_MS = "extra_move_time_ms"
        const val EXTRA_THREADS = "extra_threads"
        const val EXTRA_AUTO_ANALYZE = "extra_auto_analyze"
        private const val CHANNEL_ID = "xiangqi_coach_overlay"
        private const val NOTIF_ID = 1001
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var windowManager: WindowManager
    private lateinit var engine: PikafishEngine
    private lateinit var recognizer: BoardRecognizer
    private var captureManager: ScreenCaptureManager? = null

    private var expandedView: View? = null
    private var collapsedView: View? = null
    private var expandedParams: WindowManager.LayoutParams? = null
    private var collapsedParams: WindowManager.LayoutParams? = null
    private var isCollapsed = false

    private var currentBoard: BoardState? = null
    private var lastBoardSignature: String? = null
    private var pendingSignature: String? = null
    private var isPaused = false
    private var isDemoMode = false
    private var moveTimeMs = 1000
    private var threads = 2
    private var autoAnalyze = true
    private var captureLoopJob: Job? = null

    // UI 引用
    private lateinit var tvScore: TextView
    private lateinit var tvBestMove: TextView
    private lateinit var tvPvLine: TextView
    private lateinit var tvAlternatives: TextView
    private lateinit var tvEngineStats: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnPause: TextView
    private lateinit var miniBoardView: MiniBoardView

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        engine = PikafishEngine(applicationContext)
        recognizer = BoardRecognizer(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        moveTimeMs = intent?.getIntExtra(EXTRA_MOVE_TIME_MS, 1000) ?: 1000
        threads = intent?.getIntExtra(EXTRA_THREADS, 2) ?: 2
        autoAnalyze = intent?.getBooleanExtra(EXTRA_AUTO_ANALYZE, true) ?: true
        isDemoMode = intent?.getBooleanExtra(EXTRA_DEMO_MODE, false) ?: false

        // 仅在真正开启录屏模式时调用 mediaProjection 前台服务，避免离线演示在 Android 14+ 触发 SecurityException
        if (!isDemoMode) {
            startForegroundSafely()
        }

        if (expandedView == null) {
            setupOverlayViews()
            observeEngineUpdates()
        }

        if (!isDemoMode) {
            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                ?: Activity.RESULT_CANCELED
            @Suppress("DEPRECATION")
            val resultData: Intent? = intent?.getParcelableExtra(EXTRA_RESULT_DATA)
            if (resultCode == Activity.RESULT_OK && resultData != null) {
                try {
                    captureManager?.stop()
                    captureManager = ScreenCaptureManager(applicationContext).also {
                        it.start(resultCode, resultData)
                    }
                    tvStatus.text = "屏幕识别已就绪，自动监测中"
                } catch (e: Exception) {
                    tvStatus.text = "录屏启动失败：${e.message}"
                }
            }
        }

        engine.start(threads = threads)

        if (isDemoMode) {
            val demoBoard = BoardState.fromFen(BoardState.DEMO_FEN, blackAtBottom = true)
            if (demoBoard != null) {
                currentBoard = demoBoard
                miniBoardView.updateBoard(demoBoard, null)
                runAnalysisOnBoard(demoBoard)
            }
        } else {
            startAutoCaptureLoop()
        }

        return START_NOT_STICKY
    }

    private fun startForegroundSafely() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupOverlayViews() {
        val inflater = LayoutInflater.from(this)
        val panel = inflater.inflate(R.layout.overlay_panel, null)
        expandedView = panel

        tvScore = panel.findViewById(R.id.tvScore)
        tvBestMove = panel.findViewById(R.id.tvBestMove)
        tvPvLine = panel.findViewById(R.id.tvPvLine)
        tvAlternatives = panel.findViewById(R.id.tvAlternatives)
        tvEngineStats = panel.findViewById(R.id.tvEngineStats)
        tvStatus = panel.findViewById(R.id.tvStatus)
        btnPause = panel.findViewById(R.id.btnPause)
        miniBoardView = panel.findViewById(R.id.miniBoardView)

        val density = resources.displayMetrics.density
        miniBoardView.layoutParams = miniBoardView.layoutParams.apply {
            width = (120 * density).toInt()
            height = (134 * density).toInt()
        }
        val pad = (8 * density).toInt()
        panel.setPadding(pad, pad, pad, pad)

        val btnCollapse = panel.findViewById<TextView>(R.id.btnCollapse)
        val btnRecognize = panel.findViewById<TextView>(R.id.btnRecognize)
        val btnClose = panel.findViewById<TextView>(R.id.btnClose)

        tvScore.isSingleLine = true
        btnCollapse.isSingleLine = true
        btnRecognize.isSingleLine = true
        btnPause.isSingleLine = true
        btnClose.isSingleLine = true

        btnCollapse.setOnClickListener { collapseOverlay() }

        btnRecognize.setOnClickListener {
            if (isDemoMode) {
                currentBoard?.let { runAnalysisOnBoard(it) }
            } else {
                triggerSingleRecognition(forceCalibrate = false)
            }
        }
        btnRecognize.setOnLongClickListener {
            if (!isDemoMode) {
                triggerSingleRecognition(forceCalibrate = true)
            }
            true
        }

        btnPause.setOnClickListener {
            isPaused = !isPaused
            if (isPaused) {
                engine.stopSearch()
                btnPause.text = "继续分析"
            } else {
                btnPause.text = "暂停分析"
                currentBoard?.let { runAnalysisOnBoard(it) }
            }
        }

        btnClose.setOnClickListener { stopSelf() }

        miniBoardView.setOnClickListener {
            val board = currentBoard ?: return@setOnClickListener
            val flippedTurn = board.copy(sideToMove = board.sideToMove.opposite())
            currentBoard = flippedTurn
            miniBoardView.updateBoard(flippedTurn, null)
            runAnalysisOnBoard(flippedTurn)
        }
        miniBoardView.setOnLongClickListener {
            val board = currentBoard ?: return@setOnLongClickListener true
            val flippedView = board.copy(blackAtBottom = !board.blackAtBottom)
            currentBoard = flippedView
            miniBoardView.updateBoard(flippedView, engine.analysis.value.bestMoveUci)
            true
        }

        val panelWidth = (resources.displayMetrics.widthPixels * 0.94f).toInt()
        expandedParams = createLayoutParams(
            width = panelWidth,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            x = 0,
            y = 8
        )
        attachDragListener(panel, expandedParams!!)
        windowManager.addView(panel, expandedParams)

        val bubble = inflater.inflate(R.layout.overlay_collapsed, null)
        collapsedView = bubble
        collapsedParams = createLayoutParams(
            width = WindowManager.LayoutParams.WRAP_CONTENT,
            gravity = Gravity.END or Gravity.CENTER_VERTICAL,
            x = 20,
            y = 0
        )
        attachDragListener(bubble, collapsedParams!!, onClick = { expandOverlay() })
    }

    private fun createLayoutParams(width: Int, gravity: Int, x: Int, y: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            this.x = x
            this.y = y
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        view: View,
        params: WindowManager.LayoutParams,
        onClick: (() -> Unit)? = null
    ) {
        var initialX = 0
        var initialY = 0
        var downX = 0f
        var downY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) moved = true
                    val xSign = if ((params.gravity and Gravity.END) == Gravity.END) -1 else 1
                    val ySign = if ((params.gravity and Gravity.BOTTOM) == Gravity.BOTTOM) -1 else 1
                    params.x = initialX + dx * xSign
                    params.y = initialY + dy * ySign
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onClick?.invoke()
                    true
                }
                else -> false
            }
        }
    }

    private fun collapseOverlay() {
        if (isCollapsed) return
        expandedView?.let { windowManager.removeView(it) }
        collapsedView?.let { windowManager.addView(it, collapsedParams) }
        isCollapsed = true
    }

    private fun expandOverlay() {
        if (!isCollapsed) return
        collapsedView?.let { windowManager.removeView(it) }
        expandedView?.let { windowManager.addView(it, expandedParams) }
        isCollapsed = false
    }

    private fun startAutoCaptureLoop() {
        captureLoopJob?.cancel()
        captureLoopJob = serviceScope.launch {
            delay(600)
            while (isActive) {
                if (!isPaused && autoAnalyze) {
                    recognizeAndAnalyzeIfChanged()
                }
                delay(650)
            }
        }
    }

    private fun triggerSingleRecognition(forceCalibrate: Boolean) {
        serviceScope.launch {
            tvStatus.text = if (forceCalibrate) "正在采集开局模板..." else "识别棋盘中..."
            val frame = withContext(Dispatchers.IO) { captureManager?.captureFrame() }
            if (frame == null) {
                tvStatus.text = "截屏失败，请重试"
                return@launch
            }
            if (forceCalibrate) {
                val ok = withContext(Dispatchers.IO) { recognizer.calibrateFromOpeningFrame(frame) }
                Toast.makeText(
                    applicationContext,
                    if (ok) "开局棋子模板校准成功并已保存！" else "请在未走子的完整 32 子开局盘面长按校准",
                    Toast.LENGTH_SHORT
                ).show()
            }
            val result = withContext(Dispatchers.IO) { recognizer.recognize(frame, currentBoard) }
            frame.recycle()
            if (result == null) {
                tvStatus.text = "未检测到棋盘"
                return@launch
            }
            pendingSignature = null
            currentBoard = result.board
            lastBoardSignature = result.board.boardSignature()
            miniBoardView.updateBoard(result.board, null)
            runAnalysisOnBoard(result.board)
        }
    }

    private suspend fun recognizeAndAnalyzeIfChanged() {
        val frame = withContext(Dispatchers.IO) { captureManager?.captureFrame() } ?: return
        val result = withContext(Dispatchers.IO) { recognizer.recognize(frame, currentBoard) }
        frame.recycle()
        if (result == null) return

        val sig = result.board.boardSignature()
        if (sig == lastBoardSignature) {
            pendingSignature = null
            return
        }
        // 连续两帧（间隔 650ms）局面完全一致才提交分析，自动跳过「对局开始」横幅和棋子滑动动画帧
        if (sig != pendingSignature) {
            pendingSignature = sig
            return
        }
        pendingSignature = null
        lastBoardSignature = sig
        currentBoard = result.board
        miniBoardView.updateBoard(result.board, null)
        runAnalysisOnBoard(result.board)
    }

    private fun runAnalysisOnBoard(board: BoardState) {
        val validationError = board.validateForPikafish()
        if (validationError != null) {
            tvStatus.text = "局面异常：$validationError"
            return
        }
        engine.analyze(board.toFen(), moveTimeMs)
    }

    private fun observeEngineUpdates() {
        serviceScope.launch {
            engine.analysis.collect { state ->
                renderAnalysis(state)
            }
        }
    }

    private fun renderAnalysis(state: EngineAnalysis) {
        val board = currentBoard
        if (state.errorMessage != null) {
            tvStatus.text = state.statusMessage
            tvPvLine.text = state.errorMessage
            return
        }

        val pv1 = state.pvLines[1]
        if (board != null && pv1 != null) {
            val (scoreText, redAdv) = XiangqiNotation.formatScore(board.sideToMove, pv1.scoreCp, pv1.mateIn)
            tvScore.text = scoreText
            tvScore.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (redAdv) R.color.accent_red else R.color.accent_green
                )
            )

            val chinesePv = XiangqiNotation.pvToChineseList(board, pv1.moves, maxCount = 3)
            tvBestMove.text = chinesePv.firstOrNull() ?: "--"
            tvPvLine.text = if (chinesePv.size > 1) {
                chinesePv.drop(1).joinToString(" → ", prefix = "→ ")
            } else {
                "→ 单步推荐"
            }

            val alts = listOfNotNull(
                state.pvLines[2]?.moves?.firstOrNull()?.let { XiangqiNotation.uciToChinese(board, it) },
                state.pvLines[3]?.moves?.firstOrNull()?.let { XiangqiNotation.uciToChinese(board, it) }
            )
            tvAlternatives.text = if (alts.isNotEmpty()) {
                "备选 · ${alts.joinToString(" ")}"
            } else {
                "备选 · --"
            }

            miniBoardView.updateBoard(board, state.bestMoveUci ?: pv1.moves.firstOrNull())
        }

        val sideText = board?.sideToMove?.displayName ?: Side.RED.displayName
        tvEngineStats.text = "AI · $sideText 深度 ${state.depth}  ${state.timeMs} ms"
        tvStatus.text = state.statusMessage
    }

    override fun onDestroy() {
        captureLoopJob?.cancel()
        serviceScope.cancel()
        captureManager?.stop()
        engine.shutdown()
        try {
            if (!isCollapsed) expandedView?.let { windowManager.removeView(it) }
            else collapsedView?.let { windowManager.removeView(it) }
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
