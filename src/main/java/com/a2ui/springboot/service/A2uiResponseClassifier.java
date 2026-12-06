package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.QuerySpec;
import com.a2ui.springboot.dto.WriteSpec;
import com.a2ui.springboot.entity.SqlConstraints;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Classifies LLM responses strictly by top-level structure into UI, DATA_REQUEST, or INVALID.
 */
final class A2uiResponseClassifier {

    enum Kind {
        UI,
        DATA_REQUEST,
        INVALID
    }

    record Classification(Kind kind, List<QuerySpec> queries, List<WriteSpec> writes, String errorHint) {
        Classification(Kind kind, List<QuerySpec> queries, String errorHint) {
            this(kind, queries, List.of(), errorHint);
        }
    }

    private static final Pattern QUERY_ID_RE = Pattern.compile("^q[1-9]$");
    private static final Pattern WRITE_ID_RE = Pattern.compile("^w[1-9]$");

    Classification classify(JsonNode raw) {
        if (raw == null || !raw.isObject()) {
            return new Classification(Kind.INVALID, List.of(), "FIX: [NOT_OBJECT -> return single minified JSON object]");
        }
        boolean hasUi = raw.has("r") || raw.has("root");
        boolean hasData = raw.has("queries") || raw.has("sql") || raw.has("writes");
        if (hasUi && hasData) {
            return new Classification(
                    Kind.INVALID,
                    List.of(),
                    "FIX: [MIXED_RESPONSE -> return EITHER queries/writes/sql OR UI JSON, never both]"
            );
        }
        if (hasUi) {
            return new Classification(Kind.UI, List.of(), null);
        }
        if (!hasData) {
            return new Classification(
                    Kind.INVALID,
                    List.of(),
                    "FIX: [MISSING_ENVELOPE -> return {\"v\":1,\"r\":...} or {\"queries\":[{\"id\":\"q1\",\"sql\":\"SELECT ...\"}]}]"
            );
        }

        List<QuerySpec> queries = List.of();
        if (raw.has("queries")) {
            Classification parsed = parseQueriesArray(raw.get("queries"));
            if (parsed.kind() != Kind.DATA_REQUEST) {
                return parsed;
            }
            queries = parsed.queries();
        } else if (raw.has("sql")) {
            JsonNode sqlNode = raw.get("sql");
            if (sqlNode == null || !sqlNode.isString() || sqlNode.asString().isBlank()) {
                return new Classification(Kind.INVALID, List.of(), "FIX: [EMPTY_SQL -> provide non-blank SELECT sql]");
            }
            queries = List.of(new QuerySpec("q1", sqlNode.asString()));
        }

        List<WriteSpec> writes = List.of();
        if (raw.has("writes")) {
            Classification parsedWrites = parseWritesArray(raw.get("writes"));
            if (parsedWrites.kind() != Kind.DATA_REQUEST) {
                return parsedWrites;
            }
            writes = parsedWrites.writes();
        }

        if (queries.isEmpty() && writes.isEmpty()) {
            return new Classification(Kind.INVALID, List.of(), "FIX: [EMPTY_DATA_REQUEST -> provide queries and/or writes]");
        }
        return new Classification(Kind.DATA_REQUEST, queries, writes, null);
    }

    private Classification parseQueriesArray(JsonNode queriesNode) {
        if (queriesNode == null || !queriesNode.isArray() || queriesNode.isEmpty()) {
            return new Classification(Kind.INVALID, List.of(), "FIX: [EMPTY_QUERIES -> provide 1..3 queries]");
        }
        if (queriesNode.size() > GenerationBudget.MAX_QUERIES) {
            return new Classification(
                    Kind.INVALID,
                    List.of(),
                    "FIX: [TOO_MANY_QUERIES " + queriesNode.size() + ">" + GenerationBudget.MAX_QUERIES + "]"
            );
        }
        Set<String> seenIds = new HashSet<>();
        List<QuerySpec> specs = new ArrayList<>(queriesNode.size());
        for (JsonNode item : queriesNode) {
            if (!item.isObject()) {
                return new Classification(Kind.INVALID, List.of(), "FIX: [INVALID_QUERY_ITEM -> expected {id,sql}]");
            }
            String id = item.path("id").asString("");
            if (!QUERY_ID_RE.matcher(id).matches()) {
                return new Classification(
                        Kind.INVALID,
                        List.of(),
                        "FIX: [INVALID_QUERY_ID '" + id + "' -> must match ^q[1-9]$]"
                );
            }
            if (!seenIds.add(id)) {
                return new Classification(Kind.INVALID, List.of(), "FIX: [DUPLICATE_QUERY_ID '" + id + "']");
            }
            JsonNode sqlNode = item.get("sql");
            if (sqlNode == null || !sqlNode.isString() || sqlNode.asString().isBlank()) {
                return new Classification(Kind.INVALID, List.of(), "FIX: [EMPTY_SQL for " + id + "]");
            }
            String sql = sqlNode.asString();
            if (sql.length() > SqlConstraints.MAX_SQL_LENGTH) {
                return new Classification(
                        Kind.INVALID,
                        List.of(),
                        "FIX: [SQL_TOO_LONG for " + id + " >" + SqlConstraints.MAX_SQL_LENGTH + "]"
                );
            }
            specs.add(new QuerySpec(id, sql));
        }
        return new Classification(Kind.DATA_REQUEST, List.copyOf(specs), null);
    }

    private Classification parseWritesArray(JsonNode writesNode) {
        if (writesNode == null || !writesNode.isArray() || writesNode.isEmpty()) {
            return new Classification(Kind.INVALID, List.of(), "FIX: [EMPTY_WRITES -> provide 1..3 write templates]");
        }
        if (writesNode.size() > GenerationBudget.MAX_QUERIES) {
            return new Classification(
                    Kind.INVALID,
                    List.of(),
                    "FIX: [TOO_MANY_WRITES " + writesNode.size() + ">" + GenerationBudget.MAX_QUERIES + "]"
            );
        }
        Set<String> seenIds = new HashSet<>();
        List<WriteSpec> specs = new ArrayList<>(writesNode.size());
        for (JsonNode item : writesNode) {
            if (!item.isObject()) {
                return new Classification(Kind.INVALID, List.of(), "FIX: [INVALID_WRITE_ITEM -> expected {id,sql}]");
            }
            String id = item.path("id").asString("");
            if (!WRITE_ID_RE.matcher(id).matches()) {
                return new Classification(
                        Kind.INVALID,
                        List.of(),
                        "FIX: [INVALID_WRITE_ID '" + id + "' -> must match ^w[1-9]$]"
                );
            }
            if (!seenIds.add(id)) {
                return new Classification(Kind.INVALID, List.of(), "FIX: [DUPLICATE_WRITE_ID '" + id + "']");
            }
            JsonNode sqlNode = item.get("sql");
            if (sqlNode == null || !sqlNode.isString() || sqlNode.asString().isBlank()) {
                return new Classification(Kind.INVALID, List.of(), "FIX: [EMPTY_WRITE_SQL for " + id + "]");
            }
            String sql = sqlNode.asString();
            if (sql.length() > SqlConstraints.MAX_SQL_LENGTH) {
                return new Classification(
                        Kind.INVALID,
                        List.of(),
                        "FIX: [WRITE_SQL_TOO_LONG for " + id + " >" + SqlConstraints.MAX_SQL_LENGTH + "]"
                );
            }
            specs.add(new WriteSpec(id, sql));
        }
        return new Classification(Kind.DATA_REQUEST, List.of(), List.copyOf(specs), null);
    }
}
