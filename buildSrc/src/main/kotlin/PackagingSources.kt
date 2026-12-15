import org.gradle.api.GradleException
import java.io.File
import java.nio.file.Files
import java.util.TreeMap

/** The selected targets' plain producer jars and their covered Minecraft versions. */
interface TargetImplSource {
    data class Target(val id: String, val jar: File, val covers: List<String>)

    fun targets(): List<TargetImplSource.Target>
}

/** Adapts the Gradle task input maps to the packaging seam, failing loudly on missing or uncovered targets. */
class MapTargetImplSource(
    private val implJars: Map<String, String>,
    private val implVersions: Map<String, List<String>>,
) : TargetImplSource {
    override fun targets(): List<TargetImplSource.Target> {
        val jars = implJars.mapValues { (_, path) -> File(path) }
        val missing = jars.filterValues { jar -> !jar.isFile }
        if (missing.isNotEmpty()) throw GradleException("Missing impl jars for ${missing.keys.sorted()}; build the targets first")
        val uncovered = jars.keys - implVersions.keys
        if (uncovered.isNotEmpty()) throw GradleException("No covered Minecraft versions registered for ${uncovered.sorted()}; the manifest could not say who mounts them")
        return jars.keys.sorted().map { id -> TargetImplSource.Target(id, jars.getValue(id), implVersions.getValue(id)) }
    }
}

/** The single canonical source of outer-jar assets. */
interface AssetSource {
    fun canonicalAssets(): Map<String, ByteArray>
}

/**
 * Reads the outer jar's assets once from `src/main/resources/assets`, skipping the editable loose
 * locale JSONs and appending the packed `lang.zst` built by [PackLangBundleTask].
 */
class DirectoryAssetSource(
    private val resourcesDirectory: File,
    private val langBundle: File,
) : AssetSource {
    override fun canonicalAssets(): Map<String, ByteArray> {
        val resourcesPath = resourcesDirectory.toPath()
        val assetsPath = resourcesPath.resolve("assets")
        if (!Files.isDirectory(assetsPath)) throw GradleException("Missing resources asset directory ${assetsPath.toAbsolutePath()}")
        if (!Files.isRegularFile(langBundle.toPath())) throw GradleException("Missing packed locale bundle ${langBundle.absolutePath}; run packLangBundle first")
        val assets = TreeMap<String, ByteArray>()
        Files.walk(assetsPath).use { paths ->
            paths.filter { Files.isRegularFile(it) }.sorted().forEach { path ->
                val name = resourcesPath.relativize(path).joinToString("/") { it.toString() }
                if (isLooseLocaleJson(name)) return@forEach
                if (name == LANG_BUNDLE_ENTRY) throw GradleException("Source resources must not carry $LANG_BUNDLE_ENTRY; packLangBundle generates it")
                assets[name] = Files.readAllBytes(path)
            }
        }
        assets[LANG_BUNDLE_ENTRY] = Files.readAllBytes(langBundle.toPath())
        return assets
    }
}
