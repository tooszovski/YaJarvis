plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
dependencies { testImplementation("junit:junit:4.13.2") }
// ManifestPolicyTest reads the source manifests of app and audio. Declare them as inputs, so a manifest-only
// change reruns :domain:test, and pass the exact paths, so the test never guesses a directory.
// TtsAdapterSourceTest reads the TTS adapter source of audio. It is an input for the same reason.
tasks.test {
    val manifests = listOf(
        rootProject.file("app/src/main/AndroidManifest.xml"),
        rootProject.file("audio/src/main/AndroidManifest.xml")
    )
    inputs.files(manifests).withPropertyName("sourceManifests").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.sourceManifests", manifests.joinToString(File.pathSeparator) { it.path })
    // YJ-181 / C6: the overlay of the connected flavor, checked as a separate exact policy on top of the two above.
    val connectedManifest = rootProject.file("app/src/connected/AndroidManifest.xml")
    inputs.file(connectedManifest).withPropertyName("connectedManifest").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.connectedManifest", connectedManifest.path)
    // ConnectedUiSourceTest (YJ-198 / C8a) reads the connected screens next to that manifest; a ui-only change reruns it.
    val connectedUi = rootProject.file("app/src/connected/kotlin/ui")
    inputs.dir(connectedUi).withPropertyName("connectedUiSources").withPathSensitivity(PathSensitivity.RELATIVE)
    val ttsAdapter = rootProject.file("audio/src/main/kotlin/AndroidTts.kt")
    inputs.file(ttsAdapter).withPropertyName("ttsAdapterSource").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.ttsAdapterSource", ttsAdapter.path)
    // ReplyAdapterSourceTest reads the reply PCM adapter source of audio (YJ-156), for the same reason.
    val replyAdapter = rootProject.file("audio/src/main/kotlin/AndroidReplyAudio.kt")
    inputs.file(replyAdapter).withPropertyName("replyAdapterSource").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.replyAdapterSource", replyAdapter.path)
    // AppThemeSourceTest reads the Compose sources of app (palette and contrast contract, YJ-130).
    val appSources = rootProject.file("app/src/main/kotlin")
    inputs.dir(appSources).withPropertyName("appSources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.appSources", appSources.path)
    val audioRuntime = rootProject.file("audio/src/main/kotlin/AudioRuntime.kt")
    inputs.file(audioRuntime).withPropertyName("audioRuntimeSource").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.audioRuntimeSource", audioRuntime.path)
    // ReplyBankAssetTest reads the fixed reply bank (YJ-162): the staged assets of audio, the reviewed manifest and
    // the asset adapter source. Bytes only; nothing plays.
    val replyBankAssets = rootProject.file("audio/src/main/assets")
    inputs.dir(replyBankAssets).withPropertyName("replyBankAssets").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.replyBankAssets", replyBankAssets.path)
    val replyBankManifest = rootProject.file("audio/voice-bank/manifest.json")
    inputs.file(replyBankManifest).withPropertyName("replyBankManifest").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.replyBankManifest", replyBankManifest.path)
    val replyBankAdapter = rootProject.file("audio/src/main/kotlin/ReplyBankAssets.kt")
    inputs.file(replyBankAdapter).withPropertyName("replyBankAdapterSource").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.replyBankAdapterSource", replyBankAdapter.path)
    systemProperty("yajarvis.replyBankSource", file("src/main/kotlin/ReplyBank.kt").path)
}
