package com.macle.royaleassist.ocr

/**
 * Detects Clash Royale's versus intro and isolates the opponent's (upper) banner.
 *
 * The top banner belongs to the opponent; the lower banner belongs to the local player.
 * Keeping that distinction here prevents the general full-screen name picker from selecting
 * the wrong player when both names are visible at once.
 */
object VsScreenDetector {
    fun isVsScreen(lines: List<OcrLine>, screenWidth: Int, screenHeight: Int): Boolean =
        findMarker(lines, screenWidth, screenHeight) != null

    /**
     * Pick only text above the central VS marker. If the transition animation has already moved
     * on and the marker disappeared, use the upper half of the screen as a conservative fallback.
     */
    fun pickOpponent(lines: List<OcrLine>, screenWidth: Int, screenHeight: Int): NamePick {
        if (screenWidth <= 0 || screenHeight <= 0) {
            return NamePick(null, null, "invalid screen dimensions for VS scan")
        }
        val marker = findMarker(lines, screenWidth, screenHeight)
        val dividerY = marker?.box?.centerY ?: (screenHeight * FALLBACK_DIVIDER).toInt()
        val opponentLines = lines.filter { line ->
            line.box.centerY < dividerY && normalizedLabel(line.text) != "VS"
        }
        return NamePicker.pick(opponentLines)
    }

    private fun findMarker(lines: List<OcrLine>, screenWidth: Int, screenHeight: Int): OcrLine? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        return lines.firstOrNull { line ->
            if (normalizedLabel(line.text) != "VS" || line.confidence < MIN_CONFIDENCE) return@firstOrNull false
            val box = line.box
            if (box.width <= 0 || box.height <= 0) return@firstOrNull false
            val centerX = (box.left + box.right) / 2f / screenWidth
            val centerY = (box.top + box.bottom) / 2f / screenHeight
            centerX in CENTER_MIN..CENTER_MAX && centerY in CENTER_MIN..CENTER_MAX
        }
    }

    private fun normalizedLabel(text: String) = text.uppercase().filter { it.isLetterOrDigit() }

    private const val MIN_CONFIDENCE = 0.30f
    private const val CENTER_MIN = 0.28f
    private const val CENTER_MAX = 0.72f
    private const val FALLBACK_DIVIDER = 0.52f
}
