package com.pp.jiocall

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pp.jiocall.data.Account
import com.pp.jiocall.ui.AccountEditorScreen
import com.pp.jiocall.ui.AccountsScreen
import com.pp.jiocall.ui.AppViewModel
import com.pp.jiocall.ui.CallScreen
import com.pp.jiocall.ui.ConnectScreen
import com.pp.jiocall.ui.ContactsScreen
import com.pp.jiocall.ui.DiagnosticsScreen
import com.pp.jiocall.ui.DialerScreen
import com.pp.jiocall.ui.Isp
import com.pp.jiocall.ui.RecentsScreen
import com.pp.jiocall.ui.SettingsScreen
import com.pp.jiocall.ui.UpdateDialogHost
import com.pp.jiocall.ui.UpdateViewModel
import com.pp.jiocall.ui.openBatteryOptimizationSettings
import com.pp.jiocall.ui.components.OngoingCallBanner
import com.pp.jiocall.ui.theme.JioCallTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private val intentNumber = MutableStateFlow<String?>(null)
    private val openCallRequest = MutableStateFlow(0)
    private val answerCallRequest = MutableStateFlow(0)
    private val openRecentsRequest = MutableStateFlow(0)
    private val openUpdateRequest = MutableStateFlow(0)
    private val autoCallRequest = MutableStateFlow<Pair<String, Boolean>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readIntentExtras(intent)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            val viewModel: AppViewModel = viewModel()
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            JioCallTheme(darkTheme = settings.darkMode, manageSystemBars = false) {
                val context = LocalContext.current
                val app = context.applicationContext as? App
                var showStorageAsk by rememberSaveable { mutableStateOf(false) }
                var pendingFullScreenAfterStorage by rememberSaveable { mutableStateOf(false) }
                var showFullScreenAsk by rememberSaveable { mutableStateOf(false) }
                var showBatteryAsk by rememberSaveable { mutableStateOf(false) }
                var pendingBatteryAfterFullScreen by rememberSaveable { mutableStateOf(false) }
                var permissionsChecked by remember { mutableStateOf(false) }
                // Battery optimisation can stop incoming calls in the background.
                fun askBatteryIfNeeded() {
                    val pm = context.getSystemService(PowerManager::class.java)
                    val dismissed = app?.store?.isBatteryPromptDismissed() == true
                    if (pm != null && !pm.isIgnoringBatteryOptimizations(context.packageName) && !dismissed) {
                        showBatteryAsk = true
                    }
                }
                fun dismissBatteryAsk() {
                    showBatteryAsk = false
                    app?.store?.setBatteryPromptDismissed(true)
                }
                // Android 14+ blocks full-screen incoming call pop-ups until the user allows them.
                fun askFullScreenIfNeeded() {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val nm = context.getSystemService(NotificationManager::class.java)
                        val dismissed = app?.store?.isFullScreenPromptDismissed() == true
                        if (nm != null && !nm.canUseFullScreenIntent() && !dismissed) {
                            showFullScreenAsk = true
                            return
                        }
                    }
                    askBatteryIfNeeded()
                }
                fun askStorageOrNext() {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        !com.pp.jiocall.sip.CallRecorder.hasPublicStoragePermission(context) &&
                        app?.store?.isStoragePromptDismissed() != true
                    ) {
                        showStorageAsk = true
                    } else {
                        askFullScreenIfNeeded()
                    }
                }
                val permissions = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions(),
                ) { grants ->
                    permissionsChecked = true
                    if (grants[Manifest.permission.READ_CONTACTS] == true) {
                        app?.importContactsIfNeeded()
                    }
                    viewModel.refreshRecordings()
                    // Ask for File Manager / full-screen alerts after runtime prompts finish.
                    askStorageOrNext()
                }
                val activityLifecycle = LocalLifecycleOwner.current
                DisposableEffect(activityLifecycle) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME && pendingFullScreenAfterStorage) {
                            pendingFullScreenAfterStorage = false
                            askFullScreenIfNeeded()
                        }
                        if (event == Lifecycle.Event.ON_RESUME && pendingBatteryAfterFullScreen) {
                            pendingBatteryAfterFullScreen = false
                            askBatteryIfNeeded()
                        }
                    }
                    activityLifecycle.lifecycle.addObserver(observer)
                    onDispose { activityLifecycle.lifecycle.removeObserver(observer) }
                }
                LaunchedEffect(Unit) {
                    val wanted = buildList {
                        add(Manifest.permission.CAMERA)
                        add(Manifest.permission.RECORD_AUDIO)
                        add(Manifest.permission.READ_CONTACTS)
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                            add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            add(Manifest.permission.POST_NOTIFICATIONS)
                            add(Manifest.permission.READ_MEDIA_AUDIO)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            add(Manifest.permission.BLUETOOTH_CONNECT)
                        }
                        // Android 17+ blocks LAN traffic (custom SIP servers on the local network)
                        // until this permission is granted.
                        if (Build.VERSION.SDK_INT >= 37) {
                            add(Manifest.permission.ACCESS_LOCAL_NETWORK)
                        }
                    }.filter {
                        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                    }
                    if (wanted.isNotEmpty()) {
                        permissions.launch(wanted.toTypedArray())
                    } else {
                        permissionsChecked = true
                        askStorageOrNext()
                    }
                }
                val externalDialNumber by intentNumber.collectAsStateWithLifecycle()
                val openCallTrigger by openCallRequest.collectAsStateWithLifecycle()
                val answerCallTrigger by answerCallRequest.collectAsStateWithLifecycle()
                val openRecentsTrigger by openRecentsRequest.collectAsStateWithLifecycle()
                val openUpdateTrigger by openUpdateRequest.collectAsStateWithLifecycle()
                val autoCall by autoCallRequest.collectAsStateWithLifecycle()
                MainContent(
                    viewModel = viewModel,
                    settings = settings,
                    externalDialNumber = externalDialNumber,
                    openCallTrigger = openCallTrigger,
                    answerCallTrigger = answerCallTrigger,
                    openRecentsTrigger = openRecentsTrigger,
                    openUpdateTrigger = openUpdateTrigger,
                    autoCall = if (permissionsChecked) autoCall else null,
                    onExternalNumberConsumed = { intentNumber.value = null },
                    onAnswerCallConsumed = { answerCallRequest.value = 0 },
                    onOpenUpdateConsumed = { openUpdateRequest.value = 0 },
                    onAutoCallConsumed = { autoCallRequest.value = null },
                )
                if (showStorageAsk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    AlertDialog(
                        onDismissRequest = {
                            showStorageAsk = false
                            app?.store?.setStoragePromptDismissed(true)
                            askFullScreenIfNeeded()
                        },
                        title = { Text("Allow file manager access") },
                        text = {
                            Text(
                                "To save call recordings directly in Music/JioCall with standard date & time filenames " +
                                    "and show them in your file manager and Recent calls, allow All files access for JioCall.",
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    showStorageAsk = false
                                    pendingFullScreenAfterStorage = true
                                    val perApp = Intent(
                                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        "package:${context.packageName}".toUri(),
                                    )
                                    val fallback = Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                    runCatching { context.startActivity(perApp) }.onFailure {
                                        runCatching { context.startActivity(fallback) }
                                    }
                                },
                            ) { Text("Allow") }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = {
                                    showStorageAsk = false
                                    app?.store?.setStoragePromptDismissed(true)
                                    askFullScreenIfNeeded()
                                },
                            ) { Text("Not now") }
                        },
                    )
                }
                if (showFullScreenAsk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    AlertDialog(
                        onDismissRequest = {
                            showFullScreenAsk = false
                            app?.store?.setFullScreenPromptDismissed(true)
                            askBatteryIfNeeded()
                        },
                        title = { Text("Allow full-screen call alerts") },
                        text = {
                            Text(
                                "To show incoming calls on the lock screen, allow JioCall to show full-screen notifications. " +
                                    "Tap Allow, then turn on the full-screen notifications switch for JioCall.",
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    showFullScreenAsk = false
                                    pendingBatteryAfterFullScreen = true
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                                "package:${context.packageName}".toUri(),
                                            ),
                                        )
                                    }
                                },
                            ) { Text("Allow") }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = {
                                    showFullScreenAsk = false
                                    app?.store?.setFullScreenPromptDismissed(true)
                                    askBatteryIfNeeded()
                                },
                            ) { Text("Not now") }
                        },
                    )
                }
                if (showBatteryAsk) {
                    AlertDialog(
                        onDismissRequest = { dismissBatteryAsk() },
                        title = { Text("Allow background call alerts") },
                        text = {
                            Text(
                                "To keep JioCall ready for incoming calls in the background, allow JioCall to ignore battery optimisation. " +
                                    "Tap Allow, then allow JioCall to always run in the background.",
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    showBatteryAsk = false
                                    openBatteryOptimizationSettings(context)
                                },
                            ) { Text("Allow") }
                        },
                        dismissButton = {
                            TextButton(onClick = { dismissBatteryAsk() }) { Text("Not now") }
                        },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as? App)?.onAppForegrounded()
    }

    override fun onStop() {
        super.onStop()
        (application as? App)?.onAppBackgrounded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readIntentExtras(intent)
    }

    private fun readIntentExtras(intent: Intent?) {
        if (intent == null) return
        intentNumber.value = extractNumberFromIntent(intent)
        // Consume the dial URI so a rotation or activity recreation does not refill the dialer.
        if (intent.action == Intent.ACTION_DIAL || intent.action == Intent.ACTION_VIEW) {
            intent.data = null
        }
        if (intent.getBooleanExtra(com.pp.jiocall.sip.CallService.EXTRA_ANSWER_CALL, false)) {
            intent.removeExtra(com.pp.jiocall.sip.CallService.EXTRA_ANSWER_CALL)
            answerCallRequest.value += 1
        }
        if (intent.getBooleanExtra(com.pp.jiocall.sip.CallService.EXTRA_OPEN_CALL, false)) {
            openCallRequest.value += 1
            intent.removeExtra(com.pp.jiocall.sip.CallService.EXTRA_OPEN_CALL)
        }
        if (intent.getBooleanExtra(com.pp.jiocall.sip.CallService.EXTRA_OPEN_RECENTS, false)) {
            openRecentsRequest.value += 1
            intent.removeExtra(com.pp.jiocall.sip.CallService.EXTRA_OPEN_RECENTS)
        }
        if (intent.getBooleanExtra(com.pp.jiocall.update.UpdateNotifier.EXTRA_OPEN_UPDATE, false)) {
            openUpdateRequest.value += 1
            intent.removeExtra(com.pp.jiocall.update.UpdateNotifier.EXTRA_OPEN_UPDATE)
        }
        val autoNumber = intent.getStringExtra(com.pp.jiocall.sip.CallService.EXTRA_AUTO_CALL_NUMBER)
        if (!autoNumber.isNullOrBlank()) {
            autoCallRequest.value = autoNumber to intent.getBooleanExtra(
                com.pp.jiocall.sip.CallService.EXTRA_AUTO_CALL_VIDEO,
                false,
            )
            // Consume once so a rotation or activity recreation does not dial again.
            intent.removeExtra(com.pp.jiocall.sip.CallService.EXTRA_AUTO_CALL_NUMBER)
            intent.removeExtra(com.pp.jiocall.sip.CallService.EXTRA_AUTO_CALL_VIDEO)
        }
    }

    private fun extractNumberFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        val action = intent.action
        if (action == Intent.ACTION_DIAL || action == Intent.ACTION_VIEW) {
            val uri = intent.data ?: return null
            val scheme = uri.scheme
            if (scheme == "tel") {
                return uri.schemeSpecificPart?.replace(Regex("[^0-9+*#]"), "")
            }
            if (scheme == "sip" || scheme == "sips") {
                // sip:199@192.168.29.1:5060 -> only the user part is the number.
                val user = uri.schemeSpecificPart?.substringBefore('@')?.substringBefore(';').orEmpty()
                return user.replace(Regex("[^0-9+*#]"), "").takeIf { it.isNotEmpty() }
            }
        }
        return null
    }
}

