plugins {
    alias(libs.plugins.android.application)
}

// Optional local-only input. CI and ordinary source builds contain no accessory identity.
val localAuthenticationAssets = providers.environmentVariable("DIPLAY_AUTH_ASSETS_DIR")
    .orNull?.let { file(it).canonicalFile }

// The Geely variant includes the merged H53 wireless diagnostics by default.
// Explicit false retains the original USB-oriented build configuration.
val geelyPerformanceStage = providers.gradleProperty("geelyPerformanceStage").getOrElse("off")
require(geelyPerformanceStage in listOf("off", "A", "B", "C")) { "Expected geelyPerformanceStage=off, A, B or C" }
val geelyWifiTrial = providers.gradleProperty("geelyWifiTrial").map(String::toBooleanStrict).getOrElse(true)
val geelyWifiQuiet = providers.gradleProperty("geelyWifiQuiet").map(String::toBooleanStrict).getOrElse(false)
val geelyWifiLogComparison = geelyWifiQuiet ||
    providers.gradleProperty("geelyWifiLogComparison").map(String::toBooleanStrict).getOrElse(geelyWifiTrial)
require(!geelyWifiQuiet || geelyWifiTrial) { "geelyWifiQuiet requires geelyWifiTrial=true; USB must retain diagnostics" }
require(!geelyWifiLogComparison || geelyWifiTrial) { "Log comparison builds require geelyWifiTrial=true" }

// The build number never resets, including across major/minor releases. Legacy APKs used 1..59.
val geelyVersion = providers.fileContents(layout.projectDirectory.file("geely-version.txt")).asText.get().trim()
require(Regex("""(?:(?:0|[1-9][0-9]*)\.){3}[1-9][0-9]*""").matches(geelyVersion)) {
    "Expected major.minor.patch.build in mobile/geely-version.txt (four decimal numbers, no leading zeros)"
}
val geelyBuild = geelyVersion.substringAfterLast('.').toIntOrNull()
require(geelyBuild != null && geelyBuild in 60..2_100_000_000) {
    "Geely build number must be in 60..2100000000"
}
require(gradle.startParameter.initScripts.none { it.name.startsWith("geely-") && it.name.endsWith(".init.gradle") }) {
    "Use the matching historical commit for legacy Geely version scripts. Current builds use mobile/geely-version.txt."
}

android {
    namespace = "com.shilapi.xcertplay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.shihab.diplay"
        minSdk = 18
        // API 18 predates native multidex; keep the launcher installable on 4.3.
        multiDexEnabled = true
        targetSdk = 37
        versionCode = 30
        versionName = "1.1.0"

    }


    localAuthenticationAssets?.let { sourceSets.getByName("main").assets.srcDir(it) }

    signingConfigs {
        create("release") {
            storeFile = file(
                providers.environmentVariable("ANDROID_KEYSTORE_PATH")
                    .getOrElse("missing-release-keystore.jks"),
            )
            storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").getOrElse("")
            keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").getOrElse("")
            keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").getOrElse("")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".repair1"
            versionNameSuffix = "-hud-test"
        }
        create("geelyUsb") {
            initWith(getByName("debug"))
            optimization {
                enable = true
            }
            multiDexEnabled = false
            // R8 keeps logging invokes in debug mode. Both comparison APKs use the same
            // release-mode optimizer, so the pair differs only in diagnostics and identity.
            if (geelyWifiLogComparison) isDebuggable = false
            applicationIdSuffix = ".repair1.geely8600"
            versionNameSuffix = null
            manifestPlaceholders["geelyMediaStage"] = geelyPerformanceStage
            manifestPlaceholders["geelyWifiTrial"] = geelyWifiTrial
            if (geelyWifiQuiet) proguardFiles("wifi-quiet.pro")
            // The installed package version is shown in the page header, not the launcher name.
            manifestPlaceholders["geelyTestLabel"] = "diplay"
            matchingFallbacks += listOf("debug")
        }
        release {
            optimization {
                enable = false
            }
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

androidComponents {
    onVariants(selector().withBuildType("geelyUsb")) { variant ->
        // Match the app's six advertised locales; keep default resources as the normal fallback.
        // This is variant-scoped so ordinary Android builds retain their existing resource set.
        variant.androidResources.localeFilters.addAll("en", "zh-rCN", "ar", "ru", "es", "uk")
        // Keep diagnostics, transport and performance flags out of the public version.
        variant.outputs.forEach { output ->
            output.versionName.set(geelyVersion)
            output.versionCode.set(geelyBuild)
        }
        // Remove only the packaged data for the unused Picnic implementation. No Picnic class is in the
        // DEX with or without diagnostics, so this does not depend on the quiet candidate.
        variant.packaging.resources.excludes.addAll(
            "org/bouncycastle/pqc/crypto/picnic/lowmcL1.bin.properties",
            "org/bouncycastle/pqc/crypto/picnic/lowmcL3.bin.properties",
            "org/bouncycastle/pqc/crypto/picnic/lowmcL5.bin.properties",
        )
    }
}

dependencies {
    implementation(project(":common"))
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.multidex)
}

// No implicit import. Only the two explicitly selected local runtime assets are allowed.
val credentialAssets = files(android.sourceSets.flatMap { source ->
    source.assets.directories.map { directory ->
        fileTree(directory) {
            include("**/offline-mfi/**", "**/*.pk8", "**/*.p7b", "**/*.key",
                "**/*.pem", "**/*.p12", "**/*.pfx", "**/*.jks", "**/*.keystore")
        }
    }
})
val rejectBundledCredentials by tasks.registering {
    group = "verification"
    description = "Reject unexpected credential files in APK assets."
    val filesToCheck = credentialAssets
    val allowed = localAuthenticationAssets?.let { dir ->
        listOf("identity.pk8", "certificate.p7b").map { dir.resolve("offline-mfi/$it").canonicalFile }.toSet()
    } ?: emptySet()
    inputs.files(filesToCheck)
    doLast {
        check(allowed.all { it.isFile }) { "Explicit local authentication assets are incomplete" }
        val unexpected = filesToCheck.files.filter { it.canonicalFile !in allowed }
        check(unexpected.isEmpty()) { "Unexpected credential files in APK assets" }
    }
}
tasks.named("preBuild") { dependsOn(rejectBundledCredentials) }

// Car-test packages must be standalone. Keep ordinary source/CI builds identity-free.
val verifyStandaloneAuthentication by tasks.registering {
    group = "verification"
    description = "Require the explicit runtime authentication input for a standalone car-test APK."
    val directory = localAuthenticationAssets
    doLast {
        check(directory != null) {
            "Standalone car builds require DIPLAY_AUTH_ASSETS_DIR; assembleDebug alone is source-only."
        }
        check(listOf("identity.pk8", "certificate.p7b").all {
            directory.resolve("offline-mfi/$it").let { file -> file.isFile && file.length() > 0 }
        }) { "Standalone CarPlay authentication files are missing or empty" }
    }
}
tasks.named("preBuild") { mustRunAfter(verifyStandaloneAuthentication) }
tasks.register("assembleStandaloneDebug") {
    group = "build"
    description = "Build a standalone car-test APK with explicitly provisioned authentication."
    dependsOn(verifyStandaloneAuthentication, "assembleDebug")
}

tasks.register("assembleStandaloneGeelyUsb") {
    group = "build"
    description = "Build the isolated 8600 USB test APK with explicit standalone authentication."
    dependsOn(verifyStandaloneAuthentication, "assembleGeelyUsb")
}
