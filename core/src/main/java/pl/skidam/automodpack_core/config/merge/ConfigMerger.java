package pl.skidam.automodpack_core.config.merge;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.merge.MergeReceipt.ItemList;
import pl.skidam.automodpack_core.config.merge.MergeReceipt.Setting;
import pl.skidam.cstedit.DocPath;
import pl.skidam.cstedit.Document;
import pl.skidam.cstedit.EditException;
import pl.skidam.cstedit.Value;
import pl.skidam.jsonedit.JsonEdit;

/**
 * Merges a pack's partial config files into the player's own file and takes them back out.
 *
 * <p>
 * Enforced settings and list items return on every sync. Editable ones work as presets, like whole editable files do:
 * the pack's value is applied when the server first ships it and whenever the server changes it, and in between the
 * player's edits and removals stay, also while the pack is away. Reverting gives back the player's own values and removes
 * only what AutoModpack added. Everything else in the file keeps its exact bytes.
 */
public final class ConfigMerger {
	private static final Logger LOGGER = LogManager.getLogger(ConfigMerger.class);
	/** Stands for the player's own items inside a list of a merge file. */
	private static final Value KEPT_ITEMS = Value.str("...");
	/** At most 38 digits before the point, which always fit a float. */
	private static final Pattern NUMBER = Pattern.compile("[+-]?\\d{1,38}(\\.\\d{1,38})?");

	/** One contributing merge file, and whether players may edit what it sets. */
	public record Layer(byte[] patch, boolean editable) {
		public Layer {
			Objects.requireNonNull(patch, "patch");
		}
	}

	/** The file's new content, null when no file should remain, and the receipt that goes with it. */
	public record Merged(byte[] bytes, MergeReceipt receipt) {}

	private final MergeFormat format;
	private final Document doc;
	private final MergeReceipt prior;
	/** True while filling a file that did not exist, where everything in it comes from the pack. */
	private final boolean fresh;
	/** Whether the pack's settings go back in even where the player changed or removed them. */
	private final boolean reset;
	private final MergeReceipt next = new MergeReceipt();
	/** The data in {@link #doc}, read again after an edit that later steps depend on. */
	private Value.Obj tree;

	private ConfigMerger(MergeFormat format, Document doc, MergeReceipt prior, boolean fresh) {
		this(format, doc, prior, fresh, false);
	}

	private ConfigMerger(MergeFormat format, Document doc, MergeReceipt prior, boolean fresh, boolean reset) {
		this.format = format;
		this.doc = doc;
		this.prior = prior;
		this.fresh = fresh;
		this.reset = reset;
		next.format = format;
		next.createdFile = fresh || prior.createdFile;
		next.objects.addAll(prior.objects);
		if (reset) return;
		next.declinedSettings.putAll(prior.declinedSettings);
		prior.declinedItems.forEach((list, items) -> next.declinedItems.put(list, new LinkedHashSet<>(items)));
	}

	/**
	 * Merges {@code layers}, in order, into {@code live}. Without a file to merge into, the merge file itself is
	 * installed as it is. A file that cannot be read is left alone, because a part of a config never stands in for all of
	 * it.
	 *
	 * @param live the player's file, or null
	 * @param prior the receipt of the last merge into this file, or null
	 * @throws IOException if the merge files themselves cannot be read together
	 */
	public static Merged apply(String path, byte[] live, List<Layer> layers, MergeReceipt prior) throws IOException {
		return apply(path, live, layers, prior, false);
	}

	/** Merges like {@link #apply}, and also puts back every preset the player changed or removed. */
	public static Merged reset(String path, byte[] live, List<Layer> layers, MergeReceipt prior) throws IOException {
		return apply(path, live, layers, prior, true);
	}

	private static Merged apply(String path, byte[] live, List<Layer> layers, MergeReceipt prior, boolean reset)
			throws IOException {
		List<Layer> patches = layers.stream().filter(layer -> !isBlank(layer.patch())).toList();
		if (!isBlank(live)) {
			try {
				return merge(path, live, patches, prior, reset);
			} catch (IOException | EditException e) {
				LOGGER.warn(
						"Leaving {} as it is, because the pack's settings cannot be merged into it: {}", path,
						e.getMessage());
				return new Merged(live, prior);
			}
		}
		if (patches.isEmpty()) {
			MergeReceipt receipt = new MergeReceipt();
			receipt.createdFile = true;
			return new Merged(layers.get(0).patch(), receipt);
		}
		MergeFormat.Opened opened = MergeFormat.open(path, null, patches.stream().map(Layer::patch).toList());
		Document doc = opened.documents().get(0);
		ConfigMerger merger = new ConfigMerger(opened.format(), doc, new MergeReceipt(), true);
		Map<String, Want> wants = merger.wants(opened.documents(), patches);
		try {
			doc.atomic(edits -> merger.sync(wants));
		} catch (EditException e) {
			throw new IOException("its settings cannot be combined: " + e.getMessage(), e);
		}
		return new Merged(doc.bytes(), merger.next);
	}

