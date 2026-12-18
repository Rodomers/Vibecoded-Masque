import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
  alias(libs.plugins.android.library)
}

val enableAmneziaWg = providers.gradleProperty("vpn.core.enableAmneziaWg")
  .map { !it.equals("false", ignoreCase = true) }
  .getOrElse(true)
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

android {
  namespace = "com.example.cores"
  compileSdk { version = release(37) { minorApiLevel = 0 } }

  defaultConfig {
    minSdk = 24

    buildConfigField("String", "BUNDLED_CORE_VERSION", "\"v2.3.0\"")
    buildConfigField("boolean", "AMNEZIAWG_MAVEN_ENABLED", enableAmneziaWg.toString())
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

  // Official AmneziaWG / WireGuard Go userspace core directly from Maven Central
  if (enableAmneziaWg) {
    api(libs.amneziawg.android)
  }

  // Compile-only visibility into optional local .aar binaries (AGP 9 packages them via :app)
  compileOnly(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))
  compileOnly(fileTree(mapOf("dir" to "../app/libs", "include" to listOf("*.jar", "*.aar"))))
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
