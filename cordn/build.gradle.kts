import com.vanniktech.maven.publish.KotlinMultiplatform
import com.vanniktech.maven.publish.SourcesJar
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.serialization)
    alias(libs.plugins.vanniktech.mavenPublish)
    // Releases go to Nostr + Blossom: publishToNostr. Its relays come from gradle.properties (magpie.*).
    id("com.vitorpamplona.magpie.publish")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    // JVM 21, like Quartz: Kotlin will not inline Quartz's functions (built for 21) into older bytecode.
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

    android {
        namespace = "com.vitorpamplona.cordn"
        compileSdk =
            libs.versions.android.compileSdk
                .get()
                .toInt()
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()

        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }

        withHostTest {}
    }

    // The same native targets as Quartz.
    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    linuxX64()

    // The web target. Node runs its tests; a browser app consumes the same klib.
    // Mocha's default timeout is 2 s a test, too short for the MLS and media crypto tests.
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        nodejs {
            testTask { useMocha { timeout = "600s" } }
        }
    }

    applyDefaultHierarchyTemplate()

    // Test vectors live in src/commonTest/resources. JVM tests read them from the classpath;
    // native test binaries have none, so they resolve paths against this variable.
    val resourcesRoot = project.file("src/commonTest/resources").absolutePath

    tasks.withType<Test>().configureEach {
        maxHeapSize = "4g"
        environment("TEST_RESOURCES_ROOT", resourcesRoot)
    }

    tasks.withType<KotlinNativeTest>().configureEach {
        environment("TEST_RESOURCES_ROOT", resourcesRoot)
        // Propagates the variable into the iOS simulator.
        environment("SIMCTL_CHILD_TEST_RESOURCES_ROOT", resourcesRoot)
    }

    sourceSets {
        commonMain.dependencies {
            // Events, tags, signers and the relay client. api: cordn's API takes and returns them.
            api(libs.quartz)
            // The RFC 9420 engine. api: CordnGroupSync and the codecs expose its types.
            api(libs.mls.kmp)
            // SHA, HKDF, ChaCha20-Poly1305 and secure random.
            api(libs.crypto)

            api(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)

            // @Immutable and @Stable
            implementation(libs.androidx.compose.runtime.annotation)
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }

        // JVM/Android-only tests (java.io, JUnit, the in-process relay).
        val jvmAndroidTest =
            create("jvmAndroidTest") {
                dependsOn(commonTest.get())
            }

        jvmTest {
            dependsOn(jvmAndroidTest)
            dependencies {
                // Quartz leaves the secp256k1 JNI variant to the app; tests are the app here.
                implementation(libs.secp256k1.kmp.jni.jvm)
            }
        }

        getByName("androidHostTest") {
            dependsOn(jvmAndroidTest)
            dependencies {
                implementation(libs.secp256k1.kmp.jni.jvm)
            }
        }
    }
}

// JVM-only APIs must not reach the source sets Apple, Linux and the web compile.
apply(from = rootProject.file("gradle/kmp-purity.gradle.kts"))

mavenPublishing {
    // sources publishing is always enabled by the Kotlin Multiplatform plugin
    configure(
        KotlinMultiplatform(
            sourcesJar = SourcesJar.Sources(),
        ),
    )

    // groupId, artifactId, and version are configured via gradle.properties
    // (GROUP, POM_ARTIFACT_ID, VERSION_NAME) so CI can override VERSION_NAME
    // via ORG_GRADLE_PROJECT_VERSION_NAME without conflicting with a hardcoded value.
    publishToMavenCentral(automaticRelease = true)

    // CI provides the key (ORG_GRADLE_PROJECT_signingInMemoryKey); without one,
    // publishToMavenLocal still works for testing a local build in a consumer.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }

    pom {
        name = "cordn: MLS group messaging over an MCP coordinator for Kotlin Multiplatform"
        description = "cordn (MLS over a ContextVM/MCP coordinator) on Quartz and mls-kmp for JVM, Android, iOS, macOS, Linux & Wasm"
        inceptionYear = "2026"
        url = "https://github.com/vitorpamplona/cordn-kmp/"
        licenses {
            license {
                name = "MIT License"
                url = "https://github.com/vitorpamplona/cordn-kmp/blob/main/LICENSE"
            }
        }
        developers {
            developer {
                id = "vitorpamplona"
                name = "Vitor Pamplona"
                url = "http://vitorpamplona.com"
                email = "vitor@vitorpamplona.com"
            }
        }
        scm {
            url = "https://github.com/vitorpamplona/cordn-kmp/"
            connection = "https://github.com/vitorpamplona/cordn-kmp.git"
        }
    }
}
