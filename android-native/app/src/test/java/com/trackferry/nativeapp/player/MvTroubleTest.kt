package com.trackferry.nativeapp.player

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.net.ConnectException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MvTroubleTest {
    private fun of(code: Int, cause: Throwable? = null) = ExoMvPlayer.troubleOf(PlaybackException("x", cause, code))
    private fun status(code: Int) =
        HttpDataSource.InvalidResponseCodeException(code, null, null, emptyMap(), DataSpec.Builder().setUri("http://demo.invalid/1").build(), ByteArray(0))

    @Test
    fun eachKindOfFailureHasItsOwnExplanation() {
        val http = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        assertEquals(MvTrouble.GONE, of(http, status(404)))
        assertEquals(MvTrouble.OFFLINE, of(http, status(502)))
        assertEquals(MvTrouble.OFFLINE, of(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, IOException(ConnectException())))
        assertEquals(MvTrouble.CUT, of(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, IOException("unexpected end")))
        assertEquals(MvTrouble.UNDECODABLE, of(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        assertEquals(MvTrouble.UNDECODABLE, of(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED))
        assertEquals(MvTrouble.STOPPED, of(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED))
    }
}
