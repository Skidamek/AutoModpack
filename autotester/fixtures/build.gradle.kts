import org.gradle.api.attributes.java.TargetJvmVersion

plugins {
	java
}

repositories {
	mavenCentral()
	maven("https://maven.neoforged.net/releases/")
}

java {
	toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

// Compiled against the newest FML that has EarlyBootstrapper, run on FML 10+ (1.21.10 runs Java 21).
val neoforgeBootstrapFixture = sourceSets.create("neoforgeBootstrapFixture")

dependencies {
	add(neoforgeBootstrapFixture.compileOnlyConfigurationName, "net.neoforged.fancymodloader:loader:12.0.12") { isTransitive = false }
	add(neoforgeBootstrapFixture.compileOnlyConfigurationName, "org.slf4j:slf4j-api:2.0.16")
}

// release 21 asks for a Java 21 consumer, but FML 12.0.12 publishes a Java 25 variant; javac can still read those class files.
configurations.named(neoforgeBootstrapFixture.compileClasspathConfigurationName) {
	attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
}

tasks.named<JavaCompile>(neoforgeBootstrapFixture.compileJavaTaskName) {
	options.release.set(21)
}

val neoforgeBootstrapFixtureJar =
	tasks.register<Jar>("neoforgeBootstrapFixtureJar") {
		from(neoforgeBootstrapFixture.output)
		archiveFileName.set("neoforge-bootstrap-fixture.jar")
		destinationDirectory.set(rootProject.layout.projectDirectory.dir("merged/autotest-fixtures"))
		isPreserveFileTimestamps = false
		isReproducibleFileOrder = true
	}

tasks.jar {
	enabled = false
}

tasks.build {
	dependsOn(neoforgeBootstrapFixtureJar)
}
