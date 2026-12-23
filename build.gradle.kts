import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "1.9.24"
    application
}

group = "com.winktv"
version = "1.2.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

application {
    mainClass.set("com.winktv.MainKt")
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.8.1")

    implementation("org.xerial:sqlite-jdbc:3.46.1.3")
    implementation("org.json:json:20240303")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.27.1")

    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
    implementation("com.github.promeg:tinypinyin:2.0.3")
    implementation("com.github.houbb:opencc4j:1.14.0")
    implementation("com.google.zxing:core:3.3.3")

    implementation("net.java.dev.jna:jna:5.15.0")
    implementation("net.java.dev.jna:jna-platform:5.15.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}

tasks.withType<KotlinCompile>().configureEach {
    kotlinOptions {
        jvmTarget = "17"
    }
}

tasks.withType<JavaExec>().configureEach {
    systemProperty("file.encoding", "UTF-8")
    systemProperty("jna.encoding", "UTF-8")
    System.getProperty("winktv.dataDir")?.takeIf { it.isNotBlank() }?.let {
        systemProperty("winktv.dataDir", it)
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("file.encoding", "UTF-8")
    systemProperty("jna.encoding", "UTF-8")
}

tasks.jar {
    manifest {
        attributes["Implementation-Version"] = project.version.toString()
    }
}

tasks.register<Sync>("prepareAppLibs") {
    dependsOn(tasks.jar)
    from(tasks.jar.flatMap { it.archiveFile })
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("packaging/input"))
}
