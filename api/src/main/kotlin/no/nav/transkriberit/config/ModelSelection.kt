package no.nav.transkriberit.config

/** Bound website choices to the configured backend and supported cloud aliases. */
object ModelSelection {
    private val transcriptionAlternatives = listOf("nordlyd-qwen06b-preview", "nb-whisper-large", "nb-whisper-small")
    private val summaryAlternatives = listOf("borealis-12b", "borealis-4b")

    fun transcriptionModels(default: String): List<String> =
        (listOf(default) + if (default in transcriptionAlternatives) transcriptionAlternatives else emptyList()).distinct()

    fun summaryModels(backend: String, default: String): List<String> =
        (listOf(default) + if (backend == "openai" && default in summaryAlternatives) summaryAlternatives else emptyList()).distinct()

    /** The requested model, or the default when none was given; throws on a choice outside [choices]. */
    fun resolve(value: String?, choices: List<String>): String {
        if (value == null) return choices[0]
        require(value in choices) { "Modellvalget er ikke tilgjengelig med dette oppsettet" }
        return value
    }
}
