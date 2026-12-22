package com.mentalbridge.care.assessment;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.mentalbridge.care.CareTestProperties;
import com.mentalbridge.care.TestcontainersConfiguration;

/** Guest reads of current and historical PHQ-9/GAD-7 definitions (MB-013, MB-014, MB-018, MB-023). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class QuestionnaireCatalogScenarioTests extends CareTestProperties {

	private static final UUID PHQ9_EN_US_DEFINITION_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
	private static final UUID GAD7_VI_VN_DEFINITION_ID = UUID.fromString("10000000-0000-0000-0000-000000000003");
	private static final String LOCALE_17_CHARACTERS = "vi-VN-xxxxxxxxxxx";

	@Autowired
	private MockMvc mvc;

	@Test
	void mb013Utcid03GuestPhq9WithUnsupportedLocaleIsNotFound() throws Exception {
		expectNoPublishedQuestionnaire(mvc.perform(get("/api/v1/questionnaires/PHQ9/current").queryParam("locale", "fr-FR")));
	}

	@Test
	void mb014Utcid01GuestGad7WithoutLocaleDefaultsToVietnamese() throws Exception {
		expectCurrentGad7(mvc.perform(get("/api/v1/questionnaires/GAD7/current")));
	}

	@Test
	void mb014Utcid02GuestGad7WithVietnameseLocaleIsReturned() throws Exception {
		expectCurrentGad7(mvc.perform(get("/api/v1/questionnaires/GAD7/current").queryParam("locale", "vi-VN")));
	}

	@Test
	void mb014Utcid03GuestGad7WithUnsupportedLocaleIsNotFound() throws Exception {
		expectNoPublishedQuestionnaire(mvc.perform(get("/api/v1/questionnaires/GAD7/current").queryParam("locale", "en-US")));
	}

	@Test
	void mb018Utcid02CurrentGad7ReturnsSevenItemsWithScoringMetadata() throws Exception {
		expectCurrentGad7(mvc.perform(get("/api/v1/questionnaires/GAD7/current").queryParam("locale", "vi-VN")))
				.andExpect(jsonPath("$.scoringVersion").value("gad7-standard-bands-v1"))
				.andExpect(jsonPath("$.scoreBands.length()").value(4))
				.andExpect(jsonPath("$.scoreBands[3].maximumScore").value(21));
	}

	@Test
	void mb018Utcid04CurrentPhq9WithUnsupportedLocaleIsNotFound() throws Exception {
		expectNoPublishedQuestionnaire(mvc.perform(get("/api/v1/questionnaires/PHQ9/current").queryParam("locale", "ja-JP")));
	}

	@Test
	void mb013Utcid04GuestPhq9WithSeventeenCharacterLocaleIsRejected() throws Exception {
		expectValidationFailed(mvc.perform(get("/api/v1/questionnaires/PHQ9/current")
				.queryParam("locale", LOCALE_17_CHARACTERS)));
	}

	@Test
	void mb014Utcid04GuestGad7WithSeventeenCharacterLocaleIsRejected() throws Exception {
		expectValidationFailed(mvc.perform(get("/api/v1/questionnaires/GAD7/current")
				.queryParam("locale", LOCALE_17_CHARACTERS)));
	}

	@Test
	void mb018Utcid05CurrentPhq9WithSeventeenCharacterLocaleIsRejected() throws Exception {
		expectValidationFailed(mvc.perform(get("/api/v1/questionnaires/PHQ9/current")
				.queryParam("locale", LOCALE_17_CHARACTERS)));
	}

	@Test
	void mb023Utcid01Phq9DefinitionIsReturnedByExactId() throws Exception {
		mvc.perform(get("/api/v1/questionnaires/definitions/{definitionId}", PHQ9_EN_US_DEFINITION_ID))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.definitionId").value(PHQ9_EN_US_DEFINITION_ID.toString()))
				.andExpect(jsonPath("$.instrument").value("PHQ9"))
				.andExpect(jsonPath("$.version").value("phq9-en-us-v1"))
				.andExpect(jsonPath("$.locale").value("en-US"))
				.andExpect(jsonPath("$.questions.length()").value(9))
				.andExpect(jsonPath("$.responseOptions.length()").value(4))
				.andExpect(jsonPath("$.scoreBands.length()").value(5));
	}

	@Test
	void mb023Utcid03Gad7DefinitionIsReturnedByExactId() throws Exception {
		mvc.perform(get("/api/v1/questionnaires/definitions/{definitionId}", GAD7_VI_VN_DEFINITION_ID))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.definitionId").value(GAD7_VI_VN_DEFINITION_ID.toString()))
				.andExpect(jsonPath("$.instrument").value("GAD7"))
				.andExpect(jsonPath("$.version").value("gad7-vi-vn-adult-v1"))
				.andExpect(jsonPath("$.locale").value("vi-VN"))
				.andExpect(jsonPath("$.questions.length()").value(7))
				.andExpect(jsonPath("$.responseOptions.length()").value(4))
				.andExpect(jsonPath("$.scoreBands.length()").value(4));
	}

	@Test
	void mb023Utcid05UnknownDefinitionIsNotFound() throws Exception {
		mvc.perform(get("/api/v1/questionnaires/definitions/{definitionId}", UUID.randomUUID()))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("QUESTIONNAIRE_NOT_FOUND"))
				.andExpect(jsonPath("$.detail").value("Questionnaire definition was not found"));
	}

	private void expectValidationFailed(ResultActions result) throws Exception {
		result.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.detail").value("Request validation failed"));
	}

	private ResultActions expectCurrentGad7(ResultActions result) throws Exception {
		return result.andExpect(status().isOk())
				.andExpect(jsonPath("$.definitionId").value(GAD7_VI_VN_DEFINITION_ID.toString()))
				.andExpect(jsonPath("$.instrument").value("GAD7"))
				.andExpect(jsonPath("$.version").value("gad7-vi-vn-adult-v1"))
				.andExpect(jsonPath("$.locale").value("vi-VN"))
				.andExpect(jsonPath("$.questions.length()").value(7))
				.andExpect(jsonPath("$.responseOptions.length()").value(4))
				.andExpect(jsonPath("$.answers").doesNotExist());
	}

	private void expectNoPublishedQuestionnaire(ResultActions result) throws Exception {
		result.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("QUESTIONNAIRE_NOT_FOUND"))
				.andExpect(jsonPath("$.detail").value("A published questionnaire is not available"));
	}
}
