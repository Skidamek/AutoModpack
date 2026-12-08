package pl.skidam.automodpack.networking.content;

import pl.skidam.automodpack_core.client.JoinOutcome;

/** The login wire response; every code is owned by the core join outcome so the two vocabularies cannot drift. */
public enum LoginUpdateResponse {
	CONTINUE(JoinOutcome.CONTINUE),
	UPDATE_REQUIRED(JoinOutcome.UPDATE_REQUIRED),
	HOST_ERROR(JoinOutcome.HOST_ERROR),
	CLIENT_REJECTED(JoinOutcome.CLIENT_REJECTED),
	CLIENT_DECLINED(JoinOutcome.CLIENT_DECLINED),
	JOIN_CANCELLED(JoinOutcome.JOIN_CANCELLED),
	CONTRACT_MISMATCH(JoinOutcome.CONTRACT_MISMATCH),
	LOADER_MISMATCH(JoinOutcome.LOADER_MISMATCH),
	GENERATING(JoinOutcome.GENERATING);

	private final JoinOutcome outcome;

	LoginUpdateResponse(JoinOutcome outcome) {
		this.outcome = outcome;
	}

	public byte code() {
		return outcome.code();
	}

	public static LoginUpdateResponse fromOutcome(JoinOutcome outcome) {
		for (LoginUpdateResponse response : values()) {
			if (response.outcome == outcome) return response;
		}
		return HOST_ERROR;
	}

	public static LoginUpdateResponse fromCode(byte code) {
		return fromOutcome(JoinOutcome.fromCode(code));
	}
}
