package run.freefall.android

import java.util.Locale

/** Match whole words at the start of the recognized utterance. */
internal class WakePhrase(phrases: List<String>) {
    private val variants = phrases.map { it to words(it) }.filter { it.second.isNotEmpty() }

    fun match(transcript: String): String? {
        val heard = words(transcript)
        return variants.firstOrNull { (_, phrase) -> heard.take(phrase.size) == phrase }?.first
    }

    private fun words(text: String) =
        WORD.findAll(text.lowercase(Locale.ROOT)).map { it.value }.toList()

    private companion object {
        val WORD = Regex("[a-z0-9]+")
    }
}
