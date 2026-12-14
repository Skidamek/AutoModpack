import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.util.jar.JarFile

/**
 * Audits one shipped jar for a shaded library: nothing left at its original package, its relocated classes within the
 * byte tripwire, and a smoke call that runs the library from the jar itself, so a relocation or optimizer pass that
 * strips or misnames a class fails the build instead of a player's boot. The smoke loader's parent is the platform
 * loader, so neither the build classpath nor Gradle's own copy of the library can stand in for the shaded one.
 */
abstract class ShadedClosureAuditTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val jar: RegularFileProperty

    /** Original internal-name prefix, for example `org/bouncycastle/`; any entry under it is a leak. */
    @get:Input
    abstract val originalPrefix: Property<String>

    /** Relocated internal-name prefix whose entries are measured. */
    @get:Input
    abstract val relocatedPrefix: Property<String>

    @get:Input
    abstract val maxRelocatedBytes: Property<Long>

    /** A public static no-arg method that exercises the shaded library end to end and throws when it cannot. */
    @get:Input
    abstract val smokeClass: Property<String>

    @get:Input
    abstract val smokeMethod: Property<String>

    @TaskAction
    fun audit() {
        val file = jar.get().asFile
        val original = originalPrefix.get()
        val relocated = relocatedPrefix.get()
        var entries = 0
        var compressed = 0L
        JarFile(file).use { zip ->
            zip.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                val name = entry.name
                if (name.startsWith(original) || (name.startsWith("META-INF/versions/") && name.contains("/$original"))) {
                    throw GradleException("${file.name} carries $name unrelocated; it would collide with another copy of the library")
                }
                if (name.startsWith(relocated)) {
                    entries++
                    compressed += entry.compressedSize.coerceAtLeast(0)
                }
            }
        }
        if (entries == 0) throw GradleException("${file.name} carries nothing under $relocated; the shaded closure is missing")
        if (compressed > maxRelocatedBytes.get()) {
            throw GradleException("${file.name} carries $compressed compressed bytes under $relocated, past the ${maxRelocatedBytes.get()} byte tripwire")
        }
        println("${file.name} (${file.length()} bytes total): $entries entries, +$compressed compressed bytes under $relocated (tripwire ${maxRelocatedBytes.get()})")

        URLClassLoader(arrayOf(file.toURI().toURL()), ClassLoader.getPlatformClassLoader()).use { loader ->
            try {
                loader.loadClass(smokeClass.get()).getMethod(smokeMethod.get()).invoke(null)
            } catch (e: InvocationTargetException) {
                throw GradleException("${smokeClass.get()}.${smokeMethod.get()}() failed inside ${file.name}", e.targetException)
            } catch (e: ReflectiveOperationException) {
                throw GradleException("${smokeClass.get()}.${smokeMethod.get()}() is not callable inside ${file.name}", e)
            } catch (e: LinkageError) {
                throw GradleException("${smokeClass.get()}.${smokeMethod.get()}() cannot link inside ${file.name}", e)
            }
        }
    }
}

/**
 * Receipt (BC 1.85, Dec 2026): the ML-DSA-65 closure is 36 classes, 30189 compressed bytes in the server jar and 29755
 * in the optimized universal jar. The CryptoServicesRegistrar stub cuts the dead ASN.1 and EC math, and the
 * shrink-only ProGuard pass drops the remaining unreachable classes without optimizing or renaming the ML-DSA math.
 * The bound sits well past the measurement, so only a library bump or a wider reach into bcprov trips it.
 */
const val BOUNCY_CASTLE_CLOSURE_TRIPWIRE_BYTES = 50_000L
