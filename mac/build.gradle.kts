import javax.xml.parsers.DocumentBuilderFactory

plugins {
    kotlin("jvm") version "2.1.0"
    kotlin("plugin.compose") version "2.1.0"
    kotlin("plugin.serialization") version "2.1.0"
    application
}

val source = file("../app/src/main")
val shared = source.resolve("java/com/xkeen/android")
val labels = source.resolve("res/values/strings.xml")
val generated = layout.buildDirectory.dir("generated/labels")
val generateLabels by tasks.registering {
    inputs.file(labels)
    outputs.dir(generated)
    doLast {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(labels)
        val strings = doc.getElementsByTagName("string")
        val code = buildString {
            appendLine("package com.xkeen.android")
            appendLine("object R { object string {")
            for (i in 0 until strings.length) {
                val element = strings.item(i)
                val name = element.attributes.getNamedItem("name").nodeValue
                val value = element.textContent.replace("\\", "\\\\").replace("\"", "\\\"").replace("$","\\$")
                appendLine("const val $name = \"$value\"")
            }
            appendLine("} }")
        }
        generated.get().file("R.kt").asFile.apply { parentFile.mkdirs(); writeText(code) }
    }
}

kotlin {
    jvmToolchain(17)
    sourceSets.main {
        kotlin.srcDir(generateLabels)
        for (folder in listOf("domain", "data/ssh", "data/remote", "ui/dashboard", "ui/logs", "ui/proxies", "ui/routing", "ui/settings")) {
            kotlin.srcDir(shared.resolve(folder))
        }
        resources.srcDir(source.resolve("resources"))
    }
    sourceSets.test {
        kotlin.srcDir("../app/src/test/java")
        kotlin.exclude("**/RouterIntegrationTest.kt")
    }
}
dependencies {
    implementation("org.jetbrains.compose.desktop:desktop-jvm-macos-arm64:1.7.3")
    implementation("org.jetbrains.compose.material3:material3-desktop:1.7.3")
    implementation("org.jetbrains.compose.material:material-icons-extended-desktop:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.yaml:snakeyaml:2.5")
    implementation("com.github.mwiede:jsch:0.2.21")
    implementation("commons-codec:commons-codec:1.15")
    implementation("net.java.dev.jna:jna:5.16.0")
    testImplementation("org.jetbrains.compose.ui:ui-test-junit4-desktop:1.7.3")
    testImplementation("org.apache.sshd:sshd-core:2.14.0")
    testImplementation("org.apache.sshd:sshd-sftp:2.14.0")
    testImplementation("junit:junit:4.13.2")
}
application { mainClass.set("com.xkeen.mac.MainKt") }
tasks.test { workingDir(source.parentFile.parentFile) }
