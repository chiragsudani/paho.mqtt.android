import info.git.versionHelper.getVersionText
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("maven-publish")
    id("com.google.devtools.ksp")
}

android {
    namespace = "info.mqtt.android.service"
    testNamespace = "info.mqtt.android.service.test"
    compileSdk = 37
    defaultConfig {
        minSdk = 24

        // Android Studio 4.1 doesn"t generate versionName in libraries any more
        // https://developer.android.com/studio/releases/gradle-plugin#version_properties_removed_from_buildconfig_class_in_library_projects
        buildConfigField("String", "VERSION_NAME", "\"${getVersionText()}\"")

        testApplicationId = "info.mgtt.android.service.test"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testInstrumentationRunnerArguments.putAll(
            mapOf(
                "useTestStorageService" to "true",
            ),
        )

        packaging {
            resources {
                pickFirsts += setOf("META-INF/serviceLibrary_debug.kotlin_module")
            }
        }

        ksp {
            arg("room.schemaLocation", "$projectDir/schemas")
        }

        buildTypes {
            release {
                isMinifyEnabled = false
                consumerProguardFile("proguard-sdk.pro")
            }
        }

        buildFeatures {
            buildConfig = true
        }
    }

    testOptions {
        targetSdk = 36
    }

    testFixtures {
        enable = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
        }
    }
    publishing {
        singleVariant("release") {}
    }
}

// Rebuild the Paho client with the receiver shutdown patch and embed one JAR in the AAR.
val pahoClient = "org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5"
val pahoSources = configurations.detachedConfiguration(dependencies.create("$pahoClient:sources"))
    .apply { isTransitive = false }
val pahoBinary = configurations.detachedConfiguration(dependencies.create(pahoClient))
    .apply { isTransitive = false }
val receiverShutdownPatch = layout.projectDirectory.file("paho-java/receiver-shutdown.patch")

val preparePahoSources = tasks.register<Sync>("preparePahoSources") {
    from(pahoSources.elements.map { zipTree(it.single().asFile) }) { include("org/**/*.java") }
    into(layout.buildDirectory.dir("paho-java/sources"))
    inputs.file(receiverShutdownPatch).withPathSensitivity(PathSensitivity.RELATIVE)

    doLast {
        providers.exec {
            workingDir(destinationDir)
            // Apply to the extracted sources without traversing into the Android Git checkout.
            environment("GIT_CEILING_DIRECTORIES", destinationDir.parent)
            commandLine("git", "apply", "--whitespace=nowarn", receiverShutdownPatch.asFile.absolutePath)
        }.result.get().assertNormalExitValue()
    }
}

val compilePatchedPaho = tasks.register<JavaCompile>("compilePatchedPaho") {
    source(preparePahoSources)
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("paho-java/classes"))
    options.encoding = "UTF-8"
    options.release.set(8)
}

val patchedPahoJar = tasks.register<Jar>("patchedPahoJar") {
    val pahoNoticePath = "org/eclipse/paho/client/mqttv3/paho-mqtt-v3-notice.html"
    inputs.property("pahoNoticePath", pahoNoticePath)
    archiveFileName.set("org.eclipse.paho.client.mqttv3-1.2.5-patched.jar")
    destinationDirectory.set(layout.buildDirectory.dir("paho-java"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.FAIL
    from(compilePatchedPaho.flatMap { it.destinationDirectory })
    from(pahoBinary.elements.map { zipTree(it.single().asFile) }) {
        // Keep the upstream resources and notices. Recompiling invalidates the original signature.
        exclude(
            "**/*.class", "META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.RSA",
            "META-INF/*.DSA", "META-INF/*.EC", "META-INF/SIG-*",
        )
        eachFile {
            // Give the upstream notice a unique path so AGP keeps it in the AAR.
            if (path == "about.html") {
                path = pahoNoticePath
            }
        }
    }
}

dependencies {
    api(files(patchedPahoJar.flatMap { it.archiveFile }))
    implementation("androidx.legacy:legacy-support-v4:1.0.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.4.21")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("com.github.AppDevNext.Logcat:LogcatCoreLib:3.6")

    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    androidTestImplementation("androidx.test.ext:junit-ktx:1.2.1")
    androidTestUtil("androidx.test.services:test-services:1.6.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("maven") {
                from(components["release"])
                pom {
                    licenses {
                        license {
                            name = "Apache License Version 2.0"
                            url = "https://github.com/hannesa2/paho.mqtt.android/blob/master/LICENSE"
                        }
                    }
                }
            }
        }
    }
}
