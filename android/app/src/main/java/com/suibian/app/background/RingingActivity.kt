package com.suibian.app.background

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.suibian.app.ui.theme.SuibianTheme
import com.suibian.app.BuildConfig
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@AndroidEntryPoint
class RingingActivity : ComponentActivity() {
    @Inject lateinit var ringing: DepartureRinging
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ring = ringing.current.value?.takeIf {
            intent.getStringExtra(AlarmScheduler.EXTRA_ACCOUNT_KEY) == it.session.accountKey &&
                intent.getStringExtra(AlarmScheduler.EXTRA_SESSION_ID) == it.session.sessionId &&
                intent.getStringExtra(AlarmScheduler.EXTRA_PLAN_ID) == it.planId &&
                intent.getIntExtra(AlarmScheduler.EXTRA_PLAN_VERSION, 0) == it.version &&
                intent.getLongExtra(AlarmScheduler.EXTRA_TRIGGER_AT, 0) == it.triggerAt
        }
        if (ring == null) {
            if (BuildConfig.DEBUG) Log.i("SuibianAlarm", "Ignored inactive departure screen")
            finish()
            return
        }
        if (BuildConfig.DEBUG) Log.i("SuibianAlarm", "Showing departure ring for ${ring.triggerAt}")
        showOverLockScreen()
        volumeControlStream = android.media.AudioManager.STREAM_ALARM
        setContent {
            SuibianTheme {
                BackHandler {}
                LaunchedEffect(ring) {
                    ringing.current.collect {
                        if (it != ring) {
                            if (BuildConfig.DEBUG) Log.i("SuibianAlarm", "Retired departure ring for ${ring.triggerAt}")
                            finish()
                        }
                    }
                }
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize().padding(32.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("该出门了", style = MaterialTheme.typography.headlineLarge)
                        Button(onClick = { ringing.stop(ring) }, enabled = !busy) { Text("停止") }
                        OutlinedButton(onClick = { snooze(ring) }, enabled = !busy) { Text("贪睡 5 分钟") }
                        message?.let { Text(it) }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (ringing.current.value != ring) return@repeatOnLifecycle
                val sound = startLoopingSound()
                if (BuildConfig.DEBUG) Log.i("SuibianAlarm", "Started departure playback=${sound != null}")
                try {
                    while (ringing.current.value == ring) {
                        window.decorView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        delay(900)
                    }
                } finally {
                    sound?.invoke()
                    if (BuildConfig.DEBUG) Log.i("SuibianAlarm", "Ended departure playback")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= 27) {
            setTurnScreenOn(true)
            setShowWhenLocked(true)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun startLoopingSound(): (() -> Unit)? {
        val alarm = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        return if (Build.VERSION.SDK_INT >= 28) {
            startRingtone(alarm, attributes)
        } else {
            val player = MediaPlayer()
            try {
                player.setAudioAttributes(attributes)
                player.setDataSource(this, alarm)
                player.isLooping = true
                player.setOnPreparedListener { it.start() }
                player.prepareAsync()
                player::release
            } catch (_: Exception) {
                player.release()
                null
            }
        }
    }

    private fun startRingtone(uri: android.net.Uri, attributes: AudioAttributes): (() -> Unit)? {
        if (Build.VERSION.SDK_INT < 28) return null
        val sound: Ringtone = RingtoneManager.getRingtone(this, uri) ?: return null
        return runCatching {
            sound.audioAttributes = attributes
            sound.isLooping = true
            sound.play()
            sound::stop
        }.getOrNull()
    }

    private fun snooze(ring: DepartureRing) {
        if (busy) return
        busy = true
        lifecycleScope.launch {
            try {
                message = ringing.snooze(ring)
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                message = "系统暂时无法设置贪睡，请重试"
            } finally {
                busy = false
            }
        }
    }
}
