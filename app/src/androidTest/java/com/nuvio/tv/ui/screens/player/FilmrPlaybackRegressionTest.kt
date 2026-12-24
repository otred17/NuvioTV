package com.nuvio.tv.ui.screens.player

import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Exercises Filmr's actual media-source factory and bundled Media3 player.
 * The generated fixture is mandatory; the external HTTPS case needs a test URL.
 * A fixture pass does not imply that any website or external server works.
 */
@RunWith(AndroidJUnit4::class)
class FilmrPlaybackRegressionTest {
    @Test
    fun rendersPackagedFixture() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val fixture = File(instrumentation.targetContext.cacheDir, "filmr-playback-fixture.mp4")
        try {
            instrumentation.context.assets.open("filmr-playback-fixture.mp4").use { source ->
                fixture.outputStream().use { source.copyTo(it) }
            }
            playAndAssert(Uri.fromFile(fixture).toString(), emptyMap(), null)
        } finally {
            fixture.delete()
        }
    }

    internal fun playAndAssert(url: String, headers: Map<String, String>, mime: String?) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val firstFrame = AtomicBoolean(false)
        val failure = AtomicReference<String?>(null)
        var player: ExoPlayer? = null
        var texture: SurfaceTexture? = null
        var surface: Surface? = null
        try {
            instrumentation.runOnMainSync {
                val t = SurfaceTexture(false)
                texture = t
                val output = Surface(t)
                surface = output
                val p = ExoPlayer.Builder(context).build()
                player = p
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, true).build()
                p.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { firstFrame.set(true) }
                    override fun onPlayerError(error: PlaybackException) {
                        failure.set(error.errorCodeName)
                    }
                })
                p.setVideoSurface(output)
                p.setMediaSource(PlayerMediaSourceFactory(context).createMediaSource(
                    context = context, url = url, headers = headers, mimeTypeOverride = mime
                ))
                p.prepare()
                p.play()
            }
            val deadline = SystemClock.elapsedRealtime() + 60_000
            var advanced = false
            var rendered = 0
            var positionMs = 0L
            while (SystemClock.elapsedRealtime() < deadline && failure.get() == null) {
                instrumentation.runOnMainSync {
                    val p = player
                    if (p != null) {
                        val counters = p.videoDecoderCounters
                        counters?.ensureUpdated()
                        rendered = counters?.renderedOutputBufferCount ?: 0
                        positionMs = p.currentPosition
                        advanced = firstFrame.get() && positionMs >= 3_000 && rendered >= 10 &&
                            p.videoSize.width > 0 && p.playbackState == Player.STATE_READY
                    }
                }
                if (advanced) break
                SystemClock.sleep(200)
            }
            assertTrue("No verified playback progress. Frames=$rendered positionMs=$positionMs error=" + (failure.get() ?: "none"), advanced)
        } finally {
            instrumentation.runOnMainSync {
                player?.release()
                surface?.release()
                texture?.release()
            }
        }
    }
}
