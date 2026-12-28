pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

rootProject.name = "netonapi-backend"

// 框架默认用 Maven Central，neton-ai 0.4.0 由 netonapi.aiSource 选择锁定的本地源码。
// 联调尚未发布的框架改动时加 -Pnetonapi.frameworkSource=true，改用 ../../Neton/ 下的源码（composite build）。
if (providers.gradleProperty("netonapi.frameworkSource").orNull == "true") {
    includeBuild("../../Neton/neton")
}
if (providers.gradleProperty("netonapi.frameworkSource").orNull == "true" ||
    providers.gradleProperty("netonapi.aiSource").orNull == "true") {
    includeBuild("../../Neton/neton-ai")
}
// Match the application distribution and compile GeoLite with the same Kotlin/Native ABI.
includeBuild("../../Neton/geolite4k")

// 套件基础契约（infra / account 等模块依赖 com.netonstream.app:application-contract），与模块一样按源码子项目装配
include(":application-contract")
project(":application-contract").projectDir = file("../../Neton/neton-application-contract")

// Canonical sibling repositories are assembled as source subprojects here.
// Each repository keeps its own settings.gradle.kts and remains independently buildable.
// application 仅做装配 —— 所有模块（含 system/infra 核心）都是独立 canonical 仓。
include(":module-system")
project(":module-system").projectDir = file("../../Neton/neton-application-module-system")
include(":module-infra")
project(":module-infra").projectDir = file("../../Neton/neton-application-module-infra")
include(":module-account")
project(":module-account").projectDir = file("../../Neton/neton-application-module-account")
include(":module-member")
project(":module-member").projectDir = file("../../Neton/neton-application-module-member")
include(":module-finance")
project(":module-finance").projectDir = file("../../Neton/neton-application-module-finance")
include(":module-platform")
project(":module-platform").projectDir = file("../../Neton/neton-application-module-platform")
include(":module-gateway")
// NetonAPI 独有的网关模块就在本仓里（其余模块是 Neton 套件的通用模块）
project(":module-gateway").projectDir = file("module-gateway")

// 应用入口
include(":application")
