@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hhst.youtubelite.player.datasource

import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.MediaSource
import com.hhst.youtubelite.extractor.Format
import com.hhst.youtubelite.extractor.MediaProtocol
import com.hhst.youtubelite.extractor.MediaRange
import com.hhst.youtubelite.extractor.MediaRequestPlan
import com.hhst.youtubelite.extractor.Metadata
import com.hhst.youtubelite.extractor.Stream
import com.hhst.youtubelite.extractor.StreamClient
import com.hhst.youtubelite.extractor.WebAccount
import com.hhst.youtubelite.extractor.YoutubeWebSession
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

class MediaSourceResolverTest {

    private val unusedFactory = DataSource.Factory { throw AssertionError("data source must not open") }
    private val stubSource = Proxy.newProxyInstance(
        MediaSource::class.java.classLoader,
        arrayOf(MediaSource::class.java),
    ) { _, _, _ -> null } as MediaSource

    private val sourceBuilder = object : ResolverSourceBuilder {
        override fun adaptive(videos: List<Format>, audio: Format): MediaSource = stubSource
    }

    private val resolver = MediaSourceResolver(
        PlayerDataSource(unusedFactory, unusedFactory, unusedFactory, unusedFactory),
        sourceBuilder,
    )

    private val session = YoutubeWebSession(
        "test", WebAccount.ANONYMOUS, 0, null, null, null,
        "visitor", "browser-UA", 0, null, "test", JsonObject(emptyMap()), { "" },
    )

    private val metadata = Metadata(id = "test", duration = 60)

    @Before
    fun setDecoderSupport() {
        CodecCapabilities.setDecodersForTest(mapOf("video/avc" to listOf(CodecCapabilities.Decoder(true) { true })))
    }

    @After
    fun tearDown() {
        CodecCapabilities.resetForTest()
    }

    private fun plan(client: StreamClient) =
        MediaRequestPlan(session, client, MediaProtocol.HTTPS, MediaRange.HEADER)

    private fun video(
        height: Int,
        client: String,
        planClient: StreamClient? = null,
    ): Format = Format(
        url = "https://gv/videoplayback?id=v$height&c=$client&itag=$height",
        itag = height,
        height = height,
        width = height * 16 / 9,
        bitrate = height * 1_000,
        fps = 30,
        codec = "avc1",
        container = "MP4",
        videoOnly = true,
        audioOnly = false,
        mimeType = "video/mp4",
        initStart = 0, initEnd = 99,
        indexStart = 100, indexEnd = 199,
        approxDurationMs = 60_000,
        requestPlan = planClient?.let(::plan),
    )

    private fun audio(client: String, planClient: StreamClient? = null): Format = Format(
        url = "https://gv/videoplayback?itag=140&c=$client",
        itag = 140,
        audioOnly = true,
        codec = "mp4a.40.2",
        container = "M4A",
        mimeType = "audio/mp4",
        bitrate = 128_000,
        initStart = 0, initEnd = 99,
        indexStart = 100, indexEnd = 199,
        approxDurationMs = 60_000,
        requestPlan = planClient?.let(::plan),
    )

    @Test
    fun androidVrAdaptiveIsSkippedWhenStableFormatExists() {
        val stream = Stream().apply {
            formats = listOf(
                video(2160, "ANDROID_VR"),
                audio("ANDROID_VR"),
                video(720, "TVHTML5"),
                audio("TVHTML5"),
            )
        }
        val resolved = resolver.resolve(stream, metadata)

        assertEquals("TVHTML5", StreamSelection.streamingClient(resolved.videoFormat!!.url))
        assertEquals("TVHTML5", StreamSelection.streamingClient(resolved.audioFormat!!.url))
        assertEquals(listOf(720), resolved.videoFormats.map { it.height })
        assertTrue(resolved.videoFormats.none { StreamSelection.isAndroidVr(it) })
    }

    @Test
    fun androidVrAdaptiveIsSkippedWhenStablePlannedFormatExists() {
        val stream = Stream().apply {
            formats = listOf(
                video(2160, "ANDROID", StreamClient.ANDROID_VR),
                audio("ANDROID", StreamClient.ANDROID_VR),
                video(1080, "VISIONOS", StreamClient.VISIONOS),
                audio("VISIONOS", StreamClient.VISIONOS),
            )
        }
        val resolved = resolver.resolve(stream, metadata)

        assertEquals("VISIONOS", StreamSelection.streamingClient(resolved.videoFormat!!.url))
        assertEquals("VISIONOS", StreamSelection.streamingClient(resolved.audioFormat!!.url))
        assertEquals(listOf(1080), resolved.videoFormats.map { it.height })
        assertTrue(resolved.videoFormats.none { it.requestPlan?.client == StreamClient.ANDROID_VR })
    }

    @Test
    fun androidVrAdaptiveIsChosenWhenOnlyVrFormatsExist() {
        val stream = Stream().apply {
            formats = listOf(
                video(2160, "ANDROID", StreamClient.ANDROID_VR),
                audio("ANDROID", StreamClient.ANDROID_VR),
            )
        }
        val resolved = resolver.resolve(stream, metadata)

        assertEquals(StreamClient.ANDROID_VR, resolved.videoFormat!!.requestPlan?.client)
        assertEquals(StreamClient.ANDROID_VR, resolved.audioFormat!!.requestPlan?.client)
        assertEquals(listOf(2160), resolved.videoFormats.map { it.height })
    }

    @Test
    fun androidVrAdaptiveIsChosenWhenOnlyVrFormatsExistWithoutPlans() {
        val stream = Stream().apply {
            formats = listOf(
                video(2160, "ANDROID_VR"),
                audio("ANDROID_VR"),
            )
        }
        val resolved = resolver.resolve(stream, metadata)

        assertEquals("ANDROID_VR", StreamSelection.streamingClient(resolved.videoFormat!!.url))
        assertEquals("ANDROID_VR", StreamSelection.streamingClient(resolved.audioFormat!!.url))
        assertEquals(listOf(2160), resolved.videoFormats.map { it.height })
    }
}
