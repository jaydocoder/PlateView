package com.jaydocoder.plateview.server

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import javax.sql.DataSource

/** 只在测试中统计 JDBC 边界；批执行计为一次调用，不等同于一条服务端语句。 */
internal class QueryProbe(
    private val source: DataSource,
    private val onSyntheticSql: ((String) -> Unit)? = null,
) : DataSource by source {
    class Sample {
        var borrows = 0
        var waitNs = 0L
        var executions = 0
        var batches = 0
        var sqlNs = 0L
    }

    private val active = ThreadLocal<Sample>()
    fun <T> measure(block: () -> T): Pair<T, Sample> {
        val sample = Sample()
        check(active.get() == null)
        active.set(sample)
        return try { block() to sample } finally { active.remove() }
    }

    override fun getConnection(): Connection {
        val sample = active.get() ?: return source.connection
        val start = System.nanoTime()
        val actual = try { source.connection } finally {
            sample.borrows++
            sample.waitNs += System.nanoTime() - start
        }
        return wrap(Connection::class.java) { method, args ->
            val result = invoke(actual, method, args)
            when {
                result is PreparedStatement && method.name == "prepareStatement" -> statement(PreparedStatement::class.java, result, sample)
                result is Statement && method.name == "createStatement" -> statement(Statement::class.java, result, sample)
                else -> result
            }
        }
    }

    private fun <T : Statement> statement(type: Class<T>, target: T, sample: Sample): T = wrap(type) { method, args ->
        if (onSyntheticSql != null && target is PreparedStatement &&
            (method.name == "addBatch" || (method.name.startsWith("execute") && !method.name.endsWith("Batch")))) {
            onSyntheticSql.invoke(target.unwrap(PreparedStatement::class.java).toString())
        }
        if (!method.name.startsWith("execute")) invoke(target, method, args)
        else {
            val start = System.nanoTime()
            sample.executions++
            if (method.name.endsWith("Batch")) sample.batches++
            try { invoke(target, method, args) } finally { sample.sqlNs += System.nanoTime() - start }
        }
    }

    private fun <T> wrap(type: Class<T>, block: (Method, Array<out Any?>) -> Any?): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            block(method, args ?: emptyArray())
        })

    private fun invoke(target: Any, method: Method, args: Array<out Any?>): Any? =
        try { method.invoke(target, *args) } catch (error: InvocationTargetException) { throw error.targetException }
}
