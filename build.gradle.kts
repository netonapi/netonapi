plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}

// Kotlin 版本下限 2.5.0：低于它（包括 2.5.0 的 Beta / RC）直接拒绝编译。
// Neton 各仓走同一条 Kotlin 线 —— 混用时 K/N klib 与 KSP 产物会以很难看懂的方式失败。
run {
    val required = KotlinVersion(2, 5, 0)
    val actual = org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion(logger)
    val parts = actual.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 } + listOf(0, 0, 0)
    val parsed = KotlinVersion(parts[0], parts[1], parts[2])
    require(parsed > required || (parsed == required && '-' !in actual)) {
        "Kotlin $actual is below the required minimum $required. Upgrade the Kotlin Gradle plugin."
    }
}

subprojects {
    group = "com.netonstream.app"
    version = "1.2.0"

    configurations.configureEach {
        // Include transitive variants and KSP classpaths. AI and GeoLite use independent releases.
        resolutionStrategy.eachDependency {
            if (requested.group == "com.netonstream") {
                val name = requested.name
                when {
                    name == "neton-ai" || name.startsWith("neton-ai-") -> useVersion(property("netonAiVersion") as String)
                    name == "neton" || name.startsWith("neton-") -> useVersion(property("netonVersion") as String)
                }
            }
        }
        resolutionStrategy.dependencySubstitution {
            substitute(module("com.netonstream.app:application-contract")).using(project(":application-contract"))
            substitute(module("com.netonstream.app:module-system")).using(project(":module-system"))
            substitute(module("com.netonstream.app:module-infra")).using(project(":module-infra"))
            substitute(module("com.netonstream.app:module-account")).using(project(":module-account"))
            substitute(module("com.netonstream.app:module-member")).using(project(":module-member"))
            substitute(module("com.netonstream.app:module-finance")).using(project(":module-finance"))
            substitute(module("com.netonstream.app:module-platform")).using(project(":module-platform"))
        }
    }
}

// Published posixenv klibs embed libenv.a. The pinned shared modules still add a
// path into the optional framework checkout for tests. Remove only those legacy flags.
if (providers.gradleProperty("netonapi.frameworkSource").orNull != "true") {
    subprojects {
        afterEvaluate {
            val kmp = extensions.findByType<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension>()
            kmp?.targets?.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>()?.forEach { target ->
                target.binaries.forEach { binary ->
                    binary.linkerOpts.removeAll { flag ->
                        flag == "-lenv" || (flag.startsWith("-L") && flag.endsWith("/neton-core/build/nativeInterop/" + target.name))
                    }
                }
            }
        }
    }
}
