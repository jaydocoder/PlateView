package com.jaydocoder.plateview.data.admin

import okhttp3.MultipartBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.DELETE
import retrofit2.http.Header
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Part
import retrofit2.http.Path
import retrofit2.http.Query
import okhttp3.ResponseBody

interface AdminApi {
    @GET("admin/dashboard-summary")
    suspend fun getDashboardSummary(@Header("Authorization") authorization: String): AdminDashboardSummaryDto

    @GET("admin/client-policy")
    suspend fun getClientPolicy(@Header("Authorization") authorization: String): ClientPolicyDto

    @PUT("admin/client-policy")
    suspend fun updateClientPolicy(
        @Header("Authorization") authorization: String,
        @Body request: ClientPolicyUpdateRequestDto,
    ): ClientPolicyDto

    @PUT("admin/client-policy/limits")
    suspend fun updateClientPolicyLimits(
        @Header("Authorization") authorization: String,
        @Body request: ClientPolicyLimitsUpdateRequestDto,
    ): ClientPolicyDto

    @PUT("admin/client-policy/api-endpoint")
    suspend fun updateApiEndpoint(
        @Header("Authorization") authorization: String,
        @Body request: EndpointTestRequestDto,
    ): ClientPolicyDto

    @PUT("admin/client-policy/update-endpoint")
    suspend fun updateUpdateEndpoint(
        @Header("Authorization") authorization: String,
        @Body request: EndpointTestRequestDto,
    ): ClientPolicyDto

    @POST("admin/client-policy/api-endpoint/test")
    suspend fun testApiEndpoint(
        @Header("Authorization") authorization: String,
        @Body request: EndpointTestRequestDto,
    ): EndpointTestResponseDto

    @POST("admin/client-policy/update-endpoint/test")
    suspend fun testUpdateEndpoint(
        @Header("Authorization") authorization: String,
        @Body request: EndpointTestRequestDto,
    ): EndpointTestResponseDto

    @POST("admin/users/{userId}/cache-reset")
    suspend fun requestUserCacheReset(
        @Header("Authorization") authorization: String,
        @Path("userId") userId: Long,
    ): CacheResetStatusDto

    @POST("admin/wechat-sync/rebuild/preview")
    suspend fun previewWechatRebuild(@Header("Authorization") authorization: String): WechatRebuildRunDto
    @POST("admin/wechat-sync/rebuild/{runId}/backup-verify")
    suspend fun verifyWechatRebuildBackup(@Header("Authorization") authorization: String, @Path("runId") runId: String, @Query("path") path: String, @Query("sha256") sha256: String? = null): WechatRebuildRunDto
    @POST("admin/wechat-sync/rebuild/{runId}/clean")
    suspend fun cleanWechatRebuild(@Header("Authorization") authorization: String, @Path("runId") runId: String, @Query("confirmation") confirmation: String): WechatRebuildRunDto
    @POST("admin/wechat-sync/rebuild/{runId}/verify")
    suspend fun verifyWechatRebuild(@Header("Authorization") authorization: String, @Path("runId") runId: String): WechatRebuildRunDto
    @POST("admin/wechat-sync/rebuild/{runId}/unlock")
    suspend fun unlockWechatRebuild(@Header("Authorization") authorization: String, @Path("runId") runId: String, @Query("success") success: Boolean): WechatRebuildRunDto
    @GET("admin/wechat-sync/rebuild/current")
    suspend fun currentWechatRebuild(@Header("Authorization") authorization: String): WechatRebuildRunDto?
    @GET("admin/wechat-sync/backups")
    suspend fun listWechatBackups(@Header("Authorization") authorization: String): List<WechatBackupDto>
    @POST("admin/wechat-sync/backups/{backupId}/restore")
    suspend fun restoreWechatBackup(@Header("Authorization") authorization: String, @Path("backupId") backupId: String): WechatBackupRestoreDto

    @GET("admin/vehicles/creation-capabilities")
    suspend fun getVehicleCreationCapabilities(
        @Header("Authorization") authorization: String,
    ): AdminVehicleCreationCapabilitiesDto

