import org.gradle.api.attributes.java.TargetJvmVersion
import org.gradle.api.plugins.JavaPluginExtension

// NeoForge 21.x artifacts resolve only against a Java 21 consumer, 26.x against 25; ask for those
// variants explicitly instead of inheriting the Java 17 consumer attribute.
val resolveJvm = if (loaderVersion().startsWith("26.")) 25 else 21
configurations.configureEach {
	if (isCanBeResolved) attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, resolveJvm)
}

configure<JavaPluginExtension> {
	sourceCompatibility = JavaVersion.VERSION_17
	targetCompatibility = JavaVersion.VERSION_17
	toolchain.languageVersion.set(JavaLanguageVersion.of(resolveJvm))
}
