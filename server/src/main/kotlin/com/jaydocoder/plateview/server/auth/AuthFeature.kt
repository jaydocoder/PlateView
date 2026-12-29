package com.jaydocoder.plateview.server.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.jaydocoder.plateview.server.client.CatalogStateResponse
import com.jaydocoder.plateview.server.client.CatalogStateService
import com.jaydocoder.plateview.server.client.ClientPolicyService
import com.jaydocoder.plateview.server.client.ClientRuntimePolicyResponse
import com.jaydocoder.plateview.server.client.WechatSyncHealthResponse
import com.jaydocoder.plateview.server.client.WechatSyncHealthService
import com.jaydocoder.plateview.server.client.catalogStateService
import com.jaydocoder.plateview.server.infrastructure.database.AuditEvent
import com.jaydocoder.plateview.server.infrastructure.database.AuditLogWriterKey
import com.jaydocoder.plateview.server.infrastructure.database.DataSourceKey
import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.infrastructure.web.ApiErrorResponse
import com.jaydocoder.plateview.server.infrastructure.web.OPENAPI_SPEC_ID
import com.jaydocoder.plateview.server.infrastructure.web.requestContext
import com.jaydocoder.plateview.server.jooq.tables.AuditLogs.AUDIT_LOGS
import com.jaydocoder.plateview.server.jooq.tables.RefreshSessions.REFRESH_SESSIONS
import com.jaydocoder.plateview.server.jooq.tables.Users.USERS
import io.github.smiley4.ktorswaggerui.dsl.config.PluginConfigDsl
import io.github.smiley4.ktorswaggerui.dsl.routing.get as documentedGet
import io.github.smiley4.ktorswaggerui.dsl.routing.post as documentedPost
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.core.readBytes
import io.ktor.utils.io.readRemaining
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import javax.sql.DataSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.jooq.impl.DSL
import org.mindrot.jbcrypt.BCrypt

