package pl.skidam.automodpack_core.change;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/** The order in which the file viewer lists folders. */
class ChangeBrowserProjectionTest {
	@Test
	void modsComeBeforeTheOtherFolders() {
		List<ChangeSet.Change> changes = Stream
				.of(
						"config/b/c.txt", "resourcepacks/a.zip", "config-old/a.txt", "mods/a.jar", "config/a.txt",
						"servers.dat")
				.map(
						path -> new ChangeSet.Change(
								path, ChangeSet.Kind.ADDED,
								List.of(
										new ChangeSet.Occurrence(
												"catalogue", path, 1, null, null, "0".repeat(40), null, List.of(),
												List.of()))))
				.toList();
		assertEquals(
				List.of(
						"servers.dat", "mods", "mods/a.jar", "config", "config/a.txt", "config/b", "config/b/c.txt",
						"config-old", "config-old/a.txt", "resourcepacks", "resourcepacks/a.zip"),
				ChangeBrowserProjection
						.project(
								ChangeSet.of(changes), new ChangeBrowserProjection.Filter("", Set.of(), Set.of(), null))
						.rows()
						.stream()
						.map(ChangeBrowserProjection.Row::path)
						.toList());
	}
}
