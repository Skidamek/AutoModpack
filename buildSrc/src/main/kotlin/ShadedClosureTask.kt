import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

/**
 * Extracts from [library] only the classes under [packagePrefix] that our compiled [roots] reach, transitively, through
 * any class name in a constant pool. That is a superset of what can ever load (every branch, error paths included) and
 * a subset of the library, so shading it is sound without the whole jar. Only top-level class files come out: no
 * `META-INF` (signatures, services, the `versions/` multi-release duplicates). Fails if the library reaches into itself
 * through reflection, since a reflective edge is invisible here.
 */
@CacheableTask
abstract class ShadedClosureTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val roots: ConfigurableFileCollection

    @get:Classpath
    abstract val library: ConfigurableFileCollection

    /** Compiled classes that replace same-named library classes while the closure is walked and written. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val stubs: ConfigurableFileCollection

    /** Internal-name prefix of the library's classes, for example `org/bouncycastle/`. */
    @get:Input
    abstract val packagePrefix: Property<String>

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun extract() {
        val prefix = packagePrefix.get()
        val reference = Regex(Regex.escape(prefix) + "[A-Za-z0-9_/$]+")
        val jar = library.singleFile
        val out = output.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        val stubClasses = stubClasses()
        val queue = ArrayDeque<String>()
        roots.asFileTree.matching { include("**/*.class") }.files.sortedBy { it.absolutePath }.forEach { file -> referencedNames(file.readBytes(), reference).forEach(queue::add) }
        if (queue.isEmpty()) throw GradleException("No class under ${roots.files} references $prefix; drop the ${jar.name} closure instead of shipping an empty one")

        val kept = sortedSetOf<String>()
        ZipFile(jar).use { zip ->
            while (queue.isNotEmpty()) {
                val name = queue.removeFirst()
                if (name in kept) continue
                val bytes = stubClasses[name] ?: zip.getEntry("$name.class")?.let { zip.getInputStream(it).use { stream -> stream.readBytes() } } ?: continue
                kept += name
                if (REFLECTION.any { latin1(bytes).contains(it) }) throw GradleException("$name in ${jar.name} loads classes reflectively; a constant-pool closure cannot see that edge")
                File(out, "$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
                referencedNames(bytes, reference).filterNot(kept::contains).forEach(queue::add)
            }
        }
        if (kept.isEmpty()) throw GradleException("${jar.name} holds none of the $prefix classes our code references")
        println("Shaded closure of ${jar.name}: ${kept.size} classes under $prefix")
    }

    private fun stubClasses(): Map<String, ByteArray> {
        val result = sortedMapOf<String, ByteArray>()
        for (directory in stubs.files) {
            if (!directory.isDirectory) throw GradleException("Shaded closure stub input $directory is not a directory")
            directory.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { file ->
                val name = file.relativeTo(directory).invariantSeparatorsPath.removeSuffix(".class")
                if (result.put(name, file.readBytes()) != null) throw GradleException("Shaded closure stub $name appears more than once")
            }
        }
        return result
    }

    /** Class names live in CONSTANT_Utf8 entries as plain ASCII, delimited by non-identifier length and tag bytes. */
    private fun referencedNames(bytes: ByteArray, reference: Regex): Sequence<String> = reference.findAll(latin1(bytes)).map { it.value }

    private fun latin1(bytes: ByteArray) = String(bytes, StandardCharsets.ISO_8859_1)

    private companion object {
        val REFLECTION = listOf("forName", "loadClass", "ServiceLoader")
    }
}