	/** Checks that a pack can ship {@code patches}, in group order, as merge files for {@code path}. */
	public static void requireMergeable(String path, List<byte[]> patches) throws IOException {
		apply(path, null, patches.stream().map(patch -> new Layer(patch, false)).toList(), null);
	}

	private static Merged merge(String path, byte[] live, List<Layer> patches, MergeReceipt prior, boolean reset)
			throws IOException {
		List<byte[]> contents = new ArrayList<>();
		contents.add(live);
		for (Layer patch : patches) contents.add(patch.patch());
		MergeFormat.Opened opened = MergeFormat.open(path, prior == null ? null : prior.format, contents);
		MergeReceipt known = prior != null && prior.format == opened.format() ? prior : new MergeReceipt();
		Document doc = opened.documents().get(0);
		ConfigMerger merger = new ConfigMerger(opened.format(), doc, known, false, reset);
		Map<String, Want> wants = merger.wants(opened.documents().subList(1, contents.size()), patches);
		doc.atomic(edits -> merger.sync(wants));
		return new Merged(doc.bytes(), merger.next);
	}

	/** Takes out of {@code live} what {@code receipt} says the pack put there, and keeps what the player turned down. */
	public static Merged revert(String path, byte[] live, MergeReceipt receipt) {
		if (isBlank(live)) return new Merged(receipt.createdFile ? null : live, receipt.declined());
		if (receipt.format == null) return new Merged(live, receipt.declined());
		try {
			MergeFormat.Opened opened = MergeFormat.open(path, receipt.format, List.of(live));
			if (opened.format() != receipt.format) {
				throw new IOException("it is no longer a " + receipt.format + " file");
			}
			Document doc = opened.documents().get(0);
			ConfigMerger merger = new ConfigMerger(opened.format(), doc, receipt, false);
			doc.atomic(edits -> merger.sync(Map.of()));
			return new Merged(receipt.createdFile && doc.tree().isEmpty() ? null : doc.bytes(), merger.next.declined());
		} catch (IOException | EditException e) {
			LOGGER.warn(
					"Leaving {} as it is, because the pack's settings cannot be taken out of it: {}", path,
					e.getMessage());
			return new Merged(live, receipt.declined());
		}
	}

	/**
	 * Returns whether {@code live}, saved by a game that ran while the pack's settings in it changed, came from the file
	 * as it was {@code written} rather than from the one the game had {@code launched} with. Each setting that differs
	 * between the two votes, so one the player changed meanwhile does not decide it.
	 */
	public static boolean startedFromWritten(String path, byte[] live, MergeReceipt launched, MergeReceipt written) {
		if (isBlank(live)) return false;
		MergeReceipt before = launched == null ? new MergeReceipt() : launched;
		MergeReceipt after = written == null ? new MergeReceipt() : written;
		try {
			MergeFormat.Opened opened = MergeFormat
					.open(path, after.format == null ? before.format : after.format, List.of(live));
			return new ConfigMerger(opened.format(), opened.documents().get(0), before, false).votesFor(after) > 0;
		} catch (IOException unreadable) {
			return false;
		}
	}