private sealed interface Route {
    data object Connect : Route
    data object Accounts : Route
    data object Settings : Route
    data object Diagnostics : Route
    data class Editor(val account: Account, val isNew: Boolean) : Route
}

@Composable
private fun MainContent(
    viewModel: AppViewModel = viewModel(),
    settings: com.pp.jiocall.data.AppSettings = viewModel.settings.collectAsStateWithLifecycle().value,
    externalDialNumber: String? = null,
    openCallTrigger: Int = 0,
    answerCallTrigger: Int = 0,
    openRecentsTrigger: Int = 0,
    openUpdateTrigger: Int = 0,
    autoCall: Pair<String, Boolean>? = null,
    onExternalNumberConsumed: () -> Unit = {},
    onAnswerCallConsumed: () -> Unit = {},
    onOpenUpdateConsumed: () -> Unit = {},
    onAutoCallConsumed: () -> Unit = {},
) {
    val updateViewModel: UpdateViewModel = viewModel()
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val calls by viewModel.calls.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val contactLookup by viewModel.contactLookup.collectAsStateWithLifecycle()
    val availableRecordings by viewModel.availableRecordings.collectAsStateWithLifecycle()
    val recentsUi by viewModel.recentsUi.collectAsStateWithLifecycle()
    val contactRowsUi by viewModel.contactRowsUi.collectAsStateWithLifecycle()
    val statuses by viewModel.statuses.collectAsStateWithLifecycle()
    val call by viewModel.activeCall.collectAsStateWithLifecycle()
    val secondaryCall by viewModel.secondaryCall.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val speaker by viewModel.speaker.collectAsStateWithLifecycle()
    val routerNote by viewModel.routerNote.collectAsStateWithLifecycle()

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })
    val pagerScope = rememberCoroutineScope()
    val routeSaver = remember {
        Saver<Route?, List<String>>(
            save = { r ->
                when (r) {
                    null -> emptyList()
                    Route.Connect -> listOf("connect")
                    Route.Accounts -> listOf("accounts")
                    Route.Settings -> listOf("settings")
                    Route.Diagnostics -> listOf("diagnostics")
                    is Route.Editor -> listOf("editor", r.account.toJson().toString(), r.isNew.toString())
                }
            },
            restore = { saved ->
                when (saved.firstOrNull()) {
                    "connect" -> Route.Connect
                    "accounts" -> Route.Accounts
                    "settings" -> Route.Settings
                    "diagnostics" -> Route.Diagnostics
                    "editor" -> runCatching {
                        if (saved.size >= 3) {
                            Route.Editor(Account.fromJson(org.json.JSONObject(saved[1])), saved[2].toBoolean())
                        } else {
                            null
                        }
                    }.getOrNull()
                    else -> null
                }
            },
        )
    }
    var route by rememberSaveable(stateSaver = routeSaver) { mutableStateOf<Route?>(null) }
    var isCallMinimized by rememberSaveable { mutableStateOf(false) }
    var recentsHistoryOpen by remember { mutableStateOf(false) }
    var contactsHistoryOpen by remember { mutableStateOf(false) }
    val historyOverlayOpen = (pagerState.currentPage == 1 && recentsHistoryOpen) ||
        (pagerState.currentPage == 2 && contactsHistoryOpen)
    val lifecycleOwner = LocalLifecycleOwner.current
    var isActivityResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isActivityResumed = true
                    viewModel.refreshRecordings()
                }
                Lifecycle.Event.ON_PAUSE -> isActivityResumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val snackbar = remember { SnackbarHostState() }
    val hasActiveCall = call != null
    val sharedPlayback = com.pp.jiocall.ui.components.rememberRecordingPlaybackController(
        availableRecordings = availableRecordings,
        hasActiveCall = hasActiveCall,
    )

    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            viewModel.clearMessage()
        }
    }
    LaunchedEffect(call) {
        if (call == null) {
            viewModel.refreshCalls()
            isCallMinimized = false
        }
    }
    LaunchedEffect(call?.finished) {
        if (call?.finished == true) {
            viewModel.refreshCalls()
        }
    }
    LaunchedEffect(call?.callId) {
        if (call != null) isCallMinimized = false
    }
    LaunchedEffect(call?.state) {
        // Bring call to full screen when an incoming call starts ringing or is answered
        val active = call ?: return@LaunchedEffect
        if (!active.outgoing && active.state == com.pp.jiocall.sip.CallState.RINGING) {
            isCallMinimized = false
        }
    }
    LaunchedEffect(externalDialNumber) {
        if (!externalDialNumber.isNullOrEmpty()) {
            pagerState.scrollToPage(0)
            route = null
        }
    }
    LaunchedEffect(openCallTrigger) {
        if (openCallTrigger > 0 && call != null) {
            isCallMinimized = false
            route = null
        }
    }

    val callContext = LocalContext.current
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val fullScreenDarkCall = call != null && !isCallMinimized
    val showTopCallBar = call != null && isCallMinimized
    val unreadMissed = calls.count { it.missed && it.unread }

    fun dismissKeyboardAndFocus() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        val imm = callContext.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
    }

    // Back from Recents or Contacts returns to the Dial tab instead of closing the app.
    // Declared before the pager content so inner screens (history page, expanded menu, call)
    // get the first chance to handle Back.
    BackHandler(enabled = route == null && call == null && pagerState.currentPage != 0) {
        dismissKeyboardAndFocus()
        pagerScope.launch {
            pagerState.animateScrollToPage(0, animationSpec = tween(280, easing = FastOutSlowInEasing))
        }
    }

    LaunchedEffect(fullScreenDarkCall, openCallTrigger, route) {
        dismissKeyboardAndFocus()
    }
    LaunchedEffect(pagerState) {
        androidx.compose.runtime.snapshotFlow { pagerState.settledPage }.collect {
            dismissKeyboardAndFocus()
        }
    }
    // Missed calls are cleared only when Recents is actively visible to the user.
    LaunchedEffect(pagerState.settledPage, route, call, isActivityResumed) {
        if (isActivityResumed && pagerState.settledPage == 1 && route == null && call == null) {
            viewModel.markMissedCallsSeen()
        }
    }
    LaunchedEffect(openRecentsTrigger) {
        if (openRecentsTrigger > 0) {
            viewModel.markMissedCallsSeen()
            route = null
            pagerScope.launch { pagerState.animateScrollToPage(1) }
        }
    }
    LaunchedEffect(openUpdateTrigger) {
        if (openUpdateTrigger > 0) {
            updateViewModel.openUpdateFromNotification()
            onOpenUpdateConsumed()
        }
    }
    LaunchedEffect(autoCall) {
        val request = autoCall ?: return@LaunchedEffect
        dismissKeyboardAndFocus()
        viewModel.markMissedCallsSeen()
        viewModel.dial(request.first, video = request.second)
        onAutoCallConsumed()
    }
    LaunchedEffect(answerCallTrigger) {
        if (answerCallTrigger > 0) {
            isCallMinimized = false
            route = null
            viewModel.answer()
            onAnswerCallConsumed()
        }
    }

    // Fallback Back handler for an active call. Declared before the pager so inner
    // screens (Recents/Contacts history, keypad) get the first chance to handle Back.
    BackHandler(enabled = call != null && route == null) {
        val current = call ?: return@BackHandler
        if (current.finished) {
            viewModel.dismissCall()
            isCallMinimized = false
        } else if (!current.outgoing && current.state == com.pp.jiocall.sip.CallState.RINGING) {
            // Do not hide an unanswered ringing call into the floating bar; silence & move task back instead.
            viewModel.silenceRinger()
            (callContext as? Activity)?.moveTaskToBack(true)
        } else if (!isCallMinimized) {
            isCallMinimized = true
        } else {
            (callContext as? Activity)?.moveTaskToBack(true)
        }
    }

    if (!view.isInEditMode) {
        LaunchedEffect(settings.darkMode, fullScreenDarkCall) {
            val window = (view.context as? Activity)?.window ?: return@LaunchedEffect
            val darkIcons = !settings.darkMode && !fullScreenDarkCall
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = darkIcons
            controller.isAppearanceLightNavigationBars = darkIcons
        }
        val defaultSoftInputMode = remember {
            (view.context as? Activity)?.window?.attributes?.softInputMode
                ?: WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        }
        DisposableEffect(hasActiveCall, fullScreenDarkCall, isCallMinimized) {
            val activity = view.context as? Activity
            if (activity != null) {
                // A minimized call must not expose the dialer/recents/settings over the lock screen.
                val showOverLock = hasActiveCall && !isCallMinimized
                activity.setShowWhenLocked(showOverLock)
                activity.setTurnScreenOn(showOverLock)
                activity.volumeControlStream = if (hasActiveCall) {
                    AudioManager.STREAM_VOICE_CALL
                } else {
                    AudioManager.USE_DEFAULT_STREAM_TYPE
                }
                activity.window?.setSoftInputMode(
                    if (fullScreenDarkCall) {
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                    } else {
                        defaultSoftInputMode
                    },
                )
            }
            if (fullScreenDarkCall) {
                dismissKeyboardAndFocus()
            }
            onDispose { }
        }
    }

    Box(Modifier.fillMaxSize()) {
        // Skip rasterizing offscreen pager tabs while full-screen CallScreen covers them.
        Column(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = if (fullScreenDarkCall) 0f else 1f },
        ) {
            val currentCall = call

            // Persistent One-UI Top Ongoing Call Bar visible across tabs AND Settings/Accounts/Contacts
            AnimatedVisibility(
                visible = showTopCallBar,
                enter = expandVertically(
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow),
                ) + fadeIn(animationSpec = tween(220)),
                exit = shrinkVertically(
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                ) + fadeOut(animationSpec = tween(160)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(com.pp.jiocall.data.GooglePhoneColors.background(settings.darkMode))
                        .statusBarsPadding(),
                ) {
                    if (currentCall != null) {
                        OngoingCallBanner(
                            call = currentCall,
                            speakerOn = speaker,
                            onClick = {
                                dismissKeyboardAndFocus()
                                isCallMinimized = false
                                route = null
                            },
                            onHangup = { viewModel.hangup() },
                            onToggleMute = { viewModel.toggleMute() },
                            onToggleSpeaker = { viewModel.toggleSpeaker() },
                            onAnswer = { viewModel.answer() },
                            onAnswerVideo = { viewModel.answerWithVideo() },
                            qualityFlow = viewModel.callQuality,
                        )
                    }
                }
            }

            val currentRoute = route
            var dialpadExpandSignal by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .focusProperties { canFocus = !fullScreenDarkCall },
            ) {
                Scaffold(
                    contentWindowInsets = if (showTopCallBar) {
                        ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                    } else {
                        ScaffoldDefaults.contentWindowInsets
                    },
                    snackbarHost = {
                        if (!fullScreenDarkCall) SnackbarHost(snackbar)
                    },
                    bottomBar = {
                        if ((call == null || isCallMinimized) && route == null && !historyOverlayOpen) {
                            JioCallBottomNavigationBar(
                                pagerState = pagerState,
                                isDark = settings.darkMode,
                                unreadMissed = unreadMissed,
                                onSelectTab = { index ->
                                    dismissKeyboardAndFocus()
                                    if (index == 0) {
                                        dialpadExpandSignal++
                                    }
                                    pagerScope.launch {
                                        if (pagerState.currentPage != index) {
                                            pagerState.animateScrollToPage(
                                                index,
                                                animationSpec = tween(280, easing = FastOutSlowInEasing),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    },
                ) { padding ->
                    val openAccounts = remember(viewModel) { { dismissKeyboardAndFocus(); route = Route.Accounts } }
                    val openSettings = remember(viewModel) { { dismissKeyboardAndFocus(); route = Route.Settings } }
                    val toggleDark = remember(viewModel) { { viewModel.toggleDarkMode() } }
                    val lastOutgoing = remember(calls) { calls.firstOrNull { it.outgoing }?.number.orEmpty() }
                    val dialFromDialer = remember(viewModel, onExternalNumberConsumed) {
                        { number: String, accountId: Long? ->
                            dismissKeyboardAndFocus()
                            val err = viewModel.dial(number, accountId)
                            onExternalNumberConsumed()
                            err
                        }
                    }
                    val dialVideoFromDialer = remember(viewModel, onExternalNumberConsumed) {
                        { number: String, accountId: Long? ->
                            dismissKeyboardAndFocus()
                            val err = viewModel.dial(number, accountId, video = true)
                            onExternalNumberConsumed()
                            err
                        }
                    }
                    val dialVoicemail = remember(viewModel) {
                        { accountId: Long? ->
                            dismissKeyboardAndFocus()
                            viewModel.dialVoicemail(accountId)
                            Unit
                        }
                    }
                    val dialFromRecents = remember(viewModel) {
                        { entry: com.pp.jiocall.data.CallLogEntry ->
                            dismissKeyboardAndFocus()
                            viewModel.callBack(entry)
                            Unit
                        }
                    }
                    val videoFromRecents = remember(viewModel) {
                        { entry: com.pp.jiocall.data.CallLogEntry ->
                            dismissKeyboardAndFocus()
                            viewModel.callBackVideo(entry)
                            Unit
                        }
                    }
                    val deleteCallEntry = remember(viewModel) {
                        { entry: com.pp.jiocall.data.CallLogEntry ->
                            viewModel.deleteCall(entry.id)
                            Unit
                        }
                    }
                    val videoFromContacts = remember(viewModel) {
                        { number: String ->
                            dismissKeyboardAndFocus()
                            viewModel.dialVideo(number)
                            Unit
                        }
                    }
                    val dialFromContacts = remember(viewModel) {
                        { number: String ->
                            dismissKeyboardAndFocus()
                            viewModel.dial(number)
                            Unit
                        }
                    }
                    val resolveContactName = remember(viewModel) { { num: String -> viewModel.resolveName(num) } }
                    val resolveContactPhoto = remember(viewModel) { { num: String -> viewModel.resolvePhotoUri(num) } }
                    val openDialTab = remember(pagerScope, pagerState) {
                        {
                            dismissKeyboardAndFocus()
                            dialpadExpandSignal++
                            pagerScope.launch { pagerState.animateScrollToPage(0, animationSpec = tween(280, easing = FastOutSlowInEasing)) }
                            Unit
                        }
                    }

                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(padding)
                            .focusProperties { canFocus = !fullScreenDarkCall && currentRoute == null },
                    ) {
                        HorizontalPager(
                            state = pagerState,
                            beyondViewportPageCount = 2,
                            userScrollEnabled = false,
                            modifier = Modifier.fillMaxSize(),
                        ) { page ->
                            when (page) {
                                0 -> DialerScreen(
                                    accounts = accounts,
                                    statuses = statuses,
                                    contacts = contacts,
                                    initialNumber = externalDialNumber.orEmpty(),
                                    lastNumber = lastOutgoing,
                                    expandSignal = dialpadExpandSignal,
                                    onDial = dialFromDialer,
                                    onDialVideo = dialVideoFromDialer,
                                    onDialVoicemail = dialVoicemail,
                                    onOpenAccounts = openAccounts,
                                    onOpenSettings = openSettings,
                                    isDark = settings.darkMode,
                                    onToggleDarkMode = toggleDark,
                                    contactLookup = contactLookup,
                                    onInitialNumberConsumed = onExternalNumberConsumed,
                                )

                                1 -> RecentsScreen(
                                    calls = calls,
                                    onDial = dialFromRecents,
                                    onClear = remember(viewModel) { { viewModel.clearCalls() } },
                                    resolveName = resolveContactName,
                                    onOpenDial = openDialTab,
                                    accounts = accounts,
                                    statuses = statuses,
                                    onOpenAccounts = openAccounts,
                                    onOpenSettings = openSettings,
                                    isDark = settings.darkMode,
                                    onToggleDarkMode = toggleDark,
                                    resolvePhotoUri = resolveContactPhoto,
                                    hasActiveCall = hasActiveCall,
                                    precomputedItems = recentsUi,
                                    sharedPlayback = sharedPlayback,
                                    onVideoCall = videoFromRecents,
                                    onDeleteCall = deleteCallEntry,
                                    onHistoryVisibilityChanged = { recentsHistoryOpen = it },
                                    dismissHistorySignal = openRecentsTrigger,
                                )

                                2 -> ContactsScreen(
                                    contacts = contacts,
                                    onImportContacts = remember(viewModel) { { viewModel.importContacts() } },
                                    onDial = dialFromContacts,
                                    onOpenDial = openDialTab,
                                    accounts = accounts,
                                    statuses = statuses,
                                    onOpenAccounts = openAccounts,
                                    onOpenSettings = openSettings,
                                    isDark = settings.darkMode,
                                    onToggleDarkMode = toggleDark,
                                    calls = calls,
                                    hasActiveCall = hasActiveCall,
                                    precomputedRows = contactRowsUi,
                                    sharedPlayback = sharedPlayback,
                                    onSyncContactsIfNeeded = remember(viewModel) { { viewModel.importContactsIfNeeded() } },
                                    onVideoCall = videoFromContacts,
                                    onDeleteCall = deleteCallEntry,
                                    onHistoryVisibilityChanged = { contactsHistoryOpen = it },
                                )
                            }
                        }
                    }
                }

                // 2. Route Overlays cleanly inside Box below persistent top call bar when present
                androidx.compose.animation.AnimatedVisibility(
                    visible = currentRoute != null,
                    enter = slideInVertically(
                        initialOffsetY = { it / 6 },
                        animationSpec = spring(dampingRatio = 0.88f, stiffness = 360f),
                    ) + fadeIn(animationSpec = tween(260, easing = FastOutSlowInEasing)),
                    exit = slideOutVertically(
                        targetOffsetY = { it / 6 },
                        animationSpec = tween(240, easing = FastOutSlowInEasing),
                    ) + fadeOut(animationSpec = tween(190, easing = FastOutSlowInEasing)),
                ) {
                    val routeBackdropInteraction = remember { MutableInteractionSource() }
                    Surface(
                        modifier = Modifier
                            .fillMaxSize()
                            .clickable(interactionSource = routeBackdropInteraction, indication = null) {
                                dismissKeyboardAndFocus()
                            },
                        color = com.pp.jiocall.data.GooglePhoneColors.background(settings.darkMode),
                    ) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .then(if (showTopCallBar) Modifier else Modifier.statusBarsPadding())
                                .navigationBarsPadding()
                                .imePadding(),
                        ) {
                            when (currentRoute) {
                                is Route.Connect -> ConnectScreen(
                                    jio = viewModel.jio,
                                    hostname = viewModel.deviceName,
                                    onDone = { route = Route.Editor(it, true) },
                                    onBack = { route = null },
                                )

                                is Route.Accounts -> AccountsScreen(
                                    accounts = accounts,
                                    statuses = statuses,
                                    onAdd = { route = Route.Editor(Account(), true) },
                                    onConnect = { route = Route.Connect },
                                    onAddIsp = { isp -> route = Route.Editor(isp.preset(), true) },
                                    onEdit = { route = Route.Editor(it, false) },
                                    onToggle = { account, enabled -> viewModel.setEnabled(account, enabled) },
                                    onDelete = { viewModel.deleteAccount(it.id) },
                                    onRenew = { viewModel.renewCredentials(it) },
                                    onBack = { route = null },
                                )

                                is Route.Diagnostics -> DiagnosticsScreen(
                                    onBack = { route = null },
                                )

                                is Route.Settings -> SettingsScreen(
                                    settings = settings,
                                    deviceName = viewModel.deviceName,
                                    onSave = { viewModel.updateSettings(it) },
                                    onOpenDiagnostics = { route = Route.Diagnostics },
                                    onBack = { route = null },
                                )

                                is Route.Editor -> {
                                    val live = accounts.firstOrNull { it.id == currentRoute.account.id && it.id != 0L }
                                        ?: currentRoute.account
                                    AccountEditorScreen(
                                        original = live,
                                        isNew = currentRoute.isNew,
                                        status = statuses[live.id],
                                        routerNote = routerNote,
                                        onSave = {
                                            viewModel.saveAccount(it)
                                            viewModel.clearRouterNote()
                                            route = Route.Accounts
                                        },
                                        onDelete = {
                                            if (!currentRoute.isNew) viewModel.deleteAccount(currentRoute.account.id)
                                            viewModel.clearRouterNote()
                                            route = Route.Accounts
                                        },
                                        onRenew = { viewModel.renewCredentials(it) },
                                        onBack = {
                                            viewModel.clearRouterNote()
                                            route = Route.Accounts
                                        },
                                        onClearRouterNote = { viewModel.clearRouterNote() },
                                    )
                                }

                                null -> {}
                            }
                        }
                    }
                }
            }
        }

        val currentCall = call

        // 3. True Edge-to-Edge Full-Screen CallScreen with silky spring expand
        AnimatedVisibility(
            visible = currentCall != null && !isCallMinimized,
            enter = slideInVertically(
                initialOffsetY = { it / 2 },
                animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow),
            ) + scaleIn(initialScale = 0.96f, animationSpec = tween(260)) + fadeIn(animationSpec = tween(220)),
            exit = slideOutVertically(
                targetOffsetY = { it / 2 },
                animationSpec = tween(240, easing = FastOutSlowInEasing),
            ) + scaleOut(targetScale = 0.96f, animationSpec = tween(220)) + fadeOut(animationSpec = tween(180)),
        ) {
            if (currentCall != null) {
                val callPhotoUri = remember(currentCall.number, contacts) {
                    viewModel.resolvePhotoUri(currentCall.number)
                }
                CallScreen(
                    call = currentCall,
                    speakerOn = speaker,
                    onAnswer = { viewModel.answer() },
                    onAnswerVideo = { viewModel.answerWithVideo() },
                    onAnswerAudio = { viewModel.answerAudioOnly() },
                    onToggleCamera = { viewModel.toggleCamera() },
                    onSwitchToAudioOnly = { viewModel.switchToAudioOnly() },
                    onDismissVideoUpgrade = { viewModel.dismissVideoUpgradePrompt() },
                    onHangup = { viewModel.hangup() },
                    onMute = { viewModel.toggleMute() },
                    onHold = { viewModel.toggleHold() },
                    onSpeaker = { viewModel.toggleSpeaker() },
                    onRecord = { viewModel.toggleRecord() },
                    onSilence = { viewModel.silenceRinger() },
                    onDtmf = { viewModel.sendDtmf(it) },
                    onMinimize = { isCallMinimized = true },
                    secondaryCall = secondaryCall,
                    onAnswerWaiting = { viewModel.answerWaiting() },
                    onDeclineWaiting = { viewModel.declineWaiting() },
                    onSwapCalls = { viewModel.swapCalls() },
                    photoUri = callPhotoUri,
                    qualityFlow = viewModel.callQuality,
                )
            }
        }
        if (fullScreenDarkCall) {
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 56.dp),
            )
        }
        UpdateDialogHost(enabled = call == null, viewModel = updateViewModel)
    }

    BackHandler(enabled = route != null) {
        if (route is Route.Editor) {
            viewModel.clearRouterNote()
            route = Route.Accounts
        } else {
            route = null
        }
    }
}

