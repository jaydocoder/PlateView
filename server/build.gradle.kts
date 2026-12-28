plugins {
    kotlin("jvm") version "2.1.21"
    kotlin("plugin.serialization") version "2.1.21"
    id("io.ktor.plugin") version "3.1.3"
}

group = "com.jaydocoder.plateview"
version = "0.1.0"

application {
    mainClass.set("io.ktor.server.netty.EngineMain")
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.flywaydb:flyway-core:11.7.2")
    implementation("org.flywaydb:flyway-database-postgresql:11.7.2")
    implementation("org.postgresql:postgresql:42.7.5")
    implementation("com.zaxxer:HikariCP:6.3.0")
    implementation("io.ktor:ktor-server-core-jvm:3.1.3")
    implementation("io.ktor:ktor-server-call-id-jvm:3.1.3")
    implementation("io.ktor:ktor-server-auth-jvm:3.1.3")
    implementation("io.ktor:ktor-server-auth-jwt-jvm:3.1.3")
    implementation("io.ktor:ktor-server-netty-jvm:3.1.3")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:3.1.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:3.1.3")
    implementation("io.ktor:ktor-server-call-logging-jvm:3.1.3")
    implementation("io.ktor:ktor-server-status-pages-jvm:3.1.3")
    implementation("io.ktor:ktor-server-partial-content-jvm:3.1.3")
    implementation("io.ktor:ktor-server-sse-jvm:3.1.3")
    implementation("ch.qos.logback:logback-classic:1.5.18")
    implementation("net.logstash.logback:logstash-logback-encoder:8.1")
    implementation("org.mindrot:jbcrypt:0.4")
    implementation("io.github.smiley4:ktor-swagger-ui:4.1.7")
    implementation("org.apache.poi:poi-ooxml:5.3.0")
    implementation("org.jooq:jooq:3.19.18")
    implementation("io.sentry:sentry:8.56.0")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host-jvm:3.1.3")
}

val jooqCodegen by configurations.creating
dependencies.add(jooqCodegen.name, "org.jooq:jooq-codegen:3.19.18")
dependencies.add(jooqCodegen.name, "org.postgresql:postgresql:42.7.5")

tasks.test {
    useJUnitPlatform()
}

// jOOQ 生成的 Table 类（server/src/main/java/com/jaydocoder/plateview/server/jooq）
// 是编译必需的源码，已纳入版本控制。修改数据库迁移后执行 infra/jooq-codegen.sh 重新生成并提交。
// 这里只校验生成物是否存在，缺失时给出可执行的修复提示，避免出现难以定位的编译错误。
val verifyJooqGeneratedSources = tasks.register("verifyJooqGeneratedSources") {
    group = "verification"
    description = "校验 jOOQ 生成的 Table 类已存在于 src/main/java"
    doFirst {
        val tablesDir = layout.projectDirectory.dir("src/main/java/com/jaydocoder/plateview/server/jooq/tables").asFile
        if (!tablesDir.isDirectory || tablesDir.listFiles { file -> file.name.endsWith(".java") }?.isEmpty() != false) {
            throw GradleException("缺少 jOOQ 生成源码，请先在仓库根目录执行 bash infra/jooq-codegen.sh")
        }
    }
}

tasks.named("compileJava") { dependsOn(verifyJooqGeneratedSources) }
tasks.named("compileKotlin") { dependsOn(verifyJooqGeneratedSources) }

tasks.register<JavaExec>("jooqCodegen") {
    group = "build"
    description = "Generate jOOQ sources from an isolated migrated PostgreSQL schema"
    classpath = jooqCodegen
    mainClass.set("org.jooq.codegen.GenerationTool")
    doFirst {
        val required = listOf("JOOQ_DB_URL", "JOOQ_DB_USER", "JOOQ_DB_PASSWORD")
        val missing = required.filter { System.getenv(it).isNullOrBlank() }
        if (missing.isNotEmpty()) throw GradleException("jooqCodegen requires isolated database env: ${missing.joinToString()}")
        val generatedConfig = layout.buildDirectory.file("jooq-codegen.runtime.xml").get().asFile
        val xml = file("jooq-codegen.xml").readText()
            .replace("\${env.JOOQ_DB_URL}", System.getenv("JOOQ_DB_URL"))
            .replace("\${env.JOOQ_DB_USER}", System.getenv("JOOQ_DB_USER"))
            .replace("\${env.JOOQ_DB_PASSWORD}", System.getenv("JOOQ_DB_PASSWORD"))
        generatedConfig.parentFile.mkdirs()
        generatedConfig.writeText(xml)
        args(generatedConfig.absolutePath)
    }
}
