package app.pwhs.blockads.data.datastore.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import java.security.GeneralSecurityException

class TailscalePreferencesTest {
    private class MemoryStore : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        private val lock = Mutex()
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            lock.withLock { transform(data.value).also { data.value = it } }
    }

    private val encryption = object : TailscaleStateEncryption {
        override fun encrypt(value: String) = "encrypted:$value"
        override fun decrypt(value: String): String {
            if (!value.startsWith("encrypted:")) throw GeneralSecurityException("Lost key")
            return value.removePrefix("encrypted:")
        }
    }

    @Test fun discardsIncompatibleLegacyIdentityAndEmbeddedAuthKey() = runBlocking {
        val store = MemoryStore()
        store.edit {
            it[TailscalePreferences.KEY_TAILSCALE_STATE_JSON] = """{"node_key":"legacy", "auth_key":"secret"}"""
            it[TailscalePreferences.KEY_TAILSCALE_AUTH_KEY] = "secret"
        }
        val prefs = TailscalePreferences(store, encryption)
        assertEquals("", prefs.getStateJsonSnapshot())
        val persisted = store.data.first()
        assertNull(persisted[TailscalePreferences.KEY_TAILSCALE_STATE_JSON])
        assertNull(persisted[TailscalePreferences.KEY_TAILSCALE_AUTH_KEY])
        assertNull(persisted[TailscalePreferences.KEY_TAILSCALE_ENCRYPTED_STATE])
    }

    @Test fun lostKeystoreIdentityRequiresAuthenticationWithoutCrashing() = runBlocking {
        val store = MemoryStore()
        store.edit { it[TailscalePreferences.KEY_TAILSCALE_ENCRYPTED_STATE] = "unreadable" }
        assertEquals("", TailscalePreferences(store, encryption).getStateJsonSnapshot())
        assertNull(store.data.first()[TailscalePreferences.KEY_TAILSCALE_ENCRYPTED_STATE])
    }

    @Test fun logoutPreventsLatePollingFromRestoringIdentity() = runBlocking {
        val store = MemoryStore()
        val prefs = TailscalePreferences(store, encryption)
        prefs.setEnabled(true)
        prefs.persistRunningState("old identity")
        prefs.logout()
        prefs.persistRunningState("late identity")
        assertFalse(prefs.isEnabledSnapshot())
        assertEquals("", prefs.getStateJsonSnapshot())
        assertNull(store.data.first()[TailscalePreferences.KEY_TAILSCALE_ENCRYPTED_STATE])
    }
}
