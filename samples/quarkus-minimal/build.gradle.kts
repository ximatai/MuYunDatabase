buildscript {
    dependencies {
        val catalog = project.extensions.getByType<VersionCatalogsExtension>().named("libs")
        classpath(platform(catalog.findLibrary("jackson-bom").orElseThrow()))
    }
}

plugins {
    java
    id("io.quarkus") version "3.40.1.2"
}

group = "net.ximatai.muyun.database.samples"
version = "0.0.1-SNAPSHOT"

allprojects {
    group = "net.ximatai.muyun.database"
    version = "3.26.25"
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

dependencies {
    implementation(enforcedPlatform("io.quarkus.platform:quarkus-bom:3.40.1.2"))
    implementation("io.quarkus:quarkus-rest")
    implementation("io.quarkus:quarkus-jdbc-h2")
    if (providers.gradleProperty("muyun.consumer.repository").isPresent) {
        val databaseVersion = providers.gradleProperty("muyun.consumer.version").get()
        implementation("net.ximatai.muyun.database:muyun-database-quarkus:$databaseVersion")
    } else {
        implementation(project(":muyun-database-quarkus"))
    }
}

tasks.test {
    useJUnitPlatform()
}
