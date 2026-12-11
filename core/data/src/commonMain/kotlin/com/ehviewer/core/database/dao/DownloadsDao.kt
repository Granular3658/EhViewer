package com.ehviewer.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.MapColumn
import androidx.room.Query
import androidx.room.RoomWarnings
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import com.ehviewer.core.database.model.DownloadEntity
import com.ehviewer.core.database.model.DownloadInfo
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadsDao {
    // https://issuetracker.google.com/327583152
    @Suppress("ktlint:standard:annotation", RoomWarnings.UNNECESSARY_NULLABILITY_IN_DAO_RETURN_TYPE)
    @Query("SELECT LABEL, COUNT(*) AS COUNT FROM DOWNLOADS LEFT JOIN DOWNLOAD_LABELS USING(LABEL) GROUP BY LABEL")
    fun countByLabel(): Flow<Map<@MapColumn("LABEL") String?, @MapColumn("COUNT") Int>>

    @Suppress("ktlint:standard:annotation", RoomWarnings.UNNECESSARY_NULLABILITY_IN_DAO_RETURN_TYPE)
    @Query("SELECT ARTIST, COUNT(*) AS COUNT FROM DOWNLOADS LEFT JOIN DOWNLOAD_ARTISTS USING(GID) GROUP BY ARTIST ORDER BY COUNT DESC, ARTIST")
    fun countByArtist(): Flow<Map<@MapColumn("ARTIST") String?, @MapColumn("COUNT") Int>>

    /**
     * How many downloads each recorded location holds. Null is the ones nothing
     * has been written down for yet.
     */
    @Suppress("ktlint:standard:annotation", RoomWarnings.UNNECESSARY_NULLABILITY_IN_DAO_RETURN_TYPE)
    @Query("SELECT LOCATION, COUNT(*) AS COUNT FROM DOWNLOADS LEFT JOIN DOWNLOAD_DIRNAME USING(GID) GROUP BY LOCATION")
    fun countByLocation(): Flow<Map<@MapColumn("LOCATION") String?, @MapColumn("COUNT") Int>>

    @Query("SELECT * FROM DOWNLOADS ORDER BY TIME")
    suspend fun list(): List<DownloadEntity>

    @Transaction
    @Query("SELECT * FROM DOWNLOADS LEFT JOIN DOWNLOAD_DIRNAME USING(GID) ORDER BY TIME DESC")
    suspend fun joinList(): List<DownloadInfo>

    /**
     * The uploaders this library holds, for the search bar to offer while an
     * `uploader:` term is being typed. Nothing else keeps a list of them.
     *
     * `IFNULL` because the column is nullable and the caller wants strings; a
     * gallery restored without a network has none.
     */
    @Query(
        "SELECT DISTINCT IFNULL(UPLOADER, '') AS UPLOADER FROM GALLERIES JOIN DOWNLOADS USING(GID) " +
            "WHERE UPLOADER LIKE :pattern ORDER BY UPLOADER LIMIT :limit",
    )
    suspend fun searchUploader(pattern: String, limit: Int): List<String>

    @Update
    suspend fun update(downloadInfo: List<DownloadEntity>)

    @Insert
    suspend fun insert(downloadInfo: List<DownloadEntity>)

    @Upsert
    suspend fun upsert(t: DownloadEntity)

    @Delete
    suspend fun delete(downloadInfo: DownloadEntity)

    @Delete
    suspend fun delete(downloadInfo: List<DownloadEntity>)
}
