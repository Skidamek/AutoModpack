package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * JNI binds by symbol name, so moving or renaming a class with native methods breaks the bundled DLL without a compile
 * error, and only Windows notices. This reads the DLL's export table on any OS and compares it with the Java side.
 */
class WindowsNativesExportTest {
	private static final Pattern NATIVE_METHOD = Pattern.compile("\\bnative\\s+[\\w<>\\[\\], .]+?\\s+(\\w+)\\s*\\(");

	@Test
	void everyJavaNativeMethodHasAnExportInTheBundledDllAndViceVersa() throws IOException {
		Set<String> expected = new TreeSet<>();
		Path sources = Path.of("src/main/java");
		try (Stream<Path> files = Files.walk(sources)) {
			for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
				Matcher matcher = NATIVE_METHOD.matcher(Files.readString(file, StandardCharsets.UTF_8));
				String type = sources.relativize(file).toString().replace(file.getFileSystem().getSeparator(), ".");
				type = type.substring(0, type.length() - ".java".length());
				while (matcher.find()) expected.add("Java_" + mangle(type) + "_" + mangle(matcher.group(1)));
			}
		}
		Set<String> exported = new TreeSet<>();
		for (String name : exportNames(dllBytes())) {
			if (name.startsWith("Java_")) exported.add(name);
		}
		assertEquals(
				expected, exported,
				"rebuild the DLL with core/src/main/c/rebuild-windows-natives.sh after renaming the C exports");
	}

	/** JNI short-name mangling: '.' becomes '_', '_' becomes "_1", and anything outside ASCII letters and digits becomes "_0xxxx". */
	private static String mangle(String name) {
		StringBuilder out = new StringBuilder();
		for (char c : name.toCharArray()) {
			if (c == '.') {
				out.append('_');
			} else if (c == '_') {
				out.append("_1");
			} else if (c < 128 && Character.isLetterOrDigit(c)) {
				out.append(c);
			} else {
				out.append(String.format("_0%04x", (int) c));
			}
		}
		return out.toString();
	}

	private static byte[] dllBytes() throws IOException {
		try (InputStream in = WindowsNatives.class.getResourceAsStream(WindowsNatives.RESOURCE)) {
			assertNotNull(in, WindowsNatives.RESOURCE);
			return in.readAllBytes();
		}
	}

	/** Names from the PE32+ export directory: data directory 0, resolved through the section table. */
	private static Set<String> exportNames(byte[] dll) {
		ByteBuffer pe = ByteBuffer.wrap(dll).order(ByteOrder.LITTLE_ENDIAN);
		int header = pe.getInt(0x3C);
		assertEquals(0x00004550, pe.getInt(header), "PE signature");
		int sections = Short.toUnsignedInt(pe.getShort(header + 6));
		int optionalSize = Short.toUnsignedInt(pe.getShort(header + 20));
		int optional = header + 24;
		assertEquals(0x20B, Short.toUnsignedInt(pe.getShort(optional)), "PE32+ optional header");
		int sectionTable = optional + optionalSize;
		int exportRva = pe.getInt(optional + 112);
		int directory = fileOffset(pe, sectionTable, sections, exportRva);
		int count = pe.getInt(directory + 24);
		int namesTable = fileOffset(pe, sectionTable, sections, pe.getInt(directory + 32));
		Set<String> names = new TreeSet<>();
		for (int i = 0; i < count; i++) {
			int start = fileOffset(pe, sectionTable, sections, pe.getInt(namesTable + 4 * i));
			int end = start;
			while (dll[end] != 0) end++;
			names.add(new String(dll, start, end - start, StandardCharsets.US_ASCII));
		}
		return names;
	}

	private static int fileOffset(ByteBuffer pe, int sectionTable, int sections, int rva) {
		for (int i = 0; i < sections; i++) {
			int section = sectionTable + 40 * i;
			int virtualAddress = pe.getInt(section + 12);
			int virtualSize = Math.max(pe.getInt(section + 8), pe.getInt(section + 16));
			if (rva >= virtualAddress && rva < virtualAddress + virtualSize) {
				return rva - virtualAddress + pe.getInt(section + 20);
			}
		}
		throw new AssertionError("RVA 0x" + Integer.toHexString(rva) + " is outside every section");
	}
}
