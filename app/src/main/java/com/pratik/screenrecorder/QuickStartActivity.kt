package com.pratik.screenrecorder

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
import android.view.View
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton

open class QuickStartActivity : AppCompatActivity() {

    private lateinit var rgSound: RadioGroup
    private lateinit var rbNoSound: RadioButton
    private lateinit var rbMediaOnly: RadioButton
    private lateinit var rbMicOnly: RadioButton
    private lateinit var rbMediaAndMic: RadioButton
    private lateinit var cbFullHd: CheckBox
    private lateinit var cb60Fps: CheckBox
    private lateinit var cbCountdown: CheckBox
    private lateinit var cbFloatingBar: CheckBox
    private lateinit var btnCancel: MaterialButton
    private lateinit var btnStart: MaterialButton

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val intent = Intent(this, ScreenRecordService::class.java).apply {
                    action = ScreenRecordService.ACTION_START
                    putExtra(ScreenRecordService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenRecordService.EXTRA_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, intent)
            } else {
                Toast.makeText(this, "Screen recording permission denied", Toast.LENGTH_SHORT).show()
            }
            finish()
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            checkOverlayAndLaunchProjection()
        }

    private val overlayLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { _ ->
            requestScreenCapture()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_quick_popup)

        rgSound = findViewById(R.id.rgSound)
        rbNoSound = findViewById(R.id.rbNoSound)
        rbMediaOnly = findViewById(R.id.rbMediaOnly)
        rbMicOnly = findViewById(R.id.rbMicOnly)
        rbMediaAndMic = findViewById(R.id.rbMediaAndMic)
        cbFullHd = findViewById(R.id.cbFullHd)
        cb60Fps = findViewById(R.id.cb60Fps)
        cbCountdown = findViewById(R.id.cbCountdown)
        cbFloatingBar = findViewById(R.id.cbFloatingBar)
        btnCancel = findViewById(R.id.btnCancel)
        btnStart = findViewById(R.id.btnStart)

        loadSettings()

        findViewById<View>(R.id.rootOverlay).setOnClickListener { finish() }
        findViewById<View>(R.id.popupCard).setOnClickListener { }

        btnCancel.setOnClickListener { finish() }
        btnStart.setOnClickListener {
            saveSettings()
            checkPermissionsAndStart()
        }
    }

    private fun loadSettings() {
        when (RecorderPrefs.getSoundMode(this)) {
            RecorderPrefs.SOUND_NONE -> rbNoSound.isChecked = true
            RecorderPrefs.SOUND_MEDIA -> rbMediaOnly.isChecked = true
            RecorderPrefs.SOUND_MIC -> rbMicOnly.isChecked = true
            RecorderPrefs.SOUND_MEDIA_AND_MIC -> rbMediaAndMic.isChecked = true
        }
        cbFullHd.isChecked = RecorderPrefs.isFullHd(this)
        cb60Fps.isChecked = RecorderPrefs.getFps(this) == 60
        cbCountdown.isChecked = RecorderPrefs.isCountdownEnabled(this)
        cbFloatingBar.isChecked = RecorderPrefs.isFloatingEnabled(this)
    }

    private fun saveSettings() {
        val soundMode = when (rgSound.checkedRadioButtonId) {
            R.id.rbNoSound -> RecorderPrefs.SOUND_NONE
            R.id.rbMicOnly -> RecorderPrefs.SOUND_MIC
            R.id.rbMediaAndMic -> RecorderPrefs.SOUND_MEDIA_AND_MIC
            else -> RecorderPrefs.SOUND_MEDIA
        }
        RecorderPrefs.saveSettings(
            this,
            soundMode = soundMode,
            fullHd = cbFullHd.isChecked,
            fps = if (cb60Fps.isChecked) 60 else 30,
            countdown = cbCountdown.isChecked,
            floatingBar = cbFloatingBar.isChecked
        )
    }

    private fun checkPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val soundMode = RecorderPrefs.getSoundMode(this)
        if ((soundMode == RecorderPrefs.SOUND_MIC || soundMode == RecorderPrefs.SOUND_MEDIA_AND_MIC || soundMode == RecorderPrefs.SOUND_MEDIA) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            checkOverlayAndLaunchProjection()
        }
    }

    private fun checkOverlayAndLaunchProjection() {
        if (cbFloatingBar.isChecked && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Floating bar ke liye 'Appear on top' allow karein", Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            overlayLauncher.launch(intent)
        } else {
            requestScreenCapture()
        }
    }

    private fun requestScreenCapture() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }
}
