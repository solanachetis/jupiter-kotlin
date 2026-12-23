plugins {
    kotlin("jvm") version "2.1.0" apply false
    kotlin("android") version "2.1.0" apply false
    kotlin("plugin.serialization") version "2.1.0" apply false
    id("com.android.library") version "8.7.3" apply false
}

allprojects {
    group = System.getenv("GROUP") ?: "com.github.solanachetis.jupiter-kotlin"
    version = System.getenv("VERSION") ?: "0.1.1"
}
