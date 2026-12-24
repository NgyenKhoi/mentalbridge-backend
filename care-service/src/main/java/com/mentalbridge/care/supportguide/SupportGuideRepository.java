package com.mentalbridge.care.supportguide;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SupportGuideRepository extends JpaRepository<SupportGuideEntity, UUID> {

	long countByGeneratedAtGreaterThanEqualAndGeneratedAtLessThan(Instant from, Instant to);

	Optional<SupportGuideEntity> findByIdAndUserId(UUID id, UUID userId);

	Optional<SupportGuideEntity> findByUserIdAndSupportEvaluationIdAndGuidePolicyVersion(
			UUID userId, UUID supportEvaluationId, String guidePolicyVersion);

	List<SupportGuideEntity> findByUserIdOrderByGeneratedAtDescIdDesc(UUID userId, Pageable pageable);

	@Query(value = """
			select * from support_guide
			where user_id = :userId
			  and (generated_at, id) < (:beforeTime, :beforeId)
			order by generated_at desc, id desc
			""", nativeQuery = true)
	List<SupportGuideEntity> historyBefore(@Param("userId") UUID userId,
			@Param("beforeTime") Instant beforeTime, @Param("beforeId") UUID beforeId, Pageable pageable);

	@Query(value = """
			select support_guide_id as "guideId", request_hash as "requestHash"
			from support_guide_request where user_id = :userId and idempotency_key = :key
			""", nativeQuery = true)
	Optional<RequestRow> findRequest(@Param("userId") UUID userId, @Param("key") String key);

	@Modifying
	@Query(value = """
			insert into support_guide_request (user_id,idempotency_key,request_hash,support_guide_id,created_at)
			values (:userId,:key,:hash,:guideId,:createdAt)
			""", nativeQuery = true)
	int insertRequest(@Param("userId") UUID userId, @Param("key") String key,
			@Param("hash") String hash, @Param("guideId") UUID guideId, @Param("createdAt") Instant createdAt);

	@Query(value = """
			select q.item_number as "itemNumber", a.answer_value as "answerValue"
			from assessment_submission s
			join assessment_answer a on a.submission_id = s.id and a.definition_id = s.definition_id
			join questionnaire_question q on q.id = a.question_id and q.definition_id = a.definition_id
			where s.user_id = :userId and s.id = :assessmentId and s.voided_at is null
			order by q.item_number
			""", nativeQuery = true)
	List<AnswerRow> findAnswers(@Param("userId") UUID userId, @Param("assessmentId") UUID assessmentId);

	// Latest episode completed before the one that produced this evaluation (before now when none did).
	@Query(value = """
			select previous.support_evaluation_id as "supportEvaluationId", previous.completed_at as "completedAt",
			       previous.phq9_assessment_id as "phq9AssessmentId", previous.gad7_assessment_id as "gad7AssessmentId"
			from screening_episode previous
			where previous.user_id = :userId and previous.status = 'COMPLETED'
			  and previous.support_evaluation_id <> :evaluationId
			  and previous.completed_at < coalesce((
			      select max(current_episode.completed_at) from screening_episode current_episode
			      where current_episode.user_id = :userId
			        and current_episode.support_evaluation_id = :evaluationId), :now)
			order by previous.completed_at desc, previous.id desc
			limit 1
			""", nativeQuery = true)
	Optional<PreviousEpisodeRow> findPreviousEpisode(@Param("userId") UUID userId,
			@Param("evaluationId") UUID evaluationId, @Param("now") Instant now);

	@Query(value = """
			select current_experience from reassessment_self_report
			where user_id = :userId and deleted_at is null and authored_at > :after
			order by authored_at desc, id desc
			limit 1
			""", nativeQuery = true)
	Optional<String> findLatestExperience(@Param("userId") UUID userId, @Param("after") Instant after);

	interface AnswerRow {
		int getItemNumber();
		int getAnswerValue();
	}

	interface PreviousEpisodeRow {
		UUID getSupportEvaluationId();
		Instant getCompletedAt();
		UUID getPhq9AssessmentId();
		UUID getGad7AssessmentId();
	}

	interface RequestRow {
		UUID getGuideId();
		String getRequestHash();
	}
}
