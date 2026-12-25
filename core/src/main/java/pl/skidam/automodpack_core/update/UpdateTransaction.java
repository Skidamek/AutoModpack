package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonWriter;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.SelectionJsons;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The single write-ahead record: the reviewed plan, the context it was planned against, and the execution result. */
public final class UpdateTransaction {
	public static final int CURRENT_SCHEMA_VERSION = 5;
	public int schemaVersion;
	public String transactionId;
	public Purpose purpose;
	/** The durable plan. A class tree, not records: the Gson shipped in Minecraft 1.18 cannot deserialize records. */
	public UpdatePlan plan;
	public SelectionJsons.SelectionFields expectedPriorSelection;
	public SelectionJsons.SelectionFields targetSelection;
	public String overlayDigest;
	/** The seal of {@link #plan} as written; a new-version journal whose seal does not match its plan is set aside. */
	public String planDigest;
	public PlanInputs planInputs;
	public GenerationJsons.OwnershipLedgerFields ownershipLedger;
	public String stateKind = "";
	/** Whether the change detaches its pack or attaches it again; null leaves that as it is. */
	public Boolean detached;
	public String restoreTreeSha1;
	public Long restoreSeq;
	public Status resultStatus;
	public String resultOperation;
	public String resultPath;
	public String resultMessage;
	public Map<String, Map<String, MergeReceipt>> mergeReceiptPuts;
	public Map<String, Set<String>> mergeReceiptRemovals;
	/** The pending transaction this one was planned on top of, or null when nothing was pending; {@link UpdateCommit} takes over its owed files. */
	transient String supersedes;
	public UpdateTransaction() {}

	public void setMergeReceiptChanges(Map<String, Map<String, MergeReceipt>> puts, Map<String, Set<String>> removals) {
		mergeReceiptPuts = puts.isEmpty() ? null : puts;
		mergeReceiptRemovals = removals.isEmpty() ? null : removals;
	}

	static UpdateTransaction validated(UpdateTransaction transaction) {
		if (transaction.schemaVersion != CURRENT_SCHEMA_VERSION || transaction.plan == null
				|| transaction.purpose == null) {
			throw new IllegalArgumentException("Persisted update transaction fields are incomplete");
		}
		transaction.plan = transaction.plan.validated();
		if (!HashUtils.isSha1(transaction.planDigest)) {
			throw new IllegalArgumentException("Persisted update transaction carries no plan digest");
		}
		if (!transaction.planDigest.equalsIgnoreCase(planDigest(transaction.plan))) {
			throw new IllegalArgumentException("Persisted update transaction plan digest does not match its plan");
		}
		UpdatePlan current = transaction.plan.withoutLegacyOverlayRows();
		if (current != transaction.plan) {
			transaction.replacePlan(current);
		}
		for (FileEdit file : transaction.plan.files()) LogicalPath.requireCanonical(file.relativePath());
		if (transaction.purpose == Purpose.TIMELINE_RESTORE) {
			if (!HashUtils.isSha1(transaction.restoreTreeSha1) || transaction.restoreSeq == null
					|| transaction.restoreSeq < 1) {
				throw new IllegalArgumentException("Timeline restore transaction is incomplete");
			}
		} else if (!transaction.plan.hasPackTarget()) {
			throw new IllegalArgumentException("Pack transaction is missing its pack target");
		}
		return transaction;
	}

	public static UpdateTransaction create(
			UpdatePlan plan,
			SelectedModpackTarget target,
			String overlayDigest,
			PlannedAgainst plannedAgainst) {
		Objects.requireNonNull(plan, "plan");
		Objects.requireNonNull(target, "target");
		if (!plan.modpackId().equals(target.manifest().modpackId())) {
			throw new IllegalArgumentException("Plan and selected target modpack IDs disagree");
		}
		if (!plan.packTarget().equals(target.packTarget())) {
			throw new IllegalArgumentException("Plan and selected target generation identities disagree");
		}
		return build(
				Purpose.MODPACK_UPDATE, plan, target.packTarget(), target.document().ownershipLedger(),
				target.expectedPriorIntent(), target.selection().intent().withPlatform(target.platform()),
				overlayDigest, plannedAgainst);
	}

	public static UpdateTransaction createRemoval(
			UpdatePlan plan,
			ClientPlatform platform,
			SelectionIntent expectedPriorIntent,
			String overlayDigest,
			PlannedAgainst plannedAgainst) {
		return createRemovalLike(
				Purpose.MODPACK_REMOVAL, plan, platform, expectedPriorIntent, overlayDigest, plannedAgainst);
	}

	public static UpdateTransaction createDeactivation(
			UpdatePlan plan,
			ClientPlatform platform,
			SelectionIntent expectedPriorIntent,
			String overlayDigest,
			PlannedAgainst plannedAgainst) {
		return createRemovalLike(
				Purpose.MODPACK_DEACTIVATION, plan, platform, expectedPriorIntent, overlayDigest, plannedAgainst);
	}

