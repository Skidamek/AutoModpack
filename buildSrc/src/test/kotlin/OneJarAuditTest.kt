import com.fasterxml.jackson.databind.ObjectMapper
import com.github.luben.zstd.ZstdCompressCtx
import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OneJarAuditTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun releaseAuditPassesForACleanJar() {
        val jar = writeAuditJar(defaultImplEntries())
        val result = runAudit(jar)
        assertEquals(jar.fileName.toString(), result.jarName)
        assertEquals(Files.size(jar), result.byteCount)
        assertTrue(result.largestGroups.isNotEmpty())
    }

    @Test
    fun releaseAuditRejectsDevMixinPathsEntriesAndConfigEntries() {
        val autotest =
            writeAuditJar(
                defaultImplEntries() + ("pl/skidam/automodpack/client/autotest/AutoTestBridge.class" to byteArrayOf(1)),
            )
        assertAuditFails("autotest", autotest)

        val devMixin =
            writeAuditJar(
                defaultImplEntries() + ("pl/skidam/automodpack/mixin/dev/MinecraftMixin.class" to byteArrayOf(1)),
            )
        assertAuditFails("mixin/dev", devMixin)

        val devConfig = writeAuditJar(defaultImplEntries("""{"mixins":["core.A","dev.DataFixersMixin"],"client":[]}"""))
        assertAuditFails("dev.DataFixersMixin", devConfig)

        // Autotest builds keep dev mixins and still pass the audit without the release purity guard.
        val autotestJar = writeAuditJar(defaultImplEntries("""{"mixins":["dev.DataFixersMixin"]}"""))
        runAudit(autotestJar, enforceRelease = false)
    }

    @Test
    fun releaseAuditRequiresMixinConfigInEveryImpl() {
        val jar = writeAuditJar(mapOf("README.txt" to "readme".toByteArray(StandardCharsets.UTF_8)))
        assertAuditFails("automodpack-main.mixins.json", jar)
    }

    @Test
    fun auditRejectsMissingNonStoredOrCorruptOneCrlSnapshot() {
        assertAuditFails("missing", writeAuditJar(defaultImplEntries(), oneCrlBytes = null))
        assertAuditFails("STORE", writeAuditJar(defaultImplEntries(), oneCrlStore = false))
        assertAuditFails("not decodable", writeAuditJar(defaultImplEntries(), oneCrlBytes = byteArrayOf(1, 2, 3, 4)))
    }

    @Test
    fun auditRejectsCorruptSolidAndManifestDigestMismatch() {
        assertAuditFails("not decodable", writeAuditJar(defaultImplEntries(), solidFrameOverride = byteArrayOf(1, 2, 3, 4)))
        assertAuditFails("disagrees", writeAuditJar(defaultImplEntries(), digestOverride = "0".repeat(40)))
    }

    @Test
    fun forgeAuditRequiresOneSharedJarJarJarWithManifestFirstInOuterAndInnerJars() {
        val validEntries =
            mapOf(
                "automodpack-main.mixins.json" to """{"mixins":["core.A"]}""".toByteArray(StandardCharsets.UTF_8),
                "META-INF/jarjar/mixinextras-forge-0.5.5-slim.jar" to mixinextrasSlimJar(),
            )
        runAudit(writeAuditJar(validEntries, implId = "1.20.1-forge"), expectedIds = listOf("1.20.1-forge"))

        val missingJarJar = mapOf("automodpack-main.mixins.json" to validEntries.getValue("automodpack-main.mixins.json"))
        assertAuditFails(
            "exactly one",
            writeAuditJar(missingJarJar, implId = "1.20.1-forge"),
            expectedIds = listOf("1.20.1-forge"),
        )

        val twoJarJars =
            validEntries + ("META-INF/jarjar/extra.jar" to mixinextrasSlimJar())
        assertAuditFails(
            "exactly one",
            writeAuditJar(twoJarJars, implId = "1.20.1-forge"),
            expectedIds = listOf("1.20.1-forge"),
        )

        val outerNotFirst =
            validEntries + ("META-INF/jarjar/mixinextras-forge-0.5.5-slim.jar" to mixinextrasSlimJar(outerManifestFirst = false))
        assertAuditFails(
            "MANIFEST.MF",
            writeAuditJar(outerNotFirst, implId = "1.20.1-forge"),
            expectedIds = listOf("1.20.1-forge"),
        )

        val innerNotFirst =
            validEntries + ("META-INF/jarjar/mixinextras-forge-0.5.5-slim.jar" to mixinextrasSlimJar(innerManifestFirst = false))
        assertAuditFails(
            "MANIFEST.MF",
            writeAuditJar(innerNotFirst, implId = "1.20.1-forge"),
            expectedIds = listOf("1.20.1-forge"),
        )
    }

    private fun assertAuditFails(marker: String, jar: Path, expectedIds: List<String> = listOf("1.20.1-fabric")) {
        val error = assertThrows<GradleException> { runAudit(jar, expectedIds = expectedIds) }
        assertTrue(error.message!!.contains(marker), "expected '$marker' in '${error.message}'")
    }

    private fun runAudit(
        jar: Path,
        expectedIds: List<String> = listOf("1.20.1-fabric"),
        expectedProtocols: Map<String, List<Int>> = mapOf("1.20.1" to listOf(763)),
        enforceRelease: Boolean = true,
    ): OneJarAuditResult =
        OneJarAuditor(
            jarFile = jar.toFile(),
            expectedIds = expectedIds.sorted(),
            expectedProtocols = expectedProtocols,
            maxJarBytes = 5L * 1024 * 1024,
            enforceRelease = enforceRelease,
            maxMusicBytes = 32L * 1024,
            maxLangBytes = 148_000L,
        ).audit()

    private fun defaultImplEntries(mixinsJson: String = """{"mixins":["core.CommonMixin"]}"""): Map<String, ByteArray> =
        mapOf("automodpack-main.mixins.json" to mixinsJson.toByteArray(StandardCharsets.UTF_8))

    private fun writeAuditJar(
        implEntries: Map<String, ByteArray>,
        implId: String = "1.20.1-fabric",
        oneCrlBytes: ByteArray? = zstdBytes("[]".toByteArray(StandardCharsets.UTF_8)),
        oneCrlStore: Boolean = true,
        solidFrameOverride: ByteArray? = null,
        digestOverride: String? = null,
    ): Path {
        val paths = implEntries.keys.sorted()
        val blobs = paths.map { path -> implEntries.getValue(path) }
        val refs = paths.mapIndexed { index, _ -> ImplManifestFormat.Ref(index, index) }
        val solidBytes = blobs.fold(ByteArrayOutputStream()) { out, blob -> out.apply { write(blob) } }.toByteArray()
        val digest = digestOverride ?: ImplManifestFormat.sha1Hex(solidBytes)
        val jar = ByteArrayOutputStream()
        TightZipWriter(jar).use { writer ->
            for ((index, path) in paths.withIndex()) writer.writeStored(path, blobs[index])
        }
        val targetJar = jar.toByteArray()
        val manifestEntry =
            ImplManifestFormat.Entry(
                implId,
                listOf("1.20.1"),
                ImplManifestFormat.sha1Hex(targetJar),
                targetJar.size.toLong(),
                refs,
            )
        val manifestBytes = ImplManifestFormat.write(digest, blobs.map { it.size }, paths, listOf(manifestEntry))
        val headerBytes =
            ObjectMapper().writeValueAsBytes(
                linkedMapOf(
                    "format" to ImplManifestFormat.FORMAT,
                    "digest" to digest,
                    "impls" to
                        listOf(
                            linkedMapOf(
                                "id" to manifestEntry.id,
                                "covers" to manifestEntry.covers,
                                "sha1" to manifestEntry.sha1,
                                "length" to manifestEntry.length,
                            ),
                        ),
                ),
            )
        val zipEntries = mutableListOf<Pair<String, ByteArray>>()
        for (license in LICENSE_ENTRIES) zipEntries.add(license to "license".toByteArray(StandardCharsets.UTF_8))
        zipEntries.add(ImplManifestFormat.MANIFEST_ENTRY to manifestBytes)
        zipEntries.add(IMPL_HEADER_ENTRY to headerBytes)
        zipEntries.add(ImplManifestFormat.SOLID_ENTRY to (solidFrameOverride ?: zstdBytes(solidBytes)))
        zipEntries.add(PROTOCOLS_ENTRY to ObjectMapper().writeValueAsBytes(mapOf("1.20.1" to listOf(763))))
        zipEntries.add(
            LANG_BUNDLE_ENTRY to
                zstdBytes("""{"keys":["key"],"en":["value"],"locales":{"en_us":[null]}}""".toByteArray(StandardCharsets.UTF_8)),
        )
        if (oneCrlBytes != null) zipEntries.add("onecrl.json.zst" to oneCrlBytes)
        zipEntries.add("assets/automodpack/sounds/music/waiting.nb" to byteArrayOf(1, 2, 3))

        val path = dir.resolve("audit.jar")
        ZipOutputStream(Files.newOutputStream(path)).use { output ->
            for ((name, bytes) in zipEntries) {
                val store =
                    when {
                        name == "onecrl.json.zst" -> oneCrlStore
                        name.endsWith(".zst") || name == PROTOCOLS_ENTRY -> true
                        else -> false
                    }
                val entry =
                    if (store) {
                        ZipEntry(name).apply {
                            method = ZipEntry.STORED
                            size = bytes.size.toLong()
                            compressedSize = bytes.size.toLong()
                            crc = CRC32().apply { update(bytes) }.value
                        }
                    } else {
                        ZipEntry(name)
                    }
                output.putNextEntry(entry)
                output.write(bytes)
                output.closeEntry()
            }
        }
        return path
    }

    private fun mixinextrasSlimJar(outerManifestFirst: Boolean = true, innerManifestFirst: Boolean = true): ByteArray {
        val manifest = "Manifest-Version: 1.0\r\n\r\n".toByteArray(StandardCharsets.UTF_8)
        val innerEntries = mutableListOf<Pair<String, ByteArray>>()
        if (!innerManifestFirst) innerEntries.add("inner.txt" to byteArrayOf(1))
        innerEntries.add("META-INF/MANIFEST.MF" to manifest)
        innerEntries.add("com/example/Inner.class" to byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
        if (innerManifestFirst) innerEntries.add("inner.txt" to byteArrayOf(1))
        val outerEntries = mutableListOf<Pair<String, ByteArray>>()
        if (!outerManifestFirst) outerEntries.add("META-INF/jarjar/metadata.json" to "{}".toByteArray(StandardCharsets.UTF_8))
        outerEntries.add("META-INF/MANIFEST.MF" to manifest)
        outerEntries.add("META-INF/jars/MixinExtras.jar" to zipBytes(innerEntries))
        if (outerManifestFirst) outerEntries.add("META-INF/jarjar/metadata.json" to "{}".toByteArray(StandardCharsets.UTF_8))
        return zipBytes(outerEntries)
    }

    private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun zstdBytes(bytes: ByteArray): ByteArray =
        ZstdCompressCtx().use { it.setLevel(ZSTD_LEVEL).setWindowLog(ZSTD_WINDOW_LOG).compress(bytes) }

    private companion object {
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
