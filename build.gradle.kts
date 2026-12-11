buildscript {
    repositories { google(); mavenCentral() }
    dependencies {
        // Pins the Kotlin toolchain explicitly so the Compose compiler plugin below always matches it.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.10")
    }
}

plugins {
    id("com.android.application") version "9.5.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10" apply false
}
