import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.language.jvm.tasks.ProcessResources

plugins {
	java
	id("com.gradleup.shadow")
	id("info.solidsoft.pitest")
}

base {
	archivesName = property("mod.id") as String + "-" + project.name
	version = property("mod_version") as String
	group = property("mod.group") as String
}

repositories {
	mavenCentral()
	maven("https://skidamek.github.io/maven/") { name = "Skidamek" }
	exclusiveContent {
		forRepository { maven("https://api.modrinth.com/maven") { name = "Modrinth" } }
		filter { includeGroup("maven.modrinth") }
	}
	mavenLocal()
}

val nettyVersion = versionProperty("versionNetty")
val log4jVersion = versionProperty("versionLog4j")
val gsonVersion = versionProperty("versionGson")
val bouncyCastleVersion = versionProperty("versionBouncyCastle")
val junitVersion = versionProperty("versionJunit")
val mcholepunchVersion = versionProperty("versionMcholepunch")
val cstEditVersion = versionProperty("versionCstEdit")
val aircompressorVersion = versionProperty("versionAircompressor")
val hotwireVersion = versionProperty("versionHotwire")

val hotwireMod: Configuration by configurations.creating
val hotwireApi = files(provider { zipTree(hotwireMod.singleFile).matching { include("META-INF/jars/hotwire-core.jar") }.singleFile })
val serverJarLibs: Configuration by configurations.creating {
	extendsFrom(configurations.implementation.get())
	attributes {
		attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
		attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
	}
}

val deps =
	listOf(
		"io.netty:netty-all:$nettyVersion",
		"org.apache.logging.log4j:log4j-core:$log4jVersion",
		"com.google.code.gson:gson:$gsonVersion",
		// zstd-only, Unsafe-free fork of io.airlift:aircompressor from Skidamek Maven
		"pl.skidam:aircompressor:$aircompressorVersion",
	)

dependencies {
	implementation("pl.skidam:mcholepunch-core:$mcholepunchVersion") { isTransitive = false }
	implementation("pl.skidam:toml-edit:$cstEditVersion")
	implementation("pl.skidam:json-edit:$cstEditVersion")
	implementation("pl.skidam:ini-edit:$cstEditVersion")
	implementation("pl.skidam:mcholepunch-server-netty:$mcholepunchVersion") { isTransitive = false }

	// minecraft/loaders uses these, so we cant just implement them because it wont resolve in gradle
	deps.forEach { compileOnly(it) }
	deps.forEach { serverJarLibs(it) }
	deps.forEach { runtimeOnly(it) }
	deps.forEach { testImplementation(it) }

	// HybridSigner's ML-DSA-65, through the lightweight API only. The shipped jars carry just its relocated class
	// closure (bcMldsaClosure below), never this whole 10.3 MB jar.
	implementation("org.bouncycastle:bcprov-jdk18on:$bouncyCastleVersion")
	// Tests fabricate a CA, its leaves and its CRLs with bcpkix, so the parser meets a third party's encoding; no
	// production code may name it - core derives and signs its own TLS certificate with the JDK.
	testImplementation("org.bouncycastle:bcpkix-jdk18on:$bouncyCastleVersion")
	testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")

	hotwireMod("maven.modrinth:irenehotwire:$hotwireVersion")
	compileOnly(hotwireApi)
	testImplementation(hotwireApi)
	testRuntimeOnly("org.junit.platform:junit-platform-launcher:$junitVersion")
}

java {
	// leave it on java 17 to be compatible with older versions and we dont really need 21 there anyway
	sourceCompatibility = JavaVersion.VERSION_17
	targetCompatibility = JavaVersion.VERSION_17
	toolchain.languageVersion.set(JavaLanguageVersion.of(25))
	withSourcesJar()
}

// The stub CryptoServicesRegistrar compiled for the shaded ML-DSA closure; it is never part of core's own classes.
val bcStub =
	sourceSets.create("bcStub") {
		java.srcDir("src/bc-stub/java")
	}

dependencies {
	"bcStubCompileOnly"("org.bouncycastle:bcprov-jdk18on:$bouncyCastleVersion")
}

tasks.withType<JavaCompile> {
	options.encoding = "UTF-8"
	options.debugOptions.debugLevel = "lines,source"
}

val compressOneCrlSnapshot =
	tasks.register<CompressOneCrlTask>("compressOneCrlSnapshot") {
		source.set(layout.projectDirectory.file("src/main/onecrl/onecrl.json"))
		output.set(layout.buildDirectory.file("generated/onecrl.json.zst"))
	}

tasks.named<ProcessResources>("processResources") {
	dependsOn(compressOneCrlSnapshot)
	from(compressOneCrlSnapshot.flatMap { it.output })
}

// Relative, so every game folder a test makes keeps its own store: a test that names none must not write into the one of
// whoever runs it, nor share one with the other test processes.
val testDataRoot = "automodpack/client/data"

