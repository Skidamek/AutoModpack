package pl.skidam.automodpack_core.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Download;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Group;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.host.ServerScreenJsons.State;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.protocol.netty.ActivityTracker;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.update.ClientStorage;

/** The Server screen's requests: who may make them, what they change, and what a reply may carry. */
class ServerScreenHostTest extends HostHarness {
	private final FakePlayer player = new FakePlayer();
	private Executor worker = Runnable::run;
	private int sharingChanges;

	@Test
	void aPlayerWhoIsNoOperatorChangesNothing() throws Exception {
		publishTwoVersions();
		server.start();
		write("three");
		addFolder("extra");
		String config = config();
		String token = token();
		String journal = journal();
		player.manages = false;

		for (Action action : Action.values()) {
			Reply reply = ask(action, request -> {
				request.seq = 1;
				request.guard = token;
				request.packId = "";
				request.notice = HostCommands.Notice.FORCE;
			});
			assertEquals(Result.DENIED, reply.result, action.name());
			assertNull(reply.state, action.name());
			assertNull(reply.history, action.name());
			assertNull(reply.preview, action.name());
		}

		assertFalse(host().open(player));
		assertEquals(token, token());
		assertEquals(journal, journal());
		assertEquals(config, config());
		assertTrue(executor.restorableVersions().contains(1L));
		assertTrue(server.isRunning());
		assertEquals(0, sharingChanges);
		assertEquals("", sink.text());
	}

	@Test
	void anOperatorWhoLosesTheRightMeanwhileLearnsNothingMore() throws Exception {
		publishTwoVersions();
		Queue<Runnable> queued = new ArrayDeque<>();
		worker = queued::add;
		send(Action.HISTORY, request -> {});
		player.manages = false;
		queued.remove().run();

		assertEquals(Result.DENIED, player.last().result);
		assertNull(player.last().history);
	}

	@Test
	void anActionStillWaitingWhenTheRightIsLostNeverRuns() throws Exception {
		publishTwoVersions();
		server.start();
		String guard = ask(Action.PREVIEW, request -> request.seq = 1).preview.guard;
		String token = token();
		Queue<Runnable> queued = new ArrayDeque<>();
		worker = queued::add;
		send(Action.STOP, request -> {});
		send(Action.REVERT, request -> {
			request.seq = 1;
			request.guard = guard;
		});
		player.manages = false;
		queued.forEach(Runnable::run);

		assertTrue(server.isRunning());
		assertEquals(token, token());
	}

	@Test
	void anotherVersionInTheMeantimeStopsEveryGuardedChange() throws Exception {
		publishTwoVersions();
		String guard = ask(Action.HISTORY, request -> {}).history.guard;
		write("three");
		executor.publish("Third");
		String journal = journal();

		for (Action action : List.of(Action.REVERT, Action.NOTES, Action.CLEANUP)) {
			assertEquals(Result.CHANGED, ask(action, request -> {
				request.seq = 1;
				request.guard = guard;
				request.notes = "Mine";
			}).result, action.name());
			assertEquals(Result.CHANGED, ask(action, request -> request.seq = 1).result, action.name());
		}
		assertEquals(journal, journal());
		assertTrue(executor.restorableVersions().contains(1L));
	}

	@Test
	void replacesTheCurrentNotesAndDeletesOldFiles() throws Exception {
		publishTwoVersions();
		String guard = ask(Action.HISTORY, request -> {}).history.guard;
		assertEquals(Result.OK, ask(Action.NOTES, request -> {
			request.guard = guard;
			request.notes = "Better";
		}).result);
		assertEquals("Better", ask(Action.HISTORY, request -> {}).history.entries.get(1).notes);
		assertFalse(ask(Action.HISTORY, request -> {}).history.notesFromFile);
		Files.writeString(
				gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve(StoragePaths.PATCH_NOTES_FILE), "Next");
		assertTrue(ask(Action.HISTORY, request -> {}).history.notesFromFile);

		ServerScreenJsons.Storage storage = ask(Action.STORAGE, request -> request.seq = 1).storage;
		assertEquals(1, storage.lostVersions);
		assertTrue(storage.deletedFiles > 0);
		assertTrue(executor.restorableVersions().contains(1L), "measuring deletes nothing");
		assertEquals(Result.FAILED, ask(Action.STORAGE, request -> {}).result);
		assertEquals(Result.OK, ask(Action.CLEANUP, request -> {
			request.seq = 1;
			request.guard = guard;
		}).result);
		assertFalse(executor.restorableVersions().contains(1L));
	}

