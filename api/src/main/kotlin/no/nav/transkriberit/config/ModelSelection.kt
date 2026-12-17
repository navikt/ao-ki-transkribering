package no.nav.transkriberit.config

/** Bound website choices to the configured backend and supported cloud aliases. */
object ModelSelection {
    private val transcriptionAlternatives = listOf("nordlyd-qwen06b-preview", "nb-whisper-large", "nb-whisper-small")
    private val summaryAlternatives = listOf("borealis-12b", "borealis-4b")

    fun transcriptionModels(default: String): List<String> =
        (listOf(default) + if (default in transcriptionAlternatives) transcriptionAlternatives else emptyList()).distinct()

    fun summaryModels(backend: String, default: String): List<String> =
        (listOf(default) + if (backend == "openai" && default in summaryAlternatives) summaryAlternatives else emptyList()).distinct()
}
