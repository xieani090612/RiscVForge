package dev.riscvforge.app.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/** 独立的全屏日志页（后续可扩展为多会话查看）。 */
class LogViewActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 第一版复用主界面日志区，这里留占位
        finish()
    }
}
