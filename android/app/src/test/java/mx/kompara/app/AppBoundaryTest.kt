package mx.kompara.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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
}
