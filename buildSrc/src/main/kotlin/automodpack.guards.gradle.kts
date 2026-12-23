// Repo-wide source guards. formatCheck runs checkGuards; formatApply runs fixFullyQualifiedNames before spotlessApply.

plugins {
	checkstyle
}

checkstyle {
	toolVersion = providers.gradleProperty("versionCheckstyle").get()
}

tasks.register<Checkstyle>("checkJavaStyle") {
	group = "verification"
	description = "Runs the Checkstyle rules from JavaStyle.kt over every Java source."
	config = resources.text.fromString(CHECKSTYLE_RULES)
	checkstyleClasspath = configurations["checkstyle"]
	classpath = files()
	source("src/main/java", "core/src", "loader")
	include("**/*.java")
	exclude("**/build/**")
	maxWarnings = 0
	// The worker's default 512 MiB heap runs out over the whole tree; 1 GiB passes in 17 s.
	maxHeapSize = "1g"
	reports {
		xml.required = false
		html.required = false
	}
}

// Fully qualified names (e.g. `pl.skidam.automodpack_core.config.ConfigTools` or `java.util.ArrayList` used inline) bypass the import order and rot silently when packages move, so they are banned: use a proper import instead. Spotless has no built-in "FQN to import" step, so formatApply rewrites the roots that are identical on every Minecraft target (own code plus stdlib) and formatCheck fails on anything left. Loader and Minecraft packages (net.*, com.mojang, ...) and stonecutter template files (`/*?` markers) are intentionally out of scope for the rewrite: an unconditional import can break another target, so those need a human and a stonecutter-guarded import. The masking lexer and rewrite rules live in FqnImports.kt so they stay unit-testable.
tasks.register("fixFullyQualifiedNames") {
	group = "formatting"
	description = "Rewrites fully qualified names (own code plus stdlib) to imports; runs before spotlessApply."
	doLast {
		var fixed = 0
		for (root in listOf("src/main/java", "core/src", "loader")) {
			fileTree(root) { include("**/*.java") }.visit {
				if (isDirectory) return@visit
				if (path.contains("/versions/")) return@visit
				val text = file.readText()
				if (text.contains("/*?")) return@visit // Stonecutter template: needs a human and a guarded import.
				val rewritten = fixFullyQualifiedNames(text)
				if (rewritten != text) {
					file.writeText(rewritten)
					fixed++
					logger.lifecycle("Replaced fully qualified names in $path")
				}
			}
		}
		if (fixed > 0) logger.lifecycle("Replaced fully qualified names in $fixed files")
	}
}

fun trackedFiles(): List<String> =
	providers
		.exec { commandLine("git", "ls-files", "-z") }
		.standardOutput.asText
		.get()
		.split('\u0000')
		.filter { it.isNotEmpty() }

tasks.register("checkNoEmDashes") {
	group = "verification"
	description = "Fails on em-dashes in tracked text files; write two sentences or name the relation instead."
	doLast {
		val textExtensions = setOf("java", "kt", "kts", "py", "md", "mdx", "json", "toml", "yml", "yaml", "txt", "properties", "sh", "c", "h", "cfg", "mcmeta")
		val violations = mutableListOf<String>()
		for (path in trackedFiles()) {
			if (path.substringAfterLast('.', "") !in textExtensions) continue
			val file = rootDir.resolve(path)
			if (!file.isFile) continue
			file.readLines().forEachIndexed { idx, line ->
				if (line.contains('\u2014')) violations.add("$path:${idx + 1}: ${line.trim()}")
			}
		}
		if (violations.isNotEmpty()) throw GradleException("Em-dashes are forbidden; write two sentences or name the relation:\n" + violations.joinToString("\n"))
	}
}

tasks.register("checkJUnitOnlyInCore") {
	group = "verification"
	description = "Fails on test sources outside core/ and buildSrc/; move the logic into core and test it there."
	doLast {
		val allowed =
			listOf(
				"core/",
				"buildSrc/",
				// Exercises ITransformationService forwarding against real cpw.mods types, which core cannot depend on.
				"loader/modlauncher/earlyservices/src/test/java/pl/skidam/automodpack_loader_core_modlauncher/ModLauncherEarlyServiceBridgeTest.java",
			)
		val violations = trackedFiles().filter { it.contains("/src/test/") && allowed.none(it::startsWith) }
		if (violations.isNotEmpty()) throw GradleException("Tests live in core/ only; move the logic into core and test it there:\n" + violations.joinToString("\n"))
	}
}

