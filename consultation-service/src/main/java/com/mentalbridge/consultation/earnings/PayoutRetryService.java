package com.mentalbridge.consultation.earnings;

import java.util.UUID;

import org.springframework.stereotype.Service;

@Service
public class PayoutRetryService {

	private final PayoutTransactions transactions;
	private final PayoutProvider provider;

	public PayoutRetryService(PayoutTransactions transactions, PayoutProvider provider) {
		this.transactions = transactions;
		this.provider = provider;
	}

	// The provider call runs between the two committed transactions, never inside one.
	public void retry(UUID adminId, UUID payoutId, UUID expectedAttemptId, String key, UUID correlationId) {
		var prepared=transactions.retry(adminId,payoutId,expectedAttemptId,key,correlationId);
		if (prepared.submit()) transactions.reconcile(prepared.payoutId(),prepared.attemptId(),provider.submit(prepared.provider(),prepared.command()));
	}
}
