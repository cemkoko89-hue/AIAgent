package com.example.aiagent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var etApiKey: EditText
    private lateinit var etModel: EditText
    private lateinit var etTask: EditText
    private lateinit var tvStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etApiKey = findViewById(R.id.etApiKey)
        etModel = findViewById(R.id.etModel)
        etTask = findViewById(R.id.etTask)
        tvStatus = findViewById(R.id.tvStatus)

        val prefs = getSharedPreferences(MyAccessibilityService.PREFS_NAME, Context.MODE_PRIVATE)
        etApiKey.setText(prefs.getString(MyAccessibilityService.KEY_API, ""))
        etModel.setText(
            prefs.getString(MyAccessibilityService.KEY_MODEL, MyAccessibilityService.DEFAULT_MODEL)
        )
        etTask.setText(prefs.getString(MyAccessibilityService.KEY_TASK, ""))

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnOverlay).setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        findViewById<Button>(R.id.btnShow).setOnClickListener {
            saveInputs()
            val apiKey = etApiKey.text.toString().trim()
            val task = etTask.text.toString().trim()
            if (apiKey.isEmpty()) {
                Toast.makeText(this, "أدخل مفتاح API أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (task.isEmpty()) {
                Toast.makeText(this, "اكتب المهمة المطلوبة أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val service = MyAccessibilityService.instance
            if (service == null) {
                Toast.makeText(
                    this,
                    "فعّل خدمة إمكانية الوصول لهذا التطبيق أولاً",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return@setOnClickListener
            }
            service.showOverlay()
            Toast.makeText(
                this,
                "انتقل إلى الشاشة المطلوبة ثم اضغط ▶",
                Toast.LENGTH_LONG
            ).show()
            moveTaskToBack(true)
        }

        findViewById<Button>(R.id.btnHide).setOnClickListener {
            MyAccessibilityService.instance?.hideOverlay()
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    override fun onPause() {
        super.onPause()
        saveInputs()
    }

    private fun saveInputs() {
        getSharedPreferences(MyAccessibilityService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(MyAccessibilityService.KEY_API, etApiKey.text.toString().trim())
            .putString(MyAccessibilityService.KEY_MODEL, etModel.text.toString().trim())
            .putString(MyAccessibilityService.KEY_TASK, etTask.text.toString().trim())
            .apply()
    }

    private fun updateStatus() {
        val accessibilityOn = MyAccessibilityService.instance != null
        val overlayOn = Settings.canDrawOverlays(this)
        val a = if (accessibilityOn) "✅ مفعّلة" else "❌ غير مفعّلة"
        val o = if (overlayOn) "✅ ممنوحة" else "❌ غير ممنوحة"
        tvStatus.text = "خدمة إمكانية الوصول: $a\nالظهور فوق التطبيقات: $o"
    }
}
