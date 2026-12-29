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
 * activity, no receiver, provider or activity-alias, and exactly one package visibility query: one intent with
 * one action TTS_SERVICE for the TTS diagnostic, nothing else. verify-apk checks the same on the built APK; it
 * also allows the unexported AndroidX startup provider that library manifests merge in.
 * android/domain/build.gradle.kts passes the source manifests in the system property [MANIFESTS] and
 * declares them as test inputs.
 *
 * YJ-181 / C6: the connected flavor merges one more overlay, passed in [CONNECTED_MANIFEST]. The offline policy above
 * does not change. The overlay has an exact shape: the INTERNET permission, usesCleartextTraffic="false" and the own
 * label on the application and on MainActivity, nothing else. So the connected app has exactly the four permissions
 * plus INTERNET, the same components and the same query, and no networkSecurityConfig.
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
        problems += queryViolations(elements("queries"))
        return problems
    }

    private fun children(element: Element) =
        (0 until element.childNodes.length).mapNotNull { element.childNodes.item(it) as? Element }

    /** Exactly one queries element under manifest, with exactly one intent that holds exactly one action TTS_SERVICE. */
    private fun queryViolations(queries: List<Element>): List<String> {
        if (queries.size != 1) return listOf("queries ${queries.size}")
        val query = queries.single()
        val problems = mutableListOf<String>()
        if ((query.parentNode as? Element)?.localName != "manifest") problems += "queries parent"
        if (query.attributes.length != 0) problems += "queries attributes"
        val intents = children(query)
        if (intents.map { it.localName } != listOf("intent")) return problems + "query children ${intents.map { it.localName }}"
        val intent = intents.single()
        if (intent.attributes.length != 0) problems += "query intent attributes"
        val actions = children(intent)
        if (actions.map { it.localName } != listOf("action")) return problems + "query intent children ${actions.map { it.localName }}"
        val action = actions.single()
        val attributes = (0 until action.attributes.length).map {
            val attribute = action.attributes.item(it)
            "${attribute.namespaceURI}:${attribute.localName}"
        }
        if (attributes != listOf("$androidNs:name") || action.getAttributeNS(androidNs, "name") != TTS_SERVICE) {
            problems += "query action $attributes"
        }
        return problems
    }

    /** Every attribute of [element] as "namespace:local=value", so an extra or changed attribute is visible. */
    private fun attributes(element: Element): Set<String> = (0 until element.attributes.length).map {
        val attribute = element.attributes.item(it)
        "${attribute.namespaceURI}:${attribute.localName}=${attribute.nodeValue}"
    }.filter { !it.startsWith("http://www.w3.org/2000/xmlns/:") }.toSet()

    /** Returns every violation of the exact shape of the connected overlay. Empty means accepted. */
    private fun connectedViolations(xml: String): List<String> {
        val root = parse(xml).documentElement
        val problems = mutableListOf<String>()
        if (root.localName != "manifest" || attributes(root).isNotEmpty()) problems += "manifest ${attributes(root)}"
        val top = children(root)
        if (top.map { it.localName } != listOf("uses-permission", "application")) {
            return problems + "manifest children ${top.map { it.localName }}"
        }
        val (permission, application) = top
        if (attributes(permission) != setOf("$androidNs:name=$INTERNET") || children(permission).isNotEmpty()) {
            problems += "permission ${attributes(permission)}"
        }
        val label = setOf("$androidNs:label=$CONNECTED_LABEL", "$toolsNs:replace=android:label")
        if (attributes(application) != label + "$androidNs:usesCleartextTraffic=false") {
            problems += "application ${attributes(application)}"
        }
        val activities = children(application)
        if (activities.map { it.localName } != listOf("activity")) {
            return problems + "application children ${activities.map { it.localName }}"
        }
        val activity = activities.single()
        if (attributes(activity) != label + "$androidNs:name=.MainActivity") problems += "activity ${attributes(activity)}"
        if (children(activity).isNotEmpty()) problems += "activity children"
        return problems
    }

    private fun manifest(
        permissions: List<String> = allowed.toList(),
        application: String = SERVICE,
        queries: String = QUERIES
    ) = """
        <manifest xmlns:android="$androidNs" xmlns:tools="$toolsNs">
        ${permissions.joinToString("\n") { "<uses-permission android:name=\"$it\"/>" }}
        $queries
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

    /** The TTS query has no extra element or attribute, and nothing else asks for package visibility. */
    @Test fun ttsQueryHasNoExtraElements() {
        val action = "<action android:name=\"$TTS_SERVICE\"/>"
        val red = mapOf(
            "missing query" to manifest(queries = ""),
            "second queries" to manifest(queries = QUERIES + QUERIES),
            "query package" to manifest(queries = QUERIES.replace("</queries>", "<package android:name=\"com.example\"/></queries>")),
            "query provider" to manifest(queries = QUERIES.replace("</queries>", "<provider android:authorities=\"x\"/></queries>")),
            "second intent" to manifest(queries = QUERIES.replace("</queries>", "<intent>$action</intent></queries>")),
            "second action" to manifest(queries = QUERIES.replace(action, action + action)),
            "category" to manifest(queries = QUERIES.replace(action, "$action<category android:name=\"x\"/>")),
            "data" to manifest(queries = QUERIES.replace(action, "$action<data android:scheme=\"https\"/>")),
            "other action" to manifest(queries = QUERIES.replace(TTS_SERVICE, "android.intent.action.VIEW")),
            "action attribute" to manifest(queries = QUERIES.replace("/>", " android:priority=\"1\"/>")),
            "queries attribute" to manifest(queries = QUERIES.replace("<queries>", "<queries android:x=\"y\">")),
            "query in application" to manifest(queries = "", application = SERVICE + QUERIES),
            "query permission" to manifest(allowed.toList() + "android.permission.QUERY_ALL_PACKAGES"),
            "internet" to manifest(allowed.toList() + "android.permission.INTERNET")
        )
        for ((name, xml) in red) assertTrue(name, violations(xml).isNotEmpty())
        assertEquals(emptyList<String>(), violations(manifest()))
    }

    @Test fun connectedOverlayAddsExactlyInternet() {
        val path = requireNotNull(System.getProperty(CONNECTED_MANIFEST)) { "Gradle must set $CONNECTED_MANIFEST" }
        val file = File(path)
        assertEquals(listOf("connected", "src", "app"),
            listOf(file.parentFile.name, file.parentFile.parentFile.name, file.parentFile.parentFile.parentFile.name))
        assertEquals(emptyList<String>(), connectedViolations(file.readText()))
        assertEquals(emptyList<String>(), connectedViolations(CONNECTED))
        assertNotEquals("the connected label differs from the offline label", "Джарвис · Аудио", CONNECTED_LABEL)
    }

    @Test fun connectedOverlayRejectsEachViolation() {
        val internet = "<uses-permission android:name=\"$INTERNET\"/>"
        val cleartext = "android:usesCleartextTraffic=\"false\""
        val activity = "<activity android:name=\".MainActivity\" android:label=\"$CONNECTED_LABEL\" " +
            "tools:replace=\"android:label\"/>"
        fun inApplication(xml: String) = CONNECTED.replace("</application>", "$xml</application>")
        val red = mapOf(
            "second permission" to CONNECTED.replace(internet,
                internet + "<uses-permission android:name=\"android.permission.ACCESS_NETWORK_STATE\"/>"),
            "sdk permission" to CONNECTED.replace("uses-permission ", "uses-permission-sdk-23 "),
            "other permission" to CONNECTED.replace(INTERNET, "android.permission.CAMERA"),
            "no permission" to CONNECTED.replace(internet, ""),
            "query" to CONNECTED.replace(internet, "$internet<queries><package android:name=\"x\"/></queries>"),
            "cleartext true" to CONNECTED.replace(cleartext, "android:usesCleartextTraffic=\"true\""),
            "cleartext missing" to CONNECTED.replace(" $cleartext", ""),
            "network security config" to CONNECTED.replace(cleartext, "$cleartext android:networkSecurityConfig=\"@xml/n\""),
            "debuggable" to CONNECTED.replace(cleartext, "$cleartext android:debuggable=\"true\""),
            "offline label" to CONNECTED.replace(CONNECTED_LABEL, "Джарвис · Аудио"),
            "service" to inApplication("<service android:name=\".S\" android:exported=\"false\"/>"),
            "receiver" to inApplication("<receiver android:name=\".R\" android:exported=\"false\"/>"),
            "provider" to inApplication("<provider android:name=\".P\" android:authorities=\"x\"/>"),
            "second activity" to inApplication("<activity android:name=\".Other\"/>"),
            "activity-alias" to inApplication("<activity-alias android:name=\".A\" android:targetActivity=\".MainActivity\"/>"),
            "activity intent filter" to CONNECTED.replace(activity, activity.replace("/>",
                "><intent-filter><action android:name=\"android.intent.action.VIEW\"/></intent-filter></activity>")),
            "activity exported" to CONNECTED.replace("android:name=\".MainActivity\"",
                "android:name=\".MainActivity\" android:exported=\"true\""),
            "manifest package" to CONNECTED.replace("<manifest ", "<manifest package=\"x\" ")
        )
        for ((name, xml) in red) {
            assertNotEquals("fixture unchanged: $name", CONNECTED, xml)
            assertTrue(name, connectedViolations(xml).isNotEmpty())
        }
    }

    private companion object {
        const val MANIFESTS = "yajarvis.sourceManifests"
        const val CONNECTED_MANIFEST = "yajarvis.connectedManifest"
        const val INTERNET = "android.permission.INTERNET"
        const val CONNECTED_LABEL = "Джарвис · Сеть"
        const val CONNECTED = "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" " +
            "xmlns:tools=\"http://schemas.android.com/tools\"><uses-permission android:name=\"$INTERNET\"/>" +
            "<application android:label=\"$CONNECTED_LABEL\" android:usesCleartextTraffic=\"false\" " +
            "tools:replace=\"android:label\"><activity android:name=\".MainActivity\" " +
            "android:label=\"$CONNECTED_LABEL\" tools:replace=\"android:label\"/></application></manifest>"
        val SERVICE_ATTRIBUTES = setOf("name", "exported", "foregroundServiceType")
        /** Each one changes the process, the isolation, the boot behaviour or the callers of the service. */
        val EXTRA_SERVICE_ATTRIBUTES = listOf(
            "android:process=\":probe\"", "android:isolatedProcess=\"true\"", "android:directBootAware=\"true\"",
            "android:permission=\"x\"", "android:enabled=\"true\"", "android:stopWithTask=\"false\""
        )
        const val SERVICE = "<service android:name=\".BackgroundMicService\" android:exported=\"false\" " +
            "android:foregroundServiceType=\"microphone\"/>"
        const val TTS_SERVICE = "android.intent.action.TTS_SERVICE"
        const val QUERIES =
            "<queries><intent><action android:name=\"android.intent.action.TTS_SERVICE\"/></intent></queries>"
    }
}