internal fun Application.configureAuthenticationFeature() {
    val dataSource = attributes.getOrNull(DataSourceKey) ?: return
    val settings = authenticationSettings()
    val policyService = ClientPolicyService(dataSource)
    val catalogStateService = catalogStateService(dataSource)
    val service = AuthService(dataSource, settings, policyService, catalogStateService, WechatSyncHealthService(dataSource))
    service.ensureInitialAdministrator()

    install(io.ktor.server.auth.Authentication) {
        jwt("access-token") {
            realm = "PlateView"
            verifier(settings.verifier)
            validate { credential ->
                val userId = credential.payload.getClaim("userId").asLong()
                val user = userId?.let(service::findActiveUserById)
                if (
                    user == null ||
                    credential.payload.getClaim("role").asString() != user.role ||
                    credential.payload.getClaim("authVersion").asLong() != user.authVersion
                ) {
                    null
                } else {
                    JWTPrincipal(credential.payload)
                }
            }
            challenge { _, _ ->
                call.respond(
                    HttpStatusCode.Unauthorized,
                    ApiErrorResponse("UNAUTHENTICATED", "登录状态已失效，请重新登录", call.requestContext().requestId),
                )
            }
        }
    }

    routing {
        route("/auth") {
            documentedPost("/web-login", {
                specId = OPENAPI_SPEC_ID
                summary = "web-login"
                description = "Web 端账号密码登录，HttpOnly Cookie 下发刷新令牌并返回访问令牌"
                tags = setOf("Auth")
                protected = false
                request { body<LoginRequest>() }
                response {
                    code(HttpStatusCode.OK) { description = "登录成功" }
                    code(HttpStatusCode.Unauthorized) { description = "账号或密码错误" }
                }
            }) {
                val request = call.receive<LoginRequest>()
                val result = service.login(request.username, request.password, call.requestContext().requestId)
                if (result == null) {
                    call.respond(HttpStatusCode.Unauthorized, ApiErrorResponse("INVALID_CREDENTIALS", "账号或密码错误", call.requestContext().requestId))
                } else {
                    call.setWebRefreshCookie(result.refreshToken, settings.refreshLifetime, settings.webCookieSecure)
                    call.respond(result.toWebResponse())
                }
            }
            documentedPost("/web-refresh", {
                specId = OPENAPI_SPEC_ID
                summary = "web-refresh"
                description = "使用 HttpOnly Cookie 中的刷新令牌换取新的访问令牌"
                tags = setOf("Auth")
                protected = false
                response {
                    code(HttpStatusCode.OK) { description = "刷新成功" }
                    code(HttpStatusCode.Unauthorized) { description = "刷新令牌无效或已过期" }
                }
            }) {
                val refreshToken = call.webRefreshToken()
                val result = refreshToken?.let { service.refresh(it, call.requestContext().requestId) }
                if (result == null) {
                    call.clearWebRefreshCookie(settings.webCookieSecure)
                    call.respond(HttpStatusCode.Unauthorized, ApiErrorResponse("INVALID_REFRESH_TOKEN", "登录状态已失效，请重新登录", call.requestContext().requestId))
                } else {
                    call.setWebRefreshCookie(result.refreshToken, settings.refreshLifetime, settings.webCookieSecure)
                    call.respond(result.toWebResponse())
                }
            }
            documentedPost("/web-logout", {
                specId = OPENAPI_SPEC_ID
                summary = "web-logout"
                description = "清除 Web 端刷新 Cookie"
                tags = setOf("Auth")
                protected = false
                response { code(HttpStatusCode.NoContent) { description = "已退出" } }
            }) {
                call.webRefreshToken()?.let { service.logout(it, call.requestContext().requestId) }
                call.clearWebRefreshCookie(settings.webCookieSecure)
                call.respond(HttpStatusCode.NoContent)
            }
            documentedPost("/login", {
                specId = OPENAPI_SPEC_ID
                summary = "用户登录"
                description = "账号密码登录并返回访问令牌与刷新令牌"
                tags = setOf("认证")
                protected = false
                request { body<LoginRequest>() }
                response {
                    code(HttpStatusCode.OK) {
                        description = "登录成功"
                        body<TokenResponse>()
                    }
                    code(HttpStatusCode.Unauthorized) { description = "账号或密码错误" }
                }
            }) {
                val request = call.receive<LoginRequest>()
                val result = service.login(request.username, request.password, call.requestContext().requestId)
                if (result == null) {
                    call.respond(HttpStatusCode.Unauthorized, ApiErrorResponse("INVALID_CREDENTIALS", "账号或密码错误", call.requestContext().requestId))
                } else {
                    call.respond(result)
                }
            }
            documentedPost("/refresh", {
                specId = OPENAPI_SPEC_ID
                summary = "refresh"
                description = "用刷新令牌换取新的访问令牌"
                tags = setOf("Auth")
                protected = false
                request { body<RefreshRequest>() }
                response {
                    code(HttpStatusCode.OK) { description = "刷新成功" }
                    code(HttpStatusCode.Unauthorized) { description = "刷新令牌无效或已过期" }
                }
            }) {
                val request = call.receive<RefreshRequest>()
                val result = service.refresh(request.refreshToken, call.requestContext().requestId)
                if (result == null) {
                    call.respond(HttpStatusCode.Unauthorized, ApiErrorResponse("INVALID_REFRESH_TOKEN", "登录状态已失效，请重新登录", call.requestContext().requestId))
                } else {
                    call.respond(result)
                }
            }
            authenticate("access-token") {
                documentedPost("/logout", {
                    specId = OPENAPI_SPEC_ID
                    summary = "logout"
                    description = "注销当前刷新令牌"
                    tags = setOf("Auth")
                    request { body<RefreshRequest>() }
                    response { code(HttpStatusCode.NoContent) { description = "已退出" } }
                }) {
                    service.logout(call.receive<RefreshRequest>().refreshToken, call.requestContext().requestId)
                    call.respond(HttpStatusCode.NoContent)
                }
                documentedGet("/session", {
                    specId = OPENAPI_SPEC_ID
                    summary = "session"
                    description = "读取当前登录用户信息"
                    tags = setOf("Auth")
                    response { code(HttpStatusCode.OK) { body<UserResponse>() } }
                }) {
                    val user = service.currentUser(call.principal<JWTPrincipal>()!!)
                    call.respond(user.toResponse())
                }
                route("/profile") {
                    documentedGet({
                        specId = OPENAPI_SPEC_ID
                        summary = "读取个人资料"
                        description = "返回个人资料与运行时策略、目录状态、微信同步健康信息"
                        tags = setOf("Auth")
                        response { code(HttpStatusCode.OK) { body<ProfileResponse>() } }
                    }) {
                        val user = service.currentUser(call.principal<JWTPrincipal>()!!)
                        call.respond(service.profile(user))
                    }
                    documentedPost({
                        specId = OPENAPI_SPEC_ID
                        summary = "更新个人资料"
                        description = "修改用户名、密码等个人资料"
                        tags = setOf("Auth")
                        request { body<ProfileUpdateRequest>() }
                        response { code(HttpStatusCode.NoContent) { description = "更新成功" } }
                    }) {
                        val actor = service.currentUser(call.principal<JWTPrincipal>()!!)
                        service.updateProfile(actor.id, call.receive<ProfileUpdateRequest>())
                        call.respond(HttpStatusCode.NoContent)
                    }
                    documentedPost("/avatar", {
                        specId = OPENAPI_SPEC_ID
                        summary = "上传头像"
                        description = "multipart/form-data 上传头像文件（字段名 avatar，最大 10MiB）"
                        tags = setOf("Auth")
                        request {
                            multipartBody {
                                part("avatar", io.github.smiley4.ktorswaggerui.data.type<ByteArray>()) {
                                    mediaTypes(io.ktor.http.ContentType.Image.Any)
                                }
                            }
                        }
                        response { code(HttpStatusCode.OK) { body<ProfileResponse>() } }
                    }) {
                        val actor = service.currentUser(call.principal<JWTPrincipal>()!!)
                        val avatar = call.receiveAvatarUpload()
                        call.respond(service.updateAvatar(actor.id, avatar).toProfileResponse())
                    }
                    documentedGet("/avatar", {
                        specId = OPENAPI_SPEC_ID
                        summary = "读取头像"
                        description = "返回当前用户头像二进制内容，未上传返回 404"
                        tags = setOf("Auth")
                        response {
                            code(HttpStatusCode.OK) { description = "头像图片内容" }
                            code(HttpStatusCode.NotFound) { description = "未上传头像" }
                        }
                    }) {
                        val avatar = service.currentUser(call.principal<JWTPrincipal>()!!).avatar
                        if (avatar == null) {
                            call.respond(HttpStatusCode.NotFound)
                        } else {
                            call.response.headers.append(HttpHeaders.ContentType, avatar.contentType)
                            call.respondBytes(avatar.content)
                        }
                    }
                    documentedPost("/avatar/delete", {
                        specId = OPENAPI_SPEC_ID
                        summary = "删除头像"
                        description = "删除当前用户头像并返回最新资料"
                        tags = setOf("Auth")
                        response { code(HttpStatusCode.OK) { body<ProfileResponse>() } }
                    }) {
                        val actor = service.currentUser(call.principal<JWTPrincipal>()!!)
                        call.respond(service.deleteAvatar(actor.id).toProfileResponse())
                    }
                }
            }
        }
        authenticate("access-token") {
            documentedGet("/admin/session", {
                specId = OPENAPI_SPEC_ID
                summary = "admin session"
                description = "管理员会话校验：返回当前管理员用户信息"
                tags = setOf("Auth")
                response { code(HttpStatusCode.OK) { body<UserResponse>() } }
            }) {
                val actorId = call.requireAdministrator() ?: return@documentedGet
                val user = service.currentUser(call.principal<JWTPrincipal>()!!)
                call.respond(user.toResponse())
            }
        }
    }
}

private fun Application.authenticationSettings(): AuthenticationSettings {
    val secret = environment.config.propertyOrNull("auth.jwtSecret")?.getString()
        ?: error("未配置JWT签名密钥")
    val initialPassword = environment.config.propertyOrNull("auth.initialAdminPassword")?.getString()
        ?: error("未配置初始管理员密码")
    require(secret.length >= 32) { "JWT签名密钥长度不足" }
    require(initialPassword.length >= 6) { "初始管理员密码长度不足" }
    val accessMinutes = environment.config.property("auth.accessTokenMinutes").getString().toLong()
    val refreshDays = environment.config.property("auth.refreshTokenDays").getString().toLong()
    val webCookieSecure = environment.config.propertyOrNull("auth.webCookieSecure")?.getString()?.toBooleanStrictOrNull() ?: true
    val initialUsername = environment.config.propertyOrNull("auth.initialAdminUsername")?.getString()
    return AuthenticationSettings(secret, initialPassword, Duration.ofMinutes(accessMinutes), Duration.ofDays(refreshDays), webCookieSecure, initialUsername)
}

private const val WEB_REFRESH_COOKIE = "plateview_web_refresh"

private fun ApplicationCall.webRefreshToken(): String? = request.headers[HttpHeaders.Cookie]
    ?.split(';')
    ?.map { it.trim() }
    ?.firstOrNull { it.startsWith("$WEB_REFRESH_COOKIE=") }
    ?.substringAfter('=')
    ?.takeIf(String::isNotBlank)

private fun ApplicationCall.setWebRefreshCookie(token: String, lifetime: Duration, secure: Boolean) {
    val secureAttribute = if (secure) "; Secure" else ""
    response.headers.append(
        HttpHeaders.SetCookie,
        "$WEB_REFRESH_COOKIE=$token; Max-Age=${lifetime.seconds}; Path=/; HttpOnly$secureAttribute; SameSite=Lax",
    )
}

private fun ApplicationCall.clearWebRefreshCookie(secure: Boolean) {
    val secureAttribute = if (secure) "; Secure" else ""
    response.headers.append(HttpHeaders.SetCookie, "$WEB_REFRESH_COOKIE=; Max-Age=0; Path=/; HttpOnly$secureAttribute; SameSite=Lax")
}

internal suspend fun ApplicationCall.requireAdministrator(): Long? {
    val principal = principal<JWTPrincipal>() ?: return null
    val actorId = principal.payload.getClaim("userId").asLong()
    val source = application.attributes.getOrNull(DataSourceKey)
    if (source != null && AuthorizationService(source).hasPermission(actorId, PermissionCode.ADMIN_DASHBOARD_READ)) return actorId
    application.attributes.getOrNull(AuditLogWriterKey)?.write(
        AuditEvent(actorId, "ADMIN_ACCESS", "SESSION", null, "DENIED", requestContext().requestId, JsonObject(emptyMap())),
    )
    respond(HttpStatusCode.Forbidden, ApiErrorResponse("ADMIN_REQUIRED", "需要管理员权限", requestContext().requestId))
    return null
}

/**
 * 统一的路由级权限校验。
 *
 * 通过当前 JWT 的 userId 计算权限；缺少登录态、非启用账号、未授予权限一律拒绝。
 * 拒绝时写入审计记录并返回 403，返回 null 表示调用方应立即返回。
 */
internal suspend fun ApplicationCall.requirePermission(code: PermissionCode): Long? {
    val principal = principal<JWTPrincipal>() ?: run {
        respond(HttpStatusCode.Unauthorized, ApiErrorResponse("UNAUTHENTICATED", "请先登录", requestContext().requestId))
        return null
    }
    val actorId = principal.payload.getClaim("userId").asLong()
    val source = application.attributes.getOrNull(DataSourceKey)
    if (source != null && AuthorizationService(source).hasPermission(actorId, code)) return actorId
    application.attributes.getOrNull(AuditLogWriterKey)?.write(
        AuditEvent(actorId, "PERMISSION_DENIED", "PERMISSION", null, "DENIED", requestContext().requestId, JsonObject(emptyMap())),
    )
    respond(HttpStatusCode.Forbidden, ApiErrorResponse("PERMISSION_DENIED", "没有权限：${code.value}", requestContext().requestId))
    return null
}

/**
 * 兼容旧路由的前缀辅助：从 [prefix] 起匹配的路由统一使用同一权限点。
 * 供导入等尚未逐一改为 documented route 的管理接口使用。
 */
internal suspend fun ApplicationCall.requirePermissionOrNull(code: PermissionCode): Long? = requirePermission(code)

private data class AuthenticationSettings(
    val secret: String,
    val initialAdminPassword: String,
    val accessLifetime: Duration,
    val refreshLifetime: Duration,
    val webCookieSecure: Boolean,
    val initialAdminUsername: String?,
) {
    val algorithm: Algorithm = Algorithm.HMAC256(secret)
    val verifier = JWT.require(algorithm).withIssuer(ISSUER).withAudience(AUDIENCE).build()
}

