package com.mentalbridge.care.shared;

import java.util.function.Supplier;

public final class IfMatchVersion {

	private IfMatchVersion() {
	}

	public static long parse(String ifMatch, Supplier<ApiException> invalid) {
		if (ifMatch == null || !ifMatch.matches("^\"[0-9]+\"$")) throw invalid.get();
		try {
			return Long.parseLong(ifMatch.substring(1, ifMatch.length() - 1));
		}
		catch (NumberFormatException exception) {
			throw invalid.get();
		}
	}
}
