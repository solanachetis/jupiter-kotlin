plugins {
    id("com.android.library")
    kotlin("android")
    kotlin("plugin.serialization")
    `maven-publish`
}

android {
    namespace = "io.github.solanachetis.jupiter.android"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.useJUnitPlatform()
        }
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

val coroutinesVersion = "1.9.0"
val serializationVersion = "1.7.3"
val junitVersion = "5.11.3"

dependencies {
    api(project(":jupiter-core"))
    // It asks for AndroidX test libraries at run time, which would add test activities and the
    // REORDER_TASKS permission to every app.
    api("com.solanamobile:mobile-wallet-adapter-clientlib-ktx:2.0.7") {
        exclude(group = "androidx.test")
        exclude(group = "androidx.test.ext")
    }
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:$coroutinesVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutinesVersion")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                artifactId = "jupiter-android"
                from(components["release"])
                pom {
                    name.set("jupiter-android")
                    description.set("Android Mobile Wallet Adapter (MWA 2.0) and Seed Vault swap bridge for jupiter-kotlin.")
                }
            }
        }
    }
}
