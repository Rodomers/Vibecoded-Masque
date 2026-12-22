import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(37) { minorApiLevel = 0 } }

  defaultConfig {
    applicationId = "com.aistudio.masquevpn.krmtqv"
    minSdk = 24
    targetSdk = 37
    versionCode = 1
    versionName = "1.0"

    // Адрес GitHub-репозитория приложения для проверки новых релизов APK (формат "owner/repo" или URL).
    // Оставьте пустым "", чтобы отключить обновление приложения (например, при сборке для Google Play).
    buildConfigField("String", "APP_UPDATE_GITHUB_REPO", "\"\"")

    val abiFilterProp = providers.gradleProperty("vpn.core.abiFilter").orElse("").get().trim()
    if (abiFilterProp.isNotBlank()) {
      ndk {
        abiFilters += abiFilterProp.split(",").map { it.trim() }.filter { it.isNotBlank() }
      }
    }

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    isCoreLibraryDesugaringEnabled = true
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  packaging {
    jniLibs {
      // Compresses large Go/WireGuard native .so libraries inside the APK (saves ~45-55 MB)
      useLegacyPackaging = true
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  coreLibraryDesugaring(libs.desugar.jdk.libs)
  implementation(project(":cores"))

  // Any AAR that bundles `go/Seq.class` (from `gomobile bind` — e.g. libbox.aar, libv2ray.aar,
  // or a gomobile-built amneziawg.aar from amneziawg-go) conflicts with every other `go.Seq` AAR.
  // Android/Gradle can link at most ONE `go.Seq` / `libgojni.so` AAR per APK.
  // By contrast, a Gradle-built AAR from `amnezia-vpn/amneziawg-android` (`libam-go.so`, NO `go/Seq.class`)
  // CAN safely coexist alongside `libbox.aar`.
  val gomobileChoice = providers.gradleProperty("vpn.core.gomobileCore").orElse("auto").get().trim().lowercase()
  val singBoxPrefixes = listOf("libbox", "sing-box-lx", "singbox-lx", "sing-box", "singbox")
  val xrayPrefixes = listOf("libv2ray", "lbv2ray", "xray", "xray-core", "androidlibxraylite")
  val knownGomobilePrefixes = singBoxPrefixes + xrayPrefixes
  val amneziaPrefixes = listOf("amneziawg", "amnezia-wg", "awg", "tunnel-amnezia")
  val coreSearchDirs = listOf(file("${rootDir}/cores/libs"), file("libs"))

  data class AarInspection(
    val hasGoSeq: Boolean = false,
    val isSingBox: Boolean = false,
    val isXray: Boolean = false,
    val isAmnezia: Boolean = false
  )

  fun inspectAarClasses(file: File): AarInspection {
    if (!file.isFile || !file.name.lowercase().endsWith(".aar")) return AarInspection()
    return runCatching {
      ZipFile(file).use { zip ->
        val classesEntry = zip.getEntry("classes.jar") ?: return@use AarInspection()
        var hasGoSeq = false
        var isSingBox = false
        var isXray = false
        var isAmnezia = false
        zip.getInputStream(classesEntry).use { raw ->
          ZipInputStream(raw).use { jis ->
            var entry = jis.nextEntry
            while (entry != null) {
              when (entry.name) {
                "go/Seq.class", "go/Seq\$GoObject.class" -> hasGoSeq = true
                "io/nekohasekai/libbox/Libbox.class" -> isSingBox = true
                "libv2ray/Libv2ray.class" -> isXray = true
                "org/amnezia/awg/backend/GoBackend.class", "org/amnezia/awg/GoBackend.class" -> isAmnezia = true
              }
              entry = jis.nextEntry
            }
          }
        }
        AarInspection(hasGoSeq = hasGoSeq, isSingBox = isSingBox, isXray = isXray, isAmnezia = isAmnezia)
      }
    }.getOrDefault(AarInspection())
  }

  fun matchesPrefixes(file: File, prefixes: List<String>): Boolean {
    val lower = file.name.lowercase()
    return file.isFile && lower.endsWith(".aar") && prefixes.any {
      lower == "$it.aar" || lower.startsWith("$it-") || lower.startsWith("${it}_")
    }
  }

  fun scanGoSoEntry(file: File, preferredSoNames: List<String>, scanChunk: (String) -> Boolean) {
    if (!file.isFile || !file.name.lowercase().endsWith(".aar")) return
    runCatching {
      ZipFile(file).use { zip ->
        val soEntry = zip.entries().asSequence()
          .filter { !it.isDirectory && it.name.startsWith("jni/") && it.name.endsWith(".so") }
          .sortedBy { entry ->
            val fileName = entry.name.substringAfterLast('/')
            val nameIdx = preferredSoNames.indexOf(fileName).let { if (it >= 0) it else preferredSoNames.size }
            val abiRank = if (entry.name.contains("arm64-v8a")) 0 else 1
            nameIdx * 10 + abiRank
          }
          .firstOrNull() ?: return@use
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
            if (scanChunk(text)) break
            val keep = minOf(1024, combined.size)
            tail = combined.copyOfRange(combined.size - keep, combined.size)
          }
        }
      }
    }
  }

  fun scanSingBoxVersionInAarBinary(file: File): String {
    val lxRegex = Regex("""(v?1\.\d+\.\d+-lx\.?\d+(?:-(?:rc|beta|alpha)[.\d]*)?)""", RegexOption.IGNORE_CASE)
    val mainModRegex = Regex("""mod\tgithub\.com/(?:Leadaxe/sing-box-lx|sagernet/sing-box)\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""", RegexOption.IGNORE_CASE)
    val depModRegex = Regex("""dep\tgithub\.com/(?:Leadaxe/sing-box-lx|sagernet/sing-box)\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""", RegexOption.IGNORE_CASE)
    val ldflagsRegex = Regex("""-X[= ]+['"]?[A-Za-z0-9_./-]*/constant\.Version=([^"'\s\t\u0000\\]+)""", RegexOption.IGNORE_CASE)
    val bannerRegex = Regex("""sing-box[/ ](v?1\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""", RegexOption.IGNORE_CASE)
    val vcsRevRegex = Regex("""build\tvcs\.revision=([0-9a-f]{7,40})""")
    val vcsTimeRegex = Regex("""build\tvcs\.time=(\d{4}-\d{2}-\d{2})""")
    val verNumRegex = Regex("""(\d+)(?:\.(\d+))?(?:\.(\d+))?""")
    val lxNumRegex = Regex("""-lx\.?(\d+)""", RegexOption.IGNORE_CASE)
    fun isHigherLx(cand: String, cur: String): Boolean {
      val cm = verNumRegex.find(cand) ?: return false
      val bm = verNumRegex.find(cur) ?: return true
      for (i in 1..3) {
        val c = cm.groupValues.getOrNull(i)?.toIntOrNull() ?: 0
        val b = bm.groupValues.getOrNull(i)?.toIntOrNull() ?: 0
        if (c != b) return c > b
      }
      val cLx = lxNumRegex.find(cand)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
      val bLx = lxNumRegex.find(cur)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
      return cLx > bLx
    }
    var ldFound = ""
    var mainModFound = ""
    var depModFound = ""
    var bestLxFound = ""
    var bannerFound = ""
    var vcsRev = ""
    var vcsDate = ""
    scanGoSoEntry(file, listOf("libgojni.so", "libbox.so")) { text ->
      if (ldFound.isEmpty()) ldflagsRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { it.any(Char::isDigit) }?.let { ldFound = it }
      if (mainModFound.isEmpty()) mainModRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { !it.contains("0.0.0-") }?.let { mainModFound = it }
      if (depModFound.isEmpty()) depModRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { !it.contains("0.0.0-") }?.let { depModFound = it }
      lxRegex.findAll(text).forEach { m ->
        val cand = m.groupValues.getOrNull(1).orEmpty()
        if (cand.isNotEmpty() && (bestLxFound.isEmpty() || isHigherLx(cand, bestLxFound))) {
          bestLxFound = cand
        }
      }
      if (bannerFound.isEmpty()) bannerRegex.find(text)?.groupValues?.getOrNull(1)?.let { bannerFound = it }
      if (vcsRev.isEmpty()) vcsRevRegex.find(text)?.groupValues?.getOrNull(1)?.let { vcsRev = it.take(7) }
      if (vcsDate.isEmpty()) vcsTimeRegex.find(text)?.groupValues?.getOrNull(1)?.let { vcsDate = it }
      ldFound.isNotEmpty()
    }
    return ldFound
      .ifEmpty { mainModFound }
      .ifEmpty { bestLxFound }
      .ifEmpty { depModFound }
      .ifEmpty { bannerFound }
      .ifEmpty { if (vcsRev.isNotEmpty()) (if (vcsDate.isNotEmpty()) "git-$vcsRev ($vcsDate)" else "git-$vcsRev") else "" }
  }

  fun scanXrayVersionInAarBinary(file: File): String {
    val modRegex = Regex("""(?:mod|dep)\tgithub\.com/xtls/xray-core\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""", RegexOption.IGNORE_CASE)
    val ldflagsRegex = Regex("""-X[= ]+['"]?github\.com/xtls/xray-core/core\.(?:build|version)=([^"'\s\t\u0000]+)""", RegexOption.IGNORE_CASE)
    val bannerRegex = Regex("""Xray[/ ]+(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""")
    val vcsRevRegex = Regex("""build\tvcs\.revision=([0-9a-f]{7,40})""")
    val vcsTimeRegex = Regex("""build\tvcs\.time=(\d{4}-\d{2}-\d{2})""")
    var modFound = ""
    var ldFound = ""
    var bannerFound = ""
    var vcsRev = ""
    var vcsDate = ""
    scanGoSoEntry(file, listOf("libgojni.so", "libv2ray.so")) { text ->
      if (modFound.isEmpty()) modRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { !it.contains("0.0.0-") }?.let { modFound = it }
      if (ldFound.isEmpty()) ldflagsRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { it.any(Char::isDigit) }?.let { ldFound = it }
      if (bannerFound.isEmpty()) bannerRegex.find(text)?.groupValues?.getOrNull(1)?.let { bannerFound = it }
      if (vcsRev.isEmpty()) vcsRevRegex.find(text)?.groupValues?.getOrNull(1)?.let { vcsRev = it.take(7) }
      if (vcsDate.isEmpty()) vcsTimeRegex.find(text)?.groupValues?.getOrNull(1)?.let { vcsDate = it }
      modFound.isNotEmpty()
    }
    return modFound
      .ifEmpty { ldFound }
      .ifEmpty { bannerFound }
      .ifEmpty { if (vcsRev.isNotEmpty()) (if (vcsDate.isNotEmpty()) "git-$vcsRev ($vcsDate)" else "git-$vcsRev") else "" }
  }

  fun extractVersionFromFileName(file: File?, prefixes: List<String>): String {
    if (file == null) return ""
    var base = file.name.removeSuffix(".aar").removeSuffix(".AAR")
    for (p in prefixes.sortedByDescending { it.length }) {
      val lower = base.lowercase()
      if (lower.startsWith("$p-legacy-")) { base = base.substring(p.length + 8); break }
      if (lower.startsWith("$p-legacy_")) { base = base.substring(p.length + 8); break }
      if (lower.startsWith("$p-")) { base = base.substring(p.length + 1); break }
      if (lower.startsWith("${p}_")) { base = base.substring(p.length + 1); break }
      if (lower == p) return ""
    }
    return base.trim('-', '_', ' ').takeIf { it.any(Char::isDigit) }.orEmpty()
  }

  fun extractSingBoxVersion(file: File?): String {
    if (file == null) return ""
    return scanSingBoxVersionInAarBinary(file).ifBlank { extractVersionFromFileName(file, singBoxPrefixes) }
  }

  fun extractXrayVersion(file: File?): String {
    if (file == null) return ""
    return scanXrayVersionInAarBinary(file).ifBlank { extractVersionFromFileName(file, xrayPrefixes) }
  }

  val allLocalLibs = coreSearchDirs
    .filter { it.isDirectory }
    .flatMap { dir ->
      dir.listFiles { f -> f.isFile && (f.extension.equals("aar", true) || f.extension.equals("jar", true)) }.orEmpty().toList()
    }

  val inspectionCache = allLocalLibs.filter { it.extension.equals("aar", true) }.associateWith { inspectAarClasses(it) }
  fun isGomobileAar(file: File): Boolean =
    (inspectionCache[file]?.hasGoSeq == true) || matchesPrefixes(file, knownGomobilePrefixes)
  fun isSingBoxAar(file: File): Boolean =
    (inspectionCache[file]?.isSingBox == true) || matchesPrefixes(file, singBoxPrefixes)
  fun isXrayAar(file: File): Boolean =
    (inspectionCache[file]?.isXray == true) || matchesPrefixes(file, xrayPrefixes)
  fun isAmneziaAar(file: File): Boolean =
    (inspectionCache[file]?.isAmnezia == true) || matchesPrefixes(file, amneziaPrefixes)

  val singBoxAar = allLocalLibs.filter { it.extension.equals("aar", true) && isSingBoxAar(it) }.sortedByDescending { it.name }.firstOrNull()
  val xrayAar = allLocalLibs.filter { it.extension.equals("aar", true) && isXrayAar(it) }.sortedByDescending { it.name }.firstOrNull()
  val localAmneziaAar = allLocalLibs.filter { it.extension.equals("aar", true) && isAmneziaAar(it) }.sortedByDescending { it.name }.firstOrNull()
  val localAmneziaIsGomobile = localAmneziaAar != null && (inspectionCache[localAmneziaAar]?.hasGoSeq == true)

  val selectedGomobileAar = when (gomobileChoice) {
    "singbox", "libbox" -> singBoxAar ?: xrayAar
    "xray", "libv2ray" -> xrayAar ?: singBoxAar
    "none" -> null
    else -> singBoxAar ?: xrayAar // auto: prefer unified Leadaxe/sing-box-lx
  }

  val selectedIsSingBox = selectedGomobileAar != null && isSingBoxAar(selectedGomobileAar)
  val selectedIsXray = selectedGomobileAar != null && isXrayAar(selectedGomobileAar)
  val activeLocalAmneziaAar = localAmneziaAar?.takeIf { !localAmneziaIsGomobile }
  val detectedSingBoxVersion = if (selectedIsSingBox) extractSingBoxVersion(selectedGomobileAar) else ""
  val detectedXrayVersion = if (selectedIsXray) extractXrayVersion(selectedGomobileAar) else ""
  val skippedXrayAarName = if (xrayAar != null && xrayAar.canonicalPath != selectedGomobileAar?.canonicalPath) xrayAar.name else ""
  val skippedSingBoxAarName = if (singBoxAar != null && singBoxAar.canonicalPath != selectedGomobileAar?.canonicalPath) singBoxAar.name else ""

  android.defaultConfig.apply {
    buildConfigField("boolean", "SINGBOX_BUNDLED", selectedIsSingBox.toString())
    buildConfigField("String", "SINGBOX_AAR_NAME", "\"${selectedGomobileAar?.name?.takeIf { selectedIsSingBox }.orEmpty()}\"")
    buildConfigField("String", "SINGBOX_BUNDLED_VERSION", "\"$detectedSingBoxVersion\"")
    buildConfigField("boolean", "XRAY_BUNDLED", selectedIsXray.toString())
    buildConfigField("String", "XRAY_AAR_NAME", "\"${selectedGomobileAar?.name?.takeIf { selectedIsXray }.orEmpty()}\"")
    buildConfigField("String", "XRAY_BUNDLED_VERSION", "\"$detectedXrayVersion\"")
    buildConfigField("String", "XRAY_SKIPPED_AAR_NAME", "\"$skippedXrayAarName\"")
    buildConfigField("String", "SINGBOX_SKIPPED_AAR_NAME", "\"$skippedSingBoxAarName\"")
    buildConfigField("String", "ACTIVE_GOMOBILE_AAR_NAME", "\"${selectedGomobileAar?.name.orEmpty()}\"")
    buildConfigField("boolean", "AMNEZIAWG_LOCAL_AAR", (activeLocalAmneziaAar != null).toString())
    buildConfigField("String", "AMNEZIAWG_AAR_NAME", "\"${activeLocalAmneziaAar?.name.orEmpty()}\"")
  }

  if (selectedGomobileAar != null) {
    val activeVer = if (selectedIsSingBox) detectedSingBoxVersion else detectedXrayVersion
    logger.lifecycle(
      "[VbPN :app] Active gomobile (go.Seq) core: ${selectedGomobileAar.name} " +
        "(version='${activeVer.ifBlank { "unknown" }}', vpn.core.gomobileCore=$gomobileChoice)."
    )
    implementation(files(selectedGomobileAar))
  }

  // Warn clearly if a second go.Seq AAR (e.g. libv2ray.aar alongside libbox.aar) is skipped
  allLocalLibs.filter { isGomobileAar(it) && it.canonicalPath != selectedGomobileAar?.canonicalPath }.forEach { skipped ->
    val hint = if (isXrayAar(skipped)) {
      "To build with Xray-core instead, set vpn.core.gomobileCore=xray in gradle.properties (or -Pvpn.core.gomobileCore=xray)."
    } else if (isSingBoxAar(skipped)) {
      "To build with sing-box-lx instead, set vpn.core.gomobileCore=singbox (or auto)."
    } else {
      "For AmneziaWG alongside libbox.aar, build :tunnel:assembleRelease from amnezia-vpn/amneziawg-android (no go.Seq)."
    }
    logger.warn(
      "[VbPN :app] Skipping ${skipped.name}: contains go.Seq / libgojni.so (conflicts with ${selectedGomobileAar?.name ?: "gomobileCore=none"}). $hint"
    )
  }

  if (activeLocalAmneziaAar != null) {
    logger.lifecycle("[VbPN :app] Active local AmneziaWG Android AAR: ${activeLocalAmneziaAar.name}.")
  }

  // Link ONLY non-gomobile (no go.Seq) local JARs/AARs alongside the single selected gomobile AAR
  val extraLibs = allLocalLibs.filter { !isGomobileAar(it) }
  if (extraLibs.isNotEmpty()) {
    implementation(files(*extraLibs.toTypedArray()))
  }

  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  // implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.work.runtime.ktx)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
  "ksp"(libs.moshi.kotlin.codegen)
}
