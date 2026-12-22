package no.nav.transkriberit.llm

/** Replaces known Nynorsk forms in model output with Bokmål, as worker/prompts/normalisering.py does. */
object Normalization {
    private val replacements = listOf(
        "ikkje" to "ikke", "ein" to "en", "eine" to "ene", "eit" to "et", "ho" to "hun", "dei" to "de",
        "deira" to "deres", "me" to "vi", "kva" to "hva", "noko" to "noe", "nokon" to "noen", "inga" to "ingen",
        "nokre" to "noen",
        "frå" to "fra", "hjå" to "hos", "på grunn av" to "på grunn av", "når" to "når",
        "vere" to "være", "gjere" to "gjøre", "seie" to "si", "seia" to "si", "sjå" to "se", "kome" to "komme",
        "gje" to "gi", "ta" to "ta", "søkje" to "søke", "ønskje" to "ønske", "trengje" to "trenge",
        "seier" to "sier", "gjer" to "gjør", "kjem" to "kommer", "veit" to "vet", "segjer" to "sier",
        "tenkjer" to "tenker", "søkjer" to "søker", "ønskjer" to "ønsker", "trengst" to "trengs",
        "treng" to "trenger", "møtest" to "møtes",
        "snakka" to "snakket", "jobba" to "jobbet", "arbeida" to "arbeidet", "handla" to "handlet",
        "avtala" to "avtalt", "opna" to "åpnet", "brukte" to "brukte",
        "trappast" to "trappes", "behøvast" to "behøves",
        "behandlinga" to "behandlingen", "utgreiinga" to "utredningen", "forskinga" to "forskningen",
        "vurderinga" to "vurderingen", "avtalinga" to "avtalen", "oldinga" to "holdingen", "samtala" to "samtalen",
        "tida" to "tiden", "rapporten" to "rapporten",
        "brukar" to "bruker", "brukarar" to "brukere", "brukaren" to "brukeren", "rettleiar" to "veileder",
        "rettleiarar" to "veiledere", "rettleiaren" to "veilederen", "tilskot" to "tilskudd", "høgare" to "høyere",
        "tilbodet" to "tilbudet", "noko å seie" to "noe å si", "noko" to "noe",
    ).map { (word, replacement) -> Py.regex("\\b$word\\b", Py.IGNORE_CASE) to replacement }

    private fun stripThinkBlocks(input: String): String {
        var text = input
        while (true) {
            val start = text.indexOf("<think>")
            if (start == -1) break
            val end = text.indexOf("</think>", start)
            if (end == -1) {
                text = text.substring(0, start)
                break
            }
            text = text.substring(0, start) + text.substring(end + "</think>".length)
        }
        return Py.strip(text)
    }

    fun toBokmal(input: String): String {
        var text = stripThinkBlocks(input)
        for ((pattern, replacement) in replacements) {
            text = Py.sub(pattern, text) { match ->
                if (match.group()[0].isUpperCase()) replacement.replaceFirstChar { it.uppercase() } else replacement
            }
        }
        return text
    }
}
