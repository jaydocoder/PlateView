package com.jaydocoder.plateview.feature.auth

import android.content.Context
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.Retrofit
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.ConcurrentHashMap
import com.jaydocoder.plateview.domain.workorder.WorkOrderRepository
import com.jaydocoder.plateview.data.network.ClientPolicyApi
import com.jaydocoder.plateview.data.network.ClientRuntimePolicy
import com.jaydocoder.plateview.feature.consistency.CatalogConsistencyCoordinator
import com.jaydocoder.plateview.feature.consistency.ClientCatalogState

private val Context.authDataStore by preferencesDataStore("auth_session")

data class AuthSession(
    val accessToken: String,
    val refreshToken: String,
    val username: String,
    val role: String,
    val userId: Long = 0L,
    val avatarVersion: Long = 0L,
    val scheduleEnabled: Boolean = false,
    val updatePolicy: String = "OPTIONAL",
    val wechatWorkOrderAccessEnabled: Boolean = false,
    val douyinDockEnabled: Boolean = false,
)
data class LoginRequest(val username: String, val password: String)
data class LoginResponse(val accessToken: String, val refreshToken: String, val user: UserDto, val runtimePolicy: ClientRuntimePolicy, val catalogState: ClientCatalogState? = null, val wechatSyncHealth: WechatSyncHealthDto? = null)
data class UserDto(val id: Long, val username: String, val role: String, val avatarVersion: Long, val scheduleEnabled: Boolean = false, val updatePolicy: String = "OPTIONAL", val wechatWorkOrderAccessEnabled: Boolean = false, val douyinDockEnabled: Boolean = false)
data class ProfileDto(val id: Long, val username: String, val role: String, val avatarVersion: Long, val hasAvatar: Boolean, val scheduleEnabled: Boolean = false, val updatePolicy: String = "OPTIONAL", val wechatWorkOrderAccessEnabled: Boolean = false, val runtimePolicy: ClientRuntimePolicy? = null, val catalogState: ClientCatalogState? = null, val wechatSyncHealth: WechatSyncHealthDto? = null)
data class ProfileUpdateRequest(
    val username: String? = null,
    val password: String? = null,
    val currentPassword: String? = null,
)

interface AuthSessionProvider {
    val session: Flow<AuthSession?>

    suspend fun logout()

    /** 前台页面需要立即确认目录版本时调用；测试替身默认不执行网络操作。 */
    suspend fun refreshCatalogState(force: Boolean = true) = Unit
}

interface AuthApi {
    @POST("auth/login")
    suspend fun login(@Body request: LoginRequest): LoginResponse

    @GET("auth/profile")
    suspend fun profile(@Header("Authorization") authorization: String): ProfileDto

    @POST("auth/profile")
    suspend fun updateProfile(
        @Header("Authorization") authorization: String,
        @Body request: ProfileUpdateRequest,
    )

    @Multipart
    @POST("auth/profile/avatar")
    suspend fun uploadAvatar(
        @Header("Authorization") authorization: String,
        @Part avatar: MultipartBody.Part,
    ): ProfileDto

    @GET("auth/profile/avatar")
    suspend fun downloadAvatar(@Header("Authorization") authorization: String): ResponseBody

    @POST("auth/profile/avatar/delete")
    suspend fun deleteAvatar(@Header("Authorization") authorization: String): ProfileDto
}

