import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar

plugins {
    kotlin("jvm") version "1.9.24"
    `java-library`
    id("com.vanniktech.maven.publish") version "0.34.0"
}

val publishGroup = findProperty("group")?.toString()?.takeIf { it.isNotBlank() } ?: "com.nylonpay"
val publishArtifactId = if (publishGroup == "com.github.nile-squad") "nylonpay-kt" else "nylonpay-sdk"
val publishVersion = findProperty("version")?.toString()
    ?.takeIf { it != "unspecified" && it.isNotBlank() }
    ?: "2.0.0"

group = publishGroup
version = publishVersion

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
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

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    if (
        providers.gradleProperty("signingInMemoryKey").isPresent ||
        providers.environmentVariable("ORG_GRADLE_PROJECT_signingInMemoryKey").isPresent ||
        providers.gradleProperty("signing.keyId").isPresent
    ) {
        signAllPublications()
    }

    configure(
        KotlinJvm(
            javadocJar = JavadocJar.Empty(),
            sourcesJar = SourcesJar.Sources(),
        ),
    )

    coordinates(publishGroup, publishArtifactId, publishVersion)

    pom {
        name.set("Nylon Pay Kotlin & Java SDK")
        description.set("Official Kotlin & Java SDK for the Nylon Pay payment platform")
        inceptionYear.set("2026")
        url.set("https://github.com/nile-squad/nylonpay-kt")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("nile-squad")
                name.set("Nile Squad")
                email.set("dev@nilesquad.com")
                url.set("https://nylonpay.com")
            }
        }
        scm {
            connection.set("scm:git:git://github.com/nile-squad/nylonpay-kt.git")
            developerConnection.set("scm:git:ssh://git@github.com:nile-squad/nylonpay-kt.git")
            url.set("https://github.com/nile-squad/nylonpay-kt")
        }
    }
}