tasks.named<Test>("test") {
	dependsOn(rootProject.tasks.named("packLangBundle"))
	maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
	useJUnitPlatform {
		// Neither of these decides anything about the code. One needs minutes and real sockets to measure, the other needs
		// outbound internet and the cloudflared binary. Run them with -Pinclude.bench or -Pinclude.live when you want them.
		if (!providers.gradleProperty("include.bench").isPresent) excludeTags("bench")
		if (!providers.gradleProperty("include.live").isPresent) excludeTags("live")
	}
	testLogging {
		exceptionFormat = TestExceptionFormat.FULL
	}
	systemProperty("automodpack.data.root", testDataRoot)
	// ClientLeakTripwireTest scans the versioned targets' compiled classes. Ordering-only
	// (mustRunAfter, not dependsOn): version projects implement :core, so depending on their
	// tasks from here would form a project dependency cycle and break their compile classpath.
	// Only the targets this build uses: naming a task of another one would configure it, which downloads its Minecraft.
	mustRunAfter(
		provider {
			rootProject.subprojects
				.filter { it.state.executed && rootProject.file("versions/${it.name}").isDirectory }
				.map { "${it.path}:compileJava" }
		},
	)
}

val benchSystemProperties =
	listOf(
		"automodpack.bench.dir",
		"automodpack.bench.runs",
		"automodpack.bench.scale",
		"automodpack.bench.out",
		"automodpack.bench.sequential",
		"automodpack.bench.workloads",
	)

tasks.withType<Test> {
	benchSystemProperties.forEach { name -> providers.systemProperty(name).orNull?.let { systemProperty(name, it) } }
}

tasks.register<Test>("benchTest") {
	description = "Runs the opt-in update engine benchmark."
	group = "verification"
	dependsOn(tasks.named("testClasses"))
	testClassesDirs = sourceSets["test"].output.classesDirs
	classpath = sourceSets["test"].runtimeClasspath
	maxParallelForks = 1
	useJUnitPlatform { includeTags("bench") }
	filter { includeTestsMatching("pl.skidam.automodpack_core.bench.*") }
	outputs.upToDateWhen { false }
	testLogging {
		exceptionFormat = TestExceptionFormat.FULL
		showStandardStreams = true
	}
}

// Opt-in mutation audit, never part of build: ./gradlew :core:pitest -Ppit.target=pl.skidam.automodpack_core.update
// Receipt: storage alone took 6 minutes on 12 cores against every core test, so a target package is required.
val pitTarget = providers.gradleProperty("pit.target")
pitest {
	pitestVersion = versionProperty("versionPitest")
	junit5PluginVersion = versionProperty("versionPitestJunit5")
	targetClasses = pitTarget.map { listOf("$it.*") }
	targetTests = listOf("pl.skidam.automodpack_core.*")
	excludedGroups = listOf("bench", "live")
	jvmArgs = listOf("-Dautomodpack.data.root=$testDataRoot")
	threads = Runtime.getRuntime().availableProcessors()
	outputFormats = listOf("HTML", "CSV")
	timestampedReports = false
}
tasks.named("pitest") {
	doFirst { if (!pitTarget.isPresent) throw GradleException("Pass -Ppit.target=<package>, for example pl.skidam.automodpack_core.update") }
}

// The Bouncy Castle classes core's compiled code can reach, the only part of bcprov either shipped jar carries.
// CryptoServicesRegistrar is replaced by the minimal stub so the closure does not drag in ASN.1 and EC math.
val bcMldsaClosure =
	tasks.register<ShadedClosureTask>("bcMldsaClosure") {
		roots.from(sourceSets.main.map { it.output.classesDirs })
		library.from(configurations.runtimeClasspath.map { classpath -> classpath.filter { it.name == "bcprov-jdk18on-$bouncyCastleVersion.jar" } })
		stubs.from(bcStub.output.classesDirs)
		packagePrefix.set("org/bouncycastle/")
		output.set(layout.buildDirectory.dir("shaded-closure/bouncycastle"))
	}

// Configure the ShadowJar task
tasks.named<ShadowJar>("shadowJar") {
	archiveBaseName.set("automodpack-server")
	configurations = listOf(serverJarLibs)
	dependencies { exclude(dependency("org.bouncycastle:bcprov-jdk18on:.*")) }
	from(bcMldsaClosure)
	// Also rewrites Netty's optional BC hooks, which stay unused because TLS uses the JDK.
	relocate("org.bouncycastle", "amp_libs.org.bouncycastle")
	duplicatesStrategy = DuplicatesStrategy.INCLUDE
	filesNotMatching("META-INF/*.kotlin_module") {
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}

	manifest {
		attributes(
			"Main-Class" to "pl.skidam.automodpack_core.Server",
			"Implementation-Version" to project.version,
		)
	}
}

val auditServerJarBouncyCastle =
	tasks.register<ShadedClosureAuditTask>("auditServerJarBouncyCastle") {
		jar.set(tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile })
		originalPrefix.set("org/bouncycastle/")
		relocatedPrefix.set("amp_libs/org/bouncycastle/")
		maxRelocatedBytes.set(BOUNCY_CASTLE_CLOSURE_TRIPWIRE_BYTES)
		smokeClass.set("pl.skidam.automodpack_core.signing.HybridSigner")
		smokeMethod.set("generate")
	}

tasks.named("shadowJar") { finalizedBy(auditServerJarBouncyCastle) }

tasks.named("assemble") {
	dependsOn("shadowJar", auditServerJarBouncyCastle)
}
