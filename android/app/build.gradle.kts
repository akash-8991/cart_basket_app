import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.smartcart.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.smartcart.app"
        minSdk = 26
        targetSdk = 36
        // CI's phone-preview release sets these from the tag and run number (.github/workflows/preview-apk.yml).
        versionCode = (project.findProperty("smartcart.versionCode") as String?)?.toInt() ?: 1
        versionName = (project.findProperty("smartcart.versionName") as String?) ?: "0.1.0-mock"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Lets device tests save screenshots that AGP pulls into build/outputs (TestStorage).
        testInstrumentationRunnerArguments["useTestStorageService"] = "true"
    }

    // Release signing (Phase 5.2): the key comes only from the environment (CI secrets or the developer's own shell),
    // never from the repository. Without it, release builds are produced unsigned.
    signingConfigs {
        System.getenv("SMARTCART_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = System.getenv("SMARTCART_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("SMARTCART_KEY_ALIAS")
                keyPassword = System.getenv("SMARTCART_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("boolean", "MOCK_SCENARIOS", "true")
            // Phase 3.7: empty → fixture fakes (default, and all tests); set to talk to a backend, e.g.
            // ./gradlew installDebug -Psmartcart.backendUrl=http://10.0.2.2:8080 (the emulator's view of the host).
            buildConfigField("String", "BACKEND_URL", "\"${project.findProperty("smartcart.backendUrl") ?: ""}\"")
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            buildConfigField("boolean", "MOCK_SCENARIOS", "false")
            // Production hosts are configured per environment later; release builds accept only HTTPS.
            buildConfigField("String", "BACKEND_URL", "\"${project.findProperty("smartcart.releaseBackendUrl") ?: ""}\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Contract fixtures are packaged as assets under fixtures/ (D-010).
    sourceSets["main"].assets.srcDirs(layout.buildDirectory.dir("generated/fixtureAssets"))
    // Debug builds' network security config is generated (see DebugNetworkSecurity below).
    sourceSets["debug"].res.srcDirs(layout.buildDirectory.dir("generated/debugNetworkSecurity"))
    // UI acceptance tests run both on the JVM (Robolectric) and on devices/emulators.
    sourceSets["test"].kotlin.srcDir("src/sharedTest/kotlin")
    sourceSets["androidTest"].kotlin.srcDir("src/sharedTest/kotlin")

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("fixturesDir", rootProject.file("../contracts/fixtures").absolutePath)
            it.systemProperty("robolectric.logging.enabled", "false")
        }
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

// Compose UI tests need the debug-only test activity, so host tests run on the debug variant.
androidComponents {
    beforeVariants(selector().withBuildType("release")) {
        @Suppress("DEPRECATION")
        it.enableUnitTest = false
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val copyFixtures by tasks.registering(Copy::class) {
    from(rootProject.file("../contracts/fixtures"))
    into(layout.buildDirectory.dir("generated/fixtureAssets/fixtures"))
}
tasks.named("preBuild") { dependsOn(copyFixtures) }

/**
 * Debug builds only (D-046): plain HTTP is allowed to a backend on the developer's machine — the emulator's view
 * of it (10.0.2.2), localhost and, when `smartcart.backendUrl` names one, that machine's private home-network
 * address, so a phone on the same Wi-Fi can reach it. Any other plain-HTTP host fails the build. Everything else,
 * and every release build, stays HTTPS-only.
 */
abstract class DebugNetworkSecurity : DefaultTask() {
    @get:Input abstract val backendUrl: Property<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction fun write() {
        val hosts = mutableListOf("10.0.2.2", "localhost", "127.0.0.1")
        val url = backendUrl.get()
        if (url.startsWith("http://")) {
            val host = URI(url).host ?: throw GradleException("smartcart.backendUrl has no host: $url")
            val privateLan = Regex("^(10\\.\\d+|192\\.168|172\\.(1[6-9]|2\\d|3[01]))\\.\\d+\\.\\d+$")
            if (host !in hosts) {
                if (!privateLan.matches(host)) {
                    throw GradleException("Plain HTTP is allowed only to this machine on a private network (10.x, 172.16-31.x, 192.168.x), not $host. Use https:// for anything else.")
                }
                hosts += host
            }
        }
        val domains = hosts.joinToString("\n") { "        <domain includeSubdomains=\"false\">$it</domain>" }
        val file = outputDir.file("xml/network_security_config.xml").get().asFile
        file.parentFile.mkdirs()
        file.writeText(
            listOf(
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>",
                "<!-- Generated by app/build.gradle.kts (debug builds only, D-046). -->",
                "<network-security-config>",
                "    <base-config cleartextTrafficPermitted=\"false\" />",
                "    <domain-config cleartextTrafficPermitted=\"true\">",
                domains,
                "    </domain-config>",
                "</network-security-config>",
                "",
            ).joinToString("\n"),
        )
    }
}

val debugNetworkSecurity by tasks.registering(DebugNetworkSecurity::class) {
    backendUrl.set(providers.gradleProperty("smartcart.backendUrl").orElse(""))
    outputDir.set(layout.buildDirectory.dir("generated/debugNetworkSecurity"))
}
tasks.named("preBuild") { dependsOn(debugNetworkSecurity) }

// Phase 4.1: device tests drive SmartCart Test Store, so install it alongside the app under test.
tasks.matching { it.name == "connectedDebugAndroidTest" }.configureEach { dependsOn(":teststore:installDebug") }

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:data"))
    implementation(project(":core:designsystem"))
    implementation(project(":core:automation"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.espresso.accessibility)
    // ATF 4.x understands Compose virtual nodes; 3.1.2 (espresso default) only sees the host View.
    androidTestImplementation(libs.atf)
    androidTestImplementation(libs.test.storage)
    androidTestUtil(libs.test.services)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.robolectric.annotations) // @Config in shared tests is inert on devices
}
