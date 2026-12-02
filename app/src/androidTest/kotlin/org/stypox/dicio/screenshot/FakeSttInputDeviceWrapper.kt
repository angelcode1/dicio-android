package org.stypox.dicio.screenshot

import android.content.Context
import org.stypox.dicio.di.RecognitionControl
import kotlinx.coroutines.flow.MutableStateFlow
import org.stypox.dicio.di.SttInputDeviceWrapper
import org.stypox.dicio.io.input.InputEvent
import org.stypox.dicio.io.input.SttState

class FakeSttInputDeviceWrapper : SttInputDeviceWrapper {
    override val uiState: MutableStateFlow<SttState> = MutableStateFlow(SttState.NotInitialized)

    override fun tryLoad(thenStartListeningEventListener: ((InputEvent) -> Unit)?): Boolean {
        return true
    }

    override suspend fun awaitInitialized() = Unit

    override fun startServiceRecognition(
        context: Context,
        languageTag: String?,
        listener: (InputEvent) -> Unit,
    ): RecognitionControl? = null

    override fun stopListening() {
    }

    override fun onClick(eventListener: (InputEvent) -> Unit) {
    }

    override fun reinitializeToReleaseResources() {
    }
}
