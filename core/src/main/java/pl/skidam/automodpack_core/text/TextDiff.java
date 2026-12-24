package pl.skidam.automodpack_core.text;

import java.util.ArrayList;
import java.util.List;

/** What changed between two texts, line by line, with a few unchanged lines around every change. */
public final class TextDiff {
	private static final int CONTEXT = 3;
	/** Past this many compared pairs a changed part is shown as its old lines and then its new ones. */
	private static final long MAX_PAIRS = 1_000_000;

	private TextDiff() {}

	public enum Kind {
		SAME,
		ADDED,
		REMOVED,
		/** Stands for unchanged lines that were left out. */
		GAP
	}

	public record Line(Kind kind, String text) {}

	/** Every line of a text that is not compared to another. */
	public static List<Line> whole(String text) {
		return split(text).stream().map(line -> new Line(Kind.SAME, line)).toList();
	}

	public static List<Line> between(String before, String after) {
		return withoutFarLines(allLines(split(before), split(after)));
	}

	private static List<String> split(String text) {
		List<String> lines = new ArrayList<>(List.of(text.split("\\R", -1)));
		if (lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
		return lines;
	}

	private static List<Line> allLines(List<String> before, List<String> after) {
		int start = 0;
		int shorter = Math.min(before.size(), after.size());
		while (start < shorter && before.get(start).equals(after.get(start))) start++;
		int end = 0;
		while (end < shorter - start && before.get(before.size() - 1 - end).equals(after.get(after.size() - 1 - end))) {
			end++;
		}
		List<Line> lines = new ArrayList<>();
		add(lines, Kind.SAME, before.subList(0, start));
		addChanged(lines, before.subList(start, before.size() - end), after.subList(start, after.size() - end));
		add(lines, Kind.SAME, before.subList(before.size() - end, before.size()));
		return lines;
	}

	private static void add(List<Line> lines, Kind kind, List<String> texts) {
		for (String text : texts) lines.add(new Line(kind, text));
	}

	/** Keeps the longest run of lines both sides share, in order. */
	private static void addChanged(List<Line> lines, List<String> before, List<String> after) {
		if ((long) before.size() * after.size() > MAX_PAIRS) {
			add(lines, Kind.REMOVED, before);
			add(lines, Kind.ADDED, after);
			return;
		}
		int[][] shared = new int[before.size() + 1][after.size() + 1];
		for (int b = before.size() - 1; b >= 0; b--) {
			for (int a = after.size() - 1; a >= 0; a--) {
				shared[b][a] = before.get(b).equals(after.get(a)) ? shared[b + 1][a + 1] + 1
						: Math.max(shared[b + 1][a], shared[b][a + 1]);
			}
		}
		int b = 0;
		int a = 0;
		while (b < before.size() && a < after.size()) {
			if (before.get(b).equals(after.get(a))) {
				lines.add(new Line(Kind.SAME, before.get(b++)));
				a++;
			} else if (shared[b + 1][a] >= shared[b][a + 1]) {
				lines.add(new Line(Kind.REMOVED, before.get(b++)));
			} else {
				lines.add(new Line(Kind.ADDED, after.get(a++)));
			}
		}
		add(lines, Kind.REMOVED, before.subList(b, before.size()));
		add(lines, Kind.ADDED, after.subList(a, after.size()));
	}

	private static List<Line> withoutFarLines(List<Line> lines) {
		boolean[] near = new boolean[lines.size()];
		for (int i = 0; i < lines.size(); i++) {
			if (lines.get(i).kind() == Kind.SAME) continue;
			int last = Math.min(lines.size() - 1, i + CONTEXT);
			for (int around = Math.max(0, i - CONTEXT); around <= last; around++) near[around] = true;
		}
		List<Line> kept = new ArrayList<>();
		for (int i = 0; i < lines.size(); i++) {
			if (near[i]) {
				kept.add(lines.get(i));
			} else if (i == 0 || near[i - 1]) {
				kept.add(new Line(Kind.GAP, ""));
			}
		}
		return kept;
	}
}
