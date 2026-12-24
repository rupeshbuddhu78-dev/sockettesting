pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        jcenter() // Ye warning dega par WebRTC ke liye zaroori hai
        maven { url = uri("https://jitpack.io") } // 🔥 Ye Kotlin syntax hai
    }
}

rootProject.name = "childApp"
include(":app")