package pl.skidam.automodpack_core.protocol;

import java.io.ByteArrayOutputStream;

/** An in-memory body tap that refuses to grow past its cap: a tripwire for documents that are small by contract. */
public final class CappedByteArrayOutputStream extends ByteArrayOutputStream {
	private final int limit;
	private final String what;

	public CappedByteArrayOutputStream(int limit, String what) {
		this.limit = limit;
		this.what = what;
	}

	@Override
	public synchronized void write(int b) {
		if (count + 1 > limit) throw new IllegalStateException(what + " exceeded " + limit + " bytes");
		super.write(b);
	}

	@Override
	public synchronized void write(byte[] b, int off, int len) {
		if (count + len > limit) throw new IllegalStateException(what + " exceeded " + limit + " bytes");
		super.write(b, off, len);
	}
}
