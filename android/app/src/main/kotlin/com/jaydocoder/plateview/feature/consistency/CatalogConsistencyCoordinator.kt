package com.jaydocoder.plateview.feature.consistency

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.jaydocoder.plateview.data.network.ClientRuntimePolicyProvider
import com.jaydocoder.plateview.domain.vehicle.VehicleCacheRepository
import com.jaydocoder.plateview.domain.vehicle.vehicleDataRevision
import com.jaydocoder.plateview.domain.vehicle.vehicleScopeBits
import com.jaydocoder.plateview.domain.workorder.WorkOrderRepository
import com.jaydocoder.plateview.feature.auth.AuthSession
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val Context.catalogConsistencyDataStore by preferencesDataStore("catalog_consistency")

data class ClientCatalogState(
    val vehicleRevision: Long,
    val workOrderRevision: Long,
    val wechatMessageRevision: Long,
    val attachmentManifestRevision: Long,
    val policyRevision: Long,
    val serverTime: String,
    val rebuildGeneration: Long = 0,
)

enum class CatalogKind { VEHICLE, WORK_ORDER, WECHAT_MESSAGE, ATTACHMENT }

enum class CatalogSyncStatus { CONFIRMED, CHECKING, OUTDATED, SYNCING, OFFLINE_STALE, FAILED, PERMISSION_REVOKED }

internal enum class CatalogReconcileAction { CONFIRM, SYNCHRONIZE, REVOKE, REJECT_ROLLBACK }

internal fun catalogReconcileAction(
    appliedRevision: Long,
    remoteRevision: Long,
    kind: CatalogKind = CatalogKind.WORK_ORDER,
): CatalogReconcileAction = when {
    remoteRevision < 0 -> CatalogReconcileAction.REVOKE
    (if (kind == CatalogKind.VEHICLE) appliedRevision.vehicleDataRevision() > remoteRevision.vehicleDataRevision()
    else appliedRevision > remoteRevision) -> CatalogReconcileAction.REJECT_ROLLBACK
    appliedRevision == remoteRevision -> CatalogReconcileAction.CONFIRM
    else -> CatalogReconcileAction.SYNCHRONIZE
}

internal fun catalogTargetsForAccount(
    hasWechatAccess: Boolean,
    vehicleRevision: Long,
    workOrderRevision: Long,
    messageRevision: Long,
    attachmentRevision: Long,
): Map<CatalogKind, Long> = mapOf(
    CatalogKind.VEHICLE to vehicleRevision,
    CatalogKind.WORK_ORDER to if (hasWechatAccess) workOrderRevision else -1L,
    CatalogKind.WECHAT_MESSAGE to if (hasWechatAccess) messageRevision else -1L,
    CatalogKind.ATTACHMENT to if (hasWechatAccess) attachmentRevision else -1L,
)

internal fun catalogSyncFailureCode(error: Throwable): String =
    error.message?.takeIf { it == "SYNC_TARGET_VERSION_MISMATCH" }
        ?: error::class.simpleName
        ?: "SYNC_FAILED"

internal fun shouldDeferCatalogSync(lastSuccessfulSyncAtEpochMillis: Long, now: Long): Boolean =
    lastSuccessfulSyncAtEpochMillis > 0 &&
        now - lastSuccessfulSyncAtEpochMillis < MINIMUM_CATALOG_SYNC_INTERVAL_MILLIS

internal fun CatalogFreshness.unavailableAfterNetworkFailure(
    now: Long,
    errorCode: String,
): CatalogFreshness = if (status == CatalogSyncStatus.PERMISSION_REVOKED) {
    this
} else {
    copy(
        status = if (now - lastConfirmedAtEpochMillis > MAX_ACCEPTABLE_STALENESS_MILLIS) CatalogSyncStatus.OFFLINE_STALE else status,
        lastErrorCode = errorCode,
    )
}

