package com.pocketnode.server

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * From Android 17 (targetSdk 37) the system blocks local network connections, including incoming ones,
 * if the app has not declared and been granted ACCESS_LOCAL_NETWORK. Without the declaration
 * clients on the same network cannot reach the server (timeout, not even a TCP ACK).
 */
class ManifestTest {
    private val manifest = File("src/main/AndroidManifest.xml").readText()

    @Test
    fun `manifest declares local network access`() {
        assertTrue("android.permission.ACCESS_LOCAL_NETWORK" in manifest)
    }

    @Test
    fun `declares all files access`() {
        assertTrue("android.permission.MANAGE_EXTERNAL_STORAGE" in manifest)
    }

    @Test
    fun `manifest uses the pocketnode launcher icon`() {
        assertTrue("android:icon=\"@mipmap/ic_launcher\"" in manifest)
        assertTrue(File("src/main/res/mipmap-anydpi/ic_launcher.xml").readText().contains("<monochrome"))
    }

    @Test
    fun `notification uses the pocketnode status icon`() {
        val service = File("src/main/java/com/pocketnode/server/service/PocketNodeService.kt").readText()
        assertTrue("R.drawable.ic_stat_pocketnode" in service)
    }

    @Test
    fun `cleartext http is allowed only to localhost for the test chat`() {
        assertTrue("android:networkSecurityConfig=\"@xml/network_security_config\"" in manifest)
        val config = File("src/main/res/xml/network_security_config.xml").readText()
        assertTrue(Regex("<base-config[^>]*cleartextTrafficPermitted=\"false\"").containsMatchIn(config), config)
        assertTrue(Regex("<domain-config[^>]*cleartextTrafficPermitted=\"true\"").containsMatchIn(config), config)
        assertTrue("<domain includeSubdomains=\"false\">127.0.0.1</domain>" in config, config)
    }

    @Test
    fun `server mode activity is not exported`() {
        val activity = manifest.substringAfter("android:name=\".ui.ServerModeActivity\"").substringBefore("/>")
        assertTrue("android:exported=\"false\"" in activity, activity)
    }

    @Test
    fun `file provider exports only the profile folder`() {
        assertTrue("androidx.core.content.FileProvider" in manifest)
        assertTrue("android:authorities=\"\${applicationId}.profiles\"" in manifest, manifest)
        assertTrue("android:exported=\"false\"" in manifest.substringAfter("androidx.core.content.FileProvider").substringBefore("</provider>"))
        assertTrue("android:grantUriPermissions=\"true\"" in manifest)
        assertTrue("@xml/file_paths" in manifest)
        val paths = File("src/main/res/xml/file_paths.xml").readText()
        val entries = Regex("<([a-z-]+-path)\\b[^>]*>").findAll(paths).map { it.value }.toList()
        assertEquals(1, entries.size, paths)
        assertTrue(entries.single().startsWith("<cache-path"), paths)
        assertTrue("path=\"export/\"" in entries.single(), paths)
    }
}
