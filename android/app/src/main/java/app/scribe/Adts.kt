package app.scribe

import java.io.File
import java.io.RandomAccessFile

/**
 * AAC in ADTS framing: every frame carries its own 7-byte header, so a file
 * cut off at any point — the app killed, the phone out of battery — is still
 * readable up to its last complete frame. An .m4a, by contrast, is unreadable
 * until it is finished, which is why recordings are written this way.
 *
 * Nothing here touches Android, so it is tested on a desktop JVM.
 */
object Adts {
    private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    /** Samples per AAC-LC frame. */
    const val FRAME_SAMPLES = 1024

    fun rateIndex(sampleRate: Int): Int = RATES.indexOf(sampleRate).also {
        require(it >= 0) { "ADTS has no index for $sampleRate Hz" }
    }

    /** The header for one AAC-LC frame of [payloadLength] bytes. */
    fun header(payloadLength: Int, sampleRate: Int, channels: Int): ByteArray {
        val len = payloadLength + 7
        val freq = rateIndex(sampleRate)
        val profile = 1   // AAC LC, written as object type minus one
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(),                                                       // MPEG-4, layer 0, no CRC
            ((profile shl 6) or (freq shl 2) or ((channels shr 2) and 1)).toByte(),
            (((channels and 3) shl 6) or ((len shr 11) and 3)).toByte(),
            ((len shr 3) and 0xFF).toByte(),
            (((len and 7) shl 5) or 0x1F).toByte(),                              // buffer fullness 0x7FF
            0xFC.toByte(),                                                       // one raw data block
        )
    }

    /**
     * Counts the complete frames in a file, stopping at the first damaged or
     * cut-off one. @return frames and the byte length they cover.
     */
    fun scan(file: File): Pair<Long, Long> {
        if (!file.exists()) return 0L to 0L
        var frames = 0L
        var pos = 0L
        RandomAccessFile(file, "r").use { f ->
            val size = f.length()
            val h = ByteArray(7)
            while (pos + 7 <= size) {
                f.seek(pos)
                f.readFully(h)
                if (h[0] != 0xFF.toByte() || (h[1].toInt() and 0xF6) != 0xF0) break
                val len = ((h[3].toInt() and 3) shl 11) or ((h[4].toInt() and 0xFF) shl 3) or ((h[5].toInt() and 0xFF) ushr 5)
                if (len < 7 || pos + len > size) break
                pos += len
                frames++
            }
        }
        return frames to pos
    }

    /** How long a recording is, from its complete frames. */
    fun durationMs(file: File, sampleRate: Int): Long = scan(file).first * FRAME_SAMPLES * 1000 / sampleRate

    /** The sample rate a file was written at, from its first header; 0 if unreadable. */
    fun sampleRateOf(file: File): Int = runCatching {
        file.inputStream().use { s ->
            val h = ByteArray(3)
            if (s.read(h) < 3 || h[0] != 0xFF.toByte()) return@runCatching 0
            RATES.getOrElse((h[2].toInt() ushr 2) and 0xF) { 0 }
        }
    }.getOrDefault(0)

    /**
     * Cuts a damaged tail off, so the file ends on a complete frame. A decoder
     * meeting half a frame at the end of an interrupted recording may give up
     * on the whole file. @return the length kept.
     */
    fun trimToFrames(file: File): Long {
        val (_, good) = scan(file)
        if (file.exists() && good < file.length()) RandomAccessFile(file, "rw").use { it.setLength(good) }
        return good
    }
}
