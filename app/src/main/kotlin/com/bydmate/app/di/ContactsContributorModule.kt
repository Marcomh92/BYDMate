package com.bydmate.app.di

import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.contacts.AndroidContactsProvider
import com.bydmate.app.agent.contacts.ContactsProvider
import com.bydmate.app.agent.contacts.ContactsToolContributor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** Registers the phone-book tools with the feature-tool dispatcher. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ContactsContributorModule {

    @Binds
    @IntoSet
    abstract fun contactsTools(impl: ContactsToolContributor): AgentToolContributor

    /** The tool packs depend on the interface, so tests can substitute a fake provider. */
    @Binds
    abstract fun contactsProvider(impl: AndroidContactsProvider): ContactsProvider
}
