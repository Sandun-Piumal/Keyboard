package com.sinkeyboard.keyboard

import android.graphics.Bitmap
import android.content.Intent
import androidx.compose.runtime.collectAsState
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sinkeyboard.R
import com.sinkeyboard.data.PreferencesManager
import com.sinkeyboard.data.status.StatusSaver
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Board.STATUS — "Download status": every status currently in WhatsApp's
 * .Statuses folder as a thumbnail grid (newest first). Tap a thumbnail for a
 * large preview with a Download button, or tap the small download icon on a
 * tile to save it straight away. Nothing is guessed: the person picks which
 * status to save. Same height as the main board (see StickerBoardView).
 */
@Composable
internal fun StatusBoardView(
    colors: KeyboardColors,
    bottomPadding: Dp,
    targetContentHeight: Dp,
    pkg: String,
    prefs: PreferencesManager,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var items by remember { mutableStateOf<List<StatusSaver.Offer>?>(null) }
    var reloadTick by remember { mutableStateOf(0) }
    var preview by remember { mutableStateOf<StatusSaver.Offer?>(null) }
    var big by remember { mutableStateOf<Bitmap?>(null) }
    val thumbs = remember { mutableStateMapOf<String, Bitmap>() }
    val phases = remember { mutableStateMapOf<String, Int>() }   // 1 saving, 2 saved, 3 failed

    // null = still reading the setting; "" = folder not allowed yet. Collected (not read once)
    // so the board loads by itself right after the permission screen finishes.
    val treeFlow = if (pkg == StatusSaver.PKG_BUSINESS) prefs.statusTreeBiz else prefs.statusTreeWa
    val tree: String? by treeFlow.collectAsState(initial = null as String?)

    LaunchedEffect(pkg, reloadTick, tree) {
        val t = tree ?: return@LaunchedEffect
        items = null
        items = if (t.isBlank()) emptyList() else StatusSaver.listAll(context, t)
    }

    LaunchedEffect(preview?.key) {
        big = null
        val p = preview
        if (p != null) big = StatusSaver.thumbnail(context, p, 900)
    }

    fun save(o: StatusSaver.Offer) {
        val ph = phases[o.key]
        if (ph == 1 || ph == 2) return
        phases[o.key] = 1
        scope.launch {
            val ok = StatusSaver.saveToGallery(context, o)
            phases[o.key] = if (ok) 2 else 3
            Toast.makeText(
                context,
                if (ok) "Saved to gallery" else "Couldn't save this status",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(targetContentHeight)
            .background(colors.bg)
    ) {
        // ── Header ──────────────────────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { if (preview != null) preview = null else onBack() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_back_to_keyboard),
                    contentDescription = "Back",
                    modifier = Modifier.size(20.dp),
                    tint = colors.subText
                )
            }
            Text(
                text = "Download status",
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = colors.keyText,
                modifier = Modifier.weight(1f).padding(start = 4.dp)
            )
            if (preview == null) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { reloadTick++ },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Refresh",
                        modifier = Modifier.size(20.dp),
                        tint = colors.subText
                    )
                }
            }
        }

        val current = preview
        val list = items
        when {
            // ── Large preview ───────────────────────────────────────────
            current != null -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 10.dp, bottom = bottomPadding + 6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.cardBg),
                        contentAlignment = Alignment.Center
                    ) {
                        val bmp = big ?: thumbs[current.key]
                        if (bmp != null) {
                            val img = remember(bmp) { bmp.asImageBitmap() }
                            Image(
                                bitmap = img,
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.dp,
                                color = colors.keyText
                            )
                        }
                        if (current.isVideo) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(Color(0x88000000)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PlayArrow,
                                    contentDescription = "Video",
                                    modifier = Modifier.size(28.dp),
                                    tint = Color.White
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val ph = phases[current.key]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                            .clip(RoundedCornerShape(21.dp))
                            .background(if (ph == 2) Color(0xFF2E7D32) else colors.accent)
                            .clickable(enabled = ph != 1 && ph != 2) { save(current) },
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        when (ph) {
                            1 -> CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                            2 -> Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = Color.White
                            )
                            else -> Icon(
                                imageVector = Icons.Filled.Download,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = Color.White
                            )
                        }
                        Text(
                            text = when (ph) {
                                1 -> "  Downloading…"
                                2 -> "  Saved to gallery"
                                3 -> "  Failed · tap to retry"
                                else -> "  Download"
                            },
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White
                        )
                    }
                }
            }

            // ── Loading ─────────────────────────────────────────────────
            list == null -> Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = colors.keyText
                )
            }

            // ── First time: ask for the folder, right here ──────────────
            list.isEmpty() && tree.isNullOrBlank() -> Column(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = "To download statuses, allow SinKey to read your WhatsApp statuses folder. You only do this once.",
                    fontSize = 13.sp,
                    color = colors.subText,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Allow access",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.keyText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(colors.subText.copy(alpha = 0.18f))
                        .clickable {
                            context.startActivity(
                                Intent(context, com.sinkeyboard.ime.StatusPermissionActivity::class.java)
                                    .putExtra(com.sinkeyboard.ime.StatusPermissionActivity.EXTRA_PACKAGE, pkg)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                        .padding(horizontal = 22.dp, vertical = 10.dp)
                )
            }

            // ── Nothing there ───────────────────────────────────────────
            list.isEmpty() -> Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "No statuses found. Open a status in WhatsApp first, then tap refresh.",
                    fontSize = 13.sp,
                    color = colors.subText,
                    textAlign = TextAlign.Center
                )
            }

            // ── Grid ────────────────────────────────────────────────────
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 2.dp, bottom = bottomPadding + 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(list, key = { it.key }) { o ->
                    LaunchedEffect(o.key) {
                        if (thumbs[o.key] == null) {
                            StatusSaver.thumbnail(context, o, 256)?.let { thumbs[o.key] = it }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.cardBg)
                            .clickable { preview = o }
                    ) {
                        val bmp = thumbs[o.key]
                        if (bmp != null) {
                            val img = remember(bmp) { bmp.asImageBitmap() }
                            Image(
                                bitmap = img,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        if (o.isVideo) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(Color(0x88000000)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PlayArrow,
                                    contentDescription = "Video",
                                    modifier = Modifier.size(20.dp),
                                    tint = Color.White
                                )
                            }
                        }
                        val ph = phases[o.key]
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(4.dp)
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(Color(0x99000000))
                                .clickable { save(o) },
                            contentAlignment = Alignment.Center
                        ) {
                            when (ph) {
                                1 -> CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = Color.White
                                )
                                2 -> Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = "Saved",
                                    modifier = Modifier.size(18.dp),
                                    tint = Color(0xFF4ADE80)
                                )
                                3 -> Icon(
                                    imageVector = Icons.Filled.Download,
                                    contentDescription = "Retry",
                                    modifier = Modifier.size(18.dp),
                                    tint = Color(0xFFFF6B6B)
                                )
                                else -> Icon(
                                    imageVector = Icons.Filled.Download,
                                    contentDescription = "Download",
                                    modifier = Modifier.size(18.dp),
                                    tint = Color.White
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
