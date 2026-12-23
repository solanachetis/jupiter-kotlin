plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    `maven-publish`
}

val coroutinesVersion = "1.9.0"
val serializationVersion = "1.7.3"
val ktorVersion = "3.0.1"
val junitVersion = "5.11.3"

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")
    api("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutinesVersion")
    testImplementation("io.ktor:ktor-client-mock:$ktorVersion")
}

kotlin {
    jvmToolchain(17)
}

tasks.test {
    useJUnitPlatform()
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "jupiter-core"
            from(components["java"])
            pom {
                name.set("jupiter-core")
                description.set("Unofficial Kotlin client for Jupiter Ultra, Swap, Shield, Price, and Token APIs.")
            }
        }
    }
}
