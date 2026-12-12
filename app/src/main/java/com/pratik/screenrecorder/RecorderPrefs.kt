package com.pratik.screenrecorder

import android.content.Context

object RecorderPrefs {
    private const val PREF_NAME = "recorder_prefs"
    private const val KEY_SOUND_MODE = "sound_mode"
    private const val KEY_FULL_HD = "full_hd"
    private const val KEY_FPS = "fps"
    private const val KEY_COUNTDOWN = "countdown"
    private const val KEY_FLOATING = "floating"

    const val SOUND_NONE = 0
    const val SOUND_MEDIA = 1
    const val SOUND_MIC = 2
    const val SOUND_MEDIA_AND_MIC = 3

    @Volatile
    var isRecording: Boolean = false

    @Volatile
    var isPaused: Boolean = false

    fun saveSettings(
        context: Context,
        soundMode: Int,
        fullHd: Boolean,
        fps: Int,
        countdown: Boolean,
        floatingBar: Boolean
    ) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_SOUND_MODE, soundMode)
            .putBoolean(KEY_FULL_HD, fullHd)
            .putInt(KEY_FPS, fps)
            .putBoolean(KEY_COUNTDOWN, countdown)
            .putBoolean(KEY_FLOATING, floatingBar)
            .apply()
    }

    fun getSoundMode(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getInt(KEY_SOUND_MODE, SOUND_MEDIA)

    fun isFullHd(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getBoolean(KEY_FULL_HD, true)

    fun getFps(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getInt(KEY_FPS, 60)

    fun isCountdownEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getBoolean(KEY_COUNTDOWN, true)

    fun isFloatingEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getBoolean(KEY_FLOATING, true)
}
