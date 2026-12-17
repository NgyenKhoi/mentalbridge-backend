package com.mentalbridge.care.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import liquibase.changelog.ChangeLogParameters;
import liquibase.parser.ChangeLogParserFactory;
import liquibase.resource.ClassLoaderResourceAccessor;

class CareLiquibaseChangelogTests {

	@Test
	void masterChangelogResolvesEveryFoundationChangeset() throws Exception {
		var path = "db/changelog/db.changelog-master.yaml";
		try (var resources = new ClassLoaderResourceAccessor()) {
			var parser = ChangeLogParserFactory.getInstance().getParser(path, resources);
			var changelog = parser.parse(path, new ChangeLogParameters(), resources);

			assertThat(changelog.getChangeSets()).extracting(changeSet -> changeSet.getId()).containsExactly(
					"care-001-pgcrypto",
					"care-002-profile-consent",
					"care-003-assessment-foundation",
					"care-004-phq9-reference-data",
					"care-005-assessment-safety-policy-provenance",
					"care-006-phq9-vi-vn-reference-data",
					"care-010-assessment-disclosure-provenance",
					"care-007-profile-preference-defaults",
					"care-008-gad7-and-phq9-v2-reference-data",
					"care-009-combined-support-routing",
					"care-011-domain-aware-support-evaluation-v2",
					"care-012-support-guide",
					"care-013-support-plan-draft",
					"care-014-support-plan-choice-activation",
					"care-015-support-plan-activity-occurrences",
					"care-016-support-plan-lifecycle-history",
					"care-017-support-plan-engagement",
					"care-018-screening-meaning-copy",
					"care-019-reassessment-summary",
					"care-020-reassessment-self-report",
					"care-021-support-plan-replacement-review",
					"care-022-screening-episode",
					"care-023-consultation-brief",
					"care-024-plan-change-request",
					"care-025-consultation-brief-ai-draft",
					"care-026-support-plan-actions",
					"care-027-support-plan-personalization",
					"care-028-support-plan-cadence",
					"care-029-support-plan-schedule-activation",
					"care-030-support-plan-schedule-generation-cutoff",
					"care-031-support-plan-proposal-cycle",
					"care-032-resource-completion-evidence",
					"care-033-ai-voice-processing-consent",
					"care-034-ai-consent-levels",
					"care-035-reassessment-symptom-checklist",
					"care-036-owner-cycle-review-evidence",
					"care-037-reassessment-summary-without-journal",
					"care-038-review-due-occurrence-pause",
					"care-039-anonymous-session-claim");
		}
	}

}