@Singleton
class AuthRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: AuthApi,
    private val workOrderRepository: WorkOrderRepository,
    private val runtimeCoordinator: ClientRuntimeCoordinator,
    private val catalogConsistencyCoordinator: CatalogConsistencyCoordinator,
    private val clientPolicyApi: ClientPolicyApi,
    private val wechatSyncHealthRepository: WechatSyncHealthRepository,
) : AuthSessionProvider {
    private val catalogCheckMutex = Mutex()
    private val catalogStates = AccountCatalogStateCache()
    override val session: Flow<AuthSession?> = context.authDataStore.data.map { p ->
        val access = p[ACCESS] ?: return@map null
        val refresh = p[REFRESH] ?: return@map null
        AuthSession(
            accessToken = access,
            refreshToken = refresh,
            username = p[USERNAME].orEmpty(),
            role = p[ROLE].orEmpty(),
            userId = p[USER_ID] ?: return@map null,
            avatarVersion = p[AVATAR_VERSION] ?: 0L,
            scheduleEnabled = p[SCHEDULE_ENABLED] ?: false,
            douyinDockEnabled = p[DOUYIN_DOCK_ENABLED] ?: false,
            updatePolicy = p[UPDATE_POLICY] ?: "OPTIONAL",
            wechatWorkOrderAccessEnabled = p[WECHAT_WORK_ORDER_ACCESS] ?: false,
        )
    }

    suspend fun login(username: String, password: String) {
        val response = api.login(LoginRequest(username, password))
        if (!response.user.wechatWorkOrderAccessEnabled) {
            workOrderRepository.clear(response.user.id)
        }
        response.catalogState?.let {
            catalogConsistencyCoordinator.invalidateRestrictedVehicleSnapshot(response.user.id, it.vehicleRevision)
        }
        context.authDataStore.edit { preferences ->
            preferences[ACCESS] = response.accessToken
            preferences[REFRESH] = response.refreshToken
            preferences[USER_ID] = response.user.id
            preferences[USERNAME] = response.user.username
            preferences[ROLE] = response.user.role
            preferences[AVATAR_VERSION] = response.user.avatarVersion
            preferences[SCHEDULE_ENABLED] = response.user.scheduleEnabled
            preferences[DOUYIN_DOCK_ENABLED] = response.user.douyinDockEnabled
            preferences[UPDATE_POLICY] = response.user.updatePolicy
            preferences[WECHAT_WORK_ORDER_ACCESS] = response.user.wechatWorkOrderAccessEnabled
        }
        val session = response.user.toSession(response.accessToken, response.refreshToken)
        runtimeCoordinator.apply(session, response.runtimePolicy)
        response.catalogState?.let { acceptCatalogState(session, it, force = true) }
        wechatSyncHealthRepository.apply(response.wechatSyncHealth)
    }

    override suspend fun logout() = catalogCheckMutex.withLock { clearCurrentSession() }

    internal suspend fun logoutIfCurrent(expected: AuthSession) = catalogCheckMutex.withLock {
        if (session.first()?.accessToken == expected.accessToken) clearCurrentSession()
    }

    private suspend fun clearCurrentSession() {
        val userId = session.first()?.userId
        userId?.let { catalogConsistencyCoordinator.deactivate(it) }
        userId?.let(catalogStates::remove)
        wechatSyncHealthRepository.clear()
        completeLogout(
            clearSession = { context.authDataStore.edit { it.clear() } },
        )
    }

    suspend fun updateAvatarVersion(version: Long) {
        context.authDataStore.edit { preferences -> preferences[AVATAR_VERSION] = version }
    }

    suspend fun updateProfile(accessToken: String, request: ProfileUpdateRequest) {
        api.updateProfile("Bearer $accessToken", request)
    }

    suspend fun validateSession(session: AuthSession) {
        catalogCheckMutex.withLock {
            validateSessionLocked(session)
        }
    }

    suspend fun checkCatalogState(session: AuthSession, force: Boolean = false, fast: Boolean = false) = catalogCheckMutex.withLock {
        if (this.session.first()?.accessToken != session.accessToken) return@withLock
        val now = System.currentTimeMillis()
        val cached = catalogStates.get(session.userId)
        if (!force && !catalogStates.shouldProbe(session.userId, now)) return@withLock
        val remote = clientPolicyApi.catalogState("Bearer ${session.accessToken}")
        if (this.session.first()?.accessToken != session.accessToken) return@withLock
        if (cached != null && cached.state.policyRevision != remote.policyRevision) {
            validateSessionLocked(session)
            return@withLock
        }
        acceptCatalogState(session, remote, force = true, fast = fast)
    }

    override suspend fun refreshCatalogState(force: Boolean) {
        if (com.jaydocoder.plateview.BuildConfig.CATALOG_SYNC_MODE != "legacy") return
        session.first()?.let { checkCatalogState(it, force) }
    }

    internal suspend fun reportCatalogProbeFailure(expected: AuthSession) {
        if (session.first()?.accessToken == expected.accessToken) {
            catalogConsistencyCoordinator.markUnavailable("CATALOG_CHECK_FAILED")
        }
    }

    suspend fun reportValidationFailure(errorCode: String) {
        catalogConsistencyCoordinator.markUnavailable(errorCode)
        wechatSyncHealthRepository.markUnknown()
    }

    private suspend fun validateSessionLocked(session: AuthSession) {
        val profile = api.profile("Bearer ${session.accessToken}")
        if (this.session.first()?.accessToken != session.accessToken) return
        profile.runtimePolicy?.let { runtimeCoordinator.apply(session, it) }
        profile.catalogState?.let { acceptCatalogState(session, it) }
        wechatSyncHealthRepository.apply(profile.wechatSyncHealth)
    }

    private suspend fun acceptCatalogState(
        session: AuthSession,
        state: ClientCatalogState,
        force: Boolean = false,
        fast: Boolean = false,
    ) {
        val now = System.currentTimeMillis()
        val cached = catalogStates.get(session.userId)
        val policyChanged = cached != null && cached.state.policyRevision != state.policyRevision
        if (!force && !policyChanged && !catalogStates.shouldProbe(session.userId, now)) return
        if (this.session.first()?.accessToken != session.accessToken) return
        catalogConsistencyCoordinator.accept(session, state, fast)
        catalogStates.remember(session.userId, state)
    }

    private companion object {
        val ACCESS = stringPreferencesKey("access")
        val REFRESH = stringPreferencesKey("refresh")
        val USERNAME = stringPreferencesKey("username")
        val ROLE = stringPreferencesKey("role")
        val USER_ID = longPreferencesKey("user_id")
        val AVATAR_VERSION = longPreferencesKey("avatar_version")
        val SCHEDULE_ENABLED = androidx.datastore.preferences.core.booleanPreferencesKey("schedule_enabled")
        val DOUYIN_DOCK_ENABLED = androidx.datastore.preferences.core.booleanPreferencesKey("douyin_dock_enabled")
        val UPDATE_POLICY = stringPreferencesKey("update_policy")
        val WECHAT_WORK_ORDER_ACCESS = androidx.datastore.preferences.core.booleanPreferencesKey("wechat_work_order_access")
    }
}

