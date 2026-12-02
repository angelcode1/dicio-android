package org.stypox.dicio.di

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.datastore.core.DataStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.stypox.dicio.R
import org.stypox.dicio.io.input.InputEvent
import org.stypox.dicio.io.input.SttInputDevice
import org.stypox.dicio.io.input.SttState
import org.stypox.dicio.io.input.external_popup.ExternalPopupInputDevice
import org.stypox.dicio.io.input.parakeet.ParakeetInputDevice
import org.stypox.dicio.settings.datastore.InputDevice
import org.stypox.dicio.settings.datastore.InputDevice.INPUT_DEVICE_EXTERNAL_POPUP
import org.stypox.dicio.settings.datastore.InputDevice.INPUT_DEVICE_NOTHING
import org.stypox.dicio.settings.datastore.InputDevice.INPUT_DEVICE_UNSET
import org.stypox.dicio.settings.datastore.InputDevice.INPUT_DEVICE_VOSK
import org.stypox.dicio.settings.datastore.InputDevice.UNRECOGNIZED
import org.stypox.dicio.settings.datastore.SttPlaySound
import org.stypox.dicio.settings.datastore.UserSettings

fun interface RecognitionControl {
    /** Finish buffered speech, or discard this particular request on cancellation. */
    fun end(cancel: Boolean)
}

class UnsupportedSpeechLanguage(language: String) : Exception(language)

interface SttInputDeviceWrapper {
    val uiState: StateFlow<SttState?>

    fun tryLoad(thenStartListeningEventListener: ((InputEvent) -> Unit)?): Boolean

    suspend fun awaitInitialized()
    fun startServiceRecognition(
        context: Context,
        languageTag: String?,
        listener: (InputEvent) -> Unit,
    ): RecognitionControl?

    fun stopListening()

    fun onClick(eventListener: (InputEvent) -> Unit)

    fun reinitializeToReleaseResources()
}

