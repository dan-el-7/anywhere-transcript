package com.anywhere.transcript.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "history")
data class HistoryEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fileName: String,
    val text: String,
    val language: String,
    val modelId: String,
    val modelLabel: String,
    val backend: String,
    val audioDurationMs: Long,
    val processingMs: Long,
    val createdAt: Long,
    /** Timed segments as JSON (see TranscriptFormat); null for entries saved before v0.2.11. */
    val segmentsJson: String? = null,
    /** Original-language transcript when [text] is the Translator's English; null otherwise (v3+). */
    val originalText: String? = null,
    val originalSegmentsJson: String? = null,
)

@Dao
interface HistoryDao {
    @Insert
    suspend fun insert(entry: HistoryEntry): Long

    @Query("SELECT * FROM history ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<HistoryEntry>>

    @Query("SELECT * FROM history WHERE id = :id")
    suspend fun getById(id: Long): HistoryEntry?

    @Query("DELETE FROM history WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM history")
    suspend fun clearAll()
}

@Database(entities = [HistoryEntry::class], version = 3, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao

    companion object {
        /** v2: keep timestamps with each transcript. Additive — existing history is preserved. */
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE history ADD COLUMN segmentsJson TEXT")
            }
        }

        /** v3: keep the original-language transcript next to a translation. Additive. */
        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE history ADD COLUMN originalText TEXT")
                db.execSQL("ALTER TABLE history ADD COLUMN originalSegmentsJson TEXT")
            }
        }

        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "anywhere-transcript.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                // only for paths with no migration (e.g. a downgrade); never 1 → 2 → 3
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}
