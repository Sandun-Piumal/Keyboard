package com.sinkeyboard.data.status

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * "Download this status" support for WhatsApp / WhatsApp Business.
 *
 * WhatsApp keeps a temporary copy of every status you VIEW in a hidden folder
 * (Android/media/<package>/<WhatsApp folder>/Media/.Statuses). On Android 11+
 * an app can only read it after the user picks that folder once in the system
 * folder picker (Storage Access Framework); we remember that grant. Nothing
 * here leaves the device: a chosen status is copied from that folder into the
 * gallery (Pictures/SinKey Status or Movies/SinKey Status).
 *
 * Android 11+ only (the SAF route for Android/media); callers must check.
 */
object StatusSaver {
    const val PKG_WHATSAPP = "com.whatsapp"
    const val PKG_BUSINESS = "com.whatsapp.w4b"

    /**
     * A status file is only offered if it appeared this recently (i.e. you just viewed it).
     * 45 s was too tight: reading a status, then tapping reply, easily takes longer,
     * and WhatsApp may have fetched the file before you opened it.
     */
    const val MAX_AGE_MS = 3 * 60_000L

    /** Tolerated clock skew between the file's timestamp and ours. */
    private const val CLOCK_SKEW_MS = 10_000L

    /** One saveable status, as found in the granted folder. */
    data class Offer(
        val key: String,           // documentId + modified time: identifies "this exact status"
        val uri: Uri,
        val mime: String,
        val isVideo: Boolean,
        val modifiedMs: Long
    )

    /** What the keyboard's card shows. phase: 0 ready, 1 saving, 2 saved, 3 failed. */
    data class OfferUi(
        val offer: Offer,
        val thumbnail: Bitmap?,
        val phase: Int = 0
    )

    private fun folderName(pkg: String) =
        if (pkg == PKG_BUSINESS) "WhatsApp Business" else "WhatsApp"

