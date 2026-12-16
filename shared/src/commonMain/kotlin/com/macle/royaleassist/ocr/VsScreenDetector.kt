package com.macle.royaleassist.ocr

/**
 * Conservative marker for Clash Royale's versus intro.
 *
 * A standalone "VS" label is only accepted near the centre of the captured display; this keeps
 * unrelated player names, chat text and battle HUD labels from starting an automatic lookup.
 * The detector is deliberately pure so its geometry and OCR rules can be regression-tested.
 */
object VsScreenDetector {
    fun isVsScreen(lines: List<OcrLine>, screenWidth: Int, screenHeight: Int): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0) return false
        return lines.any { line ->
            val label = line.text.uppercase().filter { it.isLetterOrDigit() }
            if (label != "VS" || line.confidence < MIN_CONFIDENCE) return@any false
            val box = line.box
            if (box.width <= 0 || box.height <= 0) return@any false
            val centerX = (box.left + box.right) / 2f / screenWidth
            val centerY = (box.top + box.bottom) / 2f / screenHeight
            centerX in CENTER_MIN..CENTER_MAX && centerY in CENTER_MIN..CENTER_MAX
        }
    }

    private const val MIN_CONFIDENCE = 0.30f
    private const val CENTER_MIN = 0.28f
    private const val CENTER_MAX = 0.72f
}
