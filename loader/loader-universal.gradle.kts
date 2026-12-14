import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import dev.luna5ama.jaroptimizer.OptimizeJarTask
import org.gradle.api.file.DuplicatesStrategy

// The one universal OUTER trampoline jar: every loader generation's entrypoints plus the three
// metadata files (fabric.mod.json, mods.toml, neoforge.mods.toml), published under every target.
// The root project's oneJar task optimizes this jar, then appends every target's impl as the
// solid impl/manifest.json + impl/all.zst pair - no nested jarjar discovery anywhere.

plugins {
	java
	id("automodpack.utils")
	id("automodpack.loader")
	id("com.gradleup.shadow")
	id("dev.luna5ama.jar-optimizer")
}

// Every module whose compiled output the shadowJar below bundles; evaluated first so their
// sourceSets are there when the shadowJar wires its inputs.
val bundledModules =
	listOf(
		":core",
		":loader-fabric-core",
		":loader-modlauncher-earlyservices",
		":loader-forge-earlyservices",
		":loader-forge-fml40",
		":loader-neoforge-earlyservices",
		":loader-neoforge-fml4",
	)
bundledModules.forEach { evaluationDependsOn(it) }

repositories {
	mavenCentral()
	maven { url = uri("https://maven.fabricmc.net/") }
	maven("https://skidamek.github.io/maven/") { name = "Skidamek" }
	flatDir {
		name = "mcholepunchLibs"
		dirs(rootProject.file("libs"))
	}
}

val nettyVersion = versionProperty("versionNetty")
val mcholepunchVersion = versionProperty("versionMcholepunch")
val tomlEditVersion = versionProperty("versionTomlEdit")
val aircompressorVersion = versionProperty("versionAircompressor")

dependencies {
	// Stuff to actually bundle
	// zstd-only, Unsafe-free fork of io.airlift:aircompressor (its Apache-2.0 license and NOTICE ride along
	// in META-INF/licenses/aircompressor/)
	implementation("pl.skidam:aircompressor:$aircompressorVersion")
	// Disable transitives so netty-buffer/common/transport aren't pulled in
	implementation("io.netty:netty-codec-haproxy:$nettyVersion") {
		isTransitive = false
	}

	// mcholepunch jars - shadowed into the loader so classes are available at
	// the root classpath (needed by the preload-stage client).
	implementation("pl.skidam:mcholepunch-core:$mcholepunchVersion") { isTransitive = false }
	implementation("pl.skidam:mcholepunch-server-netty:$mcholepunchVersion") { isTransitive = false }

	// toml-edit - the lossless TOML 1.1.0 CST editor for human-editable configs (core's compile dep,
	// shadowed into the loader the same way as the mcholepunch jars).
	implementation("pl.skidam:toml-edit:$tomlEditVersion")
}

configurations {
	create("shadowImplementation") {
		extendsFrom(configurations.getByName("implementation"))
		isCanBeResolved = true
	}
}

tasks.named<ShadowJar>("shadowJar") {
	dependsOn(tasks.named("processResources"))
	archiveClassifier.set("")
	duplicatesStrategy = DuplicatesStrategy.INCLUDE
	filesNotMatching(listOf("META-INF/services/**")) {
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}

	// Combine every loader generation's output. The packages are split per generation, so the only
	// resource these modules may still share is nothing - all metadata and services live in THIS
	// module's resources, exactly once.
	bundledModules.forEach {
		from(
			project(it)
				.sourceSets.main
				.get()
				.output,
		)
	}

	configurations = listOf(project.configurations.getByName("shadowImplementation"))

	manifest {
		attributes("Multi-Release" to "true")
	}

	// Only the Bouncy Castle classes core reaches, relocated so they never meet another mod's or the server's bcprov.
	from(project(":core").tasks.named("bcMldsaClosureShrink"))

	val reloc = "amp_libs"
	relocate("org.bouncycastle", "$reloc.org.bouncycastle")
	relocate("io.airlift.compress", "$reloc.io.airlift.compress")
	relocate("org.checkerframework", "$reloc.org.checkerframework")
	relocate("org.slf4j", "$reloc.org.slf4j")
	relocate("io.netty.handler.codec.haproxy", "$reloc.io.netty.handler.codec.haproxy")

	// Cleanup

	exclude("log4j2.xml")
	exclude("META-INF/maven/**", "META-INF/native-image/**", "META-INF/io.netty.versions.properties")
	exclude("META-INF/DEPENDENCIES*", "META-INF/LICENSE*", "META-INF/NOTICE*")
	exclude("META-INF/versions/**/OSGI-INF/**")

	mergeServiceFiles()
}

java {
	sourceCompatibility = JavaVersion.VERSION_17
	targetCompatibility = JavaVersion.VERSION_17
	toolchain.languageVersion.set(JavaLanguageVersion.of(17))
	withSourcesJar()
}

tasks.named<Jar>("jar") {
	isEnabled = false
}

// The outer keeps the optimizer pass the merged jar used to get; the oneJar task appends the impl
// entries only afterwards, so they stay STORE.
val optimizeUniversalJar =
	tasks.register<OptimizeJarTask>("optimizeUniversalJar") {
		dependsOn(tasks.named("shadowJar"))
		jarFile.set(tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile })
		keeps.add("pl.skidam")
		archiveFileName.set(
			provider {
				tasks
					.named<ShadowJar>("shadowJar")
					.get()
					.archiveFileName
					.get()
					.replace(".jar", "-optimized.jar")
			},
		)
	}

// Audits the optimized jar, the one the one jar is built from, so an optimizer pass that strips a class the closure
// needs fails here.
val auditUniversalJarBouncyCastle =
	tasks.register<ShadedClosureAuditTask>("auditUniversalJarBouncyCastle") {
		jar.set(optimizeUniversalJar.flatMap { it.archiveFile })
		originalPrefix.set("org/bouncycastle/")
		relocatedPrefix.set("amp_libs/org/bouncycastle/")
		maxRelocatedBytes.set(BOUNCY_CASTLE_CLOSURE_TRIPWIRE_BYTES)
		smokeClass.set("pl.skidam.automodpack_core.signing.HybridSigner")
		smokeMethod.set("generate")
	}

optimizeUniversalJar.configure { finalizedBy(auditUniversalJarBouncyCastle) }

tasks.named("assemble") {
	dependsOn("shadowJar")
	finalizedBy(optimizeUniversalJar)
}
