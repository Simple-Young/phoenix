// 阿里云镜像优先：在国内比 google/central 更快更稳。
// pluginManagement {} 求值过早，读不到顶层脚本属性，所以判断逻辑重复了一遍
val useCnMirror = System.getenv("GITHUB_ACTIONS") != "true"

pluginManagement {
    val useCnMirror = System.getenv("GITHUB_ACTIONS") != "true"
    repositories {
        if (useCnMirror) {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/public")
            maven("https://maven.aliyun.com/repository/gradle-plugin")
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (useCnMirror) {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/public")
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "phoneix"
include(":app")
