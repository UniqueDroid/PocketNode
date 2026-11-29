package com.pocketnode.server.models

import android.app.DownloadManager
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadAdoptionTest {
    @Test
    fun `downloads from an earlier process are finished resumed or dropped`() {
        assertEquals(AdoptAction.FINISH, adoptAction(DownloadManager.STATUS_SUCCESSFUL))
        assertEquals(AdoptAction.RESUME, adoptAction(DownloadManager.STATUS_RUNNING))
        assertEquals(AdoptAction.RESUME, adoptAction(DownloadManager.STATUS_PENDING))
        assertEquals(AdoptAction.RESUME, adoptAction(DownloadManager.STATUS_PAUSED))
        assertEquals(AdoptAction.DROP, adoptAction(DownloadManager.STATUS_FAILED))
    }

    @Test
    fun `model id comes from the part file name`() {
        assertEquals("gemma", modelIdFromPartName("gemma.litertlm.part"))
        assertEquals(null, modelIdFromPartName("gemma.litertlm"))
        assertEquals(null, modelIdFromPartName("../x.litertlm.part"))
    }
}