internal fun CatalogFreshness.revoked(remoteRevision: Long): CatalogFreshness = copy(
    appliedRevision = 0,
    observedServerRevision = remoteRevision,
    lastConfirmedAtEpochMillis = 0,
    lastSuccessfulSyncAtEpochMillis = 0,
    status = CatalogSyncStatus.PERMISSION_REVOKED,
    lastErrorCode = null,
)

internal fun CatalogFreshness.resetForPolicyChange(): CatalogFreshness = CatalogFreshness(kind)

data class CatalogFreshness(
    val kind: CatalogKind,
    val appliedRevision: Long = 0,
    val observedServerRevision: Long = 0,
    val lastConfirmedAtEpochMillis: Long = 0,
    val lastSuccessfulSyncAtEpochMillis: Long = 0,
    val status: CatalogSyncStatus = CatalogSyncStatus.CHECKING,
    val lastErrorCode: String? = null,
) {
    fun isConfirmed(now: Long = System.currentTimeMillis()): Boolean =
        status == CatalogSyncStatus.CONFIRMED && now - lastConfirmedAtEpochMillis <= MAX_ACCEPTABLE_STALENESS_MILLIS

}

private const val MAX_ACCEPTABLE_STALENESS_MILLIS = 5 * 60 * 1_000L
private const val MINIMUM_CATALOG_SYNC_INTERVAL_MILLIS = 60_000L

interface CatalogConsistencyStateProvider {
    val freshness: StateFlow<Map<CatalogKind, CatalogFreshness>>
}

object DefaultCatalogConsistencyStateProvider : CatalogConsistencyStateProvider {
    override val freshness: StateFlow<Map<CatalogKind, CatalogFreshness>> = MutableStateFlow(
        CatalogKind.entries.associateWith(::CatalogFreshness),
    )
}

