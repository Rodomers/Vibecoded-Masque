package com.example.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

/**
 * Pure-byte version detector and runtime version cache for native VPN cores.
 *
 * IMPORTANT: Never calls `System.loadLibrary()` or `dlopen()` inside the UI process,
 * so inspecting core versions can NEVER trigger Go runtime collisions (`libgojni.so` vs `libwg-go.so`).
 *
 * Resolution order for each core:
 * 1. Exact runtime version reported by the isolated `:vpn` process (`Libbox.version()`,
 *    `awgVersion()`, `Libv2ray.checkVersionX()`), cached per APK `lastUpdateTime`.
 * 2. Concrete version detected by Gradle at build time (`BuildConfig.*`).
 * 3. Pure-Java `BuildConfig.VERSION_NAME` reflection (for non-JNI classes like `org.amnezia.awg.BuildConfig`).
 * 4. Streaming raw-byte scan of Go BuildInfo / embedded version strings inside installed `.so`
 *    files (`nativeLibraryDir` or APK `lib/<abi>/lib*.so`), cached per APK `lastUpdateTime`.
 */
object CoreBinaryVersionDetector {

    private const val CACHE_FILE_NAME = "core_detected_versions.json"
    private const val CHUNK_SIZE = 256 * 1024
    private const val OVERLAP_SIZE = 1024

    const val CORE_SINGBOX = "singbox_libbox"
    const val CORE_AMNEZIA = "amneziawg_go"
    const val CORE_XRAY = "xray_libv2ray"

