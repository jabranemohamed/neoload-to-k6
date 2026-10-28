plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}

allprojects {
    group = "com.neotys.k6"
    version = "1.0.0"

    repositories {
        mavenCentral()
        // Neotys public repository for the Custom Action API
        maven {
            url = uri("https://oss.sonatype.org/content/repositories/releases/")
        }
    }
}

subprojects {
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        kotlinOptions {
            jvmTarget = "21"
            freeCompilerArgs = listOf("-Xjsr305=strict")
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        sourceCompatibility = "21"
        targetCompatibility = "21"
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}
