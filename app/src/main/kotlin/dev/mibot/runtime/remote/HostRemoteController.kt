package dev.mibot.runtime.remote

import android.app.Application
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.lifecycle.viewModelScope
import dev.mibot.host.HostServer
import dev.mibot.host.HostStatus
import dev.mibot.host.PairingStore
import dev.mibot.host.PersistedToken
import dev.mibot.host.PairingRequestView
import dev.mibot.host.remoteconfig.RemoteConfigApi
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.esp.REMOTE_OWNER
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Owns the Mi9 host service, phone-approved pairing queue and persisted trusted-console list.
 *
 * The Mi9 app defaults to LAN discovery/video service on first install; the standalone viewer does
 * not listen. The operator can still disable the listener, and persisted choices win on restart.
 * Pairing tokens survive restarts, while the one-time approval request does not.
 *
 * Nothing here touches the robot directly — every command goes through [AppHostBridge].
 */
class HostRemoteController(private val model: RobotViewModel) {

    private val app: Application = model.getApplication<Application>()
    private val preferences = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registration: NsdManager.RegistrationListener? = null

    private val store = PairingStore(
        // Wall clock so a paired-console list stays meaningful across reboots. The driver seat uses
        // the monotonic app clock through the bridge, which is what timeouts must be measured with.
        now = System::currentTimeMillis,
        initialTokens = loadTokens(),
        onChange = ::persistTokens,
    )

    private var server: HostServer? = null
    private var nextHostStartAttemptAtMs = 0L
    /**
     * Settings surface served on the same listener as remote control (D-20261128-10). The App
     * constructs this controller before its settings bridge exists, so the API is attached later;
     * every (re)started listener receives the current value.
     */
    private var configApi: RemoteConfigApi? = null

    private val mutableEnabled = MutableStateFlow(preferences.getBoolean(KEY_ENABLED, !dev.mibot.runtime.BuildConfig.CONSOLE_ONLY))
    val enabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()

    private val mutableNotice = MutableStateFlow("")
    val notice: StateFlow<String> = mutableNotice.asStateFlow()

    private val mutablePairedLabels = MutableStateFlow(store.sessions().map { it.label })
    val pairedLabels: StateFlow<List<String>> = mutablePairedLabels.asStateFlow()
    private val mutablePendingRequests = MutableStateFlow(emptyList<PairingRequestView>())
    val pendingRequests: StateFlow<List<PairingRequestView>> = mutablePendingRequests.asStateFlow()

    /**
     * The revoke sequence, kept as its own object so it can be exercised without Android.
     *
     * The order is the point, and each step covers a different failure:
     * - the tokens go first, so nothing can pair back in;
     * - stopping the service is what actually closes the live sockets (see [revokeAllConsoles]);
     * - releasing the remote press is synchronous on purpose, because the socket teardown releases it
     *   only when a reader thread notices, and a press must not wait on thread timing.
     *
     * Declared before [init] so it is constructed even when the server starts from the persisted switch.
     */
    private val revocation = ConsoleRevocation(
        pairing = store,
        releaseRemotePress = { model.links.endHold("远程终端已移除", REMOTE_OWNER) },
        revokeCloudAccess = { model.cloudGateway.revokeAllViewerAccess() },
    )

    init {
        if (mutableEnabled.value) startServer()
        model.viewModelScope.launch {
            while (true) {
                refreshPairingRequests()
                if (mutableEnabled.value &&
                    (server?.isRunning() != true || server?.boundPort != dev.mibot.host.protocol.HostProtocol.DEFAULT_PORT) &&
                    android.os.SystemClock.elapsedRealtime() >= nextHostStartAttemptAtMs)
                    startServer()
                delay(1_000L)
            }
        }
    }

    /** The only way the service starts listening. */
    fun setEnabled(on: Boolean) {
        preferences.edit().putBoolean(KEY_ENABLED, on).apply()
        mutableEnabled.value = on
        if (on) {
            startServer()
        } else {
            stopServer()
            mutableNotice.value = "远程服务已关闭；所有终端断开，机载控制不受影响。"
        }
    }

