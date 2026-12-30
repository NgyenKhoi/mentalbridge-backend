package com.mentalbridge.consultation.reconciliation;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mentalbridge.consultation.shared.ApiException;

@RestController
public class AdminCommercialReconciliationController {

	private final CommercialReconciliationQueries discrepancies;
	private final CommercialProvenanceService provenance;

	public AdminCommercialReconciliationController(CommercialReconciliationQueries discrepancies,
			CommercialProvenanceService provenance) {
		this.discrepancies = discrepancies;
		this.provenance = provenance;
	}

	@GetMapping("/api/v1/admin/commercial/discrepancies")
	public AdminCommercialDiscrepancyResponse discrepancies() {
		return discrepancies.discrepancies();
	}

	@GetMapping("/api/v1/admin/commercial/provenance")
	public AdminCommercialProvenanceResponse provenance(
			@RequestParam(required = false) UUID paymentId,
			@RequestParam(required = false) UUID subscriptionId,
			@RequestParam(required = false) UUID creditId,
			@RequestParam(required = false) UUID appointmentId,
			@RequestParam(required = false) UUID earningId,
			@RequestParam(required = false) UUID payoutId) {

		long provided = (paymentId != null ? 1L : 0)
				+ (subscriptionId != null ? 1 : 0)
				+ (creditId != null ? 1 : 0)
				+ (appointmentId != null ? 1 : 0)
				+ (earningId != null ? 1 : 0)
				+ (payoutId != null ? 1 : 0);
		if (provided == 0) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_PROVENANCE_IDENTIFIER",
					"Exactly one identifier must be provided (paymentId, subscriptionId, creditId, appointmentId, earningId, or payoutId)");
		}
		if (provided > 1) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "AMBIGUOUS_PROVENANCE_IDENTIFIER",
					"Exactly one identifier must be provided; multiple identifiers are not permitted");
		}

		return provenance.provenance(paymentId, subscriptionId, creditId, appointmentId, earningId, payoutId);
	}
}
