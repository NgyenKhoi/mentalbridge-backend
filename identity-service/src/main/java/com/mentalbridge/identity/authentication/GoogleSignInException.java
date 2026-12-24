package com.mentalbridge.identity.authentication;

public class GoogleSignInException extends RuntimeException {

	public enum Reason {
		REJECTED, EMAIL_UNVERIFIED, UNAVAILABLE, ROLE_MISMATCH
	}

	private final Reason reason;

	public GoogleSignInException(Reason reason) {
		super("Google sign-in failed: " + reason);
		this.reason = reason;
	}

	public Reason reason() {
		return reason;
	}

}
