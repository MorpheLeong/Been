import java.io.File
import java.security.MessageDigest
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.bugchecking.app"
    compileSdk {
        version = release(37) {
            minorApiLevel = 0
        }
    }
    defaultConfig {
        applicationId = "com.bugchecking.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "com.bugchecking.app.LifeJourneyTestInstrumentation"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "SHOW_DEVELOPER_FEATURES", "true")
        }
        getByName("release") {
            buildConfigField("boolean", "SHOW_DEVELOPER_FEATURES", "false")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

base {
    archivesName.set("Been")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.material3:material3-window-size-class")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("com.google.android.gms:play-services-location:21.4.0")
    implementation("org.maplibre.gl:android-sdk:11.11.0")
    implementation("org.apache.poi:poi:5.4.1")
    implementation("org.apache.poi:poi-ooxml:5.4.1")
    implementation("org.jsoup:jsoup:1.21.2")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.zxing:core:3.5.4")
    implementation("sh.calvin.reorderable:reorderable:3.1.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

val verifyPassportUiTokens = tasks.register("verifyPassportUiTokens") {
    group = "verification"
    description = "Reject raw UI colors, local shapes, theme-shape bypasses, and border widths outside PassportDesign.kt."
    val uiSources = fileTree("src/main/java") {
        include("**/*.kt")
        exclude("**/PassportDesign.kt")
    }
    inputs.files(uiSources)
    doLast {
        val forbidden = linkedMapOf(
            "raw color" to Regex("""Color\(0x[0-9A-Fa-f]+"""),
            "local rounded corner" to Regex("""RoundedCornerShape\("""),
            "theme shape bypass" to Regex("""shape\s*=\s*MaterialTheme\.shapes"""),
            "raw border width" to Regex("""BorderStroke\(\s*\d"""),
        )
        val violations = buildList {
            uiSources.files.sortedBy { it.path }.forEach { source ->
                source.readLines().forEachIndexed { index, line ->
                    forbidden.forEach { (name, pattern) ->
                        if (pattern.containsMatchIn(line)) {
                            add("${source.relativeTo(projectDir)}:${index + 1}: $name: ${line.trim()}")
                        }
                    }
                }
            }
        }
        check(violations.isEmpty()) {
            "UI token guard failed. Move values into PassportDesign.kt or use PassportTokens:\n" +
                violations.joinToString("\n")
        }
    }
}

tasks.named("check") {
    dependsOn(verifyPassportUiTokens)
}

// Private, version-locked test data is supplied explicitly; never fall back to a different fixture.
val privateFixtureRoot = System.getenv("BEEN_PRIVATE_FIXTURES")
android.sourceSets.getByName("test").resources.setSrcDirs(privateFixtureRoot?.let { listOf("$it/unit") } ?: emptyList<String>())
android.sourceSets.getByName("androidTest").assets.setSrcDirs(privateFixtureRoot?.let { listOf("$it/android") } ?: emptyList<String>())
fun verifyPrivateFixtures() {
    val base = requireNotNull(privateFixtureRoot) { "Set BEEN_PRIVATE_FIXTURES to the external fixture directory; see PRIVATE_FIXTURES.md" }
    val expected = listOf(
        "unit/life-journey/gap-replay.json" to "cd27ef61cd5fc388bce43a07c9e973c589cbbd501843919b9540fe2aae4a4ab6",
        "unit/life-journey/plz110-indoor-nov15.tsv" to "29a46ebe5e6789d1dbdfcd80d90317da30b9b0cc6202fb8e034dc7025b32944c",
        "unit/life-journey/product-movement-v1.tsv" to "db07dc825f9faefbc303eee1ed41ea8a33ca59bc2e54603faf10e2b519c52d54",
        "android/queue-stale-dependencies.tsv" to "56bf42da88fbb7bcb41d058a50a1b530b2df01b653a14e719d23ad7855c94748"
    )
    expected.forEach { (relative, sha) ->
        val input = File(base, relative)
        check(input.isFile) { "Missing private fixture: $relative" }
        val actual = MessageDigest.getInstance("SHA-256").digest(input.readBytes()).joinToString("") { "%02x".format(it) }
        check(actual == sha) { "Private fixture SHA-256 mismatch: $relative" }
    }
}
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { doFirst { verifyPrivateFixtures() } }
tasks.matching { it.name == "mergeDebugAndroidTestAssets" }.configureEach { doFirst { verifyPrivateFixtures() } }
