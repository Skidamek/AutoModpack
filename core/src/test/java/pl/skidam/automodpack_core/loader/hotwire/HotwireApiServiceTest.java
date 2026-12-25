package pl.skidam.automodpack_core.loader.hotwire;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.moon.hotwire.api.ApiStatus;
import dev.moon.hotwire.api.ChangePlan;
import dev.moon.hotwire.api.ChangeRequest;
import dev.moon.hotwire.api.HotwireApi;
import dev.moon.hotwire.api.OpeningPrompt;
import dev.moon.hotwire.api.Reason;
import dev.moon.hotwire.api.SwitchProgress;
import dev.moon.hotwire.api.SwitchResult;

import pl.skidam.automodpack_core.loader.LiveModService;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The service against Hotwire's real API types, with fakes of its interfaces and no loader or Minecraft. A fake answers
 * only the calls the service is expected to make; any other call fails the test.
 */
class HotwireApiServiceTest {
	private final FakeHotwire hotwire = new FakeHotwire();

	@AfterEach
	void clearFlag() {
		System.clearProperty(HotwireLookup.PROPERTY);
	}

	@Test
	void theFlagKeepsHotwireOut() {
		System.setProperty(HotwireLookup.PROPERTY, "false");

		assertNull(HotwireLookup.findOrNull(getClass().getClassLoader(), () -> false));
	}

	@Test
	void aCleanPlanAsksForTheJarsWithoutHotwireWritingFilesAndLoads() {
		hotwire.plan = plan(true, Reason.NONE, List.of());
		hotwire.result = done("All done.", List.of());

		LiveModService.Plan made = service().plan(List.of("zoomify"), List.of("jade"), List.of(Path.of("sodium.jar")));
		LiveModService.Result result = made.accept();

		assertEquals("", made.refusal());
		assertEquals(List.of("zoomify"), hotwire.asked.off());
		assertEquals(List.of("jade"), hotwire.asked.on());
		assertEquals(List.of(Path.of("sodium.jar")), hotwire.asked.jars());
		assertTrue(hotwire.asked.callerOwnsFiles(), "AutoModpack keeps the files: Hotwire is told it owns none");
		assertTrue(result.loaded());
		assertEquals("All done.", result.message());
	}

	@Test
	void aLoadCountsTheJarsHotwireNames() throws Exception {
		CompletableFuture<SwitchResult> loading = new CompletableFuture<>();
		CountDownLatch thirdNamed = new CountDownLatch(1);
		Iterator<String> subjects = List.of("sodium", "sodium", "", "lithium", "iris").iterator();
		hotwire.plan = plan(true, Reason.NONE, List.of());
		hotwire.loading = loading;
		hotwire.subject = () -> {
			if (subjects.hasNext()) return subjects.next();
			thirdNamed.countDown();
			return "iris";
		};
		LiveModService.Plan made = service()
				.plan(List.of(), List.of(), List.of(Path.of("a.jar"), Path.of("b.jar"), Path.of("c.jar")));

		CompletableFuture<LiveModService.Result> result = CompletableFuture.supplyAsync(made::accept);
		assertTrue(thirdNamed.await(10, TimeUnit.SECONDS));

		assertEquals(3, WorkStatus.total());
		assertEquals(2, WorkStatus.completed(), "Two jars are in and the third is loading");
		loading.complete(done("All done.", List.of()));
		assertTrue(result.get(10, TimeUnit.SECONDS).loaded());
	}

	@Test
	void aBlockedPlanSaysOnlyWhatStandsInTheWay() {
		hotwire.plan = plan(true, Reason.NEEDS_RESTART, List.of("Sodium can't be turned off!", " "));

		LiveModService.Plan made = service().plan(List.of("sodium"), List.of(), List.of());

		assertEquals("Sodium can't be turned off!", made.refusal());
		assertThrows(IllegalStateException.class, made::accept);
	}

	@Test
	void aPlanWithNoBlockerLinesNamesItsReason() {
		hotwire.plan = plan(false, Reason.REFUSED, List.of());

		assertEquals("REFUSED", service().plan(List.of("a"), List.of(), List.of()).refusal());
	}

	@Test
	void nonEmptyBlockersNeverCountAsCleanEvenWhenCanApply() {
		hotwire.plan = plan(true, Reason.NONE, List.of("Sodium needs a restart."));

		assertEquals("Sodium needs a restart.", service().plan(List.of("sodium"), List.of(), List.of()).refusal());
	}

	@Test
	void somethingLeftForTheNextStartIsNotLoaded() {
		hotwire.plan = plan(true, Reason.NONE, List.of());
		hotwire.result = done("Later.", List.of("sodium"));

		assertFalse(service().plan(List.of(), List.of(), List.of(Path.of("sodium.jar"))).accept().loaded());
	}

	@Test
	void anOlderApiIsRefusedWithoutAnOpeningPrompt() {
		hotwire.revision = 5;

		assertEquals(
				"Hotwire API revision 6 or newer is required",
				service().plan(List.of("a"), List.of(), List.of()).refusal());
		assertNull(service().openingPrompt());
	}

	@Test
	void theUnacceptedOpeningPromptCarriesHotwireTextAndOnlyAcceptRunsAccept() {
		hotwire.openingPrompt = prompt(
				new FakePrompt(
						"Before you use Hotwire", List.of("Line one.", " ", "Line two."), "I understand", 10,
						() -> hotwire.accepted.set(true)));

		LiveModService.OpeningPrompt prompt = service().openingPrompt();

		assertNotNull(prompt);
		assertEquals("Before you use Hotwire", prompt.title());
		assertEquals(List.of("Line one.", "Line two."), prompt.lines());
		assertEquals(10, prompt.waitSeconds());
		assertEquals("I understand", prompt.acceptText());
		assertFalse(hotwire.accepted.get());
		prompt.accept().run();
		assertTrue(hotwire.accepted.get());
	}

