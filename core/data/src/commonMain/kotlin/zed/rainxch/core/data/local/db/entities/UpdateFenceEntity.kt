package zed.rainxch.core.data.local.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

// The revision lives beside installed_apps so a full-row save can never move it. Only update-check
// writers advance it, and they match the revision they read before writing their result.
@Entity(tableName = "update_fences")
data class UpdateFenceEntity(
    @PrimaryKey val packageName: String,
    val revision: Long = 0,
)