	@Test
	void listsAndImportsGroups() throws Exception {
		publishTwoVersions();
		assertEquals(Result.NO_CHANGES, ask(Action.IMPORT, request -> {}).result);
		addFolder("extra");
		addFolder("later");
		assertEquals(List.of("extra", "later"), ask(Action.GROUPS, request -> {}).newFolders);
		assertEquals(List.of("extra"), ask(Action.IMPORT, request -> request.group = "extra").imported);
		assertEquals(List.of("later"), ask(Action.GROUPS, request -> {}).newFolders);
		assertEquals(List.of(), ask(Action.IMPORT, request -> request.group = "../main").imported);

		Reply listed = ask(Action.GROUPS, request -> {}).validated();
		assertEquals(Set.of("main", "extra"), listed.groupManifest().groups().keySet());
		List<ServerScreenJsons.Group> groups = listed.groups;
		assertEquals(List.of("main", "extra"), groups.stream().map(group -> group.id).toList());
		assertEquals(1, groups.get(0).files);
		assertFalse(groups.get(1).published);

		ServerScreenJsons.GroupDetail main = ask(Action.GROUP, request -> request.group = "main").group;
		assertEquals(1, main.files.changes().size());
		assertTrue(main.rules.leavesOutServerMods);
		assertTrue(main.rules.editable.contains("options.txt"), "the pack's own rules apply to every group");
		assertFalse(main.undeclared);
		assertEquals(1, ask(Action.GROUP, request -> {}).group.files.changes().size());
		assertEquals(Result.CHANGED, ask(Action.GROUP, request -> request.group = "gone").result);
	}