    /** Where the system folder picker should open (the .Statuses folder itself). */
    fun initialPickerUri(pkg: String): Uri {
        val rel = "Android/media/$pkg/${folderName(pkg)}/Media/.Statuses"
        val encodedDoc = Uri.encode("primary:$rel")
        return Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3AAndroid%2Fmedia/document/$encodedDoc"
        )
    }

    /** True if [tree] really is the .Statuses folder of [pkg] (so a wrong pick is rejected). */
    fun isValidStatusTree(tree: Uri, pkg: String): Boolean = try {
        val id = DocumentsContract.getTreeDocumentId(tree)
        id.endsWith(".Statuses") && id.contains("/$pkg/")
    } catch (e: Exception) {
        false
    }

    /**
     * The newest image/video in the granted folder, but only if it is younger
     * than [maxAgeMs]. Null otherwise (nothing viewed lately, or no access).
     */
    suspend fun newestRecent(
        context: Context,
        treeUriString: String,
        maxAgeMs: Long = MAX_AGE_MS,
        skip: (String) -> Boolean = { false }
    ): Offer? =
        withContext(Dispatchers.IO) {
            try {
                val tree = Uri.parse(treeUriString)
                val treeDocId = DocumentsContract.getTreeDocumentId(tree)
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocId)
                var best: Offer? = null
                context.contentResolver.query(
                    children,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED
                    ),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val docId = c.getString(0) ?: continue
                        val name = c.getString(1) ?: ""
                        val mime = c.getString(2) ?: ""
                        val modified = c.getLong(3)
                        if (name.startsWith(".nomedia")) continue
                        val isImage = mime.startsWith("image/")
                        val isVideo = mime.startsWith("video/")
                        if (!isImage && !isVideo) continue
                        if (skip("$docId#$modified")) continue
                        if (best == null || modified > best!!.modifiedMs) {
                            best = Offer(
                                key = "$docId#$modified",
                                uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId),
                                mime = mime,
                                isVideo = isVideo,
                                modifiedMs = modified
                            )
                        }
                    }
                }
                best?.takeIf { System.currentTimeMillis() - it.modifiedMs in -CLOCK_SKEW_MS..maxAgeMs }
            } catch (e: Exception) {
                null
            }
        }

    /**
     * Every image/video currently in the granted .Statuses folder, newest first.
     * This is what the status board shows: the user picks, nothing is guessed.
     */
    suspend fun listAll(context: Context, treeUriString: String): List<Offer> =
        withContext(Dispatchers.IO) {
            val out = ArrayList<Offer>()
            try {
                val tree = Uri.parse(treeUriString)
                val treeDocId = DocumentsContract.getTreeDocumentId(tree)
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocId)
                context.contentResolver.query(
                    children,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED
                    ),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val docId = c.getString(0) ?: continue
                        val name = c.getString(1) ?: ""
                        var mime = c.getString(2) ?: ""
                        val modified = c.getLong(3)
                        if (name.startsWith(".nomedia")) continue
                        // Some providers report octet-stream: fall back to the extension.
                        if (!mime.startsWith("image/") && !mime.startsWith("video/")) {
                            val lower = name.lowercase()
                            mime = when {
                                lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
                                lower.endsWith(".png") -> "image/png"
                                lower.endsWith(".webp") -> "image/webp"
                                lower.endsWith(".mp4") -> "video/mp4"
                                lower.endsWith(".gif") -> "image/gif"
                                else -> continue
                            }
                        }
                        out.add(
                            Offer(
                                key = "$docId#$modified",
                                uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId),
                                mime = mime,
                                isVideo = mime.startsWith("video/"),
                                modifiedMs = modified
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                // no access / folder gone: show an empty list
            }
            out.sortedByDescending { it.modifiedMs }
        }

    /** A small preview for the card (best effort; null just shows an icon). */
    suspend fun thumbnail(context: Context, offer: Offer, sizePx: Int = 120): Bitmap? =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            try {
                DocumentsContract.getDocumentThumbnail(resolver, offer.uri, Point(sizePx, sizePx), null)
                    ?.let { return@withContext it }
            } catch (e: Exception) { /* fall through to manual decode */ }
            try {
                if (offer.isVideo) {
                    val r = MediaMetadataRetriever()
                    try {
                        r.setDataSource(context, offer.uri)
                        r.getFrameAtTime(0)?.let { Bitmap.createScaledBitmap(it, sizePx, sizePx, true) }
                    } finally {
                        r.release()
                    }
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    resolver.openInputStream(offer.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= sizePx && bounds.outHeight / (sample * 2) >= sizePx) sample *= 2
                    resolver.openInputStream(offer.uri)?.use {
                        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                    }
                }
            } catch (e: Exception) {
                null
            }
        }

    /** Copies the status into the gallery. Returns true on success (retries a few times). */
    suspend fun saveToGallery(context: Context, offer: Offer): Boolean = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withContext false
        for (attempt in 0 until 3) {
            if (saveOnce(context, offer)) return@withContext true
            if (attempt < 2) delay(400)
        }
        false
    }

    private fun saveOnce(context: Context, offer: Offer): Boolean {
        val resolver = context.contentResolver
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(offer.mime)
            ?: if (offer.isVideo) "mp4" else "jpg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "SinKey_Status_${System.currentTimeMillis()}.$ext")
            put(MediaStore.MediaColumns.MIME_TYPE, offer.mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                (if (offer.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/SinKey Status"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = if (offer.isVideo) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val out = try { resolver.insert(collection, values) } catch (e: Exception) { null } ?: return false
        return try {
            val copied = resolver.openOutputStream(out)?.use { os ->
                resolver.openInputStream(offer.uri)?.use { it.copyTo(os) }
            }
            if (copied == null || copied <= 0L) {
                try { resolver.delete(out, null, null) } catch (_: Exception) {}
                false
            } else {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(out, done, null, null)
                true
            }
        } catch (e: Exception) {
            try { resolver.delete(out, null, null) } catch (_: Exception) {}
            false
        }
    }
}