    fun approvePairing(requestId: String): Boolean {
        if (!model.isForegroundForPairingApproval()) return false
        val ok = server?.decidePairing(requestId, true) == true
        refreshPairingRequests()
        return ok
    }

    fun denyPairing(requestId: String): Boolean {
        if (!model.isForegroundForPairingApproval()) return false
        val ok = server?.decidePairing(requestId, false) == true
        refreshPairingRequests()
        return ok
    }

    private fun refreshPairingRequests() { mutablePendingRequests.value = server?.pendingPairingRequests().orEmpty() }

    /**
     * Drops every console and stops the service. The operator uses this after handing the robot to
     * someone else, so the end state is "nothing is reachable" rather than "the list is empty".
     *
     * Removing the tokens alone is not enough. An open WebSocket keeps the session it authenticated
     * with for the life of the socket — the upgrade is authorized once — so a console that was just
     * removed could keep renewing a press until it chose to disconnect. The identity would be invalid
     * while the motion kept going. Closing the server is what tears those sockets down; restarting it
     * in place would instead race the port, and a failed rebind would silently leave the service off
     * with a "removed" message. The operator re-enables it and issues a new pairing code.
     */
    fun revokeAllConsoles() {
        val count = revocation.revokeAll(stopService = { setEnabled(false) })
        mutableNotice.value =
            "已移除 $count 个已配对终端、撤销全部云端控制并停止远程服务（断开全部连接，未恢复任何运动）。重新启用需要新的配对码。"
    }

    /**
     * Live view for the on-device LAN panel. Null while the LAN listener is stopped.
     *
     * The same [server] field may hold a loopback-only HostServer started for cloud dispatch.
     * Reporting that ephemeral port as the LAN service made the panel show a listener the operator
     * never enabled and a port that mDNS did not advertise.
     */
    fun status(): HostStatus? = server
        ?.takeIf { HostListenerPresence.isLanService(it.isRunning(), it.boundPort) }
        ?.status()

    /** Attaches the settings bridge; safe before or after the listener starts. */
    fun attachConfigApi(api: RemoteConfigApi) {
        configApi = api
        server?.attachConfigApi(api)
    }

    /**
     * Opens a config-page session on the service's current port. Null when the remote service is
     * not listening: the merged design has one listener, and the page never starts one of its own.
     */
    fun openConfigPage(): Int? {
        val current = server ?: return null
        // Cloud control may hold a loopback-only listener; the page must use the LAN listener.
        if (!current.isRunning() || current.boundPort != dev.mibot.host.protocol.HostProtocol.DEFAULT_PORT) return null
        current.openConfigPage() ?: return null
        return current.boundPort
    }

    fun closeConfigPage() { server?.closeConfigPage() }

    fun refreshConfigToken(): String? = server?.refreshConfigToken()

    fun configPageRunning(): Boolean = server?.configPageRunning() == true

    fun configPort(): Int? = server?.configPort()

    fun configToken(): String? = server?.configToken()

    fun configUrlFor(host: String): String? = server?.configUrlFor(host)

    internal fun cloudDispatch(token: String, label: String, rawBody: String, respond: (String) -> Unit): Boolean {
        ensureCloudRuntime()
        return server?.dispatchAuthenticatedRemote(token, label, rawBody, respond) == true
    }

    internal fun cloudTelemetry(): String? {
        ensureCloudRuntime()
        return server?.remoteTelemetrySnapshot()
    }

    /** Cloud control uses the same HostServer arbiter on loopback without opening a LAN listener. */
    private fun ensureCloudRuntime() {
        if (server?.isRunning() == true) return
        val started = HostServer(AppHostBridge(model), store, port = 0, bindAddress = "127.0.0.1", configApi = configApi)
        runCatching { started.start() }.onSuccess { server = started }.onFailure { runCatching { started.close() } }
    }

