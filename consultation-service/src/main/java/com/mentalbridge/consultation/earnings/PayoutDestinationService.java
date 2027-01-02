package com.mentalbridge.consultation.earnings;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.earnings.PayoutDestinationRepository.Stored;
import com.mentalbridge.consultation.shared.ApiException;
import com.mentalbridge.consultation.specialist.ConsultationAdminAuditEvent;
import com.mentalbridge.consultation.specialist.ConsultationAdminAuditOutbox;

@Service
public class PayoutDestinationService {

	private final PayoutDestinationRepository repository;
	private final PayoutProperties properties;
	private final PayoutDestinationCipher cipher;
	private final PayoutBankDirectory banks;
	private final ObjectMapper json;
	private final Clock clock;
	private final TransactionTemplate transaction;
	private final ConsultationAdminAuditOutbox audit;
	private final PayoutAccountLookup lookup;

	public PayoutDestinationService(PayoutDestinationRepository repository, PayoutProperties properties, PayoutDestinationCipher cipher,
			PayoutBankDirectory banks, ObjectMapper json, Clock clock, PlatformTransactionManager transactionManager,
			ConsultationAdminAuditOutbox audit, PayoutAccountLookup lookup) {
		this.repository = repository;
		this.properties = properties;
		this.cipher = cipher;
		this.banks = banks;
		this.json = json;
		this.clock = clock;
		this.transaction = new TransactionTemplate(transactionManager);
		this.audit = audit;
		this.lookup = lookup;
	}

	@Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
	public SpecialistEarningsResponse.Destination save(UUID specialistId, SavePayoutDestinationRequest request) {
		assertApproved(specialistId, false);
		assertReady();
		var reference = request.accountReference() == null ? "" : request.accountReference().trim();
		var holder = request.accountHolderName() == null ? "" : request.accountHolderName().trim();
		var bankCode = request.bankCode() == null ? "" : request.bankCode().trim();
		var type = request.destinationType();
		if (!reference.matches("[0-9]{6,32}") || holder.isBlank() || holder.length() > 100
				|| !Set.of("MOMO_WALLET", "BANK_ACCOUNT").contains(type == null ? "" : type)
				|| ("BANK_ACCOUNT".equals(type) && bankCode.isBlank())) throw invalid();
		String bankName = null;
		if ("PAYOS".equals(properties.getMode())) {
			if (!"BANK_ACCOUNT".equals(type) || !bankCode.matches("[0-9]{6}")) throw invalid();
			bankName = banks.banks().items().stream().filter(bank -> bank.bin().equals(bankCode))
					.findFirst().orElseThrow(PayoutDestinationService::invalid).name();
		}
		var details = new Details(reference, holder, bankCode, bankName);
		var encoded = encode(details);
		var encrypted = cipher.encrypt(encoded);
		var provider = properties.getMode();
		var fingerprint = cipher.fingerprint(provider + ":" + type + ":" + bankCode + ":" + reference + ":" + holder);
		var unchanged = repository.findCurrent(specialistId)
				.filter(row -> row.fingerprint().equals(fingerprint));
		if (unchanged.isPresent()) {
			try {
				return view(unchanged.orElseThrow());
			}
			catch (ApiException exception) {
				if (!"PAYOUT_CONFIGURATION_UNAVAILABLE".equals(exception.code())) throw exception;
			}
		}
		var bankVerified = "PAYOS".equals(provider);
		if (bankVerified) verifyWithBank(specialistId, bankCode, reference, holder);
		return transaction.execute(status -> {
			assertApproved(specialistId, true);
			assertReady();
			var existing = repository.findCurrentForUpdate(specialistId);
			if (existing.isPresent() && existing.orElseThrow().fingerprint().equals(fingerprint)) {
				try {
					return view(existing.orElseThrow());
				}
				catch (ApiException exception) {
					if (!"PAYOUT_CONFIGURATION_UNAVAILABLE".equals(exception.code())) throw exception;
				}
			}
			var now = database(clock.instant());
			repository.disableCurrent(specialistId, now);
			var id = UUID.randomUUID();
			repository.insert(id, specialistId, provider, type, encrypted, properties.getEncryptionKeyVersion(),
					fingerprint, "\u2022\u2022\u2022\u2022 " + reference.substring(reference.length() - 4), "VERIFIED", now,
					bankVerified);
			return destination(specialistId, id);
		});
	}

