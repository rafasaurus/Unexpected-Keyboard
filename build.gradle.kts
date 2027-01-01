import com.android.build.gradle.internal.api.BaseVariantOutputImpl
import java.io.FileOutputStream

plugins {
  id("com.android.application") version "8.13.2"
}

dependencies {
  // Following versions of androidx.window require sdk version 23
  implementation("androidx.window:window-java:1.4.0")
  implementation("androidx.core:core:1.16.0") // Version 1.17.0 available with sdk 36
  testImplementation("junit:junit:4.13.2")
}

// Both tinyasr variants are packaged in the same APK: a generic ARMv8-A baseline and an
// ARMv8.2-A (dotprod/fp16, cortex-a78 scheduling) tuned build. TinyAsrLoader picks one at runtime.
val tinyasrRustDir = layout.buildDirectory.dir("tinyasr-rust")
val tinyasrRustV82Dir = layout.buildDirectory.dir("tinyasr-rust-v82")
val tinyasrJniLibsDir = layout.buildDirectory.dir("tinyasr-jniLibs")
val tinyasrJniLibsV82Dir = layout.buildDirectory.dir("tinyasr-jniLibs-v82")

android {
  namespace = "juloo.keyboard2"
  compileSdkVersion = "android-36"

  defaultConfig {
    applicationId = "com.rafael.unexpectedkeyboard.hex"
    minSdk = 21
    targetSdk { version = release(36) }
    versionCode = 85
    versionName = "2.9.4-bubble"
    vectorDrawables.generatedDensities() // Reproducibility

    ndk {
      abiFilters += "arm64-v8a"
    }
  }

  androidResources {
    noCompress += "bin"
  }

  sourceSets {
    named("main") {
      manifest.srcFile("AndroidManifest.xml")
      java.srcDirs("srcs/juloo.keyboard2", "vendor/cdict/java/juloo.cdict")
      res.srcDirs("res", "build/generated-resources")
      assets.srcDirs("assets")
      jniLibs.srcDir(tinyasrJniLibsDir)
      jniLibs.srcDir(tinyasrJniLibsV82Dir)
    }

    named("test") {
      java.srcDirs("test")
    }
  }

  externalNativeBuild {
    ndkBuild {
      path = file("vendor/Android.mk")
    }
  }

  signingConfigs {
    // Debug builds will always be signed. If no environment variables are set, a default
    // keystore will be initialized by the task initDebugKeystore and used. This keystore
    // can be uploaded to GitHub secrets by following instructions in CONTRIBUTING.md
    // in order to always receive correctly signed debug APKs from the CI.
    named("debug") {
      storeFile = file(System.getenv("DEBUG_KEYSTORE") ?: "debug.keystore")
      storePassword = System.getenv("DEBUG_KEYSTORE_PASSWORD") ?: "debug0"
      keyAlias = System.getenv("DEBUG_KEY_ALIAS") ?: "debug"
      keyPassword = System.getenv("DEBUG_KEY_PASSWORD") ?: "debug0"
    }

    create("release") {
      val ks = System.getenv("RELEASE_KEYSTORE")
      if (ks != null) {
        storeFile = file(ks)
        storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
        keyAlias = System.getenv("RELEASE_KEY_ALIAS")
        keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
      }
    }
  }

  buildTypes {
    named("release") {
      isMinifyEnabled = true
      proguardFiles(
        getDefaultProguardFile("proguard-android-optimize.txt"),
        "proguard-rules.pro")
      isShrinkResources = true
      isDebuggable = false
      resValue("string", "app_name", "@string/app_name_hex")
      signingConfig = signingConfigs["release"]
      isCrunchPngs = false // Reproducibility
    }

    named("debug") {
      isMinifyEnabled = false
      isShrinkResources = false
      isDebuggable = true
      resValue("string", "app_name", "@string/app_name_hex")
      resValue("bool", "debug_logs", "true")
      signingConfig = signingConfigs["debug"]
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
  }
}


// This raises an error with an informative message instead of the confusing
// ndk-build errors that occur when submodules are not initialized.
gradle.projectsEvaluated {
  if (!file("vendor/cdict/java").exists())
    throw GradleException("Git submodules not initialized. Run 'git submodule update --init'")
}

val ndkDir = android.ndkDirectory

// tinyasr (Rust, cpp/tinyasr) built for arm64-v8a by the user-local rustup toolchain, then linked into a
// JNI library with our tinyasr_jni.c bridge. Both the baseline ARMv8-A and the tuned ARMv8.2-A
// (dotprod/fp16, cortex-a78) library are built and packaged; TinyAsrLoader selects one at runtime.
val rustCargo = File(System.getProperty("user.home"), ".local/cargo/bin/cargo")
val ndkBinDir = ndkDir.resolve("toolchains/llvm/prebuilt/linux-x86_64/bin")
val tinyasrCargoArgs = arrayOf("build", "--release", "--features", "c-api",
    "--target", "aarch64-linux-android")
val tinyasrJniCFlags = listOf("-O2", "-fPIC", "-shared")

val buildTinyAsrRust by tasks.registering(Exec::class) {
  description = "Builds baseline libtinyasr.a for arm64-v8a"
  workingDir = projectDir.resolve("cpp/tinyasr")
  inputs.dir(projectDir.resolve("cpp/tinyasr/src"))
  inputs.file(projectDir.resolve("cpp/tinyasr/Cargo.toml"))
  inputs.property("targetCpu", "generic")
  outputs.file(tinyasrRustDir.map { it.file("aarch64-linux-android/release/libtinyasr.a") })
  environment("RUSTUP_HOME", File(System.getProperty("user.home"), ".local/rustup").absolutePath)
  environment("CARGO_HOME", File(System.getProperty("user.home"), ".local/cargo").absolutePath)
  environment("CARGO_TARGET_DIR", tinyasrRustDir.get().asFile.absolutePath)
  environment("RUSTFLAGS", "")
  commandLine(listOf(rustCargo.absolutePath) + tinyasrCargoArgs)
}

val buildTinyAsrRustV82 by tasks.registering(Exec::class) {
  description = "Builds ARMv8.2-A (cortex-a78) libtinyasr.a for arm64-v8a"
  workingDir = projectDir.resolve("cpp/tinyasr")
  inputs.dir(projectDir.resolve("cpp/tinyasr/src"))
  inputs.file(projectDir.resolve("cpp/tinyasr/Cargo.toml"))
  inputs.property("targetCpu", "cortex-a78")
  outputs.file(tinyasrRustV82Dir.map { it.file("aarch64-linux-android/release/libtinyasr.a") })
  environment("RUSTUP_HOME", File(System.getProperty("user.home"), ".local/rustup").absolutePath)
  environment("CARGO_HOME", File(System.getProperty("user.home"), ".local/cargo").absolutePath)
  environment("CARGO_TARGET_DIR", tinyasrRustV82Dir.get().asFile.absolutePath)
  environment("RUSTFLAGS", "-C target-cpu=cortex-a78")
  commandLine(listOf(rustCargo.absolutePath) + tinyasrCargoArgs)
}

val buildTinyAsrJni by tasks.registering(Exec::class) {
  description = "Builds baseline libtinyasrjni.so for arm64-v8a"
  dependsOn(buildTinyAsrRust)
  inputs.file(projectDir.resolve("cpp/tinyasr/tinyasr_jni.c"))
  inputs.dir(projectDir.resolve("cpp/tinyasr/include"))
  inputs.file(tinyasrRustDir.map { it.file("aarch64-linux-android/release/libtinyasr.a") })
  inputs.property("target", "generic")
  val output = tinyasrJniLibsDir.get().asFile.resolve("arm64-v8a/libtinyasrjni.so")
  output.parentFile.mkdirs()
  outputs.file(output)
  val javaHome = System.getProperty("java.home")
  commandLine(
    listOf(ndkBinDir.resolve("aarch64-linux-android21-clang").absolutePath) +
    tinyasrJniCFlags + listOf(
      "-I", projectDir.resolve("cpp/tinyasr/include").absolutePath,
      "-I", "$javaHome/include",
      "-I", "$javaHome/include/linux",
      projectDir.resolve("cpp/tinyasr/tinyasr_jni.c").absolutePath,
      tinyasrRustDir.get().asFile.resolve("aarch64-linux-android/release/libtinyasr.a").absolutePath,
      "-o", output.absolutePath,
      "-llog", "-lm", "-Wl,--exclude-libs,ALL", "-Wl,--gc-sections",
      "-Wl,-z,max-page-size=16384"
    )
  )
}

val buildTinyAsrJniV82 by tasks.registering(Exec::class) {
  description = "Builds ARMv8.2-A libtinyasrjni_v82.so for arm64-v8a"
  dependsOn(buildTinyAsrRustV82)
  inputs.file(projectDir.resolve("cpp/tinyasr/tinyasr_jni.c"))
  inputs.dir(projectDir.resolve("cpp/tinyasr/include"))
  inputs.file(tinyasrRustV82Dir.map { it.file("aarch64-linux-android/release/libtinyasr.a") })
  inputs.property("target", "armv8.2a")
  val output = tinyasrJniLibsV82Dir.get().asFile.resolve("arm64-v8a/libtinyasrjni_v82.so")
  output.parentFile.mkdirs()
  outputs.file(output)
  val javaHome = System.getProperty("java.home")
  commandLine(
    listOf(ndkBinDir.resolve("aarch64-linux-android21-clang").absolutePath) +
    tinyasrJniCFlags + listOf(
      "-march=armv8.2-a+dotprod+fp16",
      "-I", projectDir.resolve("cpp/tinyasr/include").absolutePath,
      "-I", "$javaHome/include",
      "-I", "$javaHome/include/linux",
      projectDir.resolve("cpp/tinyasr/tinyasr_jni.c").absolutePath,
      tinyasrRustV82Dir.get().asFile.resolve("aarch64-linux-android/release/libtinyasr.a").absolutePath,
      "-o", output.absolutePath,
      "-llog", "-lm", "-Wl,--exclude-libs,ALL", "-Wl,--gc-sections",
      "-Wl,-z,max-page-size=16384"
    )
  )
}

val buildKeyboardFont by tasks.registering(Exec::class) {
  val `in` = projectDir.resolve("srcs/special_font")
  val out = layout.projectDirectory.file("assets/special_font.ttf")
  inputs.dir(`in`)
  outputs.file(out)
  doFirst { println("\nBuilding assets/special_font.ttf") }
  workingDir = `in`
  val svgFiles = `in`.listFiles()!!.filter {
    it.isFile && it.name.endsWith(".svg")
  }.toTypedArray()
  commandLine("fontforge", "-lang=ff", "-script", "build.pe", out.asFile.absolutePath, *svgFiles)
}

val genEmojis by tasks.registering(Exec::class) {
  doFirst { println("\nGenerating res/raw/emojis.txt") }
  workingDir = projectDir
  commandLine("python", "gen_emoji.py")
}

val genLayoutsList by tasks.registering(Exec::class) {
  inputs.dir(projectDir.resolve("srcs/layouts"))
  outputs.file(projectDir.resolve("res/values/layouts.xml"))
  doFirst { println("\nGenerating res/values/layouts.xml") }
  workingDir = projectDir
  commandLine("python", "gen_layouts.py")
}

val genPrefs by tasks.registering(Exec::class) {
  inputs.file(projectDir.resolve("scripts/gen_prefs.py"))
  outputs.file(projectDir.resolve("res/xml/settings.xml"))
  outputs.file(projectDir.resolve("res/values/prefs_values.xml"))
  outputs.file(projectDir.resolve("srcs/juloo.keyboard2/ConfigPrefs.java"))
  doFirst { println("\nGenerating the preferences") }
  workingDir = projectDir
  commandLine("python", "scripts/gen_prefs.py")
}

val genMethodXml by tasks.registering(Exec::class) {
  val out = projectDir.resolve("res/xml/method.xml")
  inputs.file(projectDir.resolve("gen_method_xml.py"))
  inputs.file(projectDir.resolve("res/values/dictionaries.xml"))
  outputs.file(out)
  doFirst { println("\nGenerating res/xml/method.xml") }
  doFirst { standardOutput = FileOutputStream(out) }
  workingDir = projectDir
  commandLine("python", "gen_method_xml.py")
}

val checkKeyboardLayouts by tasks.registering(Exec::class) {
  inputs.dir(projectDir.resolve("srcs/layouts"))
  inputs.file(projectDir.resolve("srcs/juloo.keyboard2/KeyValue.java"))
  outputs.file(projectDir.resolve("check_layout.output"))
  doFirst { println("\nChecking layouts") }
  workingDir = projectDir
  commandLine("python", "check_layout.py")
}

val compileComposeSequences by tasks.registering(Exec::class) {
  val `in` = projectDir.resolve("srcs/compose")
  val out = projectDir.resolve("srcs/juloo.keyboard2/ComposeKeyData.java")
  inputs.dir(`in`)
  outputs.file(out)
  doFirst { println("\nGenerating $out") }
  val sequences = `in`.listFiles { it: File ->
    !it.name.endsWith(".py") && !it.name.endsWith(".md")
  }!!.map { it.absolutePath }.toTypedArray()
  workingDir = projectDir
  commandLine("python", `in`.resolve("compile.py").absolutePath, *sequences)
  doFirst { standardOutput = FileOutputStream(out) }
}

tasks.withType(Test::class).configureEach {
  dependsOn(genLayoutsList, checkKeyboardLayouts, compileComposeSequences, genMethodXml, genPrefs)
}

val initDebugKeystore by tasks.registering(Exec::class) {
  doFirst { println("Initializing default debug keystore") }
  isEnabled = !file("debug.keystore").exists()
  // A shell script might be needed if this line requires input from the user
  commandLine("keytool", "-genkeypair", "-dname", "cn=d, ou=e, o=b, c=ug", "-alias", "debug", "-keypass", "debug0", "-keystore", "debug.keystore", "-keyalg", "rsa", "-storepass", "debug0", "-validity", "10000")
}

// latn_qwerty_us is used as a raw resource by the custom layout option.
val copyRawQwertyUS by tasks.registering(Copy::class) {
  from("srcs/layouts/latn_qwerty_us.xml")
  into("build/generated-resources/raw")
}

val copyLayoutDefinitions by tasks.registering(Copy::class) {
  from("srcs/layouts")
  include("*.xml")
  into("build/generated-resources/xml")
}

tasks.named("preBuild") {
  dependsOn(initDebugKeystore, copyRawQwertyUS, copyLayoutDefinitions, buildTinyAsrJni, buildTinyAsrJniV82)
  // 'mustRunAfter' defines ordering between tasks (which is required by
  // Gradle) but doesn't create a dependency. These rules update files that are
  // checked in the repository that don't need to be updated during regular
  // builds.
  mustRunAfter(genEmojis, genLayoutsList, compileComposeSequences, genMethodXml, genPrefs)
}
