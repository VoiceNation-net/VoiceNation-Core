plugins {
    id("java-library")
    id("com.gradleup.shadow") version "9.0.0"
}

group = "de.voicecrack"
version = providers.gradleProperty("version").get()

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.opencollab.dev/main/")
    maven("https://repo.spongepowered.org/repository/maven-public/")
    maven("https://jitpack.io")
}

dependencies {
    compileOnly("com.velocitypowered:velocity-api:3.5.0-SNAPSHOT")
    annotationProcessor("com.velocitypowered:velocity-api:3.5.0-SNAPSHOT")
    compileOnly("net.luckperms:api:5.4")
    compileOnly("com.github.NEZNAMY:TAB-API:6.3.0")
    implementation("com.zaxxer:HikariCP:6.2.1")
    implementation("org.mariadb.jdbc:mariadb-java-client:3.5.1")
    implementation("org.yaml:snakeyaml:2.4")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

tasks {
    shadowJar {
        archiveClassifier.set("")
        mergeServiceFiles()
        relocate("com.zaxxer.hikari", "de.voicecrack.voiceNationCore.libs.hikari")
        relocate("org.mariadb.jdbc", "de.voicecrack.voiceNationCore.libs.mariadb")
    }
    build {
        dependsOn(shadowJar)
    }
    withType<JavaCompile> {
        options.encoding = "UTF-8"
    }
}
