plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(project(":core"))
    testImplementation("junit:junit:4.13.2")
}

application {
    mainClass.set("cz.garon.pulselane.lab.LabKt")
    // JDK 21.0.1's C2 compiler crashes (SIGSEGV in Compile::final_graph_reshaping) compiling ChartGenerator.partStages
    // on-stack; the lab runs that one method uncompiled. Results do not change, only its speed.
    applicationDefaultJvmArgs = listOf("-Xmx1g", "-XX:ActiveProcessorCount=2", "-XX:CompileCommand=quiet",
        "-XX:CompileCommand=exclude,cz.garon.pulselane.core.ChartGenerator::partStages")
}

// Relative paths such as .local/lab/runs are meant from the project root.
tasks.named<JavaExec>("run") { workingDir = rootDir }

tasks.test {
    useJUnit()
}
