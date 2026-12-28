package com.mentalbridge.consultation.video;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class VideoEvidenceRetention {

	private static final Logger LOGGER = LoggerFactory.getLogger(VideoEvidenceRetention.class);

	private final VideoEvidenceService evidence;

	VideoEvidenceRetention(VideoEvidenceService evidence) { this.evidence = evidence; }

	@Scheduled(fixedDelay = 3600000)
	void cleanup() {
		for (var id : evidence.expiredRooms()) {
			try {
				evidence.purge(id);
			}
			catch (RuntimeException exception) {
				LOGGER.error("Video evidence purge failed for appointmentId={} error={}", id,
						VideoSessionService.error(exception));
			}
		}
	}
}