internal class AccountCatalogStateCache(
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    private val states = ConcurrentHashMap<Long, CachedCatalogState>()

    fun remember(userId: Long, state: ClientCatalogState) {
        val now = clockMillis()
        val previous = states[userId]
        val changed = previous == null || previous.state.revisionKey() != state.revisionKey()
        val unchangedProbeCount = if (changed) 0 else checkNotNull(previous).unchangedProbeCount + 1
        val nextProbeAt = now + when {
            changed -> CATALOG_PROBE_AFTER_CHANGE_MILLIS
            unchangedProbeCount == 1 -> CATALOG_PROBE_BACKOFF_MILLIS
            else -> CATALOG_PROBE_MAX_INTERVAL_MILLIS
        }
        states[userId] = CachedCatalogState(
            state = state,
            receivedAtEpochMillis = now,
            lastCatalogProbeAtEpochMillis = now,
            nextCatalogProbeAtEpochMillis = nextProbeAt,
            unchangedProbeCount = unchangedProbeCount,
        )
    }

    fun get(userId: Long): CachedCatalogState? = states[userId]

    fun shouldProbe(userId: Long, now: Long): Boolean = states[userId]?.let {
        now >= it.nextCatalogProbeAtEpochMillis
    } ?: true

    fun remove(userId: Long) {
        states.remove(userId)
    }
}

internal data class CachedCatalogState(
    val state: ClientCatalogState,
    val receivedAtEpochMillis: Long,
    val lastCatalogProbeAtEpochMillis: Long = receivedAtEpochMillis,
    val nextCatalogProbeAtEpochMillis: Long = receivedAtEpochMillis,
    val unchangedProbeCount: Int = 0,
)

private fun ClientCatalogState.revisionKey(): List<Long> = listOf(
    vehicleRevision,
    workOrderRevision,
    wechatMessageRevision,
    attachmentManifestRevision,
    policyRevision,
    rebuildGeneration,
)

private const val CATALOG_PROBE_AFTER_CHANGE_MILLIS = 60_000L
private const val CATALOG_PROBE_BACKOFF_MILLIS = 2 * 60 * 1_000L
private const val CATALOG_PROBE_MAX_INTERVAL_MILLIS = 5 * 60 * 1_000L

internal suspend fun completeLogout(
    clearSession: suspend () -> Unit,
) {
    clearSession()
}

@Module
@InstallIn(SingletonComponent::class)
object AuthModule {
    @Provides
    @Singleton
    fun provideAuthApi(retrofit: Retrofit): AuthApi = retrofit.create(AuthApi::class.java)

    @Provides
    @Singleton
    fun provideClientPolicyApi(retrofit: Retrofit): ClientPolicyApi = retrofit.create(ClientPolicyApi::class.java)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AuthBindingModule {
    @Binds
    @Singleton
    abstract fun bindAuthSessionProvider(repository: AuthRepository): AuthSessionProvider
}

private fun UserDto.toSession(accessToken: String, refreshToken: String) = AuthSession(
    accessToken = accessToken,
    refreshToken = refreshToken,
    username = username,
    role = role,
    userId = id,
    avatarVersion = avatarVersion,
    scheduleEnabled = scheduleEnabled,
    douyinDockEnabled = douyinDockEnabled,
    updatePolicy = updatePolicy,
    wechatWorkOrderAccessEnabled = wechatWorkOrderAccessEnabled,
)
