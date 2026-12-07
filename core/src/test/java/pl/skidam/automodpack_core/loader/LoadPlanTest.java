package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LoadPlanTest {
	@Test
	void selectKeepsTheRequestOrderAndAppliesTheLoaderPredicate(@TempDir Path root) throws IOException {
		Path modsDirectory = Files.createDirectories(root.resolve("active").resolve("mods"));
		Path c = Files.createFile(modsDirectory.resolve("c.jar"));
		Path a = Files.createFile(modsDirectory.resolve("a.jar"));
		Path b = Files.createFile(modsDirectory.resolve("b.jar"));

		ModpackLoadRequest request = new ModpackLoadRequest(modsDirectory, List.of(c, a, b, a));
		LoadPlan plan = LoadPlan.select(request, jar -> !jar.getFileName().toString().equals("b.jar"));

		assertEquals(List.of(a.toRealPath(), c.toRealPath()), plan.mods());
		assertThrows(UnsupportedOperationException.class, () -> plan.mods().add(a));
	}
}