private class AuthService(
    private val dataSource: DataSource,
    private val settings: AuthenticationSettings,
    private val policyService: ClientPolicyService,
    private val catalogStateService: CatalogStateService,
    private val wechatSyncHealthService: WechatSyncHealthService,
) {
    fun ensureInitialAdministrator() {
        JooqConfiguration.transaction(dataSource) { connection ->
            AdminPrincipalMutationGuard.acquire(connection)
            val dsl = JooqConfiguration.dsl(connection)
            if (dsl.selectOne().from(USERS).limit(1).fetchAny() != null) return@transaction
            val username = settings.initialAdminUsername?.trim()?.takeIf(String::isNotEmpty) ?: return@transaction
            val id = dsl.insertInto(USERS)
                .columns(DSL.field("username"), DSL.field("password_hash"), DSL.field("role"))
                .values(username, BCrypt.hashpw(settings.initialAdminPassword, BCrypt.gensalt()), "ADMIN")
                .returningResult(DSL.field("id", Long::class.java)).fetchOne()!!.value1()
            dsl.insertInto(DSL.table("user_roles"))
                .set(DSL.field("user_id", Long::class.java), id)
                .set(DSL.field("role_code", String::class.java), "SUPER_ADMIN")
                .execute()
            val role = DSL.field("role_code", String::class.java)
            val permission = DSL.field("permission_code", String::class.java)
            dsl.insertInto(DSL.table("role_permissions"), role, permission)
                .select(dsl.select(DSL.inline("SUPER_ADMIN"), DSL.field("code", String::class.java))
                    .from(DSL.table("permissions")))
                .onConflictDoNothing().execute()
        }
    }

    fun login(username: String, password: String, requestId: String?): TokenResponse? {
        val user = findUserByUsername(username.trim()) ?: return null
        if (!BCrypt.checkpw(password, user.passwordHash)) return null
        return issueTokens(user, requestId)
    }

    fun refresh(refreshToken: String, requestId: String?): TokenResponse? {
        val user = findUserByRefreshHash(hash(refreshToken)) ?: return null
        revoke(refreshToken)
        return issueTokens(user, requestId)
    }

    fun logout(refreshToken: String, requestId: String?) {
        val user = findUserByRefreshHash(hash(refreshToken))
        revoke(refreshToken)
        if (user != null) audit(user.id, "LOGOUT", "SUCCESS", requestId)
    }

    fun findActiveUserById(userId: Long): UserAccount? = dataSource.connection.use { connection ->
        findActiveUser(connection, DSL.field("id", Long::class.java).eq(userId))
    }

    fun currentUser(principal: JWTPrincipal): UserAccount = findActiveUserById(principal.payload.getClaim("userId").asLong())
        ?: error("当前账号不可用")

    fun profile(user: UserAccount): ProfileResponse {
        val policy = policyService.runtimePolicy(user.id)
        return user.toProfileResponse(
            runtimePolicy = policy,
            catalogState = catalogStateService.state(user.id),
            wechatSyncHealth = wechatSyncHealthService.health(user.canReadWechat(policy)),
        )
    }

    private fun issueTokens(user: UserAccount, requestId: String?): TokenResponse {
        val refreshToken = randomToken()
        val expiresAt = Instant.now().plus(settings.refreshLifetime)
        dataSource.connection.use { connection ->
            JooqConfiguration.dsl(connection)
                .insertInto(REFRESH_SESSIONS)
                .columns(
                    DSL.field("user_id"), DSL.field("token_hash"),
                    DSL.field("expires_at"), DSL.field("auth_version"),
                )
                .values(user.id, hash(refreshToken), Timestamp.from(expiresAt), user.authVersion)
                .execute()
        }
        audit(user.id, "LOGIN", "SUCCESS", requestId)
        val accessExpiresAt = Instant.now().plus(settings.accessLifetime)
        val accessToken = JWT.create()
            .withIssuer(ISSUER)
            .withAudience(AUDIENCE)
            .withClaim("userId", user.id)
            .withClaim("role", user.role)
            .withClaim("authVersion", user.authVersion)
            .withExpiresAt(Date.from(accessExpiresAt))
            .sign(settings.algorithm)
        val policy = policyService.runtimePolicy(user.id)
        return TokenResponse(
            accessToken,
            refreshToken,
            accessExpiresAt.toString(),
            user.toResponse(),
            policy,
            catalogStateService.state(user.id),
            wechatSyncHealthService.health(user.canReadWechat(policy)),
        )
    }

    private fun revoke(refreshToken: String) {
        dataSource.connection.use { connection ->
            JooqConfiguration.dsl(connection)
                .update(REFRESH_SESSIONS)
                .set(DSL.field("revoked_at"), DSL.currentTimestamp())
                .where(DSL.field("token_hash").eq(hash(refreshToken)).and(DSL.field("revoked_at").isNull))
                .execute()
        }
    }

    fun updateProfile(userId: Long, request: ProfileUpdateRequest) {
        val username = request.username?.trim()?.takeIf(String::isNotEmpty)
        val password = request.password?.takeIf(String::isNotBlank)
        require(username != null || password != null) { "请至少修改一项账号资料" }
        if (username != null) require(username.length <= 64) { "用户名不能超过64个字符" }
        if (password != null) {
            require(password.length >= 6) { "密码至少需要6个字符" }
            val currentPassword = request.currentPassword?.takeIf(String::isNotBlank)
                ?: throw IllegalArgumentException("修改密码需要输入当前密码")
            val user = checkNotNull(findActiveUserById(userId))
            require(BCrypt.checkpw(currentPassword, user.passwordHash)) { "当前密码不正确" }
        }
        JooqConfiguration.transaction(dataSource) { connection ->
            if (username != null) {
                val duplicate = JooqConfiguration.dsl(connection).selectOne()
                    .from(USERS)
                    .where(DSL.field("username").eq(username).and(DSL.field("id").ne(userId)))
                    .fetchOne()
                if (duplicate != null) throw ProfileConflictException("用户名已被使用")
            }
            JooqConfiguration.dsl(connection)
                .update(USERS)
                .set(
                    DSL.field("username", String::class.java),
                    DSL.coalesce(DSL.inline(username), DSL.field("username", String::class.java)),
                )
                .set(
                    DSL.field("password_hash", String::class.java),
                    DSL.coalesce(
                        DSL.inline(password?.let { BCrypt.hashpw(it, BCrypt.gensalt()) }),
                        DSL.field("password_hash", String::class.java),
                    ),
                )
                .set(DSL.field("auth_version", Long::class.java), DSL.field("auth_version", Long::class.java).plus(1))
                .where(DSL.field("id", Long::class.java).eq(userId))
                .execute()
            JooqConfiguration.dsl(connection)
                .update(REFRESH_SESSIONS)
                .set(DSL.field("revoked_at"), DSL.currentTimestamp())
                .where(DSL.field("user_id").eq(userId).and(DSL.field("revoked_at").isNull))
                .execute()
        }
    }

    fun updateAvatar(userId: Long, avatar: AvatarUpload): UserAccount {
        dataSource.connection.use { connection ->
            JooqConfiguration.dsl(connection)
                .update(USERS)
                .set(DSL.field("avatar_content", ByteArray::class.java), avatar.content)
                .set(DSL.field("avatar_content_type", String::class.java), avatar.contentType)
                .set(DSL.field("avatar_version", Long::class.java), DSL.field("avatar_version", Long::class.java).plus(1))
                .where(DSL.field("id", Long::class.java).eq(userId))
                .execute()
        }
        return checkNotNull(findActiveUserById(userId))
    }

    fun deleteAvatar(userId: Long): UserAccount {
        dataSource.connection.use { connection ->
            JooqConfiguration.dsl(connection)
                .update(USERS)
                .setNull(DSL.field("avatar_content", ByteArray::class.java))
                .setNull(DSL.field("avatar_content_type", String::class.java))
                .set(DSL.field("avatar_version", Long::class.java), DSL.field("avatar_version", Long::class.java).plus(1))
                .where(DSL.field("id", Long::class.java).eq(userId))
                .execute()
        }
        return checkNotNull(findActiveUserById(userId))
    }

    private fun findUserByUsername(username: String): UserAccount? = dataSource.connection.use { connection ->
        findActiveUser(connection, DSL.field("username", String::class.java).eq(username))
    }

    private fun findUserByRefreshHash(tokenHash: String): UserAccount? = dataSource.connection.use { connection ->
        val session = DSL.table("refresh_sessions").`as`("s")
        val userTable = USERS.`as`("u")
        val result = JooqConfiguration.dsl(connection).select(
            DSL.field("u.id", Long::class.java).`as`("id"),
            DSL.field("u.username", String::class.java).`as`("username"),
            DSL.field("u.password_hash", String::class.java).`as`("password_hash"),
            DSL.field("u.role", String::class.java).`as`("role"),
            DSL.field("u.auth_version", Long::class.java).`as`("auth_version"),
            DSL.field("u.avatar_version", Long::class.java).`as`("avatar_version"),
            DSL.field("u.avatar_content", ByteArray::class.java).`as`("avatar_content"),
            DSL.field("u.avatar_content_type", String::class.java).`as`("avatar_content_type"),
            DSL.field("u.update_policy", String::class.java).`as`("update_policy"),
            DSL.field("u.douyin_dock_enabled", Boolean::class.java).`as`("douyin_dock_enabled"),
        )
            .from(session)
            .join(userTable).on(DSL.field("u.id", Long::class.java).eq(DSL.field("s.user_id", Long::class.java)))
            .where(DSL.field("s.token_hash", String::class.java).eq(tokenHash))
            .and(DSL.field("s.revoked_at").isNull)
            .and(DSL.field("s.expires_at").gt(DSL.currentTimestamp()))
            .and(DSL.field("u.status", String::class.java).eq("ACTIVE"))
            .and(DSL.field("s.auth_version", Long::class.java).eq(DSL.field("u.auth_version", Long::class.java)))
            .limit(1)
            .fetchOne() ?: return@use null
        result.toUserAccount(connection)
    }

    private fun findActiveUser(connection: java.sql.Connection, condition: org.jooq.Condition): UserAccount? {
        val result = JooqConfiguration.dsl(connection).select(
            DSL.field("id", Long::class.java).`as`("id"),
            DSL.field("username", String::class.java).`as`("username"),
            DSL.field("password_hash", String::class.java).`as`("password_hash"),
            DSL.field("role", String::class.java).`as`("role"),
            DSL.field("auth_version", Long::class.java).`as`("auth_version"),
            DSL.field("avatar_version", Long::class.java).`as`("avatar_version"),
            DSL.field("avatar_content", ByteArray::class.java).`as`("avatar_content"),
            DSL.field("avatar_content_type", String::class.java).`as`("avatar_content_type"),
            DSL.field("update_policy", String::class.java).`as`("update_policy"),
            DSL.field("douyin_dock_enabled", Boolean::class.java),
        )
            .from(USERS)
            .where(DSL.field("status", String::class.java).eq("ACTIVE").and(condition))
            .limit(1)
            .fetchOne() ?: return null
        return result.toUserAccount(connection)
    }

    private fun org.jooq.Record.toUserAccount(connection: java.sql.Connection): UserAccount {
        val userId = get("id", Long::class.java)!!
        val effective = AuthorizationRepository(dataSource).effectivePermissions(connection, userId)
        return UserAccount(
            id = userId,
            username = get("username", String::class.java)!!,
            passwordHash = get("password_hash", String::class.java)!!,
            role = JooqConfiguration.dsl(connection).select(DSL.field("role_code", String::class.java))
                .from(DSL.table("user_roles"))
                .where(DSL.field("user_id", Long::class.java).eq(userId))
                .fetchOne(0, String::class.java) ?: "USER",
            authVersion = get("auth_version", Long::class.java) ?: 0L,
            avatarVersion = get("avatar_version", Long::class.java) ?: 0L,
            avatar = get("avatar_content", ByteArray::class.java)?.let { AvatarContent(it, get("avatar_content_type", String::class.java)!!) },
            scheduleEnabled = PermissionCode.SCHEDULE_READ in effective,
            updatePolicy = get("update_policy", String::class.java),
            wechatWorkOrderAccessEnabled = PermissionCode.WORKORDER_READ in effective,
            douyinDockEnabled = get("douyin_dock_enabled", Boolean::class.java) ?: false,
        )
    }
    private fun audit(userId: Long, action: String, status: String, requestId: String?) {
        dataSource.connection.use { connection ->
            JooqConfiguration.dsl(connection)
                .insertInto(AUDIT_LOGS)
                .columns(
                    DSL.field("actor_id"), DSL.field("action_type"),
                    DSL.field("target_type"), DSL.field("result_status"), DSL.field("request_id"),
                )
                .values(userId, action, "AUTH", status, requestId)
                .execute()
        }
    }
}

@Serializable private data class LoginRequest(val username: String, val password: String)
@Serializable private data class RefreshRequest(val refreshToken: String)
@Serializable private data class ProfileUpdateRequest(
    val username: String? = null,
    val password: String? = null,
    val currentPassword: String? = null,
)
@Serializable private data class TokenResponse(
    val accessToken: String,
    val refreshToken: String,
    val accessTokenExpiresAt: String,
    val user: UserResponse,
    val runtimePolicy: ClientRuntimePolicyResponse,
    val catalogState: CatalogStateResponse,
    val wechatSyncHealth: WechatSyncHealthResponse?,
)
@Serializable private data class UserResponse(val id: Long, val username: String, val role: String, val avatarVersion: Long, val scheduleEnabled: Boolean, val updatePolicy: String, val wechatWorkOrderAccessEnabled: Boolean, val douyinDockEnabled: Boolean)
@Serializable private data class ProfileResponse(val id: Long, val username: String, val role: String, val avatarVersion: Long, val hasAvatar: Boolean, val scheduleEnabled: Boolean, val updatePolicy: String, val wechatWorkOrderAccessEnabled: Boolean, val runtimePolicy: ClientRuntimePolicyResponse? = null, val catalogState: CatalogStateResponse? = null, val wechatSyncHealth: WechatSyncHealthResponse? = null)
private data class UserAccount(
    val id: Long,
    val username: String,
    val passwordHash: String,
    val role: String,
    val authVersion: Long,
    val avatarVersion: Long,
    val avatar: AvatarContent?,
    val scheduleEnabled: Boolean,
    val updatePolicy: String,
    val wechatWorkOrderAccessEnabled: Boolean,
    val douyinDockEnabled: Boolean,
)

