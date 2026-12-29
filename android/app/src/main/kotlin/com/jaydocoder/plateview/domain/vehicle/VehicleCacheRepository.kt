package com.jaydocoder.plateview.domain.vehicle

data class CachedVehicleDetail(
    val vehicle: VehicleDetail,
    val cachedAtEpochMillis: Long,
)

data class CatalogSyncResult(
    val refreshed: Boolean,
    val appliedRevision: Long,
)

// 服务端组合版本：原始修订乘四，低两位是车辆可见范围。
internal fun Long.vehicleDataRevision(): Long = this / 4L
internal fun Long.vehicleScopeBits(): Long = this % 4L

internal fun vehicleScopeLost(previous: Long, target: Long): Boolean =
    target < 0 || (previous.vehicleScopeBits() and target.vehicleScopeBits().inv()) != 0L

interface VehicleCacheRepository {
    suspend fun invalidateRestrictedSnapshot(userId: Long, targetRevision: Long) = Unit

    suspend fun hasSnapshotAtRevision(userId: Long, revision: Long): Boolean = false

    suspend fun search(userId: Long, normalizedKeyword: String): List<VehicleCandidate>

    suspend fun search(userId: Long, normalizedKeyword: String, limit: Int): List<VehicleCandidate> =
        search(userId, normalizedKeyword).take(limit)

    suspend fun synchronizeCatalog(
        accessToken: String,
        userId: Long,
        forceVersionCheck: Boolean = false,
        targetRevision: Long? = null,
    ): CatalogSyncResult

    suspend fun getDetail(userId: Long, vehicleId: Long): CachedVehicleDetail?

    suspend fun clearSnapshot(userId: Long)
}
