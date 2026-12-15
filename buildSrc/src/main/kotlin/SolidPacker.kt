import com.fasterxml.jackson.databind.ObjectMapper
import com.github.luben.zstd.ZstdCompressCtx
import io.airlift.compress.zstd.ZstdInputStream
import org.gradle.api.GradleException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.TreeMap
import java.util.zip.ZipFile

/**
 * Packs every target impl jar into one content-addressed solid zstd blob. Class entries are
 * normalized through ASM before content deduplication so the solid sees uncompressed normalized
 * bytecode instead of deflate noise and debug metadata; `/mixin/` classes keep their line numbers
 * while other classes keep `MethodParameters` and all semantic attributes. Nested jars are
 * STORE-normalized recursively with their manifest first. Targets are ordered version-major by
 * parsed Minecraft version tuple then loader, entries by path, with each unique blob stored at its
 * first reference so neighbor targets share a dictionary prefix inside the compressor window while
 * byte-identical entries cost one blob.
 *
 * `impl/all.zst` is one-shot zstd level 20 over the solid, compressed by the pinned zstd-jni natives
 * with its window capped at 8 MiB, the widest the runtime's aircompressor stream decodes, and a
 * frame header carrying the uncompressed size that decode relies on. `impl/manifest.json` indexes
 * the blob pool with a blob-length table and a deduplicated path table; `impl/header.json` repeats
 * only the per-impl resolution facts (id, covers, jar SHA-1 and length).
 */
/** One-shot level 20: the measured sweet spot on the shipped solid (-19 gave up 4.9 KB more, -21/-22 under 100 bytes each, --max 905 bytes for 12 s) and single-threaded by nature, so the bytes cannot drift with core count. */
internal const val ZSTD_LEVEL = 20

/**
 * The frame's window, capped: the runtime unwraps the solid with aircompressor's *streaming* decoder, whose window
 * ceiling is 8 MiB (windowLog 23). A one-shot frame over a 27 MB solid otherwise takes the whole solid as its window and
 * the client cannot decode a byte of it. The cap costs 28 KB on the shipped solid; [SolidPacker] proves every packed
 * frame decodes through that same streaming decoder.
 */
internal const val ZSTD_WINDOW_LOG = 23

/** The packed vanilla protocol table (covered Minecraft version to number), read by core's MinecraftProtocols for the holepunch handshake. */
const val PROTOCOLS_ENTRY = "mc-protocols.json"

/** The packed locale catalog; the loose per-locale JSON sources are human-editable inputs, not shipped entries. */
internal const val LANG_DIRECTORY_PREFIX = "assets/automodpack/lang/"
internal const val LANG_BUNDLE_ENTRY = "assets/automodpack/lang.zst"

/** The tiny resolution index (id, covers, jar SHA-1 and length per impl) that lets a warm boot skip parsing the full manifest. */
internal const val IMPL_HEADER_ENTRY = "impl/header.json"

/** The result of one solid pack: uncompressed solid, verified zstd frame, manifest and warm-boot header bytes. */
class PackedSolid(
    val solidBytes: ByteArray,
    val zstdFrame: ByteArray,
    val digest: String,
    val manifestBytes: ByteArray,
    val headerBytes: ByteArray,
    val manifestEntries: List<ImplManifestFormat.Entry>,
    val blobLengths: List<Int>,
    val paths: List<String>,
) {
    val uniqueBlobCount: Int get() = blobLengths.size
    val implBytes: Long get() = manifestEntries.sumOf { it.length }
}

