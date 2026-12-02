package org.stypox.dicio.io.input.parakeet

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.stypox.dicio.util.DownloadHttpException
import org.stypox.dicio.util.getResponse
import org.stypox.dicio.io.input.InputEvent
import org.stypox.dicio.io.input.SttInputDevice
import org.stypox.dicio.io.input.SttState
import org.stypox.dicio.ui.util.Progress
import org.stypox.dicio.util.FileToDownload
import org.stypox.dicio.util.downloadBinaryFilesWithPartial

/**
 * English command recognizer backed by sherpa-onnx and Parakeet TDT-CTC 110M INT8.
 */
class ParakeetInputDevice(
    appContext: Context,
    private val okHttpClient: OkHttpClient,
) : SttInputDevice {
    private val context = appContext.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val destroyed = AtomicBoolean(false)

    private val modelDir = File(context.noBackupFilesDir, MODEL_DIR_NAME).apply { mkdirs() }
    private val modelFile = File(modelDir, MODEL_FILE_NAME)
    private val tokensFile = File(modelDir, TOKENS_FILE_NAME)
    private val vadFile = File(modelDir, VAD_FILE_NAME)
    private val modelDownload = FileToDownload(MODEL_URL, modelFile)
    private val tokensDownload = FileToDownload(TOKENS_URL, tokensFile)
    private val vadDownload = FileToDownload(VAD_URL, vadFile)
    private val modelFiles = mapOf(
        modelDownload to MODEL_SHA256, tokensDownload to TOKENS_SHA256, vadDownload to VAD_SHA256,
    )

    init {
        cleanupLegacyArchiveArtifacts()
    }

    private val _uiState = MutableStateFlow<SttState>(
        if (modelFiles.all { (file, hash) -> isVerified(file, hash) }) SttState.NotLoaded else SttState.NotDownloaded
    )
    override val uiState: StateFlow<SttState> = _uiState

    private var operationsJob: Job? = null
    private var listeningJob: Job? = null
    private class Request(val listener: (InputEvent) -> Unit, val context: Context) {
        @Volatile var finish = false
        @Volatile var cancelled = false
    }

    private var request: Request? = null
    private var recognizer: OfflineRecognizer? = null
    private var vad: Vad? = null
    private var audioRecord: AudioRecord? = null
    private var recordingRequest: Request? = null

    override fun tryLoad(thenStartListeningEventListener: ((InputEvent) -> Unit)?): Boolean {
        return tryLoad(thenStartListeningEventListener, context)
    }

    fun tryLoad(
        thenStartListeningEventListener: ((InputEvent) -> Unit)?,
        recordingContext: Context,
    ): Boolean = synchronized(lock) {
        if (destroyed.get()) return false
        if (thenStartListeningEventListener != null) {
            if (request != null) return false
            request = Request(thenStartListeningEventListener, recordingContext)
        }
        if (recognizer != null) {
            startPendingCaptureLocked()
        } else if (operationsJob == null) {
            operationsJob = scope.launch(Dispatchers.IO) { prepareModels() }
        }
        true
    }

    override fun onClick(eventListener: (InputEvent) -> Unit) {
        val current = synchronized(lock) { request }
        if (current == null) tryLoad(eventListener)
        else endRequest(current.listener, cancel = false)
    }

    private fun verificationFile(file: FileToDownload) =
        File(modelDir, file.file.name + ".verified")

    private fun verificationKey(file: FileToDownload, hash: String) =
        "${file.url} $hash ${file.file.length()}"

    private fun isVerified(file: FileToDownload, hash: String): Boolean = try {
        !file.needsToBeDownloaded() && verificationFile(file).readText() == verificationKey(file, hash)
    } catch (_: IOException) {
        false
    }

    private suspend fun prepareModels() {
        var preparingFiles = true
        try {
            for ((file, hash) in modelFiles) {
                if (isVerified(file, hash)) continue
                Files.deleteIfExists(verificationFile(file).toPath())
                _uiState.value = SttState.Downloading(Progress.UNKNOWN)
                // Reuse legacy files only after checking their bytes against the current digest.
                if (!file.file.isFile || sha256(file.file) != hash) {
                    Files.deleteIfExists(file.lastDownloadedUrlFile.toPath())
                    fetchModelFile(file)
                    if (isVerified(file, hash)) continue
                    if (sha256(file.file) != hash) {
                        Files.deleteIfExists(file.file.toPath())
                        throw IOException("Checksum mismatch for ${file.file.name}")
                    }
                }
                markVerified(file, hash)
            }
            preparingFiles = false
            synchronized(lock) {
                if (destroyed.get()) return
                _uiState.value = SttState.Loading(request != null)
            }
            loadModels()
        } catch (error: Throwable) {
            val failed = synchronized(lock) {
                if (destroyed.get()) return
                operationsJob = null
                if (!preparingFiles) modelFiles.keys.forEach { verificationFile(it).delete() }
                _uiState.value = if (preparingFiles) SttState.ErrorDownloading(error)
                    else SttState.ErrorLoading(error)
                request.also { request = null }
            }
            Log.e(TAG, "Could not prepare offline recognizer", error)
            failed?.listener?.invoke(InputEvent.Error(error))
        }
    }

    private fun markVerified(file: FileToDownload, hash: String) {
        file.lastDownloadedUrlFile.writeText(file.url)
        verificationFile(file).writeText(verificationKey(file, hash))
    }

    private suspend fun fetchModelFile(file: FileToDownload) {
        val progress: (Progress) -> Unit = { _uiState.value = SttState.Downloading(it) }
        try {
            downloadBinaryFilesWithPartial(listOf(file), okHttpClient, context.cacheDir, progress)
        } catch (error: DownloadHttpException) {
            if (error.code != 404 && error.code != 410) throw error
            if (file == vadDownload) {
                val official = FileToDownload("$OFFICIAL_RELEASE/silero_vad.onnx", vadFile)
                downloadBinaryFilesWithPartial(listOf(official), okHttpClient, context.cacheDir, progress)
            } else {
                restoreOfficialArchive()
            }
        }
    }

    private suspend fun restoreOfficialArchive() {
        val archive = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8.tar.bz2"
        val needed = listOf(modelDownload, tokensDownload)
            .filterNot { isVerified(it, modelFiles.getValue(it)) }
            .associateBy { it.file.name }.toMutableMap()
        okHttpClient.getResponse("$OFFICIAL_RELEASE/$archive").use { response ->
            val body = checkNotNull(response.body)
            BZip2CompressorInputStream(body.byteStream().buffered()).use { compressed ->
                TarArchiveInputStream(compressed).use { tar ->
                    val buffer = ByteArray(256 * 1024)
                    while (needed.isNotEmpty()) {
                        val entry = tar.nextEntry ?: break
                        val target = needed[entry.name.substringAfterLast('/')] ?: continue
                        if (!entry.isFile) continue
                        val hash = modelFiles.getValue(target)
                        val stage = File.createTempFile(target.file.name, ".part", context.cacheDir)
                        try {
                            stage.outputStream().use { output ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val count = tar.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                    _uiState.value = SttState.Downloading(Progress(
                                        0, 1, compressed.compressedCount, body.contentLength().coerceAtLeast(0)
                                    ))
                                }
                            }
                            if (sha256(stage) != hash) throw IOException("Checksum mismatch for ${target.file.name}")
                            Files.deleteIfExists(verificationFile(target).toPath())
                            Files.move(stage.toPath(), target.file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                            markVerified(target, hash)
                            needed.remove(target.file.name)
                        } finally {
                            stage.delete()
                        }
                    }
                }
            }
        }
        if (needed.isNotEmpty()) throw IOException("Missing model files in official release: ${needed.keys}")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(HASH_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun loadModels() {
        val newRecognizer = OfflineRecognizer(
            config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
                modelConfig = OfflineModelConfig(
                    nemo = OfflineNemoEncDecCtcModelConfig(model = modelFile.absolutePath),
                    tokens = tokensFile.absolutePath,
                    numThreads = ASR_THREADS,
                    provider = "cpu",
                ),
            ),
        )
        val newVad = try {
            Vad(
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = vadFile.absolutePath,
                        threshold = VAD_THRESHOLD,
                        minSilenceDuration = VAD_MIN_SILENCE_SECONDS,
                        minSpeechDuration = VAD_MIN_SPEECH_SECONDS,
                        windowSize = AUDIO_CHUNK_SAMPLES,
                        maxSpeechDuration = VAD_MAX_SPEECH_SECONDS,
                    ),
                    sampleRate = SAMPLE_RATE,
                    numThreads = VAD_THREADS,
                    provider = "cpu",
                ),
            )
        } catch (throwable: Throwable) {
            newRecognizer.release()
            throw throwable
        }

        synchronized(lock) {
            if (!destroyed.get()) {
                recognizer = newRecognizer
                vad = newVad
                operationsJob = null
                _uiState.value = SttState.Loaded
                startPendingCaptureLocked()
                return
            }
        }
        newVad.release()
        newRecognizer.release()
    }

    /** Only the capture job calls native VAD and recognizer methods for a session. */
    private fun startPendingCaptureLocked() {
        val current = request ?: return
        val detector = vad ?: return
        val model = recognizer ?: return
        if (listeningJob != null || destroyed.get()) return
        listeningJob = scope.launch(Dispatchers.IO) {
            val result = try {
                detector.reset()
                val samples = capture(current, detector)
                if (samples == null || current.cancelled) InputEvent.None else decode(model, samples)
            } catch (error: Throwable) {
                InputEvent.Error(error)
            }
            val deliver = synchronized(lock) {
                listeningJob = null
                val owned = request === current && !destroyed.get()
                if (owned) request = null
                if (!destroyed.get()) {
                    _uiState.value = SttState.Loaded
                    startPendingCaptureLocked()
                }
                owned
            }
            if (deliver) current.listener(result)
        }
    }

    private fun capture(current: Request, detector: Vad): FloatArray? {
        if (current.cancelled || current.finish) return null
        val recorder = createAudioRecord(current.context)
        try {
            synchronized(lock) {
                if (current.cancelled || current.finish || destroyed.get()) return null
                recorder.startRecording()
                audioRecord = recorder
                recordingRequest = current
                _uiState.value = SttState.Listening
            }
            val buffer = ShortArray(AUDIO_CHUNK_SAMPLES)
            val samples = FloatArray(buffer.size)
            val startedAt = SystemClock.elapsedRealtime()
            var heardSpeech = false
            while (!current.cancelled && !current.finish) {
                val read = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (read < 0 && (current.cancelled || current.finish)) break
                if (read < 0) throw IOException("AudioRecord.read failed with code $read")
                if (read > 0) {
                    for (i in 0 until read) samples[i] = buffer[i] / 32768.0f
                    detector.acceptWaveform(if (read == samples.size) samples else samples.copyOf(read))
                    heardSpeech = heardSpeech || detector.isSpeechDetected()
                    if (!detector.empty()) break
                }
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                if (!heardSpeech && elapsed >= NO_SPEECH_TIMEOUT_MS) return null
                if (elapsed >= MAX_LISTENING_MS) break
            }
            if (current.cancelled) return null
            if (detector.empty()) detector.flush()
            if (detector.empty()) return null
            // front() returns a Kotlin-owned copy. Consume it before any reset or callback.
            val segment = detector.front().samples
            detector.pop()
            return segment
        } finally {
            synchronized(lock) {
                audioRecord = null
                recordingRequest = null
                try {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
                } finally {
                    recorder.release()
                }
            }
        }
    }

    private fun createAudioRecord(recordingContext: Context): AudioRecord {
        if (recordingContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Microphone permission is not granted")
        }
        val minBufferBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferBytes <= 0) {
            throw IllegalStateException("Unsupported 16 kHz mono microphone configuration")
        }
        val builder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBufferBytes, AUDIO_CHUNK_SAMPLES * 2 * 4))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setContext(recordingContext)
        }
        return builder.build()
    }

    private fun decode(localRecognizer: OfflineRecognizer, samples: FloatArray): InputEvent {
        val stream = localRecognizer.createStream()
        val text = try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            localRecognizer.decode(stream)
            localRecognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }

        return if (text.isBlank()) InputEvent.None else InputEvent.Final(listOf(text to 1.0f))
    }

    fun releaseWhenIdle() {
        val resources = synchronized(lock) {
            if (destroyed.get() || recognizer == null || request != null ||
                listeningJob != null || operationsJob != null) return
            val loaded = vad to recognizer
            vad = null
            recognizer = null
            _uiState.value = SttState.NotLoaded
            loaded
        }
        resources.first?.release()
        resources.second?.release()
    }

    override fun stopListening() {
        val current = synchronized(lock) { request } ?: return
        endRequest(current.listener, cancel = false)
    }

    fun endRequest(owner: (InputEvent) -> Unit, cancel: Boolean) {
        val pending = synchronized(lock) {
            val current = request ?: return
            if (current.listener !== owner) return
            if (cancel) current.cancelled = true else current.finish = true
            if (recordingRequest === current) interruptReadLocked()
            if (cancel || listeningJob == null) {
                request = null
                current
            } else null
        }
        if (!cancel) pending?.listener?.invoke(InputEvent.None)
    }

    private fun interruptReadLocked() {
        // Unblock read(). Only the recording worker releases the handle.
        try {
            audioRecord?.stop()
        } catch (_: IllegalStateException) {
            // The recorder can already be stopped.
        }
    }

    private fun cleanupLegacyArchiveArtifacts() {
        File(modelDir, LEGACY_ARCHIVE_FILE_NAME).delete()
        File(modelDir, LEGACY_ARCHIVE_FILE_NAME + ".url.txt").delete()
        File(modelDir, MODEL_FILE_NAME + ".extracting").delete()
        File(modelDir, TOKENS_FILE_NAME + ".extracting").delete()
    }

    private fun releaseModels() {
        val resources = synchronized(lock) {
            Pair(vad.also { vad = null }, recognizer.also { recognizer = null })
        }
        resources.first?.release()
        resources.second?.release()
    }

    override suspend fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        val interrupted = synchronized(lock) {
            request.also {
                it?.cancelled = true
                request = null
                interruptReadLocked()
            }
        }
        interrupted?.listener?.invoke(InputEvent.Error(IOException("Speech input device was replaced")))
        synchronized(lock) { listeningJob }?.join()

        val operation = synchronized(lock) { operationsJob }
        operation?.cancelAndJoin()

        releaseModels()
        scope.cancel()
        _uiState.value = SttState.NotInitialized
    }

    companion object {
        private const val MODEL_DIR_NAME = "parakeet-110m-int8"
        private const val MODEL_FILE_NAME = "model.int8.onnx"
        private const val TOKENS_FILE_NAME = "tokens.txt"
        private const val VAD_FILE_NAME = "silero_vad.onnx"
        private const val LEGACY_ARCHIVE_FILE_NAME = "parakeet-110m-int8.tar.bz2"

        private const val OFFICIAL_RELEASE =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
        private const val MODEL_RELEASE_BASE =
            "https://github.com/angelcode1/dicio-android/releases/download/parakeet-110m-int8-v1"
        private const val MODEL_URL = "$MODEL_RELEASE_BASE/model.int8.onnx"
        private const val TOKENS_URL = "$MODEL_RELEASE_BASE/tokens.txt"
        private const val VAD_URL = "$MODEL_RELEASE_BASE/silero_vad.onnx"

        private const val MODEL_SHA256 =
            "9177a9146cf32ee0cc8152276ef95116f312018d316be37ccf57f7efea81fc1a"
        private const val TOKENS_SHA256 =
            "450e56bd2f036fe5b6aa821865838cc5aa9d8b0106134ce9a9ba0664abe6cd10"
        private const val VAD_SHA256 =
            "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"

        private const val SAMPLE_RATE = 16000
        private const val FEATURE_DIM = 80
        private const val AUDIO_CHUNK_SAMPLES = 512
        private const val ASR_THREADS = 2
        private const val VAD_THREADS = 1
        private const val VAD_THRESHOLD = 0.5f
        private const val VAD_MIN_SILENCE_SECONDS = 0.6f
        private const val VAD_MIN_SPEECH_SECONDS = 0.15f
        private const val VAD_MAX_SPEECH_SECONDS = 8.0f
        private const val NO_SPEECH_TIMEOUT_MS = 6000L
        private const val MAX_LISTENING_MS = 12000L
        private const val HASH_BUFFER_BYTES = 1024 * 1024

        private val TAG = ParakeetInputDevice::class.simpleName
    }
}