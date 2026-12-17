package com.mentalbridge.care.assessment;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

interface AssessmentAnswerRepository extends JpaRepository<AssessmentAnswerEntity, AssessmentAnswerId> {

	List<AssessmentAnswerEntity> findBySubmissionId(UUID submissionId);
}
