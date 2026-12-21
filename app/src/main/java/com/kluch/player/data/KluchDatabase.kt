package com.kluch.player.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "tracks",
    indices = [Index(value = ["uri"], unique = true)]
)
data class TrackEntity(
    @PrimaryKey(autoGenerate = true) val internalId: Long = 0,
    val uri: String,
    val title: String,
    val artist: String,
    val genre: String = "Спокойное",
    val durationMs: Long,
    val selected: Boolean = true,
    val inWaveBuffer: Boolean = false,
    val isDownloaded: Boolean = false,
    val localFilePath: String? = null,
    val streamUrl: String? = null,
    val artworkUrl: String? = null,
    val source: String = "LOCAL",
    val bitrateKbps: Int = 0,
    val sizeBytes: Long = 0L,
    val liked: Boolean = false,
    val likeBonusGiven: Boolean = false,
    val score: Int = 0,
    val hiddenUntilMs: Long = 0L,
    val bannedForever: Boolean = false,
    val lastPlayedMs: Long = 0L
)

@Dao
interface TrackDao {
    @Query("SELECT * FROM tracks ORDER BY internalId DESC")
    fun observeAll(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE bannedForever = 0 AND hiddenUntilMs <= :now")
    suspend fun getAllActive(now: Long): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE inWaveBuffer = 1 AND isDownloaded = 0 AND bannedForever = 0 AND hiddenUntilMs <= :now ORDER BY score ASC, lastPlayedMs ASC")
    suspend fun getEvictableBuffer(now: Long): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE uri = :uri LIMIT 1")
    suspend fun findByUri(uri: String): TrackEntity?

    @Query("SELECT * FROM tracks WHERE internalId = :id LIMIT 1")
    suspend fun findById(id: Long): TrackEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(track: TrackEntity): Long

    @Query("UPDATE tracks SET selected = :selected WHERE internalId = :id")
    suspend fun setSelected(id: Long, selected: Boolean)

    @Query("UPDATE tracks SET isDownloaded = :downloaded, localFilePath = :path, inWaveBuffer = 0, sizeBytes = :sizeBytes WHERE internalId = :id")
    suspend fun markDownloaded(id: Long, downloaded: Boolean, path: String?, sizeBytes: Long)

    @Query("UPDATE tracks SET inWaveBuffer = :inBuffer, sizeBytes = :sizeBytes WHERE internalId = :id")
    suspend fun markInWaveBuffer(id: Long, inBuffer: Boolean, sizeBytes: Long)

    @Query("UPDATE tracks SET liked = :liked, score = score + :delta, likeBonusGiven = CASE WHEN :bonusApplied THEN 1 ELSE likeBonusGiven END WHERE internalId = :id")
    suspend fun updateLike(id: Long, liked: Boolean, delta: Int, bonusApplied: Boolean)

    @Query("UPDATE tracks SET score = score + :delta, lastPlayedMs = :now WHERE internalId = :id")
    suspend fun addListenScore(id: Long, delta: Int, now: Long)

    @Query("UPDATE tracks SET hiddenUntilMs = :untilMs, score = score - 1 WHERE internalId = :id")
    suspend fun hideUntil(id: Long, untilMs: Long)

    @Query("UPDATE tracks SET bannedForever = 1, score = score - 1 WHERE internalId = :id")
    suspend fun banForever(id: Long)

    @Query("UPDATE tracks SET hiddenUntilMs = 0, bannedForever = 0 WHERE internalId = :id")
    suspend fun restore(id: Long)
}

@Database(entities = [TrackEntity::class], version = 2, exportSchema = false)
abstract class KluchDatabase : RoomDatabase() {
    abstract fun tracks(): TrackDao

    companion object {
        fun build(context: Context): KluchDatabase =
            Room.databaseBuilder(context, KluchDatabase::class.java, "kluch_db.sqlite")
                .fallbackToDestructiveMigration()
                .build()
    }
}
