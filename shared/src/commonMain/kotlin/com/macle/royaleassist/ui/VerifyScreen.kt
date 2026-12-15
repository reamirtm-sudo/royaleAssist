package com.macle.royaleassist.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.macle.royaleassist.overlay.PillButton

/** Status line while the RoyaleAPI check is running. */
const val VERIFY_CHECKING = "Opening RoyaleAPI. Cloudflare may take a moment..."

const val VERIFY_WAITING_FOR_CLEARANCE = "Page loaded; waiting for the Cloudflare cookie..."
const val VERIFY_CHECKING_APP_ACCESS = "Cookie found. Checking access from the app..."
const val VERIFY_HTTP_BLOCKED = "App requests are still blocked. Tap Reload to try again."
const val VERIFY_HTTP_CHECK_FAILED = "Could not confirm app access. Check connection and tap Reload."
const val VERIFY_LOAD_ERROR = "Page failed to load. Check connection and tap Reload."
const val VERIFY_EXTERNAL_REDIRECT = "External redirect was stopped. Tap Reload to retry."
const val VERIFY_DONE = "Verified: app connection works. Tap Close to return."

/**
 * Browser-check controls. Keep the WebView visible after checking so the user can see the real
 * result and retry when the WebView cookie is not accepted by the app's HTTP client.
 */
@Composable
fun VerifyScreen(
    status: String,
    onClose: () -> Unit,
    onReload: () -> Unit,
    web: @Composable (Modifier) -> Unit,
) {
    Column(Modifier.fillMaxSize().background(VerifyBackground).safeDrawingPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(status, color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            PillButton("Reload", primary = true, onClick = onReload)
            Spacer(Modifier.width(6.dp))
            PillButton("Close", primary = false, onClick = onClose)
        }
        web(Modifier.fillMaxWidth().weight(1f))
    }
}

private val VerifyBackground = Color(0xFF0E1A2B)