	private int votesFor(MergeReceipt written) {
		tree = doc.tree();
		int votes = 0;
		Set<String> settings = new HashSet<>(prior.settings.keySet());
		settings.addAll(written.settings.keySet());
		for (String key : settings) {
			Setting old = prior.settings.get(key);
			Setting now = written.settings.get(key);
			boolean asLaunched = old == null ? holds(key, now.previous) : holdsApplied(key, old);
			boolean asWritten = now == null ? holds(key, old.previous) : holdsApplied(key, now);
			if (asLaunched != asWritten) votes += asWritten ? 1 : -1;
		}
		Set<String> lists = new HashSet<>(prior.lists.keySet());
		lists.addAll(written.lists.keySet());
		for (String key : lists) {
			Set<String> old = ourItems(prior.lists.get(key));
			Set<String> now = ourItems(written.lists.get(key));
			List<Value> live = value(path(key)) instanceof Value.Arr list ? list.elements() : List.of();
			Set<String> items = new HashSet<>(old);
			items.addAll(now);
			for (String item : items) {
				if (old.contains(item) == now.contains(item)) continue;
				Value value = format.items().read(item);
				boolean present = live.stream().anyMatch(other -> isRewritten(other, value));
				votes += present == now.contains(item) ? 1 : -1;
			}
		}
		return votes;
	}

	/** Without an applied value the pack put a section there, whose settings have receipts of their own. */
	private boolean holdsApplied(String key, Setting setting) {
		return setting.applied == null ? value(path(key)) instanceof Value.Obj : holds(key, setting.applied);
	}

	private boolean holds(String key, String source) {
		Value live = value(path(key));
		return source == null ? live == null : live != null && isOurs(live, format.read(source));
	}

	private static Set<String> ourItems(ItemList list) {
		if (list == null) return Set.of();
		return list.items.keySet().stream().filter(list.items::get).collect(Collectors.toSet());
	}

	private static boolean isBlank(byte[] content) {
		if (content == null) return true;
		for (byte b : content) {
			if (b != ' ' && b != '\t' && b != '\n' && b != '\r') return false;
		}
		return true;
	}

	// --- What the pack wants ---

	private sealed interface Want {}

	/** The whole value of a setting. */
	private record WantValue(String source, Value value, boolean editable) implements Want {}

	/** Items around the player's own, which sit between {@code before} and {@code after}. */
	private record WantItems(List<Item> before, List<Item> after) implements Want {}

	private record Item(String source, Value value, boolean editable) {}

	private Map<String, Want> wants(List<Document> documents, List<Layer> layers) {
		Map<String, Want> wants = new LinkedHashMap<>();
		for (int i = 0; i < documents.size(); i++) {
			Map<String, Want> layer = new LinkedHashMap<>();
			Document patch = documents.get(i);
			collect(patch, DocPath.root(), patch.tree(), layers.get(i).editable(), layer);
			for (var entry : layer.entrySet()) {
				if (i > 0) {
					wants.keySet().removeIf(key -> isInside(key, entry.getKey()) || isInside(entry.getKey(), key));
				}
				wants.merge(entry.getKey(), entry.getValue(), this::onTopOf);
			}
		}
		return wants;
	}

	private void collect(Document patch, DocPath path, Value.Obj members, boolean editable, Map<String, Want> into) {
		for (var member : members.members().entrySet()) {
			DocPath child = path.appended(member.getKey());
			if (member.getValue() instanceof Value.Obj nested) {
				collect(patch, child, nested, editable, into);
				continue;
			}
			String source = patch.source(child);
			Value value = format.meaning(member.getValue());
			Want want = new WantValue(source, value, editable);
			if (value instanceof Value.Arr list && list.elements().contains(KEPT_ITEMS)) {
				List<Item> items = items(source, list, editable);
				int split = list.elements().indexOf(KEPT_ITEMS);
				want = new WantItems(wanted(items.subList(0, split)), wanted(items.subList(split, items.size())));
			}
			into.put(pointer(child), want);
		}
	}

	private List<Item> items(String source, Value.Arr list, boolean editable) {
		List<String> sources = format.itemSources(source);
		List<Item> items = new ArrayList<>();
		for (int i = 0; i < list.size(); i++) items.add(new Item(sources.get(i), list.get(i), editable));
		return items;
	}

	private static List<Item> wanted(List<Item> items) {
		return items.stream().filter(item -> !item.value().equals(KEPT_ITEMS)).toList();
	}

	/** Composes a later group's want onto an earlier one's. */
	private Want onTopOf(Want earlier, Want later) {
		if (earlier instanceof WantValue below) {
			if (later instanceof WantValue above) {
				return new WantValue(above.source(), above.value(), below.editable() && above.editable());
			}
			if (!(below.value() instanceof Value.Arr list)) return later;
			WantItems added = (WantItems) later;
			List<Item> own = items(below.source(), list, below.editable());
			return whole(union(union(added.before(), own), added.after()));
		}
		if (later instanceof WantValue) return later;
		WantItems below = (WantItems) earlier;
		WantItems above = (WantItems) later;
		return new WantItems(union(below.before(), above.before()), union(below.after(), above.after()));
	}

