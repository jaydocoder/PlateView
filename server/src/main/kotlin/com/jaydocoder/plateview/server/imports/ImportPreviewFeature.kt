package com.jaydocoder.plateview.server.imports

import com.jaydocoder.plateview.server.infrastructure.web.OPENAPI_SPEC_ID
import io.github.smiley4.ktorswaggerui.dsl.routing.post as documentedPost
import io.github.smiley4.ktorswaggerui.dsl.routing.get as documentedGet
import com.jaydocoder.plateview.server.auth.PermissionCode
import com.jaydocoder.plateview.server.auth.requirePermission
import com.jaydocoder.plateview.server.infrastructure.database.AuditEvent
import com.jaydocoder.plateview.server.infrastructure.database.AuditLogWriterKey
import com.jaydocoder.plateview.server.infrastructure.database.DataSourceKey
import com.jaydocoder.plateview.server.infrastructure.web.ApiErrorResponse
import com.jaydocoder.plateview.server.infrastructure.web.requestContext
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.MultiPartData
import io.ktor.http.content.PartData
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.io.readByteArray

internal fun Application.configureImportPreviewFeature() {
    val dataSource = attributes.getOrNull(DataSourceKey) ?: return
    val service = ImportWorkflowService(dataSource)
    routing {
        authenticate("access-token") {
            route("/admin/imports") {
                documentedPost("/preview", {
                    specId = OPENAPI_SPEC_ID
                    summary = "上传 Excel 生成导入预览"
                    description = "multipart/form-data 上传 xlsx/xls 生成导入批次与预览结果"
                    tags = setOf("ImportPreview")
                    request {
                        multipartBody {
                            part("file", io.github.smiley4.ktorswaggerui.data.type<ByteArray>()) {
                                mediaTypes(io.ktor.http.ContentType.Application.OctetStream)
                            }
                        }
                    }
                    response {
                        code(HttpStatusCode.Created) { body<ImportBatchResponse>() }
                        code(HttpStatusCode.BadRequest) { description = "文件缺失或格式不支持" }
                    }
                }) {
                    val actorId = call.requirePermission(PermissionCode.ADMIN_IMPORTS_MANAGE) ?: return@documentedPost
                    val file = call.receiveMultipart().readExcelFile()
                    if (file == null) {
                        call.respond(HttpStatusCode.BadRequest, ApiErrorResponse("IMPORT_FILE_REQUIRED", "请上传Excel文件", call.requestContext().requestId))
                        return@documentedPost
                    }
                    if (!file.name.isExcelFile()) {
                        call.respond(HttpStatusCode.BadRequest, ApiErrorResponse("IMPORT_FILE_INVALID", "仅支持xlsx或xls格式的Excel文件", call.requestContext().requestId))
                        return@documentedPost
                    }
                    val batch = service.preview(file.name, file.bytes, actorId)
                    call.auditImport(actorId, "IMPORT_PREVIEW", batch.id, batch.stats)
                    call.respond(HttpStatusCode.Created, batch.toResponse())
                }

                documentedGet("/{batchId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取导入批次详情"
                    description = "按筛选条件分页返回批次行数据"
                    tags = setOf("ImportPreview")
                    request {
                        pathParameter<String>("batchId") { description = "导入批次标识" }
                        queryParameter<String>("limit") { description = "分页大小" }
                        queryParameter<String>("offset") { description = "分页偏移" }
                        queryParameter<String>("filter") { description = "行筛选条件：REVIEW/ALL/ERROR 等" }
                    }
                    response { code(HttpStatusCode.OK) { body<ImportBatchResponse>() } }
                }) {
                    val actorId = call.requirePermission(PermissionCode.ADMIN_IMPORTS_MANAGE) ?: return@documentedGet
                    val batchId = call.batchId()
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: DEFAULT_PAGE_SIZE
                    val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
                    val filter = call.request.queryParameters["filter"]
                        ?.let { value ->
                            try {
                                ImportRowFilter.valueOf(value)
                            } catch (_: IllegalArgumentException) {
                                throw IllegalArgumentException("导入记录筛选条件无效")
                            }
                        }
                        ?: ImportRowFilter.REVIEW
                    val batch = service.getBatch(batchId, limit, offset, filter)
                    call.auditImport(actorId, "IMPORT_VIEW", batch.id, batch.stats)
                    call.respond(batch.toResponse())
                }

                documentedGet("/{batchId}/rows/{rowId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取导入行详情"
                    description = "返回单行的原始值、解析值、差异与处置"
                    tags = setOf("ImportPreview")
                    request {
                        pathParameter<String>("batchId") { description = "导入批次标识" }
                        pathParameter<String>("rowId") { description = "导入行标识" }
                    }
                    response { code(HttpStatusCode.OK) { body<ImportRowDetailResponse>() } }
                }) {
                    val actorId = call.requirePermission(PermissionCode.ADMIN_IMPORTS_MANAGE) ?: return@documentedGet
                    val batchId = call.batchId()
                    val rowId = call.parameters["rowId"]?.toLongOrNull()
                        ?: throw IllegalArgumentException("导入行标识无效")
                    val detail = service.getRowDetail(batchId, rowId)
                    call.auditImport(actorId, "IMPORT_VIEW_DETAIL", batchId, ImportBatchStats.empty())
                    call.respond(detail.toResponse())
                }

                documentedPost("/{batchId}/rows/resolutions", {
                    specId = OPENAPI_SPEC_ID
                    summary = "提交导入行处置"
                    description = "批量设置导入行的处置结果（接受/跳过等）"
                    tags = setOf("ImportPreview")
                    request {
                        pathParameter<String>("batchId") { description = "导入批次标识" }
                        body<ImportRowResolutionsRequest>()
                    }
                    response { code(HttpStatusCode.OK) { body<ImportBatchResponse>() } }
                }) {
                    val actorId = call.requirePermission(PermissionCode.ADMIN_IMPORTS_MANAGE) ?: return@documentedPost
                    val batchId = call.batchId()
                    val request = call.receive<ImportRowResolutionsRequest>()
                    val changes = request.rows.map { row ->
                        ImportRowResolutionChange(
                            rowId = row.rowId,
                            resolution = try {
                                ImportResolution.valueOf(row.resolution)
                            } catch (_: IllegalArgumentException) {
                                throw IllegalArgumentException("导入行处置无效")
                            },
                        )
                    }
                    val batch = service.updateResolutions(batchId, changes, actorId)
                    call.auditImport(actorId, "IMPORT_RESOLUTION", batch.id, batch.stats)
                    call.respond(batch.toResponse())
                }

                documentedPost("/{batchId}/publish", {
                    specId = OPENAPI_SPEC_ID
                    summary = "发布导入批次"
                    description = "把可发布的导入行应用到车辆档案"
                    tags = setOf("ImportPreview")
                    request { pathParameter<String>("batchId") { description = "导入批次标识" } }
                    response { code(HttpStatusCode.OK) { body<ImportBatchResponse>() } }
                }) {
                    val actorId = call.requirePermission(PermissionCode.ADMIN_IMPORTS_MANAGE) ?: return@documentedPost
                    val batch = service.publish(call.batchId(), actorId)
                    call.auditImport(actorId, "IMPORT_PUBLISH", batch.id, batch.stats)
                    call.respond(batch.toResponse())
                }

                documentedPost("/{batchId}/rollback", {
                    specId = OPENAPI_SPEC_ID
                    summary = "回滚导入批次"
                    description = "回滚已发布的导入批次并恢复发布前数据"
                    tags = setOf("ImportPreview")
                    request { pathParameter<String>("batchId") { description = "导入批次标识" } }
                    response { code(HttpStatusCode.OK) { body<ImportBatchResponse>() } }
                }) {
                    val actorId = call.requirePermission(PermissionCode.ADMIN_IMPORTS_MANAGE) ?: return@documentedPost
                    val batch = service.rollback(call.batchId(), actorId)
                    call.auditImport(actorId, "IMPORT_ROLLBACK", batch.id, batch.stats)
                    call.respond(batch.toResponse())
                }
            }
        }
    }
}

