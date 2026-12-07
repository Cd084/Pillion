pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Pillion"
include(":app")
// PC test rig's fake messenger (see sim/README.md).
include(":simchat")
project(":simchat").projectDir = file("sim/simchat")
