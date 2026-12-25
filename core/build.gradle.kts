import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { id("org.jetbrains.kotlin.jvm") }

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

dependencies { testImplementation(kotlin("test-junit")) }

// Сверка с образцом: ./gradlew :core:cli --args="read фото.jpg звук.wav код.f32" (пути - от папки проекта)
tasks.register<JavaExec>("cli") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "app.wavecode.core.CliKt"
    workingDir = rootDir
}
