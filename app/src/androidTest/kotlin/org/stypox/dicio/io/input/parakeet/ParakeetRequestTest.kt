package org.stypox.dicio.io.input.parakeet

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.stypox.dicio.io.input.InputEvent

class ParakeetRequestTest {
    @Test fun cancellingDuringDownloadPreservesTheNextRequest() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "parakeet-test").toFile()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = root
            override fun getNoBackupFilesDir(): File = root
        }
        val downloading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor {
            downloading.countDown()
            release.await(10, SECONDS)
            throw IOException("Test download failed")
        }.build()
        val device = ParakeetInputDevice(context, client)
        val cancelled = LinkedBlockingQueue<InputEvent>()
        val active = LinkedBlockingQueue<InputEvent>()
        val first: (InputEvent) -> Unit = { cancelled.add(it) }
        val second: (InputEvent) -> Unit = { active.add(it) }
        try {
            assertTrue(device.tryLoad(first))
            assertTrue(downloading.await(10, SECONDS))
            assertFalse(device.tryLoad(second))
            device.endRequest(first, cancel = true)
            assertTrue(device.tryLoad(second))
            device.endRequest(first, cancel = true)
            release.countDown()
            assertTrue(active.poll(10, SECONDS) is InputEvent.Error)
            assertTrue(cancelled.isEmpty())
            assertTrue(device.tryLoad(second))
            assertTrue(active.poll(10, SECONDS) is InputEvent.Error)
            assertEquals(0, active.size)
        } finally {
            release.countDown()
            runBlocking { device.destroy() }
            root.deleteRecursively()
        }
    }
}
