package com.jaydocoder.plateview.server

import com.jaydocoder.plateview.server.admin.*
import com.jaydocoder.plateview.server.auth.PostgresTestDatabase
import com.jaydocoder.plateview.server.client.CatalogStateService
import com.jaydocoder.plateview.server.vehicle.*
import com.jaydocoder.plateview.server.workorder.*
import io.ktor.server.application.*
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.engine.*
import io.ktor.server.netty.Netty
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.io.File
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Test

class CatalogSyncLatencyFixtureTest {
    @Test fun 三目录提交与可见增量一致() {
        val db = PostgresTestDatabase.start()
        val ds = db.dataSource()
        val password = UUID.randomUUID().toString()
        val port = System.getenv("LATENCY_PORT")?.toInt() ?: 0
        val control = System.getenv("LATENCY_CONTROL_DIR")?.let(::File)
        check(port == 0 || (port in 1024..65535 && control?.isDirectory == true))
        val dual = port != 0 && System.getenv("LATENCY_MODE") == "dual"
        val env = applicationEnvironment {
            config = MapApplicationConfig(
                "database.jdbcUrl" to db.jdbcUrl, "database.username" to db.username,
                "database.password" to db.password, "database.migrateOnStart" to "true",
                "auth.jwtSecret" to UUID.randomUUID().toString(), "auth.initialAdminPassword" to password,
                "auth.initialAdminUsername" to "latency", "auth.accessTokenMinutes" to "180",
                "auth.refreshTokenDays" to "1",
                "catalog.listenerEnabled" to dual.toString(), "catalog.sseEnabled" to dual.toString(),
            )
        }
        val admin = AdminManagementService(ds)
        val orders = WorkOrderService(ds)
        val vehicles = VehicleQueryService(ds)
        var actor = 0L
        fun state() = CatalogStateService(ds).state(actor)
        fun write(kind: String, n: Int): Long {
            require(n in 1..99999)
            val plate = "新H$n".replace("H$n", "H${n.toString().padStart(5, '0')}")
            val before = state()
            if (kind == "vehicle") {
                val row = admin.createVehicle(AdminVehicleCommand(plate, VehicleCategory.CADRE, null,
                    AdminVehicleStatus.ACTIVE, kotlinx.serialization.json.JsonObject(emptyMap()), null, null), actor)
                val target = state().vehicleRevision
                check(target > before.vehicleRevision)
                if (before.vehicleRevision > 0) {
                    val page = vehicles.changes(vehicles.accessScope(actor), before.vehicleRevision, Long.MAX_VALUE, target, 200)
                    check(page.items.single().entityId == row.id)
                }
                return row.id
            }
            require(kind == "order" || kind == "chat")
            val content = if (kind == "order") "【单号】${1000000+n}\n【车号】$plate\n【时间】2026年9月15日\n【人数】2" else "$plate 合成测试"
            val msg = WorkOrderIncomingMessage("合成$n", "sender$n", null, "合成", content,
                Instant.now(), n.toString(16).padStart(64, '0'))
            orders.ingest(WorkOrderMessageBatch(null, null, "44367002464@chatroom", "票务中心工作群",
                0, "", null, null, null, null, listOf(msg)))
            val after = state()
            if (kind == "order") {
                check(after.workOrderRevision > before.workOrderRevision)
                val id = orders.search(plate).single().id
                if (before.workOrderRevision > 0) check(orders.changes(before.workOrderRevision, Long.MAX_VALUE,
                    after.workOrderRevision, 200).records.single().id == id)
                return id
            }
            check(after.wechatMessageRevision > before.wechatMessageRevision)
            val id = orders.searchMessages(plate, 0, 10).records.single().id
            if (before.wechatMessageRevision > 0) check(orders.messageChanges(before.wechatMessageRevision, Long.MAX_VALUE,
                after.wechatMessageRevision, 200).records.single().id == id)
            return id
        }
        val server = embeddedServer(Netty, environment = env, configure = {
            connector { host = "127.0.0.1"; this.port = port }
        }) {
            module()
            if (port != 0) routing {
                post("/fixture/start") { call.respondText(password) }
                post("/fixture/{kind}/{n}") {
                    call.respondText(write(call.parameters["kind"]!!, call.parameters["n"]!!.toInt()).toString())
                }
            }
        }.start(wait = false)
        try {
            if (port != 0) ds.connection.use { c -> c.prepareStatement(
                "UPDATE client_runtime_policy SET active_api_base_url=?, active_update_base_url=?, previous_api_base_url=NULL, previous_update_base_url=NULL",
            ).use { statement ->
                statement.setString(1, "http://127.0.0.1:$port/")
                statement.setString(2, "http://127.0.0.1:$port/updates/")
                check(statement.executeUpdate() == 1)
            } }
            actor = ds.connection.use { c -> c.createStatement().use { s ->
                s.executeQuery("SELECT id FROM users WHERE username='latency'").use { check(it.next()); it.getLong(1) }
            } }
            write("vehicle", 1); write("order", 2); write("chat", 3)
            val id = write("vehicle", 4); write("order", 5); write("chat", 6)
            val old = state()
            orders.savePassageSender(WechatPassageSender("sender6", "合成", "合成别名", true))
            val target = state().wechatMessageRevision
            check(target > old.wechatMessageRevision)
            check(orders.messageChanges(old.wechatMessageRevision, Long.MAX_VALUE, target, 200).records.single().passageSenderAlias == "合成别名")
            admin.updateVehicleStatus(id, AdminVehicleStatus.DELETED, admin.getVehicle(id, actor).version, actor)
            val end = state().vehicleRevision
            check(end > old.vehicleRevision)
            val item = vehicles.changes(vehicles.accessScope(actor), old.vehicleRevision, Long.MAX_VALUE, end, 200).items.single()
            check(item.entityId == id && item.record == null)
            if (port != 0) {
                check(File(control!!, "ready").createNewFile())
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.HOURS.toNanos(8)
                while (!File(control, "stop").exists() && System.nanoTime() < deadline) Thread.sleep(250)
            }
        } finally { server.stop(100, 1000) }
    }
}
