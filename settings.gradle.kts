pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository { maven("https://jitpack.io") }
            filter {
                includeGroup("com.github.termux.termux-app")
                includeGroup("cz.adaptech.tesseract4android")
            }
        }
        exclusiveContent {
            forRepository { maven("https://maven.ghostscript.com") }
            filter { includeGroup("com.artifex.mupdf") }
        }
    }
}
rootProject.name = "LunaExplorer"
include(":core", ":app")
