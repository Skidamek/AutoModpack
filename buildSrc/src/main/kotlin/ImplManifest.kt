import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Build-side codec for `impl/manifest.json`, the content-addressed index of the one jar's solid impl
 * blob. The digest is the SHA-1 of the UNCOMPRESSED solid, so a compressor bump cannot invalidate
 * every install's cache. The solid carries each unique entry payload exactly once: `blobs` holds
 * their lengths (offsets are prefix sums), `paths` is the deduplicated entry-path string table, and
 * each impl names its id, covered Minecraft versions, the SHA-1 and length of the STORED jar it
 * reconstructs, and one `[pathIndex, blobIndex]` pair per path, sorted by path.
 *
 * The manifest ships inside the same jar as the parser that reads it, so reader and writer can never
 * skew. The runtime's parser (core ImplManifest) is an independent implementation of the same
 * contract, so a writer bug here fails loudly there instead of both sides agreeing on a wrong
 * format. The document is written compactly because it ships STORED inside the outer jar.
 */
object ImplManifestFormat {
    const val MANIFEST_ENTRY = "impl/manifest.json"
    const val SOLID_ENTRY = "impl/all.zst"

    /** The schema this build writes and both parsers accept; bump it when the document shape changes. */
    const val FORMAT = 2

    /** One path-to-blob link inside a target: the path table and blob table are shared by every impl. */
    data class Ref(val pathIndex: Int, val blobIndex: Int)

    data class Entry(val id: String, val covers: List<String>, val sha1: String, val length: Long, val entries: List<Ref>)

    private val writer = ObjectMapper()
    private val COVER = Regex("~?\\d+(\\.\\d+){1,3}")
    private val SHA1 = Regex("[0-9a-f]{40}")

    fun write(digest: String, blobs: List<Int>, paths: List<String>, entries: List<Entry>): ByteArray =
        writer.writeValueAsBytes(
            linkedMapOf<String, Any>(
                "format" to FORMAT,
                "digest" to digest,
                "blobs" to blobs,
                "paths" to paths,
                "impls" to entries.map { entry ->
                    linkedMapOf<String, Any>(
                        "id" to entry.id,
                        "covers" to entry.covers,
                        "sha1" to entry.sha1,
                        "length" to entry.length,
                        "entries" to entry.entries.map { ref -> listOf(ref.pathIndex, ref.blobIndex) },
                    )
                },
            ),
        )

    class ParsedManifest(val format: Int, val digest: String, val blobs: List<Int>, val paths: List<String>, val entries: List<Entry>)

    /** Strict parse for the audit: any missing, mistyped or malformed field fails with a reason. */
    fun parse(bytes: ByteArray): ParsedManifest {
        fun fail(reason: String): Nothing = error("impl/manifest.json is invalid: $reason")

        fun arrayField(container: JsonNode, name: String, owner: String): JsonNode = container.get(name)?.takeIf { it.isArray } ?: fail("$owner carries no $name array")

        fun textField(container: JsonNode, name: String, owner: String): String =
            container.get(name)?.takeIf { it.isTextual }?.textValue() ?: fail("$owner carries no usable $name")

        fun longValue(node: JsonNode, what: String): Long {
            if (!node.isIntegralNumber) fail("$what is not an integer")
            return node.longValue()
        }

        fun longField(container: JsonNode, name: String, owner: String): Long =
            longValue(container.get(name) ?: fail("$owner carries no $name"), "$owner $name")

        val root = try {
            ObjectMapper().readTree(bytes)
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
        if (root == null || !root.isObject) fail("not a JSON object")
        val format = longField(root, "format", "manifest")
        if (format != FORMAT.toLong()) fail("format $format is not $FORMAT")
        val digest = textField(root, "digest", "manifest")
        if (!SHA1.matches(digest)) fail("digest $digest is not a SHA-1 hash")

        val blobs = arrayField(root, "blobs", "manifest").mapIndexed { position, node ->
            val length = longValue(node, "blob $position")
            if (length < 0 || length > Int.MAX_VALUE) fail("blob $position carries a length $length outside 0..${Int.MAX_VALUE}")
            length.toInt()
        }
        val paths = arrayField(root, "paths", "manifest").mapIndexed { position, node ->
            if (!node.isTextual) fail("path $position is not a string")
            val path = node.textValue()
            if (path.isEmpty()) fail("path $position is empty")
            path
        }
        val seenPaths = HashSet<String>()
        paths.forEachIndexed { index, path -> if (!seenPaths.add(path)) fail("path $index duplicates $path") }

        val usedPaths = BooleanArray(paths.size)
        val usedBlobs = BooleanArray(blobs.size)
        val seenIds = HashSet<String>()
        val entries = arrayField(root, "impls", "manifest").mapIndexed { position, node ->
            if (!node.isObject) fail("impl $position is not an object")
            val id = textField(node, "id", "impl $position")
            if (id.isEmpty()) fail("impl $position carries an empty id")
            if (!seenIds.add(id)) fail("impl id $id is duplicated")
            val covers = arrayField(node, "covers", "impl $id").map { cover ->
                if (!cover.isTextual) fail("impl $id carries a non-string cover")
                val coverText = cover.textValue()
                if (!COVER.matches(coverText)) fail("impl $id carries cover $coverText, neither an exact version nor a ~ dotted-prefix")
                coverText
            }
            val sha1 = textField(node, "sha1", "impl $id")
            if (!SHA1.matches(sha1)) fail("impl $id carries sha1 $sha1, not a SHA-1 hex digest")
            val length = longField(node, "length", "impl $id")
            if (length < 0) fail("impl $id carries a negative length")
            var previousPathIndex = -1
            val refs = arrayField(node, "entries", "impl $id").mapIndexed { refPosition, refNode ->
                if (!refNode.isArray || refNode.size() != 2) fail("impl $id entry $refPosition is not a [pathIndex, blobIndex] pair")
                val pathIndex = longValue(refNode.get(0), "impl $id entry $refPosition path index")
                val blobIndex = longValue(refNode.get(1), "impl $id entry $refPosition blob index")
                if (pathIndex < 0 || pathIndex >= paths.size) fail("impl $id entry $refPosition path index $pathIndex is outside the ${paths.size}-path table")
                if (blobIndex < 0 || blobIndex >= blobs.size) fail("impl $id entry $refPosition blob index $blobIndex is outside the ${blobs.size}-blob table")
                if (pathIndex <= previousPathIndex) fail("impl $id entries are not sorted by path")
                previousPathIndex = pathIndex.toInt()
                usedPaths[pathIndex.toInt()] = true
                usedBlobs[blobIndex.toInt()] = true
                Ref(pathIndex.toInt(), blobIndex.toInt())
            }
            Entry(id, covers, sha1, length, refs)
        }
        for (index in usedPaths.indices) if (!usedPaths[index]) fail("path $index is referenced by no impl")
        for (index in usedBlobs.indices) if (!usedBlobs[index]) fail("blob $index is referenced by no impl")
        return ParsedManifest(FORMAT, digest, blobs, paths, entries)
    }

    fun sha1Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes))
}
