package app.screentranslate.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

/** A piece of on-screen text, positioned in screen pixels. */
data class SourceText(val rect: Rect, val text: String, val lines: Int)

/** A translated block ready to draw, in screen pixels. */
class RenderBlock(
    val rect: RectF,
    val original: String,
    val translated: String,
    val lines: Int,
    val bg: Int,
    val fg: Int,
)

/** On-device OCR + language detection + translation, shared by the assistant and live mode. */
object TranslateEngine {
    private val recognizers = HashMap<Script, TextRecognizer>()
    private val translators = HashMap<String, Translator>()
    private val ready = HashSet<String>()
    private val modelLock = Mutex()
    private val cache = LruCache<String, String>(500)
    private val langId by lazy {
        LanguageIdentification.getClient(
            LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.4f).build()
        )
    }

    private fun recognizer(script: Script): TextRecognizer = synchronized(recognizers) {
        recognizers.getOrPut(script) {
            when (script) {
                Script.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                Script.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                Script.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                Script.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                Script.DEVANAGARI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
            }
        }
    }

    /**
     * Read the text on a screenshot with whichever OCR fits the chosen source language: Tesseract
     * for scripts ML Kit can't read, otherwise the ML Kit recognizer for that script.
     */
    suspend fun read(
        context: Context,
        bitmap: Bitmap,
        scale: Float,
        exclude: List<Rect> = emptyList(),
        onStatus: (String) -> Unit = {},
    ): List<SourceText> {
        val prefs = Prefs(context)
        val src = prefs.sourceLang
        if (TesseractOcr.handles(src)) return TesseractOcr.recognize(context, src!!, bitmap, scale, exclude, onStatus)
        val script = when (src) {
            null -> prefs.script
            TranslateLanguage.CHINESE -> Script.CHINESE
            TranslateLanguage.JAPANESE -> Script.JAPANESE
            TranslateLanguage.KOREAN -> Script.KOREAN
            TranslateLanguage.HINDI, TranslateLanguage.MARATHI -> Script.DEVANAGARI
            else -> Script.LATIN
        }
        return recognize(bitmap, scale, script, exclude)
    }

    /** OCR a screenshot. [scale] converts bitmap pixels to screen pixels. */
    suspend fun recognize(bitmap: Bitmap, scale: Float, script: Script, exclude: List<Rect> = emptyList()): List<SourceText> {
        val result = recognizer(script).process(InputImage.fromBitmap(bitmap, 0)).await()
        val cjk = script == Script.CHINESE || script == Script.JAPANESE
        return result.textBlocks.mapNotNull { block ->
            val box = block.boundingBox ?: return@mapNotNull null
            val r = Rect(
                (box.left * scale).toInt(), (box.top * scale).toInt(),
                (box.right * scale).toInt(), (box.bottom * scale).toInt()
            )
            if (exclude.any { Rect.intersects(it, r) }) return@mapNotNull null
            val text = block.lines.joinToString(if (cjk) "" else " ") { it.text }.trim()
            if (text.isEmpty() || text.none { it.isLetter() }) null
            else SourceText(r, text, block.lines.size.coerceAtLeast(1))
        }
    }

    /**
     * Translate each piece of text into [target]. Text already in the target language, or in a
     * language ML Kit can't translate, is dropped. [bitmap] (screen-sized after [scale]) is used
     * to pick box colours that match the app underneath.
     */
    suspend fun translate(
        context: Context,
        items: List<SourceText>,
        target: String,
        bitmap: Bitmap?,
        scale: Float,
        onStatus: (String) -> Unit,
    ): List<RenderBlock> = coroutineScope {
        if (items.isEmpty()) return@coroutineScope emptyList()
        val forced = Prefs(context).sourceLang
        val dominant = if (forced != null) null else items.joinToString("\n") { it.text }.let { scriptLanguage(it) ?: identify(it) }
        val sources = if (forced != null) items.map { forced } else items.map { item ->
            async {
                // The writing system settles the language whenever only one language uses it, however
                // short the text. Otherwise short text is too little to go on, so use the screen's language.
                val lang = scriptLanguage(item.text)
                    ?: if (item.text.length < 12) dominant else identify(item.text) ?: dominant
                // Drop region/script subtags (e.g. zh-Hant -> zh); romanised text like zh-Latn can't be translated.
                lang?.takeUnless { it.endsWith("-Latn") }?.let { TranslateLanguage.fromLanguageTag(it.substringBefore('-')) }
            }
        }.awaitAll()

        val wifiOnly = Prefs(context).wifiOnly
        for (src in sources.filterNotNull().toSet()) {
            if (src != target) ensureModel(src, target, wifiOnly, onStatus)
        }

        items.indices.map { i ->
            async {
                val item = items[i]
                val src = sources[i] ?: return@async null
                if (src == target || "$src>$target" !in ready) return@async null
                val out = translateText(src, target, item.text) ?: return@async null
                if (out.equals(item.text, ignoreCase = true)) return@async null
                val bg = bitmap?.let { sampleBackground(it, item.rect, scale) } ?: Color.WHITE
                RenderBlock(RectF(item.rect), item.text, out, item.lines, bg, contrastOn(bg))
            }
        }.awaitAll().filterNotNull()
    }

    /**
     * The language of [text] when its main writing system belongs to one language: Chinese characters
     * with no kana are Chinese (ML Kit often calls short Chinese "Japanese"), kana means Japanese,
     * Hangul Korean, Thai script Thai, and so on. Null for scripts many languages share (Latin, Cyrillic, Arabic, …).
     */
    private fun scriptLanguage(text: String): String? {
        val counts = HashMap<Character.UnicodeScript, Int>()
        text.codePoints().forEach { cp ->
            if (Character.isLetter(cp)) Character.UnicodeScript.of(cp).let { counts[it] = (counts[it] ?: 0) + 1 }
        }
        val kana = (counts[Character.UnicodeScript.HIRAGANA] ?: 0) + (counts[Character.UnicodeScript.KATAKANA] ?: 0)
        val cjk = kana + (counts[Character.UnicodeScript.HAN] ?: 0)
        val (top, topCount) = counts.maxByOrNull { it.value }?.toPair() ?: return null
        if (cjk >= topCount) return if (kana > 0) TranslateLanguage.JAPANESE else TranslateLanguage.CHINESE
        return when (top) {
            Character.UnicodeScript.HANGUL -> TranslateLanguage.KOREAN
            Character.UnicodeScript.THAI -> TranslateLanguage.THAI
            Character.UnicodeScript.GREEK -> TranslateLanguage.GREEK
            Character.UnicodeScript.HEBREW -> TranslateLanguage.HEBREW
            Character.UnicodeScript.GEORGIAN -> TranslateLanguage.GEORGIAN
            Character.UnicodeScript.TAMIL -> TranslateLanguage.TAMIL
            Character.UnicodeScript.TELUGU -> TranslateLanguage.TELUGU
            Character.UnicodeScript.KANNADA -> TranslateLanguage.KANNADA
            Character.UnicodeScript.GUJARATI -> TranslateLanguage.GUJARATI
            Character.UnicodeScript.BENGALI -> TranslateLanguage.BENGALI
            else -> null
        }
    }

    private suspend fun identify(text: String): String? =
        runCatching { langId.identifyLanguage(text).await() }.getOrNull()?.takeIf { it != "und" }

    /** Call after a language pack is deleted, so the next translation downloads it again. */
    fun forgetModels() = synchronized(translators) {
        ready.clear()
        translators.values.forEach { it.close() }
        translators.clear()
    }

    private fun translator(src: String, target: String): Translator = synchronized(translators) {
        translators.getOrPut("$src>$target") {
            Translation.getClient(
                TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(target).build()
            )
        }
    }

    private suspend fun ensureModel(src: String, target: String, wifiOnly: Boolean, onStatus: (String) -> Unit) {
        val key = "$src>$target"
        modelLock.withLock {
            if (key in ready) return
            val conditions = DownloadConditions.Builder().apply { if (wifiOnly) requireWifi() }.build()
            onStatus("Getting ${languageName(src)} → ${languageName(target)} language pack…")
            runCatching { translator(src, target).downloadModelIfNeeded(conditions).await() }
                .onSuccess { ready += key }
                .onFailure { onStatus("Couldn't download the ${languageName(src)} language pack. Check your connection.") }
        }
    }

    private suspend fun translateText(src: String, target: String, text: String): String? {
        val key = "$src>$target|$text"
        cache.get(key)?.let { return it }
        return runCatching { translator(src, target).translate(text).await() }.getOrNull()?.also { cache.put(key, it) }
    }

    /** Median colour of a thin ring just outside the text box, i.e. the background behind the text. */
    private fun sampleBackground(bmp: Bitmap, screenRect: Rect, scale: Float): Int {
        val l = (screenRect.left / scale).toInt() - 3
        val t = (screenRect.top / scale).toInt() - 3
        val r = (screenRect.right / scale).toInt() + 3
        val b = (screenRect.bottom / scale).toInt() + 3
        val px = ArrayList<Int>()
        fun add(x: Int, y: Int) {
            if (x in 0 until bmp.width && y in 0 until bmp.height) px += bmp.getPixel(x, y)
        }
        val stepX = ((r - l) / 24).coerceAtLeast(1)
        val stepY = ((b - t) / 8).coerceAtLeast(1)
        for (x in l..r step stepX) { add(x, t); add(x, b) }
        for (y in t..b step stepY) { add(l, y); add(r, y) }
        if (px.isEmpty()) return Color.WHITE
        fun median(f: (Int) -> Int) = px.map(f).sorted()[px.size / 2]
        return Color.rgb(median(Color::red), median(Color::green), median(Color::blue))
    }

    private fun contrastOn(bg: Int): Int {
        val lum = 0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)
        return if (lum > 140) Color.BLACK else Color.WHITE
    }
}
