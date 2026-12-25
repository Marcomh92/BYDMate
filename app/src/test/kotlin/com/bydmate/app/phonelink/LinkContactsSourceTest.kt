package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.phonelink.protocol.ContactNumber
import com.bydmate.app.phonelink.protocol.ContactNumberType
import com.bydmate.app.phonelink.protocol.ContactsCodecs
import com.bydmate.app.phonelink.protocol.ContactsLookupResponse
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkContact
import com.bydmate.app.phonelink.protocol.Operation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Phone contacts held in memory go when a feature that uses them is switched off (deferred:L3). */
class LinkContactsSourceTest {

    private val backend = object : LinkBackend {
        override suspend fun call(
            capability: String?,
            op: Operation,
            body: JsonValue.Obj,
            write: Boolean,
        ): BackendOutcome = BackendOutcome.Ok(
            ContactsCodecs.encodeLookupResponse(
                ContactsLookupResponse(
                    listOf(
                        LinkContact(
                            "c-1",
                            "Anna de Vries",
                            listOf(ContactNumber("+31612345678", ContactNumberType.MOBILE, primary = true)),
                        ),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `L3 switching messages or calls off drops the remembered contacts`() = runTest {
        val gate = LinkContentGate(backgroundScope, wallClock = { 0L }, elapsedClock = { 0L })
        val source = LinkContactsSource(
            LinkBackendRouter(real = backend, fake = null, debugEnabled = false),
            gate,
        ) { 0L }

        for (kind in listOf(PhoneContentKind.MESSAGES, PhoneContentKind.CALLS)) {
            source.lookupByName("Anna")
            assertNotNull(source.rememberedContact("c-1"))

            gate.clearKind(kind)

            assertNull("switching $kind off", source.rememberedContact("c-1"))
        }
    }
}
