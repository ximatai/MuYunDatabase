plugins {
    application
}

application {
    mainClass.set("net.ximatai.muyun.database.samples.upgrade.CustomerUpgrade")
}

dependencies {
    implementation(project(":muyun-database-jdbi"))
    implementation("org.flywaydb:flyway-core:11.20.3")
    runtimeOnly("org.flywaydb:flyway-database-postgresql:11.20.3")
    runtimeOnly("org.flywaydb:flyway-mysql:11.20.3")
    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.mysql)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.bundles.testcontainers.all)
}
