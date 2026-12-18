package app.scribe

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder

/**
 * Encodes 16-bit mono PCM to AAC as it arrives and appends each frame to a
 * file straight away, in ADTS framing (see [Adts]).
 *
 * Every frame goes to the operating system the moment it is encoded, so the
 * file survives the app being killed or crashing with at most the last
 * fraction of a second missing; it is also synced to storage every
 * [SYNC_MS], which covers the battery running out. Nothing is held back
 * until the end, which is how recordings used to be lost.
 */
class AdtsAacWriter(file: File, private val sampleRate: Int, bitRate: Int) : Closeable {

    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val out = FileOutputStream(file, true)
    private val info = MediaCodec.BufferInfo()
    private var lastSync = System.currentTimeMillis()
    private var closed = false

    /** Samples handed to the encoder so far. */
    var samples = 0L
        private set

    /** Bytes written to the file so far. */
    var bytes = 0L
        private set

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            runCatching { codec.release() }
            runCatching { out.close() }
            throw e
        }
    }

    val durationMs: Long get() = samples * 1000 / sampleRate

    fun write(pcm: ShortArray, n: Int) {
        var off = 0
        var stalls = 0
        while (off < n) {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx < 0) {
                // No room: take finished frames out, then try again.
                drain(false)
                if (++stalls > 200) throw IllegalStateException("The audio encoder stopped accepting input.")
                continue
            }
            val buf = codec.getInputBuffer(idx) ?: continue
            buf.clear()
            buf.order(ByteOrder.nativeOrder())
            val count = minOf(buf.remaining() / 2, n - off)
            for (i in 0 until count) buf.putShort(pcm[off + i])
            codec.queueInputBuffer(idx, 0, count * 2, samples * 1_000_000L / sampleRate, 0)
            samples += count
            off += count
            drain(false)
        }
        val now = System.currentTimeMillis()
        if (now - lastSync >= SYNC_MS) {
            runCatching { out.flush(); out.fd.sync() }
            lastSync = now
        }
    }

    private fun drain(endOfStream: Boolean) {
        var waits = 0
        while (true) {
            val o = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                o == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++waits > 300) return
                }
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {}
                o >= 0 -> {
                    val b = codec.getOutputBuffer(o)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (b != null && info.size > 0 && !config) {
                        val frame = ByteArray(info.size)
                        b.position(info.offset)
                        b.get(frame, 0, info.size)
                        // Header and frame in one write, so a kill cannot split them.
                        out.write(Adts.header(info.size, sampleRate, 1) + frame)
                        bytes += info.size + 7
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** Flushes what is left in the encoder and closes the file. */
    override fun close() {
        if (closed) return
        closed = true
        try {
            val idx = codec.dequeueInputBuffer(50_000)
            if (idx >= 0) {
                codec.queueInputBuffer(idx, 0, 0, samples * 1_000_000L / sampleRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drain(true)
            }
        } catch (e: Exception) {
            Diag.log("record", "encoder flush: ${e.message}")
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { out.flush(); out.fd.sync() }
            runCatching { out.close() }
        }
    }

    companion object {
        const val SYNC_MS = 15_000L
        /** A little above the old 24 kbps: whole lectures, worth the margin. About 15 MB an hour. */
        const val BIT_RATE = 32_000
    }
}
