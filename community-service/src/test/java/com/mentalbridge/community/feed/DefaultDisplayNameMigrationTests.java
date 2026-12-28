package com.mentalbridge.community.feed;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.Yaml;

class DefaultDisplayNameMigrationTests {

	static final String GARBLED_NAME = "Th\u0102\u00a0nh vi\u0102\u00aan MentalBridge";

	@Test
	void replacesExactlyTheGarbledValueWithTheSharedDefault() throws Exception {
		var literals = Pattern.compile("U&'([^']*)'").matcher(sql()).results()
				.map(literal -> decode(literal.group(1))).toList();

		assertThat(literals).containsExactly("Th\u00e0nh vi\u00ean MentalBridge", GARBLED_NAME);
		assertThat(sql()).contains("WHERE display_name = U&'").matches("\\p{ASCII}+");
	}

	@SuppressWarnings("unchecked")
	static String sql() throws Exception {
		try (var source = new ClassPathResource("db/changelog/changes/0028-community-default-display-name.yaml")
				.getInputStream()) {
			var root = (Map<String, List<Map<String, Map<String, Object>>>>) new Yaml().load(source);
			var changes = (List<Map<String, Map<String, Object>>>) root.get("databaseChangeLog").getFirst()
					.get("changeSet").get("changes");
			return (String) changes.getFirst().get("sql").get("sql");
		}
	}

	private static String decode(String literal) {
		return Pattern.compile("\\\\([0-9A-F]{4})").matcher(literal)
				.replaceAll(escape -> Character.toString(Integer.parseInt(escape.group(1), 16)));
	}
}
