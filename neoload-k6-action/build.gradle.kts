plugins {
    java
    alias(libs.plugins.shadow)
}

repositories {
    mavenCentral()
    // Neotys Maven repository (if accessible)
    maven {
        url = uri("https://oss.sonatype.org/content/repositories/releases/")
    }
    // Local lib directory for NeoLoad API JAR
    flatDir {
        dirs("libs")
    }
}

dependencies {
    implementation(project(":neoload-k6-core"))
    // The NeoLoad Custom Action API is not on Maven Central.
    // Either:
    // 1. Place the JAR manually in neoload-k6-action/libs/
    // 2. Or use this stub interface definition (see stubs/ directory)
    // compileOnly(libs.neotys.action.api)
    compileOnly(files("stubs/neotys-custom-action-api-stub.jar"))
    compileOnly(libs.autoservice.annotations)
    annotationProcessor(libs.autoservice.processor)
}

tasks.shadowJar {
    archiveClassifier.set("all")
    mergeServiceFiles()
}
