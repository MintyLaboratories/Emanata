// Top-level build file. Plugin versions are declared here and applied per-module.
buildscript {
    repositories { mavenCentral() }
    dependencies {
        // Kotlin compiler for AGP's built-in Kotlin (AGP 9.4 alone brings 2.2.10).
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.3.21")
    }
}

plugins {
    id("com.android.application") version "9.4.0" apply false
}
