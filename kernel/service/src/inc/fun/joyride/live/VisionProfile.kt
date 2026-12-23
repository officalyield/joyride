package inc.`fun`.joyride.live

/**
 * How screen frames are sent to Gemini Live.
 *  CONTINUOUS (default): real-time 1 FPS live screen stream. A fresh JPEG heartbeat frame is sent every
 *    1000 ms from the moment the session connects (even when the screen has not changed), so the model
 *    always sees the current screen and never has to "refresh" it.
 *  ON_DEMAND (optional quota saver, user can still select it manually): 0 frames while idle; 1 frame when
 *    the user starts speaking and 1 fresh frame per UI action (hash-deduplicated).
 */
enum class VisionMode(val label: String) {
    ON_DEMAND("On-Demand 절약 · 말할 때·작업할 때만"),
    CONTINUOUS("Continuous 1 FPS · 항상 1초마다 (기본)");

    companion object {
        /** Default vision mode across all engines: real-time 1 FPS. */
        val DEFAULT: VisionMode = CONTINUOUS

        fun from(name: String?): VisionMode =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: DEFAULT

        /**
         * One-time prefs migration: devices that stored ON_DEMAND as the old implicit default switch to
         * CONTINUOUS 1 FPS on update. Returns the mode to write, or null when nothing needs to change.
         * Once the migration flag is set, a manual ON_DEMAND choice is respected forever after.
         */
        fun migratedDefault(stored: String?, alreadyMigrated: Boolean): VisionMode? {
            if (alreadyMigrated) return null
            if (stored == null) return CONTINUOUS
            return if (from(stored) == ON_DEMAND) CONTINUOUS else null
        }
    }
}

/** JPEG quality / resolution profile for the live frames (kept under the 48 KiB DataChannel cap). */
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
