import com.fasterxml.jackson.databind.ObjectMapper
import com.github.luben.zstd.ZstdCompressCtx
import io.airlift.compress.zstd.ZstdInputStream
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.ByteArrayInputStream

/**
 * Packs the human-edited locale files under `src/main/resources/assets/automodpack/lang/` into the shipped
 * `assets/automodpack/lang.zst`. The JSON keeps a shared key list plus one value array per locale; a null entry
 * expands to the English value when loaded (not to "missing"), so a translation identical to en_us still shadows
 * a less specific bundled variant exactly as the loose files do. [verifyRuntimeDecodable] proves the frame decodes
 * through the same streaming aircompressor decoder the runtime uses.
 */
@CacheableTask
abstract class PackLangBundleTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val langDirectory: DirectoryProperty

    /** The pinned zstd-jni release; an input so bumping the compressor repacks the bundle. */
    @get:Input
    abstract val zstdVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun pack() {
        val directory = langDirectory.get().asFile
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".json") }?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) throw GradleException("No locale JSON files under ${directory.absolutePath}")
        val mapper = ObjectMapper()
        val locales = linkedMapOf<String, Map<String, String>>()
        for (file in files) {
            val code = file.name.removeSuffix(".json")
            val node = mapper.readTree(file)
            if (node == null || !node.isObject) throw GradleException("Locale file $file is not a JSON object")
            val entries = linkedMapOf<String, String>()
            for ((key, value) in node.properties()) {
                if (!value.isTextual) throw GradleException("Locale file $file key $key is not a string")
                entries[key] = value.textValue()
            }
            locales[code] = entries
        }
        val english = locales["en_us"] ?: throw GradleException("Missing en_us.json under ${directory.absolutePath}")
        for ((code, entries) in locales) {
            if (code == "en_us") continue
            val missing = english.keys - entries.keys
            if (missing.isNotEmpty()) throw GradleException("Locale $code is missing en_us keys: ${missing.sorted()}")
        }

        val keys = locales.values.flatMap { entries -> entries.keys }.toSortedSet().toList()
        val root = linkedMapOf<String, Any?>(
            "keys" to keys,
            "en" to keys.map { key -> english[key] },
            "locales" to linkedMapOf<String, Any?>().apply {
                for ((code, entries) in locales.toSortedMap()) {
                    put(
                        code,
                        keys.map { key ->
                            val value = entries[key]
                            when {
                                value == null -> null
                                value == english[key] -> null
                                else -> value
                            }
                        },
                    )
                }
            },
        )
        val json = mapper.writeValueAsBytes(root)
        val frame = ZstdCompressCtx().use { it.setLevel(ZSTD_LEVEL).setWindowLog(ZSTD_WINDOW_LOG).compress(json) }
        verifyRuntimeDecodable(frame, json)

        val output = outputDirectory.get().asFile.resolve("assets/automodpack/lang.zst")
        output.parentFile.mkdirs()
        output.writeBytes(frame)
        println(
            "Packed lang bundle: ${locales.size} locales, ${keys.size} keys, ${json.size} -> ${frame.size} bytes (zstd-jni ${zstdVersion.get()}, level $ZSTD_LEVEL)",
        )
    }

    private fun verifyRuntimeDecodable(frame: ByteArray, json: ByteArray) {
        val decoded = ZstdInputStream(ByteArrayInputStream(frame)).use { it.readAllBytes() }
        if (!decoded.contentEquals(json)) {
            throw GradleException("The packed lang bundle is not decodable by the runtime's streaming aircompressor decoder")
        }
    }
}
