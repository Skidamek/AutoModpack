import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.airlift.compress.zstd.ZstdInputStream
import java.util.jar.JarFile
import java.util.zip.ZipEntry

/**
 * Audits the ONE jar. Receipts: the packed one-jar measured 4093772 bytes (zstd-jni level 20 one-shot) (deflated outer assets, 26
 * STORE impls in the zstd solid, no zip directory entries), so the 5 MiB budget is the tripwire past where a good
 * build never goes, not a target. The waiting music is checked on the outer `assets/automodpack/`
 * tree - the only place assets may live (the one jar strips them from every impl, so an outer asset
 * entry is by construction the only copy). The manifest is parsed with the build-side implementation
 * while the runtime parses with core's, so a format drift fails here instead of surviving both. The
 * tiny `impl/header.json` warm-boot index is parsed here too and must agree with the manifest entry
 * for entry, or a warm boot would resolve an impl the full manifest does not describe.
 */
abstract class OneJarAuditTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val oneJar: RegularFileProperty

    /** The target ids the manifest must carry, exactly. */
    @get:Input
    abstract val expectedIds: ListProperty<String>

    /** The protocol table the packed jar must carry, exactly. */
    @get:Input
    abstract val expectedProtocols: MapProperty<String, Int>

    @get:Input
    abstract val maxJarBytes: Property<Long>

    @get:Input
    abstract val enforceReleaseSizeBudget: Property<Boolean>

    @get:Input
    abstract val maxMusicBytes: Property<Long>

    @get:Input
    abstract val maxLangBytes: Property<Long>

    @TaskAction
    fun audit() {
        val jarFile = oneJar.get().asFile
        if (!jarFile.isFile) throw GradleException("One jar not found: ${jarFile.absolutePath}")
        if (enforceReleaseSizeBudget.get() && jarFile.length() > maxJarBytes.get()) {
            throw GradleException("${jarFile.name} is ${jarFile.length()} bytes, exceeding the ${maxJarBytes.get()} byte one-jar budget")
        }

        val groupedSizes = mutableMapOf<String, Long>()
        var musicSize: Long? = null

        JarFile(jarFile).use { jar ->
            val missingLicenses = LICENSE_ENTRIES.filter { jar.getEntry(it) == null }
            if (missingLicenses.isNotEmpty()) {
                throw GradleException("${jarFile.name} is missing license entries: ${missingLicenses.joinToString()}")
            }
            val manifestEntry = jar.getEntry(ImplManifestFormat.MANIFEST_ENTRY)
                ?: throw GradleException("${ImplManifestFormat.MANIFEST_ENTRY} is missing from ${jarFile.name}")
            if (manifestEntry.method != ZipEntry.DEFLATED) throw GradleException("${ImplManifestFormat.MANIFEST_ENTRY} must be DEFLATE, not method ${manifestEntry.method}")
            val solidEntry = jar.getEntry(ImplManifestFormat.SOLID_ENTRY)
                ?: throw GradleException("${ImplManifestFormat.SOLID_ENTRY} is missing from ${jarFile.name}")
            if (solidEntry.method != ZipEntry.STORED) throw GradleException("${ImplManifestFormat.SOLID_ENTRY} must be STORE, not method ${solidEntry.method}")

            val manifest = try {
                ImplManifestFormat.parse(jar.getInputStream(manifestEntry).readBytes())
            } catch (e: IllegalStateException) {
                throw GradleException("${ImplManifestFormat.MANIFEST_ENTRY} in ${jarFile.name} does not parse: ${e.message}")
            }
            val expected = expectedIds.get().sorted()
            val actual = manifest.entries.map { it.id }.sorted()
            if (actual != expected) {
                throw GradleException("${ImplManifestFormat.MANIFEST_ENTRY} carries ${actual.joinToString()} but the build selected ${expected.joinToString()}")
            }

            val headerEntry = jar.getEntry(IMPL_HEADER_ENTRY)
                ?: throw GradleException("$IMPL_HEADER_ENTRY is missing from ${jarFile.name}")
            val header = try {
                jar.getInputStream(headerEntry).use { ObjectMapper().readTree(it) }
            } catch (e: Exception) {
                throw GradleException("$IMPL_HEADER_ENTRY in ${jarFile.name} does not parse: ${e.message}")
            }
            validateHeader(header, manifest, jarFile.name)

            val protocolsEntry = jar.getEntry(PROTOCOLS_ENTRY)
                ?: throw GradleException("$PROTOCOLS_ENTRY is missing from ${jarFile.name}")
            if (protocolsEntry.method != ZipEntry.STORED) throw GradleException("$PROTOCOLS_ENTRY must be STORE, not method ${protocolsEntry.method}")
            val packedProtocols: Map<String, Int> =
                ObjectMapper().readValue(
                    jar.getInputStream(protocolsEntry),
                    object : TypeReference<Map<String, Int>>() {},
                )
            if (packedProtocols != expectedProtocols.get()) {
                throw GradleException("$PROTOCOLS_ENTRY carries $packedProtocols but the build resolved ${expectedProtocols.get()}")
            }

            val langEntry = jar.getEntry(LANG_BUNDLE_ENTRY)
                ?: throw GradleException("$LANG_BUNDLE_ENTRY is missing from ${jarFile.name}")
            if (langEntry.method != ZipEntry.STORED) throw GradleException("$LANG_BUNDLE_ENTRY must be STORE, not method ${langEntry.method}")
            if (langEntry.size > maxLangBytes.get()) {
                throw GradleException("$LANG_BUNDLE_ENTRY in ${jarFile.name} is ${langEntry.size} bytes, exceeding the ${maxLangBytes.get()} byte budget")
            }
            validateLangBundle(jar, langEntry, jarFile.name)

            jar.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                if (entry.name.startsWith(JARJAR_PREFIX)) throw GradleException("The one jar must not nest a jar under $JARJAR_PREFIX: ${entry.name}")
                if (entry.name.endsWith(".zst") && entry.method != ZipEntry.STORED) throw GradleException("${entry.name} must be STORE, not method ${entry.method}")
                if (entry.name.startsWith(LANG_DIRECTORY_PREFIX) && entry.name.endsWith(".json")) {
                    throw GradleException("Loose locale file ${entry.name} must not ship: the one jar carries $LANG_BUNDLE_ENTRY instead")
                }
                if (entry.name == LEGACY_WAITING_MUSIC_PATH) {
                    throw GradleException("${jarFile.name} must not ship legacy $LEGACY_WAITING_MUSIC_PATH")
                }
                if (entry.name == WAITING_MUSIC_PATH) musicSize = entry.size
                val compressedSize = entry.compressedSize.coerceAtLeast(0)
                groupedSizes.merge(groupName(entry.name), compressedSize) { current, added -> current + added }
            }
        }

        val packagedMusicSize = musicSize ?: throw GradleException("$WAITING_MUSIC_PATH is missing from ${jarFile.name}")
        if (packagedMusicSize > maxMusicBytes.get()) {
            throw GradleException("Waiting music in ${jarFile.name} is $packagedMusicSize bytes, exceeding the ${maxMusicBytes.get()} byte budget")
        }

        val largestGroups = groupedSizes.entries.sortedByDescending { it.value }.take(8).joinToString { "${it.key}=${it.value}" }
        println("Audited ${jarFile.name}: ${jarFile.length()} bytes; largest groups: $largestGroups")
    }

    /** The locale bundle must decode through the runtime's streaming zstd decoder and carry the compact-array schema L10n expects. */
    private fun validateLangBundle(jar: JarFile, langEntry: ZipEntry, jarName: String) {
        val root = try {
            val decoded = ZstdInputStream(jar.getInputStream(langEntry)).use { it.readAllBytes() }
            if (decoded.isEmpty()) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName decodes to no bytes")
            ObjectMapper().readTree(decoded)
        } catch (e: GradleException) {
            throw e
        } catch (e: Exception) {
            throw GradleException("$LANG_BUNDLE_ENTRY in $jarName is not decodable by the runtime's aircompressor decoder: ${e.message}")
        }
        if (root == null || !root.isObject) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName is not a JSON object")
        val keys = root.get("keys")
        val en = root.get("en")
        val locales = root.get("locales")
        if (keys == null || !keys.isArray) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName carries no keys array")
        if (en == null || !en.isArray || en.size() != keys.size()) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName carries an en array that does not match keys")
        if (locales == null || !locales.isObject || locales.size() == 0) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName carries no locales object")
        if (!locales.has("en_us")) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName carries no en_us locale")
        val seenKeys = HashSet<String>()
        for ((index, key) in keys.withIndex()) {
            if (!key.isTextual || key.textValue().isEmpty()) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName carries a non-string key at $index")
            if (!seenKeys.add(key.textValue())) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName carries duplicate key ${key.textValue()}")
            val value = en.get(index)
            if (!value.isNull && !value.isTextual) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName carries a non-string en value for ${key.textValue()}")
        }
        for ((code, values) in locales.properties()) {
            if (!values.isArray || values.size() != keys.size()) {
                throw GradleException("$LANG_BUNDLE_ENTRY in $jarName carries a ${code} value array that does not match keys")
            }
            for (value in values) {
                if (!value.isNull && !value.isTextual) throw GradleException("$LANG_BUNDLE_ENTRY in $jarName carries a non-string $code value")
            }
        }
    }

    /** The warm-boot index must describe exactly the same impls as the manifest; a drift would resolve a different target on warm boots than on restages. */
    private fun validateHeader(header: JsonNode?, manifest: ImplManifestFormat.ParsedManifest, jarName: String) {
        if (header == null || !header.isObject) throw GradleException("$IMPL_HEADER_ENTRY in $jarName is not a JSON object")
        val format = header.get("format")
        if (format == null || !format.isIntegralNumber || format.intValue() != manifest.format) {
            throw GradleException("$IMPL_HEADER_ENTRY format ${format?.asText()} disagrees with the manifest format ${manifest.format}")
        }
        val digest = header.get("digest")
        if (digest == null || !digest.isTextual || digest.textValue() != manifest.digest) {
            throw GradleException("$IMPL_HEADER_ENTRY digest ${digest?.asText()} disagrees with the manifest digest ${manifest.digest}")
        }
        val impls = header.get("impls")
        if (impls == null || !impls.isArray) throw GradleException("$IMPL_HEADER_ENTRY carries no impls array")
        val byId = linkedMapOf<String, JsonNode>()
        for (node in impls) {
            if (!node.isObject) throw GradleException("$IMPL_HEADER_ENTRY carries a non-object impl")
            val id = node.get("id")
            if (id == null || !id.isTextual || id.textValue().isEmpty()) throw GradleException("$IMPL_HEADER_ENTRY carries no usable impl id")
            if (byId.put(id.textValue(), node) != null) throw GradleException("$IMPL_HEADER_ENTRY carries duplicate impl id ${id.textValue()}")
        }
        val expected = manifest.entries.map { it.id }.sorted()
        if (byId.keys.sorted() != expected) {
            throw GradleException("$IMPL_HEADER_ENTRY carries ${byId.keys.sorted()} but the manifest carries $expected")
        }
        for (entry in manifest.entries) {
            val node = byId.getValue(entry.id)
            val covers = node.get("covers")
            if (covers == null || !covers.isArray || covers.map { cover -> if (cover.isTextual) cover.textValue() else null } != entry.covers) {
                throw GradleException("$IMPL_HEADER_ENTRY covers of ${entry.id} disagree with the manifest")
            }
            val sha1 = node.get("sha1")
            if (sha1 == null || !sha1.isTextual || sha1.textValue() != entry.sha1) throw GradleException("$IMPL_HEADER_ENTRY sha1 of ${entry.id} disagrees with the manifest")
            val length = node.get("length")
            if (length == null || !length.isIntegralNumber || length.longValue() != entry.length) throw GradleException("$IMPL_HEADER_ENTRY length of ${entry.id} disagrees with the manifest")
        }
    }

    private fun groupName(path: String): String {
        if (path.startsWith("META-INF/")) return "META-INF"

        val parts = path.split('/')
        val segments = when {
            path.startsWith("amp_libs/org/") -> 3
            path.startsWith("amp_libs/") -> 4
            path.startsWith("pl/skidam/") -> 3
            else -> 1
        }
        return parts.take(segments).joinToString("/")
    }

    private companion object {
        const val JARJAR_PREFIX = "META-INF/jarjar/"
        const val WAITING_MUSIC_PATH = "assets/automodpack/sounds/music/waiting.nb"
        const val LEGACY_WAITING_MUSIC_PATH = "assets/automodpack/sounds/music/waiting.ogg"

        /** Every work bundled into the jar (ours and the relocated ones) ships its license text; the shadow excludes strip dependency META-INF/LICENSE* noise, so a drift here fails the audit instead of distributing an unlicensed bundle. */
        val LICENSE_ENTRIES =
            listOf(
                "META-INF/licenses/automodpack/LICENSE.txt",
                "META-INF/licenses/aircompressor/LICENSE.txt",
                "META-INF/licenses/aircompressor/NOTICE.txt",
                "META-INF/licenses/netty/LICENSE.txt",
                "META-INF/licenses/bouncycastle/LICENSE.txt",
            )
    }
}
