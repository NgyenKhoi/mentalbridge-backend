package com.mentalbridge.consultation.billing;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AdminPaymentController {

	private final AdminBillingQueries queries;

	public AdminPaymentController(AdminBillingQueries queries) {
		this.queries = queries;
	}

	@GetMapping("/api/v1/admin/payments")
	public AdminPaymentResponse payments(
			@RequestParam(required = false) String status,
			@RequestParam(required = false) String from,
			@RequestParam(required = false) String to,
			@RequestParam(required = false) String toExclusive,
			@RequestParam(required = false) UUID subscriptionId,
			@RequestParam(required = false) UUID paymentId,
			@RequestParam(required = false) String orderId,
			@RequestParam(required = false) String idempotencyKey,
			@RequestParam(required = false) String momoRef,
			@RequestParam(required = false, defaultValue = "0") Integer offset,
			@RequestParam(required = false, defaultValue = "200") Integer limit) {

		return queries.payments(status, from, to, toExclusive, subscriptionId, paymentId, orderId, idempotencyKey,
				momoRef, offset, limit);
	}
}
