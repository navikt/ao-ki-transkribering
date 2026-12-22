package no.nav.transkriberit.llm

import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.prompts.PromptCatalog
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals

/** Replays the Python recordings in tests/golden: the port must send the same requests and emit the same events. */
class GoldenSummaryTest {
    private val golden = Path.of("..", "tests", "golden")
    private val mapper = JsonMapper.builder().build()
    private val catalog = PromptCatalog()
    private val logic = SummaryLogic(catalog, Settings.from(emptyMap<String, String>()::get))
    private val counter = TokenCounter { system, user, _ -> (Py.len(system) + Py.len(user)) / 4 }
    private val defaults = LlmLimits("openai", 8192, 256)

    private fun load(name: String): JsonNode = mapper.readTree(golden.resolve("$name.json").readText())

    private fun items(node: JsonNode): List<JsonNode> = (0 until node.size()).map { node[it] }

    private fun transcript(fixture: JsonNode) = golden.resolve(fixture["transcript"].asString()).readText()

    /** Key order and number formatting differ between Python and Jackson; the values must not. */
    private fun normalise(node: JsonNode): JsonNode = when {
        node.isObject -> JsonNodeFactory.instance.objectNode().also { out ->
            node.properties().sortedBy { it.key }.forEach { (key, value) -> out.set(key, normalise(value)) }
        }
        node.isArray -> JsonNodeFactory.instance.arrayNode().also { out -> node.forEach { out.add(normalise(it)) } }
        node.isNumber -> JsonNodeFactory.instance.numberNode(node.decimalValue().stripTrailingZeros())
        else -> node
    }

    private inner class Replay(private val exchanges: JsonNode) : ModelCall {
        var position = 0

        override fun call(system: String, user: String, model: String?, options: CallOptions): String {
            check(position < exchanges.size()) { "The engine made more model calls than were recorded" }
            val expected = exchanges[position]
            assertEquals(expected["system"].asString(), system, "system prompt of call $position")
            assertEquals(expected["user"].asString(), user, "user prompt of call $position")
            assertEquals(expected["model"].takeUnless { it.isNull }?.asString(), model, "model of call $position")
            assertEquals(normalise(expected["options"]), normalise(mapper.valueToTree(options.toMap())), "options of call $position")
            position += 1
            return expected["reply"].asString()
        }

        fun finished() = assertEquals(exchanges.size(), position, "The engine made fewer model calls than were recorded")
    }

    private fun events(fixture: JsonNode, run: (ModelCall, Emit) -> Unit) {
        val replay = Replay(fixture["exchanges"])
        val events = mutableListOf<Map<String, Any?>>()
        run(replay) { events += it.toMap() }
        replay.finished()
        assertEquals(normalise(fixture["events"]), normalise(mapper.valueToTree(events)))
    }

    private fun request(fixture: JsonNode, text: String): SummaryRequest {
        val body = (fixture["request"]?.deepCopy() ?: JsonNodeFactory.instance.objectNode()) as tools.jackson.databind.node.ObjectNode
        body.put("transkripsjon", text)
        return logic.parse(mapper.writeValueAsString(body))
    }

    private fun builder(action: String, request: SummaryRequest): PromptBuilder =
        { text -> logic.prompt(catalog.actions.getValue(action), request.copy(transkripsjon = text)).let { it.first to it.second } }

    @Test
    fun `long transcript chunking matches recording`() {
        val fixture = load("long_transcript")
        events(fixture) { call, emit ->
            LongTranscript(defaults).generate(transcript(fixture), builder("referat", SummaryRequest("")), null, call,
                fixture["max_tokens"].asInt(), counter, fixture["context_tokens"].asInt(), emit)
        }
    }

    @Test
    fun `compact extraction matches recording`() {
        val fixture = load("compact_extract")
        val request = request(fixture, "")
        events(fixture) { call, emit ->
            CompactSummary(LlmLimits("openai", fixture["num_ctx"].asInt(), 256)).generate(transcript(fixture),
                builder("referat", request), null, call, counter, fixture["max_tokens"].asInt(), emit = emit)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["route_referat_basis", "route_rullerende_egendefinert", "route_avtaler"])
    fun `route matches recording`(name: String) {
        val fixture = load(name)
        val request = request(fixture, transcript(fixture))
        events(fixture) { call, emit ->
            logic.events(catalog.actions.getValue(fixture["action"].asString()), request, call, counter, defaults, emit)
        }
    }

    @Test
    fun `text vectors match recording`() {
        val vectors = load("text_vectors")
        for (case in vectors["sentences"]) {
            assertEquals(items(case["output"]).map { it.asString() }, SentenceSplitter.split(case["input"].asString()), case["input"].asString())
        }
        for (case in vectors["normalise"]) {
            assertEquals(case["output"].asString(), Normalization.toBokmal(case["input"].asString()), case["input"].asString())
        }
        for (case in vectors["guard"]) {
            assertEquals(case["output"].asString(),
                SummaryAssignments.guard(case["source"].asString(), case["draft"].asString(), case["comprehensive"].asBoolean()),
                case["draft"].asString())
        }
        for (case in vectors["remove_unsupported"]) {
            assertEquals(case["output"].asString(),
                Grounding.removeUnsupported(case["draft"].asString(), items(case["issues"]).map { it["claim"].asString() }),
                case["draft"].asString())
        }
        for (case in vectors["split_text"]) {
            assertEquals(items(case["output"]).map { it.asString() }, splitText(case["text"].asString(), case["limit"].asInt()),
                case["text"].asString())
        }
    }
}
