package app.pwhs.blockads.ui.tailscale

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pwhs.blockads.data.datastore.AppPreferences
import app.pwhs.blockads.service.AdBlockVpnService
import app.pwhs.blockads.service.ServiceController
import app.pwhs.blockads.service.vpn.TailscaleRoutingPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

class TailscaleViewModel(
    application: Application
) : AndroidViewModel(application), KoinComponent {

    private val appPrefs: AppPreferences by inject()

    private val _uiState = MutableStateFlow(TailscaleUiState())
    val uiState: StateFlow<TailscaleUiState> = _uiState.asStateFlow()

    private val _uiEffect = MutableSharedFlow<TailscaleUiEffect>()
    val uiEffect: SharedFlow<TailscaleUiEffect> = _uiEffect.asSharedFlow()

    private var authJob: Job? = null
    private var pendingAuthKey: String? = null
    private var openedAuthUrl = ""
    private val authUrlLock = Mutex()
    private var pendingEnable = false
    private var pollJob: Job? = null
    init {
        viewModelScope.launch {
            val enabled = appPrefs.tailscale.isEnabledSnapshot()
            val controlUrl = appPrefs.tailscale.getControlUrlSnapshot()
            _uiState.update { it.copy(
                isEnabled = enabled,
                controlUrl = controlUrl,
                connectionState = if (enabled) "CONNECTING" else "DISCONNECTED"
            ) }
            startStatusPolling()
        }
    }

    fun processIntent(intent: TailscaleUiIntent) {
        when (intent) {
            is TailscaleUiIntent.ToggleEnabled -> toggleTailscale(intent.enabled)
            is TailscaleUiIntent.SignInWithBrowser -> signInWithBrowser()
            is TailscaleUiIntent.SignInWithAuthKey -> signInWithAuthKey(intent.key)
            is TailscaleUiIntent.SetControlUrl -> setControlUrl(intent.url)
            is TailscaleUiIntent.SelectExitNode -> selectExitNode(intent.nodeId)
            is TailscaleUiIntent.RefreshStatus -> viewModelScope.launch { pollStatusOnce() }
            is TailscaleUiIntent.Logout -> logout()
            is TailscaleUiIntent.VpnPermissionResult -> {
                val key = pendingAuthKey
                val enable = pendingEnable
                pendingAuthKey = null
                pendingEnable = false
                if (intent.granted && enable) {
                    toggleTailscale(true)
                } else if (intent.granted && key != null) authenticate(key)
                else _uiState.update { it.copy(isLoading = false, errorMessage = "VPN permission is required.") }
            }
        }
    }

    private fun toggleTailscale(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (enabled) {
                if (!checkRoutingCompatibility()) return@launch
                val permissionIntent = android.net.VpnService.prepare(getApplication())
                if (permissionIntent != null) {
                    pendingEnable = true
                    _uiEffect.emit(TailscaleUiEffect.RequestVpnPermission(permissionIntent))
                    return@launch
                }
            }
            appPrefs.tailscale.setEnabled(enabled)
            _uiState.update { it.copy(isEnabled = enabled, connectionState = if (enabled) "CONNECTING" else "DISCONNECTED") }
            syncFeatures()
            startStatusPolling()
        }
    }

    private fun syncFeatures() {
        val context = getApplication<Application>()
        val intent = android.content.Intent(context, AdBlockVpnService::class.java).apply {
            action = AdBlockVpnService.ACTION_SYNC_FEATURES
        }
        androidx.core.content.ContextCompat.startForegroundService(context, intent)
    }

    private suspend fun checkRoutingCompatibility(): Boolean {
        val supported = TailscaleRoutingPolicy.supports(
            appPrefs.getRoutingModeSnapshot(), appPrefs.getActiveProxyTypeSnapshot()
        )
        if (!supported) {
            _uiState.update { it.copy(isLoading = false, connectionState = "ERROR",
                errorMessage = TailscaleRoutingPolicy.INCOMPATIBLE_MESSAGE) }
            _uiEffect.emit(TailscaleUiEffect.ShowSnackbar(TailscaleRoutingPolicy.INCOMPATIBLE_MESSAGE))
        }
        return supported
    }

    private fun signInWithBrowser() = authenticate("")

    private fun signInWithAuthKey(key: String) = authenticate(key)

    private fun authenticate(key: String) {
        authJob?.cancel()
        authJob = viewModelScope.launch(Dispatchers.IO) {
            if (!checkRoutingCompatibility()) return@launch
            val permissionIntent = android.net.VpnService.prepare(getApplication())
            if (permissionIntent != null) {
                pendingAuthKey = key
                _uiEffect.emit(TailscaleUiEffect.RequestVpnPermission(permissionIntent))
                return@launch
            }
            _uiState.update { it.copy(isLoading = true, errorMessage = "", authKey = "") }
            try {
                appPrefs.tailscale.setEnabled(true)
                syncFeatures()
                val adapter = kotlinx.coroutines.withTimeout(30_000) {
                    var active = AdBlockVpnService.activeTunnelAdapter
                    while (active == null || !active.isTailscaleActive() || !active.isEngineRunning()) {
                        delay(100)
                        active = AdBlockVpnService.activeTunnelAdapter
                    }
                    active
                }
                adapter.configureTailscale(
                    appPrefs.tailscale.getStateJsonSnapshot(),
                    appPrefs.tailscale.getControlUrlSnapshot(),
                    key
                )
                val authUrl = adapter.startTailscaleAuth("blockads-android")
                _uiState.update { it.copy(isEnabled = true, isLoading = false, authUrl = authUrl,
                    connectionState = if (authUrl.isNotEmpty()) "NEEDS_AUTH" else "CONNECTING") }
                openAuthUrlOnce(authUrl)
                startStatusPolling()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update { it.copy(isLoading = false, errorMessage = "Unable to authenticate. Start the VPN and try again.") }
            }
        }
    }

    private fun setControlUrl(url: String) {
        viewModelScope.launch {
            appPrefs.tailscale.setControlUrl(url)
            _uiState.update { it.copy(controlUrl = url) }
        }
    }

    private fun selectExitNode(nodeId: Long) {
        viewModelScope.launch {
            if (nodeId != 0L) {
                _uiEffect.emit(TailscaleUiEffect.ShowSnackbar("Exit nodes are not supported by this connection."))
            }
            appPrefs.tailscale.setExitNodeId(0L)
            _uiState.update { it.copy(activeExitNodeId = 0L) }
        }
    }

    private fun logout() {
        viewModelScope.launch {
            authJob?.cancelAndJoin()
            pendingAuthKey = null
            pendingEnable = false
            openedAuthUrl = ""
            pollJob?.cancel()
            appPrefs.tailscale.logout()
            AdBlockVpnService.activeTunnelAdapter?.stopTailscale()
            syncFeatures()

            _uiState.update {
                TailscaleUiState(
                    isEnabled = false,
                    isLoggedIn = false,
                    connectionState = "DISCONNECTED"
                )
            }
        }
    }

    private suspend fun openAuthUrlOnce(url: String) {
        authUrlLock.withLock {
            if (url.isNotEmpty() && url != openedAuthUrl) {
                openedAuthUrl = url
                _uiEffect.emit(TailscaleUiEffect.OpenBrowser(url))
            }
        }
    }

    private fun startStatusPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                pollStatusOnce()
                delay(3000)
            }
        }
    }

    private suspend fun pollStatusOnce() = withContext(Dispatchers.IO) {
        try {
            val enabled = appPrefs.tailscale.isEnabledSnapshot()
            _uiState.update { it.copy(isEnabled = enabled) }
            val statusJson = AdBlockVpnService.activeTunnelAdapter?.getTailscaleStatus() ?: "{\"state\":\"DISCONNECTED\"}"

            if (statusJson.isNotEmpty() && statusJson != "{}") {
                parseAndApplyStatus(statusJson)
            }
        } catch (e: Exception) {
            Timber.w("Unable to read Tailscale status")
        }
    }

    private suspend fun parseAndApplyStatus(json: String) {
        try {
            val obj = JSONObject(json)
            val state = obj.optString("state", "DISCONNECTED")
            val authUrl = obj.optString("auth_url", "")
            val errorMessage = obj.optString("error", "")
            if (state == "NEEDS_AUTH" || state == "AUTHENTICATING") openAuthUrlOnce(authUrl)
            val ipsList = mutableListOf<String>()
            val ipsArr = obj.optJSONArray("tailscale_ips")
            if (ipsArr != null) {
                for (i in 0 until ipsArr.length()) {
                    ipsList.add(ipsArr.getString(i))
                }
            }
            val dnsName = obj.optString("magic_dns_name", "")

            val peersList = mutableListOf<TailscalePeer>()
            val peersArr = obj.optJSONArray("peers")
            if (peersArr != null) {
                for (i in 0 until peersArr.length()) {
                    val p = peersArr.getJSONObject(i)
                    val pIps = mutableListOf<String>()
                    val pIpsArr = p.optJSONArray("ips")
                    if (pIpsArr != null) {
                        for (j in 0 until pIpsArr.length()) {
                            pIps.add(pIpsArr.getString(j))
                        }
                    }
                    peersList.add(
                        TailscalePeer(
                            id = p.optLong("id"),
                            name = p.optString("name"),
                            ips = pIps,
                            os = p.optString("os"),
                            online = p.optBoolean("online"),
                            isExitNode = p.optBoolean("is_exit_node")
                        )
                    )
                }
            }

            val exitList = mutableListOf<TailscaleExitNodeItem>()
            val exitsArr = obj.optJSONArray("exit_nodes")
            if (exitsArr != null) {
                for (i in 0 until exitsArr.length()) {
                    val ex = exitsArr.getJSONObject(i)
                    exitList.add(
                        TailscaleExitNodeItem(
                            id = ex.optLong("id"),
                            name = ex.optString("name"),
                            ip = ex.optString("ip")
                        )
                    )
                }
            }

            val isNowConnected = state == "CONNECTED"
            _uiState.update {
                it.copy(
                    connectionState = state,
                    authUrl = authUrl,
                    errorMessage = errorMessage,
                    isLoggedIn = if (state == "NEEDS_AUTH") false else it.isLoggedIn || isNowConnected,
                    selfIp = ipsList.firstOrNull().orEmpty(),
                    magicDnsName = dnsName,
                    // Go builds these from a map (random order each poll); sort so the list stays put.
                    peers = peersList.sortedWith(compareBy({ it.name.lowercase() }, { it.id })),
                    exitNodes = exitList.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
                )
            }

        } catch (_: Exception) {
        }
    }

}