	/** A repair keeps the active generation and its pinned selection; only the files the player picked change. */
	public static UpdateTransaction createRepair(
			UpdatePlan plan,
			SelectedModpackTarget target,
			String overlayDigest,
			PlannedAgainst plannedAgainst) {
		Objects.requireNonNull(plan, "plan");
		Objects.requireNonNull(target, "target");
		if (!plan.modpackId().equals(target.manifest().modpackId())) {
			throw new IllegalArgumentException("Plan and selected target modpack IDs disagree");
		}
		if (!plan.packTarget().equals(target.packTarget())) {
			throw new IllegalArgumentException("Plan and selected target generation identities disagree");
		}
		SelectionIntent pinned = target.selection().intent().withPlatform(target.platform());
		return build(
				Purpose.REPAIR, plan, target.packTarget(), target.document().ownershipLedger(), pinned, pinned,
				overlayDigest, plannedAgainst);
	}

	public static UpdateTransaction createTimelineRestore(UpdatePlan plan, long seq, String treeSha1) {
		Objects.requireNonNull(plan, "plan");
		if (seq < 1) throw new IllegalArgumentException("Snapshot sequence must be positive");
		UpdateTransaction transaction = base(Purpose.TIMELINE_RESTORE);
		transaction.plan = plan;
		transaction.restoreSeq = seq;
		transaction.restoreTreeSha1 = HashUtils.normalizeSha1(treeSha1);
		transaction.stateKind = ClientStateJournal.Kind.RESTORE.name();
		transaction.planDigest = planDigest(plan);
		return transaction;
	}

	private static UpdateTransaction createRemovalLike(
			Purpose purpose,
			UpdatePlan plan,
			ClientPlatform platform,
			SelectionIntent expectedPriorIntent,
			String overlayDigest,
			PlannedAgainst plannedAgainst) {
		Objects.requireNonNull(plan, "plan");
		OwnershipLedger ledger = OwnershipLedger
				.fromFields(Objects.requireNonNull(plannedAgainst.installedLedger(), "plannedAgainst.installedLedger"));
		return build(
				purpose, plan, plan.packTarget(), ledger, expectedPriorIntent,
				new SelectionIntent(Set.of(), Set.of(), platform), overlayDigest, plannedAgainst);
	}

	private static UpdateTransaction build(
			Purpose purpose,
			UpdatePlan plan,
			PackTarget target,
			OwnershipLedger ledger,
			SelectionIntent prior,
			SelectionIntent targetIntent,
			String overlayDigest,
			PlannedAgainst plannedAgainst) {
		UpdateTransaction transaction = base(purpose);
		fillGeneration(transaction, target, ledger);
		transaction.expectedPriorSelection = SelectionJsons.SelectionFields.from(prior);
		transaction.targetSelection = SelectionJsons.SelectionFields.from(targetIntent);
		transaction.overlayDigest = overlayDigest == null ? "" : overlayDigest;
		transaction.planInputs = plannedAgainst.planInputs();
		transaction.supersedes = plannedAgainst.supersedes();
		transaction.plan = plan;
		transaction.planDigest = planDigest(plan);
		return transaction;
	}

