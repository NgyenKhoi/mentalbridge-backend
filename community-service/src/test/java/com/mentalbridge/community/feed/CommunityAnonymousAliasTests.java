package com.mentalbridge.community.feed;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class CommunityAnonymousAliasTests {

	@Test
	void isStableForOnePostAndVariesAcrossPosts() {
		var postId = UUID.fromString("7b4c1f3e-2d6a-4b8e-9f10-3a5c7e9d1b20");
		assertThat(CommunityAnonymousAlias.forPost(postId)).isEqualTo(CommunityAnonymousAlias.forPost(postId))
				.matches("\\S+ \\S+ [1-9]\\d");

		var aliases = new HashSet<String>();
		IntStream.range(0, 200).forEach(i -> aliases.add(CommunityAnonymousAlias.forPost(UUID.randomUUID())));
		assertThat(aliases).hasSizeGreaterThan(190);
		assertThat(aliases).allSatisfy(alias -> assertThat(alias.length()).isLessThanOrEqualTo(80));
	}
}
