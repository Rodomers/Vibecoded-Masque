package com.example.updater

/**
 * Semantic version comparator for GitHub release tags and core versions.
 * Supports standard SemVer ("v2.3.0", "0.2.16"), fork patch suffixes ("v1.14.2-lx.3" < "v1.14.2-lx.4"),
 * and prerelease suffixes ("v1.15.0-lx.1-rc.4" < "v1.15.0-lx.1-rc.5" < "v1.15.0-lx.1").
 */
object SemVerComparator {

    private val VERSION_PART_REGEX = Regex("(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:\\.(\\d+))?")
    private val LX_PATCH_REGEX = Regex("-lx\\.?(\\d+)", RegexOption.IGNORE_CASE)
    private val PRERELEASE_REGEX = Regex("-(alpha|beta|rc|pre|dev)[.-]?(\\d*)", RegexOption.IGNORE_CASE)

    fun parseNumericParts(raw: String): List<Int>? {
        val trimmed = raw.trim()
        // Reject git-hash placeholders like "git-a1b2c3d (2026-04-01)"
        if (trimmed.startsWith("git-", ignoreCase = true)) return null
        val match = VERSION_PART_REGEX.find(trimmed) ?: return null
        return (1..4).mapNotNull { idx -> match.groupValues.getOrNull(idx)?.toIntOrNull() }
    }

    fun isPrerelease(raw: String): Boolean = parsePrereleaseRank(raw) != null

    /**
     * Returns true if [remoteTag] represents a strictly newer version than [currentVersion].
     * Returns false if either string cannot be parsed as a numeric version (e.g. "branch:main", "git-abc1234").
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

        // Compare fork patch level `-lx.<N>` if present (e.g. 1.14.2-lx.4 > 1.14.2-lx.3)
        val remoteLx = LX_PATCH_REGEX.find(remoteTag)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val currentLx = LX_PATCH_REGEX.find(currentVersion)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (remoteLx != null || currentLx != null) {
            val rLx = remoteLx ?: 0
            val cLx = currentLx ?: 0
            if (rLx != cLx) return rLx > cLx
        }

        // Compare prerelease tags (stable > rc > beta > alpha)
        val remotePre = parsePrereleaseRank(remoteTag)
        val currentPre = parsePrereleaseRank(currentVersion)
        if (remotePre == null && currentPre == null) return false
        if (remotePre == null && currentPre != null) return true
        if (remotePre != null && currentPre == null) return false
        val (rStage, rNum) = remotePre!!
        val (cStage, cNum) = currentPre!!
        if (rStage != cStage) return rStage > cStage
        return rNum > cNum
    }

    private fun parsePrereleaseRank(raw: String): Pair<Int, Int>? {
        val match = PRERELEASE_REGEX.find(raw) ?: return null
        val stage = when (match.groupValues[1].lowercase()) {
            "dev" -> 0
            "alpha" -> 1
            "beta" -> 2
            "pre" -> 3
            "rc" -> 4
            else -> 1
        }
        val num = match.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
        return stage to num
    }
}