	/**
	 * Bank lookup outside any transaction. A PAYOS revision is saved only when the bank holds the entered holder and
	 * that holder is the specialist's own profile name; every other outcome is refused, so no revision waits for an
	 * admin holder check (owner decision 2026-12-04).
	 */
	private void verifyWithBank(UUID specialistId, String bankCode, String reference, String holder) {
		var result = lookup.lookup(bankCode, reference);
		if (result.outcome() == PayoutAccountLookup.Outcome.NOT_FOUND) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "PAYOUT_DESTINATION_ACCOUNT_NOT_FOUND",
					"Payout bank account was not found");
		}
		if (result.outcome() != PayoutAccountLookup.Outcome.FOUND) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYOUT_DESTINATION_LOOKUP_UNAVAILABLE",
					"Payout bank account could not be checked");
		}
		var bankHolder = PayoutAccountLookup.normalize(result.accountName());
		if (!bankHolder.equals(PayoutAccountLookup.normalize(holder))) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "PAYOUT_DESTINATION_HOLDER_MISMATCH",
					"Payout account holder does not match the bank");
		}
		var profileName = repository.displayName(specialistId).map(PayoutAccountLookup::normalize).orElse("");
		if (!(" " + profileName + " ").contains(" " + bankHolder + " ")) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "PAYOUT_DESTINATION_HOLDER_NOT_SPECIALIST",
					"Payout account holder is not the specialist");
		}
	}

	public SpecialistEarningsResponse.Destination current(UUID specialistId) {
		return repository.findCurrent(specialistId).map(this::view).orElse(null);
	}

	public SpecialistEarningsResponse.Destination currentForEarnings(UUID specialistId) {
		return repository.findCurrent(specialistId).map(row -> {
					try {
						return view(row);
					}
					catch (ApiException exception) {
						if (!"PAYOUT_CONFIGURATION_UNAVAILABLE".equals(exception.code())) throw exception;
						return new SpecialistEarningsResponse.Destination(row.id(), row.provider(), row.type(),
								row.hint(), row.status(), row.verifiedAt(), null, null, row.version(), row.updatedAt(), false);
					}
				}).orElse(null);
	}

	public SpecialistEarningsResponse.Destination destination(UUID specialistId, UUID id) {
		return repository.findOwned(specialistId, id).map(this::view)
				.orElseThrow(PayoutDestinationService::notFound);
	}

	@Transactional(readOnly = true)
	public AdminList list(String status, int limit, int offset) {
		if (!Set.of("ALL", "PENDING_CONFIRMATION", "VERIFIED", "DISABLED").contains(status)
				|| limit < 1 || limit > 200 || offset < 0) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "PAYOUT_DESTINATION_INVALID",
					"Payout destination filter is invalid");
		}
		var items = repository.listCurrent(status, limit, offset).stream().map(row -> new AdminItem(view(row), row.owner())).toList();
		return new AdminList(clock.instant(), items.size(), items);
	}

	@Transactional
	public AdminDetail detail(UUID adminId, UUID id) {
		var destination = find(id);
		var details = details(destination);
		audit(adminId, destination, "consultation.payout-destination.inspected", "PAYOUT_DESTINATION_INSPECTED",
				"MANUAL_ACCOUNT_HOLDER_CHECK", "payout-destination-inspect:" + UUID.randomUUID());
		return new AdminDetail(view(destination), destination.owner(), details.accountReference(),
				details.accountHolderName(), destination.confirmedBy());
	}

	@Transactional
	public SpecialistEarningsResponse.Destination confirm(UUID adminId, UUID id, String key,
			ConfirmPayoutDestinationRequest request) {
		if (key == null || key.length() < 16 || key.length() > 128 || key.isBlank()
				|| request.expectedVersion() == null || request.expectedVersion() < 0
				|| !"ACCOUNT_HOLDER_CHECKED".equals(request.reasonCode())) throw invalid();
		repository.advisoryLock("payout-destination-confirm:" + adminId + ":" + key);
		var replay = repository.findConfirmation(adminId, key);
		if (replay.isPresent()) {
			var stored = replay.orElseThrow();
			if (!id.equals(stored.get("destination_id"))
					|| ((Number) stored.get("expected_version")).longValue() != request.expectedVersion()
					|| !request.reasonCode().equals(stored.get("reason_code"))) {
				throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
						"Idempotency key was used for a different command");
			}
			return view(find(id));
		}
		var initial = find(id);
		repository.lockProfile(initial.owner());
		var destination = repository.lockById(id);
		if (!destination.current() || !"PENDING_CONFIRMATION".equals(destination.status())
				|| destination.version() != request.expectedVersion() || !"PAYOS".equals(destination.provider())) {
			throw new ApiException(HttpStatus.CONFLICT, "PAYOUT_DESTINATION_VERSION_CONFLICT",
					"Payout destination changed or is no longer pending confirmation");
		}
		details(destination);
		var now = database(clock.instant());
		repository.markVerified(id, adminId, now);
		repository.insertConfirmation(adminId, key, id, request.expectedVersion(), request.reasonCode(),
				destination.version() + 1, now);
		audit(adminId, destination, "consultation.payout-destination.confirmed", "PAYOUT_DESTINATION_CONFIRMED",
				request.reasonCode(), "payout-destination-confirm:" + adminId + ":" + key);
		return view(find(id));
	}

	private void audit(UUID adminId, Stored destination, String eventType, String action, String reason, String key) {
		audit.record(key, new ConsultationAdminAuditEvent(UUID.randomUUID(), eventType, clock.instant(),
				"consultation-service", "1.0", "CONSULTATION", "SPECIALIST_REVIEW", adminId, "ADMIN", action,
				"SUCCEEDED", reason, destination.id(), destination.owner(), "account:" + destination.owner()));
	}

	private Stored find(UUID id) {
		return repository.findById(id).orElseThrow(PayoutDestinationService::notFound);
	}

	private SpecialistEarningsResponse.Destination view(Stored row) {
		var details = details(row);
		return new SpecialistEarningsResponse.Destination(row.id(), row.provider(), row.type(), row.hint(), row.status(),
				row.verifiedAt(), details.bankCode().isBlank() ? null : details.bankCode(), details.bankName(),
				row.version(), row.updatedAt(), row.current() && "VERIFIED".equals(row.status())
						&& row.provider().equals(properties.getMode()) && properties.ready());
	}

	private Details details(Stored row) {
		try {
			if (!properties.getEncryptionKeyVersion().equals(row.keyVersion())) throw configurationUnavailable();
			return json.readValue(cipher.decrypt(row.ciphertext()), Details.class);
		}
		catch (Exception exception) {
			throw configurationUnavailable();
		}
	}

	private String encode(Details details) {
		try {
			return json.writeValueAsString(details);
		}
		catch (Exception exception) {
			throw configurationUnavailable();
		}
	}

	private void assertApproved(UUID id, boolean lock) {
		var approved = repository.approvalStatus(id, lock);
		if (approved.isEmpty() || !"APPROVED".equals(approved.orElseThrow())) {
			throw new ApiException(HttpStatus.FORBIDDEN, "SPECIALIST_EARNINGS_ACCESS_DENIED",
					"Specialist earnings are unavailable");
		}
	}

	private void assertReady() {
		if (!properties.ready()) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
					"DISABLED".equals(properties.getMode()) ? "REAL_PAYOUT_DISABLED" : "PAYOUT_PROVIDER_UNAVAILABLE",
					"Payout destination setup is unavailable");
		}
	}

	private OffsetDateTime database(Instant value) {
		return OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
	}

	private static ApiException invalid() {
		return new ApiException(HttpStatus.BAD_REQUEST, "PAYOUT_DESTINATION_INVALID", "Payout destination is invalid");
	}

	private static ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "PAYOUT_DESTINATION_NOT_FOUND", "Payout destination was not found");
	}

	private static ApiException configurationUnavailable() {
		return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYOUT_CONFIGURATION_UNAVAILABLE",
				"Payout destination configuration is unavailable");
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	private record Details(String accountReference, String accountHolderName, String bankCode, String bankName) {
		private Details {
			bankCode = bankCode == null ? "" : bankCode;
		}
	}

	public record AdminList(Instant generatedAt, int count, List<AdminItem> items) {}
	public record AdminItem(SpecialistEarningsResponse.Destination destination, UUID specialistAccountId) {}
	public record AdminDetail(SpecialistEarningsResponse.Destination destination, UUID specialistAccountId,
			String accountReference, String accountHolderName, UUID confirmedBy) {}
}
