package pl.skidam.automodpack_core.modpack.boot;

import java.util.List;

/** What the group check found, worded for the admin: one problem per cause, the ones that hit default players first. */
public record BootReport(List<Problem> problems) {
	public static final BootReport CLEAN = new BootReport(List.of());

	public BootReport {
		problems = List.copyOf(problems);
	}

	/** {@code headline} says who is affected, {@code lines} say why and what to do about it. */
	public record Problem(String headline, List<String> lines, boolean byDefault) {
		public Problem {
			lines = List.copyOf(lines);
		}
	}

	/** The problems a player who changes nothing runs into. */
	public List<Problem> byDefault() {
		return problems.stream().filter(Problem::byDefault).toList();
	}
}
