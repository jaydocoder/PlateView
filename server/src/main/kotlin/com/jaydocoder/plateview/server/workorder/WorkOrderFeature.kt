package com.jaydocoder.plateview.server.workorder

import com.jaydocoder.plateview.server.infrastructure.web.OPENAPI_SPEC_ID
import io.github.smiley4.ktorswaggerui.dsl.routing.put as documentedPut
import io.github.smiley4.ktorswaggerui.dsl.routing.post as documentedPost
import io.github.smiley4.ktorswaggerui.dsl.routing.get as documentedGet
import io.github.smiley4.ktorswaggerui.dsl.routing.delete as documentedDelete
import com.jaydocoder.plateview.server.auth.AuthorizationService
import com.jaydocoder.plateview.server.auth.PermissionCode
import com.jaydocoder.plateview.server.client.ClientPolicyService
import com.jaydocoder.plateview.server.infrastructure.database.DataSourceKey
import com.jaydocoder.plateview.server.infrastructure.web.mdcContextElement
import com.jaydocoder.plateview.server.infrastructure.web.requestContext
import com.jaydocoder.plateview.server.infrastructure.database.AuditEvent
import com.jaydocoder.plateview.server.infrastructure.database.AuditLogWriterKey
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.core.readBytes
import io.ktor.utils.io.readRemaining
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun Application.configureWorkOrderFeature() {
    val dataSource = attributes.getOrNull(DataSourceKey) ?: return
    val service = WorkOrderService(dataSource)
    val rebuildService = WechatRebuildService(dataSource)
    val policyService = ClientPolicyService(dataSource)
    val collectorToken = System.getenv("WECHAT_COLLECTOR_TOKEN").orEmpty()
    val imageStorage = WorkOrderImageStorage(File(System.getenv("WORK_ORDER_IMAGE_DIR") ?: "./data/work-order-images"))

    routing {
        route("/internal/wechat") {
            documentedGet("/rebuild-status", {
                specId = OPENAPI_SPEC_ID
                summary = "rebuild-status"
                description = "采集器查询当前重建代次与状态（需 X-PlateView-Collector-Token）"
                tags = setOf("WorkOrder")
                response { code(HttpStatusCode.OK) { body<WechatCollectorRebuildStatus>() } }
            }) {
                call.requireCollector(collectorToken)
                call.respond(rebuildService.collectorStatus())
            }
            documentedPost("/messages/batch", {
                specId = OPENAPI_SPEC_ID
                summary = "messages batch"
                description = "采集器批量上报微信消息（1-200 条）"
                tags = setOf("WorkOrder")
                request { body<WorkOrderMessageBatchRequest>() }
                response { code(HttpStatusCode.OK) { body<WorkOrderIngestResponse>() } }
            }) {
                call.requireCollector(collectorToken)
                rebuildService.assertUploadAllowed()
                val request = call.receive<WorkOrderMessageBatchRequest>()
                require(request.messages.size in 1..200) { "每批微信消息数量应为1至200条" }
                call.respond(service.ingest(request.toModel()).toResponse())
            }
            documentedPost("/sync/reconcile", {
                specId = OPENAPI_SPEC_ID
                summary = "sync reconcile"
                description = "采集器对账：比对服务端消息与本地消息摘要"
                tags = setOf("WorkOrder")
                request { body<WechatReconcileRequest>() }
                response { code(HttpStatusCode.OK) { body<WechatReconcileResponse>() } }
            }) {
                call.requireCollector(collectorToken)
                rebuildService.assertUploadAllowed()
                val request = call.receive<WechatReconcileRequest>()
                call.respond(service.reconcile(request.toModel()).toResponse())
            }
            documentedPost("/heartbeat", {
                specId = OPENAPI_SPEC_ID
                summary = "heartbeat"
                description = "采集器心跳与状态上报"
                tags = setOf("WorkOrder")
                request { body<WorkOrderHeartbeatRequest>() }
                response { code(HttpStatusCode.NoContent) { description = "已记录" } }
            }) {
                call.requireCollector(collectorToken)
                rebuildService.assertUploadAllowed()
                val request = call.receive<WorkOrderHeartbeatRequest>()
                require(request.status in COLLECTOR_STATUSES) { "微信采集状态无效" }
                service.updateHeartbeat(request.toModel())
                call.respond(HttpStatusCode.NoContent)
            }
            documentedPost("/images", {
                specId = OPENAPI_SPEC_ID
                summary = "images"
                description = "采集器上传微信图片附件（multipart/form-data）"
                tags = setOf("WorkOrder")
                request {
                    multipartBody {
                        part("file", io.github.smiley4.ktorswaggerui.data.type<ByteArray>()) {
                            mediaTypes(io.ktor.http.ContentType.Application.OctetStream)
                        }
                    }
                }
                response { code(HttpStatusCode.OK) { body<WorkOrderImageUploadResponse>() } }
            }) {
                call.requireCollector(collectorToken)
                rebuildService.assertUploadAllowed()
                call.storeImageUpload(imageStorage, service)
            }
            documentedPost("/attachments", {
                specId = OPENAPI_SPEC_ID
                summary = "attachments"
                description = "采集器上传微信附件（multipart/form-data，与 /images 等价）"
                tags = setOf("WorkOrder")
                request {
                    multipartBody {
                        part("file", io.github.smiley4.ktorswaggerui.data.type<ByteArray>()) {
                            mediaTypes(io.ktor.http.ContentType.Application.OctetStream)
                        }
                    }
                }
                response { code(HttpStatusCode.OK) { body<WorkOrderImageUploadResponse>() } }
            }) {
                call.requireCollector(collectorToken)
                rebuildService.assertUploadAllowed()
                call.storeImageUpload(imageStorage, service)
            }
        }

        authenticate("access-token") {
            route("/work-orders") {
                documentedGet("/home-search", {
                    specId = OPENAPI_SPEC_ID
                    summary = "首页综合搜索"
                    description = "同时搜索工单与微信消息，受客户端策略结果上限约束"
                    tags = setOf("WorkOrder")
                    request { queryParameter<String>("keyword") { description = "关键词" } }
                    response { code(HttpStatusCode.OK) { body<WorkOrderHomeSearchResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    val keyword = call.request.queryParameters["keyword"].orEmpty()
                    val limits = policyService.resultLimits(userId)
                    // 子协程要带上请求的 MDC 快照，否则 Dispatchers.IO 上的日志没有 requestId/traceId。
                    val mdc = call.mdcContextElement()
                    val (workOrderResult, messageResult, catalogVersion) = supervisorScope {
                        val catalogVersion = async(Dispatchers.IO + mdc) { service.catalogVersion() }
                        val workOrders = async(Dispatchers.IO + mdc) {
                            if (limits.workOrder == 0) Result.success(emptyList())
                            else runSearchSection { service.search(keyword, limits.workOrder + 1) }
                        }
                        val messages = async(Dispatchers.IO + mdc) {
                            if (limits.wechatMessage == 0) Result.success(WechatMessagePage(emptyList(), null))
                            else runSearchSection { service.searchMessages(keyword, 0, limits.wechatMessage) }
                        }
                        Triple(workOrders.await(), messages.await(), catalogVersion.await())
                    }
                    val workOrders = workOrderResult.getOrDefault(emptyList())
                    val messages = messageResult.getOrDefault(WechatMessagePage(emptyList(), null))
                    call.respond(
                        WorkOrderHomeSearchResponse(
                            workOrderCandidates = workOrders.take(limits.workOrder).map(WorkOrderRecord::toResponse),
                            wechatMessages = messages.records.map(WechatMessageRecord::toResponse),
                            workOrderHasMore = workOrders.size > limits.workOrder,
                            wechatMessageHasMore = messages.nextOffset != null,
                            catalogVersion = catalogVersion,
                            workOrderFailed = workOrderResult.isFailure,
                            wechatMessageFailed = messageResult.isFailure,
                        ),
                    )
                }
                documentedGet("/search", {
                    specId = OPENAPI_SPEC_ID
                    summary = "搜索工单"
                    description = "按关键词搜索工单记录（精确单号/车牌优先）"
                    tags = setOf("WorkOrder")
                    request { queryParameter<String>("keyword") { description = "关键词" } }
                    response { code(HttpStatusCode.OK) { body<WorkOrderSearchResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    val limit = policyService.resultLimits(userId).workOrder
                    if (limit == 0) throw WorkOrderPermissionException()
                    val keyword = call.request.queryParameters["keyword"].orEmpty()
                    call.respond(WorkOrderSearchResponse(service.catalogVersion(), service.search(keyword, limit).map(WorkOrderRecord::toResponse)))
                }
                documentedGet("/messages/search", {
                    specId = OPENAPI_SPEC_ID
                    summary = "搜索微信消息"
                    description = "按关键词搜索可见微信消息，支持分页"
                    tags = setOf("WorkOrder")
                    request {
                        queryParameter<String>("keyword") { description = "关键词" }
                        queryParameter<String>("offset") { description = "分页偏移" }
                        queryParameter<String>("limit") { description = "分页大小" }
                    }
                    response { code(HttpStatusCode.OK) { body<WechatMessagePageResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    val maximum = policyService.resultLimits(userId).wechatMessage
                    if (maximum == 0) throw WorkOrderPermissionException()
                    val keyword = call.request.queryParameters["keyword"].orEmpty()
                    val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
                    val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: maximum).coerceIn(1, maximum)
                    call.respond(service.searchMessages(keyword, offset, limit).toResponse())
                }
                documentedGet("/messages/{messageId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取微信消息详情"
                    tags = setOf("WorkOrder")
                    request { pathParameter<String>("messageId") { description = "消息标识" } }
                    response { code(HttpStatusCode.OK) { body<WechatMessageResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).wechatMessage == 0) throw WorkOrderPermissionException()
                    val messageId = call.parameters["messageId"]?.toLongOrNull() ?: throw IllegalArgumentException("微信消息标识无效")
                    call.respond(service.messageDetail(messageId).toResponse())
                }
                documentedGet("/messages/catalog/changes", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取微信消息目录变更"
                    tags = setOf("WorkOrder")
                    request {
                        queryParameter<String>("afterVersion") { description = "本地版本" }
                        queryParameter<String>("afterId") { description = "同版本内已同步标识" }
                        queryParameter<String>("targetRevision") { description = "目标目录版本" }
                        queryParameter<String>("limit") { description = "分页大小" }
                    }
                    response { code(HttpStatusCode.OK) { body<WechatMessageChangeResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).wechatMessage == 0) throw WorkOrderPermissionException()
                    val afterVersion = call.request.queryParameters["afterVersion"]?.toLongOrNull() ?: 0L
                    val afterId = call.request.queryParameters["afterId"]?.toLongOrNull() ?: 0L
                    val targetRevision = call.request.queryParameters["targetRevision"]?.toLongOrNull()
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
                    call.respond(service.messageChanges(afterVersion, afterId, targetRevision, limit).toResponse())
                }
                documentedGet("/messages/catalog/full", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取微信消息全量目录"
                    tags = setOf("WorkOrder")
                    request {
                        queryParameter<String>("afterId") { description = "分页游标" }
                        queryParameter<String>("targetRevision") { description = "目标目录版本" }
                        queryParameter<String>("limit") { description = "分页大小" }
                    }
                    response { code(HttpStatusCode.OK) { body<WechatMessageFullCatalogResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).wechatMessage == 0) throw WorkOrderPermissionException()
                    val afterId = call.request.queryParameters["afterId"]?.toLongOrNull() ?: 0L
                    val targetRevision = call.request.queryParameters["targetRevision"]?.toLongOrNull()
                        ?: throw IllegalArgumentException("缺少目标目录版本")
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
                    call.respond(service.fullMessageCatalog(afterId, targetRevision, limit).toResponse())
                }
                documentedGet("/messages/{messageId}/attachments/{attachmentId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取消息附件文件"
                    description = "返回消息附件二进制内容，支持 ETag 缓存协商"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("messageId") { description = "消息标识" }
                        pathParameter<String>("attachmentId") { description = "附件标识" }
                        queryParameter<String>("variant") { description = "附件规格：original/preview/thumbnail" }
                    }
                    response { code(HttpStatusCode.OK) { description = "附件二进制内容" } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).wechatMessage == 0) throw WorkOrderPermissionException()
                    val messageId = call.parameters["messageId"]?.toLongOrNull() ?: throw IllegalArgumentException("微信消息标识无效")
                    val attachmentId = call.parameters["attachmentId"]?.toLongOrNull() ?: throw IllegalArgumentException("微信附件标识无效")
                    val requestedVariant = call.request.queryParameters["variant"] ?: "preview"
                    val variant = service.messageAttachmentVariant(messageId, attachmentId, requestedVariant)
                    val file = imageStorage.resolve(variant.relativePath)
                    call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
                    call.response.headers.append(HttpHeaders.ContentType, variant.contentType)
                    call.respondFile(file)
                }
                documentedGet("/catalog/version", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取工单目录版本"
                    tags = setOf("WorkOrder")
                    response { code(HttpStatusCode.OK) { body<WorkOrderCatalogVersionResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).workOrder == 0) throw WorkOrderPermissionException()
                    call.respond(WorkOrderCatalogVersionResponse(service.catalogVersion()))
                }
                documentedGet("/catalog/changes", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取工单目录变更"
                    tags = setOf("WorkOrder")
                    request {
                        queryParameter<String>("afterVersion") { description = "本地版本" }
                        queryParameter<String>("afterId") { description = "同版本内已同步标识" }
                        queryParameter<String>("targetRevision") { description = "目标目录版本" }
                        queryParameter<String>("limit") { description = "分页大小" }
                    }
                    response { code(HttpStatusCode.OK) { body<WorkOrderChangeResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).workOrder == 0) throw WorkOrderPermissionException()
                    val afterVersion = call.request.queryParameters["afterVersion"]?.toLongOrNull() ?: 0L
                    val afterId = call.request.queryParameters["afterId"]?.toLongOrNull() ?: 0L
                    val targetRevision = call.request.queryParameters["targetRevision"]?.toLongOrNull()
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
                    call.respond(service.changes(afterVersion, afterId, targetRevision, limit).toResponse())
                }
                documentedGet("/catalog/full", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取工单全量目录"
                    tags = setOf("WorkOrder")
                    request {
                        queryParameter<String>("afterId") { description = "分页游标" }
                        queryParameter<String>("targetRevision") { description = "目标目录版本" }
                        queryParameter<String>("limit") { description = "分页大小" }
                    }
                    response { code(HttpStatusCode.OK) { body<WorkOrderFullCatalogResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).workOrder == 0) throw WorkOrderPermissionException()
                    val afterId = call.request.queryParameters["afterId"]?.toLongOrNull() ?: 0L
                    val targetRevision = call.request.queryParameters["targetRevision"]?.toLongOrNull()
                        ?: throw IllegalArgumentException("缺少目标目录版本")
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
                    call.respond(service.fullWorkOrderCatalog(afterId, targetRevision, limit).toResponse())
                }
                documentedGet("/attachments", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取附件目录"
                    description = "按游标分页返回附件目录"
                    tags = setOf("WorkOrder")
                    request {
                        queryParameter<String>("afterId") { description = "分页游标" }
                        queryParameter<String>("limit") { description = "分页大小，1-500" }
                    }
                    response { code(HttpStatusCode.OK) { body<WorkOrderAttachmentCatalogResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    val limits = policyService.resultLimits(userId)
                    if (limits.workOrder == 0 && limits.wechatMessage == 0) throw WorkOrderPermissionException()
                    val afterId = call.request.queryParameters["afterId"]?.toLongOrNull() ?: 0L
                    val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 500)
                    call.respond(service.attachmentCatalog(afterId, limit, limits.workOrder > 0, limits.wechatMessage > 0).toResponse())
                }
                documentedGet("/attachments/manifest", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取附件清单"
                    description = "返回附件清单及清单版本号"
                    tags = setOf("WorkOrder")
                    request {
                        queryParameter<String>("afterId") { description = "分页游标" }
                        queryParameter<String>("limit") { description = "分页大小，1-500" }
                    }
                    response { code(HttpStatusCode.OK) { body<WorkOrderAttachmentManifestResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    val limits = policyService.resultLimits(userId)
                    val afterId = call.request.queryParameters["afterId"]?.toLongOrNull() ?: 0L
                    val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 500)
                    val workOrderAllowed = limits.workOrder > 0
                    val messageAllowed = limits.wechatMessage > 0
                    val page = service.attachmentCatalog(afterId, limit, workOrderAllowed, messageAllowed)
                    call.respond(page.toManifestResponse(service.attachmentManifestRevision(workOrderAllowed, messageAllowed)))
                }
                documentedPost("/attachments/cache-status", {
                    specId = OPENAPI_SPEC_ID
                    summary = "上报附件缓存状态"
                    description = "客户端上报附件缓存完成情况"
                    tags = setOf("WorkOrder")
                    request { body<AttachmentCacheStatusRequest>() }
                    response { code(HttpStatusCode.NoContent) { description = "已记录" } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    val request = call.receive<AttachmentCacheStatusRequest>()
                    service.saveAttachmentCacheStatus(userId, request)
                    call.respond(HttpStatusCode.NoContent)
                }
                documentedGet("/attachments/{attachmentId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取附件文件"
                    description = "返回附件二进制内容，支持 ETag 缓存协商"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("attachmentId") { description = "附件标识" }
                        queryParameter<String>("variant") { description = "附件规格：original/preview/thumbnail" }
                    }
                    response {
                        code(HttpStatusCode.OK) { description = "附件二进制内容" }
                        code(HttpStatusCode.NotModified) { description = "缓存未变更" }
                    }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    val attachmentId = call.parameters["attachmentId"]?.toLongOrNull()
                        ?: throw IllegalArgumentException("微信附件标识无效")
                    val limits = policyService.resultLimits(userId)
                    val workOrderAttachment = service.attachmentBelongsToWorkOrder(attachmentId)
                    if ((workOrderAttachment && limits.workOrder == 0) || (!workOrderAttachment && limits.wechatMessage == 0)) {
                        throw WorkOrderPermissionException()
                    }
                    val requestedVariant = call.request.queryParameters["variant"] ?: "original"
                    val variant = service.attachmentVariant(attachmentId, requestedVariant)
                    val file = imageStorage.resolve(variant.relativePath)
                    val etag = variant.sha256?.let { "\"$it-$requestedVariant\"" }
                    if (etag != null && call.request.headers[HttpHeaders.IfNoneMatch] == etag) {
                        call.respond(HttpStatusCode.NotModified)
                        return@documentedGet
                    }
                    etag?.let { call.response.headers.append(HttpHeaders.ETag, it) }
                    call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
                    call.response.headers.append(HttpHeaders.ContentType, variant.contentType)
                    call.respondFile(file)
                }
                documentedGet("/{recordId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取工单详情"
                    tags = setOf("WorkOrder")
                    request { pathParameter<String>("recordId") { description = "工单标识" } }
                    response { code(HttpStatusCode.OK) { body<WorkOrderResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).workOrder == 0) throw WorkOrderPermissionException()
                    call.respond(service.detail(call.recordId()).toResponse())
                }
                documentedGet("/{recordId}/history", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取工单历史"
                    tags = setOf("WorkOrder")
                    request { pathParameter<String>("recordId") { description = "工单标识" } }
                    response { code(HttpStatusCode.OK) { body<WorkOrderHistoryResponse>() } }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).workOrder == 0) throw WorkOrderPermissionException()
                    call.respond(WorkOrderHistoryResponse(service.history(call.recordId()).map(WorkOrderRecord::toResponse)))
                }
                documentedGet("/{recordId}/images/{imageId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取工单图片"
                    description = "返回工单关联图片二进制内容，支持 ETag 缓存协商"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("recordId") { description = "工单标识" }
                        pathParameter<String>("imageId") { description = "图片标识" }
                        queryParameter<String>("variant") { description = "图片规格：original/preview/thumbnail" }
                    }
                    response {
                        code(HttpStatusCode.OK) { description = "图片二进制内容" }
                        code(HttpStatusCode.NotModified) { description = "缓存未变更" }
                    }
                }) {
                    val userId = call.requireWorkOrderAccess(service)
                    if (policyService.resultLimits(userId).workOrder == 0) throw WorkOrderPermissionException()
                    val recordId = call.recordId()
                    val imageId = call.parameters["imageId"]?.toLongOrNull() ?: throw IllegalArgumentException("图片标识无效")
                    val variant = service.imageVariant(recordId, imageId, call.request.queryParameters["variant"] ?: "preview")
                    val file = imageStorage.resolve(variant.relativePath)
                    val etag = variant.sha256?.let { "\"$it-${call.request.queryParameters["variant"] ?: "preview"}\"" }
                    if (etag != null && call.request.headers[HttpHeaders.IfNoneMatch] == etag) {
                        call.respond(HttpStatusCode.NotModified)
                        return@documentedGet
                    }
                    etag?.let { call.response.headers.append(HttpHeaders.ETag, it) }
                    call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
                    call.response.headers.append(HttpHeaders.ContentType, variant.contentType)
                    call.respondFile(file)
                }
            }

            route("/admin/wechat-sync") {
                documentedGet("/backups", {
                    specId = OPENAPI_SPEC_ID
                    summary = "查询微信数据备份列表"
                    tags = setOf("WorkOrder")
                    response { code(HttpStatusCode.OK) { body<List<WechatBackupResponse>>() } }
                }) {
                    call.requirePrimaryAdministrator(dataSource)
                    call.respond(rebuildService.listBackups())
                }
                documentedPost("/backups/{backupId}/restore", {
                    specId = OPENAPI_SPEC_ID
                    summary = "从备份恢复微信数据"
                    description = "按备份标识发起恢复操作"
                    tags = setOf("WorkOrder")
                    request { pathParameter<String>("backupId") { description = "备份标识" } }
                    response { code(HttpStatusCode.OK) { body<WechatBackupRestoreResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val backupId = call.parameters["backupId"] ?: throw IllegalArgumentException("备份标识无效")
                    val result = rebuildService.requestBackupRestore(actorId, backupId)
                    call.auditWorkOrderAdmin(actorId, "WECHAT_BACKUP_RESTORE", "WECHAT_BACKUP", backupId.hashCode().toLong())
                    call.respond(result)
                }
                documentedPost("/rebuild/preview", {
                    specId = OPENAPI_SPEC_ID
                    summary = "生成重建预览"
                    description = "创建重建批次并返回预览报告"
                    tags = setOf("WorkOrder")
                    response { code(HttpStatusCode.OK) { body<WechatRebuildRunResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val expiresAt = Instant.now().plusSeconds(30 * 60)
                    val result = rebuildService.preview(actorId, expiresAt)
                    call.auditWorkOrderAdmin(actorId, "WECHAT_REBUILD_PREVIEW", "WECHAT_REBUILD", result.runId.hashCode().toLong())
                    call.respond(result)
                }
                documentedPost("/rebuild/{runId}/lock", {
                    specId = OPENAPI_SPEC_ID
                    summary = "锁定重建批次"
                    description = "需 confirmation 确认参数"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("runId") { description = "重建批次编号（UUID）" }
                        queryParameter<String>("confirmation") { description = "确认口令" }
                    }
                    response { code(HttpStatusCode.OK) { body<WechatRebuildRunResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val runId = call.parameters["runId"]?.let(UUID::fromString)
                        ?: throw IllegalArgumentException("重建批次编号无效")
                    val confirmation = call.request.queryParameters["confirmation"].orEmpty()
                    val result = rebuildService.lock(actorId, runId, confirmation)
                    call.auditWorkOrderAdmin(actorId, "WECHAT_REBUILD_LOCK", "WECHAT_REBUILD", runId.hashCode().toLong())
                    call.respond(result)
                }
                documentedPost("/rebuild/{runId}/backup-verify", {
                    specId = OPENAPI_SPEC_ID
                    summary = "校验重建备份"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("runId") { description = "重建批次编号（UUID）" }
                        queryParameter<String>("path") { description = "备份路径" }
                        queryParameter<String>("sha256") { description = "备份校验和" }
                    }
                    response { code(HttpStatusCode.OK) { body<WechatRebuildRunResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val runId = call.parameters["runId"]?.let(UUID::fromString)
                        ?: throw IllegalArgumentException("重建批次编号无效")
                    val path = call.request.queryParameters["path"]
                    val result = rebuildService.backupVerify(actorId, runId, path, call.request.queryParameters["sha256"])
                    call.auditWorkOrderAdmin(actorId, "WECHAT_REBUILD_BACKUP_VERIFY", "WECHAT_REBUILD", runId.hashCode().toLong())
                    call.respond(result)
                }
                documentedPost("/rebuild/{runId}/clean", {
                    specId = OPENAPI_SPEC_ID
                    summary = "清理微信数据"
                    description = "需 confirmation 确认参数；同时清理附件文件"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("runId") { description = "重建批次编号（UUID）" }
                        queryParameter<String>("confirmation") { description = "确认口令" }
                    }
                    response { code(HttpStatusCode.OK) { body<WechatRebuildRunResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val runId = call.parameters["runId"]?.let(UUID::fromString)
                        ?: throw IllegalArgumentException("重建批次编号无效")
                    val confirmation = call.request.queryParameters["confirmation"].orEmpty()
                    val result = rebuildService.clean(actorId, runId, confirmation)
                    val cleaned = if (result.status == "REBUILDING" || result.status == "FAILED") {
                        rebuildService.cleanupAttachmentFiles(actorId, runId)
                    } else {
                        result
                    }
                    call.auditWorkOrderAdmin(actorId, "WECHAT_REBUILD_CLEAN", "WECHAT_REBUILD", runId.hashCode().toLong())
                    call.respond(cleaned)
                }
                documentedPost("/rebuild/{runId}/cleanup-files", {
                    specId = OPENAPI_SPEC_ID
                    summary = "清理附件文件"
                    tags = setOf("WorkOrder")
                    request { pathParameter<String>("runId") { description = "重建批次编号（UUID）" } }
                    response { code(HttpStatusCode.OK) { body<WechatRebuildRunResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val runId = call.parameters["runId"]?.let(UUID::fromString) ?: throw IllegalArgumentException("重建批次编号无效")
                    call.respond(rebuildService.cleanupAttachmentFiles(actorId, runId))
                }
                documentedPost("/rebuild/{runId}/verify", {
                    specId = OPENAPI_SPEC_ID
                    summary = "校验重建结果"
                    tags = setOf("WorkOrder")
                    request { pathParameter<String>("runId") { description = "重建批次编号（UUID）" } }
                    response { code(HttpStatusCode.OK) { body<WechatRebuildRunResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val runId = call.parameters["runId"]?.let(UUID::fromString)
                        ?: throw IllegalArgumentException("重建批次编号无效")
                    val result = rebuildService.verify(actorId, runId)
                    call.auditWorkOrderAdmin(actorId, "WECHAT_REBUILD_VERIFY", "WECHAT_REBUILD", runId.hashCode().toLong())
                    call.respond(result)
                }
                documentedPost("/rebuild/{runId}/unlock", {
                    specId = OPENAPI_SPEC_ID
                    summary = "解锁重建批次"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("runId") { description = "重建批次编号（UUID）" }
                        queryParameter<String>("success") { description = "是否重建成功" }
                    }
                    response { code(HttpStatusCode.OK) { body<WechatRebuildRunResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val runId = call.parameters["runId"]?.let(UUID::fromString)
                        ?: throw IllegalArgumentException("重建批次编号无效")
                    val success = call.request.queryParameters["success"]?.toBooleanStrictOrNull() ?: false
                    val result = rebuildService.unlock(actorId, runId, success)
                    call.auditWorkOrderAdmin(actorId, "WECHAT_REBUILD_UNLOCK", "WECHAT_REBUILD", runId.hashCode().toLong())
                    call.respond(result)
                }
                documentedGet("/rebuild/current", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取当前重建批次"
                    tags = setOf("WorkOrder")
                    response {
                        code(HttpStatusCode.OK) { body<WechatRebuildRunResponse>() }
                        code(HttpStatusCode.NoContent) { description = "当前没有重建批次" }
                    }
                }) {
                    call.requirePrimaryAdministrator(dataSource)
                    val current = rebuildService.current()
                    if (current == null) call.respond(HttpStatusCode.NoContent) else call.respond(current)
                }
                documentedGet("/status", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取微信同步状态"
                    tags = setOf("WorkOrder")
                    response { code(HttpStatusCode.OK) { body<WechatSyncStatusResponse>() } }
                }) {
                    call.requirePrimaryAdministrator(dataSource)
                    call.respond(WechatSyncStatusResponse(service.syncStatus().map(WechatSourceStatus::toResponse)))
                }
                documentedGet("/cache-status", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取附件缓存状态汇总"
                    tags = setOf("WorkOrder")
                    request {
                        queryParameter<String>("page") { description = "页码（从 1 开始）" }
                        queryParameter<String>("pageSize") { description = "每页数量" }
                        queryParameter<String>("clientInstanceId") { description = "客户端实例编号" }
                    }
                    response { code(HttpStatusCode.OK) { body<AttachmentCacheStatusSummaryResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val page = call.request.queryParameters["page"]?.toIntOrNull() ?: 1
                    val pageSize = call.request.queryParameters["pageSize"]?.toIntOrNull() ?: 5
                    call.respond(
                        service.attachmentCacheStatusSummary(
                            currentUserId = actorId,
                            currentClientInstanceId = call.request.queryParameters["clientInstanceId"],
                            requestedPage = page,
                            pageSize = pageSize,
                        ).toResponse(),
                    )
                }
                documentedGet("/issues", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取同步问题与完整性"
                    tags = setOf("WorkOrder")
                    response { code(HttpStatusCode.OK) { body<WechatSyncIssuesResponse>() } }
                }) {
                    call.requirePrimaryAdministrator(dataSource)
                    val stats = service.syncAttachmentAssociationStats()
                    call.respond(
                        WechatSyncIssuesResponse(
                            items = service.syncIssues().map(WechatSyncIssue::toResponse),
                            totalAttachmentCount = stats.total,
                            completedAttachmentCount = stats.completed,
                            pendingAttachmentCount = stats.pending,
                            integrity = service.syncIntegrity().toResponse(),
                        ),
                    )
                }
                documentedGet("/records/search", {
                    specId = OPENAPI_SPEC_ID
                    summary = "管理端搜索工单记录"
                    tags = setOf("WorkOrder")
                    request { queryParameter<String>("keyword") { description = "关键词" } }
                    response { code(HttpStatusCode.OK) { body<WorkOrderSearchResponse>() } }
                }) {
                    call.requirePrimaryAdministrator(dataSource)
                    val keyword = call.request.queryParameters["keyword"].orEmpty()
                    call.respond(WorkOrderSearchResponse(service.catalogVersion(), service.search(keyword).take(20).map(WorkOrderRecord::toResponse)))
                }
                documentedPut("/records/{recordId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "修正工单记录"
                    description = "管理端修正工单解析结果"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("recordId") { description = "工单标识" }
                        body<WorkOrderCorrectionRequest>()
                    }
                    response { code(HttpStatusCode.OK) { body<WorkOrderResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val recordId = call.recordId()
                    val corrected = service.correctRecord(recordId, call.receive<WorkOrderCorrectionRequest>().toModel())
                    call.auditWorkOrderAdmin(actorId, "WECHAT_RECORD_CORRECT", "WORK_ORDER", recordId)
                    call.respond(corrected.toResponse())
                }
                documentedPut("/images/{imageId}/association", {
                    specId = OPENAPI_SPEC_ID
                    summary = "关联图片到工单"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("imageId") { description = "图片标识" }
                        body<ImageAssociationRequest>()
                    }
                    response { code(HttpStatusCode.NoContent) { description = "已关联" } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val imageId = call.parameters["imageId"]?.toLongOrNull() ?: throw IllegalArgumentException("图片标识无效")
                    service.associateImage(imageId, call.receive<ImageAssociationRequest>().recordId)
                    call.auditWorkOrderAdmin(actorId, "WECHAT_IMAGE_ASSOCIATE", "WORK_ORDER_IMAGE", imageId)
                    call.respond(HttpStatusCode.NoContent)
                }
                documentedDelete("/images/{imageId}/association", {
                    specId = OPENAPI_SPEC_ID
                    summary = "取消图片与工单的关联"
                    tags = setOf("WorkOrder")
                    request { pathParameter<String>("imageId") { description = "图片标识" } }
                    response { code(HttpStatusCode.NoContent) { description = "已取消关联" } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val imageId = call.parameters["imageId"]?.toLongOrNull() ?: throw IllegalArgumentException("图片标识无效")
                    service.associateImage(imageId, null)
                    call.auditWorkOrderAdmin(actorId, "WECHAT_IMAGE_DISASSOCIATE", "WORK_ORDER_IMAGE", imageId)
                    call.respond(HttpStatusCode.NoContent)
                }
                documentedPost("/images/{imageId}/ignore", {
                    specId = OPENAPI_SPEC_ID
                    summary = "忽略图片"
                    tags = setOf("WorkOrder")
                    request { pathParameter<String>("imageId") { description = "图片标识" } }
                    response { code(HttpStatusCode.NoContent) { description = "已忽略" } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val imageId = call.parameters["imageId"]?.toLongOrNull() ?: throw IllegalArgumentException("图片标识无效")
                    service.ignoreImage(imageId)
                    call.auditWorkOrderAdmin(actorId, "WECHAT_IMAGE_IGNORE", "WORK_ORDER_IMAGE", imageId)
                    call.respond(HttpStatusCode.NoContent)
                }
                documentedGet("/images/{imageId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "管理端读取图片"
                    description = "返回图片二进制内容"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("imageId") { description = "附件标识" }
                        queryParameter<String>("variant") { description = "图片规格：original/preview/thumbnail" }
                    }
                    response { code(HttpStatusCode.OK) { description = "图片二进制内容" } }
                }) {
                    call.requirePrimaryAdministrator(dataSource)
                    val imageId = call.parameters["imageId"]?.toLongOrNull() ?: throw IllegalArgumentException("附件标识无效")
                    val requestedVariant = call.request.queryParameters["variant"] ?: "preview"
                    val variant = service.adminImageVariant(imageId, requestedVariant)
                    val file = imageStorage.resolve(variant.relativePath)
                    call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=300")
                    call.response.headers.append(HttpHeaders.ContentType, variant.contentType)
                    call.respondFile(file)
                }
                documentedGet("/passage-sender-candidates", {
                    specId = OPENAPI_SPEC_ID
                    summary = "按已采集群查询通行发送者候选账号"
                    tags = setOf("WorkOrder")
                    request {
                        queryParameter<String>("sourceKey") { required = true; description = "已采集群标识" }
                        queryParameter<String>("query") { description = "昵称或账号的子串，最多 255 个字符" }
                        queryParameter<Int>("offset") { description = "跳过账号数，默认 0，范围 0 至 1000000" }
                        queryParameter<Int>("limit") { description = "每页账号数，默认 50，范围 1 至 100" }
                    }
                    response {
                        code(HttpStatusCode.OK) { body<WechatPassageSenderCandidates>() }
                        code(HttpStatusCode.BadRequest) { description = "查询参数无效" }
                        code(HttpStatusCode.Forbidden) { description = "无主管理员权限" }
                    }
                }) {
                    call.requirePrimaryAdministrator(dataSource)
                    val params = call.request.queryParameters
                    fun pageInt(key: String, default: Int) = params[key]?.let {
                        it.toIntOrNull() ?: throw IllegalArgumentException("分页参数无效")
                    } ?: default
                    call.respond(service.passageSenderCandidates(params["sourceKey"].orEmpty(), params["query"].orEmpty(),
                        pageInt("offset", 0), pageInt("limit", 50)))
                }
                documentedGet("/passage-senders", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取通行发送者列表"
                    tags = setOf("WorkOrder")
                    response { code(HttpStatusCode.OK) { body<WechatPassageSendersResponse>() } }
                }) {
                    call.requirePrimaryAdministrator(dataSource)
                    call.respond(WechatPassageSendersResponse(service.passageSenders().map(WechatPassageSender::toResponse)))
                }
                documentedPut("/passage-senders/{senderUsername}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "更新通行发送者配置"
                    tags = setOf("WorkOrder")
                    request {
                        pathParameter<String>("senderUsername") { description = "发送者标识" }
                        body<WechatPassageSenderRequest>()
                    }
                    response { code(HttpStatusCode.NoContent) { description = "已保存" } }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val senderUsername = call.parameters["senderUsername"].orEmpty()
                    val request = call.receive<WechatPassageSenderRequest>()
                    service.savePassageSender(WechatPassageSender(senderUsername, request.originalDisplayName, request.displayAlias, request.enabled))
                    call.auditWorkOrderAdmin(actorId, "WECHAT_PASSAGE_SENDER_UPDATE", "WECHAT_PASSAGE_SENDER", null)
                    call.respond(HttpStatusCode.NoContent)
                }
                documentedDelete("/passage-senders/{senderUsername}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "全局移除通行发送者配置，保留原始聊天"
                    tags = setOf("WorkOrder")
                    request { pathParameter<String>("senderUsername") { description = "发送者标识" } }
                    response {
                        code(HttpStatusCode.NoContent) { description = "配置已移除或不存在" }
                        code(HttpStatusCode.Forbidden) { description = "无主管理员权限" }
                    }
                }) {
                    val actorId = call.requirePrimaryAdministrator(dataSource)
                    val account = call.parameters["senderUsername"].orEmpty()
                    service.deletePassageSender(account)
                    call.auditWorkOrderAdmin(actorId, "WECHAT_PASSAGE_SENDER_DELETE", "WECHAT_PASSAGE_SENDER", null, account.trim())
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
    }
}

private suspend fun ApplicationCall.requireCollector(expectedToken: String) {
    val supplied = request.headers["X-PlateView-Collector-Token"].orEmpty()
    val valid = expectedToken.isNotBlank() && MessageDigest.isEqual(expectedToken.toByteArray(), supplied.toByteArray())
    if (!valid) {
        throw CollectorAuthenticationException()
    }
}

private fun ApplicationCall.requireWorkOrderAccess(service: WorkOrderService): Long {
    val userId = principal<JWTPrincipal>()!!.payload.getClaim("userId").asLong()
    if (!service.hasAccess(userId)) throw WorkOrderPermissionException()
    return userId
}

private suspend fun ApplicationCall.requirePrimaryAdministrator(dataSource: javax.sql.DataSource): Long {
    val userId = principal<JWTPrincipal>()!!.payload.getClaim("userId").asLong()
    val permissions = AuthorizationService(dataSource).effectivePermissions(userId)
    if (PermissionCode.WORKORDER_READ !in permissions || PermissionCode.WORKORDER_REBUILD !in permissions) throw WorkOrderPermissionException()
    return userId
}

private fun ApplicationCall.auditWorkOrderAdmin(actorId: Long, action: String, targetType: String, targetId: Long?, senderUsername: String? = null) {
    application.attributes.getOrNull(AuditLogWriterKey)?.write(
        AuditEvent(actorId, action, targetType, targetId, "SUCCESS", requestContext().requestId, buildJsonObject {
            senderUsername?.let { put("senderUsername", it) }
        }),
    )
}

private fun ApplicationCall.recordId(): Long = parameters["recordId"]?.toLongOrNull()
    ?: throw IllegalArgumentException("微信车单标识无效")

internal val UploadTimingProbe = io.ktor.util.AttributeKey<(Long, Long, Long) -> Unit>("plateview.upload-timing-probe")

private suspend fun ApplicationCall.storeImageUpload(storage: WorkOrderImageStorage, service: WorkOrderService) {
    val probe = application.attributes.getOrNull(UploadTimingProbe)
    var receiveNs = 0L
    var saveNs = 0L
    val upload = receiveImageUpload(storage, if (probe == null) null else { receive, save ->
        receiveNs = receive
        saveNs = save
    })
    val started = if (probe != null) System.nanoTime() else 0L
    val id = service.upsertImage(upload)
    probe?.invoke(receiveNs, saveNs, System.nanoTime() - started)
    respond(WorkOrderImageUploadResponse(id))
}

private suspend fun ApplicationCall.receiveImageUpload(
    storage: WorkOrderImageStorage,
    timing: ((Long, Long) -> Unit)?,
): WorkOrderImageUpload {
    val receiveStart = if (timing != null) System.nanoTime() else 0L
    val fields = mutableMapOf<String, String>()
    val files = mutableMapOf<String, StoredUpload>()
    val multipart = receiveMultipart()
    while (true) {
        val part = multipart.readPart() ?: break
        try {
            when (part) {
                is PartData.FormItem -> part.name?.let { fields[it] = part.value }
                is PartData.FileItem -> {
                    val name = part.name
                    if (name in IMAGE_VARIANTS) {
                        val bytes = part.provider().readRemaining(MAX_IMAGE_PART_BYTES + 1L).readBytes()
                        require(bytes.size <= MAX_IMAGE_PART_BYTES) { "微信图片文件过大" }
                        files[requireNotNull(name)] = StoredUpload(bytes, part.contentType?.toString() ?: "application/octet-stream")
                    }
                }
                else -> Unit
            }
        } finally {
            part.dispose()
        }
    }
    val receiveNs = if (timing != null) System.nanoTime() - receiveStart else 0L
    val sourceKey = fields.required("sourceKey")
    val attachmentId = fields.required("localAttachmentId")
    val sourceQuality = fields["sourceQuality"]?.uppercase() ?: "UNKNOWN"
    require(sourceQuality in ATTACHMENT_SOURCE_QUALITIES) { "微信附件资源质量无效" }
    val saveStart = if (timing != null) System.nanoTime() else 0L
    val paths = storage.save(sourceKey, attachmentId, files)
    timing?.invoke(receiveNs, System.nanoTime() - saveStart)
    val availability = when {
        files["original"] != null -> "AVAILABLE"
        files["preview"] != null || files["thumbnail"] != null -> "THUMBNAIL_ONLY"
        else -> "METADATA_ONLY"
    }
    return WorkOrderImageUpload(
        sourceKey = sourceKey,
        sourceName = fields.required("sourceName"),
        localAttachmentId = attachmentId,
        localMessageId = fields["localMessageId"],
        senderUsername = fields["senderUsername"],
        senderDisplay = fields["senderDisplay"],
        sentAt = Instant.parse(fields.required("sentAt")),
        sha256 = fields["sha256"],
        originalContentType = files["original"]?.contentType ?: fields["originalContentType"],
        originalSize = files["original"]?.bytes?.size?.toLong(),
        originalPath = paths["original"],
        previewPath = paths["preview"],
        previewSize = files["preview"]?.bytes?.size?.toLong(),
        thumbnailPath = paths["thumbnail"],
        thumbnailSize = files["thumbnail"]?.bytes?.size?.toLong(),
        availability = availability,
        sourceQuality = sourceQuality,
        attachmentKind = fields["attachmentKind"] ?: "IMAGE",
        fileName = fields["fileName"],
        pageCount = fields["pageCount"]?.toIntOrNull(),
    )
}

private class WorkOrderImageStorage(private val root: File) {
    init { require(root.exists() || root.mkdirs()) { "无法创建微信车单图片目录" } }

    fun save(sourceKey: String, attachmentId: String, files: Map<String, StoredUpload>): Map<String, String> {
        val directory = File(root, "${safe(sourceKey)}/${safe(attachmentId)}").also {
            require(it.exists() || it.mkdirs()) { "无法创建微信车单图片目录" }
        }
        return files.mapValues { (variant, upload) ->
            val extension = when (upload.contentType.substringBefore(';')) {
                "image/jpeg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "application/pdf" -> "pdf"
                else -> "bin"
            }
            val contentHash = MessageDigest.getInstance("SHA-256").digest(upload.bytes)
                .joinToString("") { byte -> "%02x".format(byte) }
                .take(16)
            val relative = "${safe(sourceKey)}/${safe(attachmentId)}/$variant-$contentHash.$extension"
            val target = File(root, relative)
            val temporary = File(directory, "$variant.tmp")
            temporary.writeBytes(upload.bytes)
            require(temporary.renameTo(target) || run { temporary.copyTo(target, overwrite = true); temporary.delete(); true }) { "无法保存微信车单图片" }
            relative
        }
    }

    fun resolve(relativePath: String): File {
        val file = File(root, relativePath).canonicalFile
        require(file.path.startsWith(root.canonicalFile.path + File.separator) && file.isFile) { "微信车单图片不存在" }
        return file
    }

    private fun safe(value: String): String = value.replace(Regex("[^A-Za-z0-9._@-]"), "_")
}

private data class StoredUpload(val bytes: ByteArray, val contentType: String)
private fun Map<String, String>.required(name: String): String = get(name)?.takeIf(String::isNotBlank)
    ?: throw IllegalArgumentException("缺少图片字段：$name")

@Serializable private data class WorkOrderMessageBatchRequest(
    val batchId: String? = null,
    val syncRunId: String? = null,
    val sourceKey: String,
    val sourceName: String,
    val fromTimestamp: Long = 0,
    val fromLocalMessageId: String = "",
    val toTimestamp: Long? = null,
    val toLocalMessageId: String? = null,
    val messageCount: Int? = null,
    val batchSha256: String? = null,
    val messages: List<WorkOrderIncomingMessageRequest>,
) {
    fun toModel() = WorkOrderMessageBatch(
        batchId, syncRunId, sourceKey, sourceName, fromTimestamp, fromLocalMessageId,
        toTimestamp, toLocalMessageId, messageCount, batchSha256, messages.map(WorkOrderIncomingMessageRequest::toModel),
    )
}
@Serializable private data class WorkOrderIncomingMessageRequest(val localMessageId: String, val senderUsername: String? = null, val senderDisplay: String? = null, val senderGroupNickname: String? = null, val rawContent: String, val sentAt: String, val contentFingerprint: String) {
    fun toModel() = WorkOrderIncomingMessage(localMessageId, senderUsername, senderDisplay, senderGroupNickname, rawContent, Instant.parse(sentAt), contentFingerprint)
}
@Serializable private data class WorkOrderHeartbeatRequest(val sourceKey: String, val sourceName: String, val status: String, val latestMessageAt: String? = null, val backlogCount: Int = 0, val errorCode: String? = null) {
    fun toModel() = WorkOrderHeartbeat(sourceKey, sourceName, status, latestMessageAt?.let(Instant::parse), backlogCount, errorCode)
}
@Serializable private data class WechatReconcileRequest(
    val sourceKey: String,
    val from: String,
    val to: String,
    val localCount: Int,
    val localDigest: String,
    val localMessageIds: List<String> = emptyList(),
) {
    fun toModel() = WechatReconcile(sourceKey, Instant.parse(from), Instant.parse(to), localCount, localDigest, localMessageIds)
}
@Serializable private data class WechatReconcileResponse(
    val sourceKey: String,
    val serverCount: Int,
    val countMatch: Boolean,
    val digestMatch: Boolean,
    val missingLocalMessageIds: List<String>,
    val duplicateCandidates: List<String>,
    val missingAttachments: List<String>,
    val metadataOnlyAttachments: List<String>,
)
@Serializable private data class WorkOrderIngestResponse(
    val inserted: Int,
    val duplicate: Int,
    val catalogVersion: Long,
    val batchId: String? = null,
    val status: String = "ACCEPTED",
    val acceptedCount: Int = 0,
    val acceptedThroughTimestamp: Long? = null,
    val acceptedThroughLocalMessageId: String? = null,
)
private fun WorkOrderIngestResult.toResponse() = WorkOrderIngestResponse(
    inserted = inserted,
    duplicate = duplicate,
    catalogVersion = catalogVersion,
    batchId = batchId,
    acceptedCount = inserted + duplicate,
    acceptedThroughTimestamp = acceptedThroughTimestamp,
    acceptedThroughLocalMessageId = acceptedThroughLocalMessageId,
)
private fun WechatReconcileResult.toResponse() = WechatReconcileResponse(
    sourceKey, serverCount, countMatch, digestMatch, missingLocalMessageIds, duplicateCandidates, missingAttachments, metadataOnlyAttachments,
)
@Serializable private data class WorkOrderSearchResponse(val catalogVersion: Long, val candidates: List<WorkOrderResponse>)
@Serializable private data class WorkOrderHomeSearchResponse(
    val workOrderCandidates: List<WorkOrderResponse>,
    val wechatMessages: List<WechatMessageResponse>,
    val workOrderHasMore: Boolean,
    val wechatMessageHasMore: Boolean,
    val catalogVersion: Long,
    val workOrderFailed: Boolean,
    val wechatMessageFailed: Boolean,
)

private inline fun <T> runSearchSection(block: () -> T): Result<T> = runCatching(block).onFailure {
    if (it is CancellationException) throw it
}
@Serializable private data class WorkOrderCatalogVersionResponse(val catalogVersion: Long)
@Serializable private data class CatalogTombstoneResponse(val entityId: Long, val operation: String)
@Serializable private data class WorkOrderChangeResponse(val catalogVersion: Long, val nextVersion: Long, val nextId: Long, val hasMore: Boolean, val records: List<WorkOrderResponse>, val tombstones: List<CatalogTombstoneResponse>, val fullSyncRequired: Boolean)
private fun WorkOrderChangePage.toResponse() = WorkOrderChangeResponse(catalogVersion, nextVersion, nextId, hasMore, records.map(WorkOrderRecord::toResponse), tombstones.map { CatalogTombstoneResponse(it.entityId, it.operation) }, fullSyncRequired)
@Serializable private data class WorkOrderFullCatalogResponse(val catalogVersion: Long, val records: List<WorkOrderResponse>, val nextAfterId: Long?, val hasMore: Boolean)
private fun WorkOrderFullCatalogPage.toResponse() = WorkOrderFullCatalogResponse(catalogVersion, records.map(WorkOrderRecord::toResponse), records.lastOrNull()?.id?.takeIf { hasMore }, hasMore)
@Serializable private data class WorkOrderHistoryResponse(val records: List<WorkOrderResponse>)
@Serializable private data class WorkOrderResponse(
    val id: Long, val orderNumber: String?, val rawPlate: String?, val normalizedPlate: String?, val vehicleType: String?, val declaredPeople: Int?,
    val rawValidTime: String?, val location: String?, val verificationMethod: String?, val reason: String?, val remarks: String?, val status: String,
    val parseQuality: String, val orderYear: Int, val catalogRevision: Long, val rawContent: String, val sentAt: String, val sourceKey: String, val sourceName: String,
    val senderUsername: String?, val senderDisplay: String?, val senderGroupNickname: String?, val people: List<WorkOrderPersonResponse>, val images: List<WorkOrderImageResponse>,
    val vehicles: List<WorkOrderVehicleResponse>, val displayName: String?,
    val passageSenderAlias: String? = null,
)
private fun WorkOrderRecord.toResponse() = WorkOrderResponse(
    id, orderNumber, rawPlate, normalizedPlate, vehicleType, declaredPeople, rawValidTime, location, verificationMethod,
    reason, remarks, status, parseQuality, orderYear, catalogRevision, rawContent, sentAt.toString(), sourceKey, sourceName,
    senderUsername, senderDisplay, senderGroupNickname,
    people.map { WorkOrderPersonResponse(it.rawLine, it.name, it.identityNumber) },
    images.map { WorkOrderImageResponse(it.id, it.sha256, it.contentType, it.originalSize, it.previewAvailable, it.thumbnailAvailable, it.availability, it.kind, it.fileName, it.pageCount, it.sourceQuality) },
    vehicles.map { WorkOrderVehicleResponse(it.rawDescription, it.rawPlate, it.normalizedPlate, it.vehicleType) },
    displayName,
    passageSenderAlias,
)
@Serializable private data class WorkOrderPersonResponse(val rawLine: String, val name: String?, val identityNumber: String?)
@Serializable private data class WorkOrderVehicleResponse(val rawDescription: String, val rawPlate: String, val normalizedPlate: String, val vehicleType: String?)
@Serializable private data class WorkOrderImageResponse(
    val id: Long, val sha256: String?, val contentType: String?, val originalSize: Long?, val previewAvailable: Boolean,
    val thumbnailAvailable: Boolean, val availability: String, val kind: String = "IMAGE", val fileName: String? = null,
    val pageCount: Int? = null, val sourceQuality: String = "UNKNOWN",
)
@Serializable private data class WechatMessagePageResponse(val records: List<WechatMessageResponse>, val nextOffset: Int?)
private fun WechatMessagePage.toResponse() = WechatMessagePageResponse(records.map(WechatMessageRecord::toResponse), nextOffset)
@Serializable private data class WechatMessageChangeResponse(val catalogVersion: Long, val nextVersion: Long, val nextId: Long, val hasMore: Boolean, val records: List<WechatMessageResponse>, val tombstones: List<CatalogTombstoneResponse>, val fullSyncRequired: Boolean)
private fun WechatMessageChangePage.toResponse() = WechatMessageChangeResponse(catalogVersion, nextVersion, nextId, hasMore, records.map(WechatMessageRecord::toResponse), tombstones.map { CatalogTombstoneResponse(it.entityId, it.operation) }, fullSyncRequired)
@Serializable private data class WechatMessageFullCatalogResponse(val catalogVersion: Long, val records: List<WechatMessageResponse>, val nextAfterId: Long?, val hasMore: Boolean)
private fun WechatMessageFullCatalogPage.toResponse() = WechatMessageFullCatalogResponse(catalogVersion, records.map(WechatMessageRecord::toResponse), records.lastOrNull()?.id?.takeIf { hasMore }, hasMore)
@Serializable private data class WechatMessageResponse(
    val id: Long,
    val businessType: String,
    val rawContent: String,
    val matchedSnippet: String,
    val sentAt: String,
    val sourceKey: String,
    val sourceName: String,
    val senderUsername: String?,
    val senderDisplay: String?,
    val senderGroupNickname: String?,
    val displayName: String,
    val plateNumbers: List<String>, val attachments: List<WorkOrderAttachmentResponse>,
    val catalogRevision: Long, val passageSenderAlias: String? = null,
)
private fun WechatMessageRecord.toResponse() = WechatMessageResponse(
    id, businessType, rawContent, matchedSnippet, sentAt.toString(), sourceKey, sourceName, senderUsername, senderDisplay,
    senderGroupNickname, displayName, plateNumbers, attachments.map(WorkOrderAttachment::toResponse), catalogRevision, passageSenderAlias,
)
@Serializable private data class WorkOrderAttachmentResponse(
    val id: Long,
    val kind: String,
    val fileName: String?,
    val sha256: String?,
    val contentType: String?,
    val originalSize: Long?,
    val previewAvailable: Boolean,
    val thumbnailAvailable: Boolean,
    val availability: String,
    val pageCount: Int?,
    val sourceQuality: String = "UNKNOWN",
)
private fun WorkOrderAttachment.toResponse() = WorkOrderAttachmentResponse(
    id, kind, fileName, sha256, contentType, originalSize, previewAvailable, thumbnailAvailable, availability, pageCount, sourceQuality,
)
@Serializable private data class WorkOrderAttachmentCatalogResponse(
    val items: List<WorkOrderAttachmentCatalogItemResponse>,
    val nextAfterId: Long?,
)
@Serializable private data class WorkOrderAttachmentCatalogItemResponse(
    val id: Long,
    val kind: String,
    val fileName: String?,
    val sha256: String?,
    val contentType: String?,
    val originalSize: Long?,
    val originalAvailable: Boolean,
    val previewAvailable: Boolean,
    val thumbnailAvailable: Boolean,
    val availability: String,
    val sourceQuality: String,
    val pageCount: Int?,
)
private fun WorkOrderAttachmentCatalogPage.toResponse() = WorkOrderAttachmentCatalogResponse(
    items = items.map {
        WorkOrderAttachmentCatalogItemResponse(
            it.id, it.kind, it.fileName, it.sha256, it.contentType, it.originalSize, it.originalAvailable,
            it.previewAvailable, it.thumbnailAvailable, it.availability, it.sourceQuality, it.pageCount,
        )
    },
    nextAfterId = items.lastOrNull()?.id?.takeIf { hasMore },
)
private fun WorkOrderAttachmentCatalogPage.toManifestResponse(revision: Long) = WorkOrderAttachmentManifestResponse(
    manifestRevision = revision,
    items = items.map { item ->
        WorkOrderAttachmentManifestItemResponse(
            item.id, item.kind, item.fileName, item.originalSize, item.sha256, item.sourceQuality,
            item.originalAvailable, item.previewAvailable, item.thumbnailAvailable,
            "work-orders/attachments/${item.id}?variant=original", item.sentAt?.toString(),
        )
    },
    nextAfterId = items.lastOrNull()?.id?.takeIf { hasMore },
)
@Serializable private data class WechatPassageSendersResponse(val items: List<WechatPassageSenderResponse>)
@Serializable private data class WechatPassageSenderResponse(val senderUsername: String, val originalDisplayName: String?, val displayAlias: String, val enabled: Boolean)
private fun WechatPassageSender.toResponse() = WechatPassageSenderResponse(senderUsername, originalDisplayName, displayAlias, enabled)
@Serializable private data class WechatPassageSenderRequest(val originalDisplayName: String? = null, val displayAlias: String, val enabled: Boolean = true)
@Serializable private data class WorkOrderImageUploadResponse(val imageId: Long)
@Serializable private data class WechatSyncStatusResponse(val sources: List<WechatSourceStatusResponse>)
@Serializable private data class AttachmentCacheStatusSummaryResponse(
    val clientCount: Int,
    val completedCount: Int,
    val completedPdfCount: Int,
    val pendingCount: Int,
    val failedCount: Int,
    val sourceUnavailableCount: Int,
    val totalBytes: Long,
    val currentClient: AttachmentCacheClientStatusResponse?,
    val clients: List<AttachmentCacheClientStatusResponse>,
    val page: Int,
    val pageSize: Int,
    val totalItems: Int,
    val totalPages: Int,
)
@Serializable private data class AttachmentCacheClientStatusResponse(
    val userId: Long,
    val username: String,
    val clientInstanceId: String,
    val completedCount: Int,
    val completedPdfCount: Int,
    val pendingCount: Int,
    val failedCount: Int,
    val sourceUnavailableCount: Int,
    val totalBytes: Long,
    val updatedAt: String,
    val current: Boolean,
)
@Serializable private data class WechatSourceStatusResponse(val sourceKey: String, val displayName: String, val status: String, val latestMessageAt: String?, val lastHeartbeatAt: String?, val lastUploadedAt: String?, val backlogCount: Int, val errorCode: String?)
private fun WechatSourceStatus.toResponse() = WechatSourceStatusResponse(sourceKey, displayName, status, latestMessageAt?.toString(), lastHeartbeatAt?.toString(), lastUploadedAt?.toString(), backlogCount, errorCode)
private fun AttachmentCacheStatusSummary.toResponse() = AttachmentCacheStatusSummaryResponse(
    clientCount, completedCount, completedPdfCount, pendingCount, failedCount, sourceUnavailableCount, totalBytes,
    currentClient?.toResponse(), clients.map(AttachmentCacheClientStatus::toResponse), page, pageSize, totalItems, totalPages,
)
private fun AttachmentCacheClientStatus.toResponse() = AttachmentCacheClientStatusResponse(
    userId, username, clientInstanceId, completedCount, completedPdfCount, pendingCount, failedCount,
    sourceUnavailableCount, totalBytes, updatedAt.toString(), current,
)
@Serializable private data class WechatSyncIssuesResponse(
    val items: List<WechatSyncIssueResponse>,
    val totalAttachmentCount: Int,
    val completedAttachmentCount: Int,
    val pendingAttachmentCount: Int,
    val integrity: WechatSyncIntegrityResponse,
)
@Serializable private data class WechatSyncIntegrityResponse(
    val unconfirmedBatchCount: Int,
    val retryTaskCount: Int,
    val metadataOnlyAttachmentCount: Int,
    val failedTaskCount: Int,
    val status: String,
)
private fun WechatSyncIntegrity.toResponse() = WechatSyncIntegrityResponse(unconfirmedBatchCount, retryTaskCount, metadataOnlyAttachmentCount, failedTaskCount, status)
@Serializable private data class WechatSyncIssueResponse(
    val type: String, val recordId: Long?, val imageId: Long?, val sourceName: String, val sentAt: String, val summary: String,
    val attachmentKind: String?, val fileName: String?, val pageCount: Int?, val sha256: String?, val sourceQuality: String,
    val availability: String,
    val candidates: List<WechatAttachmentCandidateResponse>,
)
@Serializable private data class WechatAttachmentCandidateResponse(val recordId: Long, val orderNumber: String?, val sentAt: String, val summary: String)
private fun WechatSyncIssue.toResponse() = WechatSyncIssueResponse(
    type, recordId, imageId, sourceName, sentAt.toString(), summary, attachmentKind, fileName, pageCount, sha256, sourceQuality, availability,
    candidates.map { WechatAttachmentCandidateResponse(it.recordId, it.orderNumber, it.sentAt.toString(), it.summary) },
)
@Serializable private data class WorkOrderCorrectionRequest(
    val orderNumber: String? = null, val rawPlate: String? = null, val vehicleType: String? = null, val declaredPeople: Int? = null,
    val rawValidTime: String? = null, val location: String? = null, val verificationMethod: String? = null,
    val reason: String? = null, val remarks: String? = null, val status: String = "ACTIVE",
) {
    fun toModel() = WorkOrderCorrection(orderNumber, rawPlate, vehicleType, declaredPeople, rawValidTime, location, verificationMethod, reason, remarks, status)
}
@Serializable private data class ImageAssociationRequest(val recordId: Long)
@Serializable private data class WorkOrderAttachmentManifestResponse(
    val manifestRevision: Long,
    val items: List<WorkOrderAttachmentManifestItemResponse>,
    val nextAfterId: Long?,
)
@Serializable private data class WorkOrderAttachmentManifestItemResponse(
    val attachmentId: Long,
    val kind: String,
    val fileName: String?,
    val originalSize: Long?,
    val sha256: String?,
    val sourceQuality: String,
    val originalAvailable: Boolean,
    val previewAvailable: Boolean,
    val thumbnailAvailable: Boolean,
    val downloadUrl: String,
    val sentAt: String? = null,
)
@Serializable internal data class AttachmentCacheStatusRequest(
    val clientInstanceId: String,
    val manifestRevision: Long,
    val items: List<AttachmentCacheStatusItemRequest>,
)
@Serializable internal data class AttachmentCacheStatusItemRequest(
    val attachmentId: Long,
    val variant: String,
    val status: String,
    val downloadedBytes: Long = 0,
    val expectedSize: Long? = null,
    val sha256: String? = null,
    val attemptCount: Int = 0,
    val lastErrorCode: String? = null,
)
internal class CollectorAuthenticationException : RuntimeException("微信采集凭据无效")

private val COLLECTOR_STATUSES = setOf("OFFLINE", "WECHAT_NOT_READY", "CATCHING_UP", "HEALTHY", "KEY_MISSING", "UPLOAD_FAILED")
private val IMAGE_VARIANTS = setOf("original", "preview", "thumbnail")
private val ATTACHMENT_SOURCE_QUALITIES = setOf("UNKNOWN", "THUMBNAIL", "HIGH_DEFINITION", "ORIGINAL")
private const val MAX_IMAGE_PART_BYTES = 30 * 1024 * 1024
