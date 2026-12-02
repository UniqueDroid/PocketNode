package com.pocketnode.server.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ModelFolderTest {
    private val root = "/storage/emulated/0"

    @Test
    fun `primary maps to the external root`() {
        assertEquals("/storage/emulated/0/AI-Modelle", treeDocumentIdToPath("primary:AI-Modelle", root))
    }

    @Test
    fun `primary root itself`() {
        assertEquals("/storage/emulated/0", treeDocumentIdToPath("primary:", root))
    }

    @Test
    fun `nested and spaces`() {
        assertEquals("/storage/emulated/0/A B/C", treeDocumentIdToPath("primary:A B/C", root))
    }

    @Test
    fun `duplicate and trailing slashes are normalised`() {
        assertEquals("/storage/emulated/0/A/B", treeDocumentIdToPath("primary:A//B/", root))
        assertEquals("/storage/emulated/0/A", treeDocumentIdToPath("primary:/A/./", "/storage/emulated/0/"))
    }

    @Test
    fun `sd card volume`() {
        assertEquals("/storage/1A2B-3C4D/Models", treeDocumentIdToPath("1A2B-3C4D:Models", root))
        assertEquals("/storage/1A2B-3C4D", treeDocumentIdToPath("1A2B-3C4D:", root))
    }

    @Test
    fun `other providers are rejected`() {
        for (id in listOf("raw:/storage/x", "msf:123", "home:Docs", "", "noColon", ":x", "downloads:x")) {
            assertNull(treeDocumentIdToPath(id, root), id)
        }
    }

    @Test
    fun `traversal is rejected`() {
        for (id in listOf("primary:../x", "primary:a/../b", "primary:a/..", "1A2B-3C4D:..", "primary:a/../../b")) {
            assertNull(treeDocumentIdToPath(id, root), id)
        }
        // A name that merely contains dots is fine.
        assertEquals("/storage/emulated/0/a..b", treeDocumentIdToPath("primary:a..b", root))
    }

    @Test
    fun `state for each case`() {
        assertEquals(ModelFolderState.NONE, modelFolderState(null, true) { true })
        assertEquals(ModelFolderState.NO_PERMISSION, modelFolderState("/x", false) { true })
        assertEquals(ModelFolderState.UNREADABLE, modelFolderState("/x", true) { false })
        assertEquals(ModelFolderState.OK, modelFolderState("/x", true) { it == "/x" })
    }

    @Test
    fun `picked folder needs the external storage provider`() {
        assertEquals("/storage/emulated/0/AI", pickedFolderPath(EXTERNAL_STORAGE_AUTHORITY, "primary:AI", root))
        assertNull(pickedFolderPath("com.example.cloud.documents", "primary:AI", root))
        assertNull(pickedFolderPath("com.android.providers.downloads.documents", "primary:AI", root))
        assertNull(pickedFolderPath(null, "primary:AI", root))
        assertNull(pickedFolderPath(EXTERNAL_STORAGE_AUTHORITY, null, root))
    }
}
