package com.proxyflow.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "profiles")
data class ProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val protocol: String,
    val host: String,
    val port: Int,
    /** Non-secret settings (JSON). */
    val publicConfig: String,
    /** AES-GCM encrypted JSON with username / password / uuid (Android Keystore key). */
    val secrets: String,
    val createdAt: Long = System.currentTimeMillis(),
    val lastLatencyMs: Int = -1,
    val lastTestError: String? = null,
    val lastTestAt: Long = 0,
    val lastUdpResult: String? = null,
)

@Dao
interface ProfileDao {
    @Query("SELECT * FROM profiles ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<ProfileEntity>>

    @Query("SELECT * FROM profiles ORDER BY createdAt ASC")
    suspend fun getAll(): List<ProfileEntity>

    @Query("SELECT * FROM profiles WHERE id = :id")
    suspend fun get(id: Long): ProfileEntity?

    @Insert
    suspend fun insert(entity: ProfileEntity): Long

    @Update
    suspend fun update(entity: ProfileEntity)

    @Query("DELETE FROM profiles WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE profiles SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String)

    @Query("UPDATE profiles SET lastLatencyMs = :latency, lastTestError = :error, lastUdpResult = :udp, lastTestAt = :at WHERE id = :id")
    suspend fun setTestResult(id: Long, latency: Int, error: String?, udp: String?, at: Long)
}

@Database(entities = [ProfileEntity::class], version = 2, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun profiles(): ProfileDao

    companion object {
        /** 1.2.0: stores the result of the SOCKS5 UDP test. Existing profiles are kept. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE profiles ADD COLUMN lastUdpResult TEXT")
            }
        }

        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "proxyflow.db")
                .addMigrations(MIGRATION_1_2)
                .build()
    }
}
