package io.ecochain.weaver.platform.application;

import io.ecochain.weaver.platform.domain.model.RunQuery;
import io.ecochain.weaver.platform.domain.model.RunSummary;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Bounded opaque cursor, filter-bound but deliberately not an authorization token or snapshot. */
public final class RunQueryParser {
    private static final Set<String> KEYS = Set.of("runId","status","agentId","deploymentId","runtimeId",
            "createdAfter","createdBefore","limit","cursor");
    private static final Set<String> STATUSES = Set.of("queued","dispatching","running","succeeded","failed","cancelled");
    private RunQueryParser() {}

    public static RunQuery parse(Map<String, String> params) {
        if (!KEYS.containsAll(params.keySet())) throw invalid("Unknown Runs query parameter");
        String status = params.get("status");
        if (status != null && !STATUSES.contains(status)) throw invalid("Invalid status");
        int limit = 25;
        if (params.containsKey("limit")) {
            String raw = params.get("limit");
            if (raw == null || !raw.matches("[0-9]{1,3}")) throw invalid("Invalid limit");
            limit = Integer.parseInt(raw);
            if (limit < 1 || limit > 100) throw invalid("limit must be between 1 and 100");
        }
        Instant after = date(params.get("createdAfter"));
        Instant before = date(params.get("createdBefore"));
        if (after != null && before != null && !after.isBefore(before)) throw invalid("Invalid creation time range");
        RunQuery query = new RunQuery(id(params.get("runId")),status,id(params.get("agentId")),
                id(params.get("deploymentId")),id(params.get("runtimeId")),after,before,limit,null);
        String cursor = params.get("cursor");
        if (cursor == null) return query;
        try {
            if (cursor.isEmpty() || cursor.length() > 2048 || !cursor.matches("[A-Za-z0-9_-]+")) throw invalid("Invalid cursor");
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length != 4 || !parts[0].equals("1") || !parts[3].equals(binding(query))) throw invalid("Invalid cursor");
            RunQuery.Position position = new RunQuery.Position(date(parts[1]),id(parts[2]));
            if (position.createdAt() == null || position.id() == null) throw invalid("Invalid cursor");
            return new RunQuery(query.runId(),status,query.agentId(),query.deploymentId(),query.runtimeId(),
                    after,before,limit,position);
        } catch (IllegalArgumentException failure) {
            throw invalid("Invalid cursor or cursor filters changed");
        }
    }

    public static String nextCursor(RunQuery query, RunSummary last) {
        String value = "1|" + last.createdAt() + "|" + last.id() + "|" + binding(query);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    public static UUID id(String value) {
        if (value == null) return null;
        if (!value.matches("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}"))
            throw invalid("Invalid resource ID");
        return UUID.fromString(value);
    }

    private static Instant date(String value) {
        if (value == null) return null;
        try {
            if (value.length() > 40) throw invalid("Invalid creation timestamp");
            Instant parsed = Instant.parse(value);
            if (parsed.isBefore(Instant.parse("0001-01-01T00:00:00Z")) ||
                    parsed.isAfter(Instant.parse("9999-12-31T23:59:59.999999Z"))) throw invalid("Invalid creation timestamp");
            return parsed;
        } catch (DateTimeParseException failure) { throw invalid("Invalid creation timestamp"); }
    }

    private static String binding(RunQuery q) {
        String value = q.runId()+"|"+q.status()+"|"+q.agentId()+"|"+q.deploymentId()+"|"+q.runtimeId()
                +"|"+q.createdAfter()+"|"+q.createdBefore();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256 unavailable", failure); }
    }
    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
