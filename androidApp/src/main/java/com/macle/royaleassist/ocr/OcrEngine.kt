package com.macle.royaleassist.ocr

import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.macle.royaleassist.L
import com.macle.royaleassist.image.ArgbImage
import com.macle.royaleassist.image.toBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await

/**
 * On-device OCR with ML Kit text recognition v2 (unbundled; models come from Play services).
 *
 * Normal Latin-script names use a conservative one-model fast path. If the name/clan evidence is
 * incomplete or uncertain, all four additional script recognizers run and their results are merged.
 */
class OcrEngine : TextRecognizerBackend {
    private val recognizers: List<Pair<String, TextRecognizer>> by lazy {
        listOf(
            "latin" to TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS),
            "chinese" to TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()),
            "japanese" to TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()),
            "korean" to TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()),
            "devanagari" to TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build()),
        )
    }

    /** Asks Play services to download any missing OCR model. Safe to call repeatedly. */
    suspend fun ensureModels(context: Context): Boolean = try {
        val req = ModuleInstallRequest.newBuilder().apply { recognizers.forEach { addApi(it.second) } }.build()
        val resp = ModuleInstall.getClient(context).installModules(req).await()
        L.i("ocr: models ${if (resp.areModulesAlreadyInstalled()) "already installed" else "install requested"}")
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        L.w("ocr: model install request failed: ${e.message}")
        false
    }

    /** Merged lines plus what each recognizer read (kept for the debug scan JSON). */
    typealias Recognized = RecognizedText

    /** Runs all script recognizers on a standalone bitmap (used by the debug tools). */
    suspend fun recognize(bitmap: Bitmap, scale: Float = 1f): List<OcrLine> = recognizeDetailed(bitmap, scale).merged

    /**
     * VS names can be written in any supported script. Do not take the Latin fast path here:
     * a Latin-looking clan or partial OCR read must not suppress the Chinese/Japanese/Korean/
     * Devanagari recognizers on the opponent banner.
     */
    override suspend fun recognizeDetailedAllScripts(image: ArgbImage, scale: Float): Recognized {
        val started = System.currentTimeMillis()
        val raw = recognizeRaw(image.toBitmap(), scale, sources = null)
        val warmed = raw.mapValues { (_, lines) ->
            lines.map { line -> line.copy(warmth = ColorStats.warmFraction(image, line.box)) }
        }
        val all = warmed.values.flatten()
        val merged = LineMerger.merge(all)
        L.i("ocr: forced multilingual pass, ${all.size} raw lines -> ${merged.size} merged in ${System.currentTimeMillis() - started} ms (${image.width}x${image.height})")
        return Recognized(merged, warmed)
    }

    /**
     * First try Latin. The fast path is accepted only when the detected player name is warm,
     * confidently Latin, and accompanied by a readable Latin clan. Otherwise preserve full
     * multilingual coverage by running every remaining recognizer.
     */
    override suspend fun recognizeDetailed(image: ArgbImage, scale: Float): Recognized {
        val started = System.currentTimeMillis()
        val bitmap = image.toBitmap()
        val latinRaw = recognizeRaw(bitmap, scale, setOf("latin"))
        val latinLines = latinRaw["latin"].orEmpty().map { line ->
            line.copy(warmth = ColorStats.warmFraction(image, line.box))
        }

        if (OcrRouting.canUseLatinFastPath(latinLines)) {
            val merged = LineMerger.merge(latinLines)
            L.i("ocr: Latin fast path, ${latinLines.size} lines -> ${merged.size} in ${System.currentTimeMillis() - started} ms")
            return Recognized(merged, mapOf("latin" to latinLines))
        }

        val secondaryRaw = recognizeRaw(bitmap, scale, SECONDARY_SOURCES)
        val raw = latinRaw + secondaryRaw
        val warmedRaw = raw.mapValues { (_, lines) ->
            lines.map { line -> line.copy(warmth = ColorStats.warmFraction(image, line.box)) }
        }
        val all = warmedRaw.values.flatten()
        val merged = LineMerger.merge(all)
        L.i("ocr: multilingual fallback, ${all.size} raw lines -> ${merged.size} merged in ${System.currentTimeMillis() - started} ms (${bitmap.width}x${bitmap.height})")
        return Recognized(merged, warmedRaw)
    }

    override suspend fun recognizeRaw(image: ArgbImage, scale: Float, sources: Set<String>?): Map<String, List<OcrLine>> =
        recognizeRaw(image.toBitmap(), scale, sources)

    /** Full recognizer run for the debug tools and direct bitmap callers. */
    suspend fun recognizeDetailed(bitmap: Bitmap, scale: Float): Recognized {
        val t0 = System.currentTimeMillis()
        val raw = recognizeRaw(bitmap, scale)
        val all = raw.values.flatten()
        val merged = LineMerger.merge(all)
        L.i("ocr: ${all.size} raw lines -> ${merged.size} merged in ${System.currentTimeMillis() - t0} ms (${bitmap.width}x${bitmap.height})")
        return Recognized(merged, raw)
    }

    /** Per-recognizer output (all recognizers, or only [sources]). Failures give an empty list. */
    suspend fun recognizeRaw(bitmap: Bitmap, scale: Float, sources: Set<String>? = null): Map<String, List<OcrLine>> = coroutineScope {
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizers.filter { sources == null || it.first in sources }.map { (source, client) ->
            async {
                source to try {
                    client.process(image).await().textBlocks.flatMap { it.lines }.mapNotNull { line ->
                        val r = line.boundingBox ?: return@mapNotNull null
                        OcrLine(line.text, Box(r.left, r.top, r.right, r.bottom).scaled(1f / scale), line.confidence, source, line.recognizedLanguage)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    L.w("ocr: $source recognizer failed: ${e.message}")
                    emptyList()
                }
            }
        }.awaitAll().toMap()
    }

    companion object {
        private val SECONDARY_SOURCES = setOf("chinese", "japanese", "korean", "devanagari")
    }
}
