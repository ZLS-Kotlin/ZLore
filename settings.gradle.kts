pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        maven("https://maven.fabricmc.net")
        maven("https://maven.architectury.dev")
        maven("https://maven.minecraftforge.net")
        maven("https://repo.essential.gg/repository/maven-public")
        maven("https://repo.spongepowered.org/maven/")
    }
}

includeBuild("../essential-gradle-toolkit")

rootProject.name = "ZLore"
rootProject.buildFileName = "root.gradle.kts"

val versionList = listOf(
    "26.4-fabric",
    "26.3-fabric",
    "26.2-fabric",
)
versionList.forEach { version ->
    file("versions/$version").mkdirs()
}

versionList.forEach { version ->
    include(":$version")
    project(":$version").apply {
        projectDir = file("versions/$version")
        buildFileName = "../../build.gradle.kts"
    }
}

includeBuild("../ZRenderLib") {
    dependencySubstitution {
        versionList.forEach { version ->
            substitute(module("org.zephy.zrenderlib:$version")).using(project(":$version"))
        }
    }
}

includeBuild("../ZCore") {
    dependencySubstitution {
        versionList.forEach { version ->
            substitute(module("org.zephy.zcore:$version")).using(project(":$version"))
        }
    }
}
