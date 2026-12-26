package com.jaydocoder.plateview.server.auth

import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.jooq.tables.Users.USERS
import java.sql.Connection
import org.jooq.impl.DSL

internal fun Connection.isPrimaryAdministrator(actorId: Long): Boolean =
    JooqConfiguration.dsl(this).selectOne()
        .from(USERS)
        .where(DSL.field("id").eq(actorId).and(DSL.field("status").eq("ACTIVE")))
        .fetchOne() != null
