import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.jar.JarInputStream
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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
                jar.write(if (name.endsWith(".class")) classWithDebugAndSemantics() else name.toByteArray(StandardCharsets.UTF_8))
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
    fun implClassNormalizationStripsDebugAndKeepsSemanticAttributes() {
        val normalized = normalizeImplClass(classWithDebugAndSemantics())
        val state = InspectedClass()
        ClassReader(normalized).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visit(
                    version: Int,
                    access: Int,
                    name: String?,
                    signature: String?,
                    superName: String?,
                    interfaces: Array<out String>?,
                ) {
                    state.classSignature = signature
                    state.interfaces.addAll(interfaces.orEmpty())
                }

                override fun visitSource(source: String?, debug: String?) {
                    state.source = source
                }

                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                    state.classAnnotations.add(descriptor)
                    return null
                }

                override fun visitField(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    value: Any?,
                ): FieldVisitor? {
                    if (name != "value") return null
                    return object : FieldVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                            state.fieldAnnotations.add(descriptor)
                            return null
                        }
                    }
                }

                override fun visitMethod(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor? {
                    if (name != "add") return null
                    state.methodExceptions.addAll(exceptions.orEmpty())
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitParameter(name: String?, access: Int) {
                            state.parameters.add(name to access)
                        }

                        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                            state.methodAnnotations.add(descriptor)
                            return null
                        }

                        override fun visitLineNumber(line: Int, start: Label) {
                            state.lineNumbers++
                        }

                        override fun visitLocalVariable(
                            name: String?,
                            descriptor: String?,
                            signature: String?,
                            start: Label,
                            end: Label,
                            index: Int,
                        ) {
                            state.localVariables++
                        }
                    }
                }
            },
            0,
        )

        assertNull(state.source)
        assertEquals(0, state.lineNumbers)
        assertEquals(0, state.localVariables)
        assertEquals(listOf("left" to 0, "right" to Opcodes.ACC_FINAL), state.parameters)
        assertEquals(listOf("Lsample/MethodMarker;"), state.methodAnnotations)
        assertEquals(listOf("Lsample/Marker;"), state.classAnnotations)
        assertEquals(listOf("Lsample/FieldMarker;"), state.fieldAnnotations)
        assertEquals("Ljava/lang/Object;", state.classSignature)
        assertEquals(listOf("java/io/Serializable"), state.interfaces)
        assertEquals(listOf("java/io/IOException"), state.methodExceptions)
        assertArrayEquals(normalized, normalizeImplClass(normalized), "normalization must be stable")
    }

    @Test
    fun nestedJarNormalizationRecursivelyRepacksStoredAndNormalizesClasses() {
        val classBytes = classWithDebugAndSemantics()
        val innerJar = ByteArrayOutputStream()
        JarOutputStream(innerJar).use { jar ->
            jar.putNextEntry(ZipEntry("com/example/Example.class"))
            jar.write(classBytes)
            jar.closeEntry()
        }
        val outerJar = ByteArrayOutputStream()
        JarOutputStream(outerJar).use { jar ->
            jar.putNextEntry(ZipEntry("META-INF/jars/Inner.jar"))
            jar.write(innerJar.toByteArray())
            jar.closeEntry()
        }

        val normalizedOuter = storeNormalizeJar(outerJar.toByteArray())
        ZipInputStream(ByteArrayInputStream(normalizedOuter)).use { outer ->
            val innerEntry = outer.nextEntry ?: error("missing nested jar")
            assertEquals("META-INF/jars/Inner.jar", innerEntry.name)
            assertEquals(ZipEntry.STORED, innerEntry.method)
            ZipInputStream(ByteArrayInputStream(outer.readBytes())).use { inner ->
                val classEntry = inner.nextEntry ?: error("missing nested class")
                assertEquals("com/example/Example.class", classEntry.name)
                assertEquals(ZipEntry.STORED, classEntry.method)
                assertArrayEquals(normalizeImplClass(classBytes), inner.readBytes())
            }
        }
    }

    @Test
    fun solidPackerSkipsLooseLocaleJsonBeforeReadingItsBytes(@TempDir dir: Path) {
        val classBytes = classWithDebugAndSemantics()
        val payload = "loose locale payload that must never be inflated".toByteArray(StandardCharsets.UTF_8)
        val jar = ByteArrayOutputStream()
        ZipOutputStream(jar).use { output ->
            output.putNextEntry(ZipEntry("sample/Example.class"))
            output.write(classBytes)
            output.closeEntry()
            val stored =
                ZipEntry("assets/automodpack/lang/en_us.json").apply {
                    method = ZipEntry.STORED
                    size = payload.size.toLong()
                    compressedSize = payload.size.toLong()
                    crc = CRC32().apply { update(payload) }.value
                }
            output.putNextEntry(stored)
            output.write(payload)
            output.closeEntry()
            output.putNextEntry(ZipEntry("after.txt"))
            output.write("after".toByteArray(StandardCharsets.UTF_8))
            output.closeEntry()
        }
        val corrupted = jar.toByteArray()
        val payloadStart = indexOf(corrupted, payload)
        assertTrue(payloadStart >= 0)
        corrupted[payloadStart] = (corrupted[payloadStart].toInt() xor 0x01).toByte()
        val targetJar = dir.resolve("target.jar")
        Files.write(targetJar, corrupted)
        val packed =
            SolidPacker(NormalizedEntryCache()).pack(
                listOf(TargetImplSource.Target("1.20.1-fabric", targetJar.toFile(), listOf("1.20.1"))),
            )
        assertTrue(packed.paths.contains("sample/Example.class"))
        assertTrue(packed.paths.contains("after.txt"))
        assertFalse(packed.paths.any { it.startsWith("assets/") })
    }

    @Test
    fun sharedNormalizationCachePacksIdenticalSolidAndManifest(@TempDir dir: Path) {
        val classBytes = classWithDebugAndSemantics()
        val innerJar = ByteArrayOutputStream()
        ZipOutputStream(innerJar).use { jar ->
            jar.putNextEntry(ZipEntry("sample/Example.class"))
            jar.write(classBytes)
            jar.closeEntry()
            jar.putNextEntry(ZipEntry("inner.txt"))
            jar.write("inner".toByteArray(StandardCharsets.UTF_8))
            jar.closeEntry()
        }
        val outerJar = ByteArrayOutputStream()
        ZipOutputStream(outerJar).use { jar ->
            jar.putNextEntry(ZipEntry("sample/Example.class"))
            jar.write(classBytes)
            jar.closeEntry()
            jar.putNextEntry(ZipEntry("META-INF/jars/Inner.jar"))
            jar.write(innerJar.toByteArray())
            jar.closeEntry()
        }
        val targets =
            listOf("1.20.1-fabric", "1.21.1-fabric", "26.4-fabric").mapIndexed { index, id ->
                val targetJar = ByteArrayOutputStream()
                ZipOutputStream(targetJar).use { jar ->
                    jar.putNextEntry(ZipEntry("sample/Example.class"))
                    jar.write(classBytes)
                    jar.closeEntry()
                    jar.putNextEntry(ZipEntry("META-INF/jars/Outer.jar"))
                    jar.write(outerJar.toByteArray())
                    jar.closeEntry()
                }
                val file = dir.resolve("target-$index.jar")
                Files.write(file, targetJar.toByteArray())
                TargetImplSource.Target(id, file.toFile(), listOf(id.substringBeforeLast('-')))
            }
        val sharedCache = NormalizedEntryCache()
        SolidPacker(sharedCache).pack(targets)
        val packedWithSharedCache = SolidPacker(sharedCache).pack(targets)
        val packedWithFreshCache = SolidPacker(NormalizedEntryCache()).pack(targets)
        assertArrayEquals(packedWithFreshCache.solidBytes, packedWithSharedCache.solidBytes)
        assertArrayEquals(packedWithFreshCache.manifestBytes, packedWithSharedCache.manifestBytes)
    }

    @Test
    fun directoryAssetSourceSkipsLooseLocaleJsonAndAddsThePackedBundle(@TempDir dir: Path) {
        val resources = dir.resolve("resources")
        val looseLocale = resources.resolve("assets/automodpack/lang/en_us.json")
        Files.createDirectories(looseLocale.parent)
        Files.writeString(looseLocale, "{\"k\":\"v\"}")
        val texture = resources.resolve("assets/automodpack/texture.png")
        Files.write(texture, "png".toByteArray(StandardCharsets.UTF_8))
        val bundle = dir.resolve("lang.zst")
        Files.write(bundle, "frame".toByteArray(StandardCharsets.UTF_8))
        val assets = DirectoryAssetSource(resources.toFile(), bundle.toFile()).canonicalAssets()
        assertEquals(setOf("assets/automodpack/texture.png", "assets/automodpack/lang.zst"), assets.keys)
        assertArrayEquals("frame".toByteArray(StandardCharsets.UTF_8), assets.getValue("assets/automodpack/lang.zst"))
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (index in 0..haystack.size - needle.size) {
            for (offset in needle.indices) {
                if (haystack[index + offset] != needle[offset]) continue@outer
            }
            return index
        }
        return -1
    }

    @Test
    fun targetOrderSortsByParsedMinecraftVersionThenLoader() {
        val targets =
            listOf(
                "1.21.8-fabric",
                "26.4-neoforge",
                "1.21.10-fabric",
                "1.18.2-forge",
                "1.21.4-neoforge",
                "1.18.2-fabric",
                "26.1-fabric",
                "1.21.11-neoforge",
                "1.21.8-neoforge",
                "1.21.10-neoforge",
                "26.4-fabric",
            )
        assertEquals(
            listOf(
                "1.18.2-fabric",
                "1.18.2-forge",
                "1.21.4-neoforge",
                "1.21.8-fabric",
                "1.21.8-neoforge",
                "1.21.10-fabric",
                "1.21.10-neoforge",
                "1.21.11-neoforge",
                "26.1-fabric",
                "26.4-fabric",
                "26.4-neoforge",
            ),
            targets.sortedWith(TARGET_ORDER),
        )
    }

    private class InspectedClass {
        var source: String? = null
        var classSignature: String? = null
        var lineNumbers = 0
        var localVariables = 0
        val parameters = mutableListOf<Pair<String?, Int>>()
        val classAnnotations = mutableListOf<String>()
        val fieldAnnotations = mutableListOf<String>()
        val methodAnnotations = mutableListOf<String>()
        val interfaces = mutableListOf<String>()
        val methodExceptions = mutableListOf<String>()
    }

    private fun classWithDebugAndSemantics(): ByteArray {
        val writer = ClassWriter(0)
        writer.visit(
            Opcodes.V17,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL,
            "sample/Example",
            "Ljava/lang/Object;",
            "java/lang/Object",
            arrayOf("java/io/Serializable"),
        )
        writer.visitSource("Example.java", null)
        writer.visitAnnotation("Lsample/Marker;", true)?.visitEnd()
        writer.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "value", "I", null, null)?.apply {
            visitAnnotation("Lsample/FieldMarker;", false)?.visitEnd()
            visitEnd()
        }
        val method =
            writer.visitMethod(
                Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
                "add",
                "(II)I",
                null,
                arrayOf("java/io/IOException"),
            )
        method.visitParameter("left", 0)
        method.visitParameter("right", Opcodes.ACC_FINAL)
        method.visitAnnotation("Lsample/MethodMarker;", true)?.visitEnd()
        method.visitCode()
        val start = Label()
        val end = Label()
        method.visitLabel(start)
        method.visitLineNumber(42, start)
        method.visitVarInsn(Opcodes.ILOAD, 0)
        method.visitVarInsn(Opcodes.ILOAD, 1)
        method.visitInsn(Opcodes.IADD)
        method.visitInsn(Opcodes.IRETURN)
        method.visitLabel(end)
        method.visitLocalVariable("left", "I", null, start, end, 0)
        method.visitLocalVariable("right", "I", null, start, end, 1)
        method.visitMaxs(2, 2)
        method.visitEnd()
        writer.visitEnd()
        return writer.toByteArray()
    }

    @Test
    fun tightZipWriterRefusesAManifestAfterOtherEntries() {
        TightZipWriter(ByteArrayOutputStream()).use { writer ->
            writer.writeStored("LICENSE", ByteArray(1))
            assertThrows<IllegalStateException> { writer.writeStored(JarFile.MANIFEST_NAME, ByteArray(1)) }
        }
    }
}
