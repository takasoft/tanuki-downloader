plugins {
    java
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(gradleApi())
    implementation(localGroovy())
    // Keep this at the version that the Android Gradle plugin uses, because both share one classpath.
    implementation("org.apache.commons:commons-compress:1.21")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
