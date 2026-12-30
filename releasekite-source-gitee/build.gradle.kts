plugins {
    alias(libs.plugins.kotlin.jvm)
}

// 可选纯 JVM Gitee Release 源模块；不进入默认 releasekite-core。
apply(from = rootProject.file("gradle/publishing.gradle.kts"))

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":releasekite-core"))
    implementation(libs.kotlinx.serialization.json)

    testImplementation(testFixtures(project(":releasekite-core")))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
