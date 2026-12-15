import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.jvm.tasks.Jar
import org.gradle.language.jvm.tasks.ProcessResources

plugins {
	idea
}

val automodpackBuildMode =
	providers
		.gradleProperty("automodpack.autotest")
		.map { "autotest" }
		.orElse("release")
val isAutotestBuild = automodpackBuildMode.get() == "autotest"

// Test-only instrumentation (AutoTestBridge + its dev mixins) must never ship in
// release jars. Exclude it from the source set for non-autotest builds, exclude
// stale compiled outputs from release archives, and strip the dev mixins from the
// config so Mixin doesn't look for the absent classes.
if (!isAutotestBuild) {
	plugins.withId("java") {
		the<SourceSetContainer>().named("main").configure {
			java.exclude(
				"pl/skidam/automodpack/client/autotest/**",
				"pl/skidam/automodpack/mixin/dev/**",
			)
		}
	}
}

// The source-set exclusion above changes the effective inputs of these tasks, but
// the build mode itself must also be an input. Otherwise Gradle can reuse a task
// result from the other mode, especially when a target is built through Stonecutter.
tasks.withType<JavaCompile>().configureEach {
	inputs.property("automodpackBuildMode", automodpackBuildMode)
	options.debugOptions.debugLevel = "lines,source"
}

tasks.withType<Jar>().configureEach {
	inputs.property("automodpackBuildMode", automodpackBuildMode)
	exclude("assets/**")
	if (!isAutotestBuild) {
		exclude(
			"pl/skidam/automodpack/client/autotest/**",
			"pl/skidam/automodpack/mixin/dev/**",
		)
	}
}

tasks.configureEach {
	if (name == "remapJar" || name == "shadowJar") {
		inputs.property("automodpackBuildMode", automodpackBuildMode)
	}
}

val langBundle = rootProject.tasks.findByName("packLangBundle") as? PackLangBundleTask
if (langBundle != null) {
	tasks.named<ProcessResources>("processResources").configure {
		dependsOn(langBundle)
		from(langBundle.outputDirectory)
	}
}

tasks.named<ProcessResources>("processResources").configure {
	inputs.property("automodpackBuildMode", automodpackBuildMode)
	exclude("assets/automodpack/lang/*.json")
	if (!isAutotestBuild) {
		doLast {
			val cfg =
				layout.buildDirectory
					.file("resources/main/automodpack-main.mixins.json")
					.get()
					.asFile
			if (cfg.exists()) {
				@Suppress("UNCHECKED_CAST")
				val parsed = JsonSlurper().parseText(cfg.readText()) as MutableMap<String, Any?>
				for (key in listOf("mixins", "client", "server")) {
					val entries = parsed[key] as? MutableList<*> ?: continue
					entries.removeAll { it is String && it.startsWith("dev.") }
				}
				cfg.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(parsed)) + "\n")
			}
		}
	}
}

idea {
	module {
		isDownloadJavadoc = true
		isDownloadSources = true
	}
}

repositories {
	maven("https://maven.fabricmc.net/")
}

tasks.named("build") {
	if (isAutotestBuild) {
		dependsOn(":autotest-fixtures:build")
	}
}
