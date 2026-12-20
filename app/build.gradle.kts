import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.HostTestBuilder
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.parcelize)
}

android {
    namespace = "org.kreatrix.pushswirl"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "org.kreatrix.pushswirl"
        minSdk = 26
        targetSdk = 36
        versionCode = 19
        versionName = "1.19"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // R8: shrinking, optimization and obfuscation (Google Play requirement).
            // Keep rules for Gson-persisted data: proguard-rules.pro, checked by R8KeepRulesTest.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

base {
    archivesName = "push_swirl-v${android.defaultConfig.versionName}"
}

// The release unit tests also check the release build's R8 output (R8KeepRulesTest): the mapping
// file, and seeds.txt, R8's list of what the keep rules matched (no public artifact; AGP writes it
// next to the bundled mapping).
androidComponents {
    // AGP creates unit-test tasks for the debug build type only; testReleaseUnitTest is needed for this.
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
    onVariants(selector().withBuildType("release")) { variant ->
        val mapping = variant.artifacts.get(SingleArtifact.OBFUSCATION_MAPPING_FILE)
        val seeds = layout.buildDirectory.file("outputs/mapping/${variant.name}/seeds.txt")
        tasks.withType<Test>().matching { it.name == "testReleaseUnitTest" }.configureEach {
            inputs.file(mapping) // also makes the tests run after R8
            jvmArgumentProviders.add(CommandLineArgumentProvider {
                listOf(
                    "-Dr8.mapping=${mapping.get().asFile.absolutePath}",
                    "-Dr8.seeds=${seeds.get().asFile.absolutePath}"
                )
            })
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    testImplementation(libs.junit)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.gson)
}