@Singleton
class CatalogConsistencyCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val vehicleCacheRepository: VehicleCacheRepository,
    private val workOrderRepository: WorkOrderRepository,
    private val runtimePolicyProvider: ClientRuntimePolicyProvider,
) : CatalogConsistencyStateProvider {
    private val kindLocks = CatalogKind.entries.associateWith { Mutex() }
    private val latestStates = ConcurrentHashMap<Long, Triple<AuthSession, ClientCatalogState, Boolean>>()
    private val accountJobs = ConcurrentHashMap<Long, Job>()
    private val networkSlots = Semaphore(2)
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeUserId = AtomicLong(NO_ACTIVE_USER)
    private val _freshness = MutableStateFlow(CatalogKind.entries.associateWith(::CatalogFreshness))
    override val freshness: StateFlow<Map<CatalogKind, CatalogFreshness>> = _freshness.asStateFlow()
    internal suspend fun invalidateRestrictedVehicleSnapshot(userId: Long, revision: Long) {
        vehicleCacheRepository.invalidateRestrictedSnapshot(userId, revision)
    }


    suspend fun accept(session: AuthSession, remote: ClientCatalogState, fast: Boolean = false) {
        activateAccount(session.userId)
        val id = session.userId
        synchronized(accountJobs) {
            latestStates[id] = Triple(session, remote, fast || latestStates[id]?.third == true)
            if (accountJobs[id]?.isActive == true) return
            accountJobs[id] = applicationScope.launch {
                try {
                    while (true) {
                        val target = synchronized(accountJobs) {
                            latestStates.remove(id).also { if (it == null) accountJobs.remove(id) }
                        } ?: break
                        process(target.first, target.second, target.third)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    synchronized(accountJobs) { accountJobs.remove(id) }
                    if (isActiveAccount(id)) markUnavailable(catalogSyncFailureCode(error))
                }
            }
        }
    }

    private suspend fun process(session: AuthSession, remote: ClientCatalogState, fast: Boolean) = coroutineScope {
        if (!isActiveAccount(session.userId)) return@coroutineScope
        var local = load(session.userId)
        val previousPolicyRevision = loadPolicyRevision(session.userId)
        if (previousPolicyRevision != remote.policyRevision) {
            resetForPolicyChange(session.userId, local)
            persistPolicyRevision(session.userId, remote.policyRevision)
            local = load(session.userId)
        }
        val previousRebuildGeneration = loadRebuildGeneration(session.userId)
        if (previousRebuildGeneration != remote.rebuildGeneration) {
            resetForPolicyChange(session.userId, local)
            persistRebuildGeneration(session.userId, remote.rebuildGeneration)
            local = load(session.userId)
        }
        val targets = catalogTargetsForAccount(
            hasWechatAccess = session.wechatWorkOrderAccessEnabled,
            vehicleRevision = remote.vehicleRevision,
            workOrderRevision = remote.workOrderRevision,
            messageRevision = remote.wechatMessageRevision,
            attachmentRevision = remote.attachmentManifestRevision,
        )
        if (!isActiveAccount(session.userId)) return@coroutineScope
        _freshness.update { current -> targets.mapValues { (kind, revision) ->
            val old = current[kind] ?: local[kind].orEmpty(kind)
            if (old.appliedRevision == revision || (revision < 0 && old.status == CatalogSyncStatus.PERMISSION_REVOKED)) old
            else old.copy(observedServerRevision = revision, status = CatalogSyncStatus.OUTDATED)
        } }
        suspend fun text(kind: CatalogKind) = reconcile(session, kind, targets.getValue(kind), local[kind].orEmpty(kind), fast)
        val attachment = targets.getValue(CatalogKind.ATTACHMENT)
        if (attachment < 0) reconcile(session, CatalogKind.ATTACHMENT, attachment, local[CatalogKind.ATTACHMENT].orEmpty(CatalogKind.ATTACHMENT))
        val vehicle = async { text(CatalogKind.VEHICLE) }
        text(CatalogKind.WORK_ORDER)
        text(CatalogKind.WECHAT_MESSAGE)
        vehicle.await()
        // 附件由独立 WorkManager 任务维护，不阻塞文字目录追赶。
    }

    suspend fun markUnavailable(errorCode: String) {
        val now = System.currentTimeMillis()
        _freshness.value = _freshness.value.mapValues { (_, current) ->
            current.unavailableAfterNetworkFailure(now, errorCode)
        }
    }

    suspend fun deactivate(userId: Long) {
        if (activeUserId.compareAndSet(userId, NO_ACTIVE_USER)) {
            latestStates.remove(userId)
            accountJobs.remove(userId)?.cancel()
            _freshness.value = CatalogKind.entries.associateWith(::CatalogFreshness)
        }
    }

    private suspend fun reconcile(
        session: AuthSession,
        kind: CatalogKind,
        remoteRevision: Long,
        initial: CatalogFreshness,
        fast: Boolean = false,
    ) = kindLocks.getValue(kind).withLock {
        if (kind == CatalogKind.VEHICLE && remoteRevision >= 0) {
            invalidateRestrictedVehicleSnapshot(session.userId, remoteRevision)
        }
        val vehicleScopeChanged = kind == CatalogKind.VEHICLE &&
            initial.appliedRevision.vehicleScopeBits() != remoteRevision.vehicleScopeBits()
        when (catalogReconcileAction(initial.appliedRevision, remoteRevision, kind)) {
            CatalogReconcileAction.REVOKE -> {
                if (initial.status == CatalogSyncStatus.PERMISSION_REVOKED) return@withLock
                revoke(session.userId, kind)
                persist(session.userId, initial.revoked(remoteRevision))
                return@withLock
            }
            CatalogReconcileAction.REJECT_ROLLBACK -> {
                persist(session.userId, initial.copy(
                    observedServerRevision = remoteRevision,
                    status = CatalogSyncStatus.FAILED,
                    lastErrorCode = "SERVER_REVISION_ROLLBACK",
                ))
                return@withLock
            }
            CatalogReconcileAction.CONFIRM, CatalogReconcileAction.SYNCHRONIZE -> Unit
        }
        val now = System.currentTimeMillis()
        val repair = when (kind) {
            // 登录前可能已清掉旧权限快照，不能只信已应用版本记录。
            CatalogKind.VEHICLE -> initial.appliedRevision == remoteRevision &&
                !vehicleCacheRepository.hasSnapshotAtRevision(session.userId, remoteRevision)
            CatalogKind.WORK_ORDER -> workOrderRepository.needsCatalogRepair(session.userId, true, false)
            CatalogKind.WECHAT_MESSAGE -> workOrderRepository.needsCatalogRepair(session.userId, false, true)
            else -> false
        }
        if (!repair && initial.appliedRevision == remoteRevision) {
            persist(session.userId, initial.copy(
                observedServerRevision = remoteRevision,
                lastConfirmedAtEpochMillis = now,
                status = CatalogSyncStatus.CONFIRMED,
                lastErrorCode = null,
            ))
            return@withLock
        }
        if (!fast && !repair && !vehicleScopeChanged && shouldDeferCatalogSync(initial.lastSuccessfulSyncAtEpochMillis, now)) {
            persist(session.userId, initial.copy(
                observedServerRevision = remoteRevision,
                status = CatalogSyncStatus.OUTDATED,
                lastErrorCode = null,
            ))
            return@withLock
        }
        persist(session.userId, initial.copy(
            observedServerRevision = remoteRevision,
            status = CatalogSyncStatus.SYNCING,
            lastErrorCode = null,
        ))
        try {
            val appliedRevision = networkSlots.withPermit { synchronize(session, kind, remoteRevision) }
            if (appliedRevision != remoteRevision) {
                throw IllegalStateException("SYNC_TARGET_VERSION_MISMATCH")
            }
            val completedAt = System.currentTimeMillis()
            persist(session.userId, initial.copy(
                appliedRevision = appliedRevision,
                observedServerRevision = remoteRevision,
                lastConfirmedAtEpochMillis = completedAt,
                lastSuccessfulSyncAtEpochMillis = completedAt,
                status = CatalogSyncStatus.CONFIRMED,
                lastErrorCode = null,
            ))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            persist(session.userId, initial.copy(
                observedServerRevision = remoteRevision,
                status = CatalogSyncStatus.FAILED,
                lastErrorCode = catalogSyncFailureCode(error),
            ))
        }
    }

    private suspend fun synchronize(session: AuthSession, kind: CatalogKind, targetRevision: Long): Long {
        check(isActiveAccount(session.userId)) { "账号已切换，取消旧账号目录同步" }
        return when (kind) {
            CatalogKind.VEHICLE -> vehicleCacheRepository.synchronizeCatalog(
                session.accessToken,
                session.userId,
                forceVersionCheck = true,
                targetRevision = targetRevision,
            ).appliedRevision
            CatalogKind.WORK_ORDER -> workOrderRepository.synchronize(
                session.accessToken, session.userId, true, targetRevision, null,
            ).workOrderRevision
            CatalogKind.WECHAT_MESSAGE -> workOrderRepository.synchronize(
                session.accessToken, session.userId, true, null, targetRevision,
            ).messageRevision
            CatalogKind.ATTACHMENT -> workOrderRepository.synchronizeAttachmentManifest(
                session.accessToken,
                session.userId,
            ).appliedRevision
        }
    }

    private suspend fun revoke(userId: Long, kind: CatalogKind) {
        when (kind) {
            CatalogKind.VEHICLE -> vehicleCacheRepository.clearSnapshot(userId)
            CatalogKind.WORK_ORDER -> workOrderRepository.clearWorkOrders(userId)
            CatalogKind.WECHAT_MESSAGE -> workOrderRepository.clearMessages(userId)
            CatalogKind.ATTACHMENT -> workOrderRepository.clearAttachmentCache(userId)
        }
    }

    private suspend fun resetForPolicyChange(userId: Long, current: Map<CatalogKind, CatalogFreshness>) {
        CatalogKind.entries.forEach { kind ->
            revoke(userId, kind)
            persist(userId, current[kind].orEmpty(kind).resetForPolicyChange())
        }
    }

    private suspend fun load(userId: Long): Map<CatalogKind, CatalogFreshness> {
        val preferences = context.catalogConsistencyDataStore.data.first()
        return CatalogKind.entries.associateWith { kind ->
            val prefix = "$userId.${kind.name}"
            CatalogFreshness(
                kind = kind,
                appliedRevision = preferences[longPreferencesKey("$prefix.applied")] ?: 0,
                observedServerRevision = preferences[longPreferencesKey("$prefix.observed")] ?: 0,
                lastConfirmedAtEpochMillis = preferences[longPreferencesKey("$prefix.confirmed")] ?: 0,
                lastSuccessfulSyncAtEpochMillis = preferences[longPreferencesKey("$prefix.synced")] ?: 0,
                status = preferences[stringPreferencesKey("$prefix.status")]?.let(CatalogSyncStatus::valueOf)
                    ?: CatalogSyncStatus.CHECKING,
                lastErrorCode = preferences[stringPreferencesKey("$prefix.error")],
            )
        }
    }

    private suspend fun persist(userId: Long, value: CatalogFreshness) {
        val prefix = "$userId.${value.kind.name}"
        context.catalogConsistencyDataStore.edit { preferences ->
            preferences[longPreferencesKey("$prefix.applied")] = value.appliedRevision
            preferences[longPreferencesKey("$prefix.observed")] = value.observedServerRevision
            preferences[longPreferencesKey("$prefix.confirmed")] = value.lastConfirmedAtEpochMillis
            preferences[longPreferencesKey("$prefix.synced")] = value.lastSuccessfulSyncAtEpochMillis
            preferences[stringPreferencesKey("$prefix.status")] = value.status.name
            value.lastErrorCode?.let { preferences[stringPreferencesKey("$prefix.error")] = it }
                ?: preferences.remove(stringPreferencesKey("$prefix.error"))
        }
        if (isActiveAccount(userId)) _freshness.update { it + (value.kind to value) }
    }

    private suspend fun activateAccount(userId: Long) {
        val previous = activeUserId.getAndSet(userId)
        if (previous == userId) return
        if (previous != NO_ACTIVE_USER && previous != userId) {
            latestStates.remove(previous)
            accountJobs.remove(previous)?.cancel()
        }
        _freshness.value = load(userId)
    }

    private fun isActiveAccount(userId: Long): Boolean = activeUserId.get() == userId

    private suspend fun loadPolicyRevision(userId: Long): Long = context.catalogConsistencyDataStore.data.first()[
        longPreferencesKey("$userId.policyRevision")
    ] ?: 0L

    private suspend fun persistPolicyRevision(userId: Long, revision: Long) {
        context.catalogConsistencyDataStore.edit { preferences ->
            preferences[longPreferencesKey("$userId.policyRevision")] = revision
        }
    }

    private suspend fun loadRebuildGeneration(userId: Long): Long = context.catalogConsistencyDataStore.data.first()[
        longPreferencesKey("$userId.rebuildGeneration")
    ] ?: 0L

    private suspend fun persistRebuildGeneration(userId: Long, generation: Long) {
        context.catalogConsistencyDataStore.edit { preferences ->
            preferences[longPreferencesKey("$userId.rebuildGeneration")] = generation
        }
    }

    private fun CatalogFreshness?.orEmpty(kind: CatalogKind): CatalogFreshness = this ?: CatalogFreshness(kind)

    private companion object {
        const val NO_ACTIVE_USER = -1L
    }
}