	/** The one canonical seal of a durable plan: its persisted shape with object members sorted, hashed as it is written. */
	public static String planDigest(UpdatePlan plan) {
		Objects.requireNonNull(plan, "plan");
		MessageDigest digest = HashUtils.newSha1Digest();
		Writer sink = new OutputStreamWriter(
				new DigestOutputStream(OutputStream.nullOutputStream(), digest), StandardCharsets.UTF_8);
		try (JsonWriter writer = new JsonWriter(sink)) {
			// JsonElement.toString() settings, so the bytes stay identical to the historical reserialization.
			writer.setLenient(true);
			writer.setHtmlSafe(false);
			writer.setSerializeNulls(true);
			writeCanonical(writer, ConfigTools.COMPACT.toJsonTree(plan));
		} catch (IOException impossible) {
			throw new UncheckedIOException(impossible);
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	/** Writes {@code element} like {@link JsonElement#toString()}, with object members visited in sorted key order. */
	private static void writeCanonical(JsonWriter out, JsonElement element) throws IOException {
		if (element == null || element.isJsonNull()) {
			out.nullValue();
			return;
		}
		if (element.isJsonPrimitive()) {
			JsonPrimitive primitive = element.getAsJsonPrimitive();
			if (primitive.isNumber()) {
				out.value(primitive.getAsNumber());
			} else if (primitive.isBoolean()) {
				out.value(primitive.getAsBoolean());
			} else {
				out.value(primitive.getAsString());
			}
			return;
		}
		if (element.isJsonArray()) {
			out.beginArray();
			for (JsonElement item : element.getAsJsonArray()) writeCanonical(out, item);
			out.endArray();
			return;
		}
		out.beginObject();
		List<Map.Entry<String, JsonElement>> members = new ArrayList<>(element.getAsJsonObject().entrySet());
		members.sort(Map.Entry.comparingByKey());
		for (Map.Entry<String, JsonElement> member : members) {
			out.name(member.getKey());
			writeCanonical(out, member.getValue());
		}
		out.endObject();
	}

	/** The pending work must be able to rebuild its target generation offline, so every transaction carries its target's exact ledger. */
	private static void fillGeneration(UpdateTransaction transaction, PackTarget target, OwnershipLedger ledger) {
		if (!target.modpackId().equals(ledger.modpackId()) || !target.ledgerDigest().equals(ledger.digest())) {
			throw new IllegalArgumentException("Transaction generation identity does not match the target ledger");
		}
		transaction.ownershipLedger = ledger.toFields();
	}

	private static UpdateTransaction base(Purpose purpose) {
		UpdateTransaction transaction = new UpdateTransaction();
		transaction.schemaVersion = CURRENT_SCHEMA_VERSION;
		transaction.transactionId = UUID.randomUUID().toString();
		transaction.purpose = purpose;
		return transaction;
	}

	public UpdatePlan plan() {
		return plan;
	}

	/** Replaces the plan together with the seal that must match it. */
	void replacePlan(UpdatePlan replacement) {
		plan = Objects.requireNonNull(replacement, "plan");
		planDigest = planDigest(replacement);
	}

	/** Marks exactly {@code rows} landed, so a replay writes only what is still owed. */
	void complete(List<FileEdit> rows) {
		replacePlan(plan.withCompletedRows(rows));
	}

	/** Names the pending transaction this one was planned on top of. */
	public UpdateTransaction supersedes(String pendingTransactionId) {
		supersedes = pendingTransactionId;
		return this;
	}

	public ClientPlatform platform() {
		return targetSelection == null || targetSelection.platform == null ? null
				: ClientPlatform.parse(targetSelection.platform);
	}

	public SelectionIntent expectedPriorIntent() {
		return expectedPriorSelection == null ? null : expectedPriorSelection.toIntent();
	}

	/** The target selection carrying the platform this transaction resolved under, so the commit pins the exact resolution. */
	public SelectionIntent targetIntent() {
		return targetSelection.toIntent();
	}

	/** What the player chose, as far as the journal tells: the platform is part of it only when this computer would not have picked it. */
	SelectionIntent chosenIntent() {
		SelectionIntent target = targetIntent();
		return Objects.equals(target.platform(), ClientPlatform.current()) ? target.withPlatform(null) : target;
	}

	/** A rollback always detaches its pack, and a journal of rc.10 says so only by its kind. */
	ActivePointer.Detachment detachment() {
		if (ClientStateJournal.Kind.ROLLBACK.name().equals(stateKind)) return ActivePointer.Detachment.DETACHED;
		if (detached == null) return ActivePointer.Detachment.KEEP;
		return detached ? ActivePointer.Detachment.DETACHED : ActivePointer.Detachment.ATTACHED;
	}

	/** One file brought back with no pack active leaves every pack as it is, one waiting for its install too. */
	boolean keepsActiveClaim() {
		return ClientStateJournal.Kind.FILE_RESTORE.name().equals(stateKind);
	}

	public static String digest(SelectionIntent intent) {
		if (intent == null) return "";
		MessageDigest digest = HashUtils.newSha1Digest();
		digest.update("automodpack-selection-v3\n".getBytes(StandardCharsets.UTF_8));
		for (String value : intent.enabled().stream().sorted().toList()) {
			digest.update(("enabled=" + value + "\n").getBytes(StandardCharsets.UTF_8));
		}
		for (String value : intent.disabled().stream().sorted().toList()) {
			digest.update(("disabled=" + value + "\n").getBytes(StandardCharsets.UTF_8));
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	public enum Phase {
		/** Only parsed: a journal of a build up to rc.10 that had written nothing yet. */
		PLANNED,
		/** Journaled, and the active pointer, merges and timeline may already be written. No file is. */
		PREPARING,
		/** Only parsed: every live file landed, but the state may be missing. {@link UpdateJournal} reads it as {@link #PREPARING}. */
		LIVE_APPLIED,
		/**
		 * The change counts as done; the rows not marked landed are still to write. On disk it is {@link #PREPARING} with
		 * a mark, because rc.10 finishes such a journal correctly and a server can move a player back to it.
		 */
		LANDING,
		/** Only parsed: every file landed, but the timeline entry may be missing. {@link UpdateJournal} reads it as {@link #PREPARING}. */
		COMMITTED
	}

	public enum Purpose {
		MODPACK_UPDATE, MODPACK_DEACTIVATION, MODPACK_REMOVAL, TIMELINE_RESTORE, REPAIR
	}

	public enum Status {
		SUCCESS, DEFERRED_LOCKED, REPLAN_REQUIRED, FAILED
	}
}
