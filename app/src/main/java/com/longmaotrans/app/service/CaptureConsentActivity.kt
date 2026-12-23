package com.longmaotrans.app.service

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.longmaotrans.app.core.AppLog

/** 透明中转 Activity：申请 MediaProjection 录屏授权 → 启动悬浮服务 → 立刻结束。 */
class CaptureConsentActivity : AppCompatActivity() {
    private var launched = false

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        AppLog.i("consent result code=${result.resultCode} data=${result.data != null}")
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, FloatingService::class.java)
                .setAction(FloatingService.ACTION_START)
                .putExtra(FloatingService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(FloatingService.EXTRA_RESULT_DATA, result.data)
            try {
                ContextCompat.startForegroundService(this, svc)
            } catch (t: Throwable) {
                AppLog.e("startFloatingService failed", t)
                Toast.makeText(this, "启动悬浮服务失败：${t.message}", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "已取消录屏授权", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && !launched) {
            launched = true
            try {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                launcher.launch(mpm.createScreenCaptureIntent())
            } catch (t: Throwable) {
                AppLog.e("createScreenCaptureIntent failed", t)
                Toast.makeText(this, "无法发起录屏授权：${t.message}", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }
}
