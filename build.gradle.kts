plugins {
    kotlin("jvm") version "1.9.24"
    `java-library`
    `maven-publish`
}

group = "com.github.nile-squad"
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
            groupId = "com.github.nile-squad"
            artifactId = "nylon-pay-sdk"
            version = "1.0.0"

            pom {
                name.set("Nylon Pay Kotlin & Java SDK")
                description.set("Official Kotlin & Java SDK for the Nylon Pay payment API (Uganda mobile money)")
                url.set("https://github.com/nile-squad/nylon-pay-sdk")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("nile-squad")
                        name.set("Nile Squad")
                        email.set("dev@nilesquad.com")
                    }
                }
                scm {
                    connection.set("scm:git:git://github.com/nile-squad/nylon-pay-sdk.git")
                    developerConnection.set("scm:git:ssh://github.com:nile-squad/nylon-pay-sdk.git")
                    url.set("https://github.com/nile-squad/nylon-pay-sdk")
                }
            }
        }
    }
}
