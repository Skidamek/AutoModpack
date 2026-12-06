package pl.skidam.automodpack_core.auth;

import java.util.HashMap;
import java.util.Map;

public class AuthJsons {

	public static class SecretsFields {
		public Map<String, IssuedSecret> secrets = new HashMap<>();
	}
}
