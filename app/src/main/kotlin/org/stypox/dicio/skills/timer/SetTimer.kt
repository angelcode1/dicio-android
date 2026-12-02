package org.stypox.dicio.skills.timer

import android.os.CountDownTimer
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import java.time.Duration
import kotlinx.coroutines.delay

class SetTimer(
    duration: Duration,
    name: String?,
    private val onMillisTickCallback: (Long) -> Unit,
    private val onSecondsTickCallback: (Long) -> Unit,
    private val onExpiredCallback: (String?) -> Unit,
    private val onCancelCallback: (SetTimer) -> Unit,
) {
    val name: String? = name?.trim()
    private val deadline = SystemClock.elapsedRealtime() + duration.toMillis()
    private var frozenMillis: Long? = null
    val lastTickMillis: Long get() = frozenMillis ?: (deadline - SystemClock.elapsedRealtime())

    @Composable
    fun displayMillis(): Long = produceState(lastTickMillis, this) {
        while (frozenMillis == null) {
            value = lastTickMillis
            delay(100)
        }
        value = lastTickMillis
    }.value

    private var ringing: CountDownTimer? = null
    private val countdown = object : CountDownTimer(duration.toMillis().coerceAtLeast(1), 1000) {
        override fun onTick(remaining: Long) {
            val seconds = (remaining + 999) / 1000
            if (seconds in 1..5) onSecondsTickCallback(seconds)
        }

        override fun onFinish() = expire()
    }

    fun start() { countdown.start() }

    fun expire() {
        if (ringing != null || frozenMillis != null) return
        countdown.cancel()
        onExpiredCallback(name)
        ringing = object : CountDownTimer(30_000, 1000) {
            override fun onTick(remaining: Long) = onMillisTickCallback(lastTickMillis)
            override fun onFinish() = this@SetTimer.cancel()
        }.also { it.start() }
    }

    fun cancel() {
        if (frozenMillis != null) return
        frozenMillis = lastTickMillis
        countdown.cancel()
        ringing?.cancel()
        onCancelCallback(this)
    }
}