class SolidPacker(
    private val normalizer: NormalizedEntryCache,
) {
    fun pack(targets: List<TargetImplSource.Target>): PackedSolid {
        if (targets.isEmpty()) throw GradleException("No impl targets to pack")
        val targetsById = targets.associateBy { it.id }
        if (targetsById.size != targets.size) throw GradleException("Duplicate impl targets: ${targets.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys.sorted()}")

        val entriesById = linkedMapOf<String, TreeMap<String, ByteArray>>()
        for (target in targets.sortedBy { it.id }) {
            val entries = TreeMap<String, ByteArray>(JAR_ENTRY_ORDER)
            ZipFile(target.jar).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.isDirectory) continue
                    // Check skips before opening the entry stream so skipped payloads are never read or inflated.
                    if (skipImplEntry(entry.name)) continue
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    entries[entry.name] =
                        when {
                            entry.name.endsWith(".jar") -> normalizer.normalizeNestedJar(bytes)
                            entry.name.endsWith(".class") -> normalizer.normalizeClass(bytes, stripDebug = !entry.name.contains("/mixin/"))
                            else -> bytes
                        }
                }
            }
            entriesById[target.id] = entries
        }

        // Content-addressed solid: every unique entry payload is stored once, ordered version-major
        // by target (parsed Minecraft version tuple then loader) and path, allocating each blob at
        // first reference. Neighbor targets share a dictionary prefix inside zstd's 8 MiB window while
        // byte-identical classes/resources/nested jars cost one blob instead of 26. A reconstructed
        // target jar keeps the JAR_ENTRY_ORDER, STORE-only shape TightZipWriter gives the impls, so
        // its SHA-1 is a pure function of the manifest.
        val paths = entriesById.values.flatMap { it.keys }.toSortedSet(JAR_ENTRY_ORDER).toList()
        val pathIndexes = HashMap<String, Int>(paths.size * 2)
        for ((index, path) in paths.withIndex()) pathIndexes[path] = index

        val targetsOrdered = targetsById.keys.sortedWith(TARGET_ORDER)
        val blobs = mutableListOf<ByteArray>()
        val blobIndexes = hashMapOf<String, Int>()
        val refsById = targetsOrdered.associateWith { mutableListOf<ImplManifestFormat.Ref>() }
        for (id in targetsOrdered) {
            val entries = entriesById.getValue(id)
            for (path in paths) {
                val bytes = entries[path] ?: continue
                val blobIndex = blobIndexes.getOrPut(sha256Hex(bytes)) {
                    blobs.add(bytes)
                    blobs.size - 1
                }
                refsById.getValue(id).add(ImplManifestFormat.Ref(pathIndexes.getValue(path), blobIndex))
            }
        }

        val solid = ByteArrayOutputStream()
        for (blob in blobs) solid.write(blob)
        val solidBytes = solid.toByteArray()

        val manifestEntries = targetsById.keys.sorted().map { id ->
            val refs = refsById.getValue(id)
            val jar = ByteArrayOutputStream()
            TightZipWriter(jar).use { output ->
                for (ref in refs) output.writeStored(paths[ref.pathIndex], blobs[ref.blobIndex])
            }
            val jarBytes = jar.toByteArray()
            ImplManifestFormat.Entry(id, targetsById.getValue(id).covers, ImplManifestFormat.sha1Hex(jarBytes), jarBytes.size.toLong(), refs)
        }
        validateCovers(manifestEntries)

        val zstdBinary = ZstdCompressCtx().use { it.setLevel(ZSTD_LEVEL).setWindowLog(ZSTD_WINDOW_LOG).compress(solidBytes) }
        verifyRuntimeDecodable(zstdBinary, solidBytes)
        // The digest is the UNCOMPRESSED solid's hash: it changes only when the impls change, so
        // bumping zstd-jni or the level repacks the jar without wiping every install's impl cache.
        val digest = ImplManifestFormat.sha1Hex(solidBytes)
        val manifest = ImplManifestFormat.write(digest, blobs.map { it.size }, paths, manifestEntries)
        val header = implHeader(digest, manifestEntries)
        return PackedSolid(solidBytes, zstdBinary, digest, manifest, header, manifestEntries, blobs.map { it.size }, paths)
    }

    private fun validateCovers(entries: List<ImplManifestFormat.Entry>) {
        // The manifest's covers are the runtime's ONLY version-to-target resolution, so two targets whose
        // match sets intersect would make that resolution order-dependent: a launch could mount either impl
        // depending on sort order. Within one target a cover subsumed by a sibling is dead weight. Both fail.
        entries.flatMap { it.covers }.forEach(Cover::parse)
        for ((loader, targets) in entries.groupBy { it.id.substringAfterLast('-') }) {
            for ((i, a) in targets.withIndex()) {
                for (b in targets.subList(i + 1, targets.size)) {
                    for (coverA in a.covers) {
                        for (coverB in b.covers) {
                            if (Cover.parse(coverA).intersects(Cover.parse(coverB))) {
                                throw GradleException("Minecraft $coverA and $coverB on $loader are covered by both ${a.id} and ${b.id} - impl selection would be ambiguous")
                            }
                        }
                    }
                }
            }
        }
        for (entry in entries) {
            for ((i, coverA) in entry.covers.withIndex()) {
                for (coverB in entry.covers.subList(i + 1, entry.covers.size)) {
                    if (Cover.parse(coverA).intersects(Cover.parse(coverB))) throw GradleException("Target ${entry.id} covers $coverA and $coverB - one subsumes the other, delete the narrower one")
                }
            }
        }
    }

    /**
     * The warm-boot index: the manifest's format, solid digest and per-impl resolution facts, with none of the blob or
     * entry tables. [OneJarAuditTask] proves it agrees with the full manifest entry for entry.
     */
    private fun implHeader(digest: String, entries: List<ImplManifestFormat.Entry>): ByteArray =
        ObjectMapper().writeValueAsBytes(
            linkedMapOf(
                "format" to ImplManifestFormat.FORMAT,
                "digest" to digest,
                "impls" to entries.map { entry ->
                    linkedMapOf(
                        "id" to entry.id,
                        "covers" to entry.covers,
                        "sha1" to entry.sha1,
                        "length" to entry.length,
                    )
                },
            ),
        )

    /**
     * The client unpacks the solid with aircompressor's streaming decoder (ImplStore's restage reads the ZIP entry as a
     * stream), not its one-shot twin: the two disagree on which frames they accept, so this decodes through the streaming
     * one, from the same byte stream the client sees. A frame it would refuse fails the build here instead of on install.
     */
    private fun verifyRuntimeDecodable(frame: ByteArray, solid: ByteArray) {
        val decoded = ZstdInputStream(ByteArrayInputStream(frame)).use { it.readAllBytes() }
        if (!decoded.contentEquals(solid)) {
            throw GradleException("The packed solid is not decodable by the client's streaming aircompressor decoder (got ${decoded.size} of ${solid.size} bytes)")
        }
    }
}

internal fun isLooseLocaleJson(name: String): Boolean = name.startsWith(LANG_DIRECTORY_PREFIX) && name.endsWith(".json")

/** Loose locale JSONs and every other `assets/` path ship once from [AssetSource], never inside the solid. */
internal fun skipImplEntry(name: String): Boolean = isLooseLocaleJson(name) || name.startsWith("assets/")

/**
 * Orders target ids by parsed Minecraft version tuple, then loader. Plain lexicographic order puts
 * 1.21.11 next to 1.21.1 instead of 1.21.10/1.21.8, splitting neighboring targets apart in the solid.
 */
internal val TARGET_ORDER: Comparator<String> =
    Comparator { a, b ->
        val versionA = parseTargetVersion(a)
        val versionB = parseTargetVersion(b)
        val length = maxOf(versionA.size, versionB.size)
        for (index in 0 until length) {
            val left = versionA.getOrElse(index) { 0L }
            val right = versionB.getOrElse(index) { 0L }
            if (left != right) return@Comparator left.compareTo(right)
        }
        a.substringAfterLast('-').compareTo(b.substringAfterLast('-'))
    }

private fun parseTargetVersion(id: String): List<Long> = id.substringBeforeLast('-').split('.').map { it.toLong() }
