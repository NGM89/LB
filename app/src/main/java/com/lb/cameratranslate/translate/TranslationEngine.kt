package com.lb.cameratranslate.translate

import android.util.LruCache
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.common.model.DownloadConditions
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

/**
 * Traduzione on-device con ML Kit, con cache delle stringhe già tradotte.
 *
 * I modelli (circa 30 MB per lingua) vengono scaricati la prima volta che una coppia di lingue
 * viene usata, poi tutto funziona offline. Un [Translator] per coppia viene tenuto aperto e riusato.
 */
class TranslationEngine(
    /** Chiamato quando inizia/finisce il download di un modello, per aggiornare la UI. */
    private val onModelDownload: (source: String, target: String, downloading: Boolean) -> Unit = { _, _, _ -> },
) {
    private val cache = LruCache<String, String>(1000)
    private val translators = HashMap<String, Translator>()
    private val readyPairs = HashSet<String>()
    private val modelLock = Mutex()
    private val languageId = LanguageIdentification.getClient()

    /** Traduzione già in cache, oppure null. Sincrona: utile per disegnare subito ciò che è pronto. */
    fun cached(text: String, source: String, target: String): String? {
        if (source == target) return text
        return cache.get(cacheKey(text, source, target))
    }

    /** Traduce (scaricando il modello se necessario) e salva in cache. */
    suspend fun translate(text: String, source: String, target: String): String {
        if (source == target) return text
        val key = cacheKey(text, source, target)
        cache.get(key)?.let { return it }

        val translator = translatorFor(source, target)
        ensureModel(source, target, translator)
        val result = translator.translate(text).await()
        cache.put(key, result)
        return result
    }

    /**
     * Identifica la lingua del testo e la restituisce come codice [TranslateLanguage],
     * oppure null se indeterminata o non supportata dalla traduzione.
     */
    suspend fun detectLanguage(text: String): String? {
        if (text.length < MIN_CHARS_FOR_DETECTION) return null
        val tag = languageId.identifyLanguage(text).await()
        if (tag == "und") return null
        return TranslateLanguage.fromLanguageTag(tag)
    }

    fun close() {
        translators.values.forEach { it.close() }
        translators.clear()
        languageId.close()
    }

    private fun translatorFor(source: String, target: String): Translator =
        translators.getOrPut(pairKey(source, target)) {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(source)
                    .setTargetLanguage(target)
                    .build()
            )
        }

    private suspend fun ensureModel(source: String, target: String, translator: Translator) {
        val pair = pairKey(source, target)
        if (pair in readyPairs) return
        modelLock.withLock {
            if (pair in readyPairs) return
            onModelDownload(source, target, true)
            try {
                // Nessun vincolo (es. solo Wi-Fi): il modello è piccolo e l'utente lo sta aspettando.
                translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
                readyPairs += pair
            } finally {
                onModelDownload(source, target, false)
            }
        }
    }

    private fun pairKey(source: String, target: String) = "$source>$target"

    private fun cacheKey(text: String, source: String, target: String) =
        "$source>$target|" + text.lowercase().replace(WHITESPACE, " ")

    private companion object {
        const val MIN_CHARS_FOR_DETECTION = 12
        val WHITESPACE = Regex("\\s+")
    }
}
