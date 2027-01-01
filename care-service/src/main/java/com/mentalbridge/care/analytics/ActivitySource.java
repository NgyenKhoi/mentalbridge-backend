package com.mentalbridge.care.analytics;

import java.util.List;

record ActivitySource<T>(List<T> items, boolean limited, RuntimeException failure) {

	static <T> ActivitySource<T> failed(RuntimeException failure) {
		return new ActivitySource<>(List.of(), false, failure);
	}

	static IllegalStateException malformed(String source) {
		return new IllegalStateException("Malformed " + source + " activity response");
	}
}
