package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.agent.contacts.AndroidContactsProvider
import com.bydmate.app.agent.contacts.CompositeContactsProvider
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.agent.contacts.VendorContactsSource
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U4/S3 wiring guard without a Hilt runtime: the module binds the layered composite
 * behind the [com.bydmate.app.agent.contacts.ContactsProvider] port the tool packs
 * depend on, so a future edit cannot silently downgrade production to layer 1 only.
 */
class ContactsContributorModuleTest {

    @Test fun `contactsProvider binds the composite behind the port`() {
        val provider = ContactsContributorModule.contactsProvider(
            context = mockk<Context>(relaxed = true),
            primary = mockk<AndroidContactsProvider>(relaxed = true),
            vendor = mockk<VendorContactsSource>(relaxed = true),
            pbap = mockk<PbapContactsSource>(relaxed = true),
            io = Dispatchers.Unconfined,
        )

        assertTrue(provider is CompositeContactsProvider)
    }
}
