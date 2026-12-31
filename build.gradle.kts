plugins {
    id("net.fabricmc.fabric-loom") version "1.19.7"
}

group = "dev.unifiedrenderer"
version = "1.0.0+mc26.4"
base.archivesName = "protium"

repositories { mavenCentral() }

dependencies {
    minecraft("com.mojang:minecraft:26.4.1")
    implementation("net.fabricmc:fabric-loader:0.20.1")
    // Only JCPP's embeddable core is used; CLI/Ant integration dependencies are unnecessary.
    implementation("org.anarres:jcpp:1.4.14") { isTransitive = false }
    include("org.anarres:jcpp:1.4.14") { isTransitive = false }
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}
tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
    options.encoding = "UTF-8"
}
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
tasks.processResources {
    // Read here and not while the task runs, which the configuration cache does not allow.
    val values = mapOf("version" to project.version.toString(), "minecraft" to "26.4", "game" to ">=26.4 <26.5-", "loader" to "0.20.1")
    inputs.properties(values)
    filesMatching("fabric.mod.json") { expand(values) }
}
tasks.jar {
    from("LICENSE")
    from("third-party") {
        include("JCPP-LICENSE.txt", "JCPP-NOTICE.txt")
        into("META-INF/licenses")
    }
}
