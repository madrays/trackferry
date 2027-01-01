// Both apps load the same API 23 library. JVM tests do not need an NDK.
import java.util.Properties

val script = rootProject.file("../scripts/build-decode.sh")
val output = layout.buildDirectory.dir("generated/decode")
val buildDecoder = tasks.register<Exec>("buildDecoder") {
    inputs.files(script, rootProject.fileTree("../native-core/decode") { include("*.c", "*.h") })
    outputs.files(listOf("arm64-v8a", "armeabi-v7a").map { output.get().file("$it/libtfdecode.so") })
    val local = rootProject.file("local.properties")
    if (local.isFile && System.getenv("ANDROID_HOME").isNullOrBlank()) {
        val sdk = Properties().apply { local.inputStream().use(::load) }.getProperty("sdk.dir")
        if (!sdk.isNullOrBlank()) environment("ANDROID_HOME", sdk)
    }
    commandLine("bash", script.absolutePath, "android", output.get().asFile.absolutePath)
}

tasks.matching { it.name.endsWith("JniLibFolders") && it.name.startsWith("merge") }
    .configureEach { dependsOn(buildDecoder) }
