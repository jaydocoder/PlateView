package com.jaydocoder.plateview.data.cache

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.sqlcipher.database.SQLiteDatabase
import net.sqlcipher.database.SupportFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VehicleCacheDatabaseTest {
    @get:Rule
    val migrationHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        VehicleCacheDatabase::class.java,
    )

    private lateinit var database: VehicleCacheDatabase
    private val userId = 101L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        SQLiteDatabase.loadLibs(context)
        database = Room.inMemoryDatabaseBuilder(context, VehicleCacheDatabase::class.java)
            .openHelperFactory(SupportFactory(VehicleCachePassphrase(context).getOrCreate()))
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun 完整快照优先返回村民车辆再按车牌匹配排序() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(
            listOf(
                snapshot(11, 1, "新A12345", "SCENIC_UNIT"),
                snapshot(11, 2, "新A12399", "RESIDENT"),
                snapshot(11, 3, "新B12345", "RESIDENT"),
            ),
        )
        dao.promoteGeneration(userId, 11, 7, 100, 100)

        val result = dao.searchCandidates(userId, "A123", 20)

        assertEquals(listOf(2L, 1L), result.map { it.vehicleId })
    }

    @Test
    fun 切换快照代次后旧数据不再可见() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(listOf(snapshot(11, 1, "新A12345")))
        dao.promoteGeneration(userId, 11, 1, 100, 100)
        dao.insertSnapshots(listOf(snapshot(12, 2, "新A54321")))

        dao.promoteGeneration(userId, 12, 2, 200, 200)

        assertEquals(null, dao.getDetail(userId, 1))
        assertEquals(2L, dao.getDetail(userId, 2)?.vehicleId)
        assertEquals(2L, dao.getCatalogState(userId)?.catalogVersion)
    }

    @Test
    fun 清除快照会删除目录状态和车辆资料() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(listOf(snapshot(11, 1, "新A12345")))
        dao.promoteGeneration(userId, 11, 1, 100, 100)

        dao.clearSnapshot(userId)

        assertEquals(null, dao.getCatalogState(userId))
        assertEquals(null, dao.getDetail(userId, 1))
    }

    @Test
    fun 备注内容可在离线快照中模糊匹配() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(
            listOf(
                snapshot(
                    generation = 11,
                    vehicleId = 1,
                    plateNumber = "新A12345",
                    searchableText = "新A12345 专项通行保障车辆",
                ),
            ),
        )
        dao.promoteGeneration(userId, 11, 7, 100, 100)

        val result = dao.searchCandidates(userId, "保障", 20)

        assertEquals(listOf(1L), result.map { it.vehicleId })
    }

    @Test
    fun 已删除车辆不会从遗留本地快照中被搜索或读取详情() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(listOf(snapshot(11, 1, "新A12345", status = "DELETED")))
        dao.promoteGeneration(userId, 11, 7, 100, 100)

        assertEquals(emptyList<Long>(), dao.searchCandidates(userId, "A123", 20).map { it.vehicleId })
        assertEquals(null, dao.getDetail(userId, 1))
    }

    @Test
    fun 本地快照会持久化档案中的号牌颜色() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(listOf(snapshot(11, 1, "新A12345", plateColor = "黄色")))
        dao.promoteGeneration(userId, 11, 7, 100, 100)

        assertEquals("黄色", dao.searchCandidates(userId, "A123", 20).single().plateColor)
    }

    @Test
    fun 本地快照会持久化详情访问权限标记() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(listOf(snapshot(11, 1, "新H12345", detailAccessible = false)))
        dao.promoteGeneration(userId, 11, 7, 100, 100)

        assertEquals(false, dao.searchCandidates(userId, "H123", 20).single().detailAccessible)
        assertEquals(false, dao.getDetail(userId, 1)?.detailAccessible)
    }

    @Test
    fun 车辆缓存从版本八迁移后旧记录默认允许访问详情() {
        migrationHelper.createDatabase("vehicle-cache-migration-8-9", 8).apply {
            execSQL(
                "INSERT INTO vehicle_snapshot_cache(userId, generation, vehicleId, plateNumber, normalizedPlate, category, categoryLabel, organizationName, plateColor, status, searchableText, detailJson) VALUES (101, 11, 1, '新H12345', '新H12345', 'RESIDENT', '村民车辆', NULL, NULL, 'ACTIVE', '新H12345', '{}')",
            )
            close()
        }

        migrationHelper.runMigrationsAndValidate(
            "vehicle-cache-migration-8-9",
            9,
            true,
            VehicleCacheDatabase.MIGRATION_8_9,
        ).use { migrated ->
            migrated.query("SELECT detailAccessible FROM vehicle_snapshot_cache WHERE vehicleId = 1").use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
        }
    }

    @Test
    fun V7迁移清空旧快照以重新同步号牌颜色() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(listOf(snapshot(11, 1, "新H13032")))
        dao.promoteGeneration(userId, 11, 7, 100, 100)

        VehicleCacheDatabase.MIGRATION_6_7.migrate(database.openHelper.writableDatabase)

        assertEquals(null, dao.getCatalogState(userId))
        assertEquals(null, dao.getDetail(userId, 1))
    }

    @Test
    fun 增量事务原子更新删除并推进目录版本() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(listOf(snapshot(11, 1, "新A12345"), snapshot(11, 2, "新A54321")))
        dao.promoteGeneration(userId, 11, 7, 100, 100)

        dao.applyChanges(
            userId = userId,
            generation = 11,
            upserts = listOf(snapshot(11, 3, "新A99999")),
            removals = listOf(1),
            catalogVersion = 11,
            checkedAtEpochMillis = 200,
            updatedAtEpochMillis = 200,
        )

        assertEquals(null, dao.getDetail(userId, 1))
        assertEquals(2L, dao.getDetail(userId, 2)?.vehicleId)
        assertEquals(3L, dao.getDetail(userId, 3)?.vehicleId)
        assertEquals(11L, dao.getCatalogState(userId)?.catalogVersion)
    }

    @Test
    fun 不同账号的车辆快照完全隔离() = runBlocking {
        val dao = database.vehicleCacheDao()
        dao.insertSnapshots(listOf(snapshot(11, 1, "新A12345", ownerUserId = 101), snapshot(21, 2, "新B54321", ownerUserId = 202)))
        dao.promoteGeneration(101, 11, 7, 100, 100)
        dao.promoteGeneration(202, 21, 9, 100, 100)

        assertEquals(listOf(1L), dao.searchCandidates(101, "新", 20).map { it.vehicleId })
        assertEquals(listOf(2L), dao.searchCandidates(202, "新", 20).map { it.vehicleId })

        dao.clearSnapshot(101)

        assertEquals(emptyList<Long>(), dao.searchCandidates(101, "新", 20).map { it.vehicleId })
        assertEquals(2L, dao.getDetail(202, 2)?.vehicleId)
    }

    @Test
    fun 搜索索引回填更新和代次切换均不泄露其他快照() = runBlocking {
        val dao = database.vehicleCacheDao()
        val index = VehicleSearchIndex(database)
        val row = snapshot(11, 1, "新A12345", searchableText = "专项通行保障车辆")
        dao.insertSnapshots(listOf(row, row.copy(userId = 202)))
        dao.promoteGeneration(userId, 11, 1, 1, 1)
        dao.promoteGeneration(202, 11, 1, 1, 1)
        dao.insertSnapshots(listOf(row.copy(generation = 12, vehicleId = 2)))
        assertEquals(listOf(1L), index.search(userId, "通行保障", 8).map { it.id })
        assertEquals(listOf(1L), dao.searchSummaries(VehicleSearchIndex.query(userId, "通行保障", 8, true)).map { it.id })
        assertEquals(listOf(1L), index.search(userId, "新A12", 8).map { it.id })
        dao.insertSnapshots(listOf(row.copy(searchableText = "新的单位")))
        assertEquals(emptyList<Long>(), index.search(userId, "通行保障", 8).map { it.id })
        assertEquals(listOf(1L), index.search(userId, "单位", 8).map { it.id })
        dao.promoteGeneration(userId, 12, 2, 2, 2)
        assertEquals(listOf(2L), index.search(userId, "通行保障", 8).map { it.id })
        assertEquals(listOf(2L), dao.searchSummaries(VehicleSearchIndex.query(userId, "通行保障", 8, false)).map { it.id })
        dao.clearSnapshot(userId)
        assertEquals(emptyList<Long>(), index.search(userId, "通行保障", 8).map { it.id })
    }

    @Test
    fun 一万辆合成车辆全文查询与旧路径对照() = runBlocking {
        val dao = database.vehicleCacheDao()
        for (start in 1..10_000 step 250) {
            dao.insertSnapshots((start until start + 250).map { id ->
                val plate = "新A${id.toString().padStart(5, '0')}"
                snapshot(11, id.toLong(), plate, searchableText = "$plate 单位$id ${if (id % 1000 == 0) "专项保障" else "一般通行"}")
            })
        }
        dao.promoteGeneration(userId, 11, 7, 1, 1)
        val index = VehicleSearchIndex(database)
        val keyword = "专项保障"
        val expected = dao.searchCandidates(userId, keyword, 8).map { it.vehicleId }
        assertEquals(8, expected.size)
        assertEquals(expected, index.search(userId, keyword, 8).map { it.id })
        val old = mutableListOf<Long>()
        val optimized = mutableListOf<Long>()
        repeat(31) { round ->
            suspend fun measure(indexed: Boolean) {
                val start = System.nanoTime()
                val ids = if (indexed) index.search(userId, keyword, 8).map { it.id }
                    else dao.searchCandidates(userId, keyword, 8).map { it.vehicleId }
                val elapsed = (System.nanoTime() - start) / 1000
                assertEquals(expected, ids)
                (if (indexed) optimized else old).add(elapsed)
            }
            measure(round % 2 == 0)
            measure(round % 2 != 0)
        }
        android.util.Log.i("PlateViewSearchBench", "vehicles=10000 runs=31 legacyP50us=${old.sorted()[15]} legacyP95us=${old.sorted()[29]} optimizedP50us=${optimized.sorted()[15]} optimizedP95us=${optimized.sorted()[29]}")
        Unit
    }

    private fun snapshot(
        generation: Long,
        vehicleId: Long,
        plateNumber: String,
        category: String = "RESIDENT",
        searchableText: String = plateNumber,
        status: String = "ACTIVE",
        plateColor: String? = null,
        ownerUserId: Long = userId,
        detailAccessible: Boolean = true,
    ): VehicleSnapshotCacheEntity =
        VehicleSnapshotCacheEntity(
            userId = ownerUserId,
            generation = generation,
            vehicleId = vehicleId,
            plateNumber = plateNumber,
            normalizedPlate = plateNumber,
            category = category,
            categoryLabel = if (category == "RESIDENT") "村民车辆" else "驻景区单位车辆",
            organizationName = null,
            plateColor = plateColor,
            status = status,
            searchableText = searchableText,
            detailJson = "{}",
            detailAccessible = detailAccessible,
        )
}
