package dev.kurucan.vision

import android.Manifest
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import rikka.shizuku.Shizuku

/** Regular app screen: setup status, selection method and entry into VR. */
class StartActivity : ComponentActivity() {
    private lateinit var prefs: Prefs
    private lateinit var list: LinearLayout

    private var pendingStereo = true
    private val roomPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            prefs.room = false
            Toast.makeText(this, "The room can't be scanned without camera permission", Toast.LENGTH_SHORT).show()
        }
        launch(pendingStereo)
    }

    private val binderReady = Shizuku.OnBinderReceivedListener { runOnUiThread(::render) }
    private val binderDead = Shizuku.OnBinderDeadListener { runOnUiThread(::render) }
    private val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread(::render) }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        prefs.hands = granted
        if (!granted) Toast.makeText(this, "Hand tracking doesn't work without camera permission", Toast.LENGTH_SHORT).show()
        render()
    }
    private val flashlightPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        prefs.flashlight = granted
        if (!granted) Toast.makeText(this, "Flashlight needs camera permission", Toast.LENGTH_SHORT).show()
        render()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        prefs = Prefs(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(ScrollView(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF26324A.toInt(), 0xFF54506B.toInt(), 0xFF8C6A6C.toInt()))
            isFillViewport = true
            addView(list, MATCH_PARENT, WRAP_CONTENT)
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                list.setPadding(dp(20), bars.top + dp(28), dp(20), bars.bottom + dp(20))
                insets
            }
        })
        Shizuku.addBinderReceivedListenerSticky(binderReady)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permission)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReady)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permission)
        super.onDestroy()
    }

    private fun render() {
        list.removeAllViews()
        list.addView(label("Vision", 38f, 700))
        list.addView(label("Put your phone in a headset and your apps open all around you.", 16f, 400, 0.75f).apply { setPadding(0, dp(6), 0, dp(24)) })

        card {
            val state = ShellClient.state(this@StartActivity)
            addView(label("App windows", 18f, 650))
            val (message, action) = when (state) {
                ShellClient.State.NOT_INSTALLED -> "Opening apps inside VR requires the free Shizuku app. No root needed." to "Install Shizuku"
                ShellClient.State.NOT_RUNNING -> "Shizuku is installed but not running. Open it and complete “Start via Wireless debugging”. You need to repeat this after every reboot." to "Open Shizuku"
                ShellClient.State.NO_PERMISSION -> "Shizuku is running. Last step: grant this app permission." to "Grant permission"
                ShellClient.State.READY -> "Ready. Your apps will open as windows inside VR." to null
            }
            addView(label(message, 15f, 400, 0.8f).apply { setPadding(0, dp(6), 0, 0) })
            if (action != null) addView(button(action, false) { resolve(state) }, params(top = 14))
        }

        card {
            addView(label("How do you want to select?", 18f, 650))
            addView(label("The volume-up key, a Bluetooth controller, a mouse and the headset button always work.", 15f, 400, 0.8f).apply { setPadding(0, dp(6), 0, dp(6)) })
            addView(toggle("Gaze to select", prefs.dwell) { prefs.dwell = it })
            addView(toggle("Hand tracking (keep the rear camera uncovered)", prefs.hands) {
                if (it && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                    cameraPermission.launch(Manifest.permission.CAMERA)
                else prefs.hands = it
            })
        }

        card {
            addView(label("Room", 18f, 650))
            addView(label("The room is scanned on entry so you can pin windows to walls or push them far away. Camera images never leave the phone.", 15f, 400, 0.8f).apply { setPadding(0, dp(6), 0, dp(6)) })
            addView(toggle("Scan the room on entry", prefs.room) { prefs.room = it })
        }

        card {
            addView(label("Flashlight", 18f, 650))
            addView(label("Turn on the rear LED for the duration of the VR session.", 15f, 400, 0.8f).apply {
                setPadding(0, dp(6), 0, dp(6))
            })
            addView(toggle("Flashlight during VR session", prefs.flashlight) { enabled ->
                if (enabled && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                    flashlightPermission.launch(Manifest.permission.CAMERA)
                else prefs.flashlight = enabled
            })
            val strengthLabel = label("Brightness: ${prefs.flashlightStrengthPercent}%", 14f, 500, 0.85f).apply {
                setPadding(0, dp(8), 0, 0)
            }
            addView(strengthLabel)
            addView(SeekBar(this@StartActivity).apply {
                max = 100
                progress = prefs.flashlightStrengthPercent
                contentDescription = "Flashlight brightness"
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val value = progress.coerceAtLeast(1)
                        prefs.flashlightStrengthPercent = value
                        strengthLabel.text = "Brightness: $value%"
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            })
            addView(label("Brightness control depends on hardware support; unsupported devices keep their default level.", 12f, 400, 0.7f))
        }

        card {
            addView(label("Camera flash diagnostics", 18f, 650))
            addView(label("Reads camera hardware capabilities only. It does not open the camera or change the flashlight.", 14f, 400, 0.8f).apply {
                setPadding(0, dp(6), 0, dp(8))
            })
            val diagnosticText = label(cameraFlashDiagnostics(), 12f, 400, 0.9f).apply {
                setTextIsSelectable(true)
                setPadding(0, dp(4), 0, dp(8))
            }
            addView(diagnosticText)
            addView(button("Refresh camera data", false) {
                diagnosticText.text = cameraFlashDiagnostics()
            })
        }

        card {
            addView(label("Demo video", 18f, 650))
            addView(label(
                "When on, the headset view is recorded as a flat, sharp 1080p video for the whole VR session (no audio). " +
                    "It is saved to Movies/Vision in your gallery when you leave VR. The phone runs a little warmer while recording.",
                15f, 400, 0.8f,
            ).apply { setPadding(0, dp(6), 0, dp(6)) })
            addView(toggle("Record demo video", prefs.demo) { prefs.demo = it })
        }

        list.addView(button("Start VR", true) { enter(true) }, params(top = 10))
        list.addView(button("Try without a headset", false) { enter(false) }, params(top = 10))
        list.addView(label("To exit, select the exit icon on the left or use the back gesture on the home view.", 13f, 400, 0.7f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        })
    }

    /** Read static Camera2 metadata without opening or taking control of any camera. */
    private fun cameraFlashDiagnostics(): String = try {
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        manager.cameraIdList.joinToString(separator = "\n\n") { id ->
            val c = manager.getCameraCharacteristics(id)
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                else -> "UNKNOWN"
            }
            val flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
            val legacyMax = c.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL)
            val legacyDefault = c.get(CameraCharacteristics.FLASH_INFO_STRENGTH_DEFAULT_LEVEL)
            val torchMax = if (Build.VERSION.SDK_INT >= 35)
                c.get(CameraCharacteristics.FLASH_TORCH_STRENGTH_MAX_LEVEL) else null
            val torchDefault = if (Build.VERSION.SDK_INT >= 35)
                c.get(CameraCharacteristics.FLASH_TORCH_STRENGTH_DEFAULT_LEVEL) else null
            val hardware = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            "Camera ID: $id\nFacing: $facing\nFlash available: $flash\n" +
                "Legacy strength max/default: $legacyMax / $legacyDefault\n" +
                "TORCH strength max/default (API 35): $torchMax / $torchDefault\n" +
                "Hardware level: $hardware"
        }.ifBlank { "No cameras reported by Camera2." }
    } catch (e: Exception) {
        "Camera2 query failed: ${e.javaClass.simpleName}: ${e.message}"
    }

    private fun enter(stereo: Boolean) {
        if (prefs.room && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingStereo = stereo
            roomPermission.launch(Manifest.permission.CAMERA)
        } else launch(stereo)
    }

    private fun launch(stereo: Boolean) {
        prefs.stereo = stereo
        startActivity(Intent(this, VrActivity::class.java))
    }

    private fun resolve(state: ShellClient.State) {
        val opened = runCatching {
            when (state) {
                ShellClient.State.NOT_INSTALLED ->
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=${ShellClient.SHIZUKU}")))
                ShellClient.State.NOT_RUNNING ->
                    startActivity(packageManager.getLaunchIntentForPackage(ShellClient.SHIZUKU)!!)
                ShellClient.State.NO_PERMISSION ->
                    if (Shizuku.shouldShowRequestPermissionRationale()) startActivity(packageManager.getLaunchIntentForPackage(ShellClient.SHIZUKU)!!)
                    else Shizuku.requestPermission(1)
                ShellClient.State.READY -> Unit
            }
        }
        if (opened.isFailure) Toast.makeText(this, "Couldn't open Shizuku", Toast.LENGTH_SHORT).show()
    }

    private fun card(build: LinearLayout.() -> Unit) {
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                cornerRadius = dp(26).toFloat()
                setColor(0x26FFFFFF)
                setStroke(dp(1), 0x33FFFFFF)
            }
            build()
        }
        list.addView(view, params(bottom = 14))
    }

    private fun label(value: String, size: Float, weight: Int, alpha: Float = 1f) = TextView(this).apply {
        text = value
        textSize = size
        typeface = resources.getFont(R.font.inter)
        fontVariationSettings = "'wght' $weight"
        setTextColor(Color.argb((alpha * 255).toInt(), 255, 255, 255))
        setLineSpacing(0f, 1.1f)
    }

    private fun button(value: String, primary: Boolean, action: () -> Unit): View = label(value, 17f, 600).apply {
        gravity = Gravity.CENTER
        minHeight = dp(54)
        if (primary) setTextColor(0xFF1C2433.toInt())
        val shape = GradientDrawable().apply {
            cornerRadius = dp(27).toFloat()
            setColor(if (primary) Color.WHITE else 0x33FFFFFF)
        }
        background = RippleDrawable(ColorStateList.valueOf(0x33000000), shape, null)
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }

    @Suppress("UseSwitchCompatOrMaterialCode")
    private fun toggle(title: String, value: Boolean, change: (Boolean) -> Unit): View = Switch(this).apply {
        text = title
        textSize = 16f
        typeface = resources.getFont(R.font.inter)
        setTextColor(Color.WHITE)
        minHeight = dp(52)
        isChecked = value
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(0xFF34C759.toInt(), 0x88FFFFFF.toInt()))
        setOnCheckedChangeListener { _, checked -> change(checked) }
    }

    private fun params(top: Int = 0, bottom: Int = 0) =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, dp(top), 0, dp(bottom)) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
