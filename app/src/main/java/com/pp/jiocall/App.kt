package com.pp.jiocall

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.UserManager
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.AppSettings
import com.pp.jiocall.data.CallLogEntry
import com.pp.jiocall.data.ContactItem
import com.pp.jiocall.data.DeviceContacts
import com.pp.jiocall.data.JioMode
import com.pp.jiocall.data.Provisioning
import com.pp.jiocall.data.Store
import com.pp.jiocall.jio.JioClient
import com.pp.jiocall.jio.JioException
import com.pp.jiocall.jio.JioRouter
import com.pp.jiocall.sip.CallService
import com.pp.jiocall.sip.RegState
import com.pp.jiocall.sip.SipEngine
import com.pp.jiocall.update.UpdateChecker
import com.pp.jiocall.update.UpdateNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

class App : Application() {
    lateinit var store: Store
        private set
    lateinit var engine: SipEngine
        private set
    lateinit var jio: JioClient
        private set

    lateinit var accountsFlow: MutableStateFlow<List<Account>>
        private set
    lateinit var settingsFlow: MutableStateFlow<AppSettings>
        private set
    lateinit var callsFlow: MutableStateFlow<List<CallLogEntry>>
        private set
    lateinit var contactsFlow: MutableStateFlow<List<ContactItem>>
        private set

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val engineLock = Any()
    private val callsMutex = Mutex()
    @Volatile private var storeLoaded = false
    private var refreshJob: Job? = null
    private var serviceJob: Job? = null
    private var networkRecoveryJob: Job? = null
    private var contactsImportJob: Job? = null
    @Volatile private var networkWatcherRegistered = false
    @Volatile private var lastUsableIpSignature = ""
    @Volatile private var contactsObserverRegistered = false
    @Volatile private var contactsSyncedInSession = false
    private var lastStatusText: String? = null
    private var engineStarted = false
    @Volatile private var pausedForTest = false
    @Volatile var isUiForeground: Boolean = false
        private set
    private val cooldownUntil = ConcurrentHashMap<Long, Long>()
    private val refused4xxUntil = ConcurrentHashMap<Long, Long>()
    private val lastRenewSuccessAt = ConcurrentHashMap<Long, Long>()
    private val lastPermanentRenewAt = ConcurrentHashMap<Long, Long>()
    private val renewMutex = Mutex()
    private val updateCheckMutex = Mutex()

    val deviceName: String by lazy { JioClient.defaultDeviceName() }

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        engine = SipEngine(this, store)
        jio = JioClient(this)
        engine.onCredentialRefresh = { accountId, force ->
            refreshStaleCredentials(
                clearNetworkBackoff = true,
                targetAccountId = accountId,
                force = force,
                fromRegFailure = true,
            )
        }
        engine.contactsProvider = { contactsFlow.value }
        engine.onCallLogged = { entry ->
            refreshCalls()
            if (entry.missed && entry.unread) {
                CallService.notifyMissed(this, entry)
            }
        }
        accountsFlow = MutableStateFlow(emptyList())
        settingsFlow = MutableStateFlow(AppSettings())
        callsFlow = MutableStateFlow(emptyList())
        contactsFlow = MutableStateFlow(emptyList())