	@Test
	void anAcceptedOpeningPromptIsNotExposed() {
		assertNull(service().openingPrompt());
	}

	@Test
	void theGameThreadNeverWaitsOnHotwire() {
		HotwireApiService onGameThread = new HotwireApiService(fake(HotwireApi.class, hotwire), () -> true);

		assertThrows(IllegalStateException.class, () -> onGameThread.plan(List.of(), List.of(), List.of()));
	}

	@Test
	void anUnavailableHotwireIsRefusedWithoutPlanningOrNeedingThePrompt() {
		hotwire.status = ApiStatus.State.UNAVAILABLE;
		hotwire.statusMessage = "Hotwire cannot switch mods on this Java.";
		hotwire.openingPrompt = prompt(new FakePrompt("Title", List.of(), "Accept", 0, () -> {
			throw new AssertionError("unavailable Hotwire must not ask for acceptance");
		}));

		LiveModService.Plan made = service().plan(List.of(), List.of(), List.of());

		assertEquals("Hotwire cannot switch mods on this Java.", made.refusal());
		assertTrue(hotwire.asked == null, "unavailable Hotwire is never asked to plan");
	}

	@Test
	void aBusyHotwireIsWaitedOutBeforePlanning() {
		hotwire.status = ApiStatus.State.BUSY;
		hotwire.onIdle = () -> hotwire.status = ApiStatus.State.READY;
		hotwire.plan = plan(true, Reason.NONE, List.of());
		hotwire.result = done("All done.", List.of());

		LiveModService.Plan made = service().plan(List.of("zoomify"), List.of(), List.of());

		assertEquals("", made.refusal());
		assertEquals(1, hotwire.idleWaits);
		assertEquals(1, hotwire.plans);
	}

	@Test
	void aLibraryModHotwiresListHidesIsLeftToThePlan() {
		hotwire.plan = plan(true, Reason.NONE, List.of());
		hotwire.result = done("All done.", List.of());

		LiveModService.Plan made = service().plan(List.of("cloth-config"), List.of(), List.of());

		assertEquals("", made.refusal());
		assertEquals(List.of("cloth-config"), hotwire.asked.off());
	}

	private HotwireApiService service() {
		return new HotwireApiService(fake(HotwireApi.class, hotwire), () -> false);
	}

	private static SwitchResult done(String message, List<String> atNextStart) {
		return new SwitchResult(SwitchResult.Kind.DONE, Reason.NONE, List.of(), message, List.of(), atNextStart);
	}

	private ChangePlan plan(boolean canApply, Reason reason, List<String> blockers) {
		return fake(ChangePlan.class, new FakePlan(canApply, reason, blockers));
	}

	private static OpeningPrompt prompt(FakePrompt prompt) {
		return fake(OpeningPrompt.class, prompt);
	}

	/**
	 * {@code type} answered by {@code impl}'s public method of the same name and parameters; a default method impl
	 * lacks runs as Hotwire wrote it, and any other call fails.
	 */
	private static <T> T fake(Class<T> type, Object impl) {
		InvocationHandler handler = (proxy, method, args) -> {
			Method own;
			try {
				own = impl.getClass().getMethod(method.getName(), method.getParameterTypes());
			} catch (NoSuchMethodException e) {
				if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
				throw new AssertionError("The service called " + type.getSimpleName() + "." + method.getName());
			}
			try {
				own.setAccessible(true);
				return own.invoke(impl, args);
			} catch (InvocationTargetException e) {
				throw e.getCause();
			}
		};
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
	}

	public final class FakePlan {
		private final boolean canApply;
		private final Reason reason;
		private final List<String> blockers;

		FakePlan(boolean canApply, Reason reason, List<String> blockers) {
			this.canApply = canApply;
			this.reason = reason;
			this.blockers = blockers;
		}

		public boolean canApply() {
			return canApply;
		}

		public Reason getReason() {
			return reason;
		}

		public boolean needsReopen() {
			return false;
		}

		public List<String> getBlockers() {
			return blockers;
		}

		public CompletableFuture<SwitchResult> accept() {
			return hotwire.loading != null ? hotwire.loading : CompletableFuture.completedFuture(hotwire.result);
		}
	}

	public record FakePrompt(
			String getTitle,
			List<String> getLines,
			String getAcceptText,
			int getWaitSeconds,
			Runnable onAccept) {
		public void accept() {
			onAccept.run();
		}
	}

	public static final class FakeHotwire {
		int revision = 6;
		ApiStatus.State status = ApiStatus.State.READY;
		String statusMessage = "";
		Runnable onIdle = () -> {};
		int idleWaits;
		int plans;
		OpeningPrompt openingPrompt;
		ChangePlan plan;
		SwitchResult result;
		CompletableFuture<SwitchResult> loading;
		Supplier<String> subject = () -> "";
		ChangeRequest asked;
		final AtomicBoolean accepted = new AtomicBoolean();

		public int getRevision() {
			return revision;
		}

		public ApiStatus getStatus() {
			return new ApiStatus(status, 0, statusMessage);
		}

		public SwitchProgress getProgress() {
			return new SwitchProgress(true, 0, "", 0, 0, subject.get());
		}

		public CompletableFuture<Void> awaitIdle() {
			idleWaits++;
			onIdle.run();
			return CompletableFuture.completedFuture(null);
		}

		public OpeningPrompt findOpeningPrompt() {
			return accepted.get() ? null : openingPrompt;
		}

		public CompletableFuture<ChangePlan> planChange(ChangeRequest request) {
			asked = request;
			plans++;
			return CompletableFuture.completedFuture(plan);
		}
	}
}
