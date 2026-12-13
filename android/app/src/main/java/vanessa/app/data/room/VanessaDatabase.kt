package vanessa.app.data.room

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import vanessa.app.data.crypto.AndroidKeystoreFieldCipher
import vanessa.app.data.crypto.FieldCipher

/**
 * Encrypted-at-rest task tables. All JSON-bearing columns store
 * AES-GCM ciphertext (see [FieldCipher]); identifiers, states, digests and
 * timestamps remain queryable plaintext.
 */
@Entity(tableName = "tasks")
data class TaskEntity(
    @PrimaryKey val taskId: String,
    val state: String,
    val planJsonEnc: String,
    val envelopeJsonEnc: String,
    val candidatesJsonEnc: String,
    val selectedCandidateId: String?,
    val challengeJsonEnc: String?,
    val resultJsonEnc: String?,
    val lastErrorEnc: String?,
    val createdAt: String,
    val updatedAt: String,
    val version: Long,
)

@Entity(tableName = "events")
data class EventEntity(
    @PrimaryKey(autoGenerate = true) val eventId: Long = 0,
    val taskId: String,
    val fromState: String?,
    val toState: String,
    val eventType: String,
    val eventJsonEnc: String,
    val occurredAt: String,
)

@Entity(tableName = "approvals")
data class ApprovalEntity(
    @PrimaryKey val challengeId: String,
    val taskId: String,
    val transferDigest: String,
    val policyDigest: String,
    val expiresAt: String,
    val status: String,
    val method: String?,
    val assertionEnc: String?,
)

@Dao
interface VanessaDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertTask(task: TaskEntity)

    @Query("SELECT * FROM tasks WHERE taskId = :taskId")
    fun getTask(taskId: String): TaskEntity?

    @Query("SELECT * FROM tasks ORDER BY createdAt ASC")
    fun getAllTasks(): List<TaskEntity>

    @Update
    fun updateTask(task: TaskEntity)

    @Insert
    fun insertEvent(event: EventEntity)

    @Query("SELECT * FROM events WHERE taskId = :taskId ORDER BY eventId ASC")
    fun getEvents(taskId: String): List<EventEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertApproval(approval: ApprovalEntity)

    @Query("SELECT * FROM approvals WHERE challengeId = :challengeId")
    fun getApproval(challengeId: String): ApprovalEntity?

    @Update
    fun updateApproval(approval: ApprovalEntity)
}

@Database(
    entities = [TaskEntity::class, EventEntity::class, ApprovalEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class VanessaDatabase : RoomDatabase() {
    abstract fun dao(): VanessaDao

    companion object {
        @Volatile
        private var instance: VanessaDatabase? = null

        fun getInstance(context: Context): VanessaDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    VanessaDatabase::class.java,
                    "vanessa.db",
                )
                    // Pilot build: UI calls the repository synchronously for
                    // create/approve; local SQLite transactions are short.
                    // Tightening this (background dispatchers) is a Day-4 perf item.
                    .allowMainThreadQueries()
                    .build().also { instance = it }
            }
    }
}

/** Default field cipher for the on-device database (Keystore-backed). */
fun defaultFieldCipher(): FieldCipher = AndroidKeystoreFieldCipher()
