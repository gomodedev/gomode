// Tests native settings autosave validation, explicit creation, active-session guards, and failed-write recovery.
package com.fghbuild.gomode.ui.settings

import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.testing.MemoryPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsEditsTest {
    @Test
    fun invalidFieldsKeepSavedValuesWhileValidFieldsSaveIndependently() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("First", "https://example.test")
            val initial = repository.settings.first { it.activeServiceId == id }
            val edits = SettingsEdits(repository, backgroundScope)
            edits.editService(initial.services.single())
            edits.service = edits.service?.copy(label = "Updated", url = "http://")
            edits.language = "not_a_tag"
            assertTrue(edits.save(true, commitURL = false))
            val renamed = repository.settings.first { it.services.single().label == "Updated" }
            assertTrue(edits.save(true, commitURL = true))
            assertEquals("https://example.test", renamed.services.single().url)
            assertEquals("en-US", repository.settings.value.voiceLanguageTag)

            edits.service = edits.service?.copy(url = "https://other.test/")
            edits.language = "fr-ca"
            assertTrue(edits.save(false, commitURL = true))
            val updated = repository.settings.first { it.services.single().url == "https://other.test" }
            assertEquals(id, updated.services.single().id)
            assertEquals("Updated", updated.services.single().label)
            assertEquals("en-US", updated.voiceLanguageTag)
            assertTrue(edits.save(true, commitURL = true))
            repository.settings.first { it.voiceLanguageTag == "fr-CA" }
        }

    @Test
    fun validNewDraftsWaitForExplicitCreationAndCannotCreateDuplicates() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            repository.settings.first { it.loadState == SettingsLoadState.Ready }
            val edits = SettingsEdits(repository, backgroundScope)
            assertFalse(edits.addService())
            edits.service = edits.service?.copy(label = "New", url = "https://example.test")
            assertTrue(edits.save(true, commitURL = true))
            assertTrue(
                repository.settings.value.services
                    .isEmpty(),
            )
            assertTrue(edits.addService())
            assertFalse(edits.addService())
            val saved = repository.settings.first { it.services.isNotEmpty() }
            assertEquals(1, saved.services.size)
            assertEquals("New", saved.services.single().label)
        }

    @Test
    fun urlChangesWaitForAFlushWhileLabelsAutosave() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("First", "https://example.test")
            val initial = repository.settings.first { it.activeServiceId == id }
            val edits = SettingsEdits(repository, backgroundScope)
            edits.editService(initial.services.single())
            edits.service = edits.service?.copy(label = "Renamed", url = "https://other.test")
            assertTrue(edits.save(true, commitURL = false))
            val renamed = repository.settings.first { it.services.single().label == "Renamed" }
            assertEquals("https://example.test", renamed.services.single().url)
            assertTrue(edits.save(true, commitURL = true))
            repository.settings.first { it.services.single().url == "https://other.test" }
        }

    // The shell starts voice on what the settings show as soon as save returns.
    @Test
    fun saveReturnsOnceTheSettingsShowTheSavedValues() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("First", "https://example.test")
            val initial = repository.settings.first { it.activeServiceId == id }
            val edits = SettingsEdits(repository, backgroundScope)
            edits.editService(initial.services.single())
            edits.service = edits.service?.copy(label = "Renamed", url = "https://other.test")
            assertTrue(edits.save(true, commitURL = true))
            val service =
                repository.settings.value.services
                    .single()
            assertEquals("Renamed", service.label)
            assertEquals("https://other.test", service.url)
            edits.language = "fr-CA"
            assertTrue(edits.save(true, commitURL = true))
            assertEquals("fr-CA", repository.settings.value.voiceLanguageTag)
        }

    @Test
    fun failedWritesKeepTheDraftForRetryAndReportTheError() =
        runTest {
            val store = MemoryPreferences()
            val repository = SettingsRepository(store, backgroundScope)
            repository.settings.first { it.loadState == SettingsLoadState.Ready }
            val edits = SettingsEdits(repository, backgroundScope)
            edits.language = "fr-CA"
            store.beforeWrite = { throw IOException("Disk full") }
            assertFalse(edits.save(true, commitURL = true))
            assertEquals("fr-CA", edits.language)
            assertEquals(
                UserText.Failure(R.string.settings_failed_save, ErrorDescription(ErrorCause.STORAGE)),
                edits.error,
            )
            assertEquals("en-US", repository.settings.value.voiceLanguageTag)
            store.beforeWrite = {}
            assertTrue(edits.save(true, commitURL = true))
            repository.settings.first { it.voiceLanguageTag == "fr-CA" }
        }

    @Test
    fun leavingSettingsDiscardsGuardedAndInvalidDrafts() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("First", "https://example.test")
            val initial = repository.settings.first { it.activeServiceId == id }
            val edits = SettingsEdits(repository, backgroundScope)
            edits.editService(initial.services.single())
            edits.service = edits.service?.copy(url = "http://")
            edits.language = "fr-CA"
            assertTrue(edits.save(false, commitURL = true))
            edits.discardDrafts()
            assertEquals(null, edits.service)
            assertEquals("en-US", edits.language)
            assertTrue(edits.save(true, commitURL = true))
            assertEquals(initial, repository.settings.value)
        }

    @Test
    fun conflictingAliasesKeepTheSavedAliasAndBlockCreation() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            repository.addService("First", "https://first.test")
            val id = repository.addService("Second", "https://second.test")
            val initial = repository.settings.first { it.activeServiceId == id }
            val edits = SettingsEdits(repository, backgroundScope)
            edits.editService(initial.services.last())
            edits.service = edits.service?.copy(label = "first", url = "https://moved.test")
            assertTrue(edits.aliasTaken)
            assertTrue(edits.save(true, commitURL = true))
            val moved = repository.settings.first { it.services.last().url == "https://moved.test" }
            assertEquals("Second", moved.services.last().label)

            edits.editService(null)
            edits.service = edits.service?.copy(label = "FIRST", url = "https://third.test")
            assertTrue(edits.aliasTaken)
            assertFalse(edits.addService())
            assertEquals(2, repository.settings.value.services.size)
        }

    @Test
    fun conflictingURLsKeepTheSavedURLAndBlockCreation() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            repository.addService("First", "https://first.test")
            val id = repository.addService("Second", "https://second.test")
            val initial = repository.settings.first { it.activeServiceId == id }
            val edits = SettingsEdits(repository, backgroundScope)
            edits.editService(initial.services.last())
            edits.service = edits.service?.copy(label = "Renamed", url = "https://first.test/")
            assertTrue(edits.urlTaken)
            assertTrue(edits.save(true, commitURL = true))
            val renamed = repository.settings.first { it.services.last().label == "Renamed" }
            assertEquals("https://second.test", renamed.services.last().url)

            edits.editService(null)
            edits.service = edits.service?.copy(label = "Third", url = "https://second.test")
            assertTrue(edits.urlTaken)
            assertFalse(edits.addService())
            assertEquals(2, repository.settings.value.services.size)
        }

    @Test
    fun removingTheLastServiceOpensANewDraft() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val first = repository.addService("First", "https://first.test")
            val second = repository.addService("Second", "https://second.test")
            val initial = repository.settings.first { it.activeServiceId == second }
            val edits = SettingsEdits(repository, backgroundScope)
            edits.editService(initial.services.first())
            assertTrue(edits.removeService(first))
            assertEquals(null, edits.service)
            repository.settings.first { it.services.size == 1 }
            assertTrue(edits.removeService(second))
            assertEquals(ServiceEdit(null, "", ""), edits.service)
            repository.settings.first { it.services.isEmpty() }
        }

    // The drafts outlive the settings they started from, such as when tests clear the store.
    @Test
    fun aNewServerIsOfferedWheneverNoneIsSaved() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("First", "https://example.test")
            repository.settings.first { it.activeServiceId == id }
            val edits = SettingsEdits(repository, backgroundScope)
            edits.editService(edits.services.single())
            repository.removeService(id)
            runCurrent()
            assertEquals(ServiceEdit(null, "", ""), edits.service)

            // What the user types there stays until they leave, and the form is still there afterwards.
            edits.service = edits.service?.copy(url = "https://new.example")
            repository.updateVoiceLanguageTag("fr-CA")
            runCurrent()
            assertEquals("fr-CA", edits.language)
            assertEquals("https://new.example", edits.service?.url)
            edits.discardDrafts()
            assertEquals(ServiceEdit(null, "", ""), edits.service)
        }
}
