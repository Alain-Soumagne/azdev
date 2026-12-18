
plugins {
    kotlin("jvm") version "2.3.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.adoreview"
version = providers.gradleProperty("pluginVersion").getOrElse("0.14.0")

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    intellijPlatform {
        intellijIdea("2026.2.1")
        bundledPlugin("Git4Idea")
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
        pluginVerifier()
        zipSigner()
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "262"
            untilBuild = provider { null } // no upper bound: stay usable on newer IDEs
        }
    }
    pluginVerification {
        ides {
            // -PlocalIde=/path/to/IDE verifies against an installed IDE instead of downloading one.
            val localIde = providers.gradleProperty("localIde").orNull
            if (localIde != null) local(file(localIde)) else recommended()
        }
    }
}

kotlin {
    jvmToolchain(25)
    // Do not generate bridges for interface defaults: they show up as deprecated API usages.
    compilerOptions { jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY) }
}
