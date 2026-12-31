package com.streamvault.feature.playback.cast

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.RandomAccessFile
import org.junit.Test

class MatroskaCastSubtitlesTest {
    @Test
    fun `extracts Dutch UTF8 text and duration without audio video bytes`() {
        val video = elem(0xAEL, elem(0xD7L, byteArrayOf(1)) + elem(0x83L, byteArrayOf(1)))
        val subtitles = elem(0xAEL,
            elem(0xD7L, byteArrayOf(2)) + elem(0x83L, byteArrayOf(17)) +
            elem(0x86L, "S_TEXT/UTF8".toByteArray()) + elem(0x22B59CL, "dut".toByteArray()))
        val tracks = elem(0x1654AE6BL, video + subtitles)
        val block = elem(0xA1L, byteArrayOf(0x82.toByte(), 0, 100, 0) + "Hallo <Frankie>".toByteArray())
        val cluster = elem(0x1F43B675L, elem(0xE7L, byteArrayOf(0x03, 0xE8.toByte())) +
            elem(0xA3L, byteArrayOf(0x81.toByte(), 0, 0, 0) + ByteArray(12)) +
            elem(0xA0L, block + elem(0x9BL, byteArrayOf(0x07, 0xD0.toByte()))))
        val file = elem(0x1A45DFA3L, byteArrayOf()) + elem(0x18538067L, tracks + cluster)
        withFile(file) { channel, length ->
            val result = MatroskaCastSubtitles.read(channel, 0, length) { false }
            assertThat(result).hasSize(1)
            assertThat(result.single().track.language).isEqualTo("dut")
            assertThat(result.single().webVtt).contains("00:00:01.100 --> 00:00:03.100")
            assertThat(result.single().webVtt).contains("Hallo &lt;Frankie&gt;")
        }
    }

    @Test
    fun `invalid and cancelled input yields no subtitle track`() {
        withFile(ByteArray(12)) { channel, length ->
            assertThat(MatroskaCastSubtitles.read(channel, 0, length) { false }).isEmpty()
        }
        val file = elem(0x1A45DFA3L, byteArrayOf()) + elem(0x18538067L, byteArrayOf())
        withFile(file) { channel, length ->
            assertThat(MatroskaCastSubtitles.read(channel, 0, length) { true }).isEmpty()
        }
    }

    private fun elem(id: Long, payload: ByteArray): ByteArray {
        val idBytes = (3 downTo 0).map { ((id shr (it * 8)) and 255).toByte() }
            .dropWhile { it == 0.toByte() }.toByteArray()
        val size = payload.size
        val length = if (size < 127) byteArrayOf((0x80 or size).toByte())
            else byteArrayOf((0x40 or (size shr 8)).toByte(), size.toByte())
        return idBytes + length + payload
    }

    private fun withFile(bytes: ByteArray, block: (java.nio.channels.FileChannel, Long) -> Unit) {
        val file = File.createTempFile("cast-subtitles", ".mkv")
        try {
            file.writeBytes(bytes)
            RandomAccessFile(file, "r").use { block(it.channel, file.length()) }
        } finally {
            file.delete()
        }
    }
}
