package com.macle.royaleassist.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.macle.royaleassist.cache.CacheTtl
import com.macle.royaleassist.lookup.BattleLog
import com.macle.royaleassist.lookup.LookupChain
import com.macle.royaleassist.lookup.LookupResult
import com.macle.royaleassist.lookup.OfficialApi
import com.macle.royaleassist.lookup.RoyaleApiHealth
import com.macle.royaleassist.lookup.RoyaleApiStatus
import com.macle.royaleassist.lookup.ScreenHint
import com.macle.royaleassist.ocr.ScanRegion
import com.macle.royaleassist.overlay.DeckGrid
import com.macle.royaleassist.overlay.Panel
import com.macle.royaleassist.overlay.PanelState
import com.macle.royaleassist.settings.OverlayPrefs
import com.macle.royaleassist.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The setup screen: permissions and bubble ([overlay], Android only), overlay look, scan region
 * (Android only), lookup settings and the debug lookup; [scans] adds the saved-scans controls.
 * Without [overlay] (iOS) the intro describes the name lookup and screenshot scan, and the
 * bubble-only rows are hidden; [capture] (iOS) adds the screen broadcast and picture-in-picture
 * bubble steps and "Scan now".
 */
@Composable
fun SetupScreen(
    settings: Settings,
    lookup: LookupChain,
    navigator: AppNavigator,
    overlay: OverlayControls? = null,
    scans: ScanArchive? = null,
    /** iOS screen reading (broadcast + picture-in-picture bubble); null hides that section. */
    capture: ScreenCaptureControls? = null,
    /** Extra content under the title (the iOS shell puts its name lookup there). */
    topContent: (@Composable () -> Unit)? = null,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var canOverlay by remember { mutableStateOf(overlay?.canDrawOverlays() ?: false) }
    val noStatus = remember { MutableStateFlow(OverlayStatus()) }
    val status by (overlay?.status ?: noStatus).collectAsState()
    val savedToken by settings.apiToken.collectAsState(initial = null)
    val region by settings.scanRegion.collectAsState(initial = ScanRegion.DEFAULT)
    val fullFallback by settings.fullScreenFallback.collectAsState(initial = false)
    var tokenField by remember { mutableStateOf("") }
    var tokenSaved by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("Macle") }
    var clanQuery by remember { mutableStateOf("Kings & Queens") }
    var lookupBusy by remember { mutableStateOf(false) }
    var lookupResult by remember { mutableStateOf<LookupResult?>(null) }
    var noClanQuery by remember { mutableStateOf(false) }
    var leagueQuery by remember { mutableStateOf("") }
    var page by remember { mutableStateOf("Home") }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) { canOverlay = overlay?.canDrawOverlays() ?: false }
    }

    val prefs by settings.overlayPrefs.collectAsState(initial = OverlayPrefs())
    val cacheTtl by settings.cacheTtl.collectAsState(initial = CacheTtl.DEFAULT)
    val royaleApi by RoyaleApiHealth.shared.state.collectAsState()
    val saveScans by settings.saveScans.collectAsState(initial = scans?.saveByDefault ?: false)
    var scanStats by remember { mutableStateOf(0 to 0L) }
    if (scans != null) LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) { scanStats = scans.stats() }
    }
    fun setOverlay(change: (OverlayPrefs) -> OverlayPrefs) { scope.launch { settings.updateOverlayPrefs(change) } }

    Column(
        Modifier
            .fillMaxSize()
            .background(Royal.Night)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.padding(horizontal = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(46.dp).clip(RoundedCornerShape(15.dp))
                        .background(Brush.linearGradient(listOf(Royal.Gold, Royal.Elixir))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("RA", style = MaterialTheme.typography.titleMedium, color = Royal.Night)
                }
                Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f)) {
                    Text("CLASH ROYALE COMPANION", style = MaterialTheme.typography.labelSmall, color = Royal.Elixir)
                    Text("RoyaleAssist", style = MaterialTheme.typography.headlineSmall, color = Royal.Parchment)
                }
                Pill("History", primary = false) { navigator.openHistory() }
            }
            Spacer(Modifier.height(2.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF393467), Color(0xFF202A43), Color(0xFF151A2B))))
                    .border(1.dp, Royal.Gold.copy(alpha = 0.30f), RoundedCornerShape(26.dp))
                    .padding(20.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (overlay != null && status.running) "● BUBBLE ACTIVE" else if (overlay != null) "● BATTLE COMPANION"
                        else if (capture != null) "● SCREEN SCAN" else "● PLAYER SEARCH",
                        style = MaterialTheme.typography.labelSmall,
                        color = Royal.Elixir,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        when (royaleApi.status) {
                            RoyaleApiStatus.Verified -> "API READY"
                            RoyaleApiStatus.NeedsVerification -> "VERIFY API"
                            RoyaleApiStatus.Unknown -> "CHECKING API"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = when (royaleApi.status) {
                            RoyaleApiStatus.Verified -> Royal.Elixir
                            RoyaleApiStatus.NeedsVerification -> Royal.Danger
                            RoyaleApiStatus.Unknown -> Royal.Mist
                        },
                    )
                }
                Spacer(Modifier.height(20.dp))
                Text("Know every move.", style = MaterialTheme.typography.headlineSmall, color = Royal.Parchment)
                Spacer(Modifier.height(5.dp))
                Text(
                    "Identify opponents. Confirm their profile. Explore the decks they actually play.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Royal.Mist,
                )
                Spacer(Modifier.height(17.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    HeroTag("SCAN")
                    HeroTag("VERIFY")
                    HeroTag("DECK HISTORY")
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            ChoiceChip("Home", selected = page == "Home") { page = "Home" }
            ChoiceChip("Overlay", selected = page == "Overlay") { page = "Overlay" }
            ChoiceChip("Advanced", selected = page == "Advanced") { page = "Advanced" }
        }

        if (page == "Home") {
            if (capture != null) CaptureSection(capture, prefs.decksToShow, navigator)
            topContent?.invoke()
            if (overlay != null) QuickLookup(lookup, settings, navigator)
            if (overlay != null) SectionCard("Permissions") {
            Step(
                done = canOverlay,
                title = "Show the bubble over other apps",
                body = "Android asks you to switch on \"Display over other apps\" for royaleAssist.",
                action = if (canOverlay) null else "Open setting" to {
                    overlay.openOverlayPermission()
                },
            )
            Step(
                done = status.capturing,
                title = "Allow screen capture",
                body = "Needed to read names off the game screen. Android may ask again after a restart or when the phone locks; the bubble then asks for you.",
                action = (if (status.capturing) "Ask again" else "Allow") to {
                    if (!status.running && canOverlay) overlay.startBubble()
                    overlay.requestCapture()
                },
            )
            Step(
                done = status.running,
                title = if (status.running) "Bubble is on" else "Start the bubble",
                body = "The bubble stays on top of the game until you stop it here or from the notification.",
                action = if (status.running) "Stop bubble" to { overlay.stopBubble() }
                else "Start bubble" to { if (canOverlay) overlay.startBubble() },
                last = true,
            )
        }

        }
        if (page == "Overlay") {
        SectionCard("Overlay") {
            if (overlay != null) SliderRow(
                label = "Bubble opacity",
                value = prefs.bubbleAlpha,
                valueText = "${(prefs.bubbleAlpha * 100).roundToInt()}%",
                range = OverlayPrefs.MIN_ALPHA..1f,
                steps = 13,
            ) { v -> setOverlay { it.copy(bubbleAlpha = v) } }
            SliderRow(
                label = "Panel opacity",
                value = prefs.panelAlpha,
                valueText = "${(prefs.panelAlpha * 100).roundToInt()}%",
                range = OverlayPrefs.MIN_ALPHA..1f,
                steps = 13,
            ) { v -> setOverlay { it.copy(panelAlpha = v) } }
            SliderRow(
                label = "Size",
                value = prefs.scale,
                valueText = sizeLabel(prefs.scale),
                range = 0.75f..1.5f,
                steps = 14,
            ) { v -> setOverlay { it.copy(scale = v) } }
            SliderRow(
                label = "Hide results after",
                value = prefs.autoHideSeconds.toFloat(),
                valueText = if (prefs.alwaysPin) "never" else "${prefs.autoHideSeconds} s",
                range = 2f..30f,
                steps = 27,
                enabled = !prefs.alwaysPin,
                note = "Deck cards stay at least 10 s; the deck arrows restart the timer.",
            ) { v -> setOverlay { it.copy(autoHideSeconds = v.roundToInt()) } }
            SwitchRow(
                title = "Always pin",
                body = "Results stay until you close them.",
                checked = prefs.alwaysPin,
            ) { on -> setOverlay { it.copy(alwaysPin = on) } }
            if (overlay != null) SwitchRow(
                title = "Auto-detect VS",
                body = "While screen capture is active, watches for the Clash Royale VS intro and scans once per match. Uses occasional screen captures and OCR.",
                checked = prefs.autoDetectVs,
            ) { on -> setOverlay { it.copy(autoDetectVs = on) } }
            SwitchRow(
                title = "Show only recent decks",
                body = "The card shows the opponent's recent unique decks (card icons only) instead of stats. Pin it to see levels, when each deck was played, and the stats.",
                checked = prefs.deckOnly,
            ) { on -> setOverlay { it.copy(deckOnly = on) } }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Recent decks", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        when (prefs.decksToShow) {
                            1 -> "The deck from the last battle."
                            else -> "The last ${prefs.decksToShow} unique decks, newest first; use the arrows on the card to step through them."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = Royal.Mist,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (1..3).forEach { n -> ChoiceChip("$n", selected = prefs.decksToShow == n) { setOverlay { it.copy(decksToShow = n) } } }
                }
            }
        }

        if (overlay != null) SectionCard("Scan region") {
            Text(
                "Only this part of the screen is read, which is much faster than the whole screen. " +
                    "Open a battle, long-press the bubble (or tap Set scan region and switch to the game), " +
                    "then drag the box over the opponent's name and clan.",
                style = MaterialTheme.typography.bodySmall,
                color = Royal.Mist,
            )
            Text(
                "Now: x ${(region.left * 100).toInt()}–${(region.right * 100).toInt()}%, " +
                    "y ${(region.top * 100).toInt()}–${(region.bottom * 100).toInt()}% of the screen",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                Pill("Set scan region", primary = true) {
                    if (canOverlay) overlay.editRegion()
                }
                Pill("Show scan region", primary = false) {
                    if (canOverlay) overlay.showRegion()
                }
            }
            SwitchRow(
                title = "Full-screen fallback",
                body = "If the region has no name, read the whole screen too. Slower.",
                checked = fullFallback,
            ) { on -> scope.launch { settings.setFullScreenFallback(on) } }
        }

        }
        if (page == "Advanced") {
        SectionCard("Lookup") {
            Text(
                "Clash Royale API token (optional). With a token the card shows wins, losses and the deck from the official API, " +
                    "and players can be found through their clan. Create a key at developer.clashroyale.com with the IP " +
                    "${OfficialApi.PROXY_IP} (the RoyaleAPI proxy).",
                style = MaterialTheme.typography.bodySmall,
                color = Royal.Mist,
            )
            Spacer(Modifier.height(8.dp))
            RoyalField(
                value = tokenField,
                onChange = { tokenField = it; tokenSaved = false },
                label = if (savedToken != null) "Token saved, paste to replace" else "Paste token",
                secret = true,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                Pill("Save token", primary = true) {
                    scope.launch { settings.setApiToken(tokenField); tokenField = ""; tokenSaved = true }
                }
                if (savedToken != null) Pill("Remove token", primary = false) {
                    scope.launch { settings.setApiToken(null); tokenSaved = false }
                }
            }
            if (tokenSaved) Text("Token saved.", color = Royal.Gold, style = MaterialTheme.typography.bodySmall)
            Text(
                "Without a token, lookups use royaleapi.com, which asks for a one-time browser check.",
                style = MaterialTheme.typography.bodySmall,
                color = Royal.Mist,
                modifier = Modifier.padding(top = 10.dp),
            )
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Pill("Verify RoyaleAPI", primary = false) { navigator.openVerify(query) }
                // Probed on app foreground and while the bubble is up (RoyaleApiHealth).
                Text(
                    when (royaleApi.status) {
                        RoyaleApiStatus.Verified -> "RoyaleAPI: verified"
                        RoyaleApiStatus.NeedsVerification -> "RoyaleAPI: needs verification"
                        RoyaleApiStatus.Unknown -> "RoyaleAPI: not checked yet"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when (royaleApi.status) {
                        RoyaleApiStatus.Verified -> Royal.Gold
                        RoyaleApiStatus.NeedsVerification -> Royal.Danger
                        RoyaleApiStatus.Unknown -> Royal.Mist
                    },
                    maxLines = 1,
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
            Text("Cache for", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 14.dp))
            Text(
                "A player scanned again within this time is shown instantly from the phone, without network. Refresh in the pinned card fetches fresh data.",
                style = MaterialTheme.typography.bodySmall,
                color = Royal.Mist,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                CacheTtl.entries.forEach { t ->
                    ChoiceChip(t.label, selected = t == cacheTtl) { scope.launch { settings.setCacheTtl(t) } }
                }
            }
        }

        SectionCard("Debug") {
            Text(
                "Type a player name (or a #tag) to check the lookup without the game. Uses the settings above, including the deck view.",
                style = MaterialTheme.typography.bodySmall,
                color = Royal.Mist,
            )
            Spacer(Modifier.height(8.dp))
            RoyalField(value = query, onChange = { query = it }, label = "Player name or #tag")
            Spacer(Modifier.height(6.dp))
            RoyalField(value = clanQuery, onChange = { clanQuery = it }, label = "Clan name (optional)")
            SwitchRow(
                title = "No clan",
                body = "The opponent's clan slot showed \"No Clan\". Clan name above is ignored.",
                checked = noClanQuery,
            ) { noClanQuery = it }
            Spacer(Modifier.height(6.dp))
            RoyalField(value = leagueQuery, onChange = { leagueQuery = it.filter(Char::isDigit) }, label = "League shown on screen (optional)")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                Pill(if (lookupBusy) "Looking up..." else "Look up", primary = true) {
                    if (!lookupBusy) scope.launch {
                        lookupBusy = true
                        val hint = ScreenHint(
                            clan = clanQuery.ifBlank { null }.takeUnless { noClanQuery },
                            noClan = noClanQuery,
                            league = leagueQuery.toIntOrNull(),
                        )
                        lookupResult = lookup.lookup(query, hint)
                        lookupBusy = false
                    }
                }
            }
            lookupResult?.let { ResultCard(it) }

            if (scans != null) {
            Text("Saved scans", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 16.dp))
            SwitchRow(
                title = "Save scans for debugging",
                body = "Each manual or automatic VS scan keeps its screenshot, OCR text, selected name, confidence and lookup steps (last ${scans.keep}). Screenshots can contain player names and clan names; share an export only when needed.",
                checked = saveScans,
            ) { on -> scope.launch { settings.setSaveScans(on) } }
            Text(
                "Scans saved: ${scanStats.first} (${formatDecimal(scanStats.second / 1_048_576.0, 1)} MB)",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 6.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                Pill("Export debug bundle", primary = true) {
                    scope.launch { scans.export() }
                }
                Pill("Clear saved scans", primary = false) {
                    scope.launch {
                        scans.clear()
                        scanStats = scans.stats()
                    }
                }
            }
            }
        }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * iOS screen reading: start the system screen broadcast, show the picture-in-picture bubble, and
 * "Scan now" for when royaleAssist itself is on screen next to the game (Split View, Slide Over).
 */
