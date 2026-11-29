package com.suibian.app.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.PUT
import retrofit2.http.Query
import retrofit2.http.Tag

interface PlanBackupApi {
    @GET("v1/plans/backups")
    suspend fun list(@Tag session: AccountSession): List<PlanBackupSummary>

    @GET("v1/plans/backup")
    suspend fun read(@Query("plan_id") planId: String, @Tag session: AccountSession): PlanBackupDocument

    @PUT("v1/plans/backup")
    suspend fun write(
        @Query("plan_id") planId: String,
        @Body content: PlanBackupWrite,
        @Tag session: AccountSession,
    ): PlanBackupSummary
}

@Serializable
data class PlanBackupSummary(
    @SerialName("plan_id") val planId: String,
    val version: Int,
    val revision: Long,
    val title: String?,
    @SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class PlanBackupDocument(
    val backup: PlanBackupSummary,
    @SerialName("plan_json") val planJson: String,
)

@Serializable
data class PlanBackupWrite(
    @SerialName("expected_revision") val expectedRevision: Long,
    @SerialName("plan_json") val planJson: String,
)
