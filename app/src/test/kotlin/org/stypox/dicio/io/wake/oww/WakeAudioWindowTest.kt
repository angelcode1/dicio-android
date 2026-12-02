package org.stypox.dicio.io.wake.oww

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class WakeAudioWindowTest : StringSpec({
    "mel input retains PCM16 amplitude and exactly 480 samples across 80 ms frames" {
        val window = WakeAudioWindow()
        val first = ShortArray(1280) { (it - 800).toShort() }
        val next = ShortArray(1280) { if (it % 2 == 0) Short.MIN_VALUE else Short.MAX_VALUE }
        window.append(first)
        window.samples.take(480) shouldBe List(480) { 0f }
        window.append(next)
        window.samples.size shouldBe 1760
        window.samples.take(480) shouldBe first.takeLast(480).map { it.toFloat() }
        window.samples.drop(480) shouldBe next.map { it.toFloat() }
    }
})
