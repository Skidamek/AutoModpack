import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeMap
import java.util.zip.ZipInputStream

/**
 * Memoizes the two expensive packaging normalizations by raw input SHA-256: ASM class round-trips
 * keyed by `(sha256, stripDebug)` so a class shared by many targets or seen both inside a nested jar
 * and directly runs once, and recursive STORE-repacking of nested jars keyed by `sha256` so the three
 * legacy Forge targets carrying the same MixinExtras slim jar normalize it once.
 */
class NormalizedEntryCache {
    private data class ClassKey(val sha256: String, val stripDebug: Boolean)

    private val classes = HashMap<ClassKey, ByteArray>()
    private val nestedJars = HashMap<String, ByteArray>()

    fun normalizeClass(rawBytes: ByteArray, stripDebug: Boolean): ByteArray {
        val key = ClassKey(sha256Hex(rawBytes), stripDebug)
        classes[key]?.let { return it }
        val normalized = normalizeImplClass(rawBytes, stripDebug)
        classes[key] = normalized
        return normalized
    }

    fun normalizeNestedJar(rawBytes: ByteArray): ByteArray {
        val key = sha256Hex(rawBytes)
        nestedJars[key]?.let { return it }
        val normalized =
            repackNestedJar(
                rawBytes,
                normalizeNested = ::normalizeNestedJar,
                normalizeClass = { bytes -> normalizeClass(bytes, stripDebug = true) },
            )
        nestedJars[key] = normalized
        return normalized
    }
}

internal fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** Re-zips a nested jar STORED in [JAR_ENTRY_ORDER] so zstd sees uncompressed bytecode instead of deflate noise. */
internal fun storeNormalizeJar(jarBytes: ByteArray): ByteArray = NormalizedEntryCache().normalizeNestedJar(jarBytes)

private fun repackNestedJar(
    jarBytes: ByteArray,
    normalizeNested: (ByteArray) -> ByteArray,
    normalizeClass: (ByteArray) -> ByteArray,
): ByteArray {
    val entries = TreeMap<String, ByteArray>(JAR_ENTRY_ORDER)
    ZipInputStream(ByteArrayInputStream(jarBytes)).use { input ->
        generateSequence { input.nextEntry }.forEach { entry ->
            if (entry.isDirectory) return@forEach
            val bytes = input.readBytes()
            entries[entry.name] =
                when {
                    entry.name.endsWith(".jar") -> normalizeNested(bytes)
                    entry.name.endsWith(".class") -> normalizeClass(bytes)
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
