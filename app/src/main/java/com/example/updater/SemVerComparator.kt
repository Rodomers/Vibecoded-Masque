package com.example.updater

/**
 * Lightweight semantic version comparison helper for GitHub release tags
 * (supports tags like "v2.3.0", "2.4", "1.0.1-beta1", "release-2.5.0").
 */
object SemVerComparator {

    private val VERSION_PART_REGEX = Regex("(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:\\.(\\d+))?")

    fun parseNumericParts(raw: String): List<Int>? {
        val match = VERSION_PART_REGEX.find(raw.trim()) ?: return null
        return (1..4).mapNotNull { idx -> match.groupValues.getOrNull(idx)?.toIntOrNull() }
    }

    /**
     * Returns true if [remoteTag] represents a strictly newer version than [currentVersion].
     * Returns false if either string cannot be parsed as a numeric version (e.g. "branch:main").
     */
    fun isNewer(remoteTag: String, currentVersion: String): Boolean {
        val remote = parseNumericParts(remoteTag) ?: return false
        val current = parseNumericParts(currentVersion) ?: return false
        val maxLen = maxOf(remote.size, current.size)
        for (i in 0 until maxLen) {
            val r = remote.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        // If numeric parts are equal, a stable release is newer than a pre-release (e.g. 2.3.0 > 2.3.0-beta)
        val remoteIsPre = remoteTag.contains("-")
        val currentIsPre = currentVersion.contains("-")
        return currentIsPre && !remoteIsPre
    }
}
