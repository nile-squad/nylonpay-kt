plugins {
    kotlin("jvm") version "1.9.24"
    `java-library`
    `maven-publish`
}

group = "com.github.Carthigan-Open-Source"
version = "1.0.0"

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
    withJavadocJar()
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
}

tasks.test {
    useJUnitPlatform()
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            groupId = "com.github.Carthigan-Open-Source"
            artifactId = "nylon-pay-sdk"
            version = "1.0.0"

            pom {
                name.set("Nylon Pay Kotlin SDK")
                description.set("Production-grade Kotlin/Java SDK for the Nylon Pay payment API (Uganda mobile money)")
                url.set("https://github.com/Carthigan-Open-Source/nylon-pay-sdk")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("carthigan")
                        name.set("Carthigan Open Source")
                        email.set("dev@kacinema.app")
                    }
                }
                scm {
                    connection.set("scm:git:git://github.com/Carthigan-Open-Source/nylon-pay-sdk.git")
                    developerConnection.set("scm:git:ssh://github.com:Carthigan-Open-Source/nylon-pay-sdk.git")
                    url.set("https://github.com/Carthigan-Open-Source/nylon-pay-sdk")
                }
            }
        }
    }
}
