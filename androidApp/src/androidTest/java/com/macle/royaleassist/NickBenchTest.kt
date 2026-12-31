package com.macle.royaleassist

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.macle.royaleassist.image.ArgbImage
import com.macle.royaleassist.ocr.ScanRegion
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.text.Normalizer

/**
 * Runs the app's own recognition on nickname crops with known answers and prints a score to logcat
 * (tag BENCH). "real" crops come from battles, "syn" ones are drawn with a look-alike font.
 */
@RunWith(AndroidJUnit4::class)
class NickBenchTest {
    @Test
    fun score() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as RoyaleAssistApp
        val assets = instrumentation.context.assets
        val cases = assets.open("bench/cases.tsv").bufferedReader().readLines().filter { it.isNotBlank() }
            .map { it.split('\t', limit = 2).let { (file, name) -> file to name } }

        suspend fun read(file: String): Pair<String?, String?> {
            val crop = assets.open("bench/$file").use { BitmapFactory.decodeStream(it) }
            // Put the crop back where it was on a 1080x2400 screen, so the app's pipeline is unchanged.
            val screen = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
            Canvas(screen).apply { drawColor(Color.BLACK); drawBitmap(crop, 0f, 60f, null) }
            val pixels = IntArray(1080 * 2400)
            screen.getPixels(pixels, 0, 1080, 0, 0, 1080, 2400)
            val outcome = app.analyzer.scan(ArgbImage(1080, 2400, pixels), ScanRegion(0f, 0.025f, 0.6f, 0.16f))
            return outcome.pick.name?.text to outcome.pick.clan?.text
        }

        // The recognition models are downloaded by Play services on first use.
        var ready = false
        for (attempt in 1..40) {
            app.ocr.ensureModels(app)
            ready = runCatching { read(cases.first().first).first != null }
                .onFailure { Log.i(TAG, "waiting for the models: ${it.message}") }
                .getOrDefault(false)
            if (ready) break
            delay(10_000)
        }
        assertTrue("text recognition never became available", ready)

        val exact = mutableMapOf<String, Int>()
        val near = mutableMapOf<String, Int>()
        val total = mutableMapOf<String, Int>()
        for ((file, expected) in cases) {
            val (name, clan) = runCatching { read(file) }.getOrElse { "error: ${it.message}" to null }
            val group = file.substringBefore('-')
            total.merge(group, 1, Int::plus)
            val isExact = name.orEmpty().filterNot { it.isWhitespace() }
                .equals(expected.filterNot { it.isWhitespace() }, ignoreCase = true)
            val isNear = plain(name.orEmpty()) == plain(expected)
            if (isExact) exact.merge(group, 1, Int::plus)
            if (isNear) near.merge(group, 1, Int::plus)
            if (!isExact) Log.i(TAG, "${if (isNear) "~" else "X"} $file want=[$expected] got=[$name] clan=[$clan]")
        }
        for (group in total.keys) {
            Log.i(TAG, "SCORE $group exact ${exact[group] ?: 0}/${total[group]}, ignoring marks ${near[group] ?: 0}/${total[group]}")
        }
    }

    /** Letters and digits only, without accents or case. */
    private fun plain(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKD)
        .filter { it.isLetterOrDigit() }.lowercase()

    private companion object {
        const val TAG = "BENCH"
    }
}
