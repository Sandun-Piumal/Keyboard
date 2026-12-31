package com.sinkeyboard.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Settings > "Status download": just the on/off switch. The folder permission is no
 * longer set up here: the keyboard asks for it the first time "Download status" is
 * tapped (see StatusPermissionActivity). The folder parameters are kept only so the
 * existing call site in MainActivity keeps compiling. Nothing leaves the phone.
 */
@Composable
fun StatusSaverScreen(
    supported: Boolean,                  // Android 11+
    enabled: Boolean,
    waAllowed: Boolean,
    bizAllowed: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onAllowWhatsApp: () -> Unit,
    onRemoveWhatsApp: () -> Unit,
    onAllowBusiness: () -> Unit,
    onRemoveBusiness: () -> Unit,
    onBack: () -> Unit
) {
    val p = rememberGlassPalette()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 18.dp)
    ) {
        GlassTopBar(p, "Status download", onBack)

        GlassCard(p, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), radius = 28) {
            SettingRow(
                p, glyph = "⬇️",
                title = "Download this status",
                subtitle = if (supported) "Show a \"Download status\" button when you reply to a status"
                else "Needs Android 11 or newer",
                last = true
            ) {
                GlassSwitch(p, enabled && supported, { if (supported) onEnabledChange(it) })
            }
        }

        Spacer(Modifier.height(4.dp))
        Column(modifier = Modifier.padding(horizontal = 22.dp)) {
            Text(
                "How it works",
                fontSize = 13.sp,
                color = p.title
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Open a status in WhatsApp, then tap the reply box. Tap \"Download status\" in the " +
                    "keyboard and pick the one you want. The first time, the keyboard asks you to " +
                    "allow access to your WhatsApp statuses folder (one time only).",
                fontSize = 12.sp,
                color = p.sub
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "Statuses are saved to Pictures/SinKey Status or Movies/SinKey Status on your phone. " +
                    "Only ever save statuses with the owner's permission. SinKey Board is not " +
                    "affiliated with or endorsed by WhatsApp or Meta; WhatsApp is a trademark of its owner.",
                fontSize = 11.sp,
                color = p.sub
            )
        }
    }
}
