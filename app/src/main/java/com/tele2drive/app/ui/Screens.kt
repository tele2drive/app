package com.tele2drive.app.ui

import android.content.IntentSender
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tele2drive.app.Config
import com.tele2drive.app.Step
import com.tele2drive.app.T2DViewModel
import com.tele2drive.app.Transfer
import com.tele2drive.app.UiState
import com.tele2drive.app.data.Entry
import com.tele2drive.app.media.MediaPerms
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AppRoot(vm: T2DViewModel) {
    val s by vm.ui.collectAsState()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(s.error) { s.error?.let { snack.showSnackbar(it) } }

    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }
    LaunchedEffect(s.deleteRequest) {
        s.deleteRequest?.let {
            deleteLauncher.launch(IntentSenderRequest.Builder(it).build())
            vm.clearDeleteRequest()
        }
    }

    if (s.showConsent) {
        RemoveOriginalsDialog(onYes = { vm.answerConsent(true) }, onNo = { vm.answerConsent(false) })
    }

    if (s.step == Step.Home) {
        MainScreen(s, vm, snack)
    } else {
        AuthScreen(s, vm, snack)
    }
}

// ---------- login flow ----------

@Composable
private fun AuthScreen(s: UiState, vm: T2DViewModel, snack: SnackbarHostState) {
    Scaffold(
        topBar = { TopAppBar(title = { Text("Tele2Drive", fontWeight = FontWeight.SemiBold) }) },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (s.step) {
                Step.Loading -> LoadingScreen(s.status)
                Step.Phone -> PhoneScreen { vm.submitPhone(it) }
                Step.Code -> SecretScreen(
                    title = "Enter the code",
                    body = "Telegram sent a login code to your other devices or to your SMS.",
                    label = "Login code",
                    keyboard = KeyboardType.Number,
                    action = "Continue",
                    onSubmit = { vm.submitCode(it) },
                )
                Step.TgPassword -> SecretScreen(
                    title = "Two-step verification",
                    body = "Enter your Telegram cloud password.",
                    label = "Telegram password",
                    keyboard = KeyboardType.Password,
                    action = "Continue",
                    onSubmit = { vm.submitTgPassword(it) },
                )
                Step.Setup -> SetupScreen { pw, confirm, hint -> vm.submitSetup(pw, confirm, hint) }
                Step.Unlock -> UnlockScreen(s.hint) { vm.unlock(it) }
                Step.Home -> Unit
            }
        }
    }
}

// ---------- main app (bottom navigation) ----------

@Composable
private fun MainScreen(s: UiState, vm: T2DViewModel, snack: SnackbarHostState) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val labels = listOf("Drive", "Downloaded", "Transfers", "Settings")
    val icons = listOf(Icons.Filled.Home, Icons.Filled.Check, Icons.Filled.Refresh, Icons.Filled.Settings)

    Scaffold(
        topBar = { TopAppBar(title = { Text(labels[tab], fontWeight = FontWeight.SemiBold) }) },
        bottomBar = {
            NavigationBar {
                labels.forEachIndexed { i, label ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(icons[i], contentDescription = label) },
                        label = { Text(label) },
                    )
                }
            }
        },
        floatingActionButton = {
            if (tab == 0) {
                ExtendedFloatingActionButton(
                    onClick = { vm.startBackup() },
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text(if (s.running) "Backing up…" else "Back up") },
                )
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> DriveTab(s) { vm.restore(listOf(it)) }
                1 -> DownloadedTab(s) { vm.restore(s.archive) }
                2 -> TransfersTab(s)
                else -> SettingsTab(s) { vm.setRemoveOriginals(it) }
            }
        }
    }
}

// ---------- Drive ----------

@Composable
private fun DriveTab(s: UiState, onRestore: (Entry) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    val filters = listOf("All", "Photos", "Videos", "Documents")

    val shown = s.archive.filter { e ->
        (filter == 0 || kindOf(e.mime) == filter) &&
            (query.isBlank() || e.name.contains(query, ignoreCase = true))
    }

    LazyColumn(
        contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Your archive", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = { searching = !searching }) {
                    Icon(Icons.Filled.Search, contentDescription = "Search")
                }
            }
        }
        if (searching) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text("Search by name") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                filters.forEachIndexed { i, label ->
                    FilterChip(selected = filter == i, onClick = { filter = i }, label = { Text(label) })
                }
            }
        }
        item { StorageCard(s.archive) }

        if (shown.isEmpty()) {
            item {
                EmptyState(
                    title = if (s.archive.isEmpty()) "Nothing archived yet" else "No matches",
                    body = if (s.archive.isEmpty()) "Tap Back up to encrypt your photos and videos into the T2D channel." else "Try another filter or search.",
                )
            }
        }
        items(shown, key = { it.mediaId }) { e -> FileRow(e, onRestore) }
    }
}

