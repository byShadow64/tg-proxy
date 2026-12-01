pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("(androidx|com[.]android|com[.]google[.]testing[.]platform)([.].*)?")
            }
        }
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("(androidx|com[.]android|com[.]google[.]testing[.]platform)([.].*)?")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "TGProxyAndroid"
include(":app", ":core")
