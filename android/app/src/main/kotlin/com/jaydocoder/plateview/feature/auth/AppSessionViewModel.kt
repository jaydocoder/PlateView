package com.jaydocoder.plateview.feature.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jaydocoder.plateview.BuildConfig
import com.jaydocoder.plateview.data.network.CatalogEventClient
import com.jaydocoder.plateview.data.network.ClientRuntimePolicyRepository
import com.jaydocoder.plateview.data.network.catalogRetryAfterMillis
import com.jaydocoder.plateview.feature.consistency.runForegroundChecks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withTimeoutOrNull
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlin.random.Random
import retrofit2.HttpException

private const val MINIMUM_VALIDATION_INTERVAL_MILLIS = 55_000L
private const val MAXIMUM_VALIDATION_INTERVAL_MILLIS = 65_000L

@HiltViewModel
class AppSessionViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val runtimePolicy: ClientRuntimePolicyRepository,
    private val catalogEvents: CatalogEventClient,
) : ViewModel() {

    val session: StateFlow<AuthSession?> = authRepository.session.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        null,
    )

    private var validationJob: Job? = null
    private var catalogJob: Job? = null
    private val online = MutableStateFlow(false)

    fun setNetworkAvailable(available: Boolean) {
        online.value = available
    }

    private suspend fun monitorCatalog() {
        combine(authRepository.session, runtimePolicy.policy, online) { current, policy, connected ->
            if (connected && current != null) current to policy.apiBaseUrl else null
        }.distinctUntilChanged().collectLatest { target ->
            if (target == null) return@collectLatest
            val (current, baseUrl) = target
            coroutineScope {
                val wake = Channel<Unit>(Channel.CONFLATED)
                if (BuildConfig.CATALOG_SYNC_MODE == "dual") launch {
                    var failures = 0
                    while (isActive) {
                        val retry = catalogEvents.listen(baseUrl, current.accessToken) { wake.trySend(Unit) }
                        delay(maxOf(retry ?: 0L, (1_000L shl failures).coerceAtMost(30_000L)) + Random.nextLong(250))
                        failures = (failures + 1).coerceAtMost(5)
                    }
                }
                var failures = 0
                runForegroundChecks(wake) {
                    var retry: Long? = null
                    val success = try {
                        withTimeoutOrNull(5_000) {
                            authRepository.checkCatalogState(current, force = true, fast = true)
                            true
                        } == true
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: HttpException) {
                        if (error.code() == 401 || error.code() == 403) validateCurrentSession()
                        retry = catalogRetryAfterMillis(error.response()?.headers()?.get("Retry-After"))
                        false
                    } catch (_: Exception) {
                        false
                    }
                    if (success) {
                        failures = 0
                        null
                    } else {
                        authRepository.reportCatalogProbeFailure(current)
                        val backoff = (2_000L shl failures).coerceAtMost(15_000L)
                        failures = (failures + 1).coerceAtMost(3)
                        maxOf(retry ?: 0L, backoff) + Random.nextLong(250)
                    }
                }
            }
        }
    }

    fun setForeground(foreground: Boolean) {
        if (!foreground) {
            validationJob?.cancel()
            validationJob = null
            catalogJob?.cancel()
            catalogJob = null
            return
        }
        if (validationJob?.isActive == true) return
        if (BuildConfig.CATALOG_SYNC_MODE != "legacy") catalogJob = viewModelScope.launch { monitorCatalog() }
        validationJob = viewModelScope.launch {
            while (isActive) {
                validateCurrentSession()
                delay(sessionValidationDelayMillis())
            }
        }
    }

    fun logout() = viewModelScope.launch { authRepository.logout() }

    fun onNetworkAvailable() = viewModelScope.launch {
        if (BuildConfig.CATALOG_SYNC_MODE != "legacy") return@launch
        val currentSession = authRepository.session.first() ?: return@launch
        runCatching { authRepository.checkCatalogState(currentSession, force = true) }
            .onFailure { authRepository.reportValidationFailure("NETWORK_RECOVERY_CHECK_FAILED") }
    }

    private suspend fun validateCurrentSession() {
        val currentSession = authRepository.session.first() ?: return
        try {
            authRepository.validateSession(currentSession)
        } catch (error: HttpException) {
            if (error.code() == HTTP_UNAUTHORIZED) {
                authRepository.logoutIfCurrent(currentSession)
            } else {
                authRepository.reportValidationFailure("HTTP_${error.code()}")
            }
        } catch (_: IOException) {
            authRepository.reportValidationFailure("NETWORK_UNAVAILABLE")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            authRepository.reportValidationFailure("PROFILE_VALIDATION_FAILED")
        }
    }

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
    }
}

internal fun sessionValidationDelayMillis(
    nextLong: (Long, Long) -> Long = Random::nextLong,
): Long = nextLong(MINIMUM_VALIDATION_INTERVAL_MILLIS, MAXIMUM_VALIDATION_INTERVAL_MILLIS + 1L)
