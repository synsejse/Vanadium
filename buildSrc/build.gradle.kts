import java.util.Properties

plugins {
    `kotlin-dsl`
}

repositories {
    maven("https://maven.fabricmc.net/")
    gradlePluginPortal()
    mavenCentral()
}

val versions = Properties().apply {
    file("../gradle.properties").inputStream().use { load(it) }
}

dependencies {
    implementation("net.fabricmc:fabric-loom:${versions.getProperty("loom_version")}")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    // serial: Gradle never serializes the tasks and actions themselves.
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED")
}