    /**
     * The same view as a flow, for the panel to collect.
     *
     * [status] is a snapshot: `pairingOpen` expires on the clock and `connections`/`driverHeld` change
     * with each console, so reading it once and caching it shows an expired pairing code as live. The
     * value is re-read on every poll and re-emitted only when the field a person can see changed.
     */
    internal fun statusTicker(intervalMs: Long = STATUS_POLL_MS): Flow<HostStatus?> = flow {
        var last: HostStatus? = null
        var emitted = false
        while (true) {
            val current = status()
            refreshPairingRequests()
            if (!emitted || current != last) {
                last = current
                emitted = true
                emit(current)
            }
            delay(intervalMs)
        }
    }

    fun close() = stopServer()

    private fun startServer() {
        if (server?.isRunning() == true && server?.boundPort == dev.mibot.host.protocol.HostProtocol.DEFAULT_PORT) return
        // Cloud-only loopback may have been started first. Replace it with the regular listener.
        if (server != null) stopServer()
        nextHostStartAttemptAtMs = android.os.SystemClock.elapsedRealtime() + 10_000L
        val started = HostServer(AppHostBridge(model), store, configApi = configApi)
        runCatching { started.start() }.onSuccess {
            server = started
            nextHostStartAttemptAtMs = 0L
            publishService(started.boundPort)
            mutableNotice.value = "远程服务已启用，监听端口 ${started.boundPort}。"
        }.onFailure {
            // Preserve the user's enabled choice; retry at bounded intervals after a bind failure.
            runCatching { started.close() }
            server = null
            mutableNotice.value = "远程服务启动失败：${it.message ?: it.javaClass.simpleName}；10秒后自动重试。"
        }
    }

    private fun stopServer() {
        registration?.let { listener -> runCatching { nsd.unregisterService(listener) } }
        registration = null
        server?.close()
        server = null
        mutablePendingRequests.value = emptyList()
    }

    private fun refreshPairedLabels() {
        mutablePairedLabels.value = store.sessions().map { it.label }
    }

    private fun loadTokens(): List<PersistedToken> = runCatching {
        val raw = preferences.getString(KEY_TOKENS_ENCRYPTED, null)?.let(::decrypt)
            ?: preferences.getString(KEY_TOKENS, null)?.also { legacy ->
                // One-way migration: persist encrypted bytes before removing the legacy value.
                encrypt(legacy)?.let { preferences.edit().putString(KEY_TOKENS_ENCRYPTED, it).remove(KEY_TOKENS).apply() }
            } ?: return emptyList()
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            val entry = array.optJSONObject(index) ?: return@mapNotNull null
            val token = entry.optString("token").takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return@mapNotNull null
            PersistedToken(
                token = token,
                label = entry.optString("label").ifBlank { "未命名终端" },
                pairedAtMs = entry.optLong("pairedAtMs"),
                lastSeenAtMs = entry.optLong("lastSeenAtMs"),
                cameraToken = entry.optString("cameraToken").takeIf { it.isNotBlank() },
            )
        }
    }.getOrDefault(emptyList())

    private fun persistTokens(tokens: List<PersistedToken>) {
        val array = JSONArray()
        tokens.forEach { token ->
            array.put(JSONObject()
                .put("token", token.token)
                .put("label", token.label)
                .put("pairedAtMs", token.pairedAtMs)
                .put("lastSeenAtMs", token.lastSeenAtMs)
                .put("cameraToken", token.cameraToken ?: ""))
        }
        val encrypted = encrypt(array.toString())
        if (encrypted == null) { mutableNotice.value = "安全存储不可用：已配对终端变更未能保存。"; return }
        preferences.edit().putString(KEY_TOKENS_ENCRYPTED, encrypted).remove(KEY_TOKENS).apply()
        refreshPairedLabels()
    }

    private fun publishService(port: Int) {
        val instanceId = preferences.getString(KEY_INSTANCE_ID, null) ?: java.util.UUID.randomUUID().toString().replace("-", "").also {
            preferences.edit().putString(KEY_INSTANCE_ID, it).apply()
        }
        val info = NsdServiceInfo().apply {
            serviceName = SERVICE_NAME; serviceType = SERVICE_TYPE; setPort(port)
            setAttribute("v", "2"); setAttribute("id", instanceId); setAttribute("name", "MiBot9")
            setAttribute("pair", "approval"); setAttribute("camera", "v1")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) { registration = this }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { mutableNotice.value = "局域网发现广播失败（$errorCode）；服务仍监听 $port。" }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) { }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { }
        }
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { mutableNotice.value = "局域网发现广播失败；服务仍监听 $port。" }
    }

    private fun encrypt(value: String): String? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        android.util.Base64.encodeToString(cipher.iv + encrypted, android.util.Base64.NO_WRAP)
    }.getOrNull()

    private fun decrypt(value: String): String? = runCatching {
        val raw = android.util.Base64.decode(value, android.util.Base64.NO_WRAP)
        require(raw.size > GCM_IV_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, raw, 0, GCM_IV_BYTES))
        String(cipher.doFinal(raw, GCM_IV_BYTES, raw.size - GCM_IV_BYTES), StandardCharsets.UTF_8)
    }.getOrNull()

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    private companion object {
        /** Fast enough that an expired pairing code stops rendering as live, slow enough to be free. */
        const val STATUS_POLL_MS = 500L
        const val PREFERENCES = "mibot-host"
        const val KEY_ENABLED = "enabled"
        const val KEY_TOKENS = "tokens" // legacy plaintext key, removed after successful migration
        const val KEY_TOKENS_ENCRYPTED = "tokens_encrypted"
        const val KEY_ALIAS = "mibot-host-pairing-v2"
        const val GCM_IV_BYTES = 12
        const val SERVICE_NAME = "MiBot9"
        const val SERVICE_TYPE = "_mibot-host._tcp."
        const val KEY_INSTANCE_ID = "instance_id"
    }
}

