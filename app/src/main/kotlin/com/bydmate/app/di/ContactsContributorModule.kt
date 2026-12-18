package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.contacts.AndroidContactsProvider
import com.bydmate.app.agent.contacts.CompositeContactsProvider
import com.bydmate.app.agent.contacts.ContactsProvider
import com.bydmate.app.agent.contacts.ContactsToolContributor
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.agent.contacts.VendorContactsSource
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher

/** Registers the phone-book tools and the layered composite contacts provider. */
@Module
@InstallIn(SingletonComponent::class)
object ContactsContributorModule {

    @Provides
    @IntoSet
    fun contactsTools(impl: ContactsToolContributor): AgentToolContributor = impl

    /**
     * The tool packs depend on the port; production composes ContactsContract (visible + invisible
     * directory + raw fallback), vendor-provider discovery, and the PBAP fallback behind it, so
     * tests can still substitute a fake provider.
     */
    @Provides
    @Singleton
    fun contactsProvider(
        @ApplicationContext context: Context,
        primary: AndroidContactsProvider,
        vendor: VendorContactsSource,
        pbap: PbapContactsSource,
        @Named("io") io: CoroutineDispatcher,
    ): ContactsProvider = CompositeContactsProvider(context, primary, vendor, pbap, io)
}