@Composable
private fun JioCallBottomNavigationBar(
    pagerState: PagerState,
    isDark: Boolean,
    unreadMissed: Int,
    onSelectTab: (Int) -> Unit,
) {
    val selectedPage = pagerState.targetPage
    Column {
        HorizontalDivider(
            color = com.pp.jiocall.data.GooglePhoneColors.cardBorder(isDark),
            thickness = 0.8.dp,
        )
        NavigationBar(
            containerColor = com.pp.jiocall.data.GooglePhoneColors.bottomNavBg(isDark),
        ) {
            val navColors = NavigationBarItemDefaults.colors(
                selectedIconColor = com.pp.jiocall.data.GooglePhoneColors.bottomNavSelectedIcon(isDark),
                selectedTextColor = com.pp.jiocall.data.GooglePhoneColors.bottomNavSelectedIcon(isDark),
                indicatorColor = com.pp.jiocall.data.GooglePhoneColors.bottomNavIndicator(isDark),
                unselectedIconColor = com.pp.jiocall.data.GooglePhoneColors.bottomNavUnselectedIcon(isDark),
                unselectedTextColor = com.pp.jiocall.data.GooglePhoneColors.bottomNavUnselectedIcon(isDark),
            )
            NavigationBarItem(
                selected = selectedPage == 0,
                onClick = { onSelectTab(0) },
                icon = {
                    Icon(
                        painter = androidx.compose.ui.res.painterResource(R.drawable.ic_dialpad),
                        contentDescription = "Dial",
                    )
                },
                label = { Text("Dial") },
                colors = navColors,
            )
            NavigationBarItem(
                selected = selectedPage == 1,
                onClick = { onSelectTab(1) },
                icon = {
                    BadgedBox(
                        badge = {
                            if (unreadMissed > 0) {
                                Badge(
                                    containerColor = Color(0xFFE53935),
                                    contentColor = Color.White,
                                ) {
                                    Text(if (unreadMissed > 99) "99+" else unreadMissed.toString())
                                }
                            }
                        },
                    ) {
                        Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Recents") 
                    }
                },
                label = { Text("Recents") },
                colors = navColors,
            )
            NavigationBarItem(
                selected = selectedPage == 2,
                onClick = { onSelectTab(2) },
                icon = { Icon(Icons.Default.Person, contentDescription = "Contacts") },
                label = { Text("Contacts") },
                colors = navColors,
            )
        }
    }
}
