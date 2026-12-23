pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        maven(url = "https://maven.aliyun.com/repository/public")
        maven(url = "https://jitpack.io")
    }
}

rootProject.name = "zouchang-ktv"
