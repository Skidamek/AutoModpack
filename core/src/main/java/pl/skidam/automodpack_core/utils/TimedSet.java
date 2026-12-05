package pl.skidam.automodpack_core.utils;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/*
* A simple set-like structure where elements expire after a certain lifetime.
* */
public class TimedSet<T> {
	private final Map<T, Long> map = new ConcurrentHashMap<>();
	private final long lifetimeMillis;

	public TimedSet(long lifetimeMillis) {
		this.lifetimeMillis = lifetimeMillis;
	}

	public void add(T value) {
		cleanup();
		map.put(value, System.currentTimeMillis() + lifetimeMillis);
	}

	public boolean contains(T value) {
		cleanup();
		Long expiryTime = map.get(value);
		return expiryTime != null && expiryTime > System.currentTimeMillis();
	}

	public void remove(T value) {
		map.remove(value);
	}

	private void cleanup() {
		long now = System.currentTimeMillis();
		map.entrySet().removeIf(entry -> entry.getValue() <= now);
	}
}
