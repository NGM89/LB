package com.lb.cameratranslate.translate

import com.google.mlkit.nl.translate.TranslateLanguage
import java.util.Locale

/** Elenco delle lingue proposte nei selettori. L'OCR usato legge solo alfabeto latino. */
object Languages {
    /** Codice speciale per "rileva automaticamente la lingua sorgente". */
    const val AUTO = "auto"

    val supported: List<String> = listOf(
        TranslateLanguage.ITALIAN,
        TranslateLanguage.ENGLISH,
        TranslateLanguage.FRENCH,
        TranslateLanguage.GERMAN,
        TranslateLanguage.SPANISH,
        TranslateLanguage.PORTUGUESE,
        TranslateLanguage.DUTCH,
        TranslateLanguage.POLISH,
        TranslateLanguage.ROMANIAN,
        TranslateLanguage.SWEDISH,
        TranslateLanguage.DANISH,
        TranslateLanguage.NORWEGIAN,
        TranslateLanguage.FINNISH,
        TranslateLanguage.CZECH,
        TranslateLanguage.HUNGARIAN,
        TranslateLanguage.TURKISH,
        TranslateLanguage.CROATIAN,
    )

    fun displayName(code: String): String =
        Locale.forLanguageTag(code).getDisplayLanguage(Locale.getDefault())
            .replaceFirstChar { it.titlecase(Locale.getDefault()) }

    /** Lingua del dispositivo se supportata, altrimenti inglese. */
    fun defaultTarget(): String {
        val device = TranslateLanguage.fromLanguageTag(Locale.getDefault().language)
        return if (device != null && device in supported) device else TranslateLanguage.ENGLISH
    }
}
