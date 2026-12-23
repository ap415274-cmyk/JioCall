package com.pp.jiocall.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.provider.ContactsContract
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pp.jiocall.R
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.ContactItem
import com.pp.jiocall.data.GooglePhoneColors
import com.pp.jiocall.data.PhoneUtils
import com.pp.jiocall.data.SmartDial
import com.pp.jiocall.sip.AccountStatus
import com.pp.jiocall.ui.components.ContactAvatar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

private val DialpadGrid = listOf(
    listOf("1" to "VM", "2" to "ABC", "3" to "DEF"),
    listOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
    listOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
    listOf("*" to "", "0" to "+", "#" to ""),
)

/**
 * Extracts a clean dialable phone number or SIP URI from clipboard text, stripping
 * surrounding whitespace, formatting punctuation, and optional `tel:` scheme.
 */
internal fun extractDialableFromClipboard(raw: String?): String {
    val src = raw?.trim().orEmpty()
    if (src.isEmpty()) return ""
    val normalized = if (src.startsWith("tel:", ignoreCase = true)) src.substring(4) else src
    val cleaned = PhoneUtils.cleanDialInput(normalized)
    if (cleaned.isEmpty()) return ""
    if (PhoneUtils.isSipUri(cleaned)) return cleaned
    return if (cleaned.any { it.isDigit() }) cleaned else ""
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DialerScreen(
    accounts: List<Account>,
    statuses: Map<Long, AccountStatus>,
    contacts: List<ContactItem> = emptyList(),
    initialNumber: String = "",
    lastNumber: String = "",
    expandSignal: Int = 0,
    onDial: (String, Long?) -> String?,
    /** Long-pressing the call pill places a video call. */
    onDialVideo: ((String, Long?) -> String?)? = null,
    onDialVoicemail: ((Long?) -> Unit)? = null,
    onOpenAccounts: () -> Unit,
    onOpenSettings: () -> Unit,
    isDark: Boolean = false,
    onToggleDarkMode: () -> Unit = {},
    contactLookup: ContactLookupIndex? = null,
    onInitialNumberConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var number by rememberSaveable { mutableStateOf(initialNumber) }
    var dialpadExpanded by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(initialNumber) {
        if (initialNumber.isNotEmpty()) {
            number = initialNumber
            dialpadExpanded = true
            onInitialNumberConsumed()
        }
    }
    LaunchedEffect(expandSignal) {
        if (expandSignal > 0) {
            dialpadExpanded = true
        }
    }
    var menuExpanded by remember { mutableStateOf(false) }
    var showSupportDialog by remember { mutableStateOf(false) }
    var accountMenuExpanded by remember { mutableStateOf(false) }
    var clipboardMenuExpanded by remember { mutableStateOf(false) }
    var clipboardCandidate by remember { mutableStateOf("") }
    val readPasteCandidate = remember(context) {
        {
            val cm = context.getSystemService(ClipboardManager::class.java)
            val clipText = runCatching {
                cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
            }.getOrNull()
            extractDialableFromClipboard(clipText)
        }
    }

    val enabledAccounts = remember(accounts) { accounts.filter { it.enabled } }
    var selectedAccountId by rememberSaveable {
        mutableLongStateOf(enabledAccounts.firstOrNull()?.id ?: 0L)
    }
    LaunchedEffect(enabledAccounts) {
        if (enabledAccounts.none { it.id == selectedAccountId }) {
            selectedAccountId = enabledAccounts.firstOrNull()?.id ?: 0L
        }
    }
    val selectedAccount = remember(enabledAccounts, selectedAccountId) {
        enabledAccounts.firstOrNull { it.id == selectedAccountId } ?: enabledAccounts.firstOrNull()
    }

    // Fast synchronous lookup for typical phonebooks avoids double-recompose per keystroke;
    // large phonebooks (>150 contacts) keep background computation cleanly off the UI thread.
    val syncMatches = remember(number, contacts, isDark, contactLookup) {
        when {
            number.isEmpty() && contactLookup != null && contactLookup.contacts === contacts ->
                if (isDark) contactLookup.precomputedMatchesDark else contactLookup.precomputedMatchesLight
            contacts.size <= 150 -> SmartDial.search(contacts, number, isDark)
            else -> null
        }
    }
    var asyncMatches by remember { mutableStateOf<List<SmartDial.ContactMatch>>(emptyList()) }
    LaunchedEffect(number, contacts, isDark, contactLookup) {
        if (syncMatches == null) {
            asyncMatches = withContext(Dispatchers.Default) {
                SmartDial.search(contacts, number, isDark)
            }
        }
    }
    val matches = syncMatches ?: asyncMatches

    val regStatus = remember(accounts, statuses, isDark, selectedAccount) {
        GooglePhoneColors.getRegistrationUiStatus(accounts, statuses, isDark, selectedAccount?.id)
    }
    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    var dragAccumulator by remember { mutableFloatStateOf(0f) }

    // Collapse the dialpad into the floating dialpad icon as soon as the user scrolls suggestions.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling && dialpadExpanded) {
                dialpadExpanded = false
            }
            if (!scrolling) {
                dragAccumulator = 0f
            }
        }
    }
    val listNestedScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (dialpadExpanded && source == NestedScrollSource.UserInput && abs(available.y) > 2f) {
                    dragAccumulator += abs(available.y)
                    if (dragAccumulator >= 16f) {
                        dialpadExpanded = false
                        dragAccumulator = 0f
                    }
                }
                return Offset.Zero
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(GooglePhoneColors.background(isDark)),
    ) {
        // Top Area: Contacts / SmartDial Matches List (always full-height so Dialpad slide never relayouts LazyColumn)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp, bottom = 10.dp, start = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = when {
                        number.isNotEmpty() && matches.isEmpty() -> "Unsaved number"
                        number.isNotEmpty() -> "Suggestions (${matches.size})"
                        matches.isNotEmpty() -> "Quick contacts (${matches.size})"
                        else -> "All contacts"
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = GooglePhoneColors.textSecondary(isDark),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                // Registration / Active Line Selector Pill
                Box {
                    val lineLabel = if (enabledAccounts.size > 1 && selectedAccount != null) {
                        selectedAccount.title()
                    } else {
                        regStatus.label
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = regStatus.chipBg,
                        border = BorderStroke(1.dp, regStatus.dotColor.copy(alpha = 0.28f)),
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                if (enabledAccounts.size > 1) {
                                    accountMenuExpanded = true
                                } else {
                                    onOpenAccounts()
                                }
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(regStatus.dotColor),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = lineLabel,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = regStatus.textColor,
                            )
                        }
                    }
                    DropdownMenu(
                        expanded = accountMenuExpanded,
                        onDismissRequest = { accountMenuExpanded = false },
                        modifier = Modifier.background(GooglePhoneColors.menuBg(isDark)),
                    ) {
                        enabledAccounts.forEach { acc ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (acc.id == selectedAccount?.id) "✓ ${acc.title()}" else acc.title(),
                                        color = GooglePhoneColors.textPrimary(isDark),
                                    )
                                },
                                onClick = {
                                    selectedAccountId = acc.id
                                    accountMenuExpanded = false
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Manage accounts", color = GooglePhoneColors.highlight(isDark)) },
                            onClick = {
                                accountMenuExpanded = false
                                onOpenAccounts()
                            },
                        )
                    }
                }

                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(42.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "Options",
                            tint = GooglePhoneColors.textSecondary(isDark),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        modifier = Modifier.background(GooglePhoneColors.menuBg(isDark)),
                    ) {
                        DropdownMenuItem(
                            text = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Accounts", color = GooglePhoneColors.textPrimary(isDark))
                                    Spacer(Modifier.width(8.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(regStatus.dotColor),
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        text = regStatus.label,
                                        fontSize = 12.sp,
                                        color = regStatus.textColor,
                                    )
                                }
                            },
                            leadingIcon = {
                                Icon(Icons.Default.Person, contentDescription = null, tint = GooglePhoneColors.highlight(isDark))
                            },
                            onClick = {
                                menuExpanded = false
                                onOpenAccounts()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(if (isDark) "Light theme" else "Dark theme", color = GooglePhoneColors.textPrimary(isDark)) },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(if (isDark) R.drawable.ic_light_mode else R.drawable.ic_dark_mode),
                                    contentDescription = null,
                                    tint = GooglePhoneColors.highlight(isDark),
                                    modifier = Modifier.size(20.dp),
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onToggleDarkMode()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Settings", color = GooglePhoneColors.textPrimary(isDark)) },
                            leadingIcon = {
                                Icon(Icons.Default.Settings, contentDescription = null, tint = GooglePhoneColors.highlight(isDark))
                            },
                            onClick = {
                                menuExpanded = false
                                onOpenSettings()
                            },
                        )
                        SupportUsMenuItem(isDark = isDark) {
                            menuExpanded = false
                            showSupportDialog = true
                        }
                    }
                    if (showSupportDialog) {
                        SupportUsDialog(onDismiss = { showSupportDialog = false })
                    }
                }
            }

            // Compact typed-number filter chip shown when the user scrolled and collapsed the dialpad.
            AnimatedVisibility(
                visible = !dialpadExpanded && number.isNotEmpty(),
                enter = expandVertically(
                    animationSpec = tween(240, easing = FastOutSlowInEasing),
                ) + fadeIn(tween(220, delayMillis = 40, easing = FastOutSlowInEasing)),
                exit = shrinkVertically(
                    animationSpec = tween(200, easing = FastOutSlowInEasing),
                ) + fadeOut(tween(150, easing = FastOutSlowInEasing)),
            ) {
                val formattedChip = remember(number) {
                    PhoneUtils.formatAsYouType(number).ifEmpty { number }
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = GooglePhoneColors.surfaceElevated(isDark),
                    border = BorderStroke(1.dp, GooglePhoneColors.cardBorder(isDark)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .combinedClickable(
                            onClick = { dialpadExpanded = true },
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                dialpadExpanded = true
                                clipboardCandidate = readPasteCandidate()
                                clipboardMenuExpanded = true
                            },
                        ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_dialpad),
                            contentDescription = "Show Dialpad",
                            tint = GooglePhoneColors.highlight(isDark),
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = formattedChip,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = GooglePhoneColors.textPrimary(isDark),
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .clickable { number = "" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Clear number",
                                tint = GooglePhoneColors.textSecondary(isDark),
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(GooglePhoneColors.CallGreen)
                                .clickable {
                                    if (onDial(number, selectedAccount?.id) == null) {
                                        number = ""
                                        dialpadExpanded = true
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_call),
                                contentDescription = "Call $formattedChip",
                                tint = Color.White,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            if (number.isEmpty() && matches.isEmpty()) {
                EmptyContactsState(
                    isDark = isDark,
                    modifier = Modifier
                        .weight(1f)
                        .padding(bottom = if (dialpadExpanded) 350.dp else 0.dp),
                    onAddContact = {
                        runCatching {
                            val intent = Intent(Intent.ACTION_INSERT).apply {
                                type = ContactsContract.Contacts.CONTENT_TYPE
                            }
                            context.startActivity(intent)
                        }
                    },
                )
            } else if (number.isNotEmpty() && matches.isEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    UnsavedActionCard(
                        icon = {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Create new contact",
                                tint = GooglePhoneColors.highlight(isDark),
                                modifier = Modifier.size(22.dp),
                            )
                        },
                        title = "Create new contact",
                        isDark = isDark,
                        onClick = {
                            runCatching {
                                val intent = Intent(Intent.ACTION_INSERT).apply {
                                    type = ContactsContract.Contacts.CONTENT_TYPE
                                    putExtra(ContactsContract.Intents.Insert.PHONE, number)
                                }
                                context.startActivity(intent)
                            }
                        },
                    )
                    UnsavedActionCard(
                        icon = {
                            Icon(
                                imageVector = Icons.Default.Person,
                                contentDescription = "Add to a contact",
                                tint = GooglePhoneColors.highlight(isDark),
                                modifier = Modifier.size(22.dp),
                            )
                        },
                        title = "Add to a contact",
                        isDark = isDark,
                        onClick = {
                            runCatching {
                                val intent = Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
                                    type = ContactsContract.Contacts.CONTENT_ITEM_TYPE
                                    putExtra(ContactsContract.Intents.Insert.PHONE, number)
                                }
                                context.startActivity(intent)
                            }
                        },
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(listNestedScroll),
                    contentPadding = PaddingValues(bottom = if (dialpadExpanded) 388.dp else 92.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(
                        items = matches,
                        key = { "${it.contact.id}_${it.contact.name}_${it.contact.number}" },
                        contentType = { "dial_contact" },
                    ) { match ->
                        val contact = match.contact
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateItem(
                                    fadeInSpec = tween(180, easing = FastOutSlowInEasing),
                                    fadeOutSpec = tween(150),
                                    placementSpec = spring(dampingRatio = 0.86f, stiffness = 380f),
                                )
                                .clip(RoundedCornerShape(16.dp))
                                .clickable {
                                    number = PhoneUtils.cleanDialInput(contact.number)
                                    dialpadExpanded = true
                                },
                            shape = RoundedCornerShape(16.dp),
                            color = GooglePhoneColors.surfaceElevated(isDark),
                            border = BorderStroke(1.dp, GooglePhoneColors.cardBorder(isDark)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ContactAvatar(
                                    contact = contact,
                                    size = 42.dp,
                                )

                                Spacer(Modifier.width(14.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = match.highlightedName,
                                        fontSize = 15.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = GooglePhoneColors.textPrimary(isDark),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = match.highlightedNumber,
                                        fontSize = 13.sp,
                                        color = GooglePhoneColors.textSecondary(isDark),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                Spacer(Modifier.width(8.dp))

                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(GooglePhoneColors.chipBg(isDark))
                                        .clickable {
                                            if (onDial(contact.number, selectedAccount?.id) == null) {
                                                number = ""
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_call),
                                        contentDescription = "Call ${contact.name}",
                                        tint = GooglePhoneColors.CallGreen,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom Elevated Dialpad Sheet overlaid cleanly so GPU slideIn/slideOut runs without relayout jank
        AnimatedVisibility(
            visible = dialpadExpanded,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(
                initialOffsetY = { it },
                animationSpec = tween(280, easing = FastOutSlowInEasing),
            ) + fadeIn(tween(200, easing = FastOutSlowInEasing)),
            exit = slideOutVertically(
                targetOffsetY = { it },
                animationSpec = tween(250, easing = FastOutSlowInEasing),
            ) + fadeOut(tween(180, easing = FastOutSlowInEasing)),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
                color = GooglePhoneColors.surface(isDark),
                border = BorderStroke(1.dp, GooglePhoneColors.cardBorder(isDark)),
                shadowElevation = 12.dp,
            ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val displayNumber = remember(number) {
                    PhoneUtils.formatAsYouType(number).ifEmpty { number }
                }
                val numberFontSize = when {
                    displayNumber.length <= 9 -> 34.sp
                    displayNumber.length <= 13 -> 27.sp
                    displayNumber.length <= 16 -> 22.sp
                    displayNumber.length <= 20 -> 18.sp
                    else -> 15.sp
                }

                // Fixed-height Number Display Row (zero relayout jitter on digit input)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Spacer(Modifier.size(48.dp))

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(16.dp))
                            .semantics {
                                contentDescription = if (displayNumber.isEmpty()) "Enter a number" else displayNumber
                            }
                            .combinedClickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(bounded = true),
                                onClick = {
                                    if (number.isEmpty()) {
                                        val candidate = readPasteCandidate()
                                        if (candidate.isNotEmpty()) {
                                            clipboardCandidate = candidate
                                            clipboardMenuExpanded = true
                                        }
                                    }
                                },
                                onLongClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    clipboardCandidate = readPasteCandidate()
                                    clipboardMenuExpanded = true
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = displayNumber.ifEmpty { "Enter a number" },
                            fontSize = if (displayNumber.isEmpty()) 19.sp else numberFontSize,
                            fontWeight = if (displayNumber.isEmpty()) FontWeight.Normal else FontWeight.Medium,
                            color = if (displayNumber.isEmpty()) {
                                GooglePhoneColors.textSecondary(isDark).copy(alpha = 0.6f)
                            } else {
                                GooglePhoneColors.textPrimary(isDark)
                            },
                            textAlign = TextAlign.Center,
                            letterSpacing = if (displayNumber.isEmpty()) 0.sp else 0.5.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Clip,
                        )

                        DropdownMenu(
                            expanded = clipboardMenuExpanded,
                            onDismissRequest = { clipboardMenuExpanded = false },
                            modifier = Modifier.background(GooglePhoneColors.menuBg(isDark)),
                        ) {
                            val formattedCandidate = remember(clipboardCandidate) {
                                PhoneUtils.formatAsYouType(clipboardCandidate).ifEmpty { clipboardCandidate }
                            }
                            DropdownMenuItem(
                                enabled = clipboardCandidate.isNotEmpty(),
                                text = {
                                    Column {
                                        Text(
                                            text = "Paste",
                                            color = if (clipboardCandidate.isNotEmpty()) {
                                                GooglePhoneColors.textPrimary(isDark)
                                            } else {
                                                GooglePhoneColors.textSecondary(isDark).copy(alpha = 0.5f)
                                            },
                                            fontWeight = FontWeight.Medium,
                                        )
                                        if (formattedCandidate.isNotEmpty()) {
                                            Text(
                                                text = formattedCandidate,
                                                fontSize = 12.sp,
                                                color = GooglePhoneColors.highlight(isDark),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    if (clipboardCandidate.isNotEmpty()) {
                                        number = clipboardCandidate
                                    }
                                    clipboardMenuExpanded = false
                                },
                            )
                            if (number.isNotEmpty()) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "Copy",
                                            color = GooglePhoneColors.textPrimary(isDark),
                                            fontWeight = FontWeight.Medium,
                                        )
                                    },
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        cm?.setPrimaryClip(ClipData.newPlainText("Phone number", number))
                                        clipboardMenuExpanded = false
                                    },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "Clear",
                                            color = GooglePhoneColors.textSecondary(isDark),
                                        )
                                    },
                                    onClick = {
                                        number = ""
                                        clipboardMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }

                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        androidx.compose.animation.AnimatedVisibility(
                            visible = number.isNotEmpty(),
                            enter = fadeIn(tween(90)) + scaleIn(initialScale = 0.8f, animationSpec = tween(90)),
                            exit = fadeOut(tween(80)) + scaleOut(targetScale = 0.8f, animationSpec = tween(80)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .combinedClickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = ripple(bounded = true),
                                        onClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            number = number.dropLast(1)
                                        },
                                        onLongClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            number = ""
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_backspace),
                                    contentDescription = "Backspace",
                                    tint = GooglePhoneColors.textSecondary(isDark),
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))

                // 3x4 Keypad Grid with 120Hz RenderThread Ripple (stable callbacks skip recomposing unchanged keys)
                val selectedAccId = selectedAccount?.id
                DialpadGridSection(
                    isDark = isDark,
                    onDigitClick = remember { { digit -> number += digit } },
                    onLongZero = remember {
                        {
                            when {
                                number.isEmpty() -> number = "+"
                                number == "0" -> number = "+"
                                number.last() == '*' || number.last() == '#' -> number += "+"
                            }
                        }
                    },
                    onLongOne = remember(onDialVoicemail, selectedAccId) {
                        onDialVoicemail?.let { vm -> { vm(selectedAccId) } }
                    },
                )

                Spacer(Modifier.height(10.dp))

                // Centered compact Call Action Pill
                val canPressCall = number.isNotBlank() || lastNumber.isNotBlank()
                val callInteraction = remember { MutableInteractionSource() }
                val callPressed by callInteraction.collectIsPressedAsState()
                val callScale by animateFloatAsState(
                    targetValue = if (callPressed && canPressCall) 0.94f else 1f,
                    animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                    label = "callScale",
                )
                val callBtnBg by animateColorAsState(
                    targetValue = if (canPressCall) GooglePhoneColors.CallGreen else GooglePhoneColors.CallGreen.copy(alpha = 0.45f),
                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                    label = "callBtnBg",
                )
                Surface(
                    shape = RoundedCornerShape(23.dp),
                    color = callBtnBg,
                    border = if (canPressCall) BorderStroke(1.dp, Color(0x30FFFFFF)) else null,
                    shadowElevation = if (canPressCall) 5.dp else 0.dp,
                    modifier = Modifier
                        .width(152.dp)
                        .height(46.dp)
                        .graphicsLayer {
                            scaleX = callScale
                            scaleY = callScale
                        }
                        .clip(RoundedCornerShape(23.dp))
                        .combinedClickable(
                            interactionSource = callInteraction,
                            indication = ripple(bounded = true, color = Color.White),
                            enabled = canPressCall,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                val target = number.ifBlank { lastNumber }
                                if (target.isNotBlank()) {
                                    if (onDial(target, selectedAccount?.id) == null) {
                                        number = ""
                                    }
                                }
                            },
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                val target = number.ifBlank { lastNumber }
                                val dialVideo = onDialVideo
                                if (target.isNotBlank() && dialVideo != null) {
                                    if (dialVideo(target, selectedAccount?.id) == null) {
                                        number = ""
                                    }
                                } else if (target.isNotBlank()) {
                                    if (onDial(target, selectedAccount?.id) == null) {
                                        number = ""
                                    }
                                }
                            },
                        ),
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_call),
                            contentDescription = "Call",
                            tint = Color.White,
                            modifier = Modifier.size(19.dp),
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = "Call",
                            color = Color.White,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "· hold for video",
                            color = Color(0xCCFFFFFF),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
        }

        // Same bottom-end Dialpad icon as Contacts & Recents when the keypad is collapsed
        AnimatedVisibility(
            visible = !dialpadExpanded,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 20.dp, bottom = 22.dp),
            enter = fadeIn(tween(240, delayMillis = 60, easing = FastOutSlowInEasing)) +
                scaleIn(initialScale = 0.65f, animationSpec = spring(dampingRatio = 0.78f, stiffness = 380f)),
            exit = fadeOut(tween(140, easing = FastOutSlowInEasing)) +
                scaleOut(targetScale = 0.70f, animationSpec = tween(160, easing = FastOutSlowInEasing)),
        ) {
            FloatingActionButton(
                onClick = { dialpadExpanded = true },
                containerColor = GooglePhoneColors.fabContainer(isDark),
                contentColor = GooglePhoneColors.fabContent(isDark),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.size(56.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_dialpad),
                    contentDescription = "Open Dialpad",
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

/**
 * Friendly placeholder shown on the dialer when the phonebook is empty,
 * so the main screen never looks like a blank page above the keypad.
 */
@Composable
private fun EmptyContactsState(
    isDark: Boolean,
    onAddContact: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(84.dp)
                .clip(CircleShape)
                .background(GooglePhoneColors.chipBg(isDark)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_person),
                contentDescription = null,
                tint = GooglePhoneColors.highlight(isDark),
                modifier = Modifier.size(38.dp),
            )
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = "No contacts yet",
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = GooglePhoneColors.textPrimary(isDark),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Contacts you save on this device show up here,\nwith one-tap calling right from the keypad.",
            fontSize = 13.5.sp,
            lineHeight = 19.sp,
            color = GooglePhoneColors.textSecondary(isDark),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = GooglePhoneColors.chipSelectedBg(isDark),
            border = BorderStroke(1.dp, GooglePhoneColors.highlight(isDark).copy(alpha = 0.35f)),
            modifier = Modifier
                .clip(RoundedCornerShape(22.dp))
                .clickable(onClick = onAddContact),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = null,
                    tint = GooglePhoneColors.highlight(isDark),
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Add a contact",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = GooglePhoneColors.highlight(isDark),
                )
            }
        }
    }
}

