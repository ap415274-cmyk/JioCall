package com.pp.jiocall.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.IpVersion
import com.pp.jiocall.data.SrtpMode
import com.pp.jiocall.data.Transport
import com.pp.jiocall.sip.AccountStatus
import com.pp.jiocall.sip.RegState

/** Carriers with no automatic provisioning: the user fetches the SIP
 *  credentials from the ONT's web page once and enters them by hand. */
enum class Isp(val title: String, val short: String, val realmHint: String) {
    AIRTEL("Airtel Xstream Fiber", "Airtel", "<circle>.ims.airtel.in"),
    BSNL("BSNL Bharat Fibre", "BSNL", "<circle>.ftth.ims.bsnl.in"),
    OTHER("Any other fiber / PBX", "Other", "your provider's SIP domain");

    /** A fresh account for this carrier: plain manual entry over UDP, which
     *  is what Airtel / BSNL speak (PCMA audio — put PCMA first in Settings). */
    fun preset(): Account = Account(
        label = when (this) {
            AIRTEL -> "Airtel Fiber"
            BSNL -> "BSNL Fiber"
            OTHER -> "SIP"
        },
        transport = Transport.UDP,
    )
}

@Composable
fun AccountsScreen(
    accounts: List<Account>,
    statuses: Map<Long, AccountStatus>,
    onAdd: () -> Unit,
    onConnect: () -> Unit,
    onAddIsp: (Isp) -> Unit,
    onEdit: (Account) -> Unit,
    onToggle: (Account, Boolean) -> Unit,
    onDelete: (Account) -> Unit,
    onRenew: ((Account) -> Unit)? = null,
    onBack: (() -> Unit)? = null,
) {
    var help by remember { mutableStateOf<Isp?>(null) }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp),
        ) {
            ScreenHeader("Accounts", onBack = onBack) {
            IconButton(onClick = onAdd) {
                Icon(Icons.Default.Add, contentDescription = "Add account")
            }
        }

        if (accounts.isEmpty()) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("No accounts yet", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Connect a JioFiber or AirFiber router to get this device's SIP credentials, or add any SIP account by hand.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        accounts.forEach { account ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clickable { onEdit(account) },
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            account.title(),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            listOf(account.number(), account.host())
                                .filter { it.isNotBlank() }
                                .joinToString("  ·  "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        StatusLine(statuses[account.id])
                        if (account.provisioning != null) {
                            Text(
                                "JioFiber/AirFiber · ${account.provisioning.mode.label}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            val status = statuses[account.id]
                            if (status?.state == RegState.FAILED && onRenew != null) {
                                Spacer(Modifier.height(4.dp))
                                OutlinedButton(onClick = { onRenew(account) }) {
                                    Text("Refresh credentials", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                    Switch(
                        checked = account.enabled,
                        onCheckedChange = { onToggle(account, it) },
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
            Text("Connect JioFiber / AirFiber (auto)")
        }
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = onAdd, modifier = Modifier.fillMaxWidth()) {
            Text("Add SIP account by hand")
        }
        Hint("Router accounts get their server, user and password from the router; the fields stay locked in the editor.")

        Spacer(Modifier.height(16.dp))
        SectionTitle("Airtel · BSNL · other fiber")
        Hint(
            "These carriers have no auto-setup. Tap yours to see how to copy the SIP " +
                "details out of your ONT (ask AI or YouTube for a walkthrough of your ONT " +
                "model), then fill them in and your calls start.",
        )
        Spacer(Modifier.height(6.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Isp.entries.forEach { isp ->
                OutlinedButton(
                    onClick = { help = isp },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(isp.short, maxLines = 1)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
    }

    help?.let { isp ->
        IspHelpDialog(
            isp = isp,
            onAdd = {
                help = null
                onAddIsp(isp)
            },
            onDismiss = { help = null },
        )
    }
}

/** One-time guide for a carrier with no auto-provisioning, then hands the
 *  user a pre-filled account editor. */
@Composable
private fun IspHelpDialog(isp: Isp, onAdd: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(isp.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "JioCall can't read these automatically — copy the SIP details from " +
                        "your ONT once, then paste them in:",
                    style = MaterialTheme.typography.bodyMedium,
                )
                IspStep("1", "Connect your phone to this fiber's Wi-Fi (same network as the ONT).")
                IspStep(
                    "2",
                    "In a browser open your ONT's page — usually 192.168.1.1 or 192.168.100.1 " +
                        "(login is printed on the sticker).",
                )
                IspStep(
                    "3",
                    "Open the Voice / VoIP / SIP tab and copy: Server (proxy), Username, " +
                        "Password and Realm/Domain.",
                )
                IspStep(
                    "4",
                    "Stuck? Ask AI, or search YouTube for \"<your ONT model> VoIP SIP " +
                        "settings\" — every model has a walkthrough.",
                )
                IspStep(
                    "5",
                    "No password shown? It's not in the ONT — ask your ISP " +
                        "(Airtel 121, BSNL 1500 / your LCO).",
                )
                IspStep(
                    "6",
                    "Realm is usually ${isp.realmHint}. Afterwards put PCMA (G.711 A-law) " +
                        "first in Settings → Codecs — these carriers don't use AMR.",
                )
            }
        },
        confirmButton = {
            Button(onClick = onAdd) { Text("Add SIP account by hand") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun IspStep(n: String, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            n,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(end = 8.dp),
        )
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun AccountEditorScreen(
    original: Account,
    isNew: Boolean,
    status: AccountStatus?,
    routerNote: String?,
    onSave: (Account) -> Unit,
    onDelete: (Account) -> Unit,
    onRenew: (Account) -> Unit,
    onBack: () -> Unit,
    onClearRouterNote: () -> Unit,
) {
    val locked = original.provisioning != null
    var label by rememberSaveable(original.id) { mutableStateOf(original.label) }
    var displayName by rememberSaveable(original.id) { mutableStateOf(original.displayName) }
    var username by rememberSaveable(original.id) { mutableStateOf(original.username) }
    var authId by rememberSaveable(original.id) { mutableStateOf(original.authId) }
    var password by rememberSaveable(original.id) { mutableStateOf(original.password) }
    var server by rememberSaveable(original.id) { mutableStateOf(original.server) }
    var proxy by rememberSaveable(original.id) { mutableStateOf(original.proxy) }
    var domain by rememberSaveable(original.id) { mutableStateOf(original.domain) }
    var transportName by rememberSaveable(original.id) { mutableStateOf(original.transport.name) }
    val transport = runCatching { Transport.valueOf(transportName) }.getOrDefault(original.transport)
    var dialingPrefix by rememberSaveable(original.id) { mutableStateOf(original.dialingPrefix) }
    var dialPlan by rememberSaveable(original.id) { mutableStateOf(original.dialPlan) }
    var voicemail by rememberSaveable(original.id) { mutableStateOf(original.voicemailNumber) }
    var publicAddr by rememberSaveable(original.id) { mutableStateOf(original.publicAddr) }
    var hideCid by rememberSaveable(original.id) { mutableStateOf(original.hideCid) }
    var registerRefresh by rememberSaveable(original.id) {
        // Jio accounts register every 300 s. Older accounts were saved with 3600,
        // which the registrar never grants anyway, so show the real default.
        val shown = if (original.isJio() && original.registerRefresh > 300) 300 else original.registerRefresh
        mutableStateOf(shown.toString())
    }
    var keepAlive by rememberSaveable(original.id) { mutableStateOf(original.keepAlive.toString()) }
    var srtpName by rememberSaveable(original.id) { mutableStateOf(original.srtp.name) }
    var ice by rememberSaveable(original.id) { mutableStateOf(original.ice) }
    var ipVersionName by rememberSaveable(original.id) { mutableStateOf(original.ipVersion.name) }
    var initialAuth by rememberSaveable(original.id) { mutableStateOf(original.initialAuth) }
    var numberUri by rememberSaveable(original.id) { mutableStateOf(original.numberUri) }
    var headers by rememberSaveable(original.id) { mutableStateOf(original.headers) }
    var allowRewrite by rememberSaveable(original.id) { mutableStateOf(original.allowRewrite) }
    var enabled by rememberSaveable(original.id) { mutableStateOf(original.enabled) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showHideCidDialog by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(
        locked,
        original.username,
        original.authId,
        original.password,
        original.server,
        original.proxy,
        original.domain,
        original.transport,
    ) {
        if (locked) {
            username = original.username
            authId = original.authId
            password = original.password
            server = original.server
            proxy = original.proxy
            domain = original.domain
            transportName = original.transport.name
        }
    }

    fun collect(): Account = original.copy(
        label = label.trim(),
        displayName = displayName,
        username = if (locked) original.username else username.trim(),
        authId = if (locked) original.authId else authId.trim(),
        password = if (locked) original.password else password,
        server = if (locked) original.server else server.trim(),
        proxy = if (locked) original.proxy else proxy.trim(),
        domain = if (locked) original.domain else domain.trim(),
        transport = if (locked) original.transport else transport,
        dialingPrefix = dialingPrefix,
        dialPlan = dialPlan,
        voicemailNumber = voicemail.trim(),
        publicAddr = publicAddr.trim(),
        hideCid = hideCid,
        // Jio accounts are kept at 300 s; other manual accounts may use up to 3600.
        registerRefresh = registerRefresh.toIntOrNull()?.coerceIn(60, if (original.isJio()) 300 else 3_600) ?: 300,
        keepAlive = keepAlive.toIntOrNull()?.coerceIn(0, 3_600) ?: 15,
        srtp = SrtpMode.entries.firstOrNull { it.name == srtpName } ?: original.srtp,
        ice = ice,
        ipVersion = IpVersion.entries.firstOrNull { it.name == ipVersionName } ?: original.ipVersion,
        initialAuth = initialAuth,
        numberUri = numberUri.trim(),
        headers = headers.trim(),
        allowRewrite = allowRewrite,
        enabled = enabled,
    )

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("Delete account?") },
            text = { Text("Remove \"${original.title()}\" from this device? This stops incoming calls for this account.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        onDelete(original)
                    },
                ) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (showHideCidDialog) {
        AlertDialog(
            onDismissRequest = { showHideCidDialog = false },
            title = { Text("Turn on anonymous caller ID?") },
            text = {
                Text(
                    "Many calls may fail if the server does not support hiding the caller ID. " +
                        "Jio does not fully support it, so most calls may show a 404 error " +
                        "or may not connect while this is on.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        hideCid = true
                        showHideCidDialog = false
                    },
                ) { Text("Turn on anyway") }
            },
            dismissButton = {
                TextButton(onClick = { showHideCidDialog = false }) { Text("Cancel") }
            },
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp),
        ) {
            ScreenHeader(if (isNew) "New account" else "Edit account", onBack = onBack) {
            if (!isNew) {
                IconButton(onClick = { showDeleteDialog = true }) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete account")
                }
            }
        }

        StatusLine(status)

        if (locked) {
            Card(Modifier.padding(top = 8.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Text(
                        "Set up from ${original.provisioning?.router}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Hint(
                        "The router decides the server, user, password and transport. " +
                            (if (original.provisioning?.mode == com.pp.jiocall.data.JioMode.TEMPORARY) {
                                "Temporary credentials expire; they can be renewed here."
                            } else {
                                "Permanent credentials stay until the device is removed from the router."
                            }),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { onRenew(original) }) { Text("Get new credentials") }
                    routerNote?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            if (routerNote != null) {
                TextButton(onClick = onClearRouterNote) { Text("Dismiss") }
            }
        }

        SectionTitle("Name")
        FieldGroup {
            Field(label, { label = it }, "Label", "e.g. Home")
            Field(displayName, { displayName = it }, "Display name", "Shown to people you call")
        }

        SectionTitle("Sign-in")
        FieldGroup {
            Field(username, { username = it; errorMessage = null }, "Username", "+91… or 1001", enabled = !locked)
            Field(authId, { authId = it }, "Authentication ID", "If different from the username", enabled = !locked)
            Field(password, { password = it }, "Password", password = true, enabled = !locked)
            Field(server, { server = it; errorMessage = null }, "Registrar", "host or host:port", enabled = !locked)
            Field(proxy, { proxy = it }, "Outbound proxy", "host:port, optional", enabled = !locked)
            Field(domain, { domain = it; errorMessage = null }, "Domain", "For numbers without a host", enabled = !locked)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Transport.entries.forEach { option ->
                    if (option == transport) {
                        Button(
                            onClick = { transportName = option.name },
                            enabled = !locked,
                            modifier = Modifier.weight(1f),
                        ) { Text(option.label, maxLines = 1) }
                    } else {
                        OutlinedButton(
                            onClick = { transportName = option.name },
                            enabled = !locked,
                            modifier = Modifier.weight(1f),
                        ) { Text(option.label, maxLines = 1) }
                    }
                }
            }
            if (locked) Hint("Locked: the router set these.")
        }

        SectionTitle("Registration")
        FieldGroup {
            Field(registerRefresh, { registerRefresh = it.filter(Char::isDigit) }, "Refresh (seconds)", keyboardType = KeyboardType.Number)
            Field(keepAlive, { keepAlive = it.filter(Char::isDigit) }, "Keep-alive (seconds, 0 off)", keyboardType = KeyboardType.Number)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Enabled", style = MaterialTheme.typography.bodyLarge)
                    Hint("Register and receive calls")
                }
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
        }

        SectionTitle("Media & Security")
        FieldGroup {
            ChoiceField(
                label = "SRTP encryption",
                current = SrtpMode.entries.firstOrNull { it.name == srtpName }?.label.orEmpty(),
                options = SrtpMode.entries.map { it.label to it.name },
            ) { srtpName = it }
            FieldGroup {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("ICE", style = MaterialTheme.typography.bodyLarge)
                        Hint("Find a working media path. Needs STUN servers in Settings")
                    }
                    Switch(checked = ice, onCheckedChange = { ice = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("Rewrite NAT addresses", style = MaterialTheme.typography.bodyLarge)
                        Hint("Rewrite Via, Contact and SDP with the address the server sees")
                    }
                    Switch(checked = allowRewrite, onCheckedChange = { allowRewrite = it })
                }
            }
            Hint("Jio accounts work best with SRTP off and these switches unchanged.")
        }

        SectionTitle("Advanced")
        FieldGroup {
            ChoiceField(
                label = "IP version",
                current = IpVersion.entries.firstOrNull { it.name == ipVersionName }?.label.orEmpty(),
                options = IpVersion.entries.map { it.label to it.name },
            ) { ipVersionName = it }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Empty initial auth header", style = MaterialTheme.typography.bodyLarge)
                    Hint("Some IMS servers want an Authorization header before they challenge")
                }
                Switch(checked = initialAuth, onCheckedChange = { initialAuth = it })
            }
            Field(
                numberUri,
                { numberUri = it },
                "Number URI template",
                "sip:{number};user=phone@{domain}",
            )
            OutlinedTextField(
                value = headers,
                onValueChange = { headers = it },
                label = { Text("Custom headers") },
                placeholder = { Text("Name: Value, one per line") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
            Hint("The template fills {number} and {domain}. Custom headers go on REGISTER and outgoing INVITE.")
        }

        SectionTitle("Calling")
        FieldGroup {
            Field(dialingPrefix, { dialingPrefix = it }, "Dialling prefix", "Added to every number")
            Field(dialPlan, { dialPlan = it }, "Dial plan", "pattern=>replacement, | separated")
            Field(voicemail, { voicemail = it }, "Voicemail number", "Optional")
            Field(publicAddr, { publicAddr = it }, "Public address", "Address to advertise in SDP")
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Hide caller ID", style = MaterialTheme.typography.bodyLarge)
                    Hint("Sends an anonymous From and Privacy: id")
                }
                Switch(
                    checked = hideCid,
                    onCheckedChange = { want ->
                        if (want) {
                            // Turning it on needs a warning: many servers (Jio) do not
                            // fully support it and calls may fail.
                            showHideCidDialog = true
                        } else {
                            hideCid = false
                        }
                    },
                )
            }
        }

        errorMessage?.let { msg ->
            Spacer(Modifier.height(10.dp))
            Text(
                text = msg,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Spacer(Modifier.height(20.dp))
        Button(
            onClick = {
                val candidate = collect()
                if (!locked && (candidate.username.isBlank() || (candidate.server.isBlank() && candidate.domain.isBlank()))) {
                    errorMessage = "Username and Registrar (or Domain) are required."
                } else {
                    errorMessage = null
                    onSave(candidate)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (isNew) "Save account" else "Save changes") }
        Spacer(Modifier.height(6.dp))
        if (!isNew) {
            TextButton(onClick = { showDeleteDialog = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Delete this account", color = MaterialTheme.colorScheme.error)
            }
        }
        Spacer(Modifier.height(24.dp))
    }
    }
}

/** Button that opens a small menu, used for the account's enum settings. */
@Composable
private fun ChoiceField(
    label: String,
    current: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text("$label: $current", maxLines = 1)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (text, value) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        expanded = false
                        onSelect(value)
                    },
                )
            }
        }
    }
}