@Composable
private fun StorageCard(list: List<Entry>) {
    val total = list.sumOf { it.size }
    val photo = list.filter { kindOf(it.mime) == 1 }.sumOf { it.size }
    val video = list.filter { kindOf(it.mime) == 2 }.sumOf { it.size }
    val other = total - photo - video
    val cs = MaterialTheme.colorScheme

    Card(colors = CardDefaults.cardColors(containerColor = cs.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "${sizeText(total)} in Telegram · ${list.size} files",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))) {
                if (total > 0) {
                    if (photo > 0) Box(Modifier.weight(photo.toFloat()).fillMaxHeight().background(cs.primary))
                    if (video > 0) Box(Modifier.weight(video.toFloat()).fillMaxHeight().background(cs.tertiary))
                    if (other > 0) Box(Modifier.weight(other.toFloat()).fillMaxHeight().background(cs.secondary))
                } else {
                    Box(Modifier.fillMaxSize().background(cs.outlineVariant))
                }
            }
            Text(
                "Photos ${sizeText(photo)} · Videos ${sizeText(video)} · Other ${sizeText(other)}",
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FileRow(e: Entry, onRestore: (Entry) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    val (tileColor, tileText) = when (kindOf(e.mime)) {
        1 -> cs.primaryContainer to "PHOTO"
        2 -> cs.tertiaryContainer to "VIDEO"
        else -> cs.secondaryContainer to "FILE"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(tileColor),
            contentAlignment = Alignment.Center,
        ) {
            Text(tileText, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(e.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(sizeText(e.size), dateText(e.date)).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
            )
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Restore to Downloads") },
                    onClick = { menu = false; onRestore(e) },
                )
            }
        }
    }
}

// ---------- Downloaded ----------

@Composable
private fun DownloadedTab(s: UiState, onRestoreAll: () -> Unit) {
    LazyColumn(
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            PrimaryButton(
                "Restore all archived (${s.archive.size})",
                enabled = s.archive.isNotEmpty() && !s.restoring,
                onClick = onRestoreAll,
            )
        }
        if (s.downloaded.isEmpty()) {
            item {
                EmptyState(
                    title = "Nothing downloaded yet",
                    body = "Restored files are saved to Downloads/Tele2Drive and listed here.",
                )
            }
        }
        items(s.downloaded) { name ->
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

// ---------- Transfers ----------

@Composable
private fun TransfersTab(s: UiState) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val list = s.transfers.filter { it.upload == (tab == 0) }

    LazyColumn(
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            SecondaryTabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Upload") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Download") })
            }
        }
        if (list.isEmpty()) {
            item {
                EmptyState(
                    title = "Nothing here right now",
                    body = "Uploads and downloads show up here while they run.",
                )
            }
        }
        items(list, key = { it.id }) { t -> TransferRow(t) }
    }
}

@Composable
private fun TransferRow(t: Transfer) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            LinearProgressIndicator(progress = { t.progress }, modifier = Modifier.fillMaxWidth())
            Text(
                when {
                    t.error != null -> t.error
                    t.done -> "Done"
                    else -> "${(t.progress * 100).toInt()}%"
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (t.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------- Settings ----------

@Composable
private fun SettingsTab(s: UiState, onRemoveToggle: (Boolean) -> Unit) {
    LazyColumn(
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        s.phone.takeLast(1).ifBlank { "T" },
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(s.phone.ifBlank { "Account" }, style = MaterialTheme.typography.titleMedium)
                Text("Connected to Telegram", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item { SectionTitle("Vault") }
        item { SettingRow("Telegram channel", "${Config.CHANNEL_TITLE} · private") }
        item { SettingRow("Password hint", s.hint.ifBlank { "Not set" }) }
        item { SectionTitle("Backup") }
        item {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Remove originals after upload", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Asks for confirmation when you turn it on",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = s.removeOriginals, onCheckedChange = onRemoveToggle)
                }
            }
        }
        item { SectionTitle("About") }
        item { SettingRow("Version", "0.1.0") }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp),
    )
}

@Composable
private fun SettingRow(title: String, value: String) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---------- dialogs ----------

@Composable
private fun RemoveOriginalsDialog(onYes: () -> Unit, onNo: () -> Unit) {
    var agreed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = {}, // the user must answer
        title = { Text("Remove original files?") },
        text = {
            Column {
                Text(
                    "Do you want to remove original files from your device? " +
                        "This action is not recoverable unless you download file again."
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Checkbox(checked = agreed, onCheckedChange = { agreed = it })
                    Text("I agree")
                }
            }
        },
        confirmButton = { Button(onClick = onYes, enabled = agreed) { Text("Yes, I am sure") } },
        dismissButton = { OutlinedButton(onClick = onNo) { Text("No, keep it") } },
    )
}

