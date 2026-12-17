import java.util.zip.ZipFile
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "1.9.24"
    kotlin("plugin.serialization") version "1.9.24"
}

repositories { mavenCentral() }

val moduleDir = file(providers.gradleProperty("moduleDir").get())
val sdk = file(providers.gradleProperty("coreSdk").get())
val androidSdk = file(providers.environmentVariable("ANDROID_HOME").get())
val platform = androidSdk.resolve("platforms/android-35/android.jar")
val windows = System.getProperty("os.name").startsWith("Windows")
val buildTools = providers.gradleProperty("buildToolsVersion").orElse("35.0.0").get()
val d8 = androidSdk.resolve("build-tools/$buildTools/${if (windows) "d8.bat" else "d8"}")
layout.buildDirectory.set(moduleDir.resolve("build"))
kotlin.sourceSets.named("main") { kotlin.setSrcDirs(listOf(moduleDir.resolve("src/main/kotlin"))) }

kotlin.sourceSets.named("test") { kotlin.setSrcDirs(listOf(moduleDir.resolve("src/test/kotlin"))) }
tasks.test { workingDir(moduleDir) }

val onnxAar by configurations.creating { isTransitive = false }
val onnxClasses = layout.buildDirectory.file("sdk/onnx-runtime.jar")
val extractOnnx by tasks.registering {
    inputs.files(onnxAar)
    outputs.file(onnxClasses)
    doLast {
        val target = onnxClasses.get().asFile
        target.parentFile.mkdirs()
        ZipFile(onnxAar.singleFile).use { archive ->
            archive.getInputStream(archive.getEntry("classes.jar")).use { source ->
                target.outputStream().use { source.copyTo(it) }
            }
        }
    }
}

dependencies {
    testImplementation(files(sdk, platform))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.6.3")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.1")
    compileOnly(files(sdk, platform))
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.6.3")
    onnxAar("com.microsoft.onnxruntime:onnxruntime-android:1.28.0@aar")
    compileOnly(files(onnxClasses).builtBy(extractOnnx))
}

tasks.withType<KotlinCompile>().configureEach { kotlinOptions.jvmTarget = "1.8" }
java { targetCompatibility = JavaVersion.VERSION_1_8 }

val moduleJar = tasks.jar.flatMap { it.archiveFile }
val dexDir = layout.buildDirectory.dir("dex")
tasks.register<Exec>("moduleDex") {
    dependsOn(tasks.jar)
    inputs.file(moduleJar)
    inputs.files(configurations.compileClasspath)
    outputs.file(dexDir.map { it.file("classes.dex") })
    doFirst {
        val output = dexDir.get().asFile.also { it.mkdirs() }
        val executable = if (windows) listOf("cmd.exe", "/c", d8.absolutePath) else listOf(d8.absolutePath)
        commandLine(executable + listOf("--min-api", "28", "--release", "--lib", platform.absolutePath,
            "--output", output.absolutePath) +
            configurations.compileClasspath.get().files.filter { it != platform }.flatMap { listOf("--classpath", it.absolutePath) } +
            moduleJar.get().asFile.absolutePath)
    }
}
