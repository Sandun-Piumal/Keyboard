package com.sinkeyboard.data.clipboard

import androidx.room.Dao
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ClipDao {

    /** One tab's entries: pinned first (newest-pinned first), then unpinned newest-first. */
    @Query(
        """
        SELECT * FROM clips
        WHERE kind = :kind
        ORDER BY pinned DESC, copiedAt DESC
        """
    )
    fun observeKind(kind: Int): Flow<List<ClipEntity>>

    /**
     * Records a copy of [text] under [kind]: inserts it if new, or just
     * refreshes [copiedAt] (bumping it back to the top) if it was already
     * copied before. Pinned state is preserved on conflict.
     */
    @Query(
        """
        INSERT INTO clips (text, copiedAt, pinned, kind)
        VALUES (:text, :now, 0, :kind)
        ON CONFLICT(text) DO UPDATE SET copiedAt = :now, kind = :kind
        """
    )
    suspend fun upsert(text: String, kind: Int, now: Long = System.currentTimeMillis())

    @Query("UPDATE clips SET pinned = :pinned WHERE text = :text")
    suspend fun setPinned(text: String, pinned: Boolean)

    @Query("DELETE FROM clips WHERE text = :text")
    suspend fun delete(text: String)

    /** Clears one tab's unpinned entries. */
    @Query("DELETE FROM clips WHERE pinned = 0 AND kind = :kind")
    suspend fun clearUnpinned(kind: Int)

    /** Keeps only the newest [keep] unpinned entries of [kind]. */
    @Query(
        """
        DELETE FROM clips
        WHERE pinned = 0 AND kind = :kind AND text NOT IN (
            SELECT text FROM clips WHERE pinned = 0 AND kind = :kind
            ORDER BY copiedAt DESC LIMIT :keep
        )
        """
    )
    suspend fun trimTo(keep: Int, kind: Int)

    @Query("SELECT * FROM clips WHERE kind = 0")
    suspend fun allNormal(): List<ClipEntity>

    @Query("UPDATE clips SET kind = :kind WHERE text = :text")
    suspend fun setKind(text: String, kind: Int)
}