@Composable
private fun CaptureSection(capture: ScreenCaptureControls, decksToShow: Int, navigator: AppNavigator) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val st by capture.status.collectAsState()
    val result by capture.lastScan.collectAsState()
    val deckIndex by capture.deckIndex.collectAsState()
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                capture.refresh()
                kotlinx.coroutines.delay(1000)
            }
        }
    }
    SectionCard("Bubble over the game") {
        val age = st.frameAgeSeconds
        Step(
            done = st.captureRunning,
            title = if (st.captureRunning) "Screen capture is on" else "Start screen capture",
            body = "iOS records the screen for royaleAssist while you play; frames stay on the device and only the newest is kept. " +
                "Tap the button, choose royaleAssist and Start Broadcast. Stop it from Control Center or the red recording pill." +
                when {
                    st.captureRunning && age != null -> " Newest frame ${age} s ago."
                    st.captureRunning -> " No frame yet."
                    else -> ""
                },
            action = (if (st.captureRunning) "Stop or restart capture" else "Start screen capture") to { capture.startCapture() },
        )
        Step(
            done = st.bubbleShown,
            title = if (st.bubbleShown) "Bubble is on" else "Show the bubble",
            body = if (!st.bubbleSupported) "Picture in picture is not available on this device."
            else "A picture-in-picture window floats over the game. In a battle tap it, then play: the opponent is read and their recent decks stay up until the next scan. " +
                "The skip buttons step through the decks. Drag the window aside or to the edge of the screen to tuck it away.",
            action = when {
                !st.bubbleSupported -> null
                st.bubbleShown -> "Hide bubble" to { capture.hideBubble() }
                else -> "Show bubble" to { capture.showBubble() }
            },
        )
        Step(
            done = false,
            title = "Scan now",
            body = "With royaleAssist beside the game (Split View or Slide Over), read the newest captured frame here.",
            action = (if (st.scanning) "Scanning..." else "Scan now") to { if (!st.scanning) capture.scanNow() },
            last = true,
        )
        st.message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Royal.Gold, modifier = Modifier.padding(top = 10.dp))
        }
        val shown = result
        if (shown != PanelState.Hidden) {
            Spacer(Modifier.height(12.dp))
            Panel(
                state = shown,
                pinned = true,
                onPin = {},
                onClose = { capture.clearScan() },
                onRetry = { capture.scanNow() },
                onPickLine = { line -> capture.pickLine(line) },
                onVerify = {
                    val q = (shown as? PanelState.Result)?.result?.query ?: (shown as? PanelState.NotFound)?.pick?.name?.text
                    navigator.openVerify(q)
                },
                alpha = 1f,
                deckOnly = true,
                onOpenWeb = { navigator.openPlayerPage(it) },
                showCloseHint = false,
                decksToShow = decksToShow,
                deckIndex = deckIndex,
                onDeckStep = { delta -> capture.stepDeck(delta) },
            )
        }
    }
}

