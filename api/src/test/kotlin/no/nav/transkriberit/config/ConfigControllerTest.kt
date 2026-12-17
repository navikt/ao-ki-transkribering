package no.nav.transkriberit.config

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import kotlin.test.assertEquals

@SpringBootTest(properties = ["AUTH_REQUIRED=false", "LLM_BACKEND=openai", "LLM_MODELL=borealis-4b", "TRANSKRIPSJON_MODELL=nb-whisper-large"])
@AutoConfigureMockMvc
class ConfigControllerTest(@Autowired private val mvc: MockMvc) {

    @Test
    fun `lists the same model choices as the Python API`() {
        mvc.get("/api/config").andExpect {
            status { isOk() }
            content {
                json(
                    """
                    {"transcription": {"models": [{"id": "nb-whisper-large", "label": "NB-Whisper Large"},
                      {"id": "nordlyd-qwen06b-preview", "label": "Nordlyd Qwen 0.6B (preview)"},
                      {"id": "nb-whisper-small", "label": "NB-Whisper Small"}], "default": "nb-whisper-large", "locked": false},
                     "summary": {"models": [{"id": "borealis-4b", "label": "Borealis 4B"},
                      {"id": "borealis-12b", "label": "Borealis 12B"}], "default": "borealis-4b", "locked": false}}
                    """,
                    strict = true,
                )
            }
        }
    }

    @Test
    fun `an unknown model or a local backend locks the choice`() {
        assertEquals(listOf("local-asr"), ModelSelection.transcriptionModels("local-asr"))
        assertEquals(listOf("borealis-4b:latest"), ModelSelection.summaryModels("ollama", "borealis-4b:latest"))
        assertEquals(listOf("borealis-12b"), ModelSelection.summaryModels("ollama", "borealis-12b"))
    }

    @Test
    fun `unknown routes use the detail error shape`() {
        mvc.get("/api/finnes-ikke").andExpect {
            status { isNotFound() }
            content { json("""{"detail": "Not Found"}""", strict = true) }
        }
    }
}
