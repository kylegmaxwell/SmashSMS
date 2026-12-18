package com.smashsms

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.data.DecisionLogDao
import com.smashsms.data.FilterPreferences
import com.smashsms.data.MmsMediaBackup
import com.smashsms.data.QuarantinedMessage
import com.smashsms.data.RuleManifest
import com.smashsms.data.RuleStat
import com.smashsms.data.RuleStatsTracker
import com.smashsms.data.SmashSmsDatabase
import com.smashsms.filter.RecentMessageScanner
import com.smashsms.filter.SpamDetector
import com.smashsms.shizuku.MessageRestoreCoordinator
import com.smashsms.shizuku.ShizukuHelper
import com.smashsms.ui.theme.OptionalAmberContainerDark
import com.smashsms.ui.theme.OptionalAmberContainerLight
import com.smashsms.ui.theme.OptionalOnAmberContainerDark
import com.smashsms.ui.theme.OptionalOnAmberContainerLight
import com.smashsms.ui.theme.ShieldGreenContainerDark
import com.smashsms.ui.theme.ShieldGreenContainerLight
import com.smashsms.ui.theme.ShieldOnGreenContainerDark
import com.smashsms.ui.theme.ShieldOnGreenContainerLight
import com.smashsms.ui.theme.SmashSMSTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SmashSMSTheme {
                SmashSmsScreen()
            }
        }
    }
}

private val REQUIRED_RUNTIME_PERMISSIONS = arrayOf(
    Manifest.permission.RECEIVE_SMS,
    Manifest.permission.READ_SMS,
    Manifest.permission.READ_CONTACTS,
)

private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001

internal enum class SmashTab(
    val label: String,
    val emoji: String,
) {
    REVIEW("Review", "💥"),
    RULES("Rules", "🛡️"),
    KEYWORDS("Keywords", "🔑"),
    SETUP("Setup", "⚙️"),
}

internal data class SetupStatus(
    val runtimePermissionsGranted: Boolean = false,
    val notificationAccessGranted: Boolean = false,
    val shizukuRunning: Boolean = false,
    val shizukuGranted: Boolean = false,
)

private fun readSetupStatus(context: Context): SetupStatus {
    val runtimeGranted = REQUIRED_RUNTIME_PERMISSIONS.all { permission ->
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
    val notificationGranted = NotificationManagerCompat
        .getEnabledListenerPackages(context)
        .contains(context.packageName)
    val shizukuRunning = ShizukuHelper.isBinderReady()
    val shizukuGranted = ShizukuHelper.hasPermission()
    return SetupStatus(
        runtimePermissionsGranted = runtimeGranted,
        notificationAccessGranted = notificationGranted,
        shizukuRunning = shizukuRunning,
        shizukuGranted = shizukuGranted,
    )
}

private fun isSmsPresentInTelephony(
    context: Context,
    sender: String,
    body: String,
): Boolean {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return true
    }
    val targetKey = AllowedSender.normalize(sender)
    return try {
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY),
            null,
            null,
            "${Telephony.Sms.DATE} DESC",
        )?.use { cursor ->
            val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
            var checked = 0
            while (cursor.moveToNext() && checked < 50) {
                checked++
                val addr = if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty() else ""
                val msgBody = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else ""
                if (AllowedSender.normalize(addr) == targetKey && msgBody.trim() == body.trim()) {
                    return@use true
                }
            }
            false
        } ?: false
    } catch (_: Exception) {
        false
    }
}