// ---------- login screens ----------

@Composable
private fun Header(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun LoadingScreen(status: String) {
    Column(
        Modifier.fillMaxWidth().padding(top = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CircularProgressIndicator()
        Text(status, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun PhoneScreen(onSubmit: (String) -> Unit) {
    var phone by rememberSaveable { mutableStateOf("+") }
    Header("Log in to Telegram", "Use the phone number of the account that will own the T2D channel. Include the country code.")
    OutlinedTextField(
        value = phone,
        onValueChange = { phone = it },
        label = { Text("Phone number") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (phone.length > 6) onSubmit(phone.trim()) }),
        modifier = Modifier.fillMaxWidth(),
    )
    PrimaryButton("Send code", enabled = phone.length > 6) { onSubmit(phone.trim()) }
}

@Composable
private fun SecretScreen(
    title: String,
    body: String,
    label: String,
    keyboard: KeyboardType,
    action: String,
    onSubmit: (String) -> Unit,
) {
    var value by rememberSaveable { mutableStateOf("") }
    var visible by rememberSaveable { mutableStateOf(false) }
    val secret = keyboard == KeyboardType.Password
    Header(title, body)
    OutlinedTextField(
        value = value,
        onValueChange = { value = it },
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (secret && !visible) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = if (secret) {
            { TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") } }
        } else null,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (value.isNotBlank()) onSubmit(value) }),
        modifier = Modifier.fillMaxWidth(),
    )
    PrimaryButton(action, enabled = value.isNotBlank()) { onSubmit(value) }
}

@Composable
private fun SetupScreen(onSubmit: (String, String, String) -> Unit) {
    var pw by rememberSaveable { mutableStateOf("") }
    var confirm by rememberSaveable { mutableStateOf("") }
    var hint by rememberSaveable { mutableStateOf("") }
    var visible by rememberSaveable { mutableStateOf(false) }
    val matches = pw.isNotEmpty() && pw == confirm

    Header(
        "Create your vault password",
        "Everything is encrypted on this device before upload. If you lose this password, the backup cannot be opened.",
    )
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            Config.HINT_TEXT,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
    OutlinedTextField(
        value = pw,
        onValueChange = { pw = it },
        label = { Text("Password") },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") } },
        supportingText = { Text("At least 8 characters") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = confirm,
        onValueChange = { confirm = it },
        label = { Text("Confirm password") },
        singleLine = true,
        isError = confirm.isNotEmpty() && !matches,
        supportingText = { if (confirm.isNotEmpty() && !matches) Text("Passwords do not match") },
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = hint,
        onValueChange = { hint = it },
        label = { Text("Password hint (optional)") },
        supportingText = { Text("Shown on the unlock screen before login. Never write the password itself.") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (matches) onSubmit(pw, confirm, hint) }),
        modifier = Modifier.fillMaxWidth(),
    )
    PrimaryButton("Create vault", enabled = matches) { onSubmit(pw, confirm, hint) }
}

@Composable
private fun UnlockScreen(hint: String, onUnlock: (String) -> Unit) {
    var pw by rememberSaveable { mutableStateOf("") }
    var visible by rememberSaveable { mutableStateOf(false) }
    Header("Unlock your vault", "A T2D channel with a backup already exists. Enter its password to continue.")
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Password hint", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (hint.isBlank()) "No hint was set." else hint, style = MaterialTheme.typography.bodyLarge)
        }
    }
    OutlinedTextField(
        value = pw,
        onValueChange = { pw = it },
        label = { Text("Password") },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (pw.isNotEmpty()) onUnlock(pw) }),
        modifier = Modifier.fillMaxWidth(),
    )
    PrimaryButton("Unlock", enabled = pw.isNotEmpty()) { onUnlock(pw) }
}

// ---------- building blocks ----------

@Composable
private fun PrimaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        shape = MaterialTheme.shapes.large,
    ) {
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun EmptyState(title: String, body: String) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 32.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 1 = photo, 2 = video, 3 = other. Matches the filter chips. */
private fun kindOf(mime: String): Int = when {
    mime.startsWith("image/") -> 1
    mime.startsWith("video/") -> 2
    else -> 3
}

private fun sizeText(b: Long): String = when {
    b >= 1_000_000_000L -> "%.2f GB".format(b / 1e9)
    b >= 1_000_000L -> "%.1f MB".format(b / 1e6)
    b >= 1_000L -> "%.0f KB".format(b / 1e3)
    else -> "$b B"
}

private fun dateText(epochSeconds: Long): String =
    if (epochSeconds <= 0L) "" else SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(epochSeconds * 1000))
