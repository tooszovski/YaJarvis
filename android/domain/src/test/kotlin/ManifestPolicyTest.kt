package local.yajarvis.session

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * The source manifest policy of the background probe: an exact permission allowlist, exactly one
 * unexported microphone foreground service with exactly three attributes and no child element, exactly one
 * activity, no receiver, provider or activity-alias. verify-apk checks the same on the built APK; it also
 * allows the unexported AndroidX startup provider that library manifests merge in.
 * android/domain/build.gradle.kts passes the source manifests in the system property [MANIFESTS] and
 * declares them as test inputs.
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
        for (tag in listOf("receiver", "provider", "activity-alias")) {
            if (elements(tag).isNotEmpty()) problems += tag
        }
        val activities = elements("activity").map { it.getAttributeNS(androidNs, "name") }
        if (activities != listOf(".MainActivity")) problems += "activities $activities"
        val services = elements("service")
        if (services.size != 1) {
            problems += "services ${services.size}"
        } else {
            val service = services.single()
            if (service.getAttributeNS(androidNs, "name") != ".BackgroundMicService") problems += "service name"
            if (service.getAttributeNS(androidNs, "exported") != "false") problems += "service exported"
            if (service.getAttributeNS(androidNs, "foregroundServiceType") != "microphone") problems += "service type"
            val attributes = (0 until service.attributes.length).map {
                val attribute = service.attributes.item(it)
                "${attribute.namespaceURI}:${attribute.localName}"
            }.toSet()
            if (attributes != SERVICE_ATTRIBUTES.map { "$androidNs:$it" }.toSet()) problems += "service attributes $attributes"
            val children = (0 until service.childNodes.length).count { service.childNodes.item(it) is Element }
            if (children != 0) problems += "service children $children"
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
        val paths = requireNotNull(System.getProperty(MANIFESTS)) { "Gradle must set $MANIFESTS" }
            .split(File.pathSeparator)
        assertEquals(listOf("app", "audio"), paths.map { File(it).parentFile.parentFile.parentFile.name })
        assertEquals(emptyList<String>(), violations(*paths.map { File(it).readText() }.toTypedArray()))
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
            "receiver" to manifest(application = SERVICE + "<receiver android:name=\".Stop\" android:exported=\"false\"/>"),
            "provider" to manifest(application = SERVICE + "<provider android:name=\".P\" android:authorities=\"x\"/>"),
            "activity-alias" to manifest(application = SERVICE + "<activity-alias android:name=\".A\" " +
                "android:targetActivity=\".MainActivity\"/>"),
            "second activity" to manifest(application = SERVICE + "<activity android:name=\".Other\"/>"),
            "service meta-data" to manifest(application = SERVICE.replace("/>",
                "><meta-data android:name=\"x\" android:value=\"y\"/></service>"))
        ) + EXTRA_SERVICE_ATTRIBUTES.associate { attribute ->
            "service $attribute" to manifest(application = SERVICE.replace("/>", " $attribute/>"))
        }
        for ((name, xml) in red) assertTrue(name, violations(xml).isNotEmpty())
    }

    private companion object {
        const val MANIFESTS = "yajarvis.sourceManifests"
        val SERVICE_ATTRIBUTES = setOf("name", "exported", "foregroundServiceType")
        /** Each one changes the process, the isolation, the boot behaviour or the callers of the service. */
        val EXTRA_SERVICE_ATTRIBUTES = listOf(
            "android:process=\":probe\"", "android:isolatedProcess=\"true\"", "android:directBootAware=\"true\"",
            "android:permission=\"x\"", "android:enabled=\"true\"", "android:stopWithTask=\"false\""
        )
        const val SERVICE = "<service android:name=\".BackgroundMicService\" android:exported=\"false\" " +
            "android:foregroundServiceType=\"microphone\"/>"
    }
}