	private WantValue whole(List<Item> items) {
		String separator = format == MergeFormat.LINES ? "," : ", ";
		String source = "[" + String.join(separator, items.stream().map(Item::source).toList()) + "]";
		return new WantValue(source, format.read(source), items.stream().allMatch(Item::editable));
	}

	/** Returns both lists of items without repeats. An item is enforced as soon as one group enforces it. */
	private static List<Item> union(List<Item> first, List<Item> second) {
		List<Item> union = new ArrayList<>(first);
		for (Item item : second) {
			int at = indexOf(union.stream().map(Item::value).toList(), item.value());
			if (at < 0) {
				union.add(item);
			} else if (!item.editable()) {
				union.set(at, item);
			}
		}
		return union;
	}

	// --- Bringing the file in line ---

	private void sync(Map<String, Want> wants) {
		undoAllBut(wants);
		for (var entry : wants.entrySet()) {
			DocPath path = path(entry.getKey());
			if (entry.getValue() instanceof WantValue want) syncValue(path, entry.getKey(), want);
			else syncItems(path, entry.getKey(), (WantItems) entry.getValue());
		}
		if (fresh) collectObjects(DocPath.root(), doc.tree());
	}

	private void syncValue(DocPath path, String key, WantValue want) {
		Setting before = prior.settings.get(key);
		Value applied = before == null || before.applied == null ? null : format.read(before.applied);
		Value live = value(path);
		if (format == MergeFormat.LINES && live instanceof Value.Obj && !fresh) {
			LOGGER.warn(
					"Leaving out the pack's setting {}, because it is a section in the player's file",
					key.substring(1));
			if (before != null) next.settings.put(key, before);
			return;
		}
		String declined = next.declinedSettings.remove(key);
		if (before == null && want.editable() && declined != null && same(want.value(), format.read(declined), false)
				&& (live == null || !isOurs(live, want.value()))) {
			next.declinedSettings.put(key, declined);
			return;
		}
		boolean unchanged = applied != null && same(applied, want.value(), false);
		boolean ours = applied != null && live != null && isOurs(live, applied);
		boolean stays = want.editable() ? ours || !reset : live != null && isSaved(live, applied);
		if (unchanged && stays) {
			next.settings.put(key, before);
			return;
		}
		boolean keepPrevious = before != null && (ours || !want.editable());
		next.settings.put(key, new Setting(keepPrevious ? before.previous : ownSource(path), want.source()));
		if (live == null || !same(live, want.value(), false)) write(path, want);
	}

	private void write(DocPath path, WantValue want) {
		makeRoom(path);
		// A JSON list takes the layout of the player's file; everything else keeps the pack's spelling
		if (format == MergeFormat.JSON && want.value() instanceof Value.Arr) doc.set(path, want.value());
		else doc.setSource(path, want.source());
	}

	/** Records the objects that creating {@code path} is about to add, and replaces any other value in their place. */
	private void makeRoom(DocPath path) {
		for (int size = 1; size < path.size(); size++) {
			DocPath parent = new DocPath(path.segments().subList(0, size));
			String key = pointer(parent);
			Value value = value(parent);
			if (value instanceof Value.Obj) continue;
			if (value == null) {
				if (!next.settings.containsKey(key)) next.objects.add(key);
			} else {
				next.settings.putIfAbsent(key, new Setting(ownSource(parent), null));
				if (format == MergeFormat.LINES) doc.remove(parent);
				else doc.set(parent, Value.obj());
				tree = doc.tree();
			}
		}
	}

