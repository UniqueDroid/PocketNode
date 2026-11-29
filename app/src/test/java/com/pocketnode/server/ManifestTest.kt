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
}
