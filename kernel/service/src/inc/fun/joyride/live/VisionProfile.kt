package inc.`fun`.joyride.live

/**
 * How screen frames are sent to Gemini Live.
 *  ON_DEMAND (default, Free-tier quota saver): 0 frames while idle; 1 frame when the user starts
 *    speaking and 1 fresh frame per UI action (hash-deduplicated). No continuous video stream.
 *  CONTINUOUS: optional 1 FPS mode for Paid-tier users (Gemini Live vision is sampled at 1 FPS).
 */
enum class VisionMode(val label: String) {
    ON_DEMAND("On-Demand 절약 · 말할 때·작업할 때만 (무료 등급 추천)"),
    CONTINUOUS("Continuous 1 FPS · 항상 1초마다 (유료 등급)");

    companion object {
        fun from(name: String?): VisionMode =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: ON_DEMAND
    }
}

/** JPEG quality / resolution profile for the on-demand frames (kept under the 48 KiB DataChannel cap). */
enum class VisionProfile(
    val label: String,
    val maxSide: Int,
    val jpegQuality: Int,
    val diffThreshold: Int,
) {
    ECO("Eco · 절약 (640px, q60)", 640, 60, 5),
    BALANCED("Balanced · 추천 (768px, q68)", 768, 68, 4),
    TURBO("Turbo · 고화질 (1024px, q72)", 1024, 72, 3);

    companion object {
        fun from(name: String?): VisionProfile =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: BALANCED
    }
}