	private void syncItems(DocPath path, String key, WantItems want) {
		Value live = value(path);
		if (live != null && !(live instanceof Value.Arr)) {
			syncValue(path, key, whole(union(want.before(), want.after())));
			return;
		}
		ItemList before = prior.lists.get(key);
		ItemList now = new ItemList(before == null ? ownSource(path) : before.previous);
		next.lists.put(key, now);
		List<Value> wanted = Stream.concat(want.before().stream(), want.after().stream()).map(Item::value).toList();
		ListEdits list = new ListEdits(path, before, wanted);
		if (fresh) list.removeAll(KEPT_ITEMS);
		if (before != null) {
			for (var item : before.items.entrySet()) {
				Value value = format.items().read(item.getKey());
				if (indexOf(wanted, value) < 0) takeOut(list, key, item.getKey(), item.getValue());
			}
		}
		Set<String> declined = next.declinedItems.computeIfAbsent(key, ignored -> new LinkedHashSet<>());
		int at = 0;
		for (Item item : want.before()) {
			int found = syncItem(list, item, at, before, now, declined);
			if (found >= 0) at = found + 1;
		}
		at = list.items.size();
		for (int i = want.after().size() - 1; i >= 0; i--) {
			int found = syncItem(list, want.after().get(i), at, before, now, declined);
			if (found >= 0) at = found;
		}
		if (declined.isEmpty()) next.declinedItems.remove(key);
		list.save();
	}

	/** Returns where {@code item} is after adding it at {@code at} if missing, or -1 when the player removed it. */
	private int syncItem(ListEdits list, Item item, int at, ItemList before, ItemList now, Set<String> declined) {
		Boolean ours = null;
		if (before != null) {
			for (var known : before.items.entrySet()) {
				if (same(format.items().read(known.getKey()), item.value(), true)) ours = known.getValue();
			}
		}
		int found = Boolean.TRUE.equals(ours) ? list.indexOfOurs(item.value()) : indexOf(list.items, item.value());
		List<String> turnedDown = declined.stream()
				.filter(source -> same(format.items().read(source), item.value(), true))
				.toList();
		if (!turnedDown.isEmpty() && ours == null && found < 0 && item.editable()) return -1;
		turnedDown.forEach(declined::remove);
		if (found >= 0) {
			if (!item.editable() && !same(list.items.get(found), item.value(), true)) list.set(found, item);
			now.items.putIfAbsent(item.source(), fresh || Boolean.TRUE.equals(ours));
			return found;
		}
		if (ours != null && item.editable() && !reset) {
			now.items.put(item.source(), false);
			return -1;
		}
		list.insert(at, item);
		now.items.put(item.source(), true);
		return at;
	}

	/** Takes back every setting, list item, and object from the last merge that {@code wants} no longer covers. */
	private void undoAllBut(Map<String, Want> wants) {
		tree = doc.tree();
		for (var entry : prior.settings.entrySet()) {
			if (entry.getValue().applied == null || wants.get(entry.getKey()) instanceof WantValue) continue;
			DocPath path = path(entry.getKey());
			Value live = value(path);
			if (live != null && isOurs(live, format.read(entry.getValue().applied))) {
				restore(path, entry.getValue());
			} else {
				next.declinedSettings.put(entry.getKey(), entry.getValue().applied);
			}
		}
		for (var entry : prior.lists.entrySet()) {
			if (wants.get(entry.getKey()) instanceof WantItems) continue;
			DocPath path = path(entry.getKey());
			ListEdits list = new ListEdits(path, entry.getValue(), List.of());
			entry.getValue().items.forEach((item, ours) -> takeOut(list, entry.getKey(), item, ours));
			if (!(value(path) instanceof Value.Arr)) continue;
			String previous = entry.getValue().previous;
			if (previous == null && list.items.isEmpty()) {
				doc.remove(path);
				continue;
			}
			list.save();
			// Adding and removing items can move spaces, so the player's own list goes back as they wrote it
			boolean restored = previous != null && same(format.read(previous), Value.arr(list.items), false);
			if (restored && !doc.source(path).equals(previous)) doc.setSource(path, previous);
		}
		tree = doc.tree();
		for (String key : deepestFirst(prior.objects)) {
			if (value(path(key)) instanceof Value.Obj object) {
				if (!object.isEmpty()) continue;
				doc.remove(path(key));
				tree = doc.tree();
			}
			next.objects.remove(key);
		}
		for (String key : deepestFirst(prior.settings.keySet())) {
			Setting setting = prior.settings.get(key);
			if (setting.applied != null) continue;
			if (wants.keySet().stream().anyMatch(want -> isInside(want, key))) {
				next.settings.put(key, setting);
				continue;
			}
			if (value(path(key)) instanceof Value.Obj object && object.isEmpty()) {
				restore(path(key), setting);
				tree = doc.tree();
			}
		}
	}

	/** Takes back one item the pack no longer asks for, or remembers that the player had removed it already. */
	private void takeOut(ListEdits list, String key, String item, boolean ours) {
		Value value = format.items().read(item);
		int found = ours ? list.indexOfOurs(value) : indexOf(list.items, value);
		if (found < 0) {
			next.declinedItems.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(item);
		} else if (ours) {
			list.remove(found);
		}
	}

