package com.macle.royaleassist.ocr

import android.content.Context
import com.googlecode.tesseract.android.TessBaseAPI
import com.macle.royaleassist.L
import com.macle.royaleassist.image.ArgbImage
import com.macle.royaleassist.image.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Tesseract fallback for scripts not covered by ML Kit's five script recognizers.
 *
 * Arabic and Cyrillic models ship in the APK. Greek, Hebrew, Thai and Bengali are fetched only
 * when a fallback is needed. Their URLs point to a pinned upstream revision and each download is
 * checked against its Git blob SHA-1 and exact size before Tesseract can load it.
 */
class TesseractFallback(private val context: Context) : LineReader {
    typealias Result = LineReading

    private data class RemoteModel(val size: Int, val gitBlobSha: String)

    private val mutex = Mutex()
    private val apis = HashMap<String, TessBaseAPI>()

    private fun dataPath(): File {
        val root = File(context.filesDir, "tesseract")
        val dir = File(root, "tessdata").apply { mkdirs() }
        for (lang in BUNDLED_LANGS) {
            val file = File(dir, lang + ".traineddata")
            if (!file.exists() || file.length() == 0L) {
                context.assets.open("tessdata/" + lang + ".traineddata").use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                L.i("tesseract: copied " + lang + ".traineddata (" + file.length() + " bytes)")
            }
        }
        return root
    }

    private fun api(lang: String): TessBaseAPI? = apis[lang] ?: run {
        val engine = TessBaseAPI()
        if (!engine.init(dataPath().absolutePath, lang, TessBaseAPI.OEM_LSTM_ONLY)) {
            L.w("tesseract: init " + lang + " failed")
            engine.recycle()
            null
        } else {
            engine.pageSegMode = TessBaseAPI.PageSegMode.PSM_SINGLE_LINE
            apis[lang] = engine
            engine
        }
    }

    override suspend fun readLine(crop: ArgbImage): List<Result> =
        readModels(crop, BUNDLED_LANGS, extended = false)

    /** Runs the extra script models only if the bundled Arabic/Cyrillic models give no accepted reading. */
    override suspend fun readLineExtended(crop: ArgbImage): List<Result> =
        readModels(crop, EXTENDED_LANGS, extended = true)

    private suspend fun readModels(crop: ArgbImage, langs: List<String>, extended: Boolean): List<Result> =
        withContext(Dispatchers.Default) {
            mutex.withLock {
                val started = System.currentTimeMillis()
                val root = dataPath()
                val targetHeight = 96f
                val scale = (targetHeight / crop.height).coerceIn(1f, 6f)
                val (up, _) = Preprocess.apply(crop, Prep.UPSCALE_GRAY, forcedScale = scale)
                val variants = if (extended) {
                    listOf("gray" to up, "bin150" to Preprocess.binarize(up, 150, invert = false))
                } else {
                    listOf(
                        "gray" to up,
                        "bin150" to Preprocess.binarize(up, 150, invert = false),
                        "bin190" to Preprocess.binarize(up, 190, invert = false),
                    )
                }
                val results = mutableListOf<Result>()
                for (lang in langs) {
                    if (lang in REMOTE_MODELS && !ensureRemoteModel(lang, root)) continue
                    val engine = api(lang) ?: continue
                    for ((variant, bitmap) in variants) {
                        engine.setImage(bitmap.toBitmap())
                        val text = cleanEdges(engine.utF8Text.orEmpty())
                        val confidence = engine.meanConfidence()
                        engine.clear()
                        if (text.isNotEmpty()) results += Result(text, confidence, lang, variant)
                    }
                }
                val sorted = results.sortedWith(
                    compareByDescending<Result> {
                        it.confidence + (Scripts.fitFraction(it.text, "tesseract-" + it.lang) * 15).toInt()
                    }
                )
                L.i(
                    "tesseract: " + (if (extended) "extended" else "bundled") + " " +
                        sorted.size + " readings in " + (System.currentTimeMillis() - started) + " ms: " +
                        sorted.take(4).joinToString { "'" + it.text + "'(" + it.lang + "/" + it.variant + " " + it.confidence + ")" }
                )
                sorted
            }
        }

