package com.mentalbridge.community.feed;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.UUID;

/**
 * The public name of an anonymous post's author, e.g. "Mây Xanh 27".
 *
 * <p>Derived from the post id only, so it is stable inside one post (the post and its author's comments) and
 * carries nothing about the person: two anonymous posts by the same member get unrelated aliases.
 */
final class CommunityAnonymousAlias {

	private static final List<String> NOUNS = List.of("Mây", "Lá", "Gió", "Sóng", "Nắng", "Sương", "Suối", "Đồi",
			"Hoa", "Cỏ", "Trăng", "Sao", "Mưa", "Biển", "Núi", "Rừng", "Cát", "Tre", "Sen", "Thông", "Bướm", "Chim",
			"Hồ", "Đá");
	private static final List<String> ADJECTIVES = List.of("Xanh", "Hiền", "Nhẹ", "Ấm", "Lặng", "Mới", "Trong",
			"Dịu", "Thơm", "Vàng", "Bạc", "Hồng", "Sớm", "Khẽ", "An", "Vui", "Nhỏ", "Mát", "Tím", "Thu");

	private CommunityAnonymousAlias() {
	}

	static String forPost(UUID postId) {
		var digest = sha256(postId.toString());
		var noun = NOUNS.get(Byte.toUnsignedInt(digest[0]) % NOUNS.size());
		var adjective = ADJECTIVES.get(Byte.toUnsignedInt(digest[1]) % ADJECTIVES.size());
		var number = 10 + (Byte.toUnsignedInt(digest[2]) << 8 | Byte.toUnsignedInt(digest[3])) % 90;
		return noun + " " + adjective + " " + number;
	}

	private static byte[] sha256(String value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}
}
