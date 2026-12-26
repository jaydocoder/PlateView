package com.jaydocoder.plateview.server.infrastructure.database

import java.sql.Connection
import javax.sql.DataSource
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL

internal object JooqConfiguration {
    fun dsl(dataSource: DataSource): DSLContext = DSL.using(dataSource, SQLDialect.POSTGRES)
    fun dsl(connection: Connection): DSLContext = DSL.using(connection, SQLDialect.POSTGRES)

    /**
     * 在共享 JDBC 连接上执行事务块：与手写 `autoCommit = false` + `commit/rollback`
     * 语义等价，但统一收敛到 jOOQ 侧的事务边界，避免各 Service 各写一套。
     *
     * 说明：jOOQ 的 `dsl.transaction {}` 会通过 ConnectionProvider 自行获取/释放连接，
     * 与现有「共享同一 JDBC Connection、在其上构造 DSLContext」的模式不兼容，
     * 因此这里保留 JDBC 连接生命周期控制，仅把事务边界抽成公共实现。
     */
    fun <T> transaction(dataSource: DataSource, block: (Connection) -> T): T =
        dataSource.connection.use { connection -> transaction(connection, block) }

    /**
     * 可重复读事务：与 [transaction] 相同，额外把隔离级别固定为 REPEATABLE READ，
     * 并在块结束后恢复原隔离级别，避免连接归还连接池时把隔离级别带给后续使用者。
     */
    fun <T> repeatableRead(dataSource: DataSource, block: (Connection) -> T): T =
        dataSource.connection.use { connection -> repeatableRead(connection, block) }

    fun <T> repeatableRead(connection: Connection, block: (Connection) -> T): T {
        val originalIsolation = connection.transactionIsolation
        connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        try {
            return transaction(connection, block)
        } finally {
            runCatching { connection.transactionIsolation = originalIsolation }
        }
    }

    fun <T> transaction(connection: Connection, block: (Connection) -> T): T {
        val originalAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            return block(connection).also { connection.commit() }
        } catch (throwable: Throwable) {
            runCatching { connection.rollback() }
            throw throwable
        } finally {
            runCatching { connection.autoCommit = originalAutoCommit }
        }
    }
}
