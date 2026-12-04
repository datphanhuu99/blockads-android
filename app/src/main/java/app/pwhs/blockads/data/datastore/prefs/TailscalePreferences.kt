package app.pwhs.blockads.data.datastore.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

class TailscalePreferences internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TailscaleStateEncryption,
) {
    constructor(dataStore: DataStore<Preferences>) : this(dataStore, TailscaleStateCipher())

    companion object {
        const val DEFAULT_CONTROL_URL = "https://controlplane.tailscale.com"

        val KEY_TAILSCALE_ENCRYPTED_STATE = stringPreferencesKey("tailscale_state_encrypted_v1")
        val KEY_TAILSCALE_ENABLED = booleanPreferencesKey("tailscale_enabled")
        val KEY_TAILSCALE_STATE_JSON = stringPreferencesKey("tailscale_state_json")
        val KEY_TAILSCALE_CONTROL_URL = stringPreferencesKey("tailscale_control_url")
        val KEY_TAILSCALE_AUTH_KEY = stringPreferencesKey("tailscale_auth_key")
        val KEY_TAILSCALE_EXIT_NODE_ID = longPreferencesKey("tailscale_exit_node_id")
        val KEY_TAILSCALE_AUTO_MAGIC_DNS = booleanPreferencesKey("tailscale_auto_magic_dns")

        fun reset(prefs: MutablePreferences) {
            prefs.remove(KEY_TAILSCALE_ENABLED)
            prefs.remove(KEY_TAILSCALE_STATE_JSON)
            prefs.remove(KEY_TAILSCALE_ENCRYPTED_STATE)
            prefs.remove(KEY_TAILSCALE_CONTROL_URL)
            prefs.remove(KEY_TAILSCALE_AUTH_KEY)
            prefs.remove(KEY_TAILSCALE_EXIT_NODE_ID)
            prefs.remove(KEY_TAILSCALE_AUTO_MAGIC_DNS)
        }
    }

    val enabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_TAILSCALE_ENABLED] ?: false
    }

    val stateJson: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_TAILSCALE_ENCRYPTED_STATE]?.let { runCatching { cipher.decrypt(it) }.getOrDefault("") } ?: ""
    }

    val controlUrl: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_TAILSCALE_CONTROL_URL] ?: DEFAULT_CONTROL_URL
    }

    val authKey: Flow<String> = dataStore.data.map { prefs ->
        ""
    }

    val exitNodeId: Flow<Long> = dataStore.data.map { prefs ->
        prefs[KEY_TAILSCALE_EXIT_NODE_ID] ?: 0L
    }

    val autoMagicDns: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_TAILSCALE_AUTO_MAGIC_DNS] ?: true
    }

    suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_TAILSCALE_ENABLED] = enabled
        }
    }

    suspend fun setStateJson(json: String) {
        dataStore.edit { prefs ->
            prefs.remove(KEY_TAILSCALE_STATE_JSON)
            prefs.remove(KEY_TAILSCALE_AUTH_KEY)
            if (json.isEmpty()) prefs.remove(KEY_TAILSCALE_ENCRYPTED_STATE)
            else prefs[KEY_TAILSCALE_ENCRYPTED_STATE] = cipher.encrypt(json)
        }
    }

    suspend fun persistRunningState(json: String) {
        dataStore.edit { prefs ->
            if (prefs[KEY_TAILSCALE_ENABLED] == true) {
                prefs[KEY_TAILSCALE_ENCRYPTED_STATE] = cipher.encrypt(json)
                prefs.remove(KEY_TAILSCALE_STATE_JSON)
                prefs.remove(KEY_TAILSCALE_AUTH_KEY)
            }
        }
    }

    suspend fun logout() {
        dataStore.edit { prefs ->
            prefs[KEY_TAILSCALE_ENABLED] = false
            prefs.remove(KEY_TAILSCALE_ENCRYPTED_STATE)
            prefs.remove(KEY_TAILSCALE_STATE_JSON)
            prefs.remove(KEY_TAILSCALE_AUTH_KEY)
            prefs.remove(KEY_TAILSCALE_EXIT_NODE_ID)
        }
    }

    suspend fun setControlUrl(url: String) {
        dataStore.edit { prefs ->
            prefs[KEY_TAILSCALE_CONTROL_URL] = url
        }
    }

    suspend fun setAuthKey(key: String) {
        dataStore.edit { prefs ->
            prefs.remove(KEY_TAILSCALE_AUTH_KEY)
        }
    }

    suspend fun setExitNodeId(id: Long) {
        dataStore.edit { prefs ->
            prefs[KEY_TAILSCALE_EXIT_NODE_ID] = id
        }
    }

    suspend fun setAutoMagicDns(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_TAILSCALE_AUTO_MAGIC_DNS] = enabled
        }
    }

    suspend fun isEnabledSnapshot(): Boolean = enabled.first()
    suspend fun getStateJsonSnapshot(): String {
        var state = ""
        dataStore.edit { prefs ->
            try {
                val encrypted = prefs[KEY_TAILSCALE_ENCRYPTED_STATE]
                // Handwritten identities cannot authenticate tsnet; discard them and require sign-in.
                state = encrypted?.let(cipher::decrypt).orEmpty()
            } catch (_: java.security.GeneralSecurityException) {
                prefs.remove(KEY_TAILSCALE_ENCRYPTED_STATE)
                state = ""
            } catch (_: java.security.ProviderException) {
                prefs.remove(KEY_TAILSCALE_ENCRYPTED_STATE)
                state = ""
            } catch (_: IllegalArgumentException) {
                prefs.remove(KEY_TAILSCALE_ENCRYPTED_STATE)
                state = ""
            }
            prefs.remove(KEY_TAILSCALE_STATE_JSON)
            prefs.remove(KEY_TAILSCALE_AUTH_KEY)
        }
        return state
    }
    suspend fun getControlUrlSnapshot(): String = controlUrl.first()
    suspend fun getAuthKeySnapshot(): String = authKey.first()
    suspend fun getExitNodeIdSnapshot(): Long = exitNodeId.first()
}
