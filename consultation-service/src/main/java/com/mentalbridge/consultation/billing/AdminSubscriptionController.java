package com.mentalbridge.consultation.billing;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AdminSubscriptionController {

	private final AdminBillingQueries queries;

	public AdminSubscriptionController(AdminBillingQueries queries) {
		this.queries = queries;
	}

	@GetMapping("/api/v1/admin/subscriptions/{subscriptionId}")
	public AdminSubscriptionDetailResponse subscriptionDetail(@PathVariable UUID subscriptionId) {
		return queries.subscriptionDetail(subscriptionId);
	}
}