	private void restore(DocPath path, Setting setting) {
		if (setting.previous == null) doc.remove(path);
		else doc.setSource(path, setting.previous);
	}

	private void collectObjects(DocPath path, Value.Obj object) {
		for (var member : object.members().entrySet()) {
			if (!(member.getValue() instanceof Value.Obj nested)) continue;
			DocPath child = path.appended(member.getKey());
			next.objects.add(pointer(child));
			collectObjects(child, nested);
		}
	}

	/** Edits to one list, which line files keep as JSON text inside a value. */
	private final class ListEdits {
		private final DocPath path;
		private final List<Value> items = new ArrayList<>();
		/** The player's own items and every item the pack asks for: what each of them equals is not another one rewritten. */
		private final List<Value> accountedFor = new ArrayList<>();
		private Document holder;
		private DocPath at;
		private boolean changed;

		private ListEdits(DocPath path, ItemList before, List<Value> wanted) {
			this.path = path;
			accountedFor.addAll(wanted);
			if (before != null) {
				for (String item : before.items.keySet()) {
					Value value = format.items().read(item);
					if (indexOf(accountedFor, value) < 0) accountedFor.add(value);
				}
				if (before.previous != null && format.read(before.previous) instanceof Value.Arr own) {
					accountedFor.addAll(own.elements());
				}
			}
			if (value(path) instanceof Value.Arr list) {
				items.addAll(list.elements());
				open();
			}
		}

		private void open() {
			boolean nested = format == MergeFormat.LINES;
			holder = nested ? JsonEdit.parse(doc.source(path)).document() : doc;
			at = nested ? DocPath.root() : path;
		}

		private void insert(int index, Item item) {
			if (holder == null) {
				makeRoom(path);
				doc.ensure(path, format == MergeFormat.LINES ? Value.str("[]") : Value.arr());
				open();
			}
			holder.insert(at.appended(index), item.value());
			items.add(index, item.value());
			spell(index, item);
		}

		private void set(int index, Item item) {
			holder.set(at.appended(index), item.value());
			items.set(index, item.value());
			spell(index, item);
		}

		private void spell(int index, Item item) {
			if (!(item.value() instanceof Value.Obj || item.value() instanceof Value.Arr)) {
				holder.setSource(at.appended(index), item.source());
			}
			changed = true;
		}

		/** Returns where an item the pack added is, also after a mod saved it in its own way, or -1. */
		private int indexOfOurs(Value item) {
			int exact = indexOf(items, item);
			if (exact >= 0) return exact;
			Set<Integer> taken = new HashSet<>();
			for (Value value : accountedFor) {
				for (int i = 0; i < items.size(); i++) {
					if (same(items.get(i), value, true) && taken.add(i)) break;
				}
			}
			for (int i = 0; i < items.size(); i++) {
				if (!taken.contains(i) && isRewritten(items.get(i), item)) return i;
			}
			return -1;
		}

		private void removeAll(Value item) {
			while (items.contains(item)) remove(items.indexOf(item));
		}

		private void remove(int index) {
			holder.remove(at.appended(index));
			items.remove(index);
			changed = true;
		}

		private void save() {
			if (changed && holder != doc) doc.setSource(path, holder.text());
		}
	}

	// --- Reading ---

	private Value value(DocPath path) {
		Value value = tree;
		for (DocPath.Segment segment : path.segments()) {
			if (!(value instanceof Value.Obj object)) return null;
			value = object.get(((DocPath.Segment.Key) segment).name());
		}
		return value == null ? null : format.meaning(value);
	}

	/** Returns the player's own text at {@code path}, or null when they have none. */
	private String ownSource(DocPath path) {
		return fresh || value(path) == null ? null : doc.source(path);
	}

	private static int indexOf(List<Value> items, Value item) {
		for (int i = 0; i < items.size(); i++) {
			if (same(items.get(i), item, true)) return i;
		}
		return -1;
	}

	/** Returns whether {@code live} is still the setting the pack applied, also after a mod saved it in its own way. */
	private boolean isOurs(Value live, Value applied) {
		return isSaved(live, applied) || isRewritten(live, applied);
	}

