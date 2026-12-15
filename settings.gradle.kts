pluginManagement {
    repositories {
        google()
        if (providers.environmentVariable("LUNA_MAVEN_MIRROR").orNull == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        } else {
            mavenCentral()
        }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        providers.environmentVariable("LUNA_ROBOLECTRIC_DIR").orNull?.let { root ->
            exclusiveContent {
                forRepository { maven(file("$root/maven")) }
                filter { includeModule("org.robolectric", "nativeruntime-dist-compat") }
            }
        }
        // Gradle queries every configured repository for version ranges.
        // Use one Central endpoint per attempt so a 429 cannot veto the mirror.
        if (providers.environmentVariable("LUNA_MAVEN_MIRROR").orNull == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        } else {
            mavenCentral()
        }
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
