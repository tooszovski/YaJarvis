package local.yajarvis.session

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * The source manifest policy of the background probe: an exact permission allowlist, exactly one
 * unexported microphone foreground service, no receiver. verify-apk checks the same on the built APK.
 * Gradle runs the tests of :domain in the android/domain directory.
 */
class ManifestPolicyTest {
    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val toolsNs = "http://schemas.android.com/tools"
    private val allowed = setOf(
        "android.permission.RECORD_AUDIO",
        "android.permission.FOREGROUND_SERVICE",
        "android.permission.FOREGROUND_SERVICE_MICROPHONE",
        "android.permission.POST_NOTIFICATIONS"
    )

    private fun parse(xml: String): Document = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(xml.byteInputStream())

    /** Returns every violation of the policy in the union of [manifests]. Empty means accepted. */
    private fun violations(vararg manifests: String): List<String> {
        val documents = manifests.map(::parse)
        fun elements(tag: String) = documents.flatMap { document ->
            val nodes = document.getElementsByTagName(tag)
            (0 until nodes.length).map { nodes.item(it) as Element }
        }.filter { it.getAttributeNS(toolsNs, "node") != "remove" }
        val problems = mutableListOf<String>()
        val permissions = elements("uses-permission").map { it.getAttributeNS(androidNs, "name") }.toSet()
        if (permissions != allowed) problems += "permissions $permissions"
        if (elements("uses-permission-sdk-23").isNotEmpty()) problems += "uses-permission-sdk-23"
        if (elements("receiver").isNotEmpty()) problems += "receiver"
        val services = elements("service")
        if (services.size != 1) {
            problems += "services ${services.size}"
        } else {
            val service = services.single()
            if (service.getAttributeNS(androidNs, "name") != ".BackgroundMicService") problems += "service name"
            if (service.getAttributeNS(androidNs, "exported") != "false") problems += "service exported"
            if (service.getAttributeNS(androidNs, "foregroundServiceType") != "microphone") problems += "service type"
            if (service.getElementsByTagName("intent-filter").length != 0) problems += "service intent-filter"
        }
        return problems
    }

    private fun manifest(permissions: List<String> = allowed.toList(), application: String = SERVICE) = """
        <manifest xmlns:android="$androidNs" xmlns:tools="$toolsNs">
        ${permissions.joinToString("\n") { "<uses-permission android:name=\"$it\"/>" }}
        <application>
        <activity android:name=".MainActivity" android:exported="true"/>
        $application
        <receiver android:name="androidx.profileinstaller.ProfileInstallReceiver" tools:node="remove"/>
        </application>
        </manifest>
    """.trimIndent()

    @Test fun sourceManifestsFollowThePolicy() {
        val app = File("../app/src/main/AndroidManifest.xml").readText()
        val audio = File("../audio/src/main/AndroidManifest.xml").readText()
        assertEquals(emptyList<String>(), violations(app, audio))
    }

    @Test fun syntheticValidManifestIsAccepted() {
        assertEquals(emptyList<String>(), violations(manifest()))
    }

    @Test fun policyRejectsEachViolation() {
        val red = mapOf(
            "extra permission" to manifest(allowed.toList() + "android.permission.WAKE_LOCK"),
            "missing notification permission" to manifest((allowed - "android.permission.POST_NOTIFICATIONS").toList()),
            "exported service" to manifest(application = SERVICE.replace("exported=\"false\"", "exported=\"true\"")),
            "missing exported" to manifest(application = SERVICE.replace("android:exported=\"false\"", "")),
            "second service" to manifest(application = SERVICE + "<service android:name=\".Other\" android:exported=\"false\"/>"),
            "no service" to manifest(application = ""),
            "wider type" to manifest(application = SERVICE.replace("\"microphone\"", "\"microphone|camera\"")),
            "intent filter" to manifest(application = SERVICE.replace("/>",
                "><intent-filter><action android:name=\"x\"/></intent-filter></service>")),
            "receiver" to manifest(application = SERVICE + "<receiver android:name=\".Stop\" android:exported=\"false\"/>")
        )
        for ((name, xml) in red) assertTrue(name, violations(xml).isNotEmpty())
    }

    private companion object {
        const val SERVICE = "<service android:name=\".BackgroundMicService\" android:exported=\"false\" " +
            "android:foregroundServiceType=\"microphone\"/>"
    }
}
