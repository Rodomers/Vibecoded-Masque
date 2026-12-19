import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.io.File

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

  // Gomobile AARs (libbox.aar from Leadaxe/sing-box-lx, or optional libv2ray.aar from Xray-core)
  // each bundle their own `go.Seq` + `libgojni.so`, so Android/Gradle can link at most ONE per APK.
  // Leadaxe/sing-box-lx already unifies VLESS (incl. mlkem768x25519plus & XHTTP), Hysteria2, TUIC v5,
  // AmneziaWG 2.0/3.x, WireGuard, VMess, Trojan, Shadowsocks, and MASQUE inside a single AAR.
  val gomobileChoice = providers.gradleProperty("vpn.core.gomobileCore").orElse("auto").get().trim().lowercase()
  val gomobilePrefixes = listOf("libbox", "sing-box-lx", "singbox-lx", "libv2ray")
  fun isKnownGomobileAar(file: File): Boolean {
    val lower = file.name.lowercase()
    return file.isFile && lower.endsWith(".aar") && gomobilePrefixes.any {
      lower == "$it.aar" || lower.startsWith("$it-") || lower.startsWith("${it}_")
    }
  }
  val coreSearchDirs = listOf(file("${rootDir}/cores/libs"), file("libs"))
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
  fun extractSingBoxVersion(file: File?): String {
    if (file == null) return ""
    val base = file.name.removeSuffix(".aar").removeSuffix(".AAR")
    return base
      .removePrefix("libbox-legacy-").removePrefix("libbox-legacy_")
      .removePrefix("libbox-").removePrefix("libbox_")
      .removePrefix("sing-box-lx-").removePrefix("singbox-lx-")
      .removePrefix("libbox")
      .trim('-', '_', ' ')
  }

  val singBoxAar = findCoreAar("libbox", "sing-box-lx", "singbox-lx")
  val xrayAar = findCoreAar("libv2ray")

  val selectedGomobileAar = when (gomobileChoice) {
    "singbox", "libbox" -> singBoxAar ?: xrayAar
    "xray", "libv2ray" -> xrayAar ?: singBoxAar
    "none" -> null
    else -> singBoxAar ?: xrayAar // auto: prefer unified sing-box-lx (VLESS/mlkem/XHTTP/Hy2/TUIC/AWG/MASQUE)
  }

  val selectedIsSingBox = selectedGomobileAar != null &&
    (selectedGomobileAar.name.lowercase().startsWith("libbox") ||
      selectedGomobileAar.name.lowercase().startsWith("sing-box-lx") ||
      selectedGomobileAar.name.lowercase().startsWith("singbox-lx"))
  val detectedSingBoxVersion = if (selectedIsSingBox) extractSingBoxVersion(selectedGomobileAar) else ""

  val amneziaPrefixes = listOf("amneziawg", "amnezia-wg", "awg", "tunnel-amnezia")
  val localAmneziaAar = findCoreAar(*amneziaPrefixes.toTypedArray())

  android.defaultConfig.apply {
    buildConfigField("boolean", "SINGBOX_BUNDLED", selectedIsSingBox.toString())
    buildConfigField("String", "SINGBOX_AAR_NAME", "\"${selectedGomobileAar?.name?.takeIf { selectedIsSingBox }.orEmpty()}\"")
    buildConfigField("String", "SINGBOX_BUNDLED_VERSION", "\"$detectedSingBoxVersion\"")
    buildConfigField("String", "ACTIVE_GOMOBILE_AAR_NAME", "\"${selectedGomobileAar?.name.orEmpty()}\"")
    buildConfigField("boolean", "AMNEZIAWG_LOCAL_AAR", (localAmneziaAar != null).toString())
    buildConfigField("String", "AMNEZIAWG_AAR_NAME", "\"${localAmneziaAar?.name.orEmpty()}\"")
  }

  if (selectedGomobileAar != null) {
    logger.lifecycle(
      "[VbPN :app] Active gomobile core: ${selectedGomobileAar.name} " +
        "(version='${detectedSingBoxVersion.ifBlank { "unknown" }}', vpn.core.gomobileCore=$gomobileChoice)."
    )
    implementation(files(selectedGomobileAar))
  }
  if (localAmneziaAar != null) {
    logger.lifecycle("[VbPN :app] Active local AmneziaWG core: ${localAmneziaAar.name} (Maven 2.3.7 fork skipped).")
  }

  // Include any non-gomobile local JARs/AARs from app/libs and cores/libs (including custom `amneziawg*.aar`)
  coreSearchDirs.filter { it.isDirectory }.forEach { dir ->
    val extraLibs = dir.listFiles { f ->
      f.isFile && (f.extension == "jar" || f.extension == "aar") && !isKnownGomobileAar(f)
    }.orEmpty()
    if (extraLibs.isNotEmpty()) {
      implementation(files(*extraLibs))
    }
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
