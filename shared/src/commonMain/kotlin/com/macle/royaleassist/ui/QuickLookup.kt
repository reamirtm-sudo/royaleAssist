package com.macle.royaleassist.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.macle.royaleassist.lookup.LookupChain
import com.macle.royaleassist.lookup.LookupOrigin
import com.macle.royaleassist.lookup.LookupResult
import com.macle.royaleassist.lookup.ScreenHint
import com.macle.royaleassist.overlay.PillButton
import com.macle.royaleassist.settings.OverlayPrefs
import com.macle.royaleassist.settings.Settings
import kotlinx.coroutines.launch

/** A lookup started from outside the card (a `royaleassist://lookup` link); [id] makes repeats distinct. */
data class LookupRequest(val name: String, val clan: String?, val id: Long)

/**
 * Manual lookup for platforms without screen reading (iOS for now): type the opponent's name (and
 * clan), get the pinned card with the recent decks and the stats. The decks are fetched whatever
 * "Show only recent decks" says ([LookupOrigin.App]); how many follows the setup screen. A new
 * [request] fills in the fields and runs the lookup.
 */
@Composable
fun QuickLookup(
    lookup: LookupChain,
    settings: Settings,
    navigator: AppNavigator,
    request: LookupRequest? = null,
    onResult: (LookupResult) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val prefs by settings.overlayPrefs.collectAsState(initial = OverlayPrefs())
    var name by remember { mutableStateOf("") }
    var clan by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<LookupResult?>(null) }
    fun run() {
        if (busy || name.isBlank()) return
        scope.launch {
            busy = true
            try {
                val r = lookup.lookup(name.trim(), ScreenHint(clan = clan.trim().ifBlank { null }), origin = LookupOrigin.App)
                result = r
                onResult(r)
            } finally {
                busy = false
            }
        }
    }

    fun selectCandidate(tag: String) {
        if (busy) return
        scope.launch {
            busy = true
            try {
                // A direct player tag is fetched only after the user selects the matching candidate.
                val r = lookup.lookup("#$tag", ScreenHint(), origin = LookupOrigin.App)
                result = r
                onResult(r)
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(request) {
        val q = request ?: return@LaunchedEffect
        name = q.name
        clan = q.clan.orEmpty()
        run()
    }
    val colors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = Royal.Gold,
        unfocusedBorderColor = Royal.Slate,
        focusedLabelColor = Royal.Gold,
        cursorColor = Royal.Gold,
    )
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Royal.Navy).padding(16.dp)
    ) {
        Text("Look up a player", style = MaterialTheme.typography.titleMedium, color = Royal.Gold)
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = name, onValueChange = { name = it }, label = { Text("Opponent name or #tag") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), colors = colors, modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = clan, onValueChange = { clan = it }, label = { Text("Clan (optional)") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { run() }),
            colors = colors, modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.padding(top = 10.dp)) {
            PillButton(if (busy) "Looking up..." else "Look up", primary = true) { run() }
        }
        result?.let { r ->
            Spacer(Modifier.height(12.dp))
            if (r.strongMatch && r.stats != null) {
                DeckCard(
                    r,
                    deckOnly = true,
                    decksToShow = prefs.decksToShow,
                    alpha = 1f,
                    onVerify = { navigator.openVerify(r.query) },
                    onOpenWeb = { navigator.openPlayerPage(it) },
                    onRefresh = { _ -> scope.launch { result = lookup.refresh(r, LookupOrigin.App) } },
                    onClose = { result = null },
                    alwaysPinned = true,
                )
            } else {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Royal.Night).padding(14.dp)) {
                    Text("Player not confirmed", style = MaterialTheme.typography.titleMedium, color = Royal.Gold)
                    Text(r.error ?: "The best candidate did not match strongly enough. No deck is shown.", style = MaterialTheme.typography.bodySmall, color = Royal.Mist)
                    if (r.needsVerification) {
                        Spacer(Modifier.height(8.dp))
                        PillButton("Verify RoyaleAPI", primary = true) { navigator.openVerify(r.query) }
                    }
                    val candidates = (listOfNotNull(r.hit) + r.alternatives).distinctBy { it.tag }.take(4)
                    if (candidates.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("Choose the opponent's profile:", style = MaterialTheme.typography.labelLarge, color = Royal.Parchment)
                        candidates.forEach { candidate ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(top = 7.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Royal.Navy)
                                    .clickable(enabled = !busy) { selectCandidate(candidate.tag) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(candidate.name, style = MaterialTheme.typography.bodyMedium, color = Royal.Elixir)
                                    Text(
                                        "#${candidate.tag}" + (candidate.clanName?.let { "  ·  $it" } ?: ""),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Royal.Mist,
                                    )
                                }
                                Text(
                                    if (busy) "Loading…" else "Select",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = Royal.Gold,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
