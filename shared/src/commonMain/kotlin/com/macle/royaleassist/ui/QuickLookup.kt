package com.macle.royaleassist.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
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

/** Player search and identity confirmation. Unconfirmed candidates never receive a deck card. */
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
            result = null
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
        unfocusedBorderColor = Royal.Border,
        focusedLabelColor = Royal.Gold,
        cursorColor = Royal.Elixir,
        focusedContainerColor = Royal.Night,
        unfocusedContainerColor = Royal.Night,
    )
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(Royal.SurfaceRaised)
            .border(1.dp, Royal.Border, RoundedCornerShape(24.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("PLAYER SEARCH", style = MaterialTheme.typography.labelSmall, color = Royal.Elixir)
                Text("Find a player", style = MaterialTheme.typography.titleMedium, color = Royal.Parchment)
            }
            Text("01 / SEARCH", style = MaterialTheme.typography.labelSmall, color = Royal.Mist)
        }
        Text("Enter the in-game name and clan to confirm the right profile.", style = MaterialTheme.typography.bodySmall, color = Royal.Mist)
        Spacer(Modifier.height(2.dp))
        OutlinedTextField(
            value = name, onValueChange = { name = it }, label = { Text("Player name or #tag") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), colors = colors, modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(15.dp),
        )
        OutlinedTextField(
            value = clan, onValueChange = { clan = it }, label = { Text("Clan name (optional)") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { run() }),
            colors = colors, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(15.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            PillButton(if (busy) "Searching…" else "Search player", primary = true) { run() }
            if (busy) {
                Spacer(Modifier.width(10.dp))
                CircularProgressIndicator(modifier = Modifier.height(20.dp), color = Royal.Elixir, strokeWidth = 2.dp)
                Text("Checking identity", modifier = Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = Royal.Mist)
            }
        }
        result?.let { r ->
            Spacer(Modifier.height(4.dp))
            if (r.strongMatch && r.stats != null) {
                DeckCard(
                    r, deckOnly = true, decksToShow = prefs.decksToShow, alpha = 1f,
                    onVerify = { navigator.openVerify(r.query) },
                    onOpenWeb = { navigator.openPlayerPage(it) },
                    onRefresh = { _ -> scope.launch { result = lookup.refresh(r, LookupOrigin.App) } },
                    onClose = { result = null }, alwaysPinned = true,
                )
            } else {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                        .background(Royal.Night).border(1.dp, Royal.Border, RoundedCornerShape(18.dp))
                        .padding(14.dp),
                ) {
                    Text("PLAYER NOT CONFIRMED", style = MaterialTheme.typography.labelSmall, color = Royal.Danger)
                    Spacer(Modifier.height(5.dp))
                    Text(r.error ?: "The profile could not be confirmed. No deck is shown.", style = MaterialTheme.typography.bodySmall, color = Royal.Mist)
                    if (r.needsVerification) {
                        Spacer(Modifier.height(8.dp))
                        PillButton("Verify RoyaleAPI", primary = true) { navigator.openVerify(r.query) }
                    }
                    val candidates = (listOfNotNull(r.hit) + r.alternatives).distinctBy { it.tag }.take(4)
                    if (candidates.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("Choose the correct profile", style = MaterialTheme.typography.labelLarge, color = Royal.Parchment)
                        candidates.forEach { candidate ->
                            Row(
                                Modifier.fillMaxWidth().padding(top = 7.dp)
                                    .clip(RoundedCornerShape(13.dp)).background(Royal.SurfaceRaised)
                                    .clickable(enabled = !busy) { selectCandidate(candidate.tag) }
                                    .padding(horizontal = 12.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(candidate.name, style = MaterialTheme.typography.bodyMedium, color = Royal.Elixir)
                                    Text("#${candidate.tag}" + (candidate.clanName?.let { "  ·  $it" } ?: ""),
                                        style = MaterialTheme.typography.labelSmall, color = Royal.Mist)
                                }
                                Text("SELECT", style = MaterialTheme.typography.labelSmall, color = Royal.Gold)
                            }
                        }
                    }
                }
            }
        }
    }
}