private fun sizeLabel(scale: Float): String {
    val name = when {
        scale < 0.9f -> "Small"
        scale <= 1.1f -> "Medium"
        else -> "Large"
    }
    return "$name, ${formatDecimal(scale.toDouble(), 2)}x"
}

@Composable
private fun HeroTag(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = Royal.Parchment,
        modifier = Modifier.clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = 0.08f))
            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun ChoiceChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = if (selected) Royal.Night else Royal.Gold,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) Royal.Gold else Color.Transparent)
            .border(1.dp, Royal.Gold, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Royal.Navy)
            .border(1.dp, Royal.Slate.copy(alpha = 0.7f), RoundedCornerShape(20.dp))
            .padding(17.dp)
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = Royal.Gold)
        Spacer(Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun SliderRow(
    label: String,
    value: Float,
    valueText: String,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    enabled: Boolean = true,
    note: String? = null,
    onChange: (Float) -> Unit,
) {
    // Local state keeps dragging smooth; the value is saved when the finger lifts.
    var local by remember(value) { mutableStateOf(value) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(valueText, style = MaterialTheme.typography.bodyMedium, color = Royal.Gold)
    }
    if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = Royal.Mist)
    Slider(
        value = local,
        onValueChange = { local = it },
        onValueChangeFinished = { onChange(local) },
        valueRange = range,
        steps = steps,
        enabled = enabled,
        colors = SliderDefaults.colors(thumbColor = Royal.Gold, activeTrackColor = Royal.Gold, inactiveTrackColor = Royal.Slate),
    )
}

