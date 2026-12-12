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

rootProject.name = "srt-streamer"

include(
    ":app",
    ":core:model",
    ":core:sync",
    ":core:settings",
    ":media:camera",
    ":media:audio",
    ":media:encoder",
    ":media:tsmux",
    ":transport:srt",
    ":transport:abr",
    ":recording",
    ":streaming",
)
