import com.google.protobuf.gradle.id

plugins {
    kotlin("jvm") version "2.4.21"
    id("com.google.protobuf") version "0.10.1"
    `java-library`
    id("com.vanniktech.maven.publish") version "0.37.0"
}

group = "io.github.mongorpc"
// Release builds pass -PreleaseVersion=2.0.0 (the publish workflow takes it from the tag).
version = providers.gradleProperty("releaseVersion").getOrElse("2.0.0")

val grpcVersion = "1.86.0"
val grpcKotlinVersion = "1.5.0"
val protobufVersion = "4.37.1"
val coroutinesVersion = "1.11.0"

repositories {
    mavenCentral()
}

dependencies {
    api(platform("io.grpc:grpc-bom:$grpcVersion"))
    api("io.grpc:grpc-stub")
    api("io.grpc:grpc-kotlin-stub:$grpcKotlinVersion")
    api("io.grpc:grpc-protobuf:$grpcVersion")
    api("com.google.protobuf:protobuf-kotlin:$protobufVersion")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    // OkHttp transport works on the JVM and on Android.
    implementation("io.grpc:grpc-okhttp:$grpcVersion")

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutinesVersion")
    testImplementation("io.grpc:grpc-inprocess:$grpcVersion")
    testImplementation("io.grpc:grpc-testing:$grpcVersion")
}

// Bytecode for Java 17, so the library also runs on Android and older JVMs.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

sourceSets {
    main {
        proto {
            srcDir("proto")
            // Only the v1 API; the legacy top-level protos are not served.
            exclude("mongorpc/*.proto")
        }
    }
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:$protobufVersion" }
    plugins {
        id("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:$grpcVersion" }
        id("grpckt") { artifact = "io.grpc:protoc-gen-grpc-kotlin:$grpcKotlinVersion:jdk8@jar" }
    }
    generateProtoTasks {
        all().forEach {
            it.plugins {
                id("grpc")
                id("grpckt")
            }
            it.builtins {
                id("kotlin")
            }
        }
    }
}

tasks.test {
    useJUnitPlatform()
}

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    // Sign only when a key is configured, so publishToMavenLocal works without one.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
    coordinates("io.github.mongorpc", "mongorpc-kt", version.toString())
    pom {
        name.set("MongoRPC Kotlin SDK")
        description.set("Kotlin coroutine client for MongoRPC, the open-source API layer for MongoDB.")
        inceptionYear.set("2026")
        url.set("https://github.com/mongorpc/mongorpc-kt")
        licenses {
            license {
                name.set("Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("mongorpc")
                name.set("MongoRPC contributors")
                url.set("https://github.com/mongorpc")
            }
        }
        scm {
            url.set("https://github.com/mongorpc/mongorpc-kt")
            connection.set("scm:git:https://github.com/mongorpc/mongorpc-kt.git")
            developerConnection.set("scm:git:ssh://git@github.com/mongorpc/mongorpc-kt.git")
        }
    }
}
