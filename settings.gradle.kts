pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "MuYunDatabase"

include(":muyun-database-core")
include(":muyun-database-core-json-jackson")
include(":muyun-database-jdbi")
include(":muyun-database-spring-boot-starter")
include(":muyun-database-quarkus")
include(":muyun-database-quarkus-deployment")
include(":muyun-database-quarkus-integration-test")
include(":muyun-database-test")
include(":flyway-upgrade-sample")
project(":flyway-upgrade-sample").projectDir = file("samples/flyway-upgrade")
