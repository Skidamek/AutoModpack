import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import proguard.Configuration
import proguard.ConfigurationParser
import proguard.ProGuard
import java.io.File
import java.util.Properties

/**
 * Shrinks a shaded library closure with ProGuard's shrinker only: no optimization and no obfuscation, so the retained
 * classes keep their exact bytecode and names and only classes and members unreachable from [keepRules] disappear.
 * [libraryJars] supplies JDK classes for ProGuard to resolve against.
 */
@CacheableTask
abstract class ShadedClosureShrinkTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val closure: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val keepRules: RegularFileProperty

    @get:Classpath
    abstract val libraryJars: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun shrink() {
        val input = closure.get().asFile
        val out = output.get().asFile
        out.deleteRecursively()
        val configFile = temporaryDir.resolve("shrink.pro")
        configFile.writeText(
            buildString {
                appendLine("-injars ${proguardPath(input)}")
                appendLine("-outjars ${proguardPath(out)}")
                appendLine("-dontoptimize")
                appendLine("-dontobfuscate")
                appendLine("-dontwarn")
                appendLine("-ignorewarnings")
                libraryJars.files.sortedBy { it.absolutePath }.forEach { jar ->
                    appendLine("-libraryjars ${proguardPath(jar)}(!**.jar;!module-info.class)")
                }
                appendLine("-include ${proguardPath(keepRules.get().asFile)}")
            },
        )
        try {
            val configuration = Configuration()
            val parser = ConfigurationParser(configFile, Properties())
            try {
                parser.parse(configuration)
            } finally {
                parser.close()
            }
            ProGuard(configuration).execute()
        } catch (e: Exception) {
            throw GradleException("ProGuard could not shrink the shaded closure in $input", e)
        }
        val classes = out.walkTopDown().count { it.isFile && it.extension == "class" }
        if (classes == 0) throw GradleException("ProGuard left no classes under $out")
        println("Shrunk shaded closure: $classes classes")
    }

    private fun proguardPath(file: File): String {
        val path = file.absolutePath.replace('\\', '/')
        return if (path.any { it.isWhitespace() || it in "'\"()" }) "'$path'" else path
    }
}
