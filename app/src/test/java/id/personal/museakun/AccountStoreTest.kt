package id.personal.museakun

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AccountStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun addRenameAndRememberUrlSurviveReload() {
        val dir = folder.newFolder("data")
        val store = AccountStore(dir)
        val first = store.add("Akun 1")
        val second = store.add("Akun 2")
        store.rename(first.id, "Utama")
        store.rememberUrl(second.id, "https://muse.ai/chat/abc")
        store.activate(first.id)
        store.awaitWrites()

        val reloaded = AccountStore(dir)
        assertEquals(2, reloaded.accounts().size)
        assertEquals("Utama", reloaded.find(first.id)?.name)
        assertEquals("https://muse.ai/chat/abc", reloaded.find(second.id)?.url)
        assertEquals(first.id, reloaded.active()?.id)
        assertEquals("muse_" + first.id, first.profileName())
    }

    @Test
    fun removeQueuesProfileDeletionAndPicksNeighbour() {
        val dir = folder.newFolder("data")
        val store = AccountStore(dir)
        val first = store.add("Akun 1")
        val second = store.add("Akun 2")
        store.activate(second.id)
        store.remove(second.id)

        assertNull(store.find(second.id))
        assertEquals(first.id, store.active()?.id)
        assertTrue(store.pendingDeletes().contains(second.profileName()))

        store.deletionComplete(second.profileName())
        assertTrue(store.pendingDeletes().isEmpty())
    }

    @Test
    fun corruptMainFileFallsBackToBackup() {
        val dir = folder.newFolder("data")
        val store = AccountStore(dir)
        val account = store.add("Akun 1")
        store.awaitWrites()
        store.rename(account.id, "Cadangan")
        store.awaitWrites()

        File(dir, "accounts.dat").writeBytes(byteArrayOf(1, 2, 3))
        val recovered = AccountStore(dir)
        assertTrue(recovered.recoveredBackup())
        assertNotNull(recovered.find(account.id))
    }

    @Test
    fun nextNameSkipsUsedNames() {
        val dir = folder.newFolder("data")
        val store = AccountStore(dir)
        store.add("Akun 1")
        store.add("Akun 3")
        assertEquals("Akun 2", store.nextName())
    }
}
