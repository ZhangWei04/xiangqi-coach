package com.xiangqi.coach

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.xiangqi.coach.databinding.ActivityMainBinding
import com.xiangqi.coach.engine.PikafishEngine
import com.xiangqi.coach.overlay.FloatingOverlayService

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var moveTimeMs: Int = 1000
    private var threads: Int = 2

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            launchOverlayService(
                demoMode = false,
                resultCode = result.resultCode,
                resultData = result.data
            )
        } else {
            Toast.makeText(this, "未授予屏幕捕获权限，无法自动识别棋盘", Toast.LENGTH_SHORT).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 用户拒绝也不阻塞核心功能，仅前台通知可能不显示 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setupControls()
        refreshEngineCheck()
    }

    override fun onResume() {
        super.onResume()
        refreshEngineCheck()
        binding.btnGrantOverlay.text = if (Settings.canDrawOverlays(this)) {
            "悬浮窗权限已授予 ✓"
        } else {
            "授权悬浮窗权限"
        }
    }

    private fun refreshEngineCheck() {
        val (ok, msg) = PikafishEngine(this).checkBinaryReady()
        binding.tvEngineCheck.text = msg
        binding.tvEngineCheck.setTextColor(
            ContextCompat.getColor(this, if (ok) R.color.accent_green else R.color.accent_red)
        )
    }

    private fun setupControls() {
        binding.seekMoveTime.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                moveTimeMs = 500 + progress
                binding.tvMoveTimeLabel.text = "单步思考时间：$moveTimeMs ms"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekThreads.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                threads = 1 + progress
                binding.tvThreadsLabel.text = "引擎线程数：$threads"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnGrantOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } else {
                Toast.makeText(this, "悬浮窗权限已就绪", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnStartOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        }

        binding.btnDemoOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            launchOverlayService(demoMode = true, resultCode = Activity.RESULT_CANCELED, resultData = null)
        }
    }

    private fun launchOverlayService(demoMode: Boolean, resultCode: Int, resultData: Intent?) {
        val serviceIntent = Intent(this, FloatingOverlayService::class.java).apply {
            putExtra(FloatingOverlayService.EXTRA_DEMO_MODE, demoMode)
            putExtra(FloatingOverlayService.EXTRA_RESULT_CODE, resultCode)
            putExtra(FloatingOverlayService.EXTRA_RESULT_DATA, resultData)
            putExtra(FloatingOverlayService.EXTRA_MOVE_TIME_MS, moveTimeMs)
            putExtra(FloatingOverlayService.EXTRA_THREADS, threads)
            putExtra(FloatingOverlayService.EXTRA_AUTO_ANALYZE, binding.cbAutoAnalyze.isChecked)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        moveTaskToBack(true)
    }
}
