package no.nav.transkriberit.prompts

import tools.jackson.dataformat.toml.TomlMapper

/**
 * Released prompt definitions from the shared prompts/ directory, packaged into the jar.
 * Validation mirrors worker/prompts/versions so a malformed definition fails at startup.
 */
object PromptDefinitions {
    private val mapper = TomlMapper()
    private val validName = Regex("[A-Za-z_][A-Za-z0-9_]*")

    fun load(name: String): Map<String, Any?> {
        require(validName.matches(name)) { "Invalid prompt definition name" }
        val source = javaClass.getResourceAsStream("/prompts/$name.toml")
            ?: throw IllegalArgumentException("Unknown prompt definition $name")
        @Suppress("UNCHECKED_CAST")
        val data = source.use { mapper.readValue(it, Map::class.java) as Map<String, Any?> }
        validate(name, data)
        return data
    }

    fun validate(name: String, data: Map<String, Any?>) {
        for (key in listOf("id", "title", "version", "mode")) {
            require((data[key] as? String)?.isNotBlank() == true) { "Invalid $key in prompt definition $name" }
        }
        require(data["id"] == name) { "Prompt definition ID does not match filename: $name" }
        for (key in listOf("system_prompt", "user_prompt")) {
            require(key !in data || data[key] is String) { "Invalid $key in prompt definition $name" }
        }
        if ("max_tokens" in data) {
            val maxTokens = data["max_tokens"]
            require((maxTokens is Int || maxTokens is Long) && (maxTokens as Number).toLong() > 0) {
                "Invalid max_tokens in prompt definition $name"
            }
        }
        if ("repeat_penalty" in data) {
            val penalty = (data["repeat_penalty"] as? Number)?.toDouble()
            require(penalty != null && penalty.isFinite() && penalty in 1.0..2.0) {
                "Invalid repeat_penalty in prompt definition $name"
            }
        }
        require("texts" in data || ("system_prompt" in data && "user_prompt" in data)) {
            "Missing prompt text in definition $name"
        }
        if ("texts" in data) {
            val texts = data["texts"]
            require(texts is Map<*, *> && texts.values.all { it is String }) {
                "Invalid text fragments in prompt definition $name"
            }
        }
    }
}

data class PromptVersion(
    val id: String,
    val title: String,
    val version: String,
    val mode: String,
    val model: String,
    val cloudModel: String,
    val temperature: Double,
    val topP: Double,
    val numCtx: Int,
    val maxTokens: Int,
    val systemPrompt: String,
    val userPrompt: String,
    val basedOn: String? = null,
    val repeatPenalty: Double? = null,
) {
    fun metadata(): Map<String, String> = buildMap {
        put("id", id)
        put("title", title)
        put("version", version)
        put("mode", mode)
        if (!basedOn.isNullOrEmpty()) put("based_on", basedOn)
    }

    companion object {
        fun load(name: String): PromptVersion {
            val data = PromptDefinitions.load(name)
            fun text(key: String) = data[key] as? String ?: error("Missing $key in prompt definition $name")
            fun number(key: String) = data[key] as? Number ?: error("Missing $key in prompt definition $name")
            return PromptVersion(
                id = text("id"),
                title = text("title"),
                version = text("version"),
                mode = text("mode"),
                model = text("model"),
                cloudModel = text("cloud_model"),
                temperature = number("temperature").toDouble(),
                topP = number("top_p").toDouble(),
                numCtx = number("num_ctx").toInt(),
                maxTokens = number("max_tokens").toInt(),
                systemPrompt = text("system_prompt"),
                userPrompt = text("user_prompt"),
                basedOn = data["based_on"] as? String,
                repeatPenalty = (data["repeat_penalty"] as? Number)?.toDouble(),
            )
        }
    }
}
