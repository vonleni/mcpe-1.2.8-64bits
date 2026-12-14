package dev.armbat

/**
 * The stages a guest goes through before its first frame is on screen.
 *
 * The client no longer draws a boot screen: the game's own window shows the
 * first frame it renders, and this enum stays only as the launcher's progress
 * signal (the log line and the optional host callback).
 */
enum class LaunchStage {
    PREPARE,
    DEX,
    DEX_READ,
    DEX_REWRITE,
    DEX_WRITE,
    NATIVE,
    RESOURCES,
    SURFACE,
    ACTIVITY,
    READY,
}
