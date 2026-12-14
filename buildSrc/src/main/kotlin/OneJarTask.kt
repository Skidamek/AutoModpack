import com.fasterxml.jackson.databind.ObjectMapper
import com.github.luben.zstd.ZstdCompressCtx
import io.airlift.compress.zstd.ZstdInputStream
import lu.luz.jzopfli.ZopfliH
import lu.luz.jzopfli.Zopfli_lib
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.TreeMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Packs the ONE published jar: the optimized universal outer plus every target's optimized impl jar
 * as one content-addressed solid zstd blob. Every non-`assets/` entry (and any nested jarjar inside
 * it, STORE-normalized and ASM-normalized so the solid sees uncompressed normalized bytecode) is
 * deduplicated by content and ordered version-major: targets by parsed Minecraft version tuple then
 * loader, entries by path, with each unique blob stored at its first reference so neighbor targets
 * share a dictionary prefix inside the compressor window while byte-identical entries cost one blob.
 * `assets/` ship once on the outer, taken from the impls while stripping (byte-identical across
 * targets, which is checked, not assumed). `impl/all.zst` is one-shot zstd level 20 over the solid,
 * compressed by the pinned zstd-jni natives (single-threaded by nature, one version everywhere, no
 * CLI on PATH) with its window capped at 8 MiB, the widest the runtime's aircompressor stream
 * decodes, and a frame header carrying the uncompressed size that decode relies on.
 * `impl/manifest.json` indexes the blob pool with a blob-length table and a deduplicated path
 * table, so it stays small and is deflated with the rest of the outer jar; `impl/header.json`
 * repeats only the per-impl resolution facts (id, covers,
 * jar SHA-1 and length), so a warm boot never parses the full manifest. Outer deflated entries use
 * pure-Java Zopfli and [TightZipWriter] (DOS-epoch timestamps, no 0x5455 extra fields, no bit-3 data
 * descriptors). `mc-protocols.json` mirrors the covers verbatim (one key per cover, a tilde key's
 * number answering the whole patch line) for the holepunch handshake.
 */
/** One-shot level 20: the measured sweet spot on the shipped solid (-19 gave up 4.9 KB more, -21/-22 under 100 bytes each, --max 905 bytes for 12 s) and single-threaded by nature, so the bytes cannot drift with core count. */
internal const val ZSTD_LEVEL = 20

/**
 * The frame's window, capped: the runtime unwraps the solid with aircompressor's *streaming* decoder, whose window
 * ceiling is 8 MiB (windowLog 23). A one-shot frame over a 27 MB solid otherwise takes the whole solid as its window and
 * the client cannot decode a byte of it. The cap costs 28 KB on the shipped solid; [OneJarTask] proves every packed
 * frame decodes through that same streaming decoder.
 */
internal const val ZSTD_WINDOW_LOG = 23

/** Zopfli iterations for outer deflated entries: deterministic per-entry, parallelized across entries. */
internal const val ZOPFLI_ITERATIONS = 5

/** The packed vanilla protocol table (covered Minecraft version to number), read by core's MinecraftProtocols for the holepunch handshake. */
const val PROTOCOLS_ENTRY = "mc-protocols.json"

/** The packed locale catalog; the loose per-locale JSON sources are human-editable inputs, not shipped entries. */
internal const val LANG_DIRECTORY_PREFIX = "assets/automodpack/lang/"
internal const val LANG_BUNDLE_ENTRY = "assets/automodpack/lang.zst"

/** The tiny resolution index (id, covers, jar SHA-1 and length per impl) that lets a warm boot skip parsing the full manifest. */
internal const val IMPL_HEADER_ENTRY = "impl/header.json"

abstract class OneJarTask : DefaultTask() {
    /** Target id (e.g. "1.20.1-fabric") to its optimized impl jar path; explicit paths so a convention drift fails loudly instead of packing stale bytes. */
    @get:Input
    abstract val implJars: MapProperty<String, String>

    /** Target id to the Minecraft versions that target covers (its `publish_versions`, exact or `~` dotted-prefix); the manifest's version-resolution source of truth. */
    @get:Input
    abstract val implVersions: MapProperty<String, List<String>>

    /** Cover to its vanilla protocol number (the covers' verbatim mirror), packed as [PROTOCOLS_ENTRY] for the holepunch handshake. */
    @get:Input
    abstract val protocols: MapProperty<String, Int>

    /** The pinned zstd-jni release; an input, so bumping the compressor repacks the jar. */
    @get:Input
    abstract val zstdVersion: Property<String>

    /** The same files as implJars, for content tracking. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val implJarFiles: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val outerJar: RegularFileProperty

    /** Release or autotest: the mode changes the impl jars' contents. */
    @get:Input
    abstract val buildMode: Property<String>