private suspend fun MultiPartData.readExcelFile(): UploadedExcel? {
    var result: UploadedExcel? = null
    while (true) {
        val part = readPart() ?: break
        try {
            if (part is PartData.FileItem && result == null) {
                val bytes = part.provider().readRemaining(MAX_UPLOAD_BYTES.toLong() + 1).readByteArray()
                result = UploadedExcel(part.originalFileName ?: "upload.xlsx", bytes)
            }
        } finally {
            part.dispose()
        }
    }
    return result
}

private fun ApplicationCall.batchId(): Long = parameters["batchId"]?.toLongOrNull()
    ?: throw IllegalArgumentException("导入批次标识无效")

private fun ApplicationCall.auditImport(actorId: Long, action: String, batchId: Long, stats: ImportBatchStats) {
    application.attributes.getOrNull(AuditLogWriterKey)?.write(
        AuditEvent(
            actorId = actorId,
            actionType = action,
            targetType = "IMPORT_BATCH",
            targetId = batchId,
            resultStatus = "SUCCESS",
            requestId = requestContext().requestId,
            metadata = buildJsonObject {
                put("totalRows", JsonPrimitive(stats.totalRows))
                put("errorRows", JsonPrimitive(stats.errorRows))
                put("pendingReviewRows", JsonPrimitive(stats.pendingReviewRows))
            },
        ),
    )
}

