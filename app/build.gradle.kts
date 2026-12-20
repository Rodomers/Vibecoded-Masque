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
  val knownGomobilePrefixes = singBoxPrefixes + listOf("libv2ray")
  val amneziaPrefixes = listOf("amneziawg", "amnezia-wg", "awg", "tunnel-amnezia")
  val coreSearchDirs = listOf(file("${rootDir}/cores/libs"), file("libs"))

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

  fun matchesPrefixes(file: File, prefixes: List<String>): Boolean {
    val lower = file.name.lowercase()
    return file.isFile && lower.endsWith(".aar") && prefixes.any {
      lower == "$it.aar" || lower.startsWith("$it-") || lower.startsWith("${it}_")
    }
  }

  fun findCoreAar(vararg prefixes: String): File? {
    for (dir in coreSearchDirs) {
      if (!dir.isDirectory) continue
      for (prefix in prefixes) {
        val exact = File(dir, "$prefix.aar")
        if (exact.isFile) return exact
        val versioned = dir.listFiles { f ->
          val lower = f.name.lowercase()
          f.isFile && lower.endsWith(".aar") && (lower.startsWith("$prefix-") || lower.startsWith("${prefix}_"))
        }?.sortedByDescending { it.name }?.firstOrNull()
        if (versioned != null) return versioned
      }
    }
    return null
  }

  fun scanSingBoxVersionInAarBinary(file: File): String {
    if (!file.isFile || !file.name.lowercase().endsWith(".aar")) return ""
    val lxRegex = Regex("""(?:^|[^0-9A-Za-z._-])(v?1\.\d+\.\d+-lx\.\d+(?:-(?:rc|beta|alpha)[.\d]*)?)(?:$|[^0-9A-Za-z._-])""")
    val modRegex = Regex("""(?:mod|dep)\tgithub\.com/(?:Leadaxe/sing-box-lx|sagernet/sing-box)\t(v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""")
    val bannerRegex = Regex("""sing-box[/ ](v?1\.\d+\.\d+(?:-[0-9A-Za-z.\-]+)?)""")
    return runCatching {
      ZipFile(file).use { zip ->
        val soEntry = zip.entries().asSequence()
          .filter { !it.isDirectory && it.name.startsWith("jni/") && it.name.endsWith(".so") }
          .sortedBy { if (it.name.contains("arm64-v8a")) 0 else 1 }
          .firstOrNull() ?: return@use ""
        var lxFound = ""
        var modFound = ""
        var bannerFound = ""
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
            if (lxFound.isEmpty()) {
              lxRegex.find(text)?.groupValues?.getOrNull(1)?.let { lxFound = it }
            }
            if (modFound.isEmpty()) {
              modRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { !it.contains("0.0.0-") }?.let { modFound = it }
            }
            if (bannerFound.isEmpty()) {
              bannerRegex.find(text)?.groupValues?.getOrNull(1)?.let { bannerFound = it }
            }
            if (lxFound.isNotEmpty()) break
            val keep = minOf(1024, combined.size)
            tail = combined.copyOfRange(combined.size - keep, combined.size)
          }
        }
        lxFound.ifEmpty { modFound.ifEmpty { bannerFound } }
      }
    }.getOrDefault("")
  }

  fun extractSingBoxVersion(file: File?): String {
    if (file == null) return ""
    val fromBinary = scanSingBoxVersionInAarBinary(file)
    if (fromBinary.isNotBlank()) return fromBinary
    val base = file.name.removeSuffix(".aar").removeSuffix(".AAR")
    val fromName = base
      .removePrefix("libbox-legacy-").removePrefix("libbox-legacy_")
      .removePrefix("libbox-").removePrefix("libbox_")
      .removePrefix("sing-box-lx-").removePrefix("singbox-lx-")
      .removePrefix("sing-box-").removePrefix("singbox-")
      .removePrefix("libbox").removePrefix("sing-box").removePrefix("singbox")
      .trim('-', '_', ' ')
    return fromName.takeIf { it.any(Char::isDigit) }.orEmpty()
  }

  val allLocalLibs = coreSearchDirs
    .filter { it.isDirectory }
    .flatMap { dir ->
      dir.listFiles { f -> f.isFile && (f.extension.equals("aar", true) || f.extension.equals("jar", true)) }.orEmpty().toList()
    }

  val goSeqCache = allLocalLibs.filter { it.extension.equals("aar", true) }.associateWith { aarHasGoSeq(it) }
  fun isGomobileAar(file: File): Boolean =
    (goSeqCache[file] == true) || matchesPrefixes(file, knownGomobilePrefixes)

  val singBoxAar = findCoreAar(*singBoxPrefixes.toTypedArray())
  val xrayAar = findCoreAar("libv2ray")
  val localAmneziaAar = findCoreAar(*amneziaPrefixes.toTypedArray())
  val localAmneziaIsGomobile = localAmneziaAar != null && (goSeqCache[localAmneziaAar] == true)

  val selectedGomobileAar = when (gomobileChoice) {
    "singbox", "libbox" -> singBoxAar ?: xrayAar
    "xray", "libv2ray" -> xrayAar ?: singBoxAar
    "none" -> null
    else -> singBoxAar ?: xrayAar // auto: prefer unified Leadaxe/sing-box-lx
  }

  val selectedIsSingBox = selectedGomobileAar != null && matchesPrefixes(selectedGomobileAar, singBoxPrefixes)
  val activeLocalAmneziaAar = localAmneziaAar?.takeIf { !localAmneziaIsGomobile }
  val detectedSingBoxVersion = if (selectedIsSingBox) extractSingBoxVersion(selectedGomobileAar) else ""

  android.defaultConfig.apply {
    buildConfigField("boolean", "SINGBOX_BUNDLED", selectedIsSingBox.toString())
    buildConfigField("String", "SINGBOX_AAR_NAME", "\"${selectedGomobileAar?.name?.takeIf { selectedIsSingBox }.orEmpty()}\"")
    buildConfigField("String", "SINGBOX_BUNDLED_VERSION", "\"$detectedSingBoxVersion\"")
    buildConfigField("String", "ACTIVE_GOMOBILE_AAR_NAME", "\"${selectedGomobileAar?.name.orEmpty()}\"")
    buildConfigField("boolean", "AMNEZIAWG_LOCAL_AAR", (activeLocalAmneziaAar != null).toString())
    buildConfigField("String", "AMNEZIAWG_AAR_NAME", "\"${activeLocalAmneziaAar?.name.orEmpty()}\"")
  }

  if (selectedGomobileAar != null) {
    logger.lifecycle(
      "[VbPN :app] Active gomobile (go.Seq) core: ${selectedGomobileAar.name} " +
        "(version='${detectedSingBoxVersion.ifBlank { "unknown" }}', vpn.core.gomobileCore=$gomobileChoice)."
    )
    implementation(files(selectedGomobileAar))
  }

  // Warn clearly if an accidental go.Seq AAR (e.g. from gomobile bind) is skipped
  allLocalLibs.filter { isGomobileAar(it) && it.canonicalPath != selectedGomobileAar?.canonicalPath }.forEach { skipped ->
    logger.warn(
      "[VbPN :app] Skipping ${skipped.name}: contains go.Seq / libgojni.so (conflicts with ${selectedGomobileAar?.name ?: "gomobileCore=none"}). " +
        "For AmneziaWG alongside libbox.aar, build :tunnel:assembleRelease from amnezia-vpn/amneziawg-android (no go.Seq)."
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
