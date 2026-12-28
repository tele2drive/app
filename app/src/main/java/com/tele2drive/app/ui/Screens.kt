package com.tele2drive.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import com.tele2drive.app.Config
import com.tele2drive.app.DIR_MIME
import com.tele2drive.app.ProxyCfg
import com.tele2drive.app.Step
import com.tele2drive.app.T2DViewModel
import com.tele2drive.app.Transfer
import com.tele2drive.app.UiState
import com.tele2drive.app.data.Entry
import com.tele2drive.app.media.MediaPerms
import com.tele2drive.app.media.Perms
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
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

    if (s.step == Step.Home) MainScreen(s, vm, snack) else AuthScreen(s, vm, snack)
}

// ---------- permissions state (refreshes when the app resumes or a request returns) ----------

data class PermState(val media: Boolean, val notif: Boolean, val battery: Boolean, val allFiles: Boolean)
class PermHolder(val state: PermState, val refresh: () -> Unit)

@Composable
private fun rememberPerms(): PermHolder {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val state = remember(tick) {
        PermState(Perms.media(ctx), Perms.notifications(ctx), Perms.batteryUnrestricted(ctx), Perms.allFiles())
    }
    return PermHolder(state) { tick++ }
}

private fun openBatterySettings(ctx: Context) {
    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    ctx.startActivity(i)
}

private fun openAllFilesSettings(ctx: Context) {
    val i = if (Build.VERSION.SDK_INT >= 30) {
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
    }
    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    ctx.startActivity(i)
}

// ---------- login flow + permissions step ----------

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
                Step.Phone -> PhoneScreen({ vm.submitPhone(it) }) { vm.setBotMode(true) }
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
                Step.BotToken -> BotTokenScreen { vm.submitBotToken(it) }
                Step.BotChannel -> BotChannelScreen { vm.checkBotChannel() }
                Step.Setup -> SetupScreen { pw, confirm, hint -> vm.submitSetup(pw, confirm, hint) }
                Step.Unlock -> UnlockScreen(s.hint) { vm.unlock(it) }
                Step.Permissions -> PermissionsScreen { vm.continueFromPermissions() }
                Step.Home -> Unit
            }
        }
    }
}

@Composable
private fun PermissionsScreen(onContinue: () -> Unit) {
    val ctx = LocalContext.current
    val p = rememberPerms()
    val mediaL = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { p.refresh() }
    val notifL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { p.refresh() }

    Header("Set up Tele2Drive", "Allow these so backups run reliably. Photos and videos are required.")
    PermRow("Photos & videos", "Required to find what to back up.", p.state.media) {
        mediaL.launch(MediaPerms.required())
    }
    if (Build.VERSION.SDK_INT >= 33) {
        PermRow("Notifications", "Shows backup progress.", p.state.notif) {
            notifL.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    PermRow("Unrestricted battery", "Stops Android from pausing backups in the background.", p.state.battery) {
        openBatterySettings(ctx)
    }
    PrimaryButton("Continue", enabled = p.state.media, onClick = onContinue)
}

@Composable
private fun PermRow(title: String, body: String, granted: Boolean, onGrant: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                Text(body, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (granted) {
                Icon(Icons.Filled.Check, contentDescription = "Granted", tint = MaterialTheme.colorScheme.primary)
            } else {
                OutlinedButton(onClick = onGrant) { Text("Allow") }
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
    val p = rememberPerms()
    val mediaL = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { p.refresh() }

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
                    onClick = { if (p.state.media) vm.startBackup() else mediaL.launch(MediaPerms.required()) },
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = {
                        Text(
                            when {
                                !p.state.media -> "Allow access"
                                s.running -> "Backing up…"
                                else -> "Back up"
                            }
                        )
                    },
                )
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> DriveTab(s, vm, p.state.media, { mediaL.launch(MediaPerms.required()) }) { vm.restore(listOf(it)) }
                1 -> DownloadedTab(s) { vm.restore(s.archive) }
                2 -> TransfersTab(s)
                else -> SettingsTab(s, vm, p.state)
            }
        }
    }
}

// ---------- Drive ----------