private fun String.isExcelFile(): Boolean = lowercase().let { it.endsWith(".xlsx") || it.endsWith(".xls") }

private fun ImportBatchView.toResponse(): ImportBatchResponse = ImportBatchResponse(
    id = id,
    sourceFileName = sourceFileName,
    status = status,
    stats = ImportBatchStatsResponse(
        totalRows = stats.totalRows,
        newRows = stats.newRows,
        updateRows = stats.updateRows,
        reactivateRows = stats.reactivateRows,
        deactivateRows = stats.deactivateRows,
        duplicateRows = stats.duplicateRows,
        errorRows = stats.errorRows,
        warningRows = stats.warningRows,
        publishableRows = stats.publishableRows,
        pendingReviewRows = stats.pendingReviewRows,
    ),
    createdAt = createdAt,
    publishedAt = publishedAt,
    rollbackAt = rollbackAt,
    rowTotal = rowTotal,
    rows = rows.map(ImportRowView::toResponse),
)

private data class UploadedExcel(val name: String, val bytes: ByteArray)

@Serializable
private data class ImportRowResolutionsRequest(val rows: List<ImportRowResolutionRequest>)

@Serializable
private data class ImportRowResolutionRequest(val rowId: Long, val resolution: String)

@Serializable
private data class ImportBatchResponse(
    val id: Long,
    val sourceFileName: String,
    val status: String,
    val stats: ImportBatchStatsResponse,
    val createdAt: String?,
    val publishedAt: String?,
    val rollbackAt: String?,
    val rowTotal: Int,
    val rows: List<ImportRowResponse>,
)

@Serializable
private data class ImportBatchStatsResponse(
    val totalRows: Int,
    val newRows: Int,
    val updateRows: Int,
    val reactivateRows: Int,
    val deactivateRows: Int,
    val duplicateRows: Int,
    val errorRows: Int,
    val warningRows: Int,
    val publishableRows: Int,
    val pendingReviewRows: Int,
)

@Serializable
private data class ImportRowResponse(
    val id: Long,
    val sourceSheetName: String,
    val sourceRowNumber: Int,
    val sourceItemIndex: Int,
    val plateNumber: String?,
    val normalizedPlate: String?,
    val category: String?,
    val primarySubject: String?,
    val resultStatus: String,
    val plannedAction: String,
    val resolution: String,
    val errorMessage: String?,
    val warningMessage: String?,
)

private fun ImportRowView.toResponse(): ImportRowResponse = ImportRowResponse(
    id = id,
    sourceSheetName = sourceSheetName,
    sourceRowNumber = sourceRowNumber,
    sourceItemIndex = sourceItemIndex,
    plateNumber = plateNumber,
    normalizedPlate = normalizedPlate,
    category = category,
    primarySubject = primarySubject,
    resultStatus = resultStatus,
    plannedAction = plannedAction,
    resolution = resolution,
    errorMessage = errorMessage,
    warningMessage = warningMessage,
)

private fun ImportRowDetailView.toResponse(): ImportRowDetailResponse = ImportRowDetailResponse(
    row = row.toResponse(),
    sections = sections.map { section ->
        ImportDiffSectionResponse(
            title = section.title,
            fields = section.fields.map { field ->
                ImportFieldDifferenceResponse(field.label, field.before, field.after)
            },
        )
    },
    sourceValues = sourceValues.map { value -> ImportSourceValueResponse(value.label, value.value) },
)

@Serializable
private data class ImportRowDetailResponse(
    val row: ImportRowResponse,
    val sections: List<ImportDiffSectionResponse>,
    val sourceValues: List<ImportSourceValueResponse>,
)

@Serializable
private data class ImportDiffSectionResponse(val title: String, val fields: List<ImportFieldDifferenceResponse>)

@Serializable
private data class ImportFieldDifferenceResponse(val label: String, val before: String?, val after: String?)

@Serializable
private data class ImportSourceValueResponse(val label: String, val value: String)

private const val DEFAULT_PAGE_SIZE = 200
private const val MAX_UPLOAD_BYTES = 10 * 1024 * 1024