/** B5-20: the status surface reports only the advertised LAN listener, never a cloud loopback. */
internal object HostListenerPresence {
    fun isLanService(
        running: Boolean,
        boundPort: Int,
        lanPort: Int = dev.mibot.host.protocol.HostProtocol.DEFAULT_PORT,
    ): Boolean = running && boundPort == lanPort
}

/**
 * What "remove every paired console" means, in the order the steps have to happen.
 *
 * Extracted from [HostRemoteController] only so the sequence can be tested on the JVM: the controller
 * itself needs `Application` and `SharedPreferences`, which a unit test cannot construct. Nothing here
 * touches Android, and the controller supplies the two things it cannot own — how to stop the service,
 * and how to release a remote press.
 *
 * The steps are ordered, and each covers a failure the others do not:
 *
 * 1. **Tokens go first**, so no console can pair back in while the teardown is running.
 * 2. **The service is stopped**, because deleting a token does not reach a socket that is already
 *    open: the WebSocket upgrade authorizes its bearer token once and never again, so a removed
 *    console could otherwise keep renewing a press until it chose to disconnect. Stopping the server
 *    is what closes those sockets, and it also releases the press through the driver arbiter.
 * 3. **The remote press is released synchronously**, because step 2 releases it only once a reader
 *    thread notices its socket is gone. A press must not depend on that timing. The release is
 *    owner-scoped, so an operator pressing locally is never affected.
 */
internal class ConsoleRevocation(
    private val pairing: PairingStore,
    private val releaseRemotePress: () -> Unit,
    /** Drops cloud-viewer approvals/gateway access; older viewers must be paired again. */
    private val revokeCloudAccess: () -> Unit = {},
) {
    /** Removes every console and returns how many were removed, so the caller can report it. */
    fun revokeAll(stopService: () -> Unit): Int {
        val count = pairing.tokenCount()
        pairing.sessions().forEach { pairing.revoke(it.token) }
        stopService()
        revokeCloudAccess()
        releaseRemotePress()
        return count
    }
}
