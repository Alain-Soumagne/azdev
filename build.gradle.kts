
plugins {
    kotlin("jvm") version "2.3.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.adoreview"
version = providers.gradleProperty("pluginVersion").getOrElse("0.1.1")

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        intellijIdea("2026.2.1")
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
        ides { recommended() }
    }
}

kotlin { jvmToolchain(25) }
