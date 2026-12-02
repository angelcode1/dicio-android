package org.stypox.dicio.io.input.stt_service

import android.content.Context
import android.content.ContextParams
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import dagger.hilt.android.AndroidEntryPoint
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject
import org.stypox.dicio.di.RecognitionControl
import org.stypox.dicio.di.UnsupportedSpeechLanguage
import org.stypox.dicio.di.SttInputDeviceWrapper
import org.stypox.dicio.io.input.InputEvent

@AndroidEntryPoint
class SttService : RecognitionService() {

    @Inject
    lateinit var sttInputDevice: SttInputDeviceWrapper

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    // Android dispatches RecognitionService commands on the main looper. Marshal backend events
    // there too, so a cancelled session can never deliver a result to its successor.
    private class Session(val callback: Callback) {
        var control: RecognitionControl? = null
        var speechStarted = false
    }
    private var active: Session? = null

    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        if (active != null) {
            logRemoteExceptions { listener.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY) }
            return
        }
        val session = Session(listener)
        active = session
        val language = recognizerIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE)
            ?.takeUnless { it.isBlank() || it == "und" }
        scope.launch {
            try {
                sttInputDevice.awaitInitialized()
                if (active !== session) return@launch
                val context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    createCallerAttributionContext(listener)
                } else this@SttService
                session.control = sttInputDevice.startServiceRecognition(context, language) { event ->
                    handler.post { deliver(session, event) }
                }
                if (session.control == null) {
                    fail(session, if (sttInputDevice.uiState.value == null) ERROR_LANGUAGE_UNAVAILABLE
                        else SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
                }
            } catch (_: UnsupportedSpeechLanguage) {
                fail(session, ERROR_LANGUAGE_UNAVAILABLE)
            } catch (error: Exception) {
                if (active === session) {
                    Log.e(TAG, "Could not start recognition", error)
                    fail(session, SpeechRecognizer.ERROR_SERVER)
                }
            }
        }
    }

    private fun fail(session: Session, error: Int) {
        if (active !== session) return
        active = null
        logRemoteExceptions { session.callback.error(error) }
    }

    private fun deliver(session: Session, event: InputEvent) {
        if (active !== session) return
        val callback = session.callback
        if (event is InputEvent.Final || event is InputEvent.Partial) {
            if (!session.speechStarted) {
                session.speechStarted = true
                logRemoteExceptions { callback.beginningOfSpeech() }
            }
        }
        if (event is InputEvent.Partial) {
            val result = Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(event.utterance))
            }
            logRemoteExceptions { callback.partialResults(result) }
            return
        }
        if (session.speechStarted) logRemoteExceptions { callback.endOfSpeech() }
        when (event) {
            is InputEvent.Final -> {
                active = null
                val result = Bundle().apply {
                    putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION,
                        ArrayList(event.utterances.map { it.first }))
                    putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES,
                        event.utterances.map { it.second }.toFloatArray())
                }
                logRemoteExceptions { callback.results(result) }
            }
            InputEvent.None -> fail(session, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            is InputEvent.Error -> fail(session, SpeechRecognizer.ERROR_SERVER)
            is InputEvent.Partial -> Unit
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun createCallerAttributionContext(listener: Callback): Context {
        return createContext(
            ContextParams.Builder()
                .setNextAttributionSource(listener.callingAttributionSource)
                .build()
        )
    }

    override fun onCancel(listener: Callback) {
        val session = active ?: return
        if (session.callback !== listener) return
        active = null
        session.control?.end(cancel = true)
    }

    override fun onStopListening(listener: Callback) {
        val session = active ?: return
        if (session.callback !== listener) return
        val control = session.control
        if (control == null) fail(session, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        else control.end(cancel = false)
    }

    override fun onDestroy() {
        val session = active
        active = null
        session?.control?.end(cancel = true)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        val TAG = SttService::class.simpleName

        val ERROR_LANGUAGE_UNAVAILABLE = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
        } else {
            SpeechRecognizer.ERROR_SERVER
        }

        fun logRemoteExceptions(f: () -> Unit) {
            try {
                f()
            } catch (e: RemoteException) {
                Log.e(TAG, "Remote exception", e)
            }
        }
    }
}
