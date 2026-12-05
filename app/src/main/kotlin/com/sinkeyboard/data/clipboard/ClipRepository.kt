package com.sinkeyboard.data.clipboard

import android.content.Context
import com.sinkeyboard.keyboard.ZeroWidthEncoder
import kotlinx.coroutines.flow.Flow

/**
 * Persistent clipboard history, split into two tabs: ordinary copies
 * ([history]) and "hidden message" copies ([hiddenHistory]) — anything that
 * contains a zero-width encoded span (see ZeroWidthEncoder).
 */
class ClipRepository(context: Context) {
    private val dao = ClipDatabase.getInstance(context).clipDao()

    val history: Flow<List<ClipEntity>> = dao.observeKind(ClipEntity.KIND_NORMAL)
    val hiddenHistory: Flow<List<ClipEntity>> = dao.observeKind(ClipEntity.KIND_HIDDEN)

    suspend fun record(text: String) {
        val trimmed = text.trim()
        val hidden = ZeroWidthEncoder.containsEncoded(trimmed)
        val maxLength = if (hidden) MAX_HIDDEN_LENGTH else MAX_LENGTH
        if (trimmed.isEmpty() || trimmed.length > maxLength) return
        val kind = if (hidden) ClipEntity.KIND_HIDDEN else ClipEntity.KIND_NORMAL
        dao.upsert(trimmed, kind)
        dao.trimTo(MAX_HISTORY, kind)
    }

    suspend fun setPinned(text: String, pinned: Boolean) = dao.setPinned(text, pinned)

    suspend fun delete(text: String) = dao.delete(text)

    /** Clears the unpinned entries of one tab ([ClipEntity.KIND_NORMAL] or [ClipEntity.KIND_HIDDEN]). */
    suspend fun clearUnpinned(kind: Int) = dao.clearUnpinned(kind)

    /**
     * One-time tidy-up for clips saved before the Hidden tab existed: any
     * ordinary-tab entry that is really a hidden message moves to Hidden.
     * Cheap and idempotent, so it simply runs at every service start.
     */
    suspend fun moveExistingHiddenClips() {
        for (clip in dao.allNormal()) {
            if (ZeroWidthEncoder.containsEncoded(clip.text)) {
                dao.setKind(clip.text, ClipEntity.KIND_HIDDEN)
            }
        }
    }

    companion object {
        private const val MAX_HISTORY = 50
        private const val MAX_LENGTH = 4000
        // An encoded message is several zero-width characters per letter.
        private const val MAX_HIDDEN_LENGTH = 40000
    }
}
