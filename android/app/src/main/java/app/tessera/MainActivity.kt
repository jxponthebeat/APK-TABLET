package app.tessera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {
    private lateinit var addr: EditText
    private lateinit var key: EditText
    private lateinit var button: Button
    private lateinit var status: TextView
    private val prefs by lazy { getSharedPreferences("tessera", Context.MODE_PRIVATE) }

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null) {
            val i = Intent(this, MirrorService::class.java)
                .putExtra("code", r.resultCode).putExtra("data", r.data)
                .putExtra("url", addr.text.toString().trim()).putExtra("key", key.text.toString().trim())
            startForegroundService(i)
            status.text = "Streaming. You can leave this screen."
            button.text = "Stop"
        } else status.text = "Screen capture was not allowed."
    }
    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { askCapture() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun field(hint: String, value: String): EditText = EditText(this).apply {
        setText(value); this.hint = hint; setHintTextColor(0xFF5A5C63.toInt()); setTextColor(0xFFE9E7E2.toInt())
        typeface = Typeface.MONOSPACE; textSize = 15f; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine(); background = null
        setPadding(0, dp(10), 0, dp(10))
    }

    private fun label(t: String) = TextView(this).apply {
        text = t.uppercase(); textSize = 10.5f; letterSpacing = 0.14f; setTextColor(0xFF5A5C63.toInt())
        setPadding(0, dp(22), 0, 0)
    }

    private fun rule() = android.view.View(this).apply {
        setBackgroundColor(0x22FFFFFF); layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = 0xFF0A0B0D.toInt(); window.navigationBarColor = 0xFF0A0B0D.toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0A0B0D.toInt())
            setPadding(dp(32), dp(56), dp(32), dp(32)); gravity = Gravity.CENTER_HORIZONTAL
        }
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        inner.layoutParams = LinearLayout.LayoutParams(dp(460), WRAP_CONTENT)

        inner.addView(TextView(this).apply { text = "Tessera"; textSize = 30f; setTextColor(0xFFE9E7E2.toInt()); typeface = Typeface.create("sans-serif-light", Typeface.NORMAL) })
        inner.addView(TextView(this).apply {
            text = "Send this screen and its sound to your PC."; textSize = 14f; setTextColor(0xFF8B8D94.toInt()); setPadding(0, dp(6), 0, dp(10))
        })
        addr = field("192.168.1.20:8080  or  wss://host", prefs.getString("addr", "") ?: "")
        key = field("access key", prefs.getString("key", "") ?: "")
        inner.addView(label("Relay address")); inner.addView(addr); inner.addView(rule())
        inner.addView(label("Access key")); inner.addView(key); inner.addView(rule())

        button = Button(this).apply {
            text = "Start"; isAllCaps = false; textSize = 15f; setTextColor(0xFF06130F.toInt())
            background = GradientDrawable().apply { setColor(0xFF86D6BF.toInt()); cornerRadius = dp(10).toFloat() }
            setOnClickListener {
                if (MirrorService.running) { startService(Intent(this@MainActivity, MirrorService::class.java).setAction("stop")); text = "Start"; status.text = "Stopped." }
                else begin()
            }
        }
        inner.addView(button, LinearLayout.LayoutParams(MATCH_PARENT, dp(50)).apply { topMargin = dp(32) })
        status = TextView(this).apply { textSize = 12.5f; setTextColor(0xFF8B8D94.toInt()); setPadding(0, dp(16), 0, 0)
            text = if (MirrorService.running) "Streaming." else "When asked, choose Entire screen." }
        inner.addView(status)
        if (MirrorService.running) button.text = "Stop"
        col.addView(inner)
        setContentView(ScrollView(this).apply { setBackgroundColor(0xFF0A0B0D.toInt()); addView(col) })
    }

    private fun begin() {
        if (addr.text.isBlank() || key.text.isBlank()) { status.text = "Enter the relay address and key shown on the PC."; return }
        prefs.edit().putString("addr", addr.text.toString().trim()).putString("key", key.text.toString().trim()).apply()
        val need = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        perms.launch(need.toTypedArray())
    }

    private fun askCapture() {
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val i = if (Build.VERSION.SDK_INT >= 34) mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else mgr.createScreenCaptureIntent()
        capture.launch(i)
    }
}