@Serializable
private data class WebTokenResponse(val accessToken: String, val accessTokenExpiresAt: String, val user: UserResponse)

private fun TokenResponse.toWebResponse() = WebTokenResponse(accessToken, accessTokenExpiresAt, user)
private data class AvatarContent(val content: ByteArray, val contentType: String)
internal data class AvatarUpload(val content: ByteArray, val contentType: String)
internal class ProfileConflictException(message: String) : RuntimeException(message)

private fun UserAccount.toResponse() = UserResponse(id, username, role, avatarVersion, scheduleEnabled, updatePolicy, wechatWorkOrderAccessEnabled, douyinDockEnabled)
private fun UserAccount.toProfileResponse(runtimePolicy: ClientRuntimePolicyResponse? = null, catalogState: CatalogStateResponse? = null, wechatSyncHealth: WechatSyncHealthResponse? = null) = ProfileResponse(id, username, role, avatarVersion, avatar != null, scheduleEnabled, updatePolicy, wechatWorkOrderAccessEnabled, runtimePolicy, catalogState, wechatSyncHealth)

private fun UserAccount.canReadWechat(policy: ClientRuntimePolicyResponse): Boolean =
    wechatWorkOrderAccessEnabled && (policy.workOrderResultLimit > 0 || policy.wechatMessageResultLimit > 0)