	@Test
	void reloadSaysWhetherTheHostMustRestart() throws Exception {
		publishTwoVersions();
		assertFalse(ask(Action.RELOAD, request -> {}).restartNeeded);
		Path file = gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE);
		Files.writeString(file, config().replaceFirst("bind-port = -?\\d+", "bind-port = 31999"));
		assertTrue(ask(Action.RELOAD, request -> {}).restartNeeded);
	}

	@Test
	void offersOnlyWhatTheHostCanDo() throws Exception {
		assertTrue(ask(Action.STATE, request -> {}).state.allowed.isEmpty());
		publishTwoVersions();
		Set<Action> stopped = ask(Action.STATE, request -> {}).state.allowed;
		assertTrue(stopped.containsAll(Set.of(Action.PUBLISH, Action.HISTORY, Action.GROUPS, Action.START)));
		assertFalse(stopped.contains(Action.STOP));
		assertFalse(stopped.contains(Action.SHARE));
		Set<Action> running = ask(Action.START, request -> {}).state.allowed;
		assertTrue(running.containsAll(Set.of(Action.STOP, Action.RESTART)));
		assertFalse(running.contains(Action.START));
	}

	@Test
	void namesWhoHasNotAskedSinceTheLastPublishAndNeverAnAddress() throws Exception {
		publishTwoVersions();
		server.start();
		check("Early");
		Thread.sleep(5);
		write("three");
		executor.publish("Third");
		Thread.sleep(5);
		check("Late");
		ActivityTracker.Span running = server.activityTracker().start("/10.0.0.7:1");
		running.routeKey = "a".repeat(40);
		server.activityTracker().progress(running, 10);

		State state = ask(Action.STATE, request -> request.range = ActivityTracker.Range.DAY).state;
		assertEquals(ActivityTracker.Range.DAY.millis(), state.rangeMillis);
		assertEquals(Arrays.asList(null, "Early", "Late"), state.downloads.stream().map(d -> d.player).toList());
		assertEquals(List.of(false, true, false), state.downloads.stream().map(d -> d.behind).toList());
		assertEquals(10, state.downloads.get(0).transfers.get(0).bytes);
		assertFalse(ConfigTools.COMPACT.toJson(state).contains("10.0.0.7"));
	}

	@Test
	void newNotesLeaveNobodyBehindButGoingBackDoes() throws Exception {
		publishTwoVersions();
		server.start();
		Thread.sleep(5);
		check("Alex");
		String guard = ask(Action.HISTORY, request -> {}).history.guard;
		assertFalse(ask(Action.NOTES, request -> {
			request.guard = guard;
			request.notes = "Better";
		}).state.downloads.get(0).behind);
		Thread.sleep(5);
		String revert = ask(Action.PREVIEW, request -> request.seq = 1).preview.guard;
		Reply reverted = ask(Action.REVERT, request -> {
			request.seq = 1;
			request.guard = revert;
		});
		assertEquals(Result.OK, reverted.result);
		assertTrue(reverted.state.downloads.get(0).behind);
	}

	private void check(String name) {
		ActivityTracker.Span span = server.activityTracker().start("/10.0.0.8:1");
		span.actor = name;
		span.routeKey = GenerationHosting.HEAD_DOCUMENT_KEY;
		server.activityTracker().complete(span, 304, 0);
	}

	@Test
	void aReplyWithNothingLeftToCutSaysSo() {
		Reply reply = new Reply();
		reply.id = 9;
		reply.preview = new ServerScreenJsons.Preview();
		reply.preview.changes = ChangeSet.empty();
		ServerScreenJsons.Problem problem = new ServerScreenJsons.Problem();
		problem.headline = "p".repeat(ServerScreenJsons.MAX_REPLY_BYTES);
		reply.preview.problems.add(problem);

		Reply read = read(ServerScreenHost.encode(reply));
		assertEquals(9, read.id);
		assertEquals(Result.FAILED, read.result);
	}

	@Test
	void onlyTheWorldOwnerSwitchesSharing() throws Exception {
		TestEnvironment.swap(
				EnvironmentType.CLIENT, ModPlatform.FABRIC, "test", "test", "test", "test", TestEnvironment.outerJar());
		Hosting.installRole(HostRole.open(EnvironmentType.CLIENT, gameDirectory, executor));

		assertEquals(Result.DENIED, ask(Action.SHARE, request -> request.packId = "").result);
		assertNull(ask(Action.STATE, request -> {}).state.sharing);
		assertTrue(ClientStorage.open(gameDirectory).clientConfig().current().shareGeneratedModpack);

		player.owner = true;
		assertTrue(ask(Action.STATE, request -> {}).state.sharing.shared);
		assertEquals(Result.CHANGED, ask(Action.SHARE, request -> request.packId = "another").result);
		Reply off = ask(Action.SHARE, request -> request.packId = "");
		assertEquals(Result.OK, off.result);
		assertFalse(off.state.sharing.shared);
		assertTrue(off.state.allowed.contains(Action.SHARE));
		assertEquals(1, sharingChanges);
	}

	@Test
	void publishesWhatThePreviewShowedAndRefusesAnythingElse() throws Exception {
		installGeneratedRole();
		write("one");
		Reply first = ask(Action.PREVIEW, request -> {});
		assertEquals(1, first.preview.added);
		write("one more");
		assertEquals(Result.CHANGED, ask(Action.PUBLISH, request -> request.guard = first.preview.guard).result);
		assertEquals(Result.CHANGED, ask(Action.PUBLISH, request -> {}).result);
		String root = ask(Action.PREVIEW, request -> {}).preview.guard;
		assertEquals(Result.OK, ask(Action.PUBLISH, request -> request.guard = root).result);
		assertEquals(Result.CHANGED, ask(Action.PUBLISH, request -> request.guard = root).result);

		write("two");
		String guard = ask(Action.PREVIEW, request -> {}).preview.guard;
		write("three");
		String before = token();
		assertEquals(Result.CHANGED, ask(Action.PUBLISH, request -> request.guard = guard).result);
		assertEquals(before, token());

		String fresh = ask(Action.PREVIEW, request -> {}).preview.guard;
		assertEquals(Result.OK, ask(Action.PUBLISH, request -> request.guard = fresh).result);
		assertEquals(Result.NO_CHANGES, republish().result);
		assertEquals(2, ask(Action.HISTORY, request -> {}).history.entries.size());
	}

	@Test
	void revertsOnlyThePackTheOperatorLookedAt() throws Exception {
		publishTwoVersions();
		Reply preview = ask(Action.PREVIEW, request -> request.seq = 1);
		assertEquals(1, preview.preview.modified);

		write("three");
		assertEquals(Result.OK, republish().result);
		assertEquals(
				Result.CHANGED, revert(preview.preview.guard).result, "another operator published in the meantime");

		assertEquals(Result.OK, revert(ask(Action.PREVIEW, request -> request.seq = 1).preview.guard).result);
		ServerScreenJsons.History history = ask(Action.HISTORY, request -> {}).history;
		assertEquals(4, history.currentSeq);
		assertEquals("First", history.entries.get(0).notes);
		assertEquals(Result.FAILED, ask(Action.VERSION, request -> request.seq = 99).result);
		assertEquals(1, ask(Action.VERSION, request -> request.seq = 2).version.changes.changes().size());
	}

	@Test
	void startsAndStopsTheHost() throws Exception {
		publishTwoVersions();
		assertTrue(ask(Action.START, request -> {}).state.running);
		assertTrue(ask(Action.RESTART, request -> {}).state.running);
		assertFalse(ask(Action.STOP, request -> {}).state.running);
	}

	@Test
	void unreadableAndOversizedRequestsAreIgnored() throws Exception {
		publishTwoVersions();
		String token = token();
		String longNotes = "n".repeat(ServerScreenJsons.MAX_NOTES + 1);
		for (String payload : List.of(
				"", "nonsense", "[]", "{\"id\":1}", "{\"id\":1,\"action\":\"NOPE\"}", "{\"id\":0,\"action\":\"STATE\"}",
				"{\"id\":1,\"action\":\"STOP\",\"seq\":-1}",
				"{\"id\":1,\"action\":\"REVERT\",\"seq\":1,\"guard\":\"" + token + "\",\"notes\":\"" + longNotes
						+ "\"}",
				"{\"id\":1,\"action\":\"STOP\",\"notes\":\"" + "n".repeat(ServerScreenJsons.MAX_REQUEST_BYTES)
						+ "\"}")) {
			host().receive(player, payload.getBytes(StandardCharsets.UTF_8));
		}
		assertTrue(player.replies.isEmpty());
		assertEquals(token, token());
	}

	@Test
	void onePlayerCannotQueueWorkWithoutEnd() throws Exception {
		publishTwoVersions();
		Queue<Runnable> queued = new ArrayDeque<>();
		worker = queued::add;
		ServerScreenHost host = host();
		for (int index = 0; index < 20; index++) {
			host.receive(player, "{\"id\":7,\"action\":\"STATE\"}".getBytes(StandardCharsets.UTF_8));
		}
		assertTrue(queued.size() < 20);
		assertTrue(player.replies.stream().allMatch(reply -> reply.result == Result.BUSY));
		queued.forEach(Runnable::run);
		player.replies.clear();
		queued.clear();
		host.receive(player, "{\"id\":8,\"action\":\"STATE\"}".getBytes(StandardCharsets.UTF_8));
		queued.remove().run();
		assertEquals(Result.OK, player.last().result);
	}

	@Test
	void aHugeFileListIsCutToFitOnePayload() {
		List<ChangeSet.Change> changes = new ArrayList<>();
		for (int index = 0; index < 20000; index++) {
			String path = "config/folder/file-number-" + index + ".json";
			changes.add(
					new ChangeSet.Change(
							path, ChangeSet.Kind.ADDED,
							List.of(
									new ChangeSet.Occurrence(
											"catalogue", path, 1, null, null, "a".repeat(40), null, List.of("main"),
											List.of()))));
		}
		Reply reply = new Reply();
		reply.result = Result.OK;
		reply.preview = new ServerScreenJsons.Preview();
		reply.preview.changes = ChangeSet.of(changes);
		byte[] encoded = ServerScreenHost.encode(reply);

		assertTrue(encoded.length <= ServerScreenJsons.MAX_REPLY_BYTES);
		ServerScreenJsons.Preview read = read(encoded).preview;
		assertFalse(read.changes.validated().changes().isEmpty());
		assertEquals(20000, read.changes.changes().size() + read.hiddenChanges);
	}

	@Test
	void anAnswerTheScreensCannotDrawIsRefused() {
		Reply badTime = new Reply();
		badTime.result = Result.OK;
		badTime.state = new State();
		badTime.state.packName = "Pack";
		badTime.state.createdAt = "yesterday";
		assertThrows(DateTimeParseException.class, badTime::validated);

		Reply noName = new Reply();
		noName.result = Result.OK;
		noName.groups = List.of(new Group());
		assertThrows(NullPointerException.class, noName::validated);

		Reply noRange = new Reply();
		noRange.result = Result.OK;
		noRange.state = new State();
		noRange.state.downloads = List.of(new Download());
		assertThrows(IllegalArgumentException.class, noRange::validated);

		assertThrows(NullPointerException.class, () -> new Reply().validated());
	}

	@Test
	void repliesNameNoFolderOfTheServer() {
		ServerScreenHost host = host();
		String game = gameDirectory.toAbsolutePath().normalize().toString();
		assertEquals(
				"Cannot read automodpack/server.toml",
				host.withoutPaths("Cannot read " + game + "/automodpack/server.toml"));
		assertEquals(
				"key.pem: denied; key.pem", host.withoutPaths("/etc/secret/key.pem: denied; C:\\Users\\me\\key.pem"));
		for (String kept : List
				.of("Run /automodpack generate", "main/mods/a.jar", "https://modrinth.com/mod/sodium", "1/2")) {
			assertEquals(kept, host.withoutPaths(kept));
		}
	}

	private interface Fill {
		void accept(Request request);
	}

	private Reply ask(Action action, Fill fill) {
		send(action, fill);
		return player.last();
	}

	private void send(Action action, Fill fill) {
		Request request = new Request();
		request.id = 5;
		request.action = action;
		fill.accept(request);
		host().receive(player, ConfigTools.COMPACT.toJson(request).getBytes(StandardCharsets.UTF_8));
	}

	private Reply republish() {
		String guard = ask(Action.PREVIEW, request -> {}).preview.guard;
		return ask(Action.PUBLISH, request -> request.guard = guard);
	}

	private Reply revert(String guard) {
		return ask(Action.REVERT, request -> {
			request.seq = 1;
			request.guard = guard;
		});
	}

	private ServerScreenHost host() {
		return new ServerScreenHost(
				gameDirectory, task -> worker.execute(task), new WorldSharing(gameDirectory, () -> sharingChanges++));
	}

	private void publishTwoVersions() throws IOException {
		installGeneratedRole();
		write("one");
		executor.publish("First");
		write("two");
		executor.publish("Second");
	}

	private void write(String text) throws IOException {
		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, text, StandardCharsets.UTF_8);
	}

	private void addFolder(String id) throws IOException {
		Path file = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve(id).resolve("config/" + id + ".txt");
		Files.createDirectories(file.getParent());
		Files.writeString(file, id, StandardCharsets.UTF_8);
	}

	private String config() throws IOException {
		return Files.readString(gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE));
	}

	private String token() throws IOException {
		return executor.currentDocument().orElseThrow().contentToken();
	}

	private String journal() throws IOException {
		return executor.technicalHistory(100).toString();
	}

	private static Reply read(byte[] encoded) {
		return ConfigTools.parse(new String(encoded, StandardCharsets.UTF_8), Reply.class);
	}

	private final class FakePlayer implements ServerScreenHost.Player {
		private final UUID id = new UUID(1, 2);
		private final List<Reply> replies = new ArrayList<>();
		private boolean manages = true;
		private boolean owner;

		private Reply last() {
			return replies.get(replies.size() - 1);
		}

		@Override
		public UUID id() {
			return id;
		}

		@Override
		public boolean mayManage() {
			return manages;
		}

		@Override
		public boolean ownsWorld() {
			return owner;
		}

		@Override
		public HostCommands commands() {
			return ServerScreenHostTest.this.commands();
		}

		@Override
		public void onServerThread(Runnable task) {
			task.run();
		}

		@Override
		public void send(byte[] reply) {
			replies.add(read(reply));
		}
	}
}
