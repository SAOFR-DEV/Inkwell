plugins {
    kotlin("jvm") version "2.3.20"
    kotlin("plugin.serialization") version "2.3.20"
    id("com.gradleup.shadow") version "9.4.1"
}

group = "fr.perrier.inkwell"
version = "1.0.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/") { name = "papermc" }
    maven("https://maven.typewritermc.com/beta") { name = "typewriter-beta" }
    maven("https://maven.typewritermc.com/releases") { name = "typewriter-releases" }
    maven("https://repo.extendedclip.com/releases/") { name = "placeholderapi" }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
    compileOnly("com.typewritermc:engine-paper:0.9.0") { isTransitive = false }
    // engine-core gives us Query (to filter persistable facts on player quit, like Typewriter does).
    compileOnly("com.typewritermc:engine-core:0.9.0") { isTransitive = false }
    compileOnly("me.clip:placeholderapi:2.11.6")
    compileOnly("io.insert-koin:koin-core:3.5.6")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-core:1.7.3")

    implementation("org.mongodb:mongodb-driver-kotlin-coroutine:5.2.0")
    implementation("org.mongodb:bson-kotlinx:5.2.0")

    // The MongoDB coroutine driver bridges its reactive-streams driver to
    // coroutines via kotlinx-coroutines-reactive (AwaitKt). Typewriter provides
    // kotlinx-coroutines-core at runtime but NOT the -reactive artifact, so we
    // must bundle it ourselves. Pin it to Typewriter's core version (1.10.2) so
    // the reactive bridge matches the core classes it links against at runtime.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactive:1.10.2")

    // Tests exercise real Typewriter types (FactId/FactData/FactStorage). They need the engine
    // type definitions on the classpath, but NOT its heavy runtime chain (Geyser, PacketEvents,
    // etc.), so pull engine-paper + engine-core non-transitively — enough to compile against.
    testImplementation("com.typewritermc:engine-paper:0.9.0") { isTransitive = false }
    testImplementation("com.typewritermc:engine-core:0.9.0") { isTransitive = false }
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testImplementation("io.mockk:mockk:1.13.13")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("org.testcontainers:mongodb:1.20.4")
    testImplementation("org.testcontainers:junit-jupiter:1.20.4")
    testImplementation("org.slf4j:slf4j-simple:2.0.13")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}

tasks.shadowJar {
    archiveClassifier.set("all")
    relocate("com.mongodb", "fr.perrier.inkwell.shaded.mongodb")
    relocate("org.bson", "fr.perrier.inkwell.shaded.bson")

    // The Kotlin runtime (stdlib + coroutines-core + serialization) is provided
    // by Typewriter at runtime. Bundling our own copies makes the JVM load
    // duplicate classes (e.g. kotlin.jvm.functions.Function1) under a different
    // classloader, triggering a LinkageError "loader constraint violation".
    // Exclude them so we share Typewriter's Kotlin classes.
    //
    // NOTE: we exclude only coroutines-CORE here, not coroutines-reactive —
    // Typewriter does not ship -reactive, and we bundle it above (see deps).
    dependencies {
        exclude(dependency("org.jetbrains.kotlin:.*:.*"))
        exclude(dependency("org.jetbrains.kotlinx:kotlinx-coroutines-core.*:.*"))
        exclude(dependency("org.jetbrains.kotlinx:kotlinx-serialization-.*:.*"))
    }
    mergeServiceFiles()
}

tasks.build {
    dependsOn(tasks.shadowJar)
}

tasks.processResources {
    val props = mapOf("version" to project.version)
    inputs.properties(props)
    filesMatching("plugin.yml") {
        expand(props)
    }
}
