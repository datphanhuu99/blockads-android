package app.pwhs.blockads.data.datastore.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdBlockingPreferencesTest {
    private class MemoryStore : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    @Test fun enabledByDefaultAndDisabledValueSurvivesRecreation() = runBlocking {
        val store = MemoryStore()
        val prefs = VpnSecurityPreferences(store)
        assertTrue(prefs.adBlockingEnabled.first())
        prefs.setAdBlockingEnabled(false)
        assertFalse(VpnSecurityPreferences(store).adBlockingEnabled.first())
        prefs.reset()
        assertTrue(prefs.adBlockingEnabled.first())
    }
}