tasks.register("checkNoBareGson") {
	group = "verification"
	description = "Fails on bare new Gson()/new GsonBuilder() outside ConfigTools; use ConfigTools.GSON or ConfigTools.COMPACT so strict enums apply everywhere."
	doLast {
		val bareGson = Regex("""\bnew\s+Gson(?:Builder)?\s*\(""")
		val violations = mutableListOf<String>()
		for (root in listOf("src/main/java", "core/src", "loader")) {
			fileTree(root) { include("**/*.java") }.visit {
				if (isDirectory) return@visit
				if (path.contains("/versions/") || path.endsWith("/ConfigTools.java")) return@visit
				file.readLines().forEachIndexed { idx, line ->
					val code = line.substringBefore("//")
					if (!code.trimStart().startsWith("*") && bareGson.containsMatchIn(code)) {
						violations.add("$path:${idx + 1}: ${line.trim()}")
					}
				}
			}
		}
		if (violations.isNotEmpty()) {
			throw GradleException(
				"Bare Gson/GsonBuilder construction is forbidden outside ConfigTools (use ConfigTools.GSON or ConfigTools.COMPACT):\n" +
					violations.sorted().joinToString("\n"),
			)
		}
	}
}

// Screens choose an action and render its result; client storage is reached only through InstalledModpackController,
// TimelineController, or ClientPreferences, and those three are named one by one: every other UI file stays guarded.
tasks.register("checkNoDirectClientStoreInUi") {
	group = "verification"
	description = "Fails when a UI file imports client storage instead of going through the pack controller."
	doLast {
		val directStore = Regex("""^import\s+pl\.skidam\.automodpack_core\.update\.Client(?:Storage|\w*Store);""")
		val wildcardStore = Regex("""^import\s+pl\.skidam\.automodpack_core\.(?:storage|update)\.\*""")
		val storeOwners = setOf("InstalledModpackController.java", "TimelineController.java", "ClientPreferences.java")
		val violations = mutableListOf<String>()
		fileTree("src/main/java/pl/skidam/automodpack/client/ui") { include("**/*.java") }.visit {
			if (isDirectory) return@visit
			if (file.name in storeOwners) return@visit
			file.readLines().forEachIndexed { idx, line ->
				if (wildcardStore.containsMatchIn(line) || directStore.containsMatchIn(line)) {
					violations.add("$path:${idx + 1}: ${line.trim()}")
				}
			}
		}
		if (violations.isNotEmpty()) {
			throw GradleException(
				"UI code must reach client storage through InstalledModpackController, not import it directly:\n" +
					violations.sorted().joinToString("\n"),
			)
		}
	}
}

tasks.register("checkNoFullyQualifiedNames") {
	group = "verification"
	description = "Fails on fully qualified names in Java sources; use imports instead."
	doLast {
		val violations = mutableListOf<String>()
		for (root in listOf("src/main/java", "core/src", "loader")) {
			fileTree(root) { include("**/*.java") }.visit {
				if (isDirectory) return@visit
				if (path.contains("/versions/")) return@visit
				for (hit in findFullyQualifiedNames(file.readText())) violations.add("$path:$hit")
			}
		}
		if (violations.isNotEmpty()) {
			throw GradleException(
				"Fully qualified names must be replaced with imports (loader/Minecraft ones need a stonecutter-guarded import):\n" + violations.sorted().joinToString("\n"),
			)
		}
	}
}

tasks.register("checkNoBareFsOps") {
	group = "verification"
	description = "Fails on bare Files.createLink, ATOMIC_MOVE, or setPosixFilePermissions outside automodpack_core/fs."
	doLast {
		val bareFsOp =
			Regex(
				"""\b(?:Files\.createLink\s*\(|StandardCopyOption\.ATOMIC_MOVE\b|Files\.setPosixFilePermissions\s*\()""",
			)
		val violations = mutableListOf<String>()
		for (root in listOf("src/main/java", "core/src/main/java", "loader")) {
			fileTree(root) { include("**/*.java") }.visit {
				if (isDirectory) return@visit
				val normalized = path.replace('\\', '/')
				if (normalized.contains("/versions/") || normalized.contains("pl/skidam/automodpack_core/fs/")) {
					return@visit
				}
				file.readLines().forEachIndexed { idx, line ->
					val code = line.substringBefore("//")
					if (!code.trimStart().startsWith("*") && bareFsOp.containsMatchIn(code)) {
						violations.add("$path:${idx + 1}: ${line.trim()}")
					}
				}
			}
		}
		if (violations.isNotEmpty()) {
			throw GradleException(
				"Bare OS/FS primitives (Files.createLink, ATOMIC_MOVE, setPosixFilePermissions) are forbidden outside automodpack_core/fs:\n" +
					violations.sorted().joinToString("\n"),
			)
		}
	}
}

tasks.register("checkGuards") {
	group = "verification"
	description = "Runs every repo-wide source guard."
	dependsOn(
		"checkNoFullyQualifiedNames",
		"checkNoBareGson",
		"checkNoBareFsOps",
		"checkNoDirectClientStoreInUi",
		"checkNoEmDashes",
		"checkJUnitOnlyInCore",
		"checkJavaStyle",
	)
}
