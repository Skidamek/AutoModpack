package pl.skidam.automodpack_core.utils;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/*
* A simple set-like structure where elements expire after a certain lifetime.
* Uses the monotonic clock so wall-clock jumps cannot extend or shorten a lifetime.
* */
public class TimedSet<T> {
	private final Map<T, Long> map = new ConcurrentHashMap<>();
	private final long lifetimeNanos;

	public TimedSet(long lifetimeMillis) {
		this.lifetimeNanos = TimeUnit.MILLISECONDS.toNanos(lifetimeMillis);
	}

	public void add(T value) {
		cleanup();
		map.put(value, System.nanoTime() + lifetimeNanos);
	}

	public boolean contains(T value) {
		cleanup();
		Long expiryTime = map.get(value);
		return expiryTime != null && expiryTime - System.nanoTime() > 0;
	}

	public void remove(T value) {
		map.remove(value);
	}

	private void cleanup() {
		long now = System.nanoTime();
		map.entrySet().removeIf(entry -> entry.getValue() - now <= 0);
	}
}
