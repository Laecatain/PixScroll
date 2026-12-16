package com.example.reader.data.classification

import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ClassificationSelfCheckActivity : ComponentActivity() {
    private companion object {
        // Covers multiple instances and configuration changes, including pending cleanup.
        val running = AtomicBoolean()
    }

    private var cancellation: AtomicBoolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val start = Button(this).apply { text = "开始分类自检（仅合成数据）" }
        val cancel = Button(this).apply {
            text = "取消"
            isEnabled = false
        }
        val result = TextView(this).apply { text = "未运行" }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(start)
            addView(cancel)
            addView(result)
        }
        setContentView(ScrollView(this).apply { addView(panel) })

        cancel.setOnClickListener {
            cancellation?.set(true)
            cancel.isEnabled = false
            result.text = "正在取消，等待清理"
        }
        start.setOnClickListener {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@setOnClickListener
            if (!running.compareAndSet(false, true)) {
                result.text = "已有自检运行中，请稍后重试"
                return@setOnClickListener
            }
            val stop = AtomicBoolean()
            cancellation = stop
            start.isEnabled = false
            cancel.isEnabled = true
            result.text = "正在自检"
            lifecycleScope.launch {
                try {
                    result.text = withContext(Dispatchers.IO) {
                        ClassificationSelfCheck(stop).run(applicationContext)
                    }
                } finally {
                    cancellation = null
                    running.set(false)
                    cancel.isEnabled = false
                    start.isEnabled = true
                }
            }
        }
    }

    override fun onStop() {
        cancellation?.set(true)
        super.onStop()
    }
}
