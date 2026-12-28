package com.mentalbridge.care.shared;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public interface AccountStatusProblems {
	void invalidToken(HttpServletRequest request, HttpServletResponse response) throws IOException;

	void authenticationDependencyUnavailable(HttpServletRequest request, HttpServletResponse response)
			throws IOException;
}
