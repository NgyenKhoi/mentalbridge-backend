package com.mentalbridge.consultation.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.ConsultationTestProperties;
import com.mentalbridge.consultation.TestcontainersConfiguration;
import com.mentalbridge.consultation.specialist.SupportArea;

/** Report5 Unit Test UTCIDs MB-056..MB-063 for specialist discovery filters, factors and error paths. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class DiscoveryFilterAndErrorIntegrationTests extends ConsultationTestProperties {

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired ObjectMapper json;
	@MockitoBean ScreeningContextResolver screeningContexts;

	@Test
	void mb056Utcid04MalformedOrForeignCursorIsRejectedAsStale() throws Exception {
		var first = profile("APPROVED", "Cursor A", SupportArea.ANXIETY_SYMPTOMS, "vi");
		var second = profile("APPROVED", "Cursor B", SupportArea.ANXIETY_SYMPTOMS, "vi");
		slot(first, Instant.now().plusSeconds(86_400));
		slot(second, Instant.now().plusSeconds(90_000));
		var page = mvc.perform(get("/api/v1/specialists").with(user()).param("limit", "1"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.nextCursor").isNotEmpty()).andReturn();
		var cursor = json.readTree(page.getResponse().getContentAsByteArray()).get("nextCursor").asText();

		mvc.perform(get("/api/v1/specialists").with(user()).param("cursor", "%%not-a-cursor%%"))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DISCOVERY_CURSOR_STALE"));
		mvc.perform(get("/api/v1/specialists").with(user()).param("limit", "1").param("language", "en")
				.param("cursor", cursor))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DISCOVERY_CURSOR_STALE"));
	}

	@Test
	void mb057Utcid02SupportAreaFilterNarrowsToExactArea() throws Exception {
		var depressive = profile("APPROVED", "Depressive support", SupportArea.DEPRESSIVE_SYMPTOMS, "vi");
		var anxiety = profile("APPROVED", "Anxiety support", SupportArea.ANXIETY_SYMPTOMS, "vi");
		slot(depressive, Instant.now().plusSeconds(86_400));
		slot(anxiety, Instant.now().plusSeconds(86_400));

		mvc.perform(get("/api/v1/specialists").with(user()).param("supportArea", "DEPRESSIVE_SYMPTOMS"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1))
				.andExpect(jsonPath("$.items[0].specialistAccountId").value(depressive.toString()))
				.andExpect(jsonPath("$.items[0].supportAreas").value(contains("DEPRESSIVE_SYMPTOMS")))
				.andExpect(jsonPath("$.items[0].explanation.compatibility").value("NEUTRAL"));
	}

	@Test
	void mb057Utcid03ValidFilterWithoutApprovedMatchReturnsEmptyList() throws Exception {
		var pending = profile("PENDING", "Pending depressive", SupportArea.DEPRESSIVE_SYMPTOMS, "vi");
		slot(pending, Instant.now().plusSeconds(86_400));
		profile("APPROVED", "Approved anxiety", SupportArea.ANXIETY_SYMPTOMS, "vi");

		mvc.perform(get("/api/v1/specialists").with(user()).param("supportArea", "DEPRESSIVE_SYMPTOMS"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0))
				.andExpect(jsonPath("$.items").isEmpty()).andExpect(jsonPath("$.nextCursor").doesNotExist());
	}

	@Test
	void mb058Utcid01SupportAreaFilterReturnsOnlyApprovedProvidersOfThatArea() throws Exception {
		var withSlot = profile("APPROVED", "Area with slot", SupportArea.ANXIETY_SYMPTOMS, "vi");
		var withoutSlot = profile("APPROVED", "Area without slot", SupportArea.ANXIETY_SYMPTOMS, "vi");
		var pending = profile("PENDING", "Area pending", SupportArea.ANXIETY_SYMPTOMS, "vi");
		var otherArea = profile("APPROVED", "Other area", SupportArea.DEPRESSIVE_SYMPTOMS, "vi");
		slot(withSlot, Instant.now().plusSeconds(86_400));
		slot(pending, Instant.now().plusSeconds(86_400));
		slot(otherArea, Instant.now().plusSeconds(86_400));

		mvc.perform(get("/api/v1/specialists").with(user()).param("supportArea", "ANXIETY_SYMPTOMS"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(2))
				.andExpect(jsonPath("$.items[*].supportAreas[*]").value(everyItem(is("ANXIETY_SYMPTOMS"))))
				.andExpect(jsonPath("$.items[0].specialistAccountId").value(withSlot.toString()))
				.andExpect(jsonPath("$.items[0].explanation.hasSelectableSlot").value(true))
				.andExpect(jsonPath("$.items[1].specialistAccountId").value(withoutSlot.toString()))
				.andExpect(jsonPath("$.items[1].explanation.hasSelectableSlot").value(false))
				.andExpect(jsonPath("$.items[1].selectableSlots").isEmpty());
	}

	@Test
	void mb058Utcid02LanguageUsesReviewedLanguageListAsRankingFactor() throws Exception {
		var english = profile("APPROVED", "English earlier", SupportArea.ANXIETY_SYMPTOMS, "en");
		var vietnamese = profile("APPROVED", "Vietnamese later", SupportArea.ANXIETY_SYMPTOMS, "vi");
		slot(english, Instant.now().plusSeconds(86_400));
		slot(vietnamese, Instant.now().plusSeconds(172_800));

		mvc.perform(get("/api/v1/specialists").with(user()).param("language", "VI"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(2))
				.andExpect(jsonPath("$.items[0].specialistAccountId").value(vietnamese.toString()))
				.andExpect(jsonPath("$.items[0].languages").value(contains("vi")))
				.andExpect(jsonPath("$.items[0].explanation.languageMatched").value(true))
				.andExpect(jsonPath("$.items[1].specialistAccountId").value(english.toString()))
				.andExpect(jsonPath("$.items[1].explanation.languageMatched").value(false));
	}

	@Test
	void mb058Utcid03CombinedSupportAreaAndLanguageFiltersAndRanks() throws Exception {
		var areaEnglish = profile("APPROVED", "Area English", SupportArea.DEPRESSIVE_SYMPTOMS, "en");
		var areaFrench = profile("APPROVED", "Area French", SupportArea.DEPRESSIVE_SYMPTOMS, "fr");
		var otherAreaFrench = profile("APPROVED", "Other area French", SupportArea.ANXIETY_SYMPTOMS, "fr");
		slot(areaEnglish, Instant.now().plusSeconds(86_400));
		slot(areaFrench, Instant.now().plusSeconds(172_800));
		slot(otherAreaFrench, Instant.now().plusSeconds(86_400));

		mvc.perform(get("/api/v1/specialists").with(user()).param("supportArea", "DEPRESSIVE_SYMPTOMS")
				.param("language", "fr"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(2))
				.andExpect(jsonPath("$.items[0].specialistAccountId").value(areaFrench.toString()))
				.andExpect(jsonPath("$.items[0].explanation.languageMatched").value(true))
				.andExpect(jsonPath("$.items[1].specialistAccountId").value(areaEnglish.toString()))
				.andExpect(jsonPath("$.items[1].explanation.languageMatched").value(false))
				.andExpect(jsonPath("$.items[*].supportAreas[*]").value(everyItem(is("DEPRESSIVE_SYMPTOMS"))));
	}

	@Test
	void mb058Utcid05ValidCombinedFiltersWithNoMatchReturnEmptyList() throws Exception {
		slot(profile("APPROVED", "Only anxiety", SupportArea.ANXIETY_SYMPTOMS, "vi"), Instant.now().plusSeconds(86_400));

		mvc.perform(get("/api/v1/specialists").with(user()).param("supportArea", "DEPRESSIVE_SYMPTOMS")
				.param("language", "zh").param("timezone", "Asia/Ho_Chi_Minh").param("modality", "IN_APP_CHAT"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0))
				.andExpect(jsonPath("$.items").isEmpty());
	}

	@Test
	void mb059Utcid02PendingProfileIsNotDiscoverableWhileApprovedWithoutSlotsOpens() throws Exception {
		var pending = profile("PENDING", "Pending detail", SupportArea.ANXIETY_SYMPTOMS, "vi");
		slot(pending, Instant.now().plusSeconds(86_400));
		var approvedNoSlots = profile("APPROVED", "Approved no slots", SupportArea.ANXIETY_SYMPTOMS, "vi");

		mvc.perform(get("/api/v1/specialists/{id}", pending).with(user()))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SPECIALIST_NOT_DISCOVERABLE"));
		mvc.perform(get("/api/v1/specialists/{id}", approvedNoSlots).with(user()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.specialistAccountId").value(approvedNoSlots.toString()))
				.andExpect(jsonPath("$.selectableSlots").isEmpty())
				.andExpect(jsonPath("$.explanation.hasSelectableSlot").value(false));
	}

	@Test
	void mb059Utcid04UnknownSpecialistDetailReturnsNotFound() throws Exception {
		mvc.perform(get("/api/v1/specialists/{id}", UUID.randomUUID()).with(user()))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SPECIALIST_NOT_DISCOVERABLE"));
	}

	@Test
	void mb060Utcid03ScreeningContextWithExplicitFiltersAndNoMatchReturnsEmptyList() throws Exception {
		var evaluation = UUID.randomUUID();
		when(screeningContexts.resolve(evaluation, "token")).thenReturn(Optional.of(
				new ScreeningContextResolver.ScreeningContext("screening-policy-v2",
						Map.of(SupportArea.DEPRESSIVE_SYMPTOMS, 2))));
		slot(profile("APPROVED", "Anxiety only", SupportArea.ANXIETY_SYMPTOMS, "vi"), Instant.now().plusSeconds(86_400));

		mvc.perform(get("/api/v1/specialists").with(user()).param("supportEvaluationId", evaluation.toString())
				.param("supportArea", "DEPRESSIVE_SYMPTOMS"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.contextState").value("APPLIED"))
				.andExpect(jsonPath("$.count").value(0)).andExpect(jsonPath("$.items").isEmpty());
	}

	@Test
	void mb060Utcid05DiscoveryWithoutAuthenticationIsUnauthorized() throws Exception {
		mvc.perform(get("/api/v1/specialists"))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
	}

	@Test
	void mb061Utcid02LanguageAndAvailabilityFactorsAreDeterministicPolicyCodes() throws Exception {
		var matched = profile("APPROVED", "Matched with slot", SupportArea.ANXIETY_SYMPTOMS, "vi");
		var unmatched = profile("APPROVED", "Unmatched no slot", SupportArea.ANXIETY_SYMPTOMS, "en");
		slot(matched, Instant.now().plusSeconds(86_400));

		var response = mvc.perform(get("/api/v1/specialists").with(user()).param("language", "vi"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(2))
				.andExpect(jsonPath("$.rankingPolicyVersion").value("specialist-discovery-v2"))
				.andExpect(jsonPath("$.items[0].specialistAccountId").value(matched.toString()))
				.andExpect(jsonPath("$.items[0].explanation.languageMatched").value(true))
				.andExpect(jsonPath("$.items[0].explanation.hasSelectableSlot").value(true))
				.andExpect(jsonPath("$.items[0].explanation.earliestSelectableStartAt").isNotEmpty())
				.andExpect(jsonPath("$.items[0].explanation.compatibility").value("NEUTRAL"))
				.andExpect(jsonPath("$.items[0].explanation.codes").value(hasItems("NO_SCREENING_CONTEXT",
						"REQUESTED_LANGUAGE_MATCH", "SELECTABLE_SLOT_AVAILABLE")))
				.andExpect(jsonPath("$.items[1].specialistAccountId").value(unmatched.toString()))
				.andExpect(jsonPath("$.items[1].explanation.languageMatched").value(false))
				.andExpect(jsonPath("$.items[1].explanation.hasSelectableSlot").value(false))
				.andExpect(jsonPath("$.items[1].explanation.codes").value(hasItems(
						"REQUESTED_LANGUAGE_NOT_MATCHED", "NO_SELECTABLE_SLOT")))
				.andReturn().getResponse().getContentAsString();
		assertThat(response).doesNotContain("diagnos", "severity", "score");
	}

	@Test
	void mb062Utcid02AbsentRatingIsNotFabricatedInDiscoveryOrDetail() throws Exception {
		var unrated = profile("APPROVED", "Unrated specialist", SupportArea.ANXIETY_SYMPTOMS, "vi");
		slot(unrated, Instant.now().plusSeconds(86_400));

		var list = mvc.perform(get("/api/v1/specialists").with(user()))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1))
				.andExpect(jsonPath("$.items[0].ratingAggregate").doesNotExist())
				.andExpect(jsonPath("$.items[0].explanation.ratingTieBreakerApplied").value(false))
				.andExpect(jsonPath("$.items[0].explanation.codes").value(hasItem("RATING_NOT_AVAILABLE")))
				.andReturn().getResponse().getContentAsString();
		mvc.perform(get("/api/v1/specialists/{id}", unrated).with(user()))
				.andExpect(status().isOk()).andExpect(jsonPath("$.ratingAggregate").doesNotExist())
				.andExpect(jsonPath("$.explanation.codes").value(hasItem("RATING_NOT_AVAILABLE")));
		assertThat(list).doesNotContain("averageRating", "ratingCount", "reviews");
	}

	@Test
	void mb063Utcid03NoBookableSlotInRequestedPeriodReturnsEmptyList() throws Exception {
		var base = Instant.now().truncatedTo(ChronoUnit.SECONDS);
		slot(profile("APPROVED", "Slot outside window", SupportArea.ANXIETY_SYMPTOMS, "vi"), base.plus(2, ChronoUnit.DAYS));

		mvc.perform(get("/api/v1/bookable-slots").with(user())
				.param("from", base.plus(80, ChronoUnit.DAYS).toString())
				.param("to", base.plus(81, ChronoUnit.DAYS).toString()))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0))
				.andExpect(jsonPath("$.items").isEmpty());
	}

	@Test
	void mb063Utcid04InvalidBookableSlotRangeIsRejected() throws Exception {
		var base = Instant.now().truncatedTo(ChronoUnit.SECONDS);
		mvc.perform(get("/api/v1/bookable-slots").with(user())
				.param("from", base.plus(2, ChronoUnit.DAYS).toString())
				.param("to", base.plus(1, ChronoUnit.DAYS).toString()))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BOOKABLE_SLOT_RANGE"));
		mvc.perform(get("/api/v1/bookable-slots").with(user())
				.param("from", base.toString()).param("to", base.plus(91, ChronoUnit.DAYS).toString()))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BOOKABLE_SLOT_RANGE"));
		mvc.perform(get("/api/v1/bookable-slots").with(user()).param("from", "tomorrow"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BOOKABLE_SLOT_RANGE"));
	}

	@Test
	void mb063Utcid05UnknownSpecialistSlotWindowReturnsNotFound() throws Exception {
		var base = Instant.now().truncatedTo(ChronoUnit.SECONDS);
		mvc.perform(get("/api/v1/specialists/{id}", UUID.randomUUID()).with(user())
				.param("from", base.toString()).param("to", base.plus(7, ChronoUnit.DAYS).toString()))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SPECIALIST_NOT_DISCOVERABLE"));
	}

	private UUID profile(String status, String name, SupportArea area, String language) {
		var specialist = UUID.randomUUID();
		var reviewed = !"PENDING".equals(status);
		jdbc.sql("""
				insert into specialist_profile (
				 account_id, display_name, biography, years_experience, timezone, approval_status,
				 submitted_at, reviewed_at, reviewed_by
				) values (:id, :name, 'Synthetic public biography', 5, 'Asia/Ho_Chi_Minh', :status,
				 :submitted, :reviewed, :reviewer)
				""").param("id", specialist).param("name", name).param("status", status)
				.param("submitted", Timestamp.from(Instant.now().minusSeconds(3_600)))
				.param("reviewed", reviewed ? Timestamp.from(Instant.now().minusSeconds(1_800)) : null)
				.param("reviewer", reviewed ? UUID.randomUUID() : null).update();
		jdbc.sql("insert into specialist_profile_support_area values (:id, :area)")
				.param("id", specialist).param("area", area.name()).update();
		jdbc.sql("insert into specialist_profile_language values (:id, :language)")
				.param("id", specialist).param("language", language).update();
		return specialist;
	}

	private UUID slot(UUID specialist, Instant start) {
		var slot = UUID.randomUUID();
		jdbc.sql("""
				insert into availability_slot (
				 id, specialist_account_id, start_at, end_at, timezone, modality, status,
				 idempotency_key, created_at, updated_at
				) values (:id, :specialist, :start, :end, 'Asia/Ho_Chi_Minh', 'IN_APP_CHAT', 'ACTIVE',
				 :key, now(), now())
				""").param("id", slot).param("specialist", specialist).param("start", Timestamp.from(start))
				.param("end", Timestamp.from(start.plusSeconds(3_600))).param("key", "discovery-utcid-" + slot).update();
		return slot;
	}

	private RequestPostProcessor user() {
		return jwt().jwt(token -> token.subject(UUID.randomUUID().toString()).tokenValue("token"))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}
}
