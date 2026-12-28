package io.github.byshadow64.tgproxy.ui

import android.graphics.BitmapFactory
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.byshadow64.tgproxy.R
import io.github.byshadow64.tgproxy.BuildConfig
import io.github.byshadow64.tgproxy.core.AndroidUpdateProtocol
import io.github.byshadow64.tgproxy.core.RouteKind
import io.github.byshadow64.tgproxy.ConnectionAvailability
import io.github.byshadow64.tgproxy.ui.theme.Appearance
import io.github.byshadow64.tgproxy.ui.theme.GlassPalette
import io.github.byshadow64.tgproxy.ui.theme.TgProxyTheme
import kotlinx.coroutines.launch

/** All service effects are dispatched through explicit actions. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TgProxyApp(
    state: TgProxyUiState,
    actions: TgProxyActions,
    updatesRequest: Int = 0,
    appearance: Appearance = Appearance(),
    onApplyAppearance: (Appearance) -> Boolean = { true },
) {
    TgProxyTheme(appearance) {
        var showAppearance by rememberSaveable { mutableStateOf(false) }
        if (showAppearance) {
            AppearanceDialog(appearance, state.status, state.runningPort, onApplyAppearance) {
                showAppearance = false
            }
        }
        val pager = rememberPagerState(pageCount = { 4 })
        val routeList = rememberLazyListState()
        val pageDragging by pager.interactionSource.collectIsDraggedAsState()
        val focus = LocalFocusManager.current
        val view = LocalView.current
        val inputMethod = LocalContext.current.getSystemService(InputMethodManager::class.java)
        var routesHasFocus by remember { mutableStateOf(false) }
        // The pager can retain a neighbouring page, including its text fields.
        // End the SSH entry session explicitly, even on a quick return.
        var sshEntrySession by remember { mutableIntStateOf(0) }
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { sshEntrySession++ }
        val keyboardInsets = WindowInsets.ime
        val density = LocalDensity.current
        val navigation = rememberCoroutineScope()
        val releaseEditor = {
            focus.clearFocus(force = true)
            view.post { inputMethod?.hideSoftInputFromWindow(view.windowToken, 0) }
        }
        fun navigateToTab(page: Int, lensAlreadyMoving: Boolean) {
            val leavingEditor = pager.currentPage == 1 && page != 1
            val editing = leavingEditor && (routesHasFocus || keyboardInsets.getBottom(density) > 0)
            if (leavingEditor) {
                sshEntrySession++
                releaseEditor()
            }
            // While the window resizes after hiding the keyboard, target the
            // new page at the next layout instead of competing with relocation.
            val interruptingScroll = pager.isScrollInProgress && page == pager.currentPage
            if (editing || lensAlreadyMoving || interruptingScroll) pager.requestScrollToPage(page)
            else navigation.launch { pager.animateScrollToPage(page) }
        }
        val selectTab: (Int) -> Unit = { navigateToTab(it, lensAlreadyMoving = false) }
        val backdrop = rememberGlassBackdrop()
        val feedbackHost = remember { SnackbarHostState() }
        val latestActions by rememberUpdatedState(actions)
        LaunchedEffect(state.feedback?.id) {
            val feedback = state.feedback ?: return@LaunchedEffect
            try {
                feedbackHost.showSnackbar(feedback.message, withDismissAction = true)
            } finally {
                // A new message may already have replaced this one. The runtime
                // consumes by ID so a cancelled/rotated UI cannot clear its successor.
                latestActions.onFeedbackConsumed(feedback.id)
            }
        }
        LaunchedEffect(updatesRequest) { if (updatesRequest > 0) pager.scrollToPage(3) }
        LaunchedEffect(pager, focus, view, inputMethod) {
            var previous = pager.settledPage
            snapshotFlow { pager.settledPage }.collect { page ->
                // The pager can keep a focused editor composed after it leaves the viewport.
                if (previous == 1 && page != 1) {
                    sshEntrySession++
                    releaseEditor()
                }
                previous = page
            }
        }
        // The draft contains a token: it must stay out of rememberSaveable and Bundle state.
        var draft by remember { mutableStateOf(state.settings.copy()) }
        var draftBase by remember { mutableStateOf(state.settings.copy()) }
        LaunchedEffect(state.settings, state.rejectedDraft) {
            val saved = state.settings
            // A verified Helper may update in the background while the user edits
            // the local port. Preserve that edit, but always take new server secrets
            // from the verified profile; never restore stale hidden credentials.
            draft = state.rejectedDraft?.copy() ?: saved.copy(
                localPort = if (draft.localPort != draftBase.localPort) draft.localPort else saved.localPort,
                helperEnabled = if (saved.helperHost == draftBase.helperHost && draft.helperEnabled != draftBase.helperEnabled)
                    draft.helperEnabled else saved.helperEnabled,
            )
            draftBase = saved.copy()
        }
        var helperIp by remember(state.settings.helperHost, state.settings.helperRegistryManaged) {
            mutableStateOf(if (state.settings.helperRegistryManaged) state.settings.helperHost else "")
        }
        var linkPurpose by remember { mutableStateOf<LinkPurpose?>(null) }
        var incomingPreview by remember { mutableStateOf<HelperIpLink?>(null) }
        LaunchedEffect(state.incomingHelperLink) {
            state.incomingHelperLink?.let {
                incomingPreview = it
                linkPurpose = LinkPurpose.HELPER
                actions.onConsumeIncomingHelperLink()
            }
        }
        val labels = listOf(stringResource(R.string.ui_overview), stringResource(R.string.nav_routes),
            stringResource(R.string.ui_journal), stringResource(R.string.help_tab))
        val icons = listOf(AppIcon.OVERVIEW, AppIcon.ROUTES, AppIcon.JOURNAL, AppIcon.HELP)
        linkPurpose?.let { purpose ->
            LinkImportDialog(state, actions, purpose, incomingPreview,
                onDismiss = { linkPurpose = null; incomingPreview = null },
                onHelperConfirmed = { selectTab(1) },
            )
        }
        state.telegramPrompt?.let { prompt ->
            GlassAlertDialog(
                onDismissRequest = actions.onCancelProxyLinkHandoff,
                title = { Text(stringResource(if (prompt.offerReuse) R.string.telegram_reuse_title else R.string.ui_open_telegram)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (prompt.offerReuse) {
                            Text(stringResource(R.string.telegram_reuse_body, prompt.localPort.toString()))
                        } else {
                            prompt.localPort?.let { Text(stringResource(R.string.telegram_existing_entry, it.toString())) }
                            Text(stringResource(R.string.link_handoff_warning))
                        }
                    }
                },
                confirmButton = {
                    if (prompt.offerReuse) {
                        TextButton(onClick = actions.onOpenTelegramApp, modifier = Modifier.testTag("telegram_open_app")) {
                            Text(stringResource(R.string.telegram_open_app))
                        }
                    } else {
                        TextButton(onClick = actions.onConfirmProxyLinkHandoff, modifier = Modifier.testTag("proxy_handoff_confirm")) {
                            Text(stringResource(R.string.link_handoff_choose))
                        }
                    }
                },
                dismissButton = {
                    if (prompt.offerReuse) {
                        TextButton(onClick = actions.onSetupTelegramAgain, modifier = Modifier.testTag("telegram_setup_again")) {
                            Text(stringResource(R.string.telegram_setup_again))
                        }
                    } else {
                        TextButton(onClick = actions.onCancelProxyLinkHandoff, modifier = Modifier.testTag("proxy_handoff_cancel")) {
                            Text(stringResource(R.string.ui_cancel))
                        }
                    }
                },
            )
        }

        // In landscape the keyboard can leave less height than the fixed header and tab bar.
        val keyboardVisible by remember(keyboardInsets, density) {
            derivedStateOf { keyboardInsets.getBottom(density) > 0 }
        }
        val compactEditor = LocalConfiguration.current.screenHeightDp < 480 && keyboardVisible
        val hideHeader = compactEditor || (keyboardVisible && density.fontScale >= 1.5f)
        val screenWidth = LocalConfiguration.current.screenWidthDp
        val margin = pageMargin(screenWidth)
        Scaffold(
            // Only the background extends behind Android's navigation buttons.
            // The pager still scrolls under the glass tab bar.
            modifier = Modifier.fillMaxSize().imePadding().glassAtmosphere()
                .testTag("app_root").navigationBarsPadding(),
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onBackground,
            topBar = {
                if (!hideHeader) AppHeader(screenWidth) {
                    releaseEditor()
                    showAppearance = true
                }
            },
            snackbarHost = { SnackbarHost(feedbackHost, Modifier.testTag("action_feedback")) },
            bottomBar = {
                if (!compactEditor) GlassTabBar(labels, pager.currentPage, selectTab,
                    onTabDropped = { navigateToTab(it, lensAlreadyMoving = true) },
                    lensBackdrop = { modifier, lift -> GlassBackdropSample(backdrop, modifier, refract = true, lift = lift) },
                    railBackdrop = { GlassBackdropSample(backdrop, it, refract = false) },
                    pagePosition = { pager.currentPage + pager.currentPageOffsetFraction },
                    isPageScrolling = { pager.isScrollInProgress },
                    pageDragging = pageDragging,
                ) { index -> Glyph(icons[index]) }
            },
        ) { padding ->
            val direction = LocalLayoutDirection.current
            // Lists can pass behind the glass, but their final item can scroll fully above it.
            val pagePadding = PaddingValues(start = margin, end = margin, top = 6.dp,
                bottom = padding.calculateBottomPadding() + 24.dp)
            val railClearance = with(LocalDensity.current) { padding.calculateBottomPadding().toPx() }
            val bringAboveRail = remember(railClearance) {
                object : BringIntoViewSpec {
                    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
                        super.calculateScrollDistance(offset, size, (containerSize - railClearance).coerceAtLeast(1f))
                }
            }
            // Only page content needs refraction. The fixed, diffuse background stays behind the whole window.
            Box(Modifier.fillMaxSize()
                .padding(start = padding.calculateStartPadding(direction), top = padding.calculateTopPadding(),
                    end = padding.calculateEndPadding(direction))
                .consumeWindowInsets(padding)
                .recordGlassBackdrop(backdrop),
            ) {
                HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().testTag("tab_pages")) { page ->
                    // Focused fields have to clear the rail even though the page draws behind it.
                    CompositionLocalProvider(LocalBringIntoViewSpec provides bringAboveRail) {
                        when (page) {
                            0 -> Overview(state, actions, { selectTab(1) }, pagePadding,
                                onOpenHelperRoutes = {
                                    // Skip the heading, registration form and optional SSH card.
                                    routeList.requestScrollToItem(if (state.showSshCard) 3 else 2)
                                    selectTab(1)
                                },
                                editorUnchanged = draft == state.settings && helperIp == state.settings.helperHost)
                            1 -> Routes(
                                state = state,
                                list = routeList,
                                sshEntrySession = sshEntrySession,
                                draft = draft,
                                onDraftChange = { draft = it },
                                helperIp = helperIp,
                                onHelperIpChange = { helperIp = it },
                                actions = actions,
                                onImportLink = { linkPurpose = LinkPurpose.HELPER },
                                contentPadding = pagePadding,
                                modifier = Modifier.onFocusChanged { routesHasFocus = it.hasFocus }.focusGroup(),
                            )
                            2 -> Journal(state, actions, pagePadding)
                            else -> Help(state, actions, { linkPurpose = LinkPurpose.TELEGRAM }, selectTab, pagePadding)
                        }
                    }
                }
            }
        }
    }
}

private enum class LinkPurpose { HELPER, TELEGRAM }

@Composable
private fun LinkImportDialog(
    state: TgProxyUiState,
    actions: TgProxyActions,
    purpose: LinkPurpose,
    initial: HelperIpLink?,
    onDismiss: () -> Unit,
    onHelperConfirmed: () -> Unit,
) {
    // A pasted Telegram link contains a secret. No saved state or automatic clipboard access.
    val helper = purpose == LinkPurpose.HELPER
    var input by remember(purpose, initial) { mutableStateOf(initial?.uri.orEmpty()) }
    var parsed by remember(purpose, initial) { mutableStateOf<ParsedProxyLink?>(initial) }
    var error by remember(purpose, initial) { mutableStateOf<Int?>(null) }
    val preview = parsed
    val busy = state.isSaving || state.checkingHelper || state.pairingStatus == PairingStatus.CONNECTING ||
        state.status in setOf(ProxyStatus.STARTING, ProxyStatus.STOPPING) ||
        state.sshSetup.phase in setOf(SshSetupPhase.PROBING, SshSetupPhase.CONFIRM_HOST_KEY,
            SshSetupPhase.READY, SshSetupPhase.DEPLOYING, SshSetupPhase.VERIFYING)
    val enabled = !busy && when (preview) {
        is HelperIpLink -> state.status == ProxyStatus.STOPPED || state.status == ProxyStatus.ERROR
        is TelegramProxyLink -> !preview.isLoopback || state.status == ProxyStatus.RUNNING
        null -> false
    }
    fun dismiss() { input = ""; parsed = null; onDismiss() }
    GlassAlertDialog(
        modifier = Modifier.widthIn(max = (LocalConfiguration.current.screenWidthDp - 32).coerceAtLeast(280).dp).testTag("link_dialog"),
        onDismissRequest = { dismiss() },
        title = { Text(stringResource(if (helper) R.string.link_title else R.string.link_telegram_title)) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it.take(ProxyLinkParser.MAX_LINK_LENGTH + 1); parsed = null; error = null },
                    label = { Text(stringResource(R.string.link_input)) },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("field_import_link"),
                    maxLines = 3,
                    isError = error != null,
                    shape = RoundedCornerShape(14.dp),
                    colors = glassFieldColors(),
                )
                if (preview == null && error == null) {
                    BodyText(stringResource(if (helper) R.string.link_helper_hint else R.string.link_formats))
                }
                GlassButton(
                    onClick = {
                        val link = runCatching { ProxyLinkParser.parse(input) }.getOrNull()
                        error = when {
                            link == null -> R.string.link_invalid
                            helper && link is TelegramProxyLink -> R.string.link_use_telegram
                            !helper && link is HelperIpLink -> R.string.link_use_helper
                            else -> null
                        }
                        parsed = link.takeIf { error == null }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("preview_import_link"),
                    enabled = input.isNotBlank(),
                ) { Text(stringResource(R.string.link_preview_button)) }
                error?.let { Notice(stringResource(it), error = true) }
                when (preview) {
                    is HelperIpLink -> {
                        Text(stringResource(R.string.link_helper_title), fontWeight = FontWeight.SemiBold)
                        Text(preview.ip, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("link_preview_host"))
                        BodyText(stringResource(R.string.link_helper_body))
                        if (!enabled) BodyText(stringResource(R.string.link_helper_stopped))
                    }
                    is TelegramProxyLink -> {
                        Text(stringResource(if (preview.isLoopback) R.string.link_local_title else R.string.link_remote_title),
                            fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.link_endpoint, preview.host, preview.port),
                            modifier = Modifier.testTag("link_preview_host"))
                        Text(stringResource(R.string.link_secret_masked), modifier = Modifier.testTag("link_preview_mask"))
                        BodyText(stringResource(if (preview.isLoopback) R.string.link_local_body else R.string.link_remote_body))
                        if (preview.isLoopback && state.status != ProxyStatus.RUNNING) BodyText(stringResource(R.string.link_local_stopped))
                    }
                    null -> Unit
                }
            }
        },
        confirmButton = {
            if (preview != null) {
                TextButton(enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("confirm_import_link"),
                    onClick = {
                        dismiss()
                        when (preview) {
                            is HelperIpLink -> { onHelperConfirmed(); actions.onConnectHelperIp(preview.ip) }
                            is TelegramProxyLink -> if (preview.isLoopback) actions.onOpenTelegram() else actions.onOpenImportedTelegramProxy(preview)
                        }
                    }) {
                    Text(stringResource(when (preview) {
                        is HelperIpLink -> R.string.link_helper_confirm
                        is TelegramProxyLink -> if (preview.isLoopback) R.string.link_local_confirm else R.string.ui_open_telegram
                    }))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { dismiss() }, modifier = Modifier.heightIn(min = 48.dp).testTag("dismiss_import_link")) {
                Text(stringResource(R.string.ui_cancel))
            }
        },
    )
}

@Composable
private fun Help(
    state: TgProxyUiState,
    actions: TgProxyActions,
    onImportLink: () -> Unit,
    onNavigate: (Int) -> Unit,
    contentPadding: PaddingValues,
) {
    var showConnectionHelp by rememberSaveable { mutableStateOf(false) }
    val update = state.update
    var showBackgroundHelp by rememberSaveable { mutableStateOf(false) }
    var showBatteryGuide by rememberSaveable { mutableStateOf(false) }
    var showHelperHelp by rememberSaveable { mutableStateOf(false) }
    var showTelegramLinks by rememberSaveable { mutableStateOf(false) }
    var showDevices by rememberSaveable { mutableStateOf(false) }
    if (showBatteryGuide) {
        BatteryGuideDialog(onClose = { showBatteryGuide = false }, onSettings = actions.onOpenBatterySettings)
    }
    LazyColumn(Modifier.fillMaxSize().testTag("help_content"),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "help_title") { ScreenTitle(stringResource(R.string.help_tab), stringResource(R.string.help_subtitle)) }
        item(key = "help_check") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val checking = state.connectionCheck == ConnectionCheck.RUNNING
                GlassButton(
                    onClick = actions.onCheckConnection,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("connection_check"),
                ) {
                    Text(stringResource(if (checking) R.string.ui_cancel else R.string.check_connection))
                }
                state.connectionCheck?.let {
                    BodyText(stringResource(it.message), Modifier.testTag("connection_check_result"))
                }
            }
        }
        item(key = "help_quick_start") {
            AppCard {
                CardHeading(AppIcon.TELEGRAM, stringResource(R.string.help_start_title))
                BodyText(stringResource(R.string.help_intro_body))
                Spacer(Modifier.height(12.dp))
                Column(Modifier.testTag("help_start_steps"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf(R.string.help_start_body, R.string.help_start_open, R.string.help_start_confirm)
                        .forEachIndexed { index, step ->
                            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top) {
                                Box(Modifier.background(MaterialTheme.colorScheme.primaryContainer, CircleShape)
                                    .widthIn(min = 24.dp).heightIn(min = 24.dp).padding(horizontal = 5.dp),
                                    contentAlignment = Alignment.Center) {
                                    Text((index + 1).toString(), style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                }
                                Text(stringResource(step), Modifier.weight(1f).padding(top = 2.dp),
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                }
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Glyph(AppIcon.LOCK, Modifier.size(17.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.help_local_body), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(stringResource(R.string.help_stop_body), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(14.dp))
                GlassButton(primary = true, onClick = { onNavigate(0) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("help_overview")) {
                    Text(stringResource(R.string.help_overview_button))
                }
            }
        }
        if (BuildConfig.APPLICATION_ID == AndroidUpdateProtocol.PACKAGE_NAME) item(key = "help_updates") { UpdateCard(update, actions, settings = true) }
        item(key = "help_connection") {
            HelpTopic(AppIcon.JOURNAL, stringResource(R.string.help_logs_title),
                showConnectionHelp, { showConnectionHelp = !showConnectionHelp }, "help_connection_toggle") {
                BodyText(stringResource(R.string.help_logs_body))
                Spacer(Modifier.height(12.dp))
                BodyText(stringResource(R.string.help_warnings_body), Modifier.testTag("help_route_warnings"))
                Spacer(Modifier.height(12.dp))
                BodyText(stringResource(R.string.help_media_body), Modifier.testTag("help_media"))
                Spacer(Modifier.height(12.dp))
                BodyText(stringResource(R.string.help_report_body))
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { onNavigate(2) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("help_journal")) {
                    Text(stringResource(R.string.help_journal_button))
                }
            }
        }
        item(key = "help_background") {
            HelpTopic(AppIcon.DEVICE, stringResource(R.string.help_background_title),
                showBackgroundHelp, { showBackgroundHelp = !showBackgroundHelp }, "help_background_toggle") {
                BodyText(stringResource(R.string.help_background_body))
                Spacer(Modifier.height(12.dp))
                GlassButton(onClick = actions.onOpenNotificationSettings,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("help_notifications")) {
                    Text(stringResource(R.string.help_notifications_button))
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GlassButton(onClick = actions.onOpenBatterySettings,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("help_battery")) {
                        Text(stringResource(R.string.help_battery_button))
                    }
                    val guideTitle = stringResource(R.string.battery_guide_description)
                    GlassButton(onClick = { showBatteryGuide = true },
                        modifier = Modifier.size(48.dp).testTag("battery_guide_open")
                            .semantics { contentDescription = guideTitle }) {
                        Glyph(AppIcon.HELP, Modifier.size(24.dp), MaterialTheme.colorScheme.primary)
                    }
                }
                Spacer(Modifier.height(6.dp))
                TextButton(onClick = { showDevices = !showDevices },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("help_devices")) {
                    Text(stringResource(R.string.help_device_toggle))
                }
                if (showDevices) {
                    Spacer(Modifier.height(8.dp))
                    BodyText(stringResource(R.string.help_samsung_body), Modifier.testTag("help_samsung"))
                    Spacer(Modifier.height(12.dp))
                    BodyText(stringResource(R.string.help_xiaomi_body), Modifier.testTag("help_xiaomi"))
                    Spacer(Modifier.height(12.dp))
                    BodyText(stringResource(R.string.help_menus_vary))
                }
            }
        }
        item(key = "help_helper") {
            HelpTopic(AppIcon.ROUTES, stringResource(R.string.help_routes_title),
                showHelperHelp, { showHelperHelp = !showHelperHelp }, "help_helper_toggle") {
                BodyText(stringResource(R.string.help_routes_body))
                Spacer(Modifier.height(12.dp))
                BodyText(stringResource(R.string.connection_saved_helper_help))
                Spacer(Modifier.height(12.dp))
                BodyText(stringResource(R.string.help_routes_owner_body))
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { onNavigate(1) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("help_routes")) {
                    Text(stringResource(R.string.help_routes_button))
                }
            }
        }
        item(key = "help_telegram_links") {
            HelpTopic(AppIcon.TELEGRAM, stringResource(R.string.link_telegram_topic),
                showTelegramLinks, { showTelegramLinks = !showTelegramLinks }, "help_links_toggle") {
                BodyText(stringResource(R.string.help_telegram_duplicates))
                Spacer(Modifier.height(12.dp))
                BodyText(stringResource(R.string.link_format_only))
                Spacer(Modifier.height(10.dp))
                GlassButton(onClick = onImportLink,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("import_link_help")) {
                    Text(stringResource(R.string.link_telegram_action))
                }
            }
        }
        item(key = "help_version") {
            Text(stringResource(R.string.ui_app_version, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("app_version"))
        }
    }
}

@Composable
private fun HelpTopic(
    icon: AppIcon,
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    tag: String,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val expansionDescription = stringResource(if (expanded) R.string.help_expanded else R.string.help_collapsed)
    GlassPanel(Modifier.fillMaxWidth().testTag("${tag}_panel"), radius = 18.dp) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) {
            // The panel clips the ripple. Keep the padding inside the touch target.
            Row(
                modifier = Modifier.fillMaxWidth().testTag(tag)
                    .semantics { stateDescription = expansionDescription }
                    .clickable(role = Role.Button, onClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Glyph(icon, Modifier.size(22.dp))
                Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface)
                Glyph(if (expanded) AppIcon.CHEVRON_UP else AppIcon.CHEVRON_DOWN, Modifier.size(18.dp),
                    MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (expanded) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), content = content)
        }
    }
}

private fun pageMargin(width: Int) = when (width) {
    in 0..340 -> 12.dp
    in 341..400 -> 16.dp
    else -> maxOf(20.dp, (width.dp - 640.dp) / 2)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppHeader(screenWidth: Int, onAppearance: () -> Unit) {
    val resources = LocalResources.current
    val margin = pageMargin(screenWidth)
    // Keep the owner's original artwork intact; decode only a small header thumbnail.
    val brandLogo = remember(resources) {
        BitmapFactory.decodeResource(resources, R.drawable.header_byshadow64, BitmapFactory.Options().apply {
            inSampleSize = 4
            inScaled = false
        }).asImageBitmap()
    }
    Row(
        Modifier.fillMaxWidth().statusBarsPadding()
            .padding(start = margin, top = 8.dp, end = margin, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Image(
            bitmap = brandLogo,
            contentDescription = null,
            modifier = Modifier.size(if (screenWidth <= 360) 40.dp else 44.dp).clip(CircleShape)
                .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.32f), CircleShape)
                .testTag("header_brand_logo"),
        )
        Column(Modifier.weight(1f)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    stringResource(R.string.ui_app_title),
                    modifier = Modifier.alignByBaseline(),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.5).sp,
                )
                Text(
                    stringResource(R.string.ui_byline),
                    modifier = Modifier.alignByBaseline(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (!BuildConfig.STABLE) {
                Text(
                    stringResource(R.string.ui_dev_disclaimer),
                    modifier = Modifier.testTag("dev_disclaimer"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        AppearanceButton(onAppearance)
    }
}

@Composable
private fun Overview(state: TgProxyUiState, actions: TgProxyActions, onResumeSshSetup: () -> Unit,
                     contentPadding: PaddingValues, onOpenHelperRoutes: () -> Unit, editorUnchanged: Boolean) {
    if (state.settingsUnavailable) {
        LazyColumn(Modifier.fillMaxSize().testTag("overview_content"), contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item { Notice(stringResource(R.string.service_store_error), true) }
            item {
                GlassButton(primary = true, onClick = actions.onRetrySettings, enabled = !state.isSaving,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("retry_settings")) {
                    Text(stringResource(R.string.service_retry_settings))
                }
            }
        }
        return
    }
    val running = state.status == ProxyStatus.RUNNING
    val waitingForSsh = state.sshSetup.phase in setOf(SshSetupPhase.CONFIRM_HOST_KEY, SshSetupPhase.READY)
    val stopped = state.status == ProxyStatus.STOPPED
    val checkingHelper = (running || stopped) && state.checkingHelper
    val busy = state.status == ProxyStatus.STARTING || state.status == ProxyStatus.STOPPING ||
        (state.isSaving && !checkingHelper) || state.pairingStatus == PairingStatus.CONNECTING ||
        state.sshSetup.phase in setOf(SshSetupPhase.PROBING, SshSetupPhase.DEPLOYING, SshSetupPhase.VERIFYING)
    val canOfferHelper = !busy && !waitingForSsh && editorUnchanged &&
        state.connection != ConnectionAvailability.OFFLINE && state.settings.helperRegistryManaged && !state.settings.helperEnabled
    val canStartSavedHelper = stopped && state.hasSavedSettings &&
        state.settings.helperHost.isNotBlank() && state.settings.helperToken.isEmpty()
    val recovery = state.helperRecoveryId?.takeIf { running && state.metrics.quality.lastReplyAgeSeconds == null }
    LazyColumn(
        Modifier.fillMaxSize().testTag("overview_content"),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(key = "proxy_controls") {
            StatusHero(
                state, actions, busy,
                onOpenRoutes = onOpenHelperRoutes,
                canToggle = !busy && !waitingForSsh && (running || !state.checkingHelper),
                canReconnect = !busy && !waitingForSsh && !checkingHelper,
            )
        }
        if (waitingForSsh) {
            item(key = "ssh_pending_notice") {
                Column(
                    Modifier.fillMaxWidth().testTag("ssh_pending_notice").glassSurface().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.ssh_waiting_body), style = MaterialTheme.typography.bodyMedium)
                    GlassButton(onClick = onResumeSshSetup,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("ssh_resume")) {
                        Text(stringResource(R.string.ssh_resume))
                    }
                    TextButton(onClick = actions.onResetHelperSsh,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("ssh_pending_reset")) {
                        Text(stringResource(R.string.ui_cancel))
                    }
                }
            }
        }
        if (state.update.phase in setOf(io.github.byshadow64.tgproxy.UpdatePhase.AVAILABLE,
            io.github.byshadow64.tgproxy.UpdatePhase.DOWNLOADING, io.github.byshadow64.tgproxy.UpdatePhase.VERIFYING,
            io.github.byshadow64.tgproxy.UpdatePhase.READY, io.github.byshadow64.tgproxy.UpdatePhase.INSTALLING,
            io.github.byshadow64.tgproxy.UpdatePhase.CONFIRM)) {
            if (BuildConfig.APPLICATION_ID == AndroidUpdateProtocol.PACKAGE_NAME) item(key = "overview_update") { UpdateCard(state.update, actions) }
        }
        state.statusMessage?.let { message -> item { Notice(message, state.status == ProxyStatus.ERROR) } }
        if (checkingHelper) {
            item(key = "saved_helper_recovery") {
                AppCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        BodyText(stringResource(R.string.connection_helper_checking))
                    }
                    Spacer(Modifier.height(10.dp))
                    TextButton(onClick = actions.onCancelSavedHelper,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("cancel_saved_helper")) {
                        Text(stringResource(R.string.connection_cancel_helper_check))
                    }
                }
            }
        } else if (canOfferHelper && (canStartSavedHelper || recovery != null)) {
            item(key = "saved_helper_recovery") {
                AppCard {
                    BodyText(stringResource(if (stopped) R.string.connection_start_helper_body else R.string.connection_helper_recovery_body))
                    Spacer(Modifier.height(10.dp))
                    GlassButton(
                        onClick = {
                            if (recovery != null) actions.onUseSavedHelper(recovery) else actions.onStartSavedHelper()
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag(if (stopped) "start_saved_helper" else "use_saved_helper"),
                    ) {
                        Text(stringResource(if (stopped) R.string.connection_start_saved_helper else R.string.connection_use_saved_helper))
                    }
                }
            }
        }
        item(key = "session_metrics") {
            Box(Modifier.testTag("session_metrics")) { NetworkSpeedCard(state.metrics) }
        }
    }
}

@Composable
private fun replyStatus(quality: ConnectionQuality): String {
    val age = quality.lastReplyAgeSeconds ?: return stringResource(
        if (quality.waitingForReply) R.string.connection_awaiting_reply else R.string.connection_waiting)
    return when {
        age < 5 -> stringResource(R.string.connection_reply_now)
        age < 60 -> stringResource(R.string.connection_reply_seconds, age)
        age < 3_600 -> stringResource(R.string.connection_reply_minutes, age / 60)
        age < 86_400 -> stringResource(R.string.connection_reply_hours, age / 3_600)
        else -> stringResource(R.string.connection_reply_days, age / 86_400)
    }
}

internal fun statusTitles(status: ProxyStatus) = when (status) {
    ProxyStatus.STOPPED -> R.string.ui_status_stopped to R.string.ui_status_stopped_body
    ProxyStatus.STARTING -> R.string.ui_status_starting to R.string.ui_status_starting_body
    ProxyStatus.RUNNING -> R.string.ui_status_running to R.string.ui_status_running_body
    ProxyStatus.STOPPING -> R.string.ui_status_stopping to R.string.ui_status_stopping_body
    ProxyStatus.ERROR -> R.string.ui_status_error to R.string.ui_status_error_body
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusHero(
    state: TgProxyUiState,
    actions: TgProxyActions,
    busy: Boolean,
    onOpenRoutes: () -> Unit,
    canToggle: Boolean,
    canReconnect: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val running = state.status == ProxyStatus.RUNNING
    val offline = state.connection == ConnectionAvailability.OFFLINE
    val helperUnavailable = state.showHelperWarning
    val accent = if (state.status == ProxyStatus.ERROR || helperUnavailable) colors.error else colors.primary
    val titles = if (helperUnavailable) R.string.connection_helper_unavailable to R.string.connection_helper_options
        else statusTitles(state.status)
    val port = if (running) state.runningPort?.toString() else state.settings.localPort
    Column(
        Modifier.fillMaxWidth().testTag("connection_controls")
            .glassSurface(radius = 24.dp, tint = accent).padding(16.dp),
    ) {
        // Availability comes from the device. Only an actual reply confirms a Telegram route.
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val networkLabel = when (state.connection) {
                ConnectionAvailability.AVAILABLE -> R.string.ui_network_available
                ConnectionAvailability.OFFLINE -> R.string.ui_network_offline
                ConnectionAvailability.UNKNOWN -> R.string.ui_network_unknown
            }
            val networkColor = when (state.connection) {
                ConnectionAvailability.AVAILABLE -> colors.primary
                ConnectionAvailability.OFFLINE -> colors.error
                ConnectionAvailability.UNKNOWN -> colors.onSurfaceVariant
            }
            Row(Modifier.padding(end = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Glyph(if (offline) AppIcon.OFFLINE else AppIcon.NETWORK, Modifier.size(17.dp), networkColor)
                Text(stringResource(networkLabel), style = MaterialTheme.typography.labelMedium, color = networkColor,
                    modifier = Modifier.testTag("network_state").semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (port != null) Text(
                stringResource(R.string.ui_endpoint, port),
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = colors.onSurfaceVariant,
                modifier = Modifier.testTag("proxy_endpoint"),
            )
        }
        Spacer(Modifier.height(16.dp))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val space = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        stringResource(titles.first),
                        style = if (space >= 318.dp) MaterialTheme.typography.headlineSmall
                            else MaterialTheme.typography.titleLarge,
                        color = if (state.status == ProxyStatus.ERROR || helperUnavailable) colors.error else colors.onSurface,
                        modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                    )
                    BodyText(stringResource(titles.second))
                }
                if (space >= 255.dp && !helperUnavailable) {
                    ConnectionMark(accent, running, Modifier.size(if (space >= 318.dp) 78.dp else 56.dp))
                }
            }
        }
        if (offline) {
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.connection_offline_body), color = colors.error,
                style = MaterialTheme.typography.bodyMedium)
        } else if (helperUnavailable) {
            Spacer(Modifier.height(12.dp))
            GlassButton(onClick = onOpenRoutes, enabled = !busy, primary = true,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("open_helper_routes")) {
                Glyph(AppIcon.ROUTES, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.connection_open_routes), textAlign = TextAlign.Center)
            }
        } else if (running) {
            // Keep the changing elapsed time outside the live region used for service transitions.
            val quality = state.metrics.quality
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val replyInk = if (quality.lastReplyAgeSeconds == null) colors.onSurfaceVariant else colors.primary
                Box(Modifier.size(8.dp).background(replyInk, CircleShape))
                Text(replyStatus(quality), style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurface, modifier = Modifier.testTag("telegram_reply"))
            }
        }
        Spacer(Modifier.height(16.dp))
        GlassButton(
            primary = !running,
            onClick = if (running) actions.onStop else actions.onStart,
            enabled = canToggle,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("proxy_action"),
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(20.dp).testTag("proxy_progress"),
                    color = LocalContentColor.current, strokeWidth = 2.dp)
            } else {
                Glyph(if (running) AppIcon.STOP else AppIcon.PLAY, Modifier.size(20.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(if (busy) R.string.ui_please_wait else if (running) R.string.ui_stop else R.string.ui_start),
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(10.dp))
        TelegramActions(running, actions, primary = running && !helperUnavailable)
        if (running) {
            TextButton(onClick = actions.onReconnect, enabled = canReconnect,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("reconnect_proxy")) {
                Glyph(AppIcon.RECONNECT, Modifier.size(17.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.connection_reconnect))
            }
        }
    }
}

@Composable
private fun TelegramActions(running: Boolean, actions: TgProxyActions, primary: Boolean) {
    val label = stringResource(R.string.ui_copy_telegram_link)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val space = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val stack = space < 250.dp
        val open: @Composable (Modifier) -> Unit = { modifier ->
            GlassButton(
                onClick = actions.onOpenTelegram, primary = primary, enabled = running,
                modifier = modifier.heightIn(min = 50.dp).testTag("open_telegram"),
            ) {
                Glyph(AppIcon.TELEGRAM, Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_open_telegram), textAlign = TextAlign.Center)
            }
        }
        val copy: @Composable (Modifier, Boolean) -> Unit = { modifier, iconOnly ->
            GlassButton(
                onClick = actions.onCopyTelegramLink, enabled = running,
                modifier = modifier.heightIn(min = 50.dp).testTag("copy_telegram_link")
                    .semantics { if (iconOnly) contentDescription = label },
            ) {
                Glyph(AppIcon.COPY, Modifier.size(19.dp))
                if (!iconOnly) {
                    Spacer(Modifier.width(8.dp))
                    Text(label, textAlign = TextAlign.Center)
                }
            }
        }
        if (stack) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                open(Modifier.fillMaxWidth())
                copy(Modifier.fillMaxWidth(), false)
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                open(Modifier.weight(1f))
                if (space >= 384.dp) copy(Modifier.weight(1f), false) else copy(Modifier.width(50.dp), true)
            }
        }
    }
}

@Composable
private fun ConnectionMark(accent: Color, running: Boolean, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f
            val ring = Stroke(1.dp.toPx(), cap = StrokeCap.Round)
            drawCircle(accent, radius * 0.79f, alpha = if (running) 0.09f else 0.04f)
            drawCircle(accent, radius * 0.79f, alpha = 0.22f, style = ring)
            drawArc(accent, 9f, 330f, false, alpha = 0.21f, style = ring)
            val opacity = if (running) 0.9f else 0.55f
            drawCircle(accent, 1.8.dp.toPx(), center + Offset(0.987f, 0.156f) * radius, alpha = opacity)
            drawCircle(accent, 1.8.dp.toPx(), center + Offset(-0.45f, -0.893f) * radius, alpha = opacity)
            drawCircle(accent, 1.4.dp.toPx(), center + Offset(0.62f, 0.49f) * radius, alpha = opacity)
            repeat(8) { i ->
                val t = i / 7f
                val point = Offset(0.39f - t * 0.54f, 0.63f + 0.18f * t * (2f - t)) * size.width
                drawCircle(accent, 0.75.dp.toPx(), point, alpha = opacity * (1f - 0.62f * t))
            }
        }
        GlassPlane(accent, Modifier.fillMaxSize(0.69f))
    }
}

private val TgProxyUiState.showSshCard: Boolean
    get() = !sshSetup.updatingSaved && (registrySetupRequired || sshSetup.phase != SshSetupPhase.INPUT)

private val TgProxyUiState.showHelperWarning: Boolean
    get() = status == ProxyStatus.RUNNING && connection != ConnectionAvailability.OFFLINE &&
        helperUnavailable && !pendingApply && settings.helperEnabled && !settings.automaticHelper

@Composable
private fun Routes(
    state: TgProxyUiState,
    list: LazyListState,
    sshEntrySession: Int,
    draft: ProxySettingsUi,
    onDraftChange: (ProxySettingsUi) -> Unit,
    helperIp: String,
    onHelperIpChange: (String) -> Unit,
    actions: TgProxyActions,
    onImportLink: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier,
) {
    val running = state.status == ProxyStatus.RUNNING
    val busy = state.status == ProxyStatus.STARTING || state.status == ProxyStatus.STOPPING ||
        state.isSaving || state.checkingHelper || state.pairingStatus == PairingStatus.CONNECTING ||
        state.sshSetup.phase in setOf(SshSetupPhase.PROBING, SshSetupPhase.CONFIRM_HOST_KEY,
            SshSetupPhase.READY, SshSetupPhase.DEPLOYING, SshSetupPhase.VERIFYING)
    val dirty = draft != state.settings
    val pending = running && state.pendingApply
    var showRestartDialog by remember { mutableStateOf(false) }
    var showSsh by remember { mutableStateOf(state.sshSetup.phase != SshSetupPhase.INPUT) }
    if (showRestartDialog) {
        GlassAlertDialog(
            onDismissRequest = { showRestartDialog = false },
            title = { Text(stringResource(R.string.ui_restart_title)) },
            text = { Text(stringResource(R.string.ui_restart_body)) },
            confirmButton = {
                TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    showRestartDialog = false
                    actions.onRestartWithSettings(draft.copy())
                }) { Text(stringResource(R.string.ui_restart_confirm)) }
            },
            dismissButton = {
                TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = { showRestartDialog = false }) { Text(stringResource(R.string.ui_cancel)) }
            },
        )
    }
    LazyColumn(
        modifier.fillMaxSize().testTag("routes_content"),
        state = list,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            ScreenTitle(stringResource(R.string.ui_routes_title), stringResource(R.string.routes_simple_subtitle))
        }
        item {
            RegistryHelperCard(state, helperIp, onHelperIpChange, actions, onImportLink)
        }
        if (state.showSshCard) {
            item {
                AppCard {
                    CardHeading(AppIcon.LOCK, stringResource(R.string.routes_ssh_title))
                    BodyText(stringResource(R.string.routes_ssh_body))
                    TextButton(onClick = { showSsh = !showSsh },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("helper_setup_instructions")) {
                        Text(stringResource(R.string.registry_setup))
                    }
                    if (showSsh) HelperSshSetup(state, helperIp, actions, sshEntrySession)
                }
            }
        }
        if (state.settings.helperHost.isNotBlank()) {
            item {
                AppCard {
                    CardHeading(AppIcon.LOCK, stringResource(if (state.settings.helperRegistryManaged)
                        R.string.routes_saved_helper else R.string.routes_saved_private))
                    val endpoint = if (':' in state.settings.helperHost) "[" + state.settings.helperHost + "]:" + state.settings.helperPort
                        else state.settings.helperHost + ":" + state.settings.helperPort
                    Text(endpoint, modifier = Modifier.testTag("saved_helper_summary"), fontFamily = FontFamily.Monospace)
                    if (state.settings.helperRegistryManaged) {
                        Spacer(Modifier.height(12.dp))
                        if (state.showHelperWarning)
                            Text(stringResource(R.string.connection_helper_unavailable),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                        else BodyText(stringResource(R.string.routes_ready_status))
                        val shareable = remember(state.settings.helperHost) {
                            runCatching { ProxyLinkParser.helperLink(state.settings.helperHost) }.getOrNull()
                        }
                        if (shareable != null) {
                            TextButton(onClick = { actions.onCopyHelperLink(shareable) },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("copy_helper_link")) {
                                Glyph(AppIcon.COPY, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.link_copy_helper))
                            }
                        }
                        if (state.sshSetup.updatingSaved) {
                            BodyText(stringResource(R.string.ssh_update_notice))
                            HelperSshSetup(state, state.settings.helperHost, actions, sshEntrySession)
                        } else if (state.sshSetup.phase == SshSetupPhase.INPUT) {
                            TextButton(onClick = actions.onUpdateSavedHelper, enabled = !running && !busy,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("update_saved_helper")) {
                                Text(stringResource(R.string.ssh_update_saved))
                            }
                        }
                    } else {
                        Spacer(Modifier.height(12.dp))
                        BodyText(stringResource(R.string.routes_private_preserved))
                    }
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                    SwitchRow(stringResource(R.string.ui_helper_toggle), "helper_toggle", draft.helperEnabled, !busy) {
                        onDraftChange(draft.copy(helperEnabled = it, backupHelperHost = state.settings.backupHelperHost))
                    }
                    if (draft.helperEnabled) {
                        SwitchRow(stringResource(R.string.routes_auto_label), "automatic_helper", draft.automaticHelper, !busy) {
                            onDraftChange(draft.copy(automaticHelper = it, backupHelperHost = state.settings.backupHelperHost))
                        }
                        BodyText(stringResource(R.string.routes_auto_description))
                        if (draft.automaticHelper && draft.helperRegistryManaged) {
                            Spacer(Modifier.height(16.dp))
                            SettingsField(
                                value = draft.backupHelperHost,
                                onValueChange = { onDraftChange(draft.copy(backupHelperHost = it.take(45))) },
                                label = stringResource(R.string.routes_backup_label),
                                field = SettingsFields.BACKUP_HOST,
                                hint = stringResource(R.string.routes_backup_hint),
                                error = state.validationErrors[SettingsFields.BACKUP_HOST],
                                keyboardType = KeyboardType.Uri, enabled = !busy,
                            )
                        }
                    }
                }
            }
        }
        item {
            AppCard {
                CardHeading(AppIcon.DEVICE, stringResource(R.string.ui_local_proxy))
                SettingsField(
                    value = draft.localPort,
                    onValueChange = { onDraftChange(draft.copy(localPort = it.take(5))) },
                    label = stringResource(R.string.ui_local_port_label),
                    field = SettingsFields.LOCAL_PORT,
                    hint = stringResource(R.string.ui_port_hint), monospace = true,
                    error = state.validationErrors[SettingsFields.LOCAL_PORT],
                    keyboardType = KeyboardType.Number,
                    enabled = !busy,
                )
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                Spacer(Modifier.height(14.dp))
                if (pending) BodyText(stringResource(R.string.service_pending_apply, state.runningPort.toString()),
                    Modifier.testTag("pending_apply"))
                Text(stringResource(if (dirty) R.string.ui_unsaved else if (state.hasSavedSettings) R.string.ui_saved else R.string.ui_not_saved),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (dirty) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                if (dirty || !state.hasSavedSettings) {
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(if (running) R.string.ui_running_settings_hint else R.string.ui_stopped_settings_hint),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(12.dp))
                GlassButton(primary = true, onClick = { if (running) showRestartDialog = true else actions.onSaveSettings(draft.copy()) },
                    enabled = !busy && !state.settingsUnavailable && (dirty || pending || !state.hasSavedSettings),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("save_settings")) {
                    if (state.isSaving) {
                        CircularProgressIndicator(Modifier.size(18.dp), color = LocalContentColor.current, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(stringResource(if (state.isSaving) R.string.ui_saving else if (running) R.string.ui_restart_apply else R.string.ui_save))
                }
            }
        }
    }
}

@Composable
private fun RegistryHelperCard(
    state: TgProxyUiState,
    host: String,
    onHostChange: (String) -> Unit,
    actions: TgProxyActions,
    onImportLink: () -> Unit,
) {
    val connecting = state.pairingStatus == PairingStatus.CONNECTING
    val stopped = state.status == ProxyStatus.STOPPED || state.status == ProxyStatus.ERROR
    val sshLocked = state.sshSetup.phase in setOf(SshSetupPhase.PROBING, SshSetupPhase.CONFIRM_HOST_KEY, SshSetupPhase.READY, SshSetupPhase.DEPLOYING, SshSetupPhase.VERIFYING)
    val enabled = stopped && !connecting && !state.isSaving && !state.checkingHelper && !sshLocked
    AppCard {
        CardHeading(AppIcon.ROUTES, stringResource(R.string.routes_ip_title))
        BodyText(stringResource(R.string.routes_ip_body))
        Spacer(Modifier.height(16.dp))
        SettingsField(
            value = host,
            onValueChange = { onHostChange(it.take(128)) },
            label = stringResource(R.string.registry_ip),
            field = PairingFields.HOST,
            error = state.pairingValidationErrors[PairingFields.HOST],
            keyboardType = KeyboardType.Uri, monospace = true,
            enabled = enabled,
        )
        if (!stopped) {
            Spacer(Modifier.height(12.dp))
            BodyText(stringResource(R.string.registry_stop_first))
        }
        // A previous successful registration does not verify a newly typed IP.
        val message = state.pairingMessage.takeUnless {
            state.pairingStatus == PairingStatus.SUCCESS && host.trim() != state.settings.helperHost
        }
        message?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, style = MaterialTheme.typography.bodyMedium,
                color = if (state.pairingStatus == PairingStatus.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("registry_message"))
        }
        Spacer(Modifier.height(16.dp))
        GlassButton(primary = true, onClick = { actions.onConnectHelperIp(host.trim()) }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("connect_helper_ip")) {
            if (connecting) {
                CircularProgressIndicator(Modifier.size(18.dp), color = LocalContentColor.current, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
            }
            Text(stringResource(if (connecting) R.string.ui_pair_connecting else R.string.registry_connect))
        }
        if (connecting) {
            TextButton(onClick = actions.onCancelHelperConnect, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("cancel_helper_ip")) {
                Text(stringResource(R.string.registry_cancel))
            }
        }
        Spacer(Modifier.height(10.dp))
        GlassButton(onClick = onImportLink, enabled = !state.checkingHelper,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("import_link_routes")) {
            Glyph(AppIcon.LINK, Modifier.size(19.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.link_open), textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun SettingsField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    field: String,
    hint: String? = null,
    error: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    monospace: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        supportingText = if (error != null || hint != null) { { Text(error ?: hint.orEmpty()) } } else null,
        isError = error != null,
        enabled = enabled,
        singleLine = singleLine,
        minLines = 1,
        maxLines = if (singleLine) 1 else 4,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = keyboardType,
            imeAction = if (field == SettingsFields.LOCAL_PORT) ImeAction.Done else ImeAction.Next,
        ),
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default),
        modifier = Modifier.fillMaxWidth().testTag("field_$field"),
        shape = RoundedCornerShape(14.dp),
        colors = glassFieldColors(),
    )
}

@Composable
private fun replyRoute(route: RouteKind) = stringResource(when (route) {
    RouteKind.DIRECT_WSS -> R.string.connection_route_direct
    RouteKind.RELAY_WSS -> R.string.connection_route_relay
    RouteKind.HELPER_TLS -> R.string.connection_route_helper
})

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Journal(state: TgProxyUiState, actions: TgProxyActions, contentPadding: PaddingValues) {
    var filter by rememberSaveable { mutableIntStateOf(0) }
    val levels = listOf(null, LogLevel.INFO, LogLevel.WARNING, LogLevel.ERROR)
    val boundedEntries = remember(state.journal) { state.journal.takeLast(200) }
    val entries = remember(boundedEntries, filter) {
        boundedEntries.asReversed().filter { levels[filter] == null || it.level == levels[filter] }
    }

    LazyColumn(
        Modifier.fillMaxSize().testTag("journal_content"),
        contentPadding = contentPadding,
    ) {
        item(key = "journal_header") {
            ScreenTitle(stringResource(R.string.ui_journal_title), stringResource(R.string.ui_journal_subtitle))
            val quality = state.metrics.quality
            if (state.status == ProxyStatus.RUNNING && state.connection != ConnectionAvailability.OFFLINE &&
                (quality.chatRoute != null || quality.mediaRoute != null)) {
                Spacer(Modifier.height(12.dp))
                AppCard {
                    CardHeading(AppIcon.ROUTES, stringResource(R.string.connection_last_routes))
                    quality.chatRoute?.let {
                        BodyText(stringResource(R.string.connection_chats) + " · " + replyRoute(it), Modifier.testTag("chat_route"))
                    }
                    quality.mediaRoute?.let {
                        BodyText(stringResource(R.string.connection_media) + " · " + replyRoute(it), Modifier.testTag("media_route"))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            JournalFilters(filter) { filter = it }
            if (boundedEntries.isNotEmpty()) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = actions.onCopyJournal, modifier = Modifier.heightIn(min = 48.dp).testTag("journal_copy")) {
                        Glyph(AppIcon.COPY, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_copy_journal))
                    }
                    TextButton(onClick = actions.onClearJournal, modifier = Modifier.heightIn(min = 48.dp).testTag("journal_clear")) {
                        Text(stringResource(R.string.ui_clear_journal), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else Spacer(Modifier.height(14.dp))
        }
        if (entries.isEmpty()) {
            item {
                AppCard {
                    Column(Modifier.fillMaxWidth().padding(vertical = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Glyph(AppIcon.JOURNAL, Modifier.size(36.dp), MaterialTheme.colorScheme.primary)
                        Text(
                            stringResource(if (boundedEntries.isEmpty()) R.string.ui_empty_journal_title else R.string.ui_empty_filter_title),
                            style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
                        )
                        Text(
                            stringResource(if (boundedEntries.isEmpty()) R.string.ui_empty_journal_body else R.string.ui_empty_filter_body),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        } else {
            items(entries, key = { it.id }) { entry -> JournalEvent(entry) }
        }
    }
}

@Composable
private fun JournalFilters(selected: Int, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val labels = listOf(R.string.ui_filter_all, R.string.ui_filter_info, R.string.ui_filter_warning, R.string.ui_filter_error)
    BoxWithConstraints(Modifier.fillMaxWidth().glassSurface(radius = 17.dp).padding(4.dp).selectableGroup()) {
        val columns = if (maxWidth < 312.dp * LocalDensity.current.fontScale) 2 else 4
        Column {
            labels.indices.chunked(columns).forEach { group ->
                Row {
                    group.forEach { index ->
                        val active = index == selected
                        Box(
                            Modifier.weight(1f).clip(RoundedCornerShape(13.dp))
                                .background(if (active) colors.primaryContainer else Color.Transparent)
                                .testTag("journal_filter_$index")
                                .selectable(active, role = Role.RadioButton) { onSelect(index) }
                                .heightIn(min = 48.dp).padding(horizontal = 3.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(stringResource(labels[index]), textAlign = TextAlign.Center,
                                color = if (active) colors.primary else colors.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JournalEvent(entry: JournalEntry) {
    val color = logColor(entry.level)
    val levelLabel = stringResource(when (entry.level) {
        LogLevel.INFO -> R.string.ui_event_info
        LogLevel.WARNING -> R.string.ui_event_warning
        LogLevel.ERROR -> R.string.ui_event_error
    })
    Column(Modifier.fillMaxWidth().testTag("journal_event_${entry.id}").semantics(mergeDescendants = true) {}) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.padding(top = 5.dp).size(8.dp).background(color, CircleShape))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(levelLabel, Modifier.padding(end = 8.dp), style = MaterialTheme.typography.labelMedium, color = color)
                    Text(entry.timestamp, style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(entry.message, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun logColor(level: LogLevel): Color = when (level) {
    LogLevel.INFO -> MaterialTheme.colorScheme.primary
    LogLevel.WARNING -> if (MaterialTheme.colorScheme.background.luminance() < 0.3f) Color(0xFFE8BE73) else GlassPalette.lightWarning
    LogLevel.ERROR -> MaterialTheme.colorScheme.error
}

@Composable
private fun AppCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    GlassPanel(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), content = content) }
}

@Composable
internal fun CardHeading(icon: AppIcon, title: String, bottomSpace: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val accent = MaterialTheme.colorScheme.primary
        Glyph(icon, Modifier.size(21.dp), accent)
        Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    }
    if (bottomSpace) Spacer(Modifier.height(12.dp))
}

@Composable
private fun BodyText(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier = modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ScreenTitle(title: String, subtitle: String) {
    Column(Modifier.padding(horizontal = 4.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
        BodyText(subtitle)
    }
}

@Composable
private fun Notice(text: String, error: Boolean) {
    val colors = MaterialTheme.colorScheme
    Text(
        text,
        Modifier.fillMaxWidth().glassSurface(radius = 16.dp, tint = if (error) colors.error else colors.secondary)
            .padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = if (error) colors.error else colors.onSurface,
    )
}

internal enum class AppIcon { OVERVIEW, ROUTES, JOURNAL, HELP, PLAY, STOP, NETWORK, OFFLINE, LINK, UPDATE, RECONNECT, TELEGRAM, DEVICE, LOCK, EYE, EYE_OFF, COPY, CHEVRON_UP, CHEVRON_DOWN }

/** Small original line icons, without a font or an extended icon dependency. */
@Composable
private fun Glyph(icon: AppIcon, modifier: Modifier = Modifier, color: Color = LocalContentColor.current) {
    Canvas(modifier.size(24.dp)) {
        val sx = size.width / 24f
        val sy = size.height / 24f
        val stroke = Stroke(width = 1.7f * sx, cap = StrokeCap.Round)
        fun point(x: Float, y: Float) = Offset(x * sx, y * sy)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(color, point(x1, y1), point(x2, y2), 1.7f * sx, StrokeCap.Round)
        fun box(x: Float, y: Float, w: Float, h: Float, r: Float = 1.5f) = drawRoundRect(color, point(x, y), Size(w * sx, h * sy), CornerRadius(r * sx), style = stroke)
        when (icon) {
            AppIcon.OVERVIEW -> { box(3f, 3f, 7f, 7f); box(14f, 3f, 7f, 7f); box(3f, 14f, 7f, 7f); box(14f, 14f, 7f, 7f) }
            AppIcon.ROUTES -> { line(4f, 7f, 20f, 7f); line(16f, 3f, 20f, 7f); line(20f, 7f, 16f, 11f); line(20f, 17f, 4f, 17f); line(4f, 17f, 8f, 13f); line(4f, 17f, 8f, 21f) }
            AppIcon.JOURNAL -> { box(4f, 3f, 16f, 18f, 2f); line(8f, 8f, 16f, 8f); line(8f, 12f, 16f, 12f); line(8f, 16f, 13f, 16f) }
            AppIcon.HELP -> {
                drawCircle(color, 9f * sx, point(12f, 12f), style = stroke)
                drawPath(Path().apply { moveTo(9f*sx, 9f*sy); cubicTo(9f*sx, 5f*sy, 17f*sx, 6f*sy, 15f*sx, 11f*sy); lineTo(12f*sx, 13f*sy); lineTo(12f*sx, 14f*sy) }, color, style = stroke)
                drawCircle(color, 0.9f*sx, point(12f, 17f))
            }
            AppIcon.PLAY -> { drawPath(Path().apply { moveTo(8f * sx, 4f * sy); lineTo(20f * sx, 12f * sy); lineTo(8f * sx, 20f * sy); close() }, color) }
            AppIcon.STOP -> drawRoundRect(color, point(5f, 5f), Size(14f * sx, 14f * sy), CornerRadius(2f * sx))
            AppIcon.NETWORK, AppIcon.OFFLINE -> {
                drawCircle(color, 9.5f * sx, point(12f, 12f), style = stroke)
                drawOval(color, point(8f, 2.5f), Size(8f * sx, 19f * sy), style = stroke)
                line(3f, 12f, 21f, 12f)
                if (icon == AppIcon.OFFLINE) line(2f, 2f, 22f, 22f)
            }
            AppIcon.LINK -> {
                drawArc(color, 45f, 180f, false, point(2f, 12f), Size(10f * sx, 10f * sy), style = stroke)
                drawArc(color, 225f, 180f, false, point(12f, 2f), Size(10f * sx, 10f * sy), style = stroke)
                line(3.5f, 13.5f, 8f, 9f)
                line(10.5f, 20.5f, 15f, 16f)
                line(13.5f, 3.5f, 9f, 8f)
                line(20.5f, 10.5f, 16f, 15f)
                line(8f, 16f, 16f, 8f)
            }
            AppIcon.UPDATE -> {
                line(12f, 3f, 12f, 15f)
                line(7f, 10f, 12f, 15f)
                line(17f, 10f, 12f, 15f)
                line(4f, 16f, 4f, 20f)
                line(4f, 20f, 20f, 20f)
                line(20f, 20f, 20f, 16f)
            }
            AppIcon.RECONNECT -> {
                drawArc(color, 0f, 307f, false, point(3f, 3f), Size(18f * sx, 18f * sy), style = stroke)
                line(12f, 6f, 18f, 6f)
                line(18f, 6f, 18f, 0.9f)
            }
            AppIcon.TELEGRAM -> {
                val p = Path().apply { moveTo(3f * sx, 11f * sy); lineTo(21f * sx, 4f * sy); lineTo(17f * sx, 21f * sy); lineTo(10f * sx, 15f * sy); lineTo(3f * sx, 11f * sy); close() }
                drawPath(p, color, style = stroke); line(10f, 15f, 16f, 9f)
            }
            AppIcon.DEVICE -> { box(6f, 2f, 12f, 20f, 3f); line(10f, 18f, 14f, 18f) }
            AppIcon.LOCK -> { box(4f, 10f, 16f, 11f, 2f); drawArc(color, 180f, 180f, false, point(7f, 2f), Size(10f * sx, 16f * sy), style = stroke); line(12f, 14f, 12f, 17f) }
            AppIcon.EYE, AppIcon.EYE_OFF -> {
                val p = Path().apply { moveTo(2f * sx, 12f * sy); quadraticTo(12f * sx, 0f, 22f * sx, 12f * sy); quadraticTo(12f * sx, 24f * sy, 2f * sx, 12f * sy) }
                drawPath(p, color, style = stroke); drawCircle(color, 3f * sx, point(12f, 12f), style = stroke)
                if (icon == AppIcon.EYE_OFF) line(3f, 3f, 21f, 21f)
            }
            AppIcon.COPY -> { box(8f, 7f, 12f, 14f, 2f); line(4f, 17f, 4f, 3f); line(4f, 3f, 15f, 3f) }
            AppIcon.CHEVRON_UP -> { line(5f, 15f, 12f, 8f); line(12f, 8f, 19f, 15f) }
            AppIcon.CHEVRON_DOWN -> { line(5f, 9f, 12f, 16f); line(12f, 16f, 19f, 9f) }
        }
    }
}
