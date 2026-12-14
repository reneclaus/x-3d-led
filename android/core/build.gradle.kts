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
    // Dense linear algebra (SVD, eigen, Cholesky) for the colour-scan SfM.
    implementation(libs.ejml.ddense)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    // AnimationEngineTest and ColorCodePatternTest use JUnit 4 annotations; without the
    // vintage engine the JUnit Platform silently skips them.
    testImplementation(libs.junit4)
    testRuntimeOnly(libs.junit5.vintage)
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

tasks.register<JavaExec>("runAnimSmoke") {
    group = "application"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.x3dled.core.cli.AnimSmokeMain")
}

tasks.register<JavaExec>("runFlashlightReplay") {
    group = "application"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.x3dled.core.cli.FlashlightReplayMain")
    maxHeapSize = "2g"
}

tasks.register<JavaExec>("runFlashlight2Sim") {
    group = "application"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.x3dled.core.cli.Flashlight2SimMain")
    maxHeapSize = "2g"
}

tasks.register<JavaExec>("runFlashlight2Replay") {
    group = "application"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.x3dled.core.cli.Flashlight2ReplayMain")
    maxHeapSize = "2g"
}

tasks.register<JavaExec>("runFlashlight2Scan") {
    group = "application"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.x3dled.core.cli.Flashlight2ScanMain")
    maxHeapSize = "3g"
}

tasks.register<JavaExec>("runColorScan") {
    group = "application"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.x3dled.core.cli.ColorScanMain")
    maxHeapSize = "3g"
    // e.g. -PcsJvmArgs="-XX:StartFlightRecording=filename=cs.jfr,settings=profile" for profiling
    (findProperty("csJvmArgs") as String?)?.let { jvmArgs(it.split(" ")) }
}
