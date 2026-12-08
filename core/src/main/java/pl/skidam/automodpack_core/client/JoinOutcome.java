package pl.skidam.automodpack_core.client;

/** The join decision's wire vocabulary; the byte codes are the login protocol contract. */
public enum JoinOutcome {
	CONTINUE((byte) 0),
	UPDATE_REQUIRED((byte) 1),
	HOST_ERROR((byte) 2),
	CLIENT_REJECTED((byte) 3),
	CLIENT_DECLINED((byte) 4),
	JOIN_CANCELLED((byte) 5),
	CONTRACT_MISMATCH((byte) 6),
	LOADER_MISMATCH((byte) 7),
	GENERATING((byte) 8);

	private final byte code;

	JoinOutcome(byte code) {
		this.code = code;
	}

	public byte code() {
		return code;
	}

	public static JoinOutcome fromCode(byte code) {
		for (JoinOutcome outcome : values()) {
			if (outcome.code == code) return outcome;
		}
		return HOST_ERROR;
	}
}