@Composable
fun SmashSmsScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val db = remember(context) { SmashSmsDatabase.getInstance(context) }
    val messageDao = remember(db) { db.quarantinedMessageDao() }
    val keywordDao = remember(db) { db.customKeywordDao() }
    val allowedKeywordDao = remember(db) { db.allowedKeywordDao() }
    val allowedDao = remember(db) { db.allowedSenderDao() }
    val ruleStatDao = remember(db) { db.ruleStatDao() }

    LaunchedEffect(db) {
        withContext(Dispatchers.IO) {
            RuleStatsTracker.syncVersionIfNeeded(context, db)
        }
    }

    val quarantinedMessages by messageDao.observeAll().collectAsState(initial = emptyList())
    val customKeywords by keywordDao.observeAll().collectAsState(initial = emptyList())
    val allowedKeywords by allowedKeywordDao.observeAll().collectAsState(initial = emptyList())
    val allowedSenders by allowedDao.observeAll().collectAsState(initial = emptyList())
    val ruleStats by ruleStatDao.observeAll().collectAsState(initial = emptyList())

    var status by remember { mutableStateOf(readSetupStatus(context)) }
    var isScanningRecent by remember { mutableStateOf(false) }
    var pendingDeleteIds by remember { mutableStateOf(emptySet<Long>()) }
    var restoringMessageIds by remember { mutableStateOf(emptySet<Long>()) }
    val visibleQuarantinedMessages = remember(quarantinedMessages, pendingDeleteIds) {
        quarantinedMessages.filterNot { it.id in pendingDeleteIds }
    }
    var blockUnknownImages by remember {
        mutableStateOf(FilterPreferences.isBlockUnknownImagesEnabled(context))
    }
    var allowVerifiedBusinesses by remember {
        mutableStateOf(FilterPreferences.isAllowVerifiedBusinessesEnabled(context))
    }
    var selectedTab by rememberSaveable {
        mutableStateOf(
            if (status.runtimePermissionsGranted && status.notificationAccessGranted) {
                SmashTab.REVIEW
            } else {
                SmashTab.SETUP
            },
        )
    }

    val runtimePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        status = readSetupStatus(context)
    }

    val exportManifestLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        coroutineScope.launch {
            val exported = withContext(Dispatchers.IO) {
                try {
                    RuleStatsTracker.syncVersionIfNeeded(context, db)
                    val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                    val allowedSnapshot = allowedDao.getAll()
                    val quarantinedSnapshot = messageDao.getRecent(0L)
                    val decisionLogsSnapshot = db.decisionLogDao().getAll().take(DecisionLogDao.MAX_ENTRIES)
                    val json = RuleManifest.buildJson(
                        appVersionName = pkgInfo.versionName.orEmpty(),
                        appVersionCode = pkgInfo.longVersionCode,
                        builtInRuleNames = SpamDetector.builtInRuleNames(),
                        stats = ruleStatDao.getAll(),
                        customKeywords = customKeywords,
                        allowedSendersCount = allowedSnapshot.size,
                        quarantinedMessagesCount = quarantinedSnapshot.size,
                        blockUnknownImages = FilterPreferences.isBlockUnknownImagesEnabled(context),
                        allowVerifiedBusinesses = FilterPreferences.isAllowVerifiedBusinessesEnabled(context),
                        allowedSenders = allowedSnapshot,
                        quarantinedMessages = quarantinedSnapshot,
                        allowedKeywords = allowedKeywords,
                        decisionLogs = decisionLogsSnapshot,
                    )
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } ?: return@withContext false
                    true
                } catch (_: Exception) {
                    false
                }
            }
            snackbarHostState.showSnackbar(
                if (exported) "Exported rule manifest" else "Failed to export rule manifest",
            )
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                status = readSetupStatus(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        val binderReceivedListener = Shizuku.OnBinderReceivedListener {
            status = readSetupStatus(context)
        }
        val binderDeadListener = Shizuku.OnBinderDeadListener {
            status = readSetupStatus(context)
        }
        val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                status = readSetupStatus(context)
            }
        }

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        }
    }

    SmashSmsContent(
        status = status,
        selectedTab = selectedTab,
        onSelectTab = { selectedTab = it },
        messages = visibleQuarantinedMessages,
        customKeywords = customKeywords,
        allowedKeywords = allowedKeywords,
        allowedSenders = allowedSenders,
        ruleStats = ruleStats,
        blockUnknownImages = blockUnknownImages,
        allowVerifiedBusinesses = allowVerifiedBusinesses,
        snackbarHostState = snackbarHostState,
        onToggleBlockUnknownImages = { enabled ->
            blockUnknownImages = enabled
            FilterPreferences.setBlockUnknownImagesEnabled(context, enabled)
        },
        onToggleAllowVerifiedBusinesses = { enabled ->
            allowVerifiedBusinesses = enabled
            FilterPreferences.setAllowVerifiedBusinessesEnabled(context, enabled)
        },
        onRequestRuntimePermissions = {
            runtimePermissionLauncher.launch(REQUIRED_RUNTIME_PERMISSIONS)
        },
        onOpenNotificationListenerSettings = {
            context.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        },
        onRequestShizukuPermission = {
            if (ShizukuHelper.isBinderReady()) {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            } else {
                val launchIntent = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                if (launchIntent != null) {
                    context.startActivity(launchIntent)
                }
            }
        },
        onOpenGoogleMessagesNotifications = {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, "com.google.android.apps.messaging")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        },
        onAllowMessage = { message ->
            if (message.id !in restoringMessageIds) {
                restoringMessageIds = restoringMessageIds + message.id
                coroutineScope.launch {
                    val outcome = try {
                        withContext(Dispatchers.IO) {
                            MessageRestoreCoordinator.allowAndRestore(
                                message = message,
                                isSmsPresentInTelephony = {
                                    isSmsPresentInTelephony(context, message.sender, message.body)
                                },
                                allowSenderAndIncrementOverride = {
                                    RuleStatsTracker.syncVersionIfNeeded(context, db)
                                    val key = AllowedSender.normalize(message.sender)
                                    allowedDao.deleteByNormalizedKey(key)
                                    allowedDao.insert(AllowedSender(sender = message.sender))
                                    ruleStatDao.incrementOverride(message.matchedRule)
                                },
                                restoreFullMms = { backupDirPath ->
                                    ShizukuHelper.restoreFullMmsToInbox(
                                        context = context,
                                        sender = message.sender,
                                        timestamp = message.timestamp,
                                        backupDirPath = backupDirPath,
                                    )
                                },
                                restoreMms = { mediaFile, mimeType ->
                                    ShizukuHelper.restoreMmsToInbox(
                                        context = context,
                                        sender = message.sender,
                                        body = message.body,
                                        timestamp = message.timestamp,
                                        mediaFile = mediaFile,
                                        mediaMimeType = mimeType,
                                    )
                                },
                                restoreSms = {
                                    ShizukuHelper.restoreSmsToInbox(
                                        sender = message.sender,
                                        body = message.body,
                                        timestamp = message.timestamp,
                                        context = context,
                                    )
                                },
                                markAllowedAndRestored = { allowed, restored ->
                                    messageDao.updateAllowAndRestoreState(
                                        id = message.id,
                                        allowed = allowed,
                                        restored = restored,
                                    )
                                },
                            )
                        }
                    } finally {
                        restoringMessageIds = restoringMessageIds - message.id
                    }
                    val note = when {
                        outcome.restored ->
                            "Allowed ${message.sender} & restored to Messages — verify there, then tap Clear"
                        outcome.needsRestore ->
                            "Allowed ${message.sender}, but restore to Messages failed — kept in Review"
                        else ->
                            "Allowed ${message.sender} — kept in Review until you tap Clear"
                    }
                    snackbarHostState.showSnackbar(note)
                }
            }
        },
        onDeleteMessage = { message ->
            pendingDeleteIds = pendingDeleteIds + message.id
            coroutineScope.launch {
                MessageRestoreCoordinator.performDeferredDelete(
                    showUndoSnackbar = {
                        val result = snackbarHostState.showSnackbar(
                            message = "Deleted message from ${message.sender}",
                            actionLabel = "Undo",
                            withDismissAction = true,
                            duration = SnackbarDuration.Short,
                        )
                        result == SnackbarResult.ActionPerformed
                    },
                    onUndo = {
                        pendingDeleteIds = pendingDeleteIds - message.id
                    },
                    onCommitDelete = {
                        messageDao.deleteById(message.id)
                        MmsMediaBackup.deleteMessageMedia(
                            context = context,
                            mediaPath = message.mediaPath,
                            mmsBackupPath = message.mmsBackupPath,
                        )
                        pendingDeleteIds = pendingDeleteIds - message.id
                    },
                )
            }
        },
        onClearMessage = { message ->
            pendingDeleteIds = pendingDeleteIds + message.id
            coroutineScope.launch {
                MessageRestoreCoordinator.performDeferredDelete(
                    showUndoSnackbar = {
                        val result = snackbarHostState.showSnackbar(
                            message = "Cleared message from ${message.sender}",
                            actionLabel = "Undo",
                            withDismissAction = true,
                            duration = SnackbarDuration.Short,
                        )
                        result == SnackbarResult.ActionPerformed
                    },
                    onUndo = {
                        pendingDeleteIds = pendingDeleteIds - message.id
                    },
                    onCommitDelete = {
                        messageDao.deleteById(message.id)
                        MmsMediaBackup.deleteMessageMedia(
                            context = context,
                            mediaPath = message.mediaPath,
                            mmsBackupPath = message.mmsBackupPath,
                        )
                        pendingDeleteIds = pendingDeleteIds - message.id
                    },
                )
            }
        },
        onClearAll = {
            pendingDeleteIds = emptySet()
            snackbarHostState.currentSnackbarData?.dismiss()
            coroutineScope.launch(Dispatchers.IO) {
                messageDao.clearAll()
                MmsMediaBackup.clearAllMedia(context)
            }
        },
        onAddCustomKeyword = { keyword, isRegex ->
            val trimmed = keyword.trim()
            if (trimmed.isNotEmpty()) {
                coroutineScope.launch {
                    withContext(Dispatchers.IO) {
                        keywordDao.insert(CustomKeyword(keyword = trimmed, isRegex = isRegex))
                    }
                    snackbarHostState.showSnackbar("Added block keyword: $trimmed")
                }
            }
        },
        onToggleCustomKeyword = { id, enabled ->
            coroutineScope.launch(Dispatchers.IO) {
                keywordDao.setEnabled(id, enabled)
            }
        },
        onDeleteCustomKeyword = { id ->
            coroutineScope.launch(Dispatchers.IO) {
                keywordDao.deleteById(id)
            }
        },
        onAddAllowedKeyword = { keyword, isRegex ->
            val trimmed = keyword.trim()
            if (trimmed.isNotEmpty()) {
                coroutineScope.launch {
                    withContext(Dispatchers.IO) {
                        allowedKeywordDao.insert(AllowedKeyword(keyword = trimmed, isRegex = isRegex))
                    }
                    snackbarHostState.showSnackbar("Added allow keyword: $trimmed")
                }
            }
        },
        onToggleAllowedKeyword = { id, enabled ->
            coroutineScope.launch(Dispatchers.IO) {
                allowedKeywordDao.setEnabled(id, enabled)
            }
        },
        onDeleteAllowedKeyword = { id ->
            coroutineScope.launch(Dispatchers.IO) {
                allowedKeywordDao.deleteById(id)
            }
        },
        onRemoveAllowedSender = { id ->
            coroutineScope.launch(Dispatchers.IO) {
                allowedDao.deleteById(id)
            }
        },
        onExportManifest = {
            exportManifestLauncher.launch("smashsms-rule-manifest.json")
        },
        onResetRuleStats = {
            coroutineScope.launch {
                withContext(Dispatchers.IO) {
                    ruleStatDao.clearAll()
                }
                snackbarHostState.showSnackbar("Reset rule block & override counts")
            }
        },
        isScanningRecent = isScanningRecent,
        onScanRecentMessages = {
            if (!isScanningRecent) {
                coroutineScope.launch {
                    isScanningRecent = true
                    try {
                        val summary = RecentMessageScanner.scanRecentMessages(context)
                        val note = formatScanSummary(summary)
                        snackbarHostState.showSnackbar(note)
                    } finally {
                        isScanningRecent = false
                    }
                }
            }
        },
    )
}

