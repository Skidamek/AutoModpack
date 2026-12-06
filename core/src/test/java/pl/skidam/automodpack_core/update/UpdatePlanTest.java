package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.update.UpdatePlan.Content;

class UpdatePlanTest {

	@Test
	void contentEqualToAnotherHasTheSameHash() {
		String sha1 = "0123456789abcdef0123456789abcdef01234567";
		Content sized = new Content(sha1, 42);
		Content unknownSize = new Content(sha1, -1);

		assertEquals(sized, unknownSize);
		assertEquals(sized.hashCode(), unknownSize.hashCode());

		Set<Content> contents = new HashSet<>();
		contents.add(sized);
		contents.add(unknownSize);
		assertTrue(contents.contains(new Content(sha1, 42)));
		assertEquals(1, contents.size());
	}
}
