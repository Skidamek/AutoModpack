package pl.skidam.automodpack_core.update;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;

/** What a test needs to start another JVM on its own classes. */
final class ChildJvm {
	private ChildJvm() {}

	static String command() {
		boolean windows = System.getProperty("os.name").startsWith("Windows");
		return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
	}

	static String classpath() {
		LinkedHashSet<String> entries = new LinkedHashSet<>();
		String systemPath = System.getProperty("java.class.path");
		if (systemPath != null) Collections.addAll(entries, systemPath.split(File.pathSeparator));
		ClassLoader loader = ChildJvm.class.getClassLoader();
		while (loader != null) {
			if (loader instanceof URLClassLoader urls) {
				for (URL url : urls.getURLs()) {
					if (!"file".equals(url.getProtocol())) continue;
					try {
						entries.add(Path.of(url.toURI()).toString());
					} catch (Exception ignored) {
						// Not a local classpath entry: the child only needs the file URLs.
					}
				}
			}
			loader = loader.getParent();
		}
		return String.join(File.pathSeparator, entries);
	}
}
