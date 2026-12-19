package mx.kompara.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** What the app module wires at its boundary, read from its sources (the app module has no Android runtime in tests). */
class AppBoundaryTest {
    private val main = File("src/main")
    private fun source(name: String) = File(main, "java/mx/kompara/app/$name").readText()

    // A-11: an earlier debug install's card recordings (real addresses) do not outlive a release build.
    @Test fun `a release build erases the debug card recordings at start`() {
        val onCreate = source("KomparaApplication.kt").substringAfter("override fun onCreate()")
        assertTrue(Regex("""if \(!BuildConfig\.DEBUG\)[^\n]*DebugRecordings\.erase\(getExternalFilesDir\(null\)\)""")
            .containsMatchIn(onCreate))
    }

    // D-02: another app can start MainActivity with Navigation's own deep-link extras; the activity keeps only a notice.
    @Test fun `MainActivity replaces its intent before Navigation reads it`() {
        val activity = source("MainActivity.kt")
        val onCreate = activity.substringAfter("override fun onCreate(")
        assertTrue("onCreate keeps only the launch intent, before setContent",
            onCreate.indexOf("setIntent(NoticeTarget.launchIntent(intent))").let { it >= 0 && it < onCreate.indexOf("setContent") })
        val onNewIntent = activity.substringAfter("override fun onNewIntent(").substringBefore("override fun")
        assertTrue("onNewIntent keeps only the launch intent", "NoticeTarget.launchIntent(intent)" in onNewIntent)
        assertTrue("and never the raw one", !Regex("""setIntent\(intent\)|super\.onNewIntent\(intent\)""").containsMatchIn(onNewIntent))
    }

    // D-05: allowBackup="false" stops cloud backup, but Android 12+ still moves app data to a new phone unless the
    // extraction rules exclude it. Nothing moves: not the ledger, settings, session or recordings.
    @Test fun `no app data leaves the phone by cloud backup or device transfer`() {
        fun xml(path: String) = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(main, path)).documentElement
        val application = xml("AndroidManifest.xml").getElementsByTagName("application").item(0) as Element
        val android = "http://schemas.android.com/apk/res/android"
        assertEquals("false", application.getAttributeNS(android, "allowBackup"))
        assertEquals("@xml/data_extraction_rules", application.getAttributeNS(android, "dataExtractionRules"))
        val rules = xml("res/xml/data_extraction_rules.xml")
        for (section in listOf("cloud-backup", "device-transfer")) {
            val element = rules.getElementsByTagName(section).item(0) as Element
            assertEquals("$section includes nothing", 0, element.getElementsByTagName("include").length)
            val excluded = element.getElementsByTagName("exclude").let { list ->
                (0 until list.length).map { (list.item(it) as Element).let { e -> e.getAttribute("domain") to e.getAttribute("path") } }
            }
            assertEquals(section, listOf("root", "file", "database", "sharedpref", "external").map { it to "." }.toSet(), excluded.toSet())
        }
    }
}
