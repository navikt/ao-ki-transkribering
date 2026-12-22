package no.nav.transkriberit.prompts

import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.test.assertEquals

/** Released definitions are never edited; a changed prompt gets a new version and a new line here. */
class PromptChecksumTest {
    private val released = mapOf(
        "avtaler_0_1.toml" to "6b297736ca7fcfe98d34e8cd0c4e5046190c8bf5dbd2412d618b33203628bd6b",
        "basis_0_4.toml" to "0a2728864f31f07acd4f2d6102d5231ad6308a60d2484a5f4c809f01640a60b1",
        "generell_0_4.toml" to "4d4b0ad47ef8a57659f873b9df1519d8557318593acb858336e8adb224806b3e",
        "kvalitetssjekk_0_1.toml" to "acc1d8e6d7b69652bf235254f219bbc3f46686240b5b622b71c463a09ca23793",
        "meeting_fragments_0_1.toml" to "ee29fce195aba8a2bcdc50f60c1441d86bc8fa15b3f5c68207dfdaffca161906",
        "rullerende_referat_0_1.toml" to "f1b9a3100441ae9d4cc3f55899ac69e08b14267767b9e45c260e6b807c809a20",
        "sammendrag_0_1.toml" to "aa09516bf8e2b3bfc6d607ff824670b6bae181c8710802f996c41bb8396a13e8",
        "source_processing_0_1.toml" to "1e2a4d6bd0fc2353dc5ac9e9593e29564742da184dd47eb86239e5c665bc3e0b",
        "utfyllende_0_4.toml" to "aacf45c18db9cc75ac09b114ea2c99546cacbae2005224ddddcc74969cbd5593",
    )

    @Test
    fun `released prompt definitions are unchanged`() {
        val actual = Path.of("..", "prompts").listDirectoryEntries("*.toml").associate {
            it.name to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(it.readBytes()))
        }
        assertEquals(released, actual)
    }
}