    @GET("admin/vehicles")
    suspend fun listVehicles(
        @Header("Authorization") authorization: String,
        @Query("keyword") keyword: String?,
        @Query("status") status: String?,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): AdminVehicleListResponseDto

    @GET("admin/vehicles/{vehicleId}")
    suspend fun getVehicle(
        @Header("Authorization") authorization: String,
        @Path("vehicleId") vehicleId: Long,
    ): AdminVehicleDto

    @POST("admin/vehicles")
    suspend fun createVehicle(
        @Header("Authorization") authorization: String,
        @Body request: AdminVehicleWriteRequestDto,
    ): AdminVehicleDto

    @PUT("admin/vehicles/{vehicleId}")
    suspend fun updateVehicle(
        @Header("Authorization") authorization: String,
        @Header("If-Match-Version") version: Int,
        @Path("vehicleId") vehicleId: Long,
        @Body request: AdminVehicleWriteRequestDto,
    ): AdminVehicleDto

    @POST("admin/vehicles/{vehicleId}/status")
    suspend fun updateVehicleStatus(
        @Header("Authorization") authorization: String,
        @Header("If-Match-Version") version: Int,
        @Path("vehicleId") vehicleId: Long,
        @Body request: AdminVehicleStatusUpdateRequestDto,
    ): AdminVehicleDto

    @GET("admin/users")
    suspend fun listUsers(@Header("Authorization") authorization: String): AdminUserListResponseDto

    @POST("admin/users")
    suspend fun createUser(
        @Header("Authorization") authorization: String,
        @Body request: AdminUserCreateRequestDto,
    ): AdminUserDto

    @PUT("admin/users/{userId}")
    suspend fun updateUser(
        @Header("Authorization") authorization: String,
        @Header("If-Match-Version") version: Int,
        @Path("userId") userId: Long,
        @Body request: AdminUserUpdateRequestDto,
    ): AdminUserDto

    @GET("admin/users/{userId}/avatar")
    suspend fun downloadUserAvatar(
        @Header("Authorization") authorization: String,
        @Path("userId") userId: Long,
    ): ResponseBody

    @Multipart
    @POST("admin/users/{userId}/avatar")
    suspend fun uploadUserAvatar(
        @Header("Authorization") authorization: String,
        @Header("If-Match-Version") version: Int,
        @Path("userId") userId: Long,
        @Part avatar: MultipartBody.Part,
    ): AdminUserDto

    @POST("admin/users/{userId}/avatar/delete")
    suspend fun deleteUserAvatar(
        @Header("Authorization") authorization: String,
        @Header("If-Match-Version") version: Int,
        @Path("userId") userId: Long,
    ): AdminUserDto

    @GET("admin/imports")
    suspend fun listImports(@Header("Authorization") authorization: String): AdminImportBatchListResponseDto

    @GET("admin/imports/{batchId}")
    suspend fun getImportBatch(
        @Header("Authorization") authorization: String,
        @Path("batchId") batchId: Long,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
        @Query("filter") filter: String,
    ): AdminImportBatchDto

    @GET("admin/imports/{batchId}/rows/{rowId}")
    suspend fun getImportRowDetail(
        @Header("Authorization") authorization: String,
        @Path("batchId") batchId: Long,
        @Path("rowId") rowId: Long,
    ): AdminImportRowDetailDto

    @Multipart
    @POST("admin/imports/preview")
    suspend fun previewImport(
        @Header("Authorization") authorization: String,
        @Part file: MultipartBody.Part,
    ): AdminImportBatchDto

    @POST("admin/imports/{batchId}/rows/resolutions")
    suspend fun updateImportResolution(
        @Header("Authorization") authorization: String,
        @Path("batchId") batchId: Long,
        @Body request: AdminImportResolutionRequestDto,
    ): AdminImportBatchDto

    @POST("admin/imports/{batchId}/publish")
    suspend fun publishImport(
        @Header("Authorization") authorization: String,
        @Path("batchId") batchId: Long,
    ): AdminImportBatchDto

