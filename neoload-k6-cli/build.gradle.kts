plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.shadow)
    application
}

application {
    mainClass.set("com.neotys.k6.cli.MainKt")
}

dependencies {
    implementation(project(":neoload-k6-core"))
    implementation(libs.clikt)
}

tasks.shadowJar {
    archiveClassifier.set("all")
    mergeServiceFiles()
}