    @get:OutputFile
    abstract val oneJar: RegularFileProperty

    private data class PendingEntry(
        val name: String,
        val raw: ByteArray,
        val forceStore: Boolean,
    )

    private data class PreparedEntry(
        val name: String,
        val method: Int,
        val crc: Long,
        val uncompressedSize: Int,
        val payload: ByteArray,
    )

    @TaskAction
    fun pack() {
        val startTime = System.currentTimeMillis()
        val implJarsById = implJars.get().mapValues { File(it.value) }
        val missing = implJarsById.filterValues { jar -> !jar.isFile }
        if (missing.isNotEmpty()) throw GradleException("Missing optimized impl jars for ${missing.keys.sorted()}; build the targets first")
        val versionsById = implVersions.get()
        val uncovered = implJarsById.keys - versionsById.keys
        if (uncovered.isNotEmpty()) throw GradleException("No covered Minecraft versions registered for ${uncovered.sorted()}; the manifest could not say who mounts them")

        // assets/ entries stripped from the impls, repacked once on the outer; CRC-identical across targets is asserted.
        val outerAssets = linkedMapOf<String, ByteArray>()
        val outerAssetsCrcs = hashMapOf<String, Long>()
        val entriesById = linkedMapOf<String, Map<String, ByteArray>>()

        for (id in implJarsById.keys.sorted()) {
            val entries = TreeMap<String, ByteArray>(JAR_ENTRY_ORDER)
            ZipInputStream(FileInputStream(implJarsById.getValue(id))).use { input ->
                generateSequence { input.nextEntry }.forEach { entry ->
                    if (entry.isDirectory) return@forEach
                    val bytes = input.readBytes()
                    if (entry.name.startsWith("assets/")) {
                        if (entry.name.startsWith(LANG_DIRECTORY_PREFIX) && entry.name.endsWith(".json")) return@forEach
                        val crc = CRC32().apply { update(bytes) }.value
                        outerAssetsCrcs[entry.name]?.let { known ->
                            if (known != crc) throw GradleException("Asset ${entry.name} differs between impl jars - assets must be byte-identical across targets")
                        }
                        outerAssetsCrcs[entry.name] = crc
                        outerAssets.putIfAbsent(entry.name, bytes)
                        return@forEach
                    }
                    // Normalize bytecode and STORE-normalize nested jars (e.g. Forge's mixinextras jarjar) so zstd sees
                    // uncompressed normalized bytecode instead of deflate noise and debug metadata.
                    entries[entry.name] =
                        when {
                            entry.name.endsWith(".jar") -> storeNormalizeJar(bytes)
                            entry.name.endsWith(".class") -> normalizeImplClass(bytes, stripDebug = !entry.name.contains("/mixin/"))
                            else -> bytes
                        }
                }
            }
            entriesById[id] = entries
        }
        if (outerAssets.isEmpty()) throw GradleException("No impl jar carried assets/ - the outer would ship without lang, textures or sounds")
        if (!outerAssets.containsKey(LANG_BUNDLE_ENTRY)) throw GradleException("No impl jar carried $LANG_BUNDLE_ENTRY - the packed locale catalog was not built")

        // Content-addressed solid: every unique entry payload is stored once, ordered version-major
        // by target (parsed Minecraft version tuple then loader) and path, allocating each blob at
        // first reference. Neighbor targets share a dictionary prefix inside zstd's 8 MiB window while
        // byte-identical classes/resources/nested jars cost one blob instead of 26. A reconstructed
        // target jar keeps the JAR_ENTRY_ORDER, STORE-only shape TightZipWriter gives the optimized
        // impls, so its SHA-1 is a pure function of the manifest.
        val paths = entriesById.values.flatMap { it.keys }.toSortedSet(JAR_ENTRY_ORDER).toList()
        val pathIndexes = HashMap<String, Int>(paths.size * 2)
        for ((index, path) in paths.withIndex()) pathIndexes[path] = index

        val targetsOrdered = implJarsById.keys.sortedWith(TARGET_ORDER)
        val blobs = mutableListOf<ByteArray>()
        val blobIndexes = hashMapOf<String, Int>()
        val refsById = targetsOrdered.associateWith { mutableListOf<ImplManifestFormat.Ref>() }
        for (id in targetsOrdered) {
            for (path in paths) {
                val bytes = entriesById.getValue(id)[path] ?: continue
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

        val manifestEntries = implJarsById.keys.sorted().map { id ->
            val refs = refsById.getValue(id)
            val jar = ByteArrayOutputStream()
            TightZipWriter(jar).use { output ->
                for (ref in refs) output.writeStored(paths[ref.pathIndex], blobs[ref.blobIndex])
            }
            val jarBytes = jar.toByteArray()
            ImplManifestFormat.Entry(id, versionsById.getValue(id), ImplManifestFormat.sha1Hex(jarBytes), jarBytes.size.toLong(), refs)
        }

        // The manifest's covers are the runtime's ONLY version-to-target resolution, so two targets whose
        // match sets intersect would make that resolution order-dependent: a launch could mount either impl
        // depending on sort order. Within one target a cover subsumed by a sibling is dead weight. Both fail.
        manifestEntries.flatMap { it.covers }.forEach(Cover::parse)
        for ((loader, targets) in manifestEntries.groupBy { it.id.substringAfterLast('-') }) {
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
        for (entry in manifestEntries) {
            for ((i, coverA) in entry.covers.withIndex()) {
                for (coverB in entry.covers.subList(i + 1, entry.covers.size)) {
                    if (Cover.parse(coverA).intersects(Cover.parse(coverB))) throw GradleException("Target ${entry.id} covers $coverA and $coverB - one subsumes the other, delete the narrower one")
                }
            }
        }
        // The protocol table mirrors the covers verbatim - a tilde key's number answers the whole patch
        // line, which the runtime walks a patch's dotted prefix onto. Drift either way ships a cover whose
        // handshake has no number to send, or packs a dead key.
        val expectedProtocols = manifestEntries.flatMap { it.covers }.toSet()
        val packedProtocols = protocols.get().keys
        val protocolDiff = expectedProtocols - packedProtocols
        val protocolExtra = packedProtocols - expectedProtocols
        if (protocolDiff.isNotEmpty() || protocolExtra.isNotEmpty()) {
            throw GradleException("The [protocols] table must mirror the covers 1:1 - no protocol for ${protocolDiff.sorted()}, protocol for uncovered ${protocolExtra.sorted()}")
        }

        val zstdBinary = ZstdCompressCtx().use { it.setLevel(ZSTD_LEVEL).setWindowLog(ZSTD_WINDOW_LOG).compress(solidBytes) }
        verifyRuntimeDecodable(zstdBinary, solidBytes)
        // The digest is the UNCOMPRESSED solid's hash: it changes only when the impls change, so
        // bumping zstd-jni or the level repacks the jar without wiping every install's impl cache.
        val digest = ImplManifestFormat.sha1Hex(solidBytes)
        val manifest = ImplManifestFormat.write(digest, blobs.map { it.size }, paths, manifestEntries)
        val header = implHeader(digest, manifestEntries)

        val pending = mutableListOf<PendingEntry>()
        collectOuter(pending)
        for ((name, bytes) in outerAssets.entries.sortedBy { it.key }) {
            pending.add(PendingEntry(name, bytes, forceStore = name.endsWith(".zst")))
        }
        pending.add(PendingEntry(ImplManifestFormat.MANIFEST_ENTRY, manifest, forceStore = false))
        pending.add(PendingEntry(IMPL_HEADER_ENTRY, header, forceStore = false))
        pending.add(PendingEntry(ImplManifestFormat.SOLID_ENTRY, zstdBinary, forceStore = true))
        pending.add(PendingEntry(PROTOCOLS_ENTRY, ObjectMapper().writeValueAsString(TreeMap(protocols.get())).toByteArray(StandardCharsets.UTF_8), forceStore = true))

        // Per-entry Zopfli is pure and independent, so parallelStream keeps byte-identical output in insertion order.
        val prepared = pending.parallelStream().map(::prepareEntry).toList()

        val outputFile = oneJar.get().asFile
        // The one jar owns merged/: drop stale jars that are not this output, never the autotest
        // fixtures beside them (those live in a subdirectory listFiles never returns).
        outputFile.parentFile.listFiles()?.filter { it.isFile && it.name.endsWith(".jar") && it.name != outputFile.name }?.forEach { it.delete() }
        outputFile.parentFile.mkdirs()
        TightZipWriter(FileOutputStream(outputFile).buffered()).use { output ->
            for (entry in prepared) {
                output.writePrecompressed(entry.name, entry.method, entry.crc, entry.uncompressedSize, entry.payload)
            }
        }
        val percentSmaller = "%.1f%%".format(Locale.ROOT, (1 - zstdBinary.size.toDouble() / solidBytes.size) * 100)
        println(
            "Packed ${outputFile.parentFile.name}/${outputFile.name}: ${outputFile.length()} bytes, ${manifestEntries.size} impls, solid ${solidBytes.size} bytes from ${blobs.size} unique entries across ${paths.size} paths" +
                " -> zstd ${zstdBinary.size} bytes ($percentSmaller smaller, zstd-jni ${zstdVersion.get()}, level $ZSTD_LEVEL) (${manifestEntries.sumOf { it.length }} impl bytes), took ${System.currentTimeMillis() - startTime}ms",
        )
    }

    /** Keeps the optimizer's entry order except for the manifest, which the optimizer shuffles and JarInputStream needs first. */
    private fun collectOuter(pending: MutableList<PendingEntry>) {
        val outer = mutableListOf<PendingEntry>()
        val seen = mutableSetOf<String>()
        ZipInputStream(FileInputStream(outerJar.get().asFile)).use { input ->
            generateSequence { input.nextEntry }.forEach { entry ->
                if (entry.isDirectory) return@forEach
                if (!seen.add(entry.name)) throw GradleException("Duplicate entry ${entry.name} in the outer jar")
                val rawBytes = input.readBytes()
                val bytes = if (entry.name.endsWith(".class")) ClassLocalVarStripper.strip(rawBytes) else rawBytes
                val forceStore = entry.method == ZipEntry.STORED || entry.name.endsWith(".zst")
                outer.add(PendingEntry(entry.name, bytes, forceStore))
            }
        }
        pending.addAll(outer.sortedBy { !isJarManifest(it.name) })
    }

    private fun prepareEntry(entry: PendingEntry): PreparedEntry {
        val crc = CRC32().apply { update(entry.raw) }.value
        if (entry.forceStore || entry.raw.isEmpty() || entry.name.endsWith(".zst")) {
            return PreparedEntry(entry.name, ZipEntry.STORED, crc, entry.raw.size, entry.raw)
        }
        val deflated = zopfliDeflate(entry.raw)
        return if (deflated.size < entry.raw.size) {
            PreparedEntry(entry.name, ZipEntry.DEFLATED, crc, entry.raw.size, deflated)
        } else {
            PreparedEntry(entry.name, ZipEntry.STORED, crc, entry.raw.size, entry.raw)
        }
    }

    private fun zopfliDeflate(raw: ByteArray): ByteArray {
        val options = ZopfliH.ZopfliOptions().apply {
            numiterations = ZOPFLI_ITERATIONS
        }
        val out = arrayOf<ByteArray?>(null)
        val outSize = intArrayOf(0)
        Zopfli_lib.ZopfliCompress(options, ZopfliH.ZopfliFormat.ZOPFLI_FORMAT_DEFLATE, raw, raw.size, out, outSize)
        return out[0]!!.copyOf(outSize[0])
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

    private fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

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

/** Re-zips a nested jar STORED in [JAR_ENTRY_ORDER] so zstd sees uncompressed bytecode instead of deflate noise. */
internal fun storeNormalizeJar(jarBytes: ByteArray): ByteArray {
    val entries = TreeMap<String, ByteArray>(JAR_ENTRY_ORDER)
    ZipInputStream(ByteArrayInputStream(jarBytes)).use { input ->
        generateSequence { input.nextEntry }.forEach { entry ->
            if (entry.isDirectory) return@forEach
            val bytes = input.readBytes()
            entries[entry.name] =
                when {
                    entry.name.endsWith(".jar") -> storeNormalizeJar(bytes)
                    entry.name.endsWith(".class") -> normalizeImplClass(bytes)
                    else -> bytes
                }
        }
    }
    val out = ByteArrayOutputStream(jarBytes.size * 2)
    TightZipWriter(out).use { writer ->
        for ((name, bytes) in entries) writer.writeStored(name, bytes)
    }
    return out.toByteArray()
}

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

/**
 * Round-trips an impl class through ASM to normalize its constant pool and strip debug attributes
 * (`SourceFile`, `SourceDebugExtension`, `LineNumberTable`, `LocalVariableTable`, `LocalVariableTypeTable`).
 * ASM's `ClassReader.SKIP_DEBUG` also drops `MethodParameters`, so those are preserved by filtering
 * the debug attributes through a visitor instead while keeping every semantic attribute.
 */
internal fun normalizeImplClass(bytes: ByteArray, stripDebug: Boolean = true): ByteArray {
    val writer = ClassWriter(0)
    if (!stripDebug) {
        // Mixin classes need LineNumberTable intact so SpongePowered Mixin can distinguish
        // @Unique field initializers from constructor bodies during <init> merging.
        ClassReader(bytes).accept(writer, 0)
        return writer.toByteArray()
    }
    ClassReader(bytes).accept(
        object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitSource(source: String?, debug: String?) = Unit

            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor {
                val method = super.visitMethod(access, name, descriptor, signature, exceptions)
                return object : MethodVisitor(Opcodes.ASM9, method) {
                    override fun visitLineNumber(line: Int, start: Label) = Unit

                    override fun visitLocalVariable(
                        name: String,
                        descriptor: String,
                        signature: String?,
                        start: Label,
                        end: Label,
                        index: Int,
                    ) = Unit
                }
            }
        },
        0,
    )
    return writer.toByteArray()
}
