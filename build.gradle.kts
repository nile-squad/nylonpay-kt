import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.bcpg.sig.Features
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters
import org.bouncycastle.openpgp.*
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Date

buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        classpath("org.bouncycastle:bcpg-jdk18on:1.78.1")
    }
}

plugins {
    kotlin("jvm") version "1.9.24"
    `java-library`
    `maven-publish`
    signing
}

group = "io.github.carthigan-open-source"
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
            groupId = "io.github.carthigan-open-source"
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
    repositories {
        maven {
            name = "bundleRepo"
            url = uri(layout.buildDirectory.dir("central-bundle"))
        }
    }
}

val keyFile = file("${rootProject.projectDir}/.signing-key.asc")
val pubKeyFile = file("${rootProject.projectDir}/public-key.asc")

fun ensurePgpKeys() {
    if (!keyFile.exists()) {
        val kpg = RSAKeyPairGenerator()
        kpg.init(RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), SecureRandom(), 2048, 12))
        val kp = kpg.generateKeyPair()
        val pgpKp = BcPGPKeyPair(PGPPublicKey.RSA_GENERAL, kp, Date())

        val subKpg = RSAKeyPairGenerator()
        subKpg.init(RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), SecureRandom(), 2048, 12))
        val subKp = subKpg.generateKeyPair()
        val subPgpKp = BcPGPKeyPair(PGPPublicKey.RSA_GENERAL, subKp, Date())

        val encSubpacket = PGPKeyRingGenerator(
            PGPSignature.POSITIVE_CERTIFICATION,
            pgpKp,
            "Carthigan Open Source <dev@kacinema.app>",
            BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA256),
            PGPSignatureSubpacketGenerator().apply {
                setKeyFlags(true, KeyFlags.CERTIFY_OTHER or KeyFlags.SIGN_DATA)
                setPreferredHashAlgorithms(true, intArrayOf(HashAlgorithmTags.SHA256, HashAlgorithmTags.SHA512))
                setPreferredSymmetricAlgorithms(true, intArrayOf(SymmetricKeyAlgorithmTags.AES_256, SymmetricKeyAlgorithmTags.AES_128))
                setFeature(true, Features.FEATURE_MODIFICATION_DETECTION)
            }.generate(),
            null,
            BcPGPContentSignerBuilder(pgpKp.publicKey.algorithm, HashAlgorithmTags.SHA256),
            null
        )
        encSubpacket.addSubKey(subPgpKp)

        val kr = encSubpacket.generateSecretKeyRing()
        val pkr = encSubpacket.generatePublicKeyRing()

        val secOut = ByteArrayOutputStream()
        ArmoredOutputStream(secOut).use { it.write(kr.encoded) }
        keyFile.writeText(secOut.toString())

        val pubOut = ByteArrayOutputStream()
        ArmoredOutputStream(pubOut).use { it.write(pkr.encoded) }
        pubKeyFile.writeText(pubOut.toString())
    }
}

signing {
    val signingKey = project.findProperty("signingKey") as? String
        ?: System.getenv("SIGNING_KEY")
        ?: run {
            ensurePgpKeys()
            keyFile.readText()
        }

    val isRequired = !signingKey.isNullOrBlank()
    setRequired { isRequired }

    if (isRequired) {
        val signingPassword = project.findProperty("signingPassword") as? String ?: System.getenv("SIGNING_PASSWORD") ?: ""
        useInMemoryPgpKeys(signingKey, signingPassword)
        sign(publishing.publications["mavenJava"])
    }
}

tasks.register<Zip>("bundleForCentral") {
    dependsOn("publishMavenJavaPublicationToBundleRepoRepository")
    from(layout.buildDirectory.dir("central-bundle"))
    archiveFileName.set("nylon-pay-sdk-1.0.0-bundle.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
}
