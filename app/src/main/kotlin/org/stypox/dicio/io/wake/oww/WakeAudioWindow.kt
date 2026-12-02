package org.stypox.dicio.io.wake.oww

/** The v0.5.1 mel model expects float-valued PCM16 and 30 ms of preceding audio. */
internal class WakeAudioWindow {
    val samples = FloatArray(OVERLAP_SAMPLES + FRAME_SAMPLES)

    fun append(pcm: ShortArray) {
        require(pcm.size == FRAME_SAMPLES)
        samples.copyInto(samples, 0, FRAME_SAMPLES, samples.size)
        for (i in pcm.indices) samples[OVERLAP_SAMPLES + i] = pcm[i].toFloat()
    }

    companion object {
        const val FRAME_SAMPLES = 1280
        private const val OVERLAP_SAMPLES = 480
    }
}
