import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
  alias(libs.plugins.android.library)
}

val enableXrayAutoDownload = providers.gradleProperty("vpn.core.enableXrayAutoDownload")
  .map { !it.equals("false", ignoreCase = true) }
  .getOrElse(true)
val xrayReleaseTag = providers.gradleProperty("vpn.core.xrayReleaseTag")
  .orElse("v26.12.11")
  .get()
val singBoxAarUrl = providers.gradleProperty("vpn.core.singBoxAarUrl")
  .orElse("")
  .get()
val abiFilter = providers.gradleProperty("vpn.core.abiFilter")
  .orElse("")
  .get()

val amneziaPrefixes = listOf("amneziawg", "amnezia-wg", "awg", "tunnel-amnezia")
val localAmneziaSearchDirs = listOf(
  layout.projectDirectory.dir("libs").asFile,
  rootProject.file("app/libs")
)
fun aarIsAmneziaAndroid(file: File): Boolean {
  if (!file.isFile || !file.name.lowercase().endsWith(".aar")) return false
  return runCatching {
    ZipFile(file).use { zip ->
      val classesEntry = zip.getEntry("classes.jar") ?: return@use false
      zip.getInputStream(classesEntry).use { raw ->
        ZipInputStream(raw).use { jis ->
          var entry = jis.nextEntry
          while (entry != null) {
            if (entry.name == "org/amnezia/awg/backend/GoBackend.class" ||
              entry.name == "org/amnezia/awg/GoBackend.class"
            ) {
              return@use true
            }
            entry = jis.nextEntry
          }
          false
        }
      }
    }
  }.getOrDefault(false)
}
fun findLocalAmneziaAar(): File? {
  for (dir in localAmneziaSearchDirs) {
    if (!dir.isDirectory) continue
    for (prefix in amneziaPrefixes) {
      val exact = File(dir, "$prefix.aar")
      if (exact.isFile) return exact
      val versioned = dir.listFiles { f ->
        val lower = f.name.lowercase()
        f.isFile && lower.endsWith(".aar") && (lower.startsWith("$prefix-") || lower.startsWith("${prefix}_"))
      }?.sortedByDescending { it.name }?.firstOrNull()
      if (versioned != null) return versioned
    }
    val byClass = dir.listFiles { f ->
      f.isFile && f.name.lowercase().endsWith(".aar") && aarIsAmneziaAndroid(f)
    }?.sortedByDescending { it.name }?.firstOrNull()
    if (byClass != null) return byClass
  }
  return null
}
fun scanAmneziaVersionInAarBinary(file: File): String {
  if (!file.isFile || !file.name.lowercase().endsWith(".aar")) return ""
  val manifestVerRegex = Regex("""android:versionName="([^"]+)"""")
  val modRegex = Regex("""(?:mod|dep)\tgithub\.com/amnezia-vpn/amneziawg-go\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""")
  val bannerRegex = Regex("""amneziawg(?:-go)?[/ v:](v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""", RegexOption.IGNORE_CASE)
  val wgModRegex = Regex("""(?:mod|dep)\tgolang\.zx2c4\.com/wireguard\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""")
  val vcsRevRegex = Regex("""build\tvcs\.revision=([0-9a-f]{7,40})""")
  val vcsTimeRegex = Regex("""build\tvcs\.time=(\d{4}-\d{2}-\d{2})""")
  return runCatching {
    ZipFile(file).use { zip ->
      // 1. Check AndroidManifest.xml versionName if present
      zip.getEntry("AndroidManifest.xml")?.let { mf ->
        val xml = zip.getInputStream(mf).bufferedReader().use { it.readText() }
        val ver = manifestVerRegex.find(xml)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (ver.isNotBlank() && ver.any(Char::isDigit)) return@use ver
      }
  // 2. Scan jni/<abi>/libwg-go.so (or libawg-go.so / libam-go.so) for Go BuildInfo
      val preferredNames = listOf("libwg-go.so", "libawg-go.so", "libam-go.so")
      val soEntry = zip.entries().asSequence()
        .filter { !it.isDirectory && it.name.startsWith("jni/") && it.name.endsWith(".so") }
        .sortedBy { entry ->
          val fileName = entry.name.substringAfterLast('/')
          val nameRank = preferredNames.indexOf(fileName).let { if (it >= 0) it else preferredNames.size }
          val abiRank = if (entry.name.contains("arm64-v8a")) 0 else 1
          nameRank * 10 + abiRank
        }
        .firstOrNull() ?: return@use ""
      var modFound = ""
      var bannerFound = ""
      var wgFound = ""
      var vcsRev = ""
      var vcsDate = ""
      zip.getInputStream(soEntry).buffered().use { input ->
        val buf = ByteArray(256 * 1024)
        var tail = ByteArray(0)
        while (true) {
          val read = input.read(buf)
          if (read <= 0) break
          val combined = if (tail.isEmpty()) buf.copyOf(read) else ByteArray(tail.size + read).also { out ->
            System.arraycopy(tail, 0, out, 0, tail.size)
            System.arraycopy(buf, 0, out, tail.size, read)
          }
          val text = String(combined, Charsets.ISO_8859_1)
          if (modFound.isEmpty()) {
            modRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { !it.contains("0.0.0-") }?.let { modFound = it }
          }
          if (bannerFound.isEmpty()) {
            bannerRegex.find(text)?.groupValues?.getOrNull(1)?.let { bannerFound = it }
          }
          if (wgFound.isEmpty()) {
            wgModRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { !it.contains("0.0.0-") }?.let { wgFound = it }
          }
          if (vcsRev.isEmpty()) {
            vcsRevRegex.find(text)?.groupValues?.getOrNull(1)?.let { vcsRev = it.take(7) }
          }
          if (vcsDate.isEmpty()) {
            vcsTimeRegex.find(text)?.groupValues?.getOrNull(1)?.let { vcsDate = it }
          }
          if (modFound.isNotEmpty()) break
          val keep = minOf(1024, combined.size)
          tail = combined.copyOfRange(combined.size - keep, combined.size)
        }
      }
      modFound
        .ifEmpty { bannerFound }
        .ifEmpty { wgFound }
        .ifEmpty { if (vcsRev.isNotEmpty()) (if (vcsDate.isNotEmpty()) "git-$vcsRev ($vcsDate)" else "git-$vcsRev") else "" }
    }
  }.getOrDefault("")
}

fun extractAmneziaVersion(file: File?): String {
  if (file == null) return ""
  val fromBinary = scanAmneziaVersionInAarBinary(file)
  if (fromBinary.isNotBlank()) return fromBinary
  var base = file.name.removeSuffix(".aar").removeSuffix(".AAR")
  for (prefix in amneziaPrefixes) {
    if (base.lowercase().startsWith("$prefix-")) {
      base = base.substring(prefix.length + 1)
      break
    } else if (base.lowercase().startsWith("${prefix}_")) {
      base = base.substring(prefix.length + 1)
      break
    } else if (base.equals(prefix, ignoreCase = true)) {
      return ""
    }
  }
  return base.trim('-', '_', ' ').takeIf { it.any(Char::isDigit) }.orEmpty()
}

fun aarHasGoSeq(file: File): Boolean {
  if (!file.isFile || !file.name.lowercase().endsWith(".aar")) return false
  return runCatching {
    ZipFile(file).use { zip ->
      val classesEntry = zip.getEntry("classes.jar") ?: return@use false
      zip.getInputStream(classesEntry).use { raw ->
        ZipInputStream(raw).use { jis ->
          var entry = jis.nextEntry
          while (entry != null) {
            if (entry.name == "go/Seq.class" || entry.name == "go/Seq\$GoObject.class") {
              return@use true
            }
            entry = jis.nextEntry
          }
          false
        }
      }
    }
  }.getOrDefault(false)
}

val localAmneziaAar = findLocalAmneziaAar()
val localAmneziaIsGomobile = localAmneziaAar != null && aarHasGoSeq(localAmneziaAar)
val hasActiveLocalAmneziaAar = localAmneziaAar != null && !localAmneziaIsGomobile
val localAmneziaVersion = if (hasActiveLocalAmneziaAar) extractAmneziaVersion(localAmneziaAar) else ""

if (localAmneziaAar != null && localAmneziaIsGomobile) {
  logger.warn(
    "[VbPN :cores] ${localAmneziaAar.name} contains go.Seq (gomobile bind) and was skipped. " +
      "Build :tunnel:assembleRelease from amnezia-vpn/amneziawg-android (libwg-go.so, no go.Seq) to pair it with libbox.aar."
  )
} else if (hasActiveLocalAmneziaAar) {
  logger.lifecycle(
    "[VbPN :cores] Local AmneziaWG Android AAR detected: ${localAmneziaAar!!.name} " +
      "(version='${localAmneziaVersion.ifBlank { "unversioned" }}')."
  )
}

android {
  namespace = "com.example.cores"
  compileSdk { version = release(37) { minorApiLevel = 0 } }

  defaultConfig {
    minSdk = 24

    val reportedAmneziaVersion = if (hasActiveLocalAmneziaAar) localAmneziaVersion.ifBlank { "local" } else ""
    buildConfigField("String", "AMNEZIAWG_VERSION", "\"$reportedAmneziaVersion\"")
    buildConfigField("boolean", "AMNEZIAWG_LOCAL_AAR", hasActiveLocalAmneziaAar.toString())
    buildConfigField("String", "AMNEZIAWG_AAR_NAME", "\"${if (hasActiveLocalAmneziaAar) localAmneziaAar?.name.orEmpty() else ""}\"")
    buildConfigField("String", "XRAY_RELEASE_TAG", "\"$xrayReleaseTag\"")
    buildConfigField("String", "ABI_FILTER", "\"$abiFilter\"")

    consumerProguardFiles("consumer-rules.pro")
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    isCoreLibraryDesugaringEnabled = true
  }

  buildFeatures {
    buildConfig = true
  }
}

dependencies {
  coreLibraryDesugaring(libs.desugar.jdk.libs)
  implementation(libs.androidx.core.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
}

/**
 * Configuration-cache-safe Gradle task that fetches prebuilt open-source VPN core AARs
 * from GitHub Releases into `cores/libs/`:
 * - Xray-core (`libv2ray.aar` from `2dust/AndroidLibXrayLite`)
 * - Optional sing-box (`libbox.aar` from `vpn.core.singBoxAarUrl`)
 *
 * Run with: `./gradlew :cores:downloadVpnCores`
 * Force re-download: `./gradlew :cores:downloadVpnCores -PforceDownloadCores=true`
 */
abstract class DownloadVpnCoresTask : DefaultTask() {

  @get:Input
  abstract val enableXray: Property<Boolean>

  @get:Input
  abstract val xrayTag: Property<String>

  @get:Input
  abstract val singBoxUrl: Property<String>

  @get:Input
  abstract val forceRedownload: Property<Boolean>

  @get:OutputDirectory
  abstract val outputLibsDir: DirectoryProperty

  @TaskAction
  fun downloadCores() {
    val libsDir = outputLibsDir.get().asFile.apply { mkdirs() }
    val force = forceRedownload.get()

    if (enableXray.get()) {
      val tag = xrayTag.get().trim().ifBlank { "v26.12.11" }
      val xrayUrl = "https://github.com/2dust/AndroidLibXrayLite/releases/download/$tag/libv2ray.aar"
      downloadFileSafely(
        url = xrayUrl,
        destination = File(libsDir, "libv2ray.aar"),
        force = force,
        label = "Xray-core (AndroidLibXrayLite $tag)"
      )
    } else {
      logger.lifecycle("[VbPN :cores] Xray-core auto-download disabled (vpn.core.enableXrayAutoDownload=false)")
    }

    val customSingBox = singBoxUrl.get().trim()
    if (customSingBox.isNotBlank()) {
      downloadFileSafely(
        url = customSingBox,
        destination = File(libsDir, "libbox.aar"),
        force = force,
        label = "sing-box (libbox.aar)"
      )
    }
  }

  private fun downloadFileSafely(
    url: String,
    destination: File,
    force: Boolean,
    label: String
  ) {
    if (destination.exists() && destination.length() > 100_000L && !force) {
      logger.lifecycle("[VbPN :cores] $label already present (${destination.length() / 1024} KB): ${destination.name}")
      return
    }

    logger.lifecycle("[VbPN :cores] Downloading $label from $url ...")
    val tmpFile = File(destination.parentFile, "${destination.name}.tmp")
    try {
      var currentUrl = url
      var redirects = 0
      var conn: HttpURLConnection
      while (true) {
        conn = URI(currentUrl).toURL().openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 20_000
        conn.readTimeout = 120_000
        conn.setRequestProperty("User-Agent", "VbPN-Gradle-CoreFetcher/1.0")
        val code = conn.responseCode
        if (code in 300..399 && redirects < 8) {
          val next = conn.getHeaderField("Location")
          conn.disconnect()
          if (next.isNullOrBlank()) throw IllegalStateException("Redirect $code without Location header")
          currentUrl = next
          redirects++
        } else {
          break
        }
      }

      if (conn.responseCode !in 200..299) {
        val code = conn.responseCode
        conn.disconnect()
        logger.warn("[VbPN :cores] Failed to download $label (HTTP $code). Build will continue without ${destination.name}.")
        return
      }

      conn.inputStream.use { input ->
        tmpFile.outputStream().use { output ->
          input.copyTo(output, bufferSize = 65_536)
        }
      }
      conn.disconnect()

      if (tmpFile.length() < 100_000L) {
        tmpFile.delete()
        logger.warn("[VbPN :cores] Downloaded ${destination.name} is unexpectedly small; discarding.")
        return
      }
      if (destination.exists()) destination.delete()
      tmpFile.renameTo(destination)
      logger.lifecycle("[VbPN :cores] Saved ${destination.name} (${destination.length() / (1024 * 1024)} MB)")
    } catch (e: Exception) {
      tmpFile.delete()
      logger.warn("[VbPN :cores] Offline/error while fetching $label: ${e.message}. Build will continue gracefully.")
    }
  }
}

tasks.register<DownloadVpnCoresTask>("downloadVpnCores") {
  group = "vpn"
  description = "Downloads open-source VPN core AARs (Xray-core libv2ray.aar and optional sing-box libbox.aar) into cores/libs/."
  enableXray.set(enableXrayAutoDownload)
  xrayTag.set(xrayReleaseTag)
  singBoxUrl.set(singBoxAarUrl)
  forceRedownload.set(
    providers.gradleProperty("forceDownloadCores")
      .map { it.equals("true", ignoreCase = true) }
      .orElse(false)
  )
  outputLibsDir.set(layout.projectDirectory.dir("libs"))
}