internal suspend fun ApplicationCall.receiveAvatarUpload(): AvatarUpload {
    val declaredSize = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    require(declaredSize == null || declaredSize <= MAXIMUM_AVATAR_SIZE_BYTES) { "头像文件不能超过10MiB" }
    val multipart = receiveMultipart()
    var upload: AvatarUpload? = null
    while (true) {
        val part = multipart.readPart() ?: break
        try {
            if (part is PartData.FileItem && part.name == "avatar") {
                require(upload == null) { "一次只能上传一个头像文件" }
                val bytes = part.provider().readRemaining(MAXIMUM_AVATAR_SIZE_BYTES.toLong() + 1).readBytes()
                require(bytes.size <= MAXIMUM_AVATAR_SIZE_BYTES) { "头像文件不能超过10MiB" }
                val contentType = bytes.detectAvatarContentType()
                    ?: throw IllegalArgumentException("仅支持JPEG、PNG、WebP、GIF或BMP格式的头像")
                upload = AvatarUpload(bytes, contentType)
            }
        } finally {
            part.dispose()
        }
    }
    return requireNotNull(upload) { "缺少头像文件" }
}

private fun ByteArray.detectAvatarContentType(): String? = when {
    size >= 3 && this[0] == 0xFF.toByte() && this[1] == 0xD8.toByte() && this[2] == 0xFF.toByte() -> "image/jpeg"
    size >= 8 && copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) -> "image/png"
    size >= 6 && (copyOfRange(0, 6).decodeToString() == "GIF87a" || copyOfRange(0, 6).decodeToString() == "GIF89a") -> "image/gif"
    size >= 2 && this[0] == 0x42.toByte() && this[1] == 0x4D.toByte() -> "image/bmp"
    size >= 12 && copyOfRange(0, 4).decodeToString() == "RIFF" && copyOfRange(8, 12).decodeToString() == "WEBP" -> "image/webp"
    else -> null
}

private const val MAXIMUM_AVATAR_SIZE_BYTES = 10 * 1024 * 1024
private const val ISSUER = "plateview"
private const val AUDIENCE = "plateview-mobile"
private fun randomToken(): String = ByteArray(48).also(SecureRandom()::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
private fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