@Composable
private fun UnsavedActionCard(
    icon: @Composable () -> Unit,
    title: String,
    isDark: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = GooglePhoneColors.surfaceElevated(isDark),
        border = BorderStroke(1.dp, GooglePhoneColors.cardBorder(isDark)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(GooglePhoneColors.chipBg(isDark)),
                contentAlignment = Alignment.Center,
            ) {
                icon()
            }
            Spacer(Modifier.width(14.dp))
            Text(
                text = title,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Medium,
                color = GooglePhoneColors.highlight(isDark),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GooglePillKey(
    digit: String,
    subtext: String,
    modifier: Modifier = Modifier,
    onPress: () -> Unit,
    onLongPress: (() -> Unit)? = null,
    isDark: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val rippleColor = remember(isDark) { GooglePhoneColors.highlight(isDark).copy(alpha = 0.35f) }
    val pressed by interactionSource.collectIsPressedAsState()
    val keyScale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        label = "keyScale",
    )
    val keyBg by animateColorAsState(
        targetValue = if (pressed) GooglePhoneColors.keyPressedBg(isDark) else GooglePhoneColors.keyBg(isDark),
        animationSpec = tween(110, easing = FastOutSlowInEasing),
        label = "keyBg",
    )

    Box(
        modifier = modifier
            .height(54.dp)
            .graphicsLayer {
                scaleX = keyScale
                scaleY = keyScale
            }
            .clip(RoundedCornerShape(27.dp))
            .background(keyBg)
            .border(1.dp, GooglePhoneColors.keyBorder(isDark), RoundedCornerShape(27.dp))
            .combinedClickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = true, color = rippleColor),
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onPress()
                },
                onLongClick = onLongPress?.let { lp ->
                    {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        lp()
                    }
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = digit,
                fontSize = 24.sp,
                fontWeight = FontWeight.Normal,
                color = GooglePhoneColors.textPrimary(isDark),
                lineHeight = 26.sp,
            )
            if (subtext.isNotEmpty()) {
                Text(
                    text = subtext,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isDark) GooglePhoneColors.highlight(isDark) else GooglePhoneColors.TextMuted,
                    letterSpacing = 1.sp,
                )
            }
        }
    }
}

@Composable
private fun DialpadGridSection(
    isDark: Boolean,
    onDigitClick: (String) -> Unit,
    onLongZero: () -> Unit,
    onLongOne: (() -> Unit)?,
) {
    DialpadGrid.forEach { row ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            row.forEach { (digit, letters) ->
                GooglePillKey(
                    digit = digit,
                    subtext = letters,
                    modifier = Modifier.weight(1f),
                    onPress = remember(onDigitClick, digit) { { onDigitClick(digit) } },
                    onLongPress = when (digit) {
                        "0" -> onLongZero
                        "1" -> onLongOne
                        else -> null
                    },
                    isDark = isDark,
                )
            }
        }
    }
}