@Composable
private fun DriveTab(s: UiState, vm: T2DViewModel, mediaGranted: Boolean, onGrantMedia: () -> Unit, onRestore: (Entry) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var folder by rememberSaveable { mutableStateOf("") }
    val filters = listOf("All", "Photos", "Videos", "Documents")

    // Folder view when nothing is filtered or searched; otherwise a flat list of matches.
    val inFolder = query.isBlank() && filter == 0
    val prefix = if (folder.isEmpty()) "" else "$folder/"
    val under = s.archive.filter { it.name.startsWith(prefix) && it.name != folder }
    val subFolders = under.map { it.name.removePrefix(prefix) }
        .filter { it.contains('/') || it.isNotEmpty() && s.archive.any { e -> e.name == prefix + it && e.mime == DIR_MIME } }
        .map { it.substringBefore('/') }
        .distinct().sorted()
    val filesHere = under.filter { it.mime != DIR_MIME && !it.name.removePrefix(prefix).contains('/') }
    val shown = if (inFolder) filesHere else s.archive.filter { e ->
        (filter == 0 || kindOf(e.mime) == filter) &&
            (query.isBlank() || e.name.contains(query, ignoreCase = true))
    }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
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
        if (s.running) {
            item {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(20.dp))
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { vm.requestStopBackup() },
                                onLongPress = { vm.requestHardStop() },
                            )
                        }
                        .padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (s.stopping) "Stopping… (hold to stop now)" else "Stop after current file (hold to stop now)")
                }
            }
        }
        if (!mediaGranted) {
            item {
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Photos and videos are not accessible yet.", style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = onGrantMedia, modifier = Modifier.fillMaxWidth()) {
                            Text("Allow photo & video access")
                        }
                    }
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

        if (shown.isEmpty() && subFolders.isEmpty()) {
            item {
                EmptyState(
                    title = if (s.archive.isEmpty()) "Nothing archived yet" else "No matches",
                    body = if (s.archive.isEmpty()) "Tap Back up to encrypt your photos and videos into the T2D channel." else "Try another filter or search.",
                )
            }
        }
        if (inFolder) {
            item { FolderHeader(folder) { folder = folder.substringBeforeLast('/', "") } }
            items(subFolders) { name -> FolderRow(name) { folder = if (folder.isEmpty()) name else "$folder/$name" } }
        }
        items(shown, key = { it.mediaId }) { e -> FileRow(e, vm, onRestore) }
    }
}

@Composable
private fun FolderHeader(folder: String, onUp: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (folder.isNotEmpty()) {
            IconButton(onClick = onUp) { Icon(Icons.Filled.ArrowBack, contentDescription = "Up") }
        }
        Text(
            if (folder.isEmpty()) "Root" else folder,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FolderRow(name: String, onOpen: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                name,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("›", style = MaterialTheme.typography.titleLarge)
        }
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
private fun FileRow(e: Entry, vm: T2DViewModel, onRestore: (Entry) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    val (tileColor, tileText) = when (kindOf(e.mime)) {
        1 -> cs.primaryContainer to "PHOTO"
        2 -> cs.tertiaryContainer to "VIDEO"
        else -> cs.secondaryContainer to "FILE"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        ThumbTile(e, vm, tileColor, tileText)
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
                DropdownMenuItem(
                    text = { Text("Delete from archive") },
                    onClick = { menu = false; confirm = true },
                )
            }
        }
        if (confirm) {
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("Delete from archive?") },
                text = { Text("${e.name} will be removed from Telegram. This cannot be undone.") },
                confirmButton = { Button(onClick = { confirm = false; vm.deleteFromArchive(e) }) { Text("Delete") } },
                dismissButton = { OutlinedButton(onClick = { confirm = false }) { Text("Cancel") } },
            )
        }
    }
}

/** Preview from the channel (decrypted and cached). Falls back to a coloured label. */
@Composable
private fun ThumbTile(e: Entry, vm: T2DViewModel, color: Color, label: String) {
    val file by produceState<File?>(initialValue = null, e.mediaId) {
        value = withContext(Dispatchers.IO) { vm.thumbnailFile(e) }
    }
    val bmp = remember(file) { file?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() } }
    Box(
        Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(color),
        contentAlignment = Alignment.Center,
    ) {
        if (bmp != null) {
            Image(bmp, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        }
    }
}

// ---------- Downloaded ----------

@Composable
private fun DownloadedTab(s: UiState, onRestoreAll: () -> Unit) {
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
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
        contentPadding = PaddingValues(16.dp),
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
private fun SettingsTab(s: UiState, vm: T2DViewModel, perms: PermState) {
    val ctx = LocalContext.current
    var editProxy by remember { mutableStateOf(false) }
    if (editProxy) {
        ProxyDialog(s.proxy, onSave = { vm.saveProxy(it); editProxy = false }, onDismiss = { editProxy = false })
    }
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { SectionTitle("Telegram") }
        item { SettingRow("Account", s.phone.ifBlank { "Not signed in" }) }
        item { SettingRow("Channel", "${Config.CHANNEL_TITLE} · private") }
        item {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Bot mode")
                        Text(
                            "Uploads through a Telegram bot in 20 MB parts. Turns on by itself when Telegram limits logins.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = s.botMode, onCheckedChange = { vm.setBotMode(it) })
                }
            }
        }
        item { SettingRow("Password hint", s.hint.ifBlank { "Not set" }) }
        item { ProxyRow(s.proxy) { editProxy = true } }
        item { SwitchRow("Back up all photos", "Runs on Back up", s.backupPhotos) { vm.setBackupPhotos(it) } }
        item { SwitchRow("Back up all videos", "Runs on Back up", s.backupVideos) { vm.setBackupVideos(it) } }
        item { SwitchRow("Remove originals after upload", "Asks for confirmation when you turn it on", s.removeOriginals) { vm.setRemoveOriginals(it) } }
        item { SectionTitle("WebDAV") }
        item {
            ServerEditor(
                on = s.webdavOn, port = s.webdavPort, pass = s.webdavPass, status = s.webdavStatus, address = s.webdavAddress,
                onToggle = { vm.setWebDav(it) }, onSave = { port, pass -> vm.saveWebDav(port, pass) },
            )
        }
        item { SectionTitle("FTP") }
        item {
            ServerEditor(
                on = s.ftpOn, port = s.ftpPort, pass = s.ftpPass, status = s.ftpStatus, address = s.ftpAddress,
                onToggle = { vm.setFtp(it) }, onSave = { port, pass -> vm.saveFtp(port, pass) },
            )
        }
    }
}