@Composable
private fun SwitchRow(title: String, body: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(body, style = MaterialTheme.typography.bodySmall, color = Royal.Mist)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = Royal.Gold, checkedThumbColor = Royal.Night),
        )
    }
}

@Composable
private fun Step(done: Boolean, title: String, body: String, action: Pair<String, () -> Unit>?, last: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(bottom = if (last) 0.dp else 16.dp)) {
        Box(
            Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(if (done) Royal.Gold else Color.Transparent)
                .border(2.dp, Royal.Gold, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (done) Text("✓", color = Royal.Night, style = MaterialTheme.typography.labelSmall)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Royal.Parchment)
            Text(body, style = MaterialTheme.typography.bodySmall, color = Royal.Mist)
            if (action != null) {
                Spacer(Modifier.height(6.dp))
                Pill(action.first, primary = !done, onClick = action.second)
            }
        }
    }
}

@Composable
private fun RoyalField(value: String, onChange: (String) -> Unit, label: String, secret: Boolean = false) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Royal.Gold,
            unfocusedBorderColor = Royal.Slate,
            focusedLabelColor = Royal.Gold,
            cursorColor = Royal.Gold,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun Pill(text: String, primary: Boolean, onClick: () -> Unit) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = if (primary) Royal.Night else Royal.Gold,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (primary) Royal.Gold else Color.Transparent)
            .border(1.5.dp, Royal.Gold, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
    )
}

@Composable
private fun ResultCard(r: LookupResult) {
    Column(
        Modifier
            .padding(top = 14.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Royal.Navy)
            .padding(14.dp)
    ) {
        val s = r.stats
        if (s != null) {
            Text(s.name, style = MaterialTheme.typography.headlineSmall, color = Royal.Elixir)
            Text("#${s.tag}", style = MaterialTheme.typography.titleMedium, color = Royal.Gold)
            Text(
                (if (r.strongMatch) "Match" else "Best guess") + " (${(r.confidence * 100).toInt()}%) for ${r.hint.describe()}" +
                    (r.note?.let { ". $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = if (r.strongMatch) Royal.Mist else Royal.Gold,
            )
            if (r.alternatives.isNotEmpty()) {
                Text(
                    "Other candidates: " + r.alternatives.joinToString { "${it.name} #${it.tag} (${it.clanName ?: "no clan"})" },
                    style = MaterialTheme.typography.labelSmall,
                    color = Royal.Mist,
                )
            }
            s.clanName?.let { Text(it + (s.clanTag?.let { t -> "  #$t" } ?: ""), style = MaterialTheme.typography.bodyMedium) }
            if (r.recentDecks.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("Recent unique decks (${r.lastBattle?.source ?: ""})", style = MaterialTheme.typography.labelSmall, color = Royal.Mist)
                r.recentDecks.forEach { d ->
                    Box(Modifier.width(260.dp).padding(top = 4.dp)) { DeckGrid(d.cards) }
                    Text(BattleLog.usageLine(d), style = MaterialTheme.typography.labelSmall, color = Royal.Mist)
                }
                Spacer(Modifier.height(6.dp))
            } else r.lastBattle?.let { b ->
                Spacer(Modifier.height(8.dp))
                Text("Last battle deck", style = MaterialTheme.typography.labelSmall, color = Royal.Mist)
                Box(Modifier.width(260.dp)) { DeckGrid(b) }
                Text(
                    listOfNotNull(b.mode, BattleLog.relative(b.time)).joinToString(", ") + " (${b.source})",
                    style = MaterialTheme.typography.labelSmall,
                    color = Royal.Mist,
                )
                Spacer(Modifier.height(6.dp))
            }
            r.lastBattleError?.let { Text("Last battle: $it", style = MaterialTheme.typography.labelSmall, color = Royal.Gold) }
            val facts = listOfNotNull(
                s.trophies?.let { "Trophies $it" + (s.bestTrophies?.let { b -> " (best $b)" } ?: "") },
                s.expLevel?.let { "Level $it" },
                if (s.wins != null && s.losses != null) "Wins ${s.wins}, losses ${s.losses}" else null,
                s.threeCrownWins?.let { "Three-crown wins $it" },
                s.battleCount?.let { "Games $it" },
                s.arena,
                s.deck.takeIf { it.isNotEmpty() }?.let { "Deck: " + it.joinToString() },
            ) + s.extra.map { "${it.first}: ${it.second}" }
            facts.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            Text("Stats from ${s.source}", style = MaterialTheme.typography.labelSmall, color = Royal.Mist)
        } else {
            Text(r.error ?: "Not found", color = Royal.Danger, style = MaterialTheme.typography.titleMedium)
            if (r.needsVerification) Text(
                "RoyaleAPI wants a one-time browser check. Tap Verify RoyaleAPI, pass it, then look up again.",
                style = MaterialTheme.typography.bodySmall, color = Royal.Mist,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text("How it was found", style = MaterialTheme.typography.labelSmall, color = Royal.Mist)
        r.log.forEach { Text(it, style = MaterialTheme.typography.labelSmall, color = Royal.Mist) }
    }
}
