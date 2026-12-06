pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "Tcrrry-Lyrics-Plugin"
include(":engine", ":offline", ":offline-runtime", ":translation-plugin")
include(":lyrics")
