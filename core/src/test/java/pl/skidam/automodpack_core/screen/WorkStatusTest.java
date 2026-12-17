package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.utils.WorkStatus;

/** Every new wait episode starts from a fresh phase so a previous flow's APPLYING/FINISHING cannot hide Cancel. */
class WorkStatusTest {
	@Test
	void aNewWaitingEpisodeResetsThePreviousFlowsPhaseAndProgress() {
		ScreenManager.install(new ScreenService() {
		});
		try {
			WorkStatus.phase(WorkStatus.Phase.FINISHING);
			WorkStatus.progress(7, 9);

			ScreenManager.waiting();

			assertEquals(WorkStatus.Phase.READING, WorkStatus.phase());
			assertEquals(-1, WorkStatus.completed());
			assertEquals(-1, WorkStatus.total());
		} finally {
			WorkStatus.reset();
		}
	}
}