@Composable
private fun SwitchRow(title: String, body: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(body, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = checked, onCheckedChange = onChange)
        }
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
private fun PhoneScreen(onSubmit: (String) -> Unit, onUseBot: () -> Unit) {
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
    TextButton(onClick = onUseBot, modifier = Modifier.fillMaxWidth()) { Text("Log in with a bot token instead") }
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
private fun BotTokenScreen(onSubmit: (String) -> Unit) {
    var token by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Bot mode", style = MaterialTheme.typography.headlineSmall)
        Text(
            "1. In Telegram, open @BotFather and send /newbot.\n" +
                "2. Copy the bot token it gives you.\n" +
                "3. Paste it below.\n" +
                "4. Create your T2D channel (or use the existing one) and add the bot as administrator " +
                "with permission to post, edit and delete messages.",
        )
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            singleLine = true,
            label = { Text("Bot token") },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { onSubmit(token) }, modifier = Modifier.fillMaxWidth()) { Text("Continue") }
    }
}

@Composable
private fun BotChannelScreen(onContinue: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Connect the channel", style = MaterialTheme.typography.headlineSmall)
        Text("Open your T2D channel and type /t2d. The bot saves the channel, then come back here and press the button.")
        Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text("I typed /t2d") }
    }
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

private fun proxySummary(p: ProxyCfg): String = when (p.type) {
    "socks5" -> "SOCKS5 ${p.host}:${p.port}"
    "mtproto" -> "MTProto ${p.host}:${p.port}"
    else -> "Off"
}

@Composable
private fun ProxyRow(cfg: ProxyCfg, onClick: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(16.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Telegram proxy", style = MaterialTheme.typography.bodyLarge)
                Text(proxySummary(cfg), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ProxyDialog(cfg: ProxyCfg, onSave: (ProxyCfg) -> Unit, onDismiss: () -> Unit) {
    var type by remember { mutableStateOf(cfg.type) }
    var host by remember { mutableStateOf(cfg.host) }
    var port by remember { mutableStateOf(cfg.port) }
    var user by remember { mutableStateOf(cfg.user) }
    var secret by remember { mutableStateOf(cfg.secret) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Telegram proxy") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("none" to "Off", "socks5" to "SOCKS5", "mtproto" to "MTProto").forEach { (v, label) ->
                        FilterChip(selected = type == v, onClick = { type = v }, label = { Text(label) })
                    }
                }
                if (type != "none") {
                    OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text("Server") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        value = port, onValueChange = { port = it.filter(Char::isDigit) }, label = { Text("Port") },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (type == "socks5") {
                    OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("Username (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        value = secret, onValueChange = { secret = it }, label = { Text("Password (optional)") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (type == "mtproto") {
                    OutlinedTextField(
                        value = secret, onValueChange = { secret = it }, label = { Text("MTProto secret") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(ProxyCfg(type, host.trim(), port.trim(), user.trim(), secret.trim())) }) { Text("Save") }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ServerEditor(
    on: Boolean,
    port: Int,
    pass: String,
    status: String,
    address: String,
    onToggle: (Boolean) -> Unit,
    onSave: (Int, String) -> Unit,
) {
    var portText by remember(port) { mutableStateOf(port.toString()) }
    var passText by remember(pass) { mutableStateOf(pass) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SwitchRow("Turn on", status, on, onToggle)
        if (on) {
            SettingRow("Address", address)
        }
        OutlinedTextField(
            value = portText,
            onValueChange = { portText = it.filter(Char::isDigit).take(5) },
            label = { Text("Port (1024–65535)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = passText,
            onValueChange = { passText = it },
            label = { Text("Password (at least 4 characters)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { onSave(portText.toIntOrNull() ?: 0, passText.trim()) }, modifier = Modifier.fillMaxWidth()) {
            Text("Save")
        }
    }
}