internal fun formatScanSummary(summary: RecentMessageScanner.ScanSummary): String {
    return when {
        summary.missingSmsPermission && summary.dismissedNotificationsCount == 0 ->
            "Grant SMS & Contacts permission in Setup to scan inbox"
        summary.totalNewSpamCount == 0 &&
            summary.deletedSmsCount == 0 &&
            summary.dismissedNotificationsCount == 0 ->
            "Scanned ${summary.scannedSmsCount} recent messages (24h): no spam found"
        summary.deletedSmsCount > 0 -> {
            val totalSmashed = summary.totalNewSpamCount.coerceAtLeast(summary.deletedSmsCount)
            "Smashed $totalSmashed spam from last 24h (${summary.deletedSmsCount} deleted)"
        }
        summary.quarantinedSmsCount > 0 && !summary.shizukuAvailable ->
            "Quarantined ${summary.quarantinedSmsCount} spam from last 24h (start Shizuku to delete from Messages)"
        summary.dismissedNotificationsCount > 0 && summary.quarantinedSmsCount == 0 ->
            "Dismissed ${summary.dismissedNotificationsCount} active spam notification(s)"
        else ->
            "Scanned ${summary.scannedSmsCount} recent messages (24h): quarantined ${summary.totalNewSpamCount} spam"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SmashSmsContent(
    status: SetupStatus,
    selectedTab: SmashTab,
    onSelectTab: (SmashTab) -> Unit,
    messages: List<QuarantinedMessage>,
    customKeywords: List<CustomKeyword>,
    allowedKeywords: List<AllowedKeyword> = emptyList(),
    allowedSenders: List<AllowedSender>,
    ruleStats: List<RuleStat> = emptyList(),
    blockUnknownImages: Boolean = true,
    allowVerifiedBusinesses: Boolean = true,
    isScanningRecent: Boolean = false,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    onToggleBlockUnknownImages: (Boolean) -> Unit = {},
    onToggleAllowVerifiedBusinesses: (Boolean) -> Unit = {},
    onScanRecentMessages: () -> Unit = {},
    onRequestRuntimePermissions: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onOpenGoogleMessagesNotifications: () -> Unit,
    onAllowMessage: (QuarantinedMessage) -> Unit,
    onDeleteMessage: (QuarantinedMessage) -> Unit,
    onClearMessage: (QuarantinedMessage) -> Unit = onDeleteMessage,
    onClearAll: () -> Unit,
    onAddCustomKeyword: (String, Boolean) -> Unit,
    onToggleCustomKeyword: (Long, Boolean) -> Unit,
    onDeleteCustomKeyword: (Long) -> Unit,
    onAddAllowedKeyword: (String, Boolean) -> Unit = { _, _ -> },
    onToggleAllowedKeyword: (Long, Boolean) -> Unit = { _, _ -> },
    onDeleteAllowedKeyword: (Long) -> Unit = {},
    onRemoveAllowedSender: (Long) -> Unit,
    onExportManifest: () -> Unit = {},
    onResetRuleStats: () -> Unit = {},
) {
    val fullyArmed = status.runtimePermissionsGranted &&
        status.notificationAccessGranted &&
        status.shizukuGranted
    val setupNeedsAttention = !fullyArmed

    val tabs = SmashTab.entries
    val pagerState = rememberPagerState(
        initialPage = selectedTab.ordinal,
        pageCount = { tabs.size },
    )
    val latestSelectedTab by rememberUpdatedState(selectedTab)
    val latestOnSelectTab by rememberUpdatedState(onSelectTab)

    LaunchedEffect(pagerState) {
        snapshotFlow {
            if (pagerState.isScrollInProgress) null else pagerState.settledPage
        }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { page ->
                val tab = tabs[page]
                if (tab != latestSelectedTab) {
                    latestOnSelectTab(tab)
                }
            }
    }

    LaunchedEffect(selectedTab) {
        if (pagerState.currentPage != selectedTab.ordinal) {
            pagerState.animateScrollToPage(selectedTab.ordinal)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "💥",
                            fontSize = 24.sp,
                        )
                        Text(
                            text = "SmashSMS",
                            fontWeight = FontWeight.Bold,
                        )
                    }
                },
                actions = {
                    ProtectionPill(fullyArmed = fullyArmed)
                    Spacer(modifier = Modifier.width(12.dp))
                },
            )
        },
        bottomBar = {
            NavigationBar {
                tabs.forEach { tab ->
                    val showBadge = when (tab) {
                        SmashTab.REVIEW -> messages.isNotEmpty()
                        SmashTab.RULES -> false
                        SmashTab.KEYWORDS -> false
                        SmashTab.SETUP -> setupNeedsAttention
                    }
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { onSelectTab(tab) },
                        icon = {
                            if (showBadge) {
                                BadgedBox(
                                    badge = {
                                        Badge {
                                            if (tab == SmashTab.REVIEW) {
                                                Text("${messages.size}")
                                            }
                                        }
                                    },
                                ) {
                                    Text(text = tab.emoji, fontSize = 20.sp)
                                }
                            } else {
                                Text(text = tab.emoji, fontSize = 20.sp)
                            }
                        },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        val totalBlockedCount = remember(ruleStats) { ruleStats.sumOf { it.blockedCount } }
        val totalOverrideCount = remember(ruleStats) { ruleStats.sumOf { it.overrideCount } }
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            when (tabs[page]) {
                SmashTab.REVIEW -> ReviewTabContent(
                    innerPadding = innerPadding,
                    status = status,
                    messages = messages,
                    totalBlockedCount = totalBlockedCount,
                    totalOverrideCount = totalOverrideCount,
                    onAllowMessage = onAllowMessage,
                    onDeleteMessage = onDeleteMessage,
                    onClearMessage = onClearMessage,
                    onClearAll = onClearAll,
                )
                SmashTab.RULES -> RulesTabContent(
                    innerPadding = innerPadding,
                    customKeywordCount = customKeywords.size,
                    allowedSenders = allowedSenders,
                    ruleStats = ruleStats,
                    blockUnknownImages = blockUnknownImages,
                    allowVerifiedBusinesses = allowVerifiedBusinesses,
                    onToggleBlockUnknownImages = onToggleBlockUnknownImages,
                    onToggleAllowVerifiedBusinesses = onToggleAllowVerifiedBusinesses,
                    onRemoveAllowedSender = onRemoveAllowedSender,
                    onExportManifest = onExportManifest,
                    onResetRuleStats = onResetRuleStats,
                )
                SmashTab.KEYWORDS -> KeywordsTabContent(
                    innerPadding = innerPadding,
                    customKeywords = customKeywords,
                    allowedKeywords = allowedKeywords,
                    onAddCustomKeyword = onAddCustomKeyword,
                    onToggleCustomKeyword = onToggleCustomKeyword,
                    onDeleteCustomKeyword = onDeleteCustomKeyword,
                    onAddAllowedKeyword = onAddAllowedKeyword,
                    onToggleAllowedKeyword = onToggleAllowedKeyword,
                    onDeleteAllowedKeyword = onDeleteAllowedKeyword,
                )
                SmashTab.SETUP -> SetupTabContent(
                    innerPadding = innerPadding,
                    status = status,
                    isScanningRecent = isScanningRecent,
                    onScanRecentMessages = onScanRecentMessages,
                    onRequestRuntimePermissions = onRequestRuntimePermissions,
                    onOpenNotificationListenerSettings = onOpenNotificationListenerSettings,
                    onRequestShizukuPermission = onRequestShizukuPermission,
                    onOpenGoogleMessagesNotifications = onOpenGoogleMessagesNotifications,
                )
            }
        }
    }
}

