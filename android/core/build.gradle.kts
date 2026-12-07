plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("runWledSmoke") {
    group = "application"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.x3dled.core.cli.WledSmokeMain")
}

tasks.register<JavaExec>("runReconstruct") {
    group = "application"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.x3dled.core.cli.ReconstructMain")
}

tasks.register<JavaExec>("runAnimSmoke") {
    group = "application"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.x3dled.core.cli.AnimSmokeMain")
}
