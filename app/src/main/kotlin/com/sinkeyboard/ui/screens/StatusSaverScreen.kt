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
 * Settings > "Status download": a switch plus a one-time folder permission
 * for WhatsApp and WhatsApp Business. With it on, a status you just viewed
 * shows up as a "Download this status" card in the keyboard's toolbar when you
 * tap the reply box. Nothing leaves the phone.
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

        GlassCard(
            p,
            modifier = Modifier
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .alpha(if (supported && enabled) 1f else 0.5f),
            radius = 28
        ) {
            SettingRow(
                p, glyph = "💬",
                title = "WhatsApp",
                subtitle = if (waAllowed) "Folder allowed" else "Allow the .Statuses folder once"
            ) {
                GlassPill(
                    p, if (waAllowed) "Remove" else "Allow",
                    modifier = Modifier.clickable(enabled = supported && enabled) {
                        if (waAllowed) onRemoveWhatsApp() else onAllowWhatsApp()
                    }
                )
            }
            SettingRow(
                p, glyph = "💼",
                title = "WhatsApp Business",
                subtitle = if (bizAllowed) "Folder allowed" else "Allow the .Statuses folder once",
                last = true
            ) {
                GlassPill(
                    p, if (bizAllowed) "Remove" else "Allow",
                    modifier = Modifier.clickable(enabled = supported && enabled) {
                        if (bizAllowed) onRemoveBusiness() else onAllowBusiness()
                    }
                )
            }
        }

        Spacer(Modifier.height(4.dp))
        Column(modifier = Modifier.padding(horizontal = 22.dp)) {
            Text(
                "How to allow",
                fontSize = 13.sp,
                color = p.title
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "1. Open a status in WhatsApp and view it.\n" +
                    "2. Tap Allow. In the picker, the .Statuses folder should already be open - " +
                    "tap \"Use this folder\", then \"Allow\". If it isn't, go to Android > media > " +
                    "com.whatsapp > WhatsApp > Media > .Statuses.\n" +
                    "3. Next time, tap the reply box under a status, tap \"Download status\" in the " +
                    "keyboard and pick the status you want from the list.",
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
