// ReleaseKite 根工程：插件按模块应用；这里只做公共任务与 JitPack 兼容入口。
//
// 显式使用与 Kotlin 2.4 元数据兼容的 R8（AGP 8.13 自带的 R8 在 release 构建时会打印
// “kotlin metadata 解析失败”警告；与 ZhiBox 相同的版本组合通过该 classpath 覆盖 R8，
// 让 R8 版本与 Kotlin 2.4 metadata 对齐）。storage.googleapis 仅用于该 group 的兜底。
buildscript {
    repositories {
        google()
        maven("https://storage.googleapis.com/r8-releases/raw") {
            content { includeGroup("com.android.tools") }
        }
        mavenCentral()
    }
    dependencies {
        classpath("com.android.tools:r8:9.1.29")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    // Central Portal 聚合发布（社区插件，仅在 Maven Central 发布任务中使用）。
    id("com.gradleup.nmcp.aggregation") version "1.6.2"
    id("com.gradleup.nmcp") version "1.6.2" apply false
}

// 项目 group/version 作为 publication 与模块间 POM 依赖的统一来源；默认 GROUP 为
// com.github.IAmKings.ReleaseKite（JitPack/GitHub Packages），Maven Central 使用
// -PGROUP=io.github.iamkings 时五个模块的 POM 依赖坐标也必须随之切换。
val releaseGroup = providers.gradleProperty("GROUP").get()
val releaseVersion = providers.gradleProperty("VERSION_NAME").get()
allprojects {
    group = releaseGroup
    version = releaseVersion
}

val centralPublishingType =
    providers.gradleProperty("MAVEN_CENTRAL_PUBLISHING_TYPE").orNull ?: "AUTOMATIC"
nmcpAggregation {
    // 根工程 ReleaseKite 与模块 :releasekite 仅大小写不同；根工程不下属任何 publication，
    // 允许重名避免 nmcp 的大小写不敏感校验误伤聚合解析。
    allowDuplicateProjectNames.set(true)
    centralPortal {
        username = providers.environmentVariable("MAVEN_CENTRAL_USERNAME").orNull ?: ""
        password = providers.environmentVariable("MAVEN_CENTRAL_PASSWORD").orNull ?: ""
        publishingType = centralPublishingType
        validationTimeout = java.time.Duration.ofMinutes(30)
        // nmcp 禁止 USER_MANAGED 同时设置 publishingTimeout（验证后等待人工发布）；
        // 仅 AUTOMATIC 等待验证并自动发布时设置发布超时。
        if (centralPublishingType == "AUTOMATIC") {
            publishingTimeout = java.time.Duration.ofMinutes(30)
        }
    }
}

dependencies {
    nmcpAggregation(project(":releasekite-core"))
    nmcpAggregation(project(":releasekite"))
    nmcpAggregation(project(":releasekite-compose"))
    nmcpAggregation(project(":releasekite-source-gitea"))
    nmcpAggregation(project(":releasekite-source-gitee"))
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed", "skipped")
        showStackTraces = true
    }
}

// JitPack 默认执行 `./gradlew install`；maven-publish 只注册 publishToMavenLocal。
// 根 install 聚合五个发布模块，保证 JitPack 能拿到 AAR/JAR 与 POM。
tasks.register("install") {
    group = "publishing"
    description = "JitPack entrypoint: publish all library modules to the local Maven repository."
    dependsOn(
        ":releasekite-core:publishToMavenLocal",
        ":releasekite:publishToMavenLocal",
        ":releasekite-compose:publishToMavenLocal",
        ":releasekite-source-gitea:publishToMavenLocal",
        ":releasekite-source-gitee:publishToMavenLocal",
    )
}