    @POST("admin/imports/{batchId}/rollback")
    suspend fun rollbackImport(
        @Header("Authorization") authorization: String,
        @Path("batchId") batchId: Long,
    ): AdminImportBatchDto

    @GET("admin/audit")
    suspend fun listAudit(
        @Header("Authorization") authorization: String,
        @Query("range") range: String,
        @Query("actorId") actorId: Long?,
        @Query("actionType") actionType: String?,
        @Query("result") result: String?,
        @Query("keyword") keyword: String?,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): AdminAuditListResponseDto

    @GET("admin/wechat-sync/status")
    suspend fun getWechatSyncStatus(@Header("Authorization") authorization: String): WechatSyncStatusResponseDto

    @GET("admin/wechat-sync/issues")
    suspend fun getWechatSyncIssues(@Header("Authorization") authorization: String): WechatSyncIssuesResponseDto

    @GET("admin/wechat-sync/cache-status")
    suspend fun getWechatCacheStatus(
        @Header("Authorization") authorization: String,
        @Query("clientInstanceId") clientInstanceId: String,
        @Query("page") page: Int,
        @Query("pageSize") pageSize: Int,
    ): WechatCacheStatusSummaryDto

    @GET("admin/wechat-sync/records/search")
    suspend fun searchWechatWorkOrders(
        @Header("Authorization") authorization: String,
        @Query("keyword") keyword: String,
    ): AdminWorkOrderSearchResponseDto

    @GET("admin/wechat-sync/passage-sender-candidates")
    suspend fun passageCandidates(@Header("Authorization") authorization: String, @Query("sourceKey") sourceKey: String,
        @Query("query") query: String, @Query("offset") offset: Int, @Query("limit") limit: Int = 40): com.jaydocoder.plateview.domain.admin.PassageCandidatePage

    @DELETE("admin/wechat-sync/passage-senders/{senderUsername}")
    suspend fun removePassageSender(@Header("Authorization") authorization: String, @Path("senderUsername") username: String)

    @GET("admin/wechat-sync/passage-senders")
    suspend fun getWechatPassageSenders(@Header("Authorization") authorization: String): WechatPassageSendersResponseDto

    @PUT("admin/wechat-sync/passage-senders/{senderUsername}")
    suspend fun saveWechatPassageSender(
        @Header("Authorization") authorization: String,
        @Path("senderUsername") senderUsername: String,
        @Body request: WechatPassageSenderRequestDto,
    )

    @PUT("admin/wechat-sync/records/{recordId}")
    suspend fun correctWechatWorkOrder(
        @Header("Authorization") authorization: String,
        @Path("recordId") recordId: Long,
        @Body request: WorkOrderCorrectionRequestDto,
    )

    @PUT("admin/wechat-sync/images/{imageId}/association")
    suspend fun associateWechatImage(
        @Header("Authorization") authorization: String,
        @Path("imageId") imageId: Long,
        @Body request: WorkOrderImageAssociationRequestDto,
    )

    @DELETE("admin/wechat-sync/images/{imageId}/association")
    suspend fun removeWechatImageAssociation(
        @Header("Authorization") authorization: String,
        @Path("imageId") imageId: Long,
    )

    @POST("admin/wechat-sync/images/{imageId}/ignore")
    suspend fun ignoreWechatImage(@Header("Authorization") authorization: String, @Path("imageId") imageId: Long)

    @GET("admin/wechat-sync/images/{imageId}")
    suspend fun downloadWechatAttachment(
        @Header("Authorization") authorization: String,
        @Header("Range") range: String?,
        @Path("imageId") imageId: Long,
        @Query("variant") variant: String = "preview",
    ): retrofit2.Response<ResponseBody>
}

data class AdminDashboardSummaryDto(
    val vehicleCount: Int,
    val userCount: Int,
    val importBatchCount: Int,
    val isPrimaryAdministrator: Boolean,
    val showSchedulePlanner: Boolean,
    val showWechatSync: Boolean,
    val canReadUsers: Boolean = false,
    val canReadAudit: Boolean = false,
    val updatedAt: String,
    val revision: Long,
)