class SttInputDeviceWrapperImpl(
    @param:ApplicationContext private val appContext: Context,
    dataStore: DataStore<UserSettings>,
    private val localeManager: LocaleManager,
    private val okHttpClient: OkHttpClient,
    private val activityForResultManager: ActivityForResultManager,
) : SttInputDeviceWrapper {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val deviceLock = Any()
    private val changeMutex = Mutex()

    private val ready = CompletableDeferred<Unit>()
    private var initialized = false
    private var inputDeviceSetting: InputDevice = INPUT_DEVICE_NOTHING
    @Volatile
    private var sttPlaySoundSetting: SttPlaySound = SttPlaySound.STT_PLAY_SOUND_NONE
    private var sttInputDevice: SttInputDevice? = null

    // Calls may arrive during application startup before DataStore emits its first snapshot.
    private var pendingInitialLoad = false
    private var pendingInitialListener: ((InputEvent) -> Unit)? = null

    private val _uiState: MutableStateFlow<SttState?> = MutableStateFlow(null)
    override val uiState: StateFlow<SttState?> = _uiState
    private var uiStateJob: Job? = null

    init {
        scope.launch {
            // External popup recognizers need the persisted app locale before their first request.
            localeManager.awaitInitialized()
            dataStore.data
                .map { Pair(it.inputDevice, it.sttPlaySound) }
                .distinctUntilChanged()
                .collect { (inputDevice, sttPlaySound) ->
                    sttPlaySoundSetting = sttPlaySound
                    val shouldChange = synchronized(deviceLock) {
                        !initialized || inputDeviceSetting != inputDevice
                    }
                    if (shouldChange) {
                        changeInputDeviceTo(inputDevice)
                    }

                    val pending = synchronized(deviceLock) {
                        initialized = true
                        PendingInitialLoad(
                            requested = pendingInitialLoad,
                            listener = pendingInitialListener,
                        ).also {
                            pendingInitialLoad = false
                            pendingInitialListener = null
                        }
                    }
                    if (pending.requested) {
                        startPendingLoad(pending)
                    }
                    ready.complete(Unit)
                }
        }.invokeOnCompletion { cause ->
            if (cause != null) ready.completeExceptionally(cause)
        }
    }

    private suspend fun changeInputDeviceTo(setting: InputDevice) {
        changeMutex.withLock {
            val previous = synchronized(deviceLock) { sttInputDevice.also { sttInputDevice = null } }
            previous?.destroy()
            val next = buildInputDevice(setting)
            synchronized(deviceLock) {
                inputDeviceSetting = setting
                sttInputDevice = next
            }
            restartUiStateJob(next)
        }
    }

    private fun buildInputDevice(setting: InputDevice): SttInputDevice? {
        return when (setting) {
            UNRECOGNIZED,
            INPUT_DEVICE_UNSET,
            INPUT_DEVICE_VOSK -> ParakeetInputDevice(appContext, okHttpClient)
            INPUT_DEVICE_EXTERNAL_POPUP ->
                ExternalPopupInputDevice(appContext, activityForResultManager, localeManager)
            INPUT_DEVICE_NOTHING -> null
        }
    }

    private fun restartUiStateJob(newSttInputDevice: SttInputDevice?) {
        uiStateJob?.cancel()
        if (newSttInputDevice == null) {
            uiStateJob = null
            _uiState.value = null
        } else {
            uiStateJob = scope.launch {
                newSttInputDevice.uiState.collect {
                    _uiState.value = it
                    if (it == SttState.Listening) playSound(R.raw.listening_sound)
                }
            }
        }
    }

    private fun playSound(resid: Int) {
        val attributes = AudioAttributes.Builder()
            .setUsage(
                when (sttPlaySoundSetting) {
                    SttPlaySound.UNRECOGNIZED,
                    SttPlaySound.STT_PLAY_SOUND_UNSET,
                    SttPlaySound.STT_PLAY_SOUND_NOTIFICATION -> AudioAttributes.USAGE_NOTIFICATION
                    SttPlaySound.STT_PLAY_SOUND_ALARM -> AudioAttributes.USAGE_ALARM
                    SttPlaySound.STT_PLAY_SOUND_MEDIA -> AudioAttributes.USAGE_MEDIA
                    SttPlaySound.STT_PLAY_SOUND_NONE -> return
                }
            )
            .build()
        val mediaPlayer = MediaPlayer.create(appContext, resid, attributes, 0) ?: return
        mediaPlayer.setVolume(0.75f, 0.75f)
        mediaPlayer.setOnCompletionListener { it.release() }
        mediaPlayer.setOnErrorListener { player, _, _ ->
            player.release()
            true
        }
        mediaPlayer.start()
    }

    private fun wrapEventListener(eventListener: (InputEvent) -> Unit): (InputEvent) -> Unit = {
        if (it is InputEvent.None) {
            scope.launch { playSound(R.raw.listening_no_input_sound) }
        }
        eventListener(it)
    }

    private fun startPendingLoad(pending: PendingInitialLoad) {
        val device = synchronized(deviceLock) { sttInputDevice }
        if (device == null) {
            pending.listener?.invoke(
                InputEvent.Error(IllegalStateException("Speech recognition is disabled"))
            )
            return
        }

        val wrappedListener = pending.listener?.let(::wrapEventListener)
        if (!device.tryLoad(wrappedListener)) {
            pending.listener?.invoke(InputEvent.Error(IllegalStateException("Speech input is busy")))
        }
    }

    override fun tryLoad(thenStartListeningEventListener: ((InputEvent) -> Unit)?): Boolean {
        val device = synchronized(deviceLock) {
            if (!initialized) {
                if (thenStartListeningEventListener != null) {
                    if (pendingInitialListener != null) return false
                    pendingInitialListener = thenStartListeningEventListener
                }
                pendingInitialLoad = true
                return true
            }
            sttInputDevice
        } ?: return false
        return device.tryLoad(thenStartListeningEventListener?.let(::wrapEventListener))
    }

    override suspend fun awaitInitialized() = ready.await()

    override fun startServiceRecognition(
        context: Context,
        languageTag: String?,
        listener: (InputEvent) -> Unit,
    ): RecognitionControl? {
        val device = synchronized(deviceLock) { sttInputDevice } ?: return null
        val wrapped = wrapEventListener(listener)
        return when (device) {
            is ParakeetInputDevice -> {
                if (languageTag != null && Locale.forLanguageTag(languageTag).language != "en") {
                    throw UnsupportedSpeechLanguage(languageTag)
                }
                if (!device.tryLoad(wrapped, context)) null
                else RecognitionControl { cancel -> device.endRequest(wrapped, cancel) }
            }
            is ExternalPopupInputDevice -> {
                if (!device.startListening(wrapped, languageTag)) null
                // The external Activity controls its own endpoint; the service ignores late results.
                else RecognitionControl { }
            }
            else -> null
        }
    }

    override fun stopListening() {
        synchronized(deviceLock) { sttInputDevice }?.stopListening()
    }

    override fun onClick(eventListener: (InputEvent) -> Unit) {
        synchronized(deviceLock) { sttInputDevice }?.onClick(wrapEventListener(eventListener))
    }

    override fun reinitializeToReleaseResources() {
        val device = synchronized(deviceLock) { sttInputDevice }
        if (device is ParakeetInputDevice) scope.launch { device.releaseWhenIdle() }
    }

    private data class PendingInitialLoad(
        val requested: Boolean,
        val listener: ((InputEvent) -> Unit)?,
    )
}

@Module
@InstallIn(SingletonComponent::class)
class SttInputDeviceWrapperModule {
    @Provides
    @Singleton
    fun provideInputDeviceWrapper(
        @ApplicationContext appContext: Context,
        dataStore: DataStore<UserSettings>,
        localeManager: LocaleManager,
        okHttpClient: OkHttpClient,
        activityForResultManager: ActivityForResultManager,
    ): SttInputDeviceWrapper {
        return SttInputDeviceWrapperImpl(
            appContext, dataStore, localeManager, okHttpClient, activityForResultManager
        )
    }
}
