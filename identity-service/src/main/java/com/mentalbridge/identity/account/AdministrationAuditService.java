package com.mentalbridge.identity.account;

import jakarta.persistence.criteria.Predicate;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdministrationAuditService {

    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 100;
    static final int MAX_EXPORT_ROWS = 5_000;
    static final int MAX_EXPORT_BYTES = 5 * 1_024 * 1_024;
    static final Duration DEFAULT_WINDOW = Duration.ofDays(30);
    static final Duration MAX_WINDOW = Duration.ofDays(90);
    static final Duration RETENTION = Duration.ofDays(365);

    private final SecurityAuditEventRepository auditEvents;
    private final AccountRepository accounts;
    private final Clock clock;

    public AdministrationAuditService(SecurityAuditEventRepository auditEvents, AccountRepository accounts, Clock clock) {
        this.auditEvents = auditEvents;
        this.accounts = accounts;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public AuditEventPage browse(AuditQuery query, String cursor, Integer requestedLimit) {
        EffectiveQuery effective = effective(query);
        int limit = requestedLimit == null ? DEFAULT_LIMIT : requestedLimit;
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new InvalidAdminAccountQueryException("Limit must be between 1 and 100");
        }
        Cursor after = cursor == null ? null : decodeCursor(cursor);
        var pageable = PageRequest.of(0, limit + 1,
                Sort.by("occurredAt").descending().and(Sort.by("id").descending()));
        var found = auditEvents.findAll(specification(effective, after), pageable).getContent();
        boolean hasNext = found.size() > limit;
        var visible = found.subList(0, Math.min(limit, found.size()));
        Set<UUID> deletedIds = deletedAccountIds(visible);
        var pageItems = visible.stream().map(event -> response(event, deletedIds)).toList();
        String nextCursor = hasNext ? encodeCursor(found.get(limit - 1)) : null;
        return new AuditEventPage(pageItems, nextCursor, effective.from(), effective.to(), effective.retentionCutoff());
    }

    @Transactional(readOnly = true)
    public AuditExport export(AuditQuery query) {
        EffectiveQuery effective = effective(query);
        var pageable = PageRequest.of(0, MAX_EXPORT_ROWS + 1,
                Sort.by("occurredAt").descending().and(Sort.by("id").descending()));
        var found = auditEvents.findAll(specification(effective, null), pageable).getContent();
        if (found.size() > MAX_EXPORT_ROWS) {
            throw new InvalidAdminAccountQueryException("Export exceeds the 5000 row limit");
        }

        StringBuilder csv = new StringBuilder("eventId,occurredAt,actorType,actorIdentifier,action,result,reasonCode,correlationId,sourceService,domain,targetIdentifier\r\n");
        Set<UUID> deletedIds = deletedAccountIds(found);
        found.stream().map(event -> response(event, deletedIds)).forEach(event -> csv.append(csvRow(event)));
        byte[] bytes = csv.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_EXPORT_BYTES) {
            throw new InvalidAdminAccountQueryException("Export exceeds the 5 MiB limit");
        }
        return new AuditExport(bytes, found.size(), effective.from(), effective.to());
    }

    private EffectiveQuery effective(AuditQuery query) {
        Instant now = clock.instant();
        Instant retentionCutoff = now.minus(RETENTION);
        Instant to = query.to() == null ? now : query.to();
        Instant from = query.from() == null ? to.minus(DEFAULT_WINDOW) : query.from();
        if (to.isAfter(now)) {
            throw new InvalidAdminAccountQueryException("Audit end must not be in the future");
        }
        if (from.isBefore(retentionCutoff)) {
            throw new InvalidAdminAccountQueryException("Audit start precedes the retention boundary");
        }
        if (from.isAfter(to)) {
            throw new InvalidAdminAccountQueryException("Audit start must not be after end");
        }
        if (Duration.between(from, to).compareTo(MAX_WINDOW) > 0) {
            throw new InvalidAdminAccountQueryException("Audit query window must not exceed 90 days");
        }
        if (query.action() != null && (query.action().isBlank() || !query.action().matches("^[A-Z0-9_]+$"))) {
            throw new InvalidAdminAccountQueryException("Audit action is invalid");
        }
        Target target = parseTarget(query.targetIdentifier());
        return new EffectiveQuery(from, to, retentionCutoff, query.sourceService(), query.domain(), query.actorType(),
                query.action(), query.result(), target);
    }

    private static final Set<String> SAFE_REASON_CODES = Set.of(
            // Identity account administration
            "SAFETY_CONCERN",
            "POLICY_VIOLATION",
            "ACCOUNT_REVIEW_REQUIRED",
            "REVIEW_COMPLETED",
            "DEDICATED_ADMIN_PROTECTED",
            // Consultation specialist review
            "PROFILE_INFORMATION_INCOMPLETE",
            "PROFILE_CONTENT_NOT_APPROVED",
            "OUTSIDE_SUPPORTED_SCOPE",
            "QUALITY_REVIEW_REQUIRED",
            "MANUAL_ACCOUNT_HOLDER_CHECK",
            "ACCOUNT_HOLDER_CHECKED",
            "DEFINITE_FAILURE",
            "DESTINATION_UNUSABLE",
            // Community moderation
            "HARASSMENT",
            "PRIVACY_OR_DOXXING",
            "MEDICAL_MISINFORMATION",
            "SELF_HARM_OR_CRISIS_CONCERN",
            "SPAM",
            "SEXUAL_OR_VIOLENT_CONTENT",
            "OTHER",
            // Content resource management
            "RESOURCE_NOT_FOUND",
            "RESOURCE_ARCHIVED",
            "RESOURCE_NOT_PUBLISHED",
            "ELIGIBLE_MATCH",
            "PRIMARY_REQUIRED",
            "CONTENT_VERSION_STALE",
            "DOMAIN_OR_PATHWAY_NOT_ELIGIBLE",
            // Data retention governance
            "CAPABILITY_UNAVAILABLE",
            "LOCK_ACQUISITION_FAILED",
            "CONCURRENT_SWEEP_RUNNING",
            "RETRY_EXHAUSTED",
            "PURGE_COMPLETED",
            "SWEEP_EXECUTION_FAILED",
            "ALREADY_COMPLETED",
            "HOLD_ACTIVE",
            "EXECUTION_SCHEDULE_NOT_REACHED",
            "MISSING_OWNER_FACTS",
            "MISSING_IDENTITY_FACT",
            "EXTERNAL_OWNER_RETRY_UNSUPPORTED",
            "DELETION_COMPLETED",
            "DELETION_ATTEMPTED_IN_PROGRESS",
            "ACCOUNT_NOT_FOUND",
            "LEGAL_HOLD_STATUTORY_INQUIRY",
            "LEGAL_HOLD_PENDING_DISPUTE",
            "LEGAL_HOLD_ACTIVE_SAFETY_REVIEW",
            "LEGAL_HOLD_SCHEDULED_APPOINTMENT_ACTIVE",
            "LEGAL_HOLD_USER_CONTESTED",
            "LEGAL_HOLD_AUDIT_COMPLIANCE_HOLD",
            "LEGAL_HOLD_UNRECOGNIZED_REASON",
            "OPERATIONAL_HOLD_STATUTORY_INQUIRY",
            "OPERATIONAL_HOLD_PENDING_DISPUTE",
            "OPERATIONAL_HOLD_ACTIVE_SAFETY_REVIEW",
            "OPERATIONAL_HOLD_SCHEDULED_APPOINTMENT_ACTIVE",
            "OPERATIONAL_HOLD_USER_CONTESTED",
            "OPERATIONAL_HOLD_AUDIT_COMPLIANCE_HOLD",
            "OPERATIONAL_HOLD_UNRECOGNIZED_REASON",
            "DISPUTE_HOLD_STATUTORY_INQUIRY",
            "DISPUTE_HOLD_PENDING_DISPUTE",
            "DISPUTE_HOLD_ACTIVE_SAFETY_REVIEW",
            "DISPUTE_HOLD_SCHEDULED_APPOINTMENT_ACTIVE",
            "DISPUTE_HOLD_USER_CONTESTED",
            "DISPUTE_HOLD_AUDIT_COMPLIANCE_HOLD",
            "DISPUTE_HOLD_UNRECOGNIZED_REASON"
    );

    private Specification<SecurityAuditEventEntity> specification(EffectiveQuery query, Cursor after) {
        return (root, ignored, builder) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(builder.greaterThanOrEqualTo(root.get("occurredAt"), query.from()));
            predicates.add(builder.lessThanOrEqualTo(root.get("occurredAt"), query.to()));
            if (query.sourceService() != null) {
                predicates.add(builder.equal(root.get("sourceService"), query.sourceService().name()));
            }
            if (query.domain() != null) {
                predicates.add(builder.equal(root.get("domain"), query.domain().name()));
            }
            if (query.actorType() == AuditActorType.ADMIN) predicates.add(builder.equal(root.get("actorType"), "ADMIN"));
            if (query.actorType() == AuditActorType.SYSTEM) predicates.add(builder.equal(root.get("actorType"), "SYSTEM"));
            if (query.action() != null) predicates.add(builder.equal(root.get("action"), query.action()));
            if (query.result() != null) predicates.add(builder.equal(root.get("outcome"), query.result().name()));
            if (query.target() != null && query.target().accountId() != null) {
                predicates.add(builder.equal(root.get("accountId"), query.target().accountId()));
            }
            if (query.target() != null && query.target().hash() != null) {
                predicates.add(builder.equal(root.get("subjectReferenceHash"), query.target().hash()));
            }
            if (after != null) {
                predicates.add(builder.or(
                        builder.lessThan(root.<Instant>get("occurredAt"), after.occurredAt()),
                        builder.and(builder.equal(root.<Instant>get("occurredAt"), after.occurredAt()),
                                builder.lessThan(root.<UUID>get("id"), after.eventId()))));
            }
            return builder.and(predicates.toArray(Predicate[]::new));
        };
    }

    private Target parseTarget(String identifier) {
        if (identifier == null) return null;
        try {
            if (identifier.startsWith("account:")) {
                return new Target(UUID.fromString(identifier.substring("account:".length())), null);
            }
        }
        catch (IllegalArgumentException exception) {
            throw new InvalidAdminAccountQueryException("Audit target identifier is invalid");
        }
        if (identifier.matches("^tombstone:[0-9a-f]{64}$")) {
            return new Target(null, identifier.substring("tombstone:".length()));
        }
        throw new InvalidAdminAccountQueryException("Audit target identifier is invalid");
    }

    private Set<UUID> deletedAccountIds(List<SecurityAuditEventEntity> events) {
        Set<UUID> ids = new HashSet<>();
        for (SecurityAuditEventEntity event : events) {
            if (event.getActorId() != null) ids.add(event.getActorId());
            if (event.getAccountId() != null) ids.add(event.getAccountId());
        }
        if (ids.isEmpty()) return Set.of();
        return Set.copyOf(accounts.findIdsByIdInAndStatus(ids, AccountStatus.DELETED));
    }

    private AuditEvent response(SecurityAuditEventEntity event, Set<UUID> deletedIds) {
        AuditActorType actorType = "ADMIN".equalsIgnoreCase(event.getActorType())
                ? AuditActorType.ADMIN
                : AuditActorType.SYSTEM;
        String actorIdentifier;
        if (actorType == AuditActorType.ADMIN) {
            if (event.getActorId() != null) {
                actorIdentifier = deletedIds.contains(event.getActorId())
                        ? "tombstone:" + (event.getActorReferenceHash() != null
                                ? event.getActorReferenceHash()
                                : AdministrationAuditIngestionService.sha256Hex(event.getActorId().toString()))
                        : "account:" + event.getActorId();
            } else if (event.getActorReferenceHash() != null) {
                actorIdentifier = "tombstone:" + event.getActorReferenceHash();
            } else {
                actorIdentifier = "system";
            }
        } else {
            actorIdentifier = "system";
        }

        String targetIdentifier = null;
        if (event.getAccountId() != null) {
            targetIdentifier = deletedIds.contains(event.getAccountId())
                    ? "tombstone:" + (event.getSubjectReferenceHash() != null
                            ? event.getSubjectReferenceHash()
                            : AdministrationAuditIngestionService.sha256Hex(event.getAccountId().toString()))
                    : "account:" + event.getAccountId();
        } else if (event.getSubjectReferenceHash() != null) {
            targetIdentifier = "tombstone:" + event.getSubjectReferenceHash();
        }

        AuditSourceService source = safeSourceService(event.getSourceService());
        if (source == null) source = AuditSourceService.IDENTITY;
        AuditDomain domain = safeDomain(event.getDomain());
        if (domain == null) domain = AuditDomain.ACCOUNT_ADMINISTRATION;
        return new AuditEvent(event.getId(), event.getOccurredAt(), actorType, actorIdentifier,
                safeCode(event.getAction(), "UNKNOWN_EVENT"), AuditResult.valueOf(event.getOutcome()),
                safeReasonCode(event.getReasonCode()), event.getCorrelationId(),
                source, domain, targetIdentifier);
    }

    public static String safeReasonCode(String value) {
        if (value == null) {
            return null;
        }
        return SAFE_REASON_CODES.contains(value) ? value : null;
    }

    public static AuditSourceService safeSourceService(String value) {
        if (value == null) return null;
        try {
            return AuditSourceService.valueOf(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static AuditDomain safeDomain(String value) {
        if (value == null) return null;
        try {
            return AuditDomain.valueOf(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String safeCode(String value, String fallback) {
        return value != null && value.length() <= 96 && value.matches("^[A-Z0-9_]+$") ? value : fallback;
    }

    private String csvRow(AuditEvent event) {
        return List.of(event.eventId().toString(), event.occurredAt().toString(), event.actorType().name(),
                event.actorIdentifier(), event.action(), event.result().name(), nullToEmpty(event.reasonCode()),
                event.correlationId().toString(), event.sourceService().name(), event.domain().name(),
                nullToEmpty(event.targetIdentifier())).stream().map(this::csvCell).reduce((left, right) -> left + "," + right)
                .orElse("") + "\r\n";
    }

    private String csvCell(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private String encodeCursor(SecurityAuditEventEntity event) {
        String raw = event.getOccurredAt() + "|" + event.getId();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private Cursor decodeCursor(String encoded) {
        if (encoded.isBlank() || encoded.length() > 512) {
            throw new InvalidAdminAccountQueryException("Audit cursor is invalid");
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            String[] parts = raw.split("\\|", -1);
            if (parts.length != 2) throw new IllegalArgumentException();
            return new Cursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        }
        catch (IllegalArgumentException | DateTimeParseException exception) {
            throw new InvalidAdminAccountQueryException("Audit cursor is invalid");
        }
    }

    public enum AuditSourceService { IDENTITY, CARE, CONSULTATION, JOURNAL_AI, CONTENT, COMMUNITY }
    public enum AuditDomain { ACCOUNT_ADMINISTRATION, SPECIALIST_REVIEW, RESOURCE_MANAGEMENT, COMMUNITY_MODERATION,
        DATA_RETENTION }
    public enum AuditActorType { ADMIN, SYSTEM }
    public enum AuditResult { SUCCEEDED, DENIED, FAILED }

    public record AuditQuery(Instant from, Instant to, AuditSourceService sourceService, AuditDomain domain,
            AuditActorType actorType, String action, AuditResult result, String targetIdentifier) {}

    public record AuditEvent(UUID eventId, Instant occurredAt, AuditActorType actorType, String actorIdentifier,
            String action, AuditResult result, String reasonCode, UUID correlationId,
            AuditSourceService sourceService, AuditDomain domain, String targetIdentifier) {}

    public record AuditEventPage(List<AuditEvent> items, String nextCursor, Instant effectiveFrom, Instant effectiveTo,
            Instant retentionCutoff) {
        public AuditEventPage { items = List.copyOf(items); }
    }

    public record AuditExport(byte[] bytes, int rowCount, Instant effectiveFrom, Instant effectiveTo) {}
    private record EffectiveQuery(Instant from, Instant to, Instant retentionCutoff,
            AuditSourceService sourceService, AuditDomain domain, AuditActorType actorType, String action,
            AuditResult result, Target target) {}
    private record Target(UUID accountId, String hash) {}
    private record Cursor(Instant occurredAt, UUID eventId) {}
}
