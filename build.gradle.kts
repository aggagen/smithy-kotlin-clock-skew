plugins {
    kotlin("jvm") version "2.4.21"
    application
}

repositories {
    mavenCentral()
}

// Override with -PawsSdkKotlinVersion=<version> to test another release.
val awsSdkKotlinVersion: String = findProperty("awsSdkKotlinVersion")?.toString() ?: "1.9.51"

dependencies {
    implementation("aws.sdk.kotlin:dynamodb:$awsSdkKotlinVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.17")
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("ReproKt")
}

tasks.named<JavaExec>("run") {
    if (project.hasProperty("verbose")) {
        systemProperty("org.slf4j.simpleLogger.log.aws.smithy.kotlin.runtime.awsprotocol.ClockSkewInterceptor", "warn")
    }
}
