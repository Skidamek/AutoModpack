import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.jar.JarInputStream
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry

class OneJarPackingTest {
    @Test
    fun tightZipWriterRoundTripsStoredAndDeflatedWithoutExtraFields(@TempDir dir: Path) {
        val jarPath = dir.resolve("test.jar").toFile()
        val storedPayload = "hello stored".toByteArray(StandardCharsets.UTF_8)
        val deflatedRaw = "hello deflated ".repeat(200).toByteArray(StandardCharsets.UTF_8)
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true).apply {
            setInput(deflatedRaw)
            finish()
        }
        val buf = ByteArray(deflatedRaw.size + 64)
        val deflatedLen = deflater.deflate(buf)
        deflater.end()
        val deflatedPayload = buf.copyOf(deflatedLen)
        val deflatedCrc = CRC32().apply { update(deflatedRaw) }.value

        TightZipWriter(FileOutputStream(jarPath)).use { writer ->
            writer.writeStored("a/stored.txt", storedPayload)
            writer.writePrecompressed("b/deflated.txt", ZipEntry.DEFLATED, deflatedCrc, deflatedRaw.size, deflatedPayload)
        }

        JarFile(jarPath).use { jar ->
            val stored = jar.getEntry("a/stored.txt")
            assertEquals(ZipEntry.STORED, stored.method)
            assertNull(stored.extra)
            assertArrayEquals(storedPayload, jar.getInputStream(stored).readBytes())

            val deflated = jar.getEntry("b/deflated.txt")
            assertEquals(ZipEntry.DEFLATED, deflated.method)
            assertNull(deflated.extra)
            assertArrayEquals(deflatedRaw, jar.getInputStream(deflated).readBytes())
        }
    }

    /** Forge's SecureJarHandler reads nested jar manifests through JarInputStream; mixinextras-forge 0.5.5-slim ships a top-level LICENSE_MixinExtras that sorts ahead of META-INF/. */
    @Test
    fun storeNormalizedNestedJarKeepsItsManifestVisibleToJarInputStream() {
        val manifest = Manifest().apply {
            mainAttributes.putValue("Manifest-Version", "1.0")
            mainAttributes.putValue("FMLModType", "GAMELIBRARY")
            mainAttributes.putValue("Automatic-Module-Name", "mixinextras")
            mainAttributes.putValue("Implementation-Version", "0.5.5")
        }
        val original = ByteArrayOutputStream()
        JarOutputStream(original, manifest).use { jar ->
            for (name in listOf("com/llamalad7/mixinextras/platform/forge/MixinExtrasConfigPlugin.class", "META-INF/jarjar/metadata.json", "mixinextras.init.mixins.json", "LICENSE_MixinExtras")) {
                jar.putNextEntry(ZipEntry(name))
                jar.write(name.toByteArray(StandardCharsets.UTF_8))
                jar.closeEntry()
            }
        }

        JarInputStream(ByteArrayInputStream(storeNormalizeJar(original.toByteArray()))).use { jar ->
            val attributes = jar.manifest?.mainAttributes ?: error("JarInputStream lost the nested jar's manifest")
            assertEquals("mixinextras", attributes.getValue("Automatic-Module-Name"))
            assertEquals("0.5.5", attributes.getValue("Implementation-Version"))
        }
    }

    @Test
    fun tightZipWriterRefusesAManifestAfterOtherEntries() {
        TightZipWriter(ByteArrayOutputStream()).use { writer ->
            writer.writeStored("LICENSE", ByteArray(1))
            assertThrows<IllegalStateException> { writer.writeStored(JarFile.MANIFEST_NAME, ByteArray(1)) }
        }
    }
}
