plugins {
    alias(libs.plugins.kotlin.jvm)
}

// 可选纯 JVM Gitea Release 源模块；不进入默认 releasekite-core。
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
    // 复用 core 的 Mock HTTPS 测试基础设施，不复制自签证书测试代码。
    sourceSets["test"].kotlin.srcDir("../releasekite-core/src/test/kotlin/io/github/releasekite/core/testing")
}

dependencies {
    api(project(":releasekite-core"))
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
