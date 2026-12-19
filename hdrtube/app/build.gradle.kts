import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
}

val nativeOut = rootProject.layout.projectDirectory.dir("native/out").asFile
val abis = (findProperty("hdrtube.abis") as String? ?: "arm64-v8a,armeabi-v7a").split(",")

android {
  namespace = "app.hdrtube"
  compileSdk = 36
  ndkVersion = "29.0.14206865"

  buildFeatures { buildConfig = true }

  defaultConfig {
    applicationId = "app.hdrtube"
    minSdk = 24
    targetSdk = 34
    versionCode = 1
    versionName = "0.1.0"
    ndk { abiFilters += abis }
    // The app's own Google OAuth client, so users can sign in without any setup.
    // Supplied at build time (CI secret or ~/.gradle/gradle.properties), never committed.
    fun cfg(name: String) = (System.getenv(name)?.takeIf { it.isNotBlank() } ?: (project.findProperty(name) as String?) ?: "")
      .replace("\\", "").replace("\"", "")
    buildConfigField("String", "OAUTH_CLIENT_ID", "\"${cfg("HDRTUBE_OAUTH_CLIENT_ID")}\"")
    buildConfigField("String", "OAUTH_CLIENT_SECRET", "\"${cfg("HDRTUBE_OAUTH_CLIENT_SECRET")}\"")
    externalNativeBuild {
      cmake {
        arguments += listOf("-DNATIVE_OUT_DIR=${nativeOut.absolutePath}", "-DANDROID_STL=c++_static")
      }
    }
  }

  signingConfigs {
    // Committed on purpose so anyone's local build installs over their own
    // previous one. Never used for published releases.
    create("sideload") {
      val props = Properties().apply { rootProject.file("signing/sideload.properties").inputStream().use { load(it) } }
      storeFile = rootProject.file("signing/" + props.getProperty("storeFile"))
      storePassword = props.getProperty("storePassword")
      keyAlias = props.getProperty("keyAlias")
      keyPassword = props.getProperty("keyPassword")
    }
    // Published releases: a private key supplied by CI (repository secrets).
    val keystore = System.getenv("HDRTUBE_KEYSTORE")
    if (!keystore.isNullOrBlank()) create("release") {
      storeFile = file(keystore)
      storePassword = System.getenv("HDRTUBE_KEYSTORE_PASSWORD")
      keyAlias = System.getenv("HDRTUBE_KEY_ALIAS")
      keyPassword = System.getenv("HDRTUBE_KEY_PASSWORD")
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("sideload")
    }
    debug {
      signingConfig = signingConfigs.getByName("sideload")
    }
  }

  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
      version = "3.22.1"
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    isCoreLibraryDesugaringEnabled = true
  }

  packaging {
    resources.excludes += listOf("META-INF/*.kotlin_module", "META-INF/versions/**")
    // Extract native libraries to disk at install: the 64-bit decoder helper
    // (lib/armeabi-v7a/libhdrdec64.so) must exist as an executable file.
    jniLibs.useLegacyPackaging = true
  }
  androidResources { noCompress += "ivf" }

  sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/hdrhelper/jniLibs"))
}

// The helper needs the arm64 decoder libraries even when only armeabi-v7a ships.
val nativeAbis = if ("armeabi-v7a" in abis && "arm64-v8a" !in abis) abis + "arm64-v8a" else abis

// Build dav1d + FFmpeg for each ABI before CMake runs.
val buildNativeLibs by tasks.registering(Exec::class) {
  val ndk = android.ndkDirectory
  val script = rootProject.file("native/build_native.sh")
  inputs.file(script)
  outputs.dir(nativeOut)
  environment("ANDROID_NDK_HOME", ndk.absolutePath)
  commandLine("bash", "-c", nativeAbis.joinToString(" && ") { "'${script.absolutePath}' $it '${nativeOut.absolutePath}'" })
}
tasks.matching { it.name.startsWith("configureCMake") || it.name.startsWith("buildCMake") }
  .configureEach { dependsOn(buildNativeLibs) }

// 64-bit decoder helper (see cpp/sdproto.h): a static AArch64 executable of
// dav1d + ffvp9, shipped in the 32-bit lib folder so 32-bit-userspace devices
// such as the Shield TV 2019 can run the decoders as 64-bit code.
val helperOut = layout.buildDirectory.dir("generated/hdrhelper/jniLibs/armeabi-v7a")
val buildDecoderHelper by tasks.registering(Exec::class) {
  dependsOn(buildNativeLibs)
  val cpp = file("src/main/cpp")
  val prefix = File(nativeOut, "arm64-v8a")
  val out = helperOut.get().file("libhdrdec64.so").asFile
  inputs.files(fileTree(cpp) { include("softdec.*", "sdproto.h", "hdrdec_helper.c") })
  outputs.file(out)
  enabled = "armeabi-v7a" in abis
  doFirst { out.parentFile.mkdirs() }
  val clang = android.ndkDirectory.resolve("toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang")
  commandLine(
    clang.absolutePath, "-O2", "-static", "-s", "-DSD_NO_REMOTE", "-I${prefix}/include",
    "${cpp}/softdec.c", "${cpp}/hdrdec_helper.c",
    "${prefix}/lib/libavcodec.a", "${prefix}/lib/libavutil.a", "${prefix}/lib/libdav1d.a", "-lm",
    "-o", out.absolutePath,
  )
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
  .configureEach { dependsOn(buildDecoderHelper) }

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
  val media3 = "1.11.1"
  implementation("androidx.media3:media3-exoplayer:$media3")
  implementation("androidx.media3:media3-exoplayer-dash:$media3")
  implementation("androidx.media3:media3-exoplayer-hls:$media3")
  implementation("androidx.media3:media3-datasource-okhttp:$media3")
  implementation("androidx.media3:media3-ui:$media3")
  implementation("androidx.activity:activity-ktx:1.13.1")
  implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
  implementation("androidx.recyclerview:recyclerview:1.4.0")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
  implementation("com.squareup.okhttp3:okhttp:4.12.0")
  // QR code for the import page address (encoder only, pure Java).
  implementation("com.google.zxing:core:3.5.3")
  implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
  // Same nanojson fork the extractor is built against (its JSON types appear in our code).
  implementation("com.github.TeamNewPipe:nanojson:e9d656ddb49a412a5a0a5d5ef20ca7ef09549996")
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.robolectric:robolectric:4.18.1")
  testImplementation("androidx.test:core:1.7.0")
  testImplementation("androidx.media3:media3-test-utils-robolectric:$media3")
  coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
}

android.testOptions.unitTests.isIncludeAndroidResources = true
android.testOptions.unitTests.all {
  it.systemProperties(System.getProperties().filterKeys { k -> k.toString().startsWith("hdrtube.") }
    .mapKeys { e -> e.key.toString() })
  it.testLogging { showStandardStreams = true }
  // Fetch Robolectric's runtime jars from Maven Central rather than its default mirror.
  it.systemProperty("robolectric.dependency.repo.url", "https://repo1.maven.org/maven2")
  it.systemProperty("robolectric.dependency.repo.id", "central")
}
