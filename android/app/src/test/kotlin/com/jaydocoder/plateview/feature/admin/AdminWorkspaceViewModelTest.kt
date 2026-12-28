package com.jaydocoder.plateview.feature.admin

import android.net.Uri
import com.jaydocoder.plateview.data.admin.AdminImportFileReader
import com.jaydocoder.plateview.data.admin.SelectedAdminImportFile
import com.jaydocoder.plateview.data.network.AppErrorKind
import com.jaydocoder.plateview.domain.admin.AdminRepository
import com.jaydocoder.plateview.domain.admin.AuditFilter
import com.jaydocoder.plateview.domain.admin.AuditRange
import com.jaydocoder.plateview.domain.admin.ManagedAuditPage
import com.jaydocoder.plateview.domain.admin.ManagedAuditSummary
import com.jaydocoder.plateview.domain.admin.ImportBatchStats
import com.jaydocoder.plateview.domain.admin.ImportRowFilter
import com.jaydocoder.plateview.domain.admin.ManagedAuditEntry
import com.jaydocoder.plateview.domain.admin.ManagedImportBatch
import com.jaydocoder.plateview.domain.admin.ManagedImportBatchSummary
import com.jaydocoder.plateview.domain.admin.ManagedImportRow
import com.jaydocoder.plateview.domain.admin.ManagedImportRowDetail
import com.jaydocoder.plateview.domain.admin.ManagedUser
import com.jaydocoder.plateview.domain.admin.ManagedVehicle
import com.jaydocoder.plateview.domain.admin.ManagedVehiclePage
import com.jaydocoder.plateview.domain.admin.ManagedVehicleSummary
import com.jaydocoder.plateview.domain.admin.UserCreateCommand
import com.jaydocoder.plateview.domain.admin.UserUpdateCommand
import com.jaydocoder.plateview.domain.admin.VehicleWriteCommand
import com.jaydocoder.plateview.domain.admin.VehicleCreationCapabilities
import com.jaydocoder.plateview.domain.admin.WechatSyncSource
import com.jaydocoder.plateview.domain.admin.WechatSyncIssue
import com.jaydocoder.plateview.domain.admin.WechatSyncIntegrity
import com.jaydocoder.plateview.domain.admin.WechatSyncOverview
import com.jaydocoder.plateview.domain.admin.WechatCacheStatusSummary
import com.jaydocoder.plateview.domain.admin.WorkOrderCorrectionCommand
import com.jaydocoder.plateview.feature.auth.AuthSession
import com.jaydocoder.plateview.feature.auth.AuthSessionProvider
import com.jaydocoder.plateview.feature.search.MainDispatcherRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import retrofit2.Response
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class AdminWorkspaceViewModelTest {
    @Test
    fun `管理概览不加载完整业务列表`() = runTest {
        val repository = FakeAdminRepository()

        createViewModel(repository = repository)
        advanceUntilIdle()

        assertEquals(0, repository.creationCapabilitiesRequestCount)
        assertEquals(0, repository.vehicleListRequestCount)
        assertEquals(0, repository.userListRequestCount)
        assertEquals(0, repository.importListRequestCount)
    }

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `审计筛选默认范围为近24小时`() {
        assertEquals(AuditRange.DAY, AuditFilter().range)
    }

    @Test
    fun `管理员打开工作台时加载概览统计`() = runTest {
        val repository = FakeAdminRepository()
        val viewModel = createViewModel(repository = repository)

        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.vehicleTotalCount)
        assertEquals(1, viewModel.uiState.value.dashboardUserCount)
        assertEquals(1, viewModel.uiState.value.dashboardImportCount)
    }

    @Test
    fun `用户名为admin的管理员加载概览时显示排班规划入口`() = runTest {
        val viewModel = createViewModel()

        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.isPrimaryAdministrator)
    }

    @Test
    fun `其他管理员加载概览时不显示排班规划入口`() = runTest {
        val viewModel = createViewModel(repository = FakeAdminRepository(canManageAccounts = false), username = "test10")

        advanceUntilIdle()

        assertTrue(!viewModel.uiState.value.isPrimaryAdministrator)
    }

    @Test
    fun `进入微信同步页不会主动下载全部附件原件`() = runTest {
        val repository = FakeAdminRepository(
            wechatIssues = listOf(
                WechatSyncIssue("ATTACHMENT_CONFLICT", null, 41, "工作群", "2026-09-20T01:00:00Z", "图片待关联", "IMAGE"),
                WechatSyncIssue("ATTACHMENT_CONFLICT", null, 42, "工作群", "2026-09-20T01:01:00Z", "PDF待关联", "PDF"),
            ),
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.WechatSync)
        advanceUntilIdle()

        assertTrue(repository.downloadedWechatAttachments.isEmpty())
        assertTrue(viewModel.uiState.value.wechatAttachmentFiles.isEmpty())
        assertEquals(2, viewModel.uiState.value.totalWechatAttachmentCount)
        assertEquals(1, viewModel.uiState.value.completedWechatAttachmentCount)
        assertEquals(1, viewModel.uiState.value.pendingWechatAttachmentCount)
    }

    @Test
    fun `首次进入微信同步页会展示仓库返回的真实完整性与缓存统计`() = runTest {
        val repository = FakeAdminRepository(
            wechatIntegrity = WechatSyncIntegrity(
                unconfirmedBatchCount = 2,
                retryTaskCount = 3,
                metadataOnlyAttachmentCount = 4,
                failedTaskCount = 5,
                status = "有缺口",
            ),
            wechatCacheStatus = WechatCacheStatusSummary(
                clientCount = 2,
                completedCount = 18,
                completedPdfCount = 6,
                pendingCount = 7,
                failedCount = 1,
                totalBytes = 4096,
            ),
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.WechatSync)
        advanceUntilIdle()

        assertEquals(4, viewModel.uiState.value.wechatSyncIntegrity.metadataOnlyAttachmentCount)
        assertEquals(5, viewModel.uiState.value.wechatSyncIntegrity.failedTaskCount)
        assertEquals(18, viewModel.uiState.value.wechatCacheStatus.completedCount)
        assertEquals(4096, viewModel.uiState.value.wechatCacheStatus.totalBytes)
    }

    @Test
    fun `缓存设备翻页只请求缓存状态且保留每页数量`() = runTest {
        val repository = FakeAdminRepository(
            wechatCacheStatus = WechatCacheStatusSummary(page = 1, pageSize = 5, totalItems = 25, totalPages = 5),
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()
        viewModel.selectTab(AdminTab.WechatSync)
        advanceUntilIdle()

        val overviewRequests = repository.wechatOverviewRequestCount
        viewModel.loadWechatCachePage(2)
        advanceUntilIdle()

        assertEquals(overviewRequests, repository.wechatOverviewRequestCount)
        assertEquals(listOf(2 to 5), repository.wechatCachePageRequests)
        assertEquals(2, viewModel.uiState.value.wechatCacheStatus.page)

        viewModel.updateWechatCachePageSize(20)
        advanceUntilIdle()

        assertEquals(listOf(2 to 5, 1 to 20), repository.wechatCachePageRequests)
        assertEquals(20, viewModel.uiState.value.wechatCacheStatus.pageSize)
    }

    @Test
    fun `新建用户时排班入口默认关闭`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectTab(AdminTab.Users)
        advanceUntilIdle()

        viewModel.createUser()

        assertTrue(!viewModel.uiState.value.userEditor!!.scheduleAccessEnabled)
        assertTrue(viewModel.uiState.value.userEditor!!.canEditProfile)
    }

    @Test
    fun `其他管理员不能进入账号管理也不能设置真实姓名和排班入口`() = runTest {
        val viewModel = createViewModel(repository = FakeAdminRepository(canManageAccounts = false), username = "manager2")
        viewModel.selectTab(AdminTab.Users)
        advanceUntilIdle()

        assertEquals(AdminTab.Dashboard, viewModel.uiState.value.tab)
        viewModel.createUser()

        assertTrue(viewModel.uiState.value.userEditor?.canEditProfile != true)
    }

    @Test
    fun `普通管理员不能进入账号管理或操作审计`() = runTest {
        val repository = FakeAdminRepository(canManageAccounts = false)
        val viewModel = createViewModel(repository = repository, username = "manager2")
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Users)
        assertEquals(AdminTab.Dashboard, viewModel.uiState.value.tab)
        viewModel.selectTab(AdminTab.Audit)
        advanceUntilIdle()

        assertEquals(AdminTab.Dashboard, viewModel.uiState.value.tab)
        assertEquals(0, repository.userListRequestCount)
        assertTrue(repository.auditOffsets.isEmpty())
    }

    @Test
    fun `主管理员可以进入账号管理与操作审计`() = runTest {
        val repository = FakeAdminRepository()
        val viewModel = createViewModel(repository = repository, username = "second-super-admin")
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Users)
        advanceUntilIdle()
        assertEquals(AdminTab.Users, viewModel.uiState.value.tab)
        assertEquals(1, repository.userListRequestCount)
        viewModel.createUser()
        assertTrue(viewModel.uiState.value.userEditor!!.canEditProfile)

        viewModel.selectTab(AdminTab.Audit)
        advanceUntilIdle()
        assertEquals(AdminTab.Audit, viewModel.uiState.value.tab)
        assertEquals(listOf(0), repository.auditOffsets)
    }

    @Test
    fun `其他管理员不能进入主管理员专属模块`() = runTest {
        val viewModel = createViewModel(repository = FakeAdminRepository(canManageAccounts = false), username = "manager2")
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.DataAccess)
        assertEquals(AdminTab.Dashboard, viewModel.uiState.value.tab)

        viewModel.selectTab(AdminTab.WechatSync)
        assertEquals(AdminTab.Dashboard, viewModel.uiState.value.tab)
    }

    @Test
    fun `普通用户不能加载管理员数据`() = runTest {
        val viewModel = createViewModel(role = "USER")

        advanceUntilIdle()

        assertEquals(AppErrorKind.PermissionDenied, viewModel.uiState.value.failure?.kind)
    }

    @Test
    fun `村民车辆缺少核验字段时不会提交仓库`() = runTest {
        val repository = FakeAdminRepository()
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Vehicles)
        advanceUntilIdle()
        viewModel.createVehicle()
        viewModel.updateVehicleEditor { it.copy(plateNumber = "新A12345") }
        viewModel.saveVehicle()

        assertEquals(0, repository.createdVehicleCount)
        assertTrue(viewModel.uiState.value.vehicleEditor?.error?.contains("姓名") == true)
    }

    @Test
    fun `其他长期通行车辆缺少单位名称时不会提交仓库`() = runTest {
        val repository = FakeAdminRepository(
            creationCapabilities = VehicleCreationCapabilities(listOf("OTHER_LONG_TERM"), false),
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Vehicles)
        advanceUntilIdle()
        viewModel.createVehicle()
        viewModel.updateVehicleEditor { it.copy(plateNumber = "新A12345") }
        viewModel.saveVehicle()

        assertEquals(0, repository.createdVehicleCount)
        assertTrue(viewModel.uiState.value.vehicleEditor?.error?.contains("单位名称") == true)
    }

    @Test
    fun `其他管理员新增档案时默认选择其他长期通行车辆`() = runTest {
        val repository = FakeAdminRepository(
            creationCapabilities = VehicleCreationCapabilities(listOf("OTHER_LONG_TERM"), false),
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Vehicles)
        advanceUntilIdle()
        viewModel.createVehicle()

        assertEquals("OTHER_LONG_TERM", viewModel.uiState.value.vehicleEditor?.category)
        assertTrue(!viewModel.uiState.value.canChangeVehicleCategory)
    }

    @Test
    fun `账号版本冲突显示刷新提示`() = runTest {
        val repository = FakeAdminRepository(updateUserFailure = HttpException(Response.error<Any>(409, "".toResponseBody())))
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Users)
        advanceUntilIdle()
        viewModel.editUser(11)
        viewModel.saveUser()
        advanceUntilIdle()

        assertEquals(AppErrorKind.Conflict, viewModel.uiState.value.failure?.kind)
    }

    @Test
    fun `车辆档案滚动加载下一页并保留真实总数`() = runTest {
        val firstVehicle = ManagedVehicleSummary(101, "新A12345", "RESIDENT", "村民车辆", "ACTIVE", 0, null)
        val secondVehicle = ManagedVehicleSummary(102, "新A12346", "RESIDENT", "村民车辆", "ACTIVE", 0, null)
        val repository = FakeAdminRepository(
            vehiclePages = listOf(listOf(firstVehicle), listOf(secondVehicle)),
            vehicleTotal = 2,
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Vehicles)
        advanceUntilIdle()
        viewModel.loadMoreVehicles()
        advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.vehicleTotalCount)
        assertEquals(listOf(firstVehicle, secondVehicle), viewModel.uiState.value.vehicles)
        assertEquals(listOf(0, 1), repository.vehicleOffsets)
    }

    @Test
    fun `车辆档案搜索会重置分页并传递车牌关键字`() = runTest {
        val repository = FakeAdminRepository()
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Vehicles)
        advanceUntilIdle()
        viewModel.updateVehicleSearchQuery("新A1")
        advanceTimeBy(250)
        advanceUntilIdle()

        assertEquals("新A1", repository.vehicleKeywords.last())
        assertEquals(0, repository.vehicleOffsets.last())
    }

    @Test
    fun `车辆状态筛选会重置分页并传递状态`() = runTest {
        val repository = FakeAdminRepository()
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Vehicles)
        advanceUntilIdle()
        viewModel.updateVehicleStatusFilter(VehicleStatusFilter.Deleted)
        advanceUntilIdle()

        assertEquals("DELETED", repository.vehicleStatuses.last())
        assertEquals(0, repository.vehicleOffsets.last())
    }

    @Test
    fun `车辆筛选遇到瞬时超时会重试并保留正常结果`() = runTest {
        val expected = ManagedVehicleSummary(301, "新A12345", "RESIDENT", "村民车辆", "ACTIVE", 0, null)
        var requests = 0
        val repository = FakeAdminRepository(
            vehiclePageProvider = { _, _, _ ->
                requests += 1
                if (requests == 1) throw SocketTimeoutException("首次筛选失败")
                ManagedVehiclePage(listOf(expected), 1)
            },
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Vehicles)
        advanceUntilIdle()

        assertEquals(2, requests)
        assertEquals(listOf(expected), viewModel.uiState.value.vehicles)
        assertEquals(null, viewModel.uiState.value.failure)
    }

    @Test
    fun `车辆筛选只展示最新请求结果且刷新期间不分页`() = runTest {
        val oldPage = CompletableDeferred<ManagedVehiclePage>()
        val filteredPage = CompletableDeferred<ManagedVehiclePage>()
        val initialVehicle = ManagedVehicleSummary(101, "新A12345", "RESIDENT", "村民车辆", "ACTIVE", 0, null)
        val blacklistedVehicle = ManagedVehicleSummary(202, "新A00001", "RESIDENT", "村民车辆", "BLACKLISTED", 0, null)
        var allRequestCount = 0
        val repository = FakeAdminRepository(
            vehiclePageProvider = { _, status, _ ->
                when (status) {
                    null -> {
                        allRequestCount += 1
                        if (allRequestCount == 1) {
                            ManagedVehiclePage(listOf(initialVehicle), 1)
                        } else {
                            withContext(NonCancellable) { oldPage.await() }
                        }
                    }
                    "BLACKLISTED" -> filteredPage.await()
                    else -> error("本测试不应请求该状态")
                }
            },
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Vehicles)
        runCurrent()
        viewModel.updateVehicleStatusFilter(VehicleStatusFilter.Blacklisted)
        runCurrent()

        assertTrue(viewModel.uiState.value.vehicles.isEmpty())
        assertTrue(viewModel.uiState.value.isVehiclePageLoading)
        viewModel.loadMoreVehicles()
        assertEquals(listOf(0, 0), repository.vehicleOffsets)

        filteredPage.complete(ManagedVehiclePage(listOf(blacklistedVehicle), 1))
        advanceUntilIdle()
        oldPage.complete(ManagedVehiclePage(listOf(initialVehicle), 1))
        advanceUntilIdle()

        assertEquals(listOf(blacklistedVehicle), viewModel.uiState.value.vehicles)
        assertEquals(1, viewModel.uiState.value.vehicleTotalCount)
        assertTrue(!viewModel.uiState.value.isVehiclePageLoading)
    }

    @Test
    fun `切入车辆页后只加载当前列表`() = runTest {
        val vehiclePage = ManagedVehiclePage(
            listOf(ManagedVehicleSummary(202, "新A22222", "RESIDENT", "村民车辆", "BLACKLISTED", 0, null)),
            1,
        )
        var requestCount = 0
        val repository = FakeAdminRepository(
            vehiclePageProvider = { _, _, _ ->
                requestCount += 1
                vehiclePage
            },
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Vehicles)
        advanceUntilIdle()

        assertEquals(vehiclePage.items, viewModel.uiState.value.vehicles)
        assertEquals(vehiclePage.total, viewModel.uiState.value.vehicleTotalCount)
        assertEquals(1, requestCount)
    }

    @Test
    fun `车辆状态变更在确认后调用统一状态接口`() = runTest {
        val repository = FakeAdminRepository()
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.requestVehicleStatusChange(
            ManagedVehicleSummary(101, "新A12345", "RESIDENT", "村民车辆", "ACTIVE", 0, null),
            "BLACKLISTED",
        )
        viewModel.confirmVehicleStatusChange()
        advanceUntilIdle()

        assertEquals(listOf("BLACKLISTED"), repository.updatedVehicleStatuses)
    }

    @Test
    fun `编辑车辆仅显示局部读取状态并保留管理页面`() = runTest {
        val detailGate = CompletableDeferred<ManagedVehicle>()
        val repository = FakeAdminRepository(vehicleDetailGate = detailGate)
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.editVehicle(101)
        runCurrent()

        assertTrue(viewModel.uiState.value.isVehicleEditorLoading)
        assertTrue(!viewModel.uiState.value.isLoading)
        detailGate.complete(ManagedVehicle(
            id = 101,
            plateNumber = "新A12345",
            normalizedPlate = "新A12345",
            category = "RESIDENT",
            categoryLabel = "村民车辆",
            status = "ACTIVE",
            version = 0,
            vehicleType = null,
            attributes = emptyMap(),
            residentProfile = null,
            longTermProfile = null,
        ))
        advanceUntilIdle()

        assertTrue(!viewModel.uiState.value.isVehicleEditorLoading)
        assertEquals("新A12345", viewModel.uiState.value.vehicleEditor?.plateNumber)
    }

    @Test
    fun `导入预览滚动加载下一页并在完整加载后停止请求`() = runTest {
        val firstRow = ManagedImportRow(201, "驻景区单位", 3, 0, "新A12345", "SCENIC_UNIT", "测试单位", "VALID", "CREATE", "PUBLISH", null, null)
        val secondRow = ManagedImportRow(202, "驻景区单位", 4, 0, "新A12346", "SCENIC_UNIT", "测试单位", "VALID", "CREATE", "PUBLISH", null, null)
        val repository = FakeAdminRepository(
            importPages = listOf(listOf(firstRow), listOf(secondRow)),
            importTotal = 2,
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.openImportBatch(1)
        advanceUntilIdle()
        viewModel.loadMoreImportRows()
        advanceUntilIdle()
        viewModel.loadMoreImportRows()
        advanceUntilIdle()

        assertEquals(listOf(0, 1), repository.importOffsets)
        assertEquals(listOf(firstRow, secondRow), viewModel.uiState.value.selectedImportBatch?.rows)
    }

    @Test
    fun `导入差异筛选会重置分页并传递筛选条件`() = runTest {
        val initialRow = ManagedImportRow(201, "驻景区单位", 3, 0, "新A12345", "SCENIC_UNIT", "测试单位", "DUPLICATE", "UPDATE", "PENDING", null, null)
        val deactivateRow = ManagedImportRow(202, "系统差异检测", 0, 0, "新A12346", "SCENIC_UNIT", "测试单位", "VALID", "DEACTIVATE", "PENDING", null, null)
        val repository = FakeAdminRepository(
            importPagesByFilter = mapOf(
                ImportRowFilter.REVIEW to listOf(listOf(initialRow)),
                ImportRowFilter.DEACTIVATE to listOf(listOf(deactivateRow)),
            ),
            importTotal = 1,
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.openImportBatch(1)
        advanceUntilIdle()
        viewModel.updateImportRowFilter(ImportRowFilter.DEACTIVATE)
        advanceUntilIdle()

        assertEquals(listOf(0, 0), repository.importOffsets)
        assertEquals(listOf(ImportRowFilter.REVIEW, ImportRowFilter.DEACTIVATE), repository.importFilters)
        assertEquals(listOf(deactivateRow), viewModel.uiState.value.selectedImportBatch?.rows)
    }

    @Test
    fun `确认导入行后会刷新并展示服务端置顶的下一条待核对记录`() = runTest {
        val confirmedRow = ManagedImportRow(201, "村民车辆", 3, 0, "新A12345", "RESIDENT", "甲", "VALID", "CREATE", "PENDING", null, null)
        val nextPendingRow = ManagedImportRow(202, "村民车辆", 4, 0, "新A12346", "RESIDENT", "乙", "VALID", "UPDATE", "PENDING", null, null)
        val processedRow = confirmedRow.copy(resolution = "PUBLISH")
        var hasResolvedFirstRow = false
        val repository = FakeAdminRepository(
            importTotal = 2,
            importPageProvider = { _, _ ->
                if (hasResolvedFirstRow) listOf(nextPendingRow, processedRow) else listOf(confirmedRow, nextPendingRow)
            },
            importResolutionHandler = { _, _ -> hasResolvedFirstRow = true },
        )
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.openImportBatch(1)
        advanceUntilIdle()
        viewModel.updateImportResolution(confirmedRow.id, "PUBLISH")
        advanceUntilIdle()

        val rows = viewModel.uiState.value.selectedImportBatch?.rows.orEmpty()
        assertEquals(nextPendingRow.id, rows.first().id)
        assertEquals("PENDING", rows.first().resolution)
        assertEquals("PUBLISH", rows.last().resolution)
        assertEquals(listOf(0, 0), repository.importOffsets.takeLast(2))
    }

    @Test
    fun `打开导入差异详情时展示仓库返回结果`() = runTest {
        val detail = ManagedImportRowDetail(
            row = ManagedImportRow(202, "系统差异检测", 0, 0, "新A12346", "SCENIC_UNIT", "测试单位", "VALID", "DEACTIVATE", "PENDING", null, null),
            sections = emptyList(),
            sourceValues = emptyList(),
        )
        val repository = FakeAdminRepository(importDetail = detail)
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.openImportBatch(1)
        advanceUntilIdle()
        viewModel.openImportRowDetail(202)
        advanceUntilIdle()

        assertEquals(detail, viewModel.uiState.value.selectedImportRowDetail)
        assertTrue(!viewModel.uiState.value.isImportDetailLoading)
    }

    @Test
    fun `审计筛选重置分页并追加下一页`() = runTest {
        val first = ManagedAuditEntry(301, "admin", "LOGIN", "AUTH", null, "SUCCESS", "2026-08-09T10:00:00Z")
        val second = ManagedAuditEntry(302, "admin", "VEHICLE_UPDATE", "VEHICLE", 9, "FAILURE", "2026-08-09T09:00:00Z")
        val repository = FakeAdminRepository(auditPages = listOf(listOf(first), listOf(second)), auditTotal = 2)
        val viewModel = createViewModel(repository = repository)
        advanceUntilIdle()

        viewModel.selectTab(AdminTab.Audit)
        advanceUntilIdle()
        viewModel.updateAuditRange(AuditRange.WEEK)
        advanceUntilIdle()
        viewModel.loadMoreAuditEntries()
        advanceUntilIdle()

        assertEquals(listOf(0, 0, 1), repository.auditOffsets)
        assertEquals(AuditRange.WEEK, repository.auditFilters.last().range)
        assertEquals(listOf(first, second), viewModel.uiState.value.auditEntries)
        assertEquals(1, viewModel.uiState.value.auditSummary.abnormalCount)
    }

    private fun createViewModel(
        repository: FakeAdminRepository = FakeAdminRepository(),
        role: String = "ADMIN",
        username: String = "admin",
    ): AdminWorkspaceViewModel = AdminWorkspaceViewModel(
        repository = repository,
        sessionProvider = FakeAdminSessionProvider(role, username),
        importFileReader = FakeAdminImportFileReader(),
    )
}

private class FakeAdminRepository(
    private val canManageAccounts: Boolean = true,
    private val updateUserFailure: Throwable? = null,
    private val vehiclePages: List<List<ManagedVehicleSummary>> = emptyList(),
    private val vehicleTotal: Int = 1,
    private val vehiclePageProvider: (suspend (String?, String?, Int) -> ManagedVehiclePage)? = null,
    private val importPages: List<List<ManagedImportRow>> = emptyList(),
    private val importPagesByFilter: Map<ImportRowFilter, List<List<ManagedImportRow>>> = emptyMap(),
    private val importPageProvider: (suspend (Int, ImportRowFilter) -> List<ManagedImportRow>)? = null,
    private val importResolutionHandler: ((Long, String) -> Unit)? = null,
    private val importTotal: Int = 0,
    private val auditPages: List<List<ManagedAuditEntry>> = emptyList(),
    private val auditTotal: Int = 0,
    private val vehicleDetailGate: CompletableDeferred<ManagedVehicle>? = null,
    private val importDetail: ManagedImportRowDetail? = null,
    private val creationCapabilities: VehicleCreationCapabilities = VehicleCreationCapabilities(
        creatableCategories = listOf("RESIDENT", "SCENIC_UNIT", "SCENIC_ENTERPRISE", "CADRE", "KANAS_TOURISM_DEVELOPMENT", "OTHER_LONG_TERM"),
        canChangeVehicleCategory = true,
    ),
    private val wechatIssues: List<WechatSyncIssue> = emptyList(),
    private val wechatIntegrity: WechatSyncIntegrity = WechatSyncIntegrity(),
    private val wechatCacheStatus: WechatCacheStatusSummary = WechatCacheStatusSummary(),
) : AdminRepository {
    var creationCapabilitiesRequestCount = 0
    var vehicleListRequestCount = 0
    var userListRequestCount = 0
    var importListRequestCount = 0
    var createdVehicleCount = 0
    val vehicleOffsets = mutableListOf<Int>()
    val vehicleKeywords = mutableListOf<String?>()
    val vehicleStatuses = mutableListOf<String?>()
    val updatedVehicleStatuses = mutableListOf<String>()
    val importOffsets = mutableListOf<Int>()
    val importFilters = mutableListOf<ImportRowFilter>()
    val auditOffsets = mutableListOf<Int>()
    val auditFilters = mutableListOf<AuditFilter>()
    val downloadedWechatAttachments = mutableListOf<Pair<Long, String>>()
    var wechatOverviewRequestCount = 0
    val wechatCachePageRequests = mutableListOf<Pair<Int, Int>>()

    private val vehicle = ManagedVehicleSummary(101, "新A12345", "RESIDENT", "村民车辆", "ACTIVE", 0, null)
    private val user = ManagedUser(11, "operator", "USER", "ACTIVE", 0, null, null)
    private val batch = ManagedImportBatchSummary(1, "测试.xlsx", "VALIDATED", 1, 1, 0, 0, 0, null, null, null)

    override suspend fun getDashboardSummary(accessToken: String) = com.jaydocoder.plateview.domain.admin.AdminDashboardSummary(
        vehicleCount = vehicleTotal,
        userCount = 1,
        importBatchCount = 1,
        isPrimaryAdministrator = canManageAccounts,
        canReadUsers = canManageAccounts,
        canReadAudit = canManageAccounts,
        showSchedulePlanner = canManageAccounts,
        showWechatSync = canManageAccounts,
        updatedAt = "2026-09-23T00:00:00Z",
        revision = 1,

    )
    override suspend fun getVehicleCreationCapabilities(accessToken: String): VehicleCreationCapabilities {
        creationCapabilitiesRequestCount += 1
        return creationCapabilities
    }

    override suspend fun listVehicles(
        accessToken: String,
        keyword: String?,
        status: String?,
        limit: Int,
        offset: Int,
    ): ManagedVehiclePage {
        vehicleListRequestCount += 1
        vehicleOffsets += offset
        vehicleKeywords += keyword
        vehicleStatuses += status
        vehiclePageProvider?.let { return it(keyword, status, offset) }
        val page = vehiclePages.getOrElse(if (offset == 0) 0 else 1) { listOf(vehicle) }
        return ManagedVehiclePage(page, vehicleTotal)
    }
    override suspend fun getVehicle(accessToken: String, vehicleId: Long): ManagedVehicle = vehicleDetailGate?.await()
        ?: error("本测试不编辑已有车辆")
    override suspend fun createVehicle(accessToken: String, command: VehicleWriteCommand): ManagedVehicle {
        createdVehicleCount += 1
        error("本测试不需要返回车辆")
    }
    override suspend fun updateVehicle(accessToken: String, vehicleId: Long, version: Int, command: VehicleWriteCommand): ManagedVehicle = error("本测试不更新车辆")
    override suspend fun updateVehicleStatus(accessToken: String, vehicleId: Long, version: Int, status: String): ManagedVehicle {
        updatedVehicleStatuses += status
        return ManagedVehicle(
            id = vehicleId,
            plateNumber = vehicle.plateNumber,
            normalizedPlate = vehicle.plateNumber,
            category = vehicle.category,
            categoryLabel = vehicle.categoryLabel,
            status = status,
            version = version + 1,
            vehicleType = vehicle.vehicleType,
            attributes = emptyMap(),
            residentProfile = null,
            longTermProfile = null,
        )
    }
    override suspend fun listUsers(accessToken: String): List<ManagedUser> {
        userListRequestCount += 1
        return listOf(user)
    }
    override suspend fun getWechatSyncStatus(accessToken: String): List<WechatSyncSource> = emptyList()
    override suspend fun getWechatSyncOverview(accessToken: String, cachePage: Int, cachePageSize: Int): WechatSyncOverview {
        wechatOverviewRequestCount += 1
        return WechatSyncOverview(
            issues = wechatIssues,
            totalAttachmentCount = 2,
            completedAttachmentCount = 1,
            pendingAttachmentCount = 1,
            integrity = wechatIntegrity,
            cacheStatus = wechatCacheStatus.copy(page = cachePage, pageSize = cachePageSize),
        )
    }
    override suspend fun getWechatCacheStatus(accessToken: String, page: Int, pageSize: Int): WechatCacheStatusSummary {
        wechatCachePageRequests += page to pageSize
        val totalPages = if (wechatCacheStatus.totalItems == 0) 0 else (wechatCacheStatus.totalItems + pageSize - 1) / pageSize
        val correctedPage = if (totalPages == 0) 1 else page.coerceIn(1, totalPages)
        return wechatCacheStatus.copy(page = correctedPage, pageSize = pageSize, totalPages = totalPages)
    }
    override suspend fun passageCandidates(accessToken: String, sourceKey: String, query: String, offset: Int) = com.jaydocoder.plateview.domain.admin.PassageCandidatePage(emptyList(), false)
    override suspend fun removePassageSender(accessToken: String, username: String) = Unit
    override suspend fun getWechatPassageSenders(accessToken: String) = emptyList<com.jaydocoder.plateview.domain.admin.WechatPassageSender>()
    override suspend fun saveWechatPassageSender(accessToken: String, sender: com.jaydocoder.plateview.domain.admin.WechatPassageSender) = Unit
    override suspend fun correctWechatWorkOrder(accessToken: String, recordId: Long, command: WorkOrderCorrectionCommand) = Unit
    override suspend fun associateWechatImage(accessToken: String, imageId: Long, recordId: Long) = Unit
    override suspend fun removeWechatImageAssociation(accessToken: String, imageId: Long) = Unit
    override suspend fun ignoreWechatImage(accessToken: String, imageId: Long) = Unit
    override suspend fun downloadWechatAttachment(
        accessToken: String,
        userId: Long,
        imageId: Long,
        variant: String,
        sha256: String?,
        sourceQuality: String,
        kind: String,
        fileName: String?,
    ): com.jaydocoder.plateview.domain.admin.CachedAdminAttachment {
        downloadedWechatAttachments += imageId to variant
        return com.jaydocoder.plateview.domain.admin.CachedAdminAttachment(kotlin.io.path.createTempFile().toFile(), variant)
    }
    override suspend fun searchWechatWorkOrders(accessToken: String, keyword: String) = emptyList<com.jaydocoder.plateview.domain.admin.WechatWorkOrderSearchItem>()
    override suspend fun createUser(accessToken: String, command: UserCreateCommand): ManagedUser = error("本测试不创建账号")
    override suspend fun updateUser(accessToken: String, userId: Long, version: Int, command: UserUpdateCommand): ManagedUser {
        updateUserFailure?.let { throw it }
        return user
    }
    override suspend fun listImportBatches(accessToken: String): List<ManagedImportBatchSummary> {
        importListRequestCount += 1
        return listOf(batch)
    }
    override suspend fun getImportBatch(
        accessToken: String,
        batchId: Long,
        limit: Int,
        offset: Int,
        filter: ImportRowFilter,
    ): ManagedImportBatch {
        importOffsets += offset
        importFilters += filter
        importPageProvider?.let { provider ->
            return importBatch(batchId, provider(offset, filter))
        }
        val pages = importPagesByFilter[filter] ?: importPages
        val page = pages.getOrElse(if (offset == 0) 0 else 1) { emptyList() }
        return importBatch(batchId, page)
    }

    private fun importBatch(batchId: Long, page: List<ManagedImportRow>) = ManagedImportBatch(
            id = batchId,
            sourceFileName = "测试导入.xlsx",
            status = "VALIDATED",
            stats = ImportBatchStats(
                totalRows = importTotal,
                newRows = importTotal,
                updateRows = 0,
                publishableRows = importTotal,
            ),
            createdAt = null,
            publishedAt = null,
            rollbackAt = null,
            rowTotal = importTotal,
            rows = page,
        )

    override suspend fun getImportRowDetail(accessToken: String, batchId: Long, rowId: Long): ManagedImportRowDetail =
        importDetail ?: error("本测试不读取导入详情")
    override suspend fun previewImport(accessToken: String, fileName: String, content: ByteArray): ManagedImportBatch = error("本测试不上传文件")
    override suspend fun updateImportResolution(accessToken: String, batchId: Long, rowId: Long, resolution: String): ManagedImportBatch {
        importResolutionHandler?.invoke(rowId, resolution) ?: error("本测试不处理导入行")
        return importBatch(batchId, emptyList())
    }
    override suspend fun publishImport(accessToken: String, batchId: Long): ManagedImportBatch = error("本测试不发布")
    override suspend fun rollbackImport(accessToken: String, batchId: Long): ManagedImportBatch = error("本测试不回滚")
    override suspend fun listAuditEntries(
        accessToken: String,
        filter: AuditFilter,
        limit: Int,
        offset: Int,
    ): ManagedAuditPage {
        auditOffsets += offset
        auditFilters += filter
        val page = auditPages.getOrElse(if (offset == 0) 0 else 1) { emptyList() }
        return ManagedAuditPage(
            items = page,
            total = auditTotal,
            summary = ManagedAuditSummary(auditTotal, auditTotal - page.count { it.resultStatus != "SUCCESS" }, page.count { it.resultStatus != "SUCCESS" }, 1),
            actors = emptyList(),
            actionTypes = emptyList(),
        )
    }
}

private class FakeAdminSessionProvider(role: String, username: String) : AuthSessionProvider {
    override val session: Flow<AuthSession?> = MutableStateFlow(
        AuthSession("测试令牌", "测试刷新令牌", username, role),
    )
    override suspend fun logout() = Unit
}

private class FakeAdminImportFileReader : AdminImportFileReader {
    override suspend fun read(uri: Uri): SelectedAdminImportFile = SelectedAdminImportFile("测试.xlsx", byteArrayOf())
}