    /** Fetch a pinned model, verify its exact upstream Git blob hash, then atomically install it. */
    private suspend fun ensureRemoteModel(lang: String, root: File): Boolean = withContext(Dispatchers.IO) {
        val model = REMOTE_MODELS[lang] ?: return@withContext false
        val directory = File(root, "tessdata").apply { mkdirs() }
        val target = File(directory, lang + ".traineddata")
        val temporary = File(directory, lang + ".traineddata.part")
        try {
            if (target.exists() && target.length() == model.size.toLong() && gitBlobSha(target.readBytes()) == model.gitBlobSha) {
                return@withContext true
            }
            val connection = URL(TESSDATA_FAST_BASE + "/" + lang + ".traineddata")
                .openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 20_000
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", "RoyaleAssist-OCR/2.2")
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IOException("HTTP " + connection.responseCode)
                }
                val output = ByteArrayOutputStream(model.size)
                connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > model.size) throw IOException("model exceeds expected size")
                        output.write(buffer, 0, count)
                    }
                }
                val bytes = output.toByteArray()
                if (bytes.size != model.size) throw IOException("unexpected model size " + bytes.size)
                if (gitBlobSha(bytes) != model.gitBlobSha) throw IOException("model integrity check failed")
                temporary.writeBytes(bytes)
                if (target.exists()) target.delete()
                if (!temporary.renameTo(target)) {
                    temporary.copyTo(target, overwrite = true)
                    temporary.delete()
                }
                L.i("tesseract: installed verified " + lang + " model (" + bytes.size + " bytes)")
                true
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            temporary.delete()
            L.w("tesseract: could not install " + lang + " model: " + error.message)
            false
        }
    }

    /** Git's SHA-1 for a blob: SHA1("blob " + byte count + NUL + payload). */
    private fun gitBlobSha(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(("blob " + bytes.size + "\u0000").toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return digest.digest(bytes).joinToString("") { byte ->
            val value = byte.toInt() and 0xff
            "" + hex[value ushr 4] + hex[value and 0x0f]
        }
    }

    /** Debug harness entry point for one specific model. */
    suspend fun readWith(crop: ArgbImage, lang: String): List<Result> = withContext(Dispatchers.Default) {
        mutex.withLock {
            val root = dataPath()
            if (lang in REMOTE_MODELS && !ensureRemoteModel(lang, root)) return@withLock emptyList()
            val engine = api(lang) ?: return@withLock emptyList()
            val scale = (96f / crop.height).coerceIn(1f, 6f)
            val (up, _) = Preprocess.apply(crop, Prep.UPSCALE_GRAY, forcedScale = scale)
            listOf(
                "gray" to up,
                "bin150" to Preprocess.binarize(up, 150, false),
                "bin190" to Preprocess.binarize(up, 190, false),
            ).mapNotNull { (variant, bitmap) ->
                engine.setImage(bitmap.toBitmap())
                val text = engine.utF8Text.orEmpty().replace('\n', ' ').trim()
                val confidence = engine.meanConfidence()
                engine.clear()
                if (text.isEmpty()) null else Result(text, confidence, lang, variant)
            }
        }
    }

    companion object {
        private const val TESSDATA_FAST_BASE =
            "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/87416418657359cb625c412a48b6e1d6d41c29bd"
        private val BUNDLED_LANGS = listOf("ara", "rus")
        private val EXTENDED_LANGS = listOf("ell", "heb", "tha", "ben")
        val LANGS = BUNDLED_LANGS + EXTENDED_LANGS
        private val REMOTE_MODELS = mapOf(
            "ell" to RemoteModel(1_419_514, "ed98ae1a88d84414da316e6eeab3232f2c68639b"),
            "heb" to RemoteModel(961_404, "7356caf3cddc9c867fe6727e17726727b8284608"),
            "tha" to RemoteModel(1_072_600, "ea28de3985668cac00d261c5b91f023ea66e19cd"),
            "ben" to RemoteModel(855_841, "7e9054d1de309714009a85555f5276168d41af9c"),
        )

        /** Drop edge tokens without letters (stray digits, bars, quotes Tesseract adds at the borders). */
        fun cleanEdges(raw: String): String {
            val tokens = raw.replace('\n', ' ').trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            return tokens.dropWhile { Scripts.letterCount(it) == 0 }
                .dropLastWhile { Scripts.letterCount(it) == 0 }
                .joinToString(" ")
                .trim('\'', '"', '|', '.', ',', '-', '_')
        }
    }
}