    private val SINGBOX_LX_REGEX = Regex(
        """(v?1\.\d+\.\d+-lx\.?\d+(?:-(?:rc|beta|alpha)[.\d]*)?)""",
        RegexOption.IGNORE_CASE
    )
    private val SINGBOX_MAIN_MOD_REGEX = Regex(
        """mod\tgithub\.com/(?:Leadaxe/sing-box-lx|sagernet/sing-box)\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val SINGBOX_DEP_MOD_REGEX = Regex(
        """dep\tgithub\.com/(?:Leadaxe/sing-box-lx|sagernet/sing-box)\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val SINGBOX_LDFLAGS_REGEX = Regex(
        """-X[= ]+['"]?[A-Za-z0-9_./-]*/constant\.Version=([^"'\s\t\u0000\\]+)""",
        RegexOption.IGNORE_CASE
    )
    private val SINGBOX_BANNER_REGEX = Regex(
        """sing-box[/ ](v?1\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val VERSION_NUM_REGEX = Regex("""(\d+)(?:\.(\d+))?(?:\.(\d+))?""")
    private val LX_NUM_REGEX = Regex("""-lx\.?(\d+)""", RegexOption.IGNORE_CASE)
    private val PRE_NUM_REGEX = Regex("""-(alpha|beta|rc|pre|dev)[.-]?(\d*)""", RegexOption.IGNORE_CASE)

    private val AMNEZIA_MOD_REGEX = Regex(
        """(?:mod|dep)\tgithub\.com/amnezia-vpn/amneziawg-go\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val AMNEZIA_BANNER_REGEX = Regex(
        """amneziawg(?:-go)?[/ v:](v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val WG_GO_MOD_REGEX = Regex(
        """(?:mod|dep)\tgolang\.zx2c4\.com/wireguard\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)"""
    )
    private val VCS_REV_REGEX = Regex("""build\tvcs\.revision=([0-9a-f]{7,40})""")
    private val VCS_TIME_REGEX = Regex("""build\tvcs\.time=(\d{4}-\d{2}-\d{2})""")

    private val XRAY_MOD_REGEX = Regex(
        """(?:mod|dep)\tgithub\.com/xtls/xray-core\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""",
        RegexOption.IGNORE_CASE
    )
    private val XRAY_LDFLAGS_REGEX = Regex(
        """-X[= ]+['"]?github\.com/xtls/xray-core/core\.(?:build|version)=([^"'\s\t\u0000]+)""",
        RegexOption.IGNORE_CASE
    )
    private val XRAY_BANNER_REGEX = Regex(
        """Xray[/ ]+(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)"""
    )
    private val XRAY_RUNTIME_BANNER_REGEX = Regex(
        """^\s*Xray\s+(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)(?:\s|\(|$)""",
        RegexOption.IGNORE_CASE
    )

    private val PLACEHOLDER_LABELS = setOf(
        "",
        "local",
        "libbox",
        "unknown",
        "unversioned",
        "(devel)",
        "devel",
        "androidlibxraylite",
        "wireguard-go"
    )

    fun isConcreteVersion(value: String?): Boolean {
        val clean = value?.trim().orEmpty()
        if (clean.isEmpty()) return false
        if (clean.lowercase() in PLACEHOLDER_LABELS) return false
        return clean.any { it.isDigit() }
    }

    /**
     * Persists a runtime-verified version reported by the `:vpn` process (e.g. `Libbox.version()`,
     * `awgVersion()`, `Libv2ray.checkVersionX()`) so the UI process can display it immediately.
     */
    fun saveRuntimeVersion(context: Context, coreId: String, version: String) {
        val normalized = normalizeVersion(version)
        if (!isConcreteVersion(normalized)) return
        updateCache(context, coreId, normalized, isRuntimeVerified = true)
    }

    /**
     * Fast, non-blocking read of any previously cached (runtime-verified or binary-scanned) version
     * for the current APK install. Safe to call on startup without disk scanning or `dlopen()`.
     */
    fun getCachedVersion(context: Context, coreId: String): String? {
        val cache = readCacheJson(context) ?: return null
        val runtimeObj = cache.optJSONObject("runtime")
        val runtimeVer = runtimeObj?.optString(coreId)?.trim().orEmpty()
        if (isConcreteVersion(runtimeVer)) return runtimeVer
        val scanObj = cache.optJSONObject("scanned")
        val scanVer = scanObj?.optString(coreId)?.trim().orEmpty()
        if (isConcreteVersion(scanVer)) return scanVer
        return null
    }

    /**
     * Returns true when the bundled sing-box binary is the Leadaxe `sing-box-lx` fork
     * rather than official upstream `SagerNet/sing-box`.
     */
    fun isSingBoxLxVersion(version: String?, aarName: String? = null): Boolean {
        val cleanVer = version?.trim().orEmpty()
        if (isConcreteVersion(cleanVer) && !cleanVer.startsWith("git-", ignoreCase = true)) {
            return cleanVer.contains("-lx", ignoreCase = true)
        }
        val cleanAar = aarName?.trim().orEmpty()
        return cleanAar.contains("sing-box-lx", ignoreCase = true) ||
            cleanAar.contains("singbox-lx", ignoreCase = true) ||
            cleanAar.contains("-lx", ignoreCase = true)
    }

    /**
     * Resolves the best available version for [coreId] using:
     * 1. Runtime-verified cache from `:vpn` (`Libbox.version()`, `awgVersion()`, `Libv2ray.checkVersionX()`)
     * 2. Cached binary scan for the exact installed APK / `.so` fingerprint
     * 3. Live streaming pure-byte `.so` / APK scan (NEVER calls `System.loadLibrary()`)
     * 4. Pure-Java BuildConfig reflection (for AmneziaWG Android AAR)
     * 5. Gradle-detected [buildConfigVersion] fallback
     */
    fun detectVersion(
        context: Context,
        coreId: String,
        buildConfigVersion: String = ""
    ): String? {
        val cache = readCacheJson(context)
        val runtimeVer = cache?.optJSONObject("runtime")?.optString(coreId)?.trim().orEmpty()
        if (isConcreteVersion(runtimeVer)) return runtimeVer

        val cachedScan = cache?.optJSONObject("scanned")?.optString(coreId)?.trim().orEmpty()
        if (isConcreteVersion(cachedScan)) return cachedScan

        val detected = when (coreId) {
            CORE_SINGBOX -> scanCoreLibraries(context, listOf("libgojni.so", "libbox.so")) { stream ->
                scanStreamForSingBoxVersion(stream)
            }
            CORE_AMNEZIA -> {
                detectAmneziaJavaBuildConfigVersion(context)
                    ?: scanCoreLibraries(context, listOf("libwg-go.so", "libawg-go.so", "libam-go.so")) { stream ->
                        scanStreamForAmneziaVersion(stream)
                    }
            }
            CORE_XRAY -> scanCoreLibraries(context, listOf("libgojni.so", "libv2ray.so")) { stream ->
                scanStreamForXrayVersion(stream)
            }
            else -> null
        }

        if (!detected.isNullOrBlank() && isConcreteVersion(detected)) {
            updateCache(context, coreId, detected, isRuntimeVerified = false)
            return detected
        }

        val buildVer = normalizeVersion(buildConfigVersion)
        if (isConcreteVersion(buildVer)) return buildVer
        return null
    }

    /**
     * Resolves versions for all bundled cores in [supportedCores] using cached runtime data,
     * build-time labels, pure-Java BuildConfig reflection, and pure-byte `.so`/APK scanning.
     * Safe to invoke from a background dispatcher inside the UI process (never calls `dlopen()`).
     */
    fun detectVersionsMap(
        context: Context,
        supportedCores: List<com.example.data.model.SupportedCoreEntry>
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (core in supportedCores) {
            if (!core.isBundled) continue
            if (core.id != CORE_SINGBOX && core.id != CORE_AMNEZIA && core.id != CORE_XRAY) continue
            val detected = detectVersion(
                context = context,
                coreId = core.id,
                buildConfigVersion = core.versionLabel
            )
            if (!detected.isNullOrBlank() && isConcreteVersion(detected)) {
                result[core.id] = detected
            }
        }
        return result
    }

    /**
     * Pure-byte scanner for `sing-box` / `sing-box-lx` Go binaries (`libgojni.so` / `libbox.so`).
     *
     * Priority:
     * 1. Go `-ldflags -X .../constant.Version=<ver>` (exact string returned by `Libbox.version()`).
     * 2. Go BuildInfo main module version (`mod\tgithub.com/...`).
     * 3. Highest SemVer `-lx.<N>` match across the entire binary (never stops at an early stale `.rodata` match).
     * 4. Go BuildInfo `dep\t...` version.
     * 5. Embedded `sing-box/<ver>` banner or `vcs.revision`.
     */
    fun scanStreamForSingBoxVersion(input: InputStream): String? {
        var ldVersion: String? = null
        var mainModVersion: String? = null
        var depModVersion: String? = null
        var bestLxVersion: String? = null
        var bannerVersion: String? = null
        var vcsRev: String? = null
        var vcsDate: String? = null

        scanAsciiChunks(input) { text ->
            if (ldVersion == null) {
                SINGBOX_LDFLAGS_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    val normalized = normalizeVersion(found)
                    if (isConcreteVersion(normalized)) {
                        ldVersion = normalized
                    }
                }
            }
            if (mainModVersion == null) {
                SINGBOX_MAIN_MOD_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    if (!found.contains("0.0.0-")) {
                        mainModVersion = normalizeVersion(found)
                    }
                }
            }
            if (depModVersion == null) {
                SINGBOX_DEP_MOD_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    if (!found.contains("0.0.0-")) {
                        depModVersion = normalizeVersion(found)
                    }
                }
            }
            SINGBOX_LX_REGEX.findAll(text).forEach { match ->
                val candidate = normalizeVersion(match.groupValues.getOrNull(1).orEmpty())
                if (isConcreteVersion(candidate)) {
                    val currentBest = bestLxVersion
                    if (currentBest == null || isHigherVersionString(candidate, currentBest)) {
                        bestLxVersion = candidate
                    }
                }
            }
            if (bannerVersion == null) {
                SINGBOX_BANNER_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    bannerVersion = normalizeVersion(found)
                }
            }
            if (vcsRev == null) {
                VCS_REV_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { rev ->
                    vcsRev = rev.take(7)
                }
            }
            if (vcsDate == null) {
                VCS_TIME_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { date ->
                    vcsDate = date
                }
            }
            // Only stop early on exact Go -ldflags constant.Version (same value as Libbox.version()).
            ldVersion != null
        }

        return ldVersion
            ?: mainModVersion
            ?: bestLxVersion
            ?: depModVersion
            ?: bannerVersion
            ?: vcsRev?.let { rev -> if (vcsDate != null) "git-$rev ($vcsDate)" else "git-$rev" }
    }

    private fun isHigherVersionString(candidate: String, current: String): Boolean {
        val cNums = parseNumericTuple(candidate) ?: return false
        val bNums = parseNumericTuple(current) ?: return true
        for (i in 0 until 3) {
            if (cNums[i] != bNums[i]) return cNums[i] > bNums[i]
        }
        val cLx = LX_NUM_REGEX.find(candidate)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val bLx = LX_NUM_REGEX.find(current)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        if (cLx != bLx) return cLx > bLx
        val cPre = parsePreRank(candidate)
        val bPre = parsePreRank(current)
        if (cPre == null && bPre != null) return true
        if (cPre != null && bPre == null) return false
        if (cPre == null || bPre == null) return false
        return if (cPre.first != bPre.first) cPre.first > bPre.first else cPre.second > bPre.second
    }

    private fun parseNumericTuple(raw: String): IntArray? {
        val m = VERSION_NUM_REGEX.find(raw) ?: return null
        return intArrayOf(
            m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0,
            m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0,
            m.groupValues.getOrNull(3)?.toIntOrNull() ?: 0
        )
    }

    private fun parsePreRank(raw: String): Pair<Int, Int>? {
        val m = PRE_NUM_REGEX.find(raw) ?: return null
        val stage = when (m.groupValues[1].lowercase()) {
            "dev" -> 0
            "alpha" -> 1
            "beta" -> 2
            "pre" -> 3
            "rc" -> 4
            else -> 1
        }
        val num = m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
        return stage to num
    }

    /**
     * Pure-byte scanner for `amneziawg-go` / `wireguard-go` Go binaries (`libwg-go.so` / `libawg-go.so`).
     */
    fun scanStreamForAmneziaVersion(input: InputStream): String? {
        var modVersion: String? = null
        var bannerVersion: String? = null
        var wgModVersion: String? = null
        var vcsRev: String? = null
        var vcsDate: String? = null

        scanAsciiChunks(input) { text ->
            if (modVersion == null) {
                AMNEZIA_MOD_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    if (!found.contains("0.0.0-")) {
                        modVersion = normalizeVersion(found)
                    }
                }
            }
            if (bannerVersion == null) {
                AMNEZIA_BANNER_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    bannerVersion = normalizeVersion(found)
                }
            }
            if (wgModVersion == null) {
                WG_GO_MOD_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    if (!found.contains("0.0.0-")) {
                        wgModVersion = normalizeVersion(found)
                    }
                }
            }
            if (vcsRev == null) {
                VCS_REV_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { rev ->
                    vcsRev = rev.take(7)
                }
            }
            if (vcsDate == null) {
                VCS_TIME_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { date ->
                    vcsDate = date
                }
            }
            modVersion != null
        }

        return modVersion
            ?: bannerVersion
            ?: wgModVersion
            ?: vcsRev?.let { rev -> if (vcsDate != null) "git-$rev ($vcsDate)" else "git-$rev" }
    }

    /**
     * Pure-byte scanner for `xray-core` Go binaries (`libgojni.so`).
     */
    fun scanStreamForXrayVersion(input: InputStream): String? {
        var modVersion: String? = null
        var ldVersion: String? = null
        var bannerVersion: String? = null
        var vcsRev: String? = null
        var vcsDate: String? = null

        scanAsciiChunks(input) { text ->
            if (modVersion == null) {
                XRAY_MOD_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    if (!found.contains("0.0.0-")) {
                        modVersion = normalizeVersion(found)
                    }
                }
            }
            if (ldVersion == null) {
                XRAY_LDFLAGS_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    val normalized = normalizeVersion(found)
                    if (isConcreteVersion(normalized)) {
                        ldVersion = normalized
                    }
                }
            }
            if (bannerVersion == null) {
                XRAY_BANNER_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { found ->
                    bannerVersion = normalizeVersion(found)
                }
            }
            if (vcsRev == null) {
                VCS_REV_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { rev ->
                    vcsRev = rev.take(7)
                }
            }
            if (vcsDate == null) {
                VCS_TIME_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { date ->
                    vcsDate = date
                }
            }
            modVersion != null
        }

        return modVersion
            ?: ldVersion
            ?: bannerVersion
            ?: vcsRev?.let { rev -> if (vcsDate != null) "git-$rev ($vcsDate)" else "git-$rev" }
    }

    private fun scanCoreLibraries(
        context: Context,
        candidateNames: List<String>,
        scanner: (InputStream) -> String?
    ): String? {
        // 1. Try extracted nativeLibraryDir first (fast direct FileInputStream)
        val nativeDir = runCatching {
            context.applicationInfo?.nativeLibraryDir?.let { File(it) }
        }.getOrNull()
        if (nativeDir != null && nativeDir.isDirectory) {
            for (name in candidateNames) {
                val f = File(nativeDir, name)
                if (f.isFile && f.canRead()) {
                    val found = runCatching { f.inputStream().buffered().use(scanner) }.getOrNull()
                    if (!found.isNullOrBlank()) return found
                }
            }
        }

        // 2. Fallback: stream directly from installed APK ZIP (handles extractNativeLibs=false or split APKs)
        val apkPaths = buildList {
            context.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let(::add)
            context.applicationInfo?.splitSourceDirs?.forEach { p ->
                if (p.isNotBlank()) add(p)
            }
        }
        val preferredAbis = Build.SUPPORTED_ABIS.toList()
        for (apkPath in apkPaths) {
            val apkFile = File(apkPath)
            if (!apkFile.isFile || !apkFile.canRead()) continue
            val found = runCatching {
                ZipFile(apkFile).use { zip ->
                    for (name in candidateNames) {
                        val entry = preferredAbis.firstNotNullOfOrNull { abi ->
                            zip.getEntry("lib/$abi/$name")
                        } ?: zip.entries().asSequence().firstOrNull { e ->
                            !e.isDirectory && e.name.startsWith("lib/") && e.name.endsWith("/$name")
                        }
                        if (entry != null) {
                            val res = zip.getInputStream(entry).buffered().use(scanner)
                            if (!res.isNullOrBlank()) return@use res
                        }
                    }
                    null
                }
            }.getOrNull()
            if (!found.isNullOrBlank()) return found
        }

        return null
    }

    private fun detectAmneziaJavaBuildConfigVersion(context: Context): String? {
        val candidates = listOf(
            "org.amnezia.awg.BuildConfig",
            "org.amnezia.awg.tunnel.BuildConfig",
            "com.wireguard.android.BuildConfig"
        )
        for (clsName in candidates) {
            val ver = runCatching {
                val cls = Class.forName(clsName, true, context.classLoader)
                val field = cls.fields.firstOrNull {
                    it.name == "VERSION_NAME" && it.type == String::class.java
                } ?: return@runCatching null
                val value = field.get(null)?.toString()?.trim().orEmpty()
                normalizeVersion(value).takeIf { isConcreteVersion(it) }
            }.getOrNull()
            if (!ver.isNullOrBlank()) return ver
        }
        return null
    }

    private fun scanAsciiChunks(input: InputStream, onChunk: (String) -> Boolean) {
        val buffer = ByteArray(CHUNK_SIZE)
        var tail = ByteArray(0)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            val combined = if (tail.isEmpty()) {
                buffer.copyOf(read)
            } else {
                ByteArray(tail.size + read).also { out ->
                    System.arraycopy(tail, 0, out, 0, tail.size)
                    System.arraycopy(buffer, 0, out, tail.size, read)
                }
            }
            // Keep printable ASCII + tab/newline so Go BuildInfo lines match cleanly
            val text = String(combined, StandardCharsets.ISO_8859_1)
            if (onChunk(text)) return
            val keep = minOf(OVERLAP_SIZE, combined.size)
            tail = combined.copyOfRange(combined.size - keep, combined.size)
        }
    }

    fun normalizeVersion(raw: String): String {
        val trimmed = raw.trim().trim('"', '\'', ',', ';')
        if (trimmed.isEmpty()) return ""
        XRAY_RUNTIME_BANNER_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
        return trimmed
    }

    private fun currentApkFingerprint(context: Context): String {
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            val apkLen = context.applicationInfo?.sourceDir
                ?.takeIf { it.isNotBlank() }
                ?.let { File(it).takeIf(File::isFile)?.length() }
                ?: 0L
            val nativeSig = context.applicationInfo?.nativeLibraryDir
                ?.takeIf { it.isNotBlank() }
                ?.let { dir ->
                    listOf("libgojni.so", "libbox.so", "libwg-go.so")
                        .mapNotNull { name ->
                            File(dir, name).takeIf(File::isFile)?.let { "$name:${it.length()}:${it.lastModified()}" }
                        }
                        .joinToString(",")
                }
                .orEmpty()
            "v2:${info.lastUpdateTime}:$apkLen:$nativeSig"
        }.getOrDefault("v2:0:0:")
    }

    private fun readCacheJson(context: Context): JSONObject? {
        return runCatching {
            val file = File(context.applicationContext.filesDir, CACHE_FILE_NAME)
            if (!file.isFile) return@runCatching null
            val obj = JSONObject(file.readText(StandardCharsets.UTF_8))
            val expectedFp = currentApkFingerprint(context)
            val cachedFp = obj.optString("apkFingerprint", "")
            if (cachedFp != expectedFp) {
                // APK or native core library changed — invalidate stale cached core versions
                return@runCatching null
            }
            obj
        }.getOrNull()
    }

    @Synchronized
    private fun updateCache(
        context: Context,
        coreId: String,
        version: String,
        isRuntimeVerified: Boolean
    ) {
        runCatching {
            val fp = currentApkFingerprint(context)
            val root = readCacheJson(context) ?: JSONObject()
            root.put("apkFingerprint", fp)
            val bucketKey = if (isRuntimeVerified) "runtime" else "scanned"
            val bucket = root.optJSONObject(bucketKey) ?: JSONObject()
            bucket.put(coreId, version)
            root.put(bucketKey, bucket)

            val target = File(context.applicationContext.filesDir, CACHE_FILE_NAME)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "$CACHE_FILE_NAME.tmp")
            tmp.writeText(root.toString(), StandardCharsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(root.toString(), StandardCharsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
