import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.changelog")
    id("org.jetbrains.intellij.platform")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // The oldest supported IDE (2025.1) bundles Kotlin 2.1.
        apiVersion = KotlinVersion.KOTLIN_2_1
        languageVersion = KotlinVersion.KOTLIN_2_1
        // Avoid generating synthetic compatibility bridges for deprecated
        // default methods on Java interfaces (e.g. StatusBarWidget).
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

dependencies {
    testImplementation(libs.junit)

    intellijPlatform {
        create(providers.gradleProperty("platformType"), providers.gradleProperty("platformVersion"))
        // GoLand bundles the Go plugin; the YAML and JSON plugins carry the
        // target.yaml schema support; the terminal plugin, its PATH.
        bundledPlugin("org.jetbrains.plugins.go")
        bundledPlugin("org.jetbrains.plugins.terminal")
        bundledPlugin("org.jetbrains.plugins.yaml")
        bundledPlugin("com.intellij.modules.json")
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()
        zipSigner()
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
        changeNotes = provider {
            val ver = project.version.toString()
            val item = changelog.getOrNull(ver)
            if (item != null) {
                changelog.renderItem(
                    item.withHeader(true).withEmptySections(false),
                    org.jetbrains.changelog.Changelog.OutputType.HTML,
                )
            } else {
                val body = changelog.renderItem(
                    changelog.getUnreleased().withHeader(false).withEmptySections(false),
                    org.jetbrains.changelog.Changelog.OutputType.HTML,
                )
                "<h2>$ver</h2>\n$body"
            }
        }
    }

    pluginVerification {
        ides {
            create(IntelliJPlatformType.GoLand, providers.gradleProperty("platformVersion"))
            create(IntelliJPlatformType.GoLand, providers.gradleProperty("latestGoLandVersion"))
        }
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("JETBRAINS_PLUGINS_API_TOKEN")
        // Pre-release tags like 0.1.0-alpha.1 or 0.1.0-rc.1 publish to the
        // matching Marketplace channel; plain semver tags go to "default".
        val pluginVersion = project.version.toString()
        channels = listOf(
            pluginVersion
                .substringAfter('-', "")
                .substringBefore('.')
                .ifEmpty { "default" }
        )
    }
}

// Run the plugin in the newest GoLand, and in IntelliJ IDEA with the Go
// plugin from the Marketplace.
intellijPlatformTesting {
    runIde {
        register("runGoLand") {
            type = IntelliJPlatformType.GoLand
            version = providers.gradleProperty("latestGoLandVersion")
        }
        register("runIdea") {
            type = IntelliJPlatformType.IntellijIdea
            version = providers.gradleProperty("latestIdeaVersion")
            plugins {
                compatiblePlugin("org.jetbrains.plugins.go")
                compatiblePlugin("org.jetbrains.plugins.yaml")
            }
        }
    }
}

// The sigoc and hardware integration tests read these; as inputs, changing
// them reruns the tests instead of restoring a cached result.
tasks.test {
    for (name in listOf("SIGOC", "SIGO_EXAMPLE", "SIGO_FLASH_DIR", "SIGO_FLASH_DEVICE")) {
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
}
