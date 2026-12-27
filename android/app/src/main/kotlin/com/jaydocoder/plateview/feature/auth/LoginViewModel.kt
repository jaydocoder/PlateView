package com.jaydocoder.plateview.feature.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jaydocoder.plateview.data.network.AppErrorMapper
import com.jaydocoder.plateview.data.network.AppErrorTelemetry
import com.jaydocoder.plateview.data.network.displayText
import com.jaydocoder.plateview.data.network.rethrowIfCancellation
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.jaydocoder.plateview.data.workorder.WechatAttachmentCacheSyncScheduler

data class LoginUiState(
    val username: String = "",
    val password: String = "",
    val isLoading: Boolean = false,
    val message: String? = null,
)

@HiltViewModel
class LoginViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val attachmentCacheSyncScheduler: WechatAttachmentCacheSyncScheduler,
) : ViewModel() {
    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    fun updateUsername(value: String) = _uiState.update { it.copy(username = value, message = null) }
    fun updatePassword(value: String) = _uiState.update { it.copy(password = value, message = null) }
    fun login() = viewModelScope.launch {
        val state = _uiState.value
        if (state.username.isBlank() || state.password.isBlank()) return@launch
        _uiState.update { it.copy(isLoading = true, message = null) }
        runCatching { authRepository.login(state.username, state.password) }
            .onSuccess {
                attachmentCacheSyncScheduler.scheduleImmediate()
                _uiState.update { it.copy(isLoading = false, password = "", message = "登录成功") }
            }
            .onFailure { throwable ->
                throwable.rethrowIfCancellation()
                val error = AppErrorMapper.map("登录", throwable)
                val message = if (error.httpStatus == 401) {
                    error.copy(message = "账号或密码不正确").displayText()
                } else {
                    error.also(AppErrorTelemetry::report).displayText()
                }
                _uiState.update { it.copy(isLoading = false, message = message) }
            }
    }
}
