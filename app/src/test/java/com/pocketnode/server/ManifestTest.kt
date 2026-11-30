package com.pocketnode.server

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Ab Android 17 (targetSdk 37) blockiert das System lokale Netzwerkverbindungen, auch eingehende,
 * wenn die App ACCESS_LOCAL_NETWORK nicht deklariert und erhalten hat. Ohne die Deklaration
 * erreichen Clients im selben Netz den Server nicht (Timeout, nicht einmal ein TCP-ACK).
 */
class ManifestTest {
    private val manifest = File("src/main/AndroidManifest.xml").readText()

    @Test
    fun `manifest declares local network access`() {
        assertTrue("android.permission.ACCESS_LOCAL_NETWORK" in manifest)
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
}
