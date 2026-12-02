package com.pocketnode.server.ui

import com.pocketnode.server.R
import com.pocketnode.server.service.FailureCause
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerFailureTextsTest {
    @Test
    fun `busy port maps to its string resource with the port`() {
        assertEquals(ReasonText.Localized(R.string.server_failure_port_in_use, listOf(8080)), causeText(FailureCause.PortInUse(8080)))
    }

    @Test
    fun `system message is shown unchanged`() {
        assertEquals(ReasonText.Raw("boom"), causeText(FailureCause.Raw("boom")))
    }

    @Test
    fun `format resolves localized text through the given function`() {
        val text = causeText(FailureCause.PortInUse(8080)).format { id, args -> "$id:${args.toList()}" }
        assertEquals("${R.string.server_failure_port_in_use}:[8080]", text)
        assertEquals("boom", causeText(FailureCause.Raw("boom")).format { _, _ -> error("not called") })
    }
}
