import java.util.Properties

plugins {
	`kotlin-dsl`
}

repositories {
	mavenCentral()
	gradlePluginPortal()
	maven("https://skidamek.github.io/maven/") { name = "Skidamek" }
}

val versions =
	Properties().apply {
		file("../gradle.properties").inputStream().use(::load)
	}

fun version(name: String): String = versions.getProperty(name)

dependencies {
	implementation("com.fasterxml.jackson.core:jackson-databind:${version("versionJackson")}") // For JSON parsing e.g. in build.forge.gradle.kts
	// Precompiled zstd natives for packing the impl solid; the version pins the compressed bytes
	implementation("com.github.luben:zstd-jni:${version("versionZstdJni")}")
	// Pure-Java Zopfli for optimal standard DEFLATE on the outer jar
	implementation("com.github.luccappellaro:jzopfli:${version("versionJzopfli")}")
	// Shrink-only pass over the shaded Bouncy Castle closure
	implementation("com.guardsquare:proguard-base:${version("versionProguard")}")
	// Constant-pool normalization and debug attribute stripping for impl classes in the one jar
	implementation("org.ow2.asm:asm:${version("versionAsm")}")
	// The same decoder the runtime uses, so the build proves the solid is decodable by the client
	implementation("pl.skidam:aircompressor:${version("versionAircompressor")}")
	implementation(
		"dev.luna5ama.jar-optimizer:dev.luna5ama.jar-optimizer.gradle.plugin:${version("pluginJarOptimizerVersion")}",
	)
	testImplementation(gradleTestKit())
	testImplementation("org.junit.jupiter:junit-jupiter:${version("versionJunit")}")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher:${version("versionJunit")}")
}

tasks.test {
	useJUnitPlatform()
}