@Composable
private fun ReviewTabContent(
    innerPadding: PaddingValues,
    status: SetupStatus,
    messages: List<QuarantinedMessage>,
    totalBlockedCount: Int,
    totalOverrideCount: Int,
    onAllowMessage: (QuarantinedMessage) -> Unit,
    onDeleteMessage: (QuarantinedMessage) -> Unit,
    onClearMessage: (QuarantinedMessage) -> Unit,
    onClearAll: () -> Unit,
) {
    var showClearAllDialog by remember { mutableStateOf(false) }
    if (showClearAllDialog) {
        AlertDialog(
            onDismissRequest = { showClearAllDialog = false },
            title = { Text("Clear all quarantined messages?") },
            text = {
                Text(
                    "This will permanently delete all ${messages.size} quarantined messages and any saved MMS attachments from SmashSMS.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearAllDialog = false
                        onClearAll()
                    },
                ) {
                    Text("Delete All")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SmashHeroCard(
                status = status,
                smashedCount = messages.size,
            )
        }

        item {
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Quarantined Messages (${messages.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                if (messages.isNotEmpty()) {
                    TextButton(onClick = { showClearAllDialog = true }) {
                        Text("Clear All")
                    }
                }
            }
        }

        if (messages.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(text = "💥", fontSize = 36.sp)
                        val hasHistory = totalBlockedCount > 0 || totalOverrideCount > 0
                        Text(
                            text = if (hasHistory) {
                                "Inbox clean — nothing new"
                            } else {
                                "Inbox clean — no spam smashed yet"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = formatReviewEmptySummary(
                                totalBlockedCount = totalBlockedCount,
                                totalOverrideCount = totalOverrideCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        } else {
            items(items = messages, key = { it.id }) { item ->
                QuarantinedMessageCard(
                    message = item,
                    canRestoreToInbox = item.deletedFromTelephony && status.shizukuGranted,
                    onAllow = { onAllowMessage(item) },
                    onDelete = { onDeleteMessage(item) },
                    onClear = { onClearMessage(item) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RulesTabContent(
    innerPadding: PaddingValues,
    customKeywordCount: Int,
    allowedSenders: List<AllowedSender>,
    ruleStats: List<RuleStat>,
    blockUnknownImages: Boolean,
    allowVerifiedBusinesses: Boolean,
    onToggleBlockUnknownImages: (Boolean) -> Unit,
    onToggleAllowVerifiedBusinesses: (Boolean) -> Unit,
    onRemoveAllowedSender: (Long) -> Unit,
    onExportManifest: () -> Unit,
    onResetRuleStats: () -> Unit,
) {
    val statsByRule = remember(ruleStats) { ruleStats.associateBy { it.ruleName } }
    val totalBlocks = remember(ruleStats) { ruleStats.sumOf { it.blockedCount } }
    val totalOverrides = remember(ruleStats) { ruleStats.sumOf { it.overrideCount } }
    val imageStat = statsByRule[SpamDetector.RULE_UNKNOWN_IMAGE]

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = "Filtering",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "Block Unknown Images",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Quarantine messages with images from senders not in Contacts or Allowed Senders.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (imageStat != null && (imageStat.blockedCount > 0 || imageStat.overrideCount > 0)) {
                            Text(
                                text = "${imageStat.blockedCount}💥 ${imageStat.overrideCount}📥",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                    Switch(
                        checked = blockUnknownImages,
                        onCheckedChange = onToggleBlockUnknownImages,
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "Allow Verified Businesses",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Skip spam filtering for verified RCS businesses and named non-number senders.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = allowVerifiedBusinesses,
                        onCheckedChange = onToggleAllowVerifiedBusinesses,
                    )
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Allowed Senders (${allowedSenders.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Senders allowed from Review (phone numbers or business names) bypass filtering.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (allowedSenders.isEmpty()) {
            item {
                Text(
                    text = "No allowed senders.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(items = allowedSenders, key = { "allow_${it.id}" }) { allowed ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = allowed.sender,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { onRemoveAllowedSender(allowed.id) }) {
                            Text(
                                text = "Remove",
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Rule Manifest & Stats",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "$totalBlocks blocks • $totalOverrides overrides • $customKeywordCount custom patterns",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Export rule block/override counts, custom patterns, and the last 10 filter decision logs (including senders and message text) as JSON. Counts reset automatically on new app versions.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = onExportManifest,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("Export Manifest")
                        }
                        TextButton(
                            onClick = onResetRuleStats,
                            enabled = totalBlocks > 0 || totalOverrides > 0,
                        ) {
                            Text("Reset Stats")
                        }
                    }
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Built-in Spam Rules",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SpamDetector.builtInRuleNames().forEach { ruleName ->
                    val stat = statsByRule[ruleName]
                    val chipLabel = if (stat != null && (stat.blockedCount > 0 || stat.overrideCount > 0)) {
                        "$ruleName • ${stat.blockedCount}💥 ${stat.overrideCount}📥"
                    } else {
                        ruleName
                    }
                    StatusChip(
                        label = chipLabel,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun KeywordsTabContent(
    innerPadding: PaddingValues,
    customKeywords: List<CustomKeyword>,
    allowedKeywords: List<AllowedKeyword>,
    onAddCustomKeyword: (String, Boolean) -> Unit,
    onToggleCustomKeyword: (Long, Boolean) -> Unit,
    onDeleteCustomKeyword: (Long) -> Unit,
    onAddAllowedKeyword: (String, Boolean) -> Unit,
    onToggleAllowedKeyword: (Long, Boolean) -> Unit,
    onDeleteAllowedKeyword: (Long) -> Unit,
) {
    var newKeyword by rememberSaveable { mutableStateOf("") }
    var isRegex by rememberSaveable { mutableStateOf(false) }
    var newAllowKeyword by rememberSaveable { mutableStateOf("") }
    var isAllowRegex by rememberSaveable { mutableStateOf(false) }

    val trimmedKeyword = newKeyword.trim()
    val invalidRegex = isRegex && trimmedKeyword.isNotEmpty() && !SpamDetector.isValidRegex(trimmedKeyword)
    val canAddKeyword = trimmedKeyword.isNotEmpty() && !invalidRegex

    val trimmedAllowKeyword = newAllowKeyword.trim()
    val invalidAllowRegex = isAllowRegex &&
        trimmedAllowKeyword.isNotEmpty() &&
        !SpamDetector.isValidRegex(trimmedAllowKeyword)
    val canAddAllowKeyword = trimmedAllowKeyword.isNotEmpty() && !invalidAllowRegex

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = "Custom Allow Keywords (${allowedKeywords.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Checked before all block rules, custom block keywords, and unknown image filtering.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedTextField(
                        value = newAllowKeyword,
                        onValueChange = { newAllowKeyword = it },
                        label = { Text("Allow keyword or phrase") },
                        placeholder = { Text("e.g. dentist, appointment") },
                        singleLine = true,
                        isError = invalidAllowRegex,
                        supportingText = if (invalidAllowRegex) {
                            { Text("Invalid regular expression") }
                        } else {
                            null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = isAllowRegex,
                                onCheckedChange = { isAllowRegex = it },
                            )
                            Text(
                                text = "Regex",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Button(
                            onClick = {
                                onAddAllowedKeyword(trimmedAllowKeyword, isAllowRegex)
                                newAllowKeyword = ""
                                isAllowRegex = false
                            },
                            enabled = canAddAllowKeyword,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("Add Allow Keyword")
                        }
                    }
                }
            }
        }

        if (allowedKeywords.isEmpty()) {
            item {
                Text(
                    text = "No custom allow keywords yet. Add a word or phrase above to allow matching messages before blocking.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(items = allowedKeywords, key = { "allow_kw_${it.id}" }) { allowKeyword ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = allowKeyword.keyword,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (allowKeyword.isRegex) "Allow Regex • Case-insensitive" else "Allow Phrase • Case-insensitive",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Switch(
                                checked = allowKeyword.enabled,
                                onCheckedChange = { onToggleAllowedKeyword(allowKeyword.id, it) },
                            )
                            TextButton(onClick = { onDeleteAllowedKeyword(allowKeyword.id) }) {
                                Text(
                                    text = "Remove",
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Custom Block Keywords (${customKeywords.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedTextField(
                        value = newKeyword,
                        onValueChange = { newKeyword = it },
                        label = { Text("Block keyword or phrase") },
                        placeholder = { Text("e.g. crypto giveaway, urgent loan") },
                        singleLine = true,
                        isError = invalidRegex,
                        supportingText = if (invalidRegex) {
                            { Text("Invalid regular expression") }
                        } else {
                            null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = isRegex,
                                onCheckedChange = { isRegex = it },
                            )
                            Text(
                                text = "Regex",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Button(
                            onClick = {
                                onAddCustomKeyword(trimmedKeyword, isRegex)
                                newKeyword = ""
                                isRegex = false
                            },
                            enabled = canAddKeyword,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("Add Keyword")
                        }
                    }
                }
            }
        }

        if (customKeywords.isEmpty()) {
            item {
                Text(
                    text = "No custom keywords yet. Add a word or phrase above to block it automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(items = customKeywords, key = { "kw_${it.id}" }) { keyword ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = keyword.keyword,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (keyword.isRegex) "Regex • Case-insensitive" else "Phrase • Case-insensitive",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Switch(
                                checked = keyword.enabled,
                                onCheckedChange = { onToggleCustomKeyword(keyword.id, it) },
                            )
                            TextButton(onClick = { onDeleteCustomKeyword(keyword.id) }) {
                                Text(
                                    text = "Remove",
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupTabContent(
    innerPadding: PaddingValues,
    status: SetupStatus,
    isScanningRecent: Boolean,
    onScanRecentMessages: () -> Unit,
    onRequestRuntimePermissions: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onOpenGoogleMessagesNotifications: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = "Setup & Permissions",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }

        item {
            PermissionRowCard(
                title = "SMS & Contacts Access",
                subtitle = if (status.runtimePermissionsGranted) {
                    "Granted (RECEIVE_SMS, READ_SMS, READ_CONTACTS)"
                } else {
                    "Required to inspect incoming SMS and skip saved contacts"
                },
                granted = status.runtimePermissionsGranted,
                actionLabel = if (status.runtimePermissionsGranted) "Granted" else "Grant",
                onClick = onRequestRuntimePermissions,
            )
        }

        item {
            PermissionRowCard(
                title = "Notification Listener",
                subtitle = if (status.notificationAccessGranted) {
                    "Active for Google Messages spam dismissal"
                } else {
                    "Required to dismiss Google Messages SMS/RCS notifications"
                },
                granted = status.notificationAccessGranted,
                actionLabel = if (status.notificationAccessGranted) "Enabled" else "Open Settings",
                onClick = onOpenNotificationListenerSettings,
            )
        }

        item {
            val shizukuSubtitle = when {
                status.shizukuGranted -> "Authorized via Shizuku"
                status.shizukuRunning -> "Shizuku running — tap to authorize deletion"
                else -> "Not running — needed to delete blocked spam from Google Messages and restore false positives"
            }
            val shizukuLabel = when {
                status.shizukuGranted -> "Authorized"
                status.shizukuRunning -> "Authorize"
                else -> "Open Shizuku"
            }
            PermissionRowCard(
                title = "Shizuku Access",
                subtitle = shizukuSubtitle,
                granted = status.shizukuGranted,
                actionLabel = shizukuLabel,
                onClick = onRequestShizukuPermission,
            )
        }

        item {
            PermissionRowCard(
                title = "Silence Google Messages",
                subtitle = "Optional: set Incoming Messages to Silent so SmashSMS handles sound/vibration only for clean messages",
                granted = false,
                optional = true,
                actionLabel = "App Settings",
                onClick = onOpenGoogleMessagesNotifications,
            )
        }

        item {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Retroactive Catch-Up",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Filter Recent Messages",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Scan the last 24 hours of SMS, MMS, and active notifications to quarantine or delete spam received before setup.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onScanRecentMessages,
                        enabled = !isScanningRecent,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (isScanningRecent) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Scanning Last 24 Hours…")
                        } else {
                            Text("Scan Last 24 Hours")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProtectionPill(fullyArmed: Boolean) {
    val dark = isSystemInDarkTheme()
    val containerColor = when {
        fullyArmed && dark -> ShieldGreenContainerDark
        fullyArmed -> ShieldGreenContainerLight
        else -> MaterialTheme.colorScheme.tertiaryContainer
    }
    val contentColor = when {
        fullyArmed && dark -> ShieldOnGreenContainerDark
        fullyArmed -> ShieldOnGreenContainerLight
        else -> MaterialTheme.colorScheme.onTertiaryContainer
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor,
    ) {
        Text(
            text = if (fullyArmed) "💥 Armed" else "💥 Partial",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun SmashHeroCard(
    status: SetupStatus,
    smashedCount: Int,
) {
    val gradient = Brush.linearGradient(
        colors = listOf(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.tertiaryContainer,
        ),
    )
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(gradient)
                .padding(18.dp),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "💥",
                            fontSize = 28.sp,
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = if (smashedCount == 0) {
                                "Ready to Smash Spam"
                            } else {
                                "$smashedCount Spam Smashed"
                            },
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Text(
                            text = "Silently blocks spam from unknown senders while keeping contacts and verified businesses safe.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HeroStatusChip(label = "SMS", active = status.runtimePermissionsGranted)
                    HeroStatusChip(label = "Listener", active = status.notificationAccessGranted)
                    HeroStatusChip(label = "Shizuku", active = status.shizukuGranted)
                }
            }
        }
    }
}

@Composable
private fun HeroStatusChip(
    label: String,
    active: Boolean,
) {
    val dark = isSystemInDarkTheme()
    val bg = when {
        active && dark -> ShieldGreenContainerDark
        active -> ShieldGreenContainerLight
        else -> MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
    }
    val fg = when {
        active && dark -> ShieldOnGreenContainerDark
        active -> ShieldOnGreenContainerLight
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = bg,
    ) {
        Text(
            text = if (active) "✓ $label" else "• $label",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun PermissionRowCard(
    title: String,
    subtitle: String,
    granted: Boolean,
    optional: Boolean = false,
    actionLabel: String,
    onClick: () -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val containerColor = when {
        granted && dark -> ShieldGreenContainerDark.copy(alpha = 0.55f)
        granted -> ShieldGreenContainerLight.copy(alpha = 0.65f)
        optional && dark -> OptionalAmberContainerDark.copy(alpha = 0.6f)
        optional -> OptionalAmberContainerLight.copy(alpha = 0.75f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
    }
    val badgeColor = when {
        granted && dark -> ShieldOnGreenContainerDark
        granted -> ShieldOnGreenContainerLight
        optional && dark -> OptionalOnAmberContainerDark
        optional -> OptionalOnAmberContainerLight
        else -> MaterialTheme.colorScheme.primary
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = if (granted || optional) {
            BorderStroke(1.dp, badgeColor.copy(alpha = 0.25f))
        } else {
            null
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (granted || optional) {
                OutlinedButton(
                    onClick = onClick,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(actionLabel)
                }
            } else {
                Button(
                    onClick = onClick,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
private fun QuarantinedMessageCard(
    message: QuarantinedMessage,
    canRestoreToInbox: Boolean,
    onAllow: () -> Unit,
    onDelete: () -> Unit,
    onClear: () -> Unit,
) {
    val formattedTime = remember(message.timestamp) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(Date(message.timestamp))
    }
    val imageFiles by produceState(
        initialValue = emptyList<File>(),
        key1 = message.mmsBackupPath,
        key2 = message.mediaPath,
        key3 = message.mediaMimeType,
    ) {
        value = withContext(Dispatchers.IO) {
            resolveBackedUpImageFiles(message)
        }
    }
    var showImages by rememberSaveable(message.id) { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (imageFiles.isNotEmpty()) {
                        Modifier.clickable { showImages = !showImages }
                    } else {
                        Modifier
                    },
                )
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "💥",
                            fontSize = 15.sp,
                        )
                    }
                    Text(
                        text = message.sender,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusChip(
                    label = message.matchedRule,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                StatusChip(
                    label = when {
                        message.deletedFromTelephony -> "${message.source} • Deleted"
                        message.source == "Notification" -> "${message.source} • Dismissed"
                        else -> "${message.source} • Quarantined"
                    },
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                if (message.allowed) {
                    val dark = isSystemInDarkTheme()
                    val restoreFailed = message.deletedFromTelephony && !message.restored
                    val chipBg = when {
                        restoreFailed -> MaterialTheme.colorScheme.errorContainer
                        dark -> ShieldGreenContainerDark
                        else -> ShieldGreenContainerLight
                    }
                    val chipFg = when {
                        restoreFailed -> MaterialTheme.colorScheme.onErrorContainer
                        dark -> ShieldOnGreenContainerDark
                        else -> ShieldOnGreenContainerLight
                    }
                    val chipText = when {
                        message.restored -> "Allowed • Restored"
                        restoreFailed -> "Allowed • Restore Failed"
                        else -> "Allowed"
                    }
                    StatusChip(
                        label = chipText,
                        containerColor = chipBg,
                        contentColor = chipFg,
                    )
                }
            }

            Text(
                text = message.body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )

            val previewBitmaps by produceState(
                initialValue = emptyList<ImageBitmap>(),
                key1 = showImages,
                key2 = imageFiles,
            ) {
                value = if (!showImages || imageFiles.isEmpty()) {
                    emptyList()
                } else {
                    withContext(Dispatchers.IO) {
                        imageFiles.mapNotNull { file ->
                            decodeSampledImageBitmap(file.absolutePath)
                        }
                    }
                }
            }
            if (showImages && previewBitmaps.isNotEmpty()) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    previewBitmaps.forEachIndexed { index, bitmap ->
                        Image(
                            bitmap = bitmap,
                            contentDescription = if (previewBitmaps.size == 1) {
                                "Quarantined image attachment"
                            } else {
                                "Quarantined image attachment ${index + 1}"
                            },
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .clip(RoundedCornerShape(12.dp)),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (imageFiles.isNotEmpty()) {
                    val toggleLabel = when {
                        showImages && imageFiles.size == 1 -> "Hide Image"
                        showImages -> "Hide Images"
                        imageFiles.size == 1 -> "View Image"
                        else -> "View ${imageFiles.size} Images"
                    }
                    TextButton(
                        onClick = { showImages = !showImages },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = toggleLabel,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                if (!message.allowed) {
                    TextButton(
                        onClick = onDelete,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = "Delete",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    OutlinedButton(
                        onClick = onAllow,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = if (canRestoreToInbox) "Allow & Restore" else "Allow",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                } else if (message.deletedFromTelephony && !message.restored) {
                    TextButton(
                        onClick = onClear,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = "Clear",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    OutlinedButton(
                        onClick = onAllow,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = "Retry Restore",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                } else {
                    if (canRestoreToInbox) {
                        TextButton(
                            onClick = onAllow,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = "Retry Restore",
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    OutlinedButton(
                        onClick = onClear,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = "Clear",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

internal fun formatReviewEmptySummary(
    totalBlockedCount: Int,
    totalOverrideCount: Int,
): String {
    if (totalBlockedCount <= 0 && totalOverrideCount <= 0) {
        return "No quarantined spam yet. Messages from saved contacts and verified businesses are never filtered."
    }
    val netBlockedCount = (totalBlockedCount - totalOverrideCount).coerceAtLeast(0)
    return if (totalOverrideCount > 0) {
        "$netBlockedCount blocked, $totalOverrideCount restored, 0 waiting for review. Messages from saved contacts and verified businesses are never filtered."
    } else {
        "$netBlockedCount blocked, 0 waiting for review. Messages from saved contacts and verified businesses are never filtered."
    }
}

internal fun resolveBackedUpImageFiles(message: QuarantinedMessage): List<File> {
    val backupPath = message.mmsBackupPath
    if (!backupPath.isNullOrBlank()) {
        val loaded = MmsMediaBackup.loadManifest(backupPath)
        if (loaded != null) {
            val (dir, manifest) = loaded
            val fromManifest = manifest.parts.mapNotNull { part ->
                val fileName = part.fileName ?: return@mapNotNull null
                if (!part.contentType.startsWith("image/", ignoreCase = true)) return@mapNotNull null
                val file = File(dir, fileName)
                if (file.isFile) file else null
            }
            if (fromManifest.isNotEmpty()) {
                return fromManifest
            }
        }
    }
    val mediaPath = message.mediaPath
    if (!mediaPath.isNullOrBlank()) {
        val mime = message.mediaMimeType
        if (mime.isNullOrBlank() || mime.startsWith("image/", ignoreCase = true)) {
            val file = File(mediaPath)
            if (file.isFile) {
                return listOf(file)
            }
        }
    }
    return emptyList()
}

private fun decodeSampledImageBitmap(path: String): ImageBitmap? {
    val maxDimensionPx = 720
    return try {
        val file = File(path)
        if (!file.isFile) return null
        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(path, boundsOptions)
        val width = boundsOptions.outWidth
        val height = boundsOptions.outHeight
        if (width <= 0 || height <= 0) return null
        var inSampleSize = 1
        while (width / inSampleSize > maxDimensionPx || height / inSampleSize > maxDimensionPx) {
            inSampleSize *= 2
        }
        val decodeOptions = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
        }
        BitmapFactory.decodeFile(path, decodeOptions)?.asImageBitmap()
    } catch (_: Exception) {
        null
    }
}

@Composable
private fun StatusChip(
    label: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun SmashSmsPreview() {
    SmashSMSTheme {
        SmashSmsContent(
            status = SetupStatus(
                runtimePermissionsGranted = true,
                notificationAccessGranted = true,
                shizukuRunning = true,
                shizukuGranted = true,
            ),
            selectedTab = SmashTab.REVIEW,
            onSelectTab = {},
            messages = listOf(
                QuarantinedMessage(
                    id = 1,
                    sender = "+15550192834",
                    body = "URGENT FEC DEADLINE: Chip in now for a 400% match via ActBlue! Reply STOP to end.",
                    timestamp = 1700000000000L,
                    matchedRule = "Political",
                    source = "SMS",
                    deletedFromTelephony = true,
                ),
            ),
            customKeywords = listOf(
                CustomKeyword(id = 1, keyword = "crypto giveaway", isRegex = false, enabled = true),
            ),
            allowedSenders = emptyList(),
            onRequestRuntimePermissions = {},
            onOpenNotificationListenerSettings = {},
            onRequestShizukuPermission = {},
            onOpenGoogleMessagesNotifications = {},
            onAllowMessage = {},
            onDeleteMessage = {},
            onClearAll = {},
            onAddCustomKeyword = { _, _ -> },
            onToggleCustomKeyword = { _, _ -> },
            onDeleteCustomKeyword = {},
            onRemoveAllowedSender = {},
        )
    }
}