	/**
	 * Returns whether {@code live} means exactly what the pack applied, give or take how a number is saved. Only the plain
	 * settings of line files are text that may stand for a number. Everywhere else {@code "1.2"} and {@code "1.20"} are two
	 * different texts.
	 */
	private boolean isSaved(Value live, Value applied) {
		if (format == MergeFormat.LINES && live instanceof Value.Str a && applied instanceof Value.Str b
				&& NUMBER.matcher(a.value()).matches() && NUMBER.matcher(b.value()).matches()) {
			return sameNumber(new BigDecimal(a.value()), new BigDecimal(b.value()), true);
		}
		return same(live, applied, true);
	}

	/**
	 * Returns whether {@code live} is what a mod's own save makes of {@code ours}: a name in another letter case or with
	 * the default namespace spelled out, a number it rounded, and an object with default fields added or left out. That is
	 * enough to find what the pack put there, but an enforced value goes back to exactly what the pack ships.
	 */
	private static boolean isRewritten(Value live, Value ours) {
		if (live instanceof Value.Str a && ours instanceof Value.Str b) return name(a).equals(name(b));
		if (live instanceof Value.Arr a && ours instanceof Value.Arr b) {
			if (a.size() != b.size()) return false;
			for (int i = 0; i < a.size(); i++) {
				if (!isRewritten(a.get(i), b.get(i))) return false;
			}
			return true;
		}
		if (live instanceof Value.Obj a && ours instanceof Value.Obj b) {
			Value.Obj fewer = a.members().size() < b.members().size() ? a : b;
			Value.Obj more = fewer == a ? b : a;
			if (fewer.isEmpty()) return more.isEmpty();
			for (String key : fewer.members().keySet()) {
				if (more.get(key) == null || !isRewritten(more.get(key), fewer.get(key))) return false;
			}
			return true;
		}
		return same(live, ours, true);
	}

	private static String name(Value.Str text) {
		String name = text.value().strip().toLowerCase(Locale.ROOT);
		return name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
	}

	/**
	 * Compares values by meaning, so {@code 1} equals {@code 1.0}. {@code resaved} also accepts what a mod's own save
	 * makes of a number, such as {@code 0.1} kept as a float and written back as {@code 0.10000000149011612}.
	 */
	private static boolean same(Value a, Value b, boolean resaved) {
		if (a instanceof Value.Arr x && b instanceof Value.Arr y) {
			if (x.size() != y.size()) return false;
			for (int i = 0; i < x.size(); i++) {
				if (!same(x.get(i), y.get(i), resaved)) return false;
			}
			return true;
		}
		if (a instanceof Value.Obj x && b instanceof Value.Obj y) {
			if (!x.members().keySet().equals(y.members().keySet())) return false;
			for (String key : x.members().keySet()) {
				if (!same(x.get(key), y.get(key), resaved)) return false;
			}
			return true;
		}
		BigDecimal x = number(a);
		BigDecimal y = number(b);
		return x == null || y == null ? a.equals(b) : sameNumber(x, y, resaved);
	}

	private static boolean sameNumber(BigDecimal x, BigDecimal y, boolean resaved) {
		return x.compareTo(y) == 0 || resaved && (x.scale() > 0 || y.scale() > 0) && x.floatValue() == y.floatValue();
	}

	private static BigDecimal number(Value value) {
		if (value instanceof Value.Int integer) return BigDecimal.valueOf(integer.value());
		if (value instanceof Value.Float decimal && Double.isFinite(decimal.value())) {
			return BigDecimal.valueOf(decimal.value());
		}
		return null;
	}

	private static String pointer(DocPath path) {
		StringBuilder pointer = new StringBuilder();
		for (DocPath.Segment segment : path.segments()) {
			pointer.append('/').append(((DocPath.Segment.Key) segment).name().replace("~", "~0").replace("/", "~1"));
		}
		return pointer.toString();
	}

	private static DocPath path(String pointer) {
		DocPath path = DocPath.root();
		for (String key : pointer.substring(1).split("/", -1)) {
			path = path.appended(key.replace("~1", "/").replace("~0", "~"));
		}
		return path;
	}

	private static boolean isInside(String pointer, String ancestor) {
		return pointer.startsWith(ancestor + "/");
	}

	private static List<String> deepestFirst(Set<String> pointers) {
		return pointers.stream()
				.sorted(Comparator.comparingInt((String pointer) -> path(pointer).size()).reversed())
				.toList();
	}
}
