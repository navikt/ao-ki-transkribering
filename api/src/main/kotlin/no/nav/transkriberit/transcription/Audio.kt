package no.nav.transkriberit.transcription

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

const val MAX_AUDIO_SECONDS = 3 * 60 * 60

/** A user-facing problem with the uploaded file. The message is safe to show and to store on the job. */
class AudioFileException(message: String) : RuntimeException(message)

/** 16 kHz mono PCM16 WAV decoded to disk, read in sections so a three-hour upload never sits in memory. */
class DecodedAudio(private val file: RandomAccessFile, private val dataOffset: Long, val frames: Int) : AutoCloseable {
    fun read(start: Int, count: Int): FloatArray {
        val length = minOf(count, frames - start).coerceAtLeast(0)
        val bytes = ByteArray(length * 2)
        file.seek(dataOffset + start * 2L)
        file.readFully(bytes)
        val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(length) { shorts.get(it) / 32768f }
    }

    override fun close() = file.close()
}

/** Decodes any upload with ffmpeg, as shared/services/uploaded_audio.py does. */
object AudioDecoder {
    fun <T> decoded(source: Path, block: (DecodedAudio) -> T): T {
        val directory = Files.createTempDirectory(source.parent, "upload-")
        val target = directory.resolve("audio.wav")
        try {
            val process = try {
                ProcessBuilder(
                    "ffmpeg", "-nostdin", "-v", "error", "-protocol_whitelist", "file,pipe",
                    "-i", source.toString(), "-vn", "-ac", "1", "-ar", SAMPLE_RATE.toString(),
                    "-t", (MAX_AUDIO_SECONDS + 1).toString(), "-c:a", "pcm_s16le", target.toString(),
                ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            } catch (_: IOException) {
                throw AudioFileException("Lydkonvertering er ikke tilgjengelig på serveren.")
            }
            try {
                if (!process.waitFor(120, TimeUnit.SECONDS)) {
                    throw AudioFileException("Lydfilen tok for lang tid å klargjøre. Prøv en annen lydfil.")
                }
            } finally {
                if (process.isAlive) process.destroyForcibly().waitFor()
            }
            if (process.exitValue() != 0) throw AudioFileException("Lydfilen kunne ikke leses. Kontroller at filen kan spilles av.")
            return open(target).use { audio ->
                if (audio.frames > MAX_AUDIO_SECONDS * SAMPLE_RATE) throw AudioFileException("Lydfilen er lengre enn grensen på tre timer.")
                if (audio.frames == 0) throw AudioFileException("Lydfilen inneholder ingen lyd.")
                block(audio)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun open(path: Path): DecodedAudio {
        val file = RandomAccessFile(path.toFile(), "r")
        try {
            val header = ByteArray(12)
            file.readFully(header)
            if (String(header, 0, 4) != "RIFF" || String(header, 8, 4) != "WAVE") throw invalid()
            val chunk = ByteArray(8)
            while (file.filePointer + 8 <= file.length()) {
                file.readFully(chunk)
                val id = String(chunk, 0, 4)
                val size = ByteBuffer.wrap(chunk, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (id == "data") {
                    val available = minOf(size, file.length() - file.filePointer)
                    return DecodedAudio(file, file.filePointer, (available / 2).toInt())
                }
                file.seek(file.filePointer + size + (size and 1))
            }
            throw invalid()
        } catch (exception: Exception) {
            file.close()
            throw if (exception is AudioFileException) exception else invalid()
        }
    }

    private fun invalid() = AudioFileException("Lydfilen kunne ikke leses.")
}

/** Mono 16-bit WAV, clipped and truncated exactly like numpy's astype(int16) in Python. */
fun wav(pcm: FloatArray): ByteArray {
    val data = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    pcm.forEach { data.putShort((it.coerceIn(-1f, 1f) * 32767f).toInt().toShort()) }
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + pcm.size * 2); put("WAVE".toByteArray())
        put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(SAMPLE_RATE); putInt(SAMPLE_RATE * 2)
        putShort(2); putShort(16)
        put("data".toByteArray()); putInt(pcm.size * 2)
    }
    return ByteArrayOutputStream(44 + pcm.size * 2).apply { write(header.array()); write(data.array()) }.toByteArray()
}
