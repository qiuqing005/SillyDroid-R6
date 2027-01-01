package com.jm.sillydroid.feature.settings.viewmodel

import android.net.Uri
import com.jm.sillydroid.core.model.settings.TavernDataArchiveKind
import com.jm.sillydroid.domain.settings.DataArchiveRepository
import com.jm.sillydroid.domain.settings.TavernDataLocation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DataLocationViewModelTest {
    private val repository = FakeArchive()
    private val target = LocationChange.Shared("/chosen/SillyDroid/data")
    private lateinit var model: DataLocationViewModel

    @Before
    fun setUp() {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        model = DataLocationViewModel(repository, dispatcher)
        model.refresh()
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `cancel and denial consume consent so a late grant cannot copy data`() = runTest {
        model.begin()
        model.picked(null)
        assertFalse(model.state.value.busy)
        model.begin(target)
        model.cancel()
        assertFalse(model.confirm(hasPermission = true))
        model.begin(target)
        assertTrue(model.confirm(hasPermission = false))
        model.cancel("denied")
        model.permissionGranted()
        assertFalse(model.state.value.busy)
        assertTrue(repository.copies.isEmpty())
        assertEquals(0, repository.restores)
    }

    @Test
    fun `progress survives reattachment and repeated permission delivery starts only one copy`() = runTest {
        model.begin(target)
        assertTrue(model.confirm(hasPermission = false))
        assertTrue(repository.copies.isEmpty())
        model.permissionGranted()
        model.refresh()
        model.permissionGranted()
        model.begin(LocationChange.Original)
        assertEquals(LocationStep.Running("copying"), model.state.value.step)
        assertEquals(listOf(target.destination), repository.copies)
        repository.finished.complete(Unit)
        assertEquals(LocationStep.Completed(target), model.state.value.step)
    }

    @Test
    fun `private migration copies current data while emergency reset skips inaccessible storage`() = runTest {
        repository.finished.complete(Unit)
        model.begin(LocationChange.Private)
        assertFalse(model.confirm(hasPermission = true))
        assertEquals(listOf<String?>(null), repository.copies)
        assertEquals(0, repository.restores)

        repository.location = repository.location.copy(available = false)
        val recovery = DataLocationViewModel(repository, UnconfinedTestDispatcher(testScheduler))
        recovery.refresh()
        recovery.begin(LocationChange.Original)
        assertFalse(recovery.confirm(hasPermission = false))
        assertEquals(LocationStep.Completed(LocationChange.Original), recovery.state.value.step)
        assertEquals(1, repository.restores)
        assertEquals(1, repository.copies.size)
    }

    @Test
    fun `grant alone cannot report recovery until the shared directory is available`() = runTest {
        repository.location = repository.location.copy(available = false)
        model.refresh()
        model.begin(LocationChange.RestoreAccess)
        assertTrue(model.confirm(hasPermission = false))
        model.permissionGranted()
        assertTrue(model.state.value.step is LocationStep.Failed)
        assertFalse(model.state.value.busy)
        repository.location = repository.location.copy(available = true)
        model.begin(LocationChange.RestoreAccess)
        assertFalse(model.confirm(hasPermission = true))
        assertEquals(LocationStep.Completed(LocationChange.RestoreAccess), model.state.value.step)
        assertTrue(repository.copies.isEmpty())
    }

    @Test
    fun `undoing an emergency reset checks permission and never copies over the original`() = runTest {
        val change = LocationChange.Previous("/previous/data", shared = true)
        model.begin(change)
        assertTrue(model.confirm(hasPermission = false))
        assertEquals(null, repository.undone)
        model.permissionGranted()
        assertEquals(change.path, repository.undone)
        assertTrue(repository.copies.isEmpty())
        assertEquals(LocationStep.Completed(change), model.state.value.step)
    }

    @Test
    fun `copy failure keeps old path and permits retry`() = runTest {
        repository.finished.completeExceptionally(IllegalStateException("target exists"))
        model.begin(target)
        assertFalse(model.confirm(hasPermission = true))
        assertEquals(LocationStep.Failed("target exists"), model.state.value.step)
        assertEquals(repository.location, model.state.value.location)
        assertFalse(model.state.value.busy)
    }

    private class FakeArchive : DataArchiveRepository {
        var location = TavernDataLocation("/old/data", shared = true, original = false, available = true)
        val copies = mutableListOf<String?>()
        var restores = 0
        var undone: String? = null
        val finished = CompletableDeferred<Unit>()

        override fun dataLocation() = location
        override suspend fun migrateUserData(destination: String?, onProgress: (String) -> Unit) {
            copies += destination
            onProgress("copying")
            finished.await()
        }
        override suspend fun restoreOriginalData() {
            restores++
        }
        override suspend fun undoDataReset(expectedPath: String) {
            undone = expectedPath
        }
        override fun sharedDestination(uri: Uri): Nothing = error("unused")
        override fun inspectDataArchive(sourceUri: Uri): Nothing = error("unused")
        override fun importDataArchive(sourceUri: Uri): Nothing = error("unused")
        override fun exportDataArchive(targetUri: Uri, kind: TavernDataArchiveKind): Nothing = error("unused")
        override fun clearManagedBootstrapState(): Nothing = error("unused")
    }
}
