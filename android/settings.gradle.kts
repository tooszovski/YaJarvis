pluginManagement { repositories { google(); mavenCentral() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "YaJarvis"
include(":app", ":domain", ":audio", ":native-integration", ":speech", ":panel", ":remote-contract", ":connected-state", ":connected-transport", ":lan-panel", ":credential-vault", ":credential-vault-android", ":connected-session")
