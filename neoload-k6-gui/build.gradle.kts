plugins {
    java
    alias(libs.plugins.shadow)
}

dependencies {
    implementation(project(":neoload-k6-core"))
    implementation(project(":neoload-results-analyzer"))
}

tasks.shadowJar {
    archiveClassifier.set("")
    archiveBaseName.set("neoload-k6-gui")
    mergeServiceFiles()

    manifest {
        attributes(
            "Premain-Class" to "com.neotys.k6.gui.NeoLoadK6Agent",
            "Agent-Class" to "com.neotys.k6.gui.NeoLoadK6Agent",
            "Can-Redefine-Classes" to "true",
            "Can-Retransform-Classes" to "true",
        )
    }
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