        reloadFromStoreIfNeeded()
        if (storeLoaded) {
            val settings = settingsFlow.value
            val accounts = accountsFlow.value
            if (settings.bootStart && settings.backgroundService && accounts.any { it.enabled }) {
                Log.i("JioCallApp", "Auto-starting background engine on application launch")
                startBackgroundEngine(ensureService = true)
            }
        }
    }

    fun reloadFromStoreIfNeeded() {
        val unlocked = runCatching { getSystemService(UserManager::class.java)?.isUserUnlocked != false }.getOrDefault(true)
        if (!unlocked) return
        synchronized(engineLock) {
            if (storeLoaded) return
            runCatching {
                accountsFlow.value = store.loadAccounts()
                settingsFlow.value = store.loadSettings()
                callsFlow.value = store.loadCalls()
                contactsFlow.value = store.loadContacts()
                storeLoaded = true
                // Re-post the missed call alert if unread missed calls exist, or remove a stale one.
                CallService.refreshMissedNotification(this)
            }.onFailure { err ->
                Log.w("JioCallApp", "Deferred store load until user unlock: ${err.message}")
            }
        }
    }

    fun startBackgroundEngine(ensureService: Boolean = true) {
        if (pausedForTest) return
        reloadFromStoreIfNeeded()
        val shouldStartService = synchronized(engineLock) {
            if (pausedForTest) return
            if (!engineStarted) {
                engineStarted = true
                if (engine.call.value == null) {
                    engine.apply(accountsFlow.value, settingsFlow.value)
                }
            }
            ensureService && settingsFlow.value.backgroundService && accountsFlow.value.any { it.enabled }
        }
        if (shouldStartService) {
            CallService.start(this)
        }
        startServiceWatcher()
        startNetworkWatcher()
        startRouterRefresh()
    }

    internal fun pauseBackgroundEngineForTest() {
        pausedForTest = true
        synchronized(engineLock) {
            engineStarted = false
            refreshJob?.cancel()
            refreshJob = null
            serviceJob?.cancel()
            serviceJob = null
            networkRecoveryJob?.cancel()
            networkRecoveryJob = null
            lastStatusText = null
            engine.stopAll(unregister = false)
        }
        CallService.stop(this)
    }

    fun saveAccount(account: Account) {
        val updated = synchronized(engineLock) {
            val current = accountsFlow.value
            val existing = current.firstOrNull { it.id == account.id }
            val merged = if (existing?.provisioning != null && account.provisioning != null) {
                account.copy(
                    provisioning = account.provisioning.copy(
                        expiresAt = account.provisioning.expiresAt ?: existing.provisioning.expiresAt,
                    ),
                )
            } else {
                account
            }
            store.upsert(current, merged).also { next ->
                accountsFlow.value = next
                store.saveAccounts(next)
                engineStarted = true
                engine.apply(next, settingsFlow.value)
            }
        }
        Log.d("JioCallApp", "Saved account list (${updated.size} total)")
    }

    fun deleteAccount(id: Long) {
        synchronized(engineLock) {
            val updated = accountsFlow.value.filterNot { it.id == id }
            accountsFlow.value = updated
            store.saveAccounts(updated)
            engineStarted = true
            engine.apply(updated, settingsFlow.value)
        }
    }

    fun updateSettings(newSettings: AppSettings) {
        synchronized(engineLock) {
            settingsFlow.value = newSettings
            store.saveSettings(newSettings)
            engineStarted = true
            engine.apply(accountsFlow.value, newSettings)
        }
    }

    fun refreshCalls() {
        scope.launch {
            callsMutex.withLock {
                val loaded = store.loadCalls()
                if (loaded != callsFlow.value) {
                    callsFlow.value = loaded
                }
            }
        }
    }

    fun clearCalls() {
        CallService.clearMissedNotification(this)
        scope.launch {
            callsMutex.withLock {
                store.clearCalls()
                callsFlow.value = emptyList()
            }
        }
    }

    fun deleteCall(id: String) {
        scope.launch {
            callsMutex.withLock {
                callsFlow.value = store.deleteCall(id)
                CallService.refreshMissedNotification(this@App)
            }
        }
    }

    /** Clears the missed-call badge and notification after Recents is opened or the user acts on it. */
    fun markMissedCallsSeen(sync: Boolean = false, onFinished: (() -> Unit)? = null) {
        CallService.clearMissedNotification(this)
        scope.launch {
            try {
                callsMutex.withLock {
                    callsFlow.value = store.markMissedSeen(sync = sync)
                    CallService.refreshMissedNotification(this@App)
                }
            } finally {
                onFinished?.invoke()
            }
        }
    }

    fun importContactsIfNeeded() {
        ensureContactsObserver()
        if (contactsSyncedInSession && contactsFlow.value.isNotEmpty()) return
        importContacts()
    }

    fun importContacts(onComplete: ((Int) -> Unit)? = null) {
        ensureContactsObserver()
        contactsImportJob?.cancel()
        contactsImportJob = scope.launch {
            val list = DeviceContacts.readDeviceContacts(this@App)
            contactsSyncedInSession = true
            if (list != contactsFlow.value) {
                store.saveContacts(list)
                contactsFlow.value = list
            }
            withContext(Dispatchers.Main) {
                onComplete?.invoke(list.size)
            }
        }
    }

    private fun ensureContactsObserver() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return
        synchronized(engineLock) {
            if (contactsObserverRegistered) return
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    contactsImportJob?.cancel()
                    contactsImportJob = scope.launch {
                        delay(250)
                        val list = DeviceContacts.readDeviceContacts(this@App)
                        store.saveContacts(list)
                        contactsFlow.value = list
                    }
                }
            }
            val registered = runCatching {
                contentResolver.registerContentObserver(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    true,
                    observer,
                )
            }.isSuccess
            if (registered) contactsObserverRegistered = true
        }
    }

    private fun startServiceWatcher() {
        if (serviceJob?.isActive == true) return
        serviceJob = scope.launch {
            combine(accountsFlow, engine.statuses, engine.call, settingsFlow) { accounts, statuses, call, settings ->
                Triple(accounts, statuses, call to settings)
            }.collect { (accounts, statuses, rest) ->
                val (call, settings) = rest
                // CallService itself observes engine.call + engine.speaker during active/ringing calls.
                if (call != null && !call.finished) return@collect
                val enabled = accounts.any { it.enabled }
                if (enabled && settings.backgroundService) {
                    val registered = statuses.values.count { it.state == RegState.REGISTERED }
                    val text = if (registered > 0) "Registered — $registered account(s)" else "Connecting…"
                    if (text != lastStatusText) {
                        lastStatusText = text
                        CallService.update(this@App, getString(R.string.app_name), text)
                    }
                } else {
                    lastStatusText = null
                    CallService.stop(this@App)
                }
            }
        }
    }

    private fun startNetworkWatcher() {
        synchronized(engineLock) {
            if (networkWatcherRegistered) return
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            fun newCallback() = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scheduleNetworkRecovery()
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    scheduleNetworkRecovery()
                }

                override fun onLost(network: Network) {
                    scheduleNetworkRecovery()
                }
            }
            val wifiRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            // Android does not always send a default-network callback when a VPN comes
            // up over Wi-Fi; watch the VPN transport too so SIP moves onto the tunnel.
            val vpnRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .build()
            // Calls outside the home Wi-Fi run over mobile data inside the VPN tunnel;
            // watch cellular too so a data reconnect triggers SIP recovery.
            val cellularRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .build()
            val okDefault = runCatching { cm.registerDefaultNetworkCallback(newCallback()) }.isSuccess
            val okWifi = runCatching { cm.registerNetworkCallback(wifiRequest, newCallback()) }.isSuccess
            val okVpn = runCatching { cm.registerNetworkCallback(vpnRequest, newCallback()) }.isSuccess
            val okCell = runCatching { cm.registerNetworkCallback(cellularRequest, newCallback()) }.isSuccess
            if (okDefault || okWifi || okVpn || okCell) {
                lastUsableIpSignature = currentSipNetworkIpSignature(cm)
                networkWatcherRegistered = true
            }
        }
    }

    /**
     * Re-verifies router credentials and SIP registration health when the UI returns to
     * the foreground after long background or Doze periods.
     */
    fun onAppForegrounded() {
        isUiForeground = true
        if (pausedForTest) return
        reloadFromStoreIfNeeded()
        if (settingsFlow.value.backgroundService && accountsFlow.value.any { it.enabled }) {
            CallService.start(this)
        }
        startNetworkWatcher()
        triggerRecovery(clearNetworkBackoff = true, forceProbe = true, awaitCompletion = false)
    }

    fun onAppBackgrounded() {
        isUiForeground = false
        if (pausedForTest) return
        reloadFromStoreIfNeeded()
        // Every trip to the background is a check opportunity, independent of
        // accounts and settings: update notices must not depend on owning a
        // registered SIP line. The five-minute floor inside the check keeps
        // this free, and CallService's loop covers the waiting-for-calls case.
        checkForUpdateInBackground()
    }

    /**
     * Checks GitHub while the app is in the background (app backgrounded,
     * CallService's 5-minute loop, or the 15-minute Doze keep-alive heartbeat)
     * and posts one update notification per newer version. Runs at most once
     * every [UpdateChecker.AUTO_CHECK_INTERVAL_MS] (5 min); a failure retries
     * after [UpdateChecker.RETRY_INTERVAL_MS] (1 h).
     */
    fun checkForUpdateInBackground() {
        if (pausedForTest || isUiForeground) return
        scope.launch {
            updateCheckMutex.withLock {
                if (pausedForTest || isUiForeground) return@withLock
                val activeCall = engine.call.value
                if (activeCall != null && !activeCall.finished) return@withLock
                val now = System.currentTimeMillis()
                val last = store.updateLastCheckAt()
                if (now - last < UpdateChecker.AUTO_CHECK_INTERVAL_MS) return@withLock
                val version = UpdateChecker.installedVersionName(this@App)
                if (version.isBlank()) return@withLock
                // The Doze heartbeat releases its wake lock as soon as the
                // recovery probe finishes; hold our own so the device cannot
                // suspend the process mid-request and abort the check.
                val wakeLock = getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JioCall::BackgroundUpdateCheck")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire(30_000L)
                    }
                val result = try {
                    UpdateChecker.checkLatest(version)
                } finally {
                    runCatching { wakeLock?.release() }
                }
                result.fold(
                    onSuccess = { info ->
                        store.setUpdateLastCheckAt(now)
                        if (info != null) {
                            store.savePendingUpdate(info)
                            if (store.notifiedUpdateVersion() != info.versionName) {
                                if (UpdateNotifier.show(this@App, info)) {
                                    store.setNotifiedUpdateVersion(info.versionName)
                                }
                            }
                        } else {
                            store.clearPendingUpdate()
                            store.setNotifiedUpdateVersion(null)
                            UpdateNotifier.cancel(this@App)
                        }
                    },
                    onFailure = { error ->
                        Log.w("JioCallApp", "Background update check failed: ${error.message}")
                        store.setUpdateLastCheckAt(
                            now - UpdateChecker.AUTO_CHECK_INTERVAL_MS + UpdateChecker.RETRY_INTERVAL_MS,
                        )
                    },
                )
            }
        }
    }

    /**
     * Triggered by CallService's Doze-safe AlarmManager heartbeat to keep credentials and
     * SIP registrations healthy across Deep Doze windows.
     */
    fun onKeepAliveHeartbeat(onFinished: (() -> Unit)? = null) {
        triggerRecovery(
            clearNetworkBackoff = false,
            forceProbe = true,
            awaitCompletion = true,
            onFinished = onFinished,
        )
    }

    private fun triggerRecovery(
        clearNetworkBackoff: Boolean,
        forceProbe: Boolean,
        awaitCompletion: Boolean,
        onFinished: (() -> Unit)? = null,
    ) {
        if (pausedForTest || !engineStarted) {
            onFinished?.invoke()
            return
        }
        scope.launch {
            try {
                runRecoveryCheck(
                    clearNetworkBackoff = clearNetworkBackoff,
                    forceProbe = forceProbe,
                    onNetworkChange = false,
                    awaitCompletion = awaitCompletion,
                )
            } finally {
                onFinished?.invoke()
            }
        }
    }

    private suspend fun runRecoveryCheck(
        clearNetworkBackoff: Boolean,
        forceProbe: Boolean,
        onNetworkChange: Boolean,
        awaitCompletion: Boolean = false,
    ) {
        reloadFromStoreIfNeeded()
        if (accountsFlow.value.none { it.enabled }) return
        refreshStaleCredentials(clearNetworkBackoff = clearNetworkBackoff)
        when {
            onNetworkChange -> engine.onNetworkChanged()
            awaitCompletion -> engine.ensureHealthyRegistrationAndWait(forceProbe = forceProbe)
            else -> engine.ensureHealthyRegistration(forceProbe = forceProbe)
        }
    }

    private fun scheduleNetworkRecovery() {
        if (pausedForTest || !engineStarted) return
        networkRecoveryJob?.cancel()
        networkRecoveryJob = scope.launch {
            delay(450)
            if (pausedForTest || !engineStarted) return@launch
            val cm = getSystemService(ConnectivityManager::class.java)
            val currentIpSig = currentSipNetworkIpSignature(cm)
            val prevIpSig = lastUsableIpSignature
            val ipChanged = shouldNotifyIpChange(prevIpSig, currentIpSig)
            lastUsableIpSignature = currentIpSig
            if (!ipChanged && engine.call.value != null) {
                // Harmless LinkProperties / cellular callback with identical SIP IPs: leave live sockets untouched.
                return@launch
            }
            Log.i(
                "JioCallApp",
                if (ipChanged) {
                    "Network IP signature changed ($prevIpSig -> $currentIpSig); updating SIP stack"
                } else {
                    "Network state/link updated (IPs unchanged: $currentIpSig); verifying router credentials & SIP registration"
                },
            )
            runRecoveryCheck(clearNetworkBackoff = true, forceProbe = true, onNetworkChange = ipChanged)
        }
    }

    private fun startRouterRefresh() {
        if (pausedForTest || refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            while (isActive && !pausedForTest) {
                refreshStaleCredentials(clearNetworkBackoff = false)
                if (pausedForTest) break
                engine.ensureHealthyRegistration(forceProbe = true)
                checkNetworkRouteChanged()
                delay(60_000)
            }
        }
    }

    /** Safety net for a VPN tunnel that is not the default network and sends no callback. */
    private fun checkNetworkRouteChanged() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val current = currentSipNetworkIpSignature(cm)
        if (shouldNotifyIpChange(lastUsableIpSignature, current)) scheduleNetworkRecovery()
    }

    /** Manually renews router credentials for [account], using the same host discovery,
     *  permanent->temporary fallback, and idle TLS socket reset as background recovery. */
    suspend fun renewAccountNow(account: Account): Result<Account> = renewMutex.withLock {
        val current = accountsFlow.value.firstOrNull { it.id == account.id } ?: account
        val provisioning = current.provisioning
            ?: return@withLock Result.failure(JioException("This account is not linked to a router"))
        val status = engine.statuses.value[current.id]
        val sip5xx = status?.code in setOf(502, 503, 504)
        val allowTempFallback = sip5xx || status?.code in setOf(401, 403, 407)
        return@withLock runCatching {
            val outcome = performRenewal(current, provisioning, allowTempFallback = allowTempFallback)
            if (sip5xx) engine.recycleIdleTransports()
            saveRenewal(current.id, outcome)
                ?: throw JioException("This account was removed")
        }
    }

    private suspend fun refreshStaleCredentials(
        clearNetworkBackoff: Boolean,
        targetAccountId: Long? = null,
        force: Boolean = false,
        fromRegFailure: Boolean = false,
    ) {
        renewMutex.withLock {
            val settings = settingsFlow.value
            if (!force && !fromRegFailure && !settings.autoRefreshRouter) return
            if (!force && !fromRegFailure && engine.call.value != null) return
            val accounts = accountsFlow.value
            val statuses = engine.statuses.value
            for (account in accounts) {
                if (targetAccountId != null && account.id != targetAccountId) continue
                val provisioning = account.provisioning ?: continue
                if (!account.enabled) continue

                val now = System.currentTimeMillis() / 1000
                val status = statuses[account.id]
                // Treat an explicit failure callback for targetAccountId as failed even before
                // PjsipBackend's async callbackQueue finishes updating engine.statuses.
                val failed = (fromRegFailure && targetAccountId == account.id) || status?.state == RegState.FAILED
                val expiredOrExpiring = provisioning.expiresAt?.let { it - now <= 120L } ?: false
                // A 502 Bad Gateway (and any other registration failure) can mean
                // the router rotated or dropped this device's credentials, so
                // renew them for permanent accounts too, not only on 401/403/407.
                val shouldRenew = when {
                    force || (fromRegFailure && targetAccountId == account.id) -> true
                    provisioning.mode == JioMode.TEMPORARY ->
                        provisioning.autoRefresh && (failed || expiredOrExpiring)
                    else -> settings.autoRefreshRouter && (failed || expiredOrExpiring)
                }
                if (!shouldRenew) continue

                val lastSuccess = lastRenewSuccessAt[account.id] ?: 0L
                if (now - lastSuccess < 15L) continue

                // A router refusal (401/403) backs off 5 minutes even for forced renewals,
                // so a rejected device cannot loop renewals at the router.
                val refusedUntil = refused4xxUntil[account.id] ?: 0L
                if (now < refusedUntil) continue

                val nextAllowed = cooldownUntil[account.id] ?: 0L
                if (clearNetworkBackoff && nextAllowed - now <= 20L) {
                    cooldownUntil.remove(account.id)
                } else if (!force && now < nextAllowed) {
                    continue
                }

                val sip5xx = status?.code in setOf(502, 503, 504) ||
                    (fromRegFailure && (status == null || status.state == RegState.REGISTERING))
                val allowTempFallback = sip5xx || (fromRegFailure && force)
                try {
                    val outcome = performRenewal(account, provisioning, allowTempFallback = allowTempFallback)
                    if (sip5xx) {
                        engine.recycleIdleTransports()
                    }
                    saveRenewal(account.id, outcome)
                } catch (refused: JioException) {
                    Log.w("JioCallApp", "Router credential renewal refused for ${account.title()}: ${refused.message}")
                    if (refused.status in 400..499) {
                        refused4xxUntil[account.id] = now + 300L
                    } else {
                        // 5xx and connection errors are short-lived; do not hide the
                        // reconnect button for five minutes because of them.
                        cooldownUntil[account.id] = now + if (refused.status in 500..599) 20L else 10L
                    }
                } catch (ioError: Exception) {
                    // Transient offline/Wi-Fi startup error: allow fast retry as soon as NetworkCallback fires.
                    Log.d("JioCallApp", "Router unreachable during renewal for ${account.title()}: ${ioError.message}")
                    cooldownUntil[account.id] = now + 10L
                }
            }
        }
    }

    private data class RenewalOutcome(
        val host: String,
        val credentials: JioRouter.Credentials,
        val mode: JioMode,
        val expiresAt: Long?,
    )

    private suspend fun performRenewal(
        account: Account,
        provisioning: Provisioning,
        allowTempFallback: Boolean,
    ): RenewalOutcome {
        val renewed = renewWithFallback(account, provisioning, allowTempFallback)
        val completedAt = System.currentTimeMillis() / 1000
        lastRenewSuccessAt[account.id] = completedAt
        refused4xxUntil.remove(account.id)
        // 5 minutes between automatic renewals, like a normal REGISTER retry.
        cooldownUntil[account.id] = completedAt + 300L
        if (renewed.mode == JioMode.PERMANENT) {
            lastPermanentRenewAt[account.id] = completedAt
        } else {
            lastPermanentRenewAt.remove(account.id)
        }
        return RenewalOutcome(
            host = renewed.host,
            credentials = renewed.credentials,
            mode = renewed.mode,
            expiresAt = renewed.credentials.validity?.let { completedAt + it },
        )
    }

    /** Applies renewed credentials onto the latest account state; never resurrects a deleted account. */
    private fun saveRenewal(accountId: Long, outcome: RenewalOutcome): Account? = synchronized(engineLock) {
        val current = accountsFlow.value.firstOrNull { it.id == accountId } ?: return null
        val prov = current.provisioning ?: return null
        val updated = JioRouter.applyCredentials(current, outcome.credentials, outcome.host).copy(
            provisioning = prov.copy(
                router = outcome.host,
                mode = outcome.mode,
                autoRefresh = if (outcome.mode == JioMode.TEMPORARY) true else prov.autoRefresh,
                expiresAt = outcome.expiresAt ?: prov.expiresAt,
            ),
        )
        saveAccount(updated)
        return updated
    }

    private data class RenewedCredentials(
        val host: String,
        val credentials: JioRouter.Credentials,
        val mode: JioMode,
    )

    /** Renews the account's credentials, trying all router addresses.
     *  - If a permanent registration was explicitly refused by the router (401/403), falls
     *    back to temporary credentials so calls recover without requiring an OTP flow.
     *  - If a permanent account just renewed credentials yet SIP immediately failed with
     *    502/503/504 again, tries temporary credentials too when they differ. */
    private suspend fun renewWithFallback(
        account: Account,
        provisioning: Provisioning,
        allowTempFallback: Boolean,
    ): RenewedCredentials {
        val now = System.currentTimeMillis() / 1000
        val recentPermRenew = lastPermanentRenewAt[account.id]?.let { now - it in 10L..180L } == true
        return try {
            val (host, credentials) = withContext(Dispatchers.IO) {
                jio.renewCredentialsAtAnyHost(provisioning.router, deviceName, provisioning.mode)
            }
            if (provisioning.mode == JioMode.PERMANENT && allowTempFallback && recentPermRenew) {
                val tempAttempt = runCatching {
                    withContext(Dispatchers.IO) {
                        jio.renewCredentialsAtAnyHost(provisioning.router, deviceName, JioMode.TEMPORARY)
                    }
                }.getOrNull()
                if (tempAttempt != null && tempAttempt.second != credentials) {
                    Log.w(
                        "JioCallApp",
                        "Permanent credentials for ${account.title()} repeatedly failed; switching to temporary credentials via ${tempAttempt.first}",
                    )
                    return RenewedCredentials(tempAttempt.first, tempAttempt.second, JioMode.TEMPORARY)
                }
            }
            RenewedCredentials(host, credentials, provisioning.mode)
        } catch (refused: JioException) {
            if (provisioning.mode != JioMode.PERMANENT || (refused.status != 401 && refused.status != 403)) {
                throw refused
            }
            Log.w(
                "JioCallApp",
                "Permanent credentials refused for ${account.title()} (${refused.status}); trying temporary credentials",
            )
            val (host, credentials) = withContext(Dispatchers.IO) {
                jio.renewCredentialsAtAnyHost(provisioning.router, deviceName, JioMode.TEMPORARY)
            }
            Log.i("JioCallApp", "Temporary credentials obtained for ${account.title()} via $host")
            RenewedCredentials(host, credentials, JioMode.TEMPORARY)
        }
    }

    private fun currentSipNetworkIpSignature(cm: ConnectivityManager?): String {
        if (cm != null) {
            val nonCellularAddrs = mutableListOf<InetAddress>()
            val fallbackAddrs = mutableListOf<InetAddress>()
            @Suppress("DEPRECATION")
            val networks = runCatching { cm.allNetworks }.getOrNull().orEmpty()
            for (net in networks) {
                val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
                val addrs = runCatching { cm.getLinkProperties(net)?.linkAddresses }.getOrNull().orEmpty()
                    .mapNotNull { it.address }
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    nonCellularAddrs += addrs
                } else {
                    fallbackAddrs += addrs
                }
            }
            val selected = if (nonCellularAddrs.isNotEmpty()) nonCellularAddrs else fallbackAddrs
            val sig = collectUsableIpSignature(selected)
            if (sig.isNotEmpty()) return sig
        }
        return usableInterfaceIpSignature()
    }

    companion object {
        internal fun isUsableInterfaceAddress(addr: InetAddress): Boolean =
            !addr.isLoopbackAddress &&
                !addr.isLinkLocalAddress &&
                !addr.isAnyLocalAddress &&
                !addr.isMulticastAddress

        internal fun collectUsableIpSignature(addresses: Iterable<InetAddress>): String =
            addresses
                .asSequence()
                .filter(::isUsableInterfaceAddress)
                .mapNotNull { it.hostAddress?.substringBefore('%') }
                .distinct()
                .sorted()
                .joinToString(",")

        internal fun usableInterfaceIpSignature(): String = runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching ""
            val addrs = mutableListOf<InetAddress>()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val ifAddrs = iface.inetAddresses
                while (ifAddrs.hasMoreElements()) {
                    addrs += ifAddrs.nextElement()
                }
            }
            collectUsableIpSignature(addrs)
        }.getOrDefault("")

        internal fun shouldNotifyIpChange(previousSignature: String, currentSignature: String): Boolean =
            currentSignature.isNotEmpty() && previousSignature != currentSignature
    }
}
