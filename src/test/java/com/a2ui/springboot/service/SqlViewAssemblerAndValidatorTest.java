package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.entity.SqlConstraints;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import com.a2ui.springboot.service.SqlExecutionService.ColumnMeta;
import com.a2ui.springboot.service.SqlExecutionService.SqlResultSet;
import com.a2ui.springboot.service.SqlViewAssembler.AssembledSqlSurface;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class SqlViewAssemblerAndValidatorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final A2uiCatalog catalogWithSql = new A2uiCatalog(List.of(new SqlComponentProvider()));
    private final A2uiValidator validator = new A2uiValidator(catalogWithSql, mapper);
    private final SqlViewAssembler assembler = new SqlViewAssembler(validator, mapper);

    @Test
    void registersServerOnlyTableHiddenFromPromptsAndRoundTripsCompactV1() throws Exception {
        assertThat(catalogWithSql.findByName("Table")).isNotNull();
        assertThat(catalogWithSql.findByName("Table").serverOnly()).isTrue();
        assertThat(catalogWithSql.findByAlias("tbl").name()).isEqualTo("Table");

        A2uiPromptBuilder promptBuilder = new A2uiPromptBuilder(catalogWithSql);
        assertThat(promptBuilder.buildSystemPrompt(PromptMode.MINIMAL))
                .isEqualTo(A2uiPromptBuilder.MINIMAL_INSTRUCTION);
        assertThat(promptBuilder.buildSystemPrompt(PromptMode.COMPACT))
                .doesNotContain("\"t\":\"tbl\"");

        SqlResultSet rs = new SqlResultSet(
                List.of(
                        new ColumnMeta("id", "u"),
                        new ColumnMeta("amount", "n"),
                        new ColumnMeta("active", "o"),
                        new ColumnMeta("created_at", "d"),
                        new ColumnMeta("raw_blob", "b"),
                        new ColumnMeta("note", "s")
                ),
                6,
                List.of(
                        Arrays.asList(
                                SqlExecutionService.encodeCell(UUID.fromString("11111111-1111-1111-1111-111111111111")),
                                SqlExecutionService.encodeCell(new BigDecimal("123.45")),
                                SqlExecutionService.encodeCell(Boolean.TRUE),
                                SqlExecutionService.encodeCell(Timestamp.from(Instant.parse("2026-12-05T09:00:00Z"))),
                                SqlExecutionService.encodeCell(new byte[]{1, 2, 3}),
                                SqlExecutionService.encodeCell(null)
                        )
                ),
                false,
                7L
        );

        AssembledSqlSurface surface = assembler.assemble(rs, "Báo cáo mẫu");
        assertThat(surface.compactJson().getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(ChatConstraints.MAX_A2UI_PAYLOAD_BYTES);

        JsonNode compact = surface.compactNode();
        assertThat(compact.path("v").asInt()).isEqualTo(1);
        JsonNode tableNode = compact.path("r").path("c").get(2);
        assertThat(tableNode.path("t").asString()).isEqualTo("tbl");
        assertThat(tableNode.path("cols").size()).isEqualTo(6);
        assertThat(tableNode.path("rw").get(0).get(1).asString()).isEqualTo("123.45");
        assertThat(tableNode.path("rw").get(0).get(2).asBoolean()).isTrue();
        assertThat(tableNode.path("rw").get(0).get(4).asString()).isEqualTo("\\x...(3 bytes)");
        assertThat(tableNode.path("rw").get(0).get(5).isNull()).isTrue();

        // Validator round-trip stays valid
        assertThat(validator.validateAndCompact(compact)).isNotBlank();
    }

    @Test
    void enforcesS2RowColCellSurrogateBoundsByteBudgetAndEmptyResult() throws Exception {
        // Empty 0-row result produces valid Table
        SqlResultSet empty = new SqlResultSet(List.of(new ColumnMeta("id", "n")), 1, List.of(), false, 2L);
        AssembledSqlSurface emptySurface = assembler.assemble(empty, null);
        assertThat(emptySurface.title()).isEqualTo(SqlViewAssembler.DEFAULT_TITLE);
        assertThat(emptySurface.compactNode().path("r").path("c").get(2).path("rw").size()).isEqualTo(0);

        // Surrogate-safe cell truncation (emoji = 2 UTF-16 chars, 1 code point)
        String emojis = "\uD83D\uDE00".repeat(130);
        String truncatedCell = SqlExecutionService.sanitizeAndTruncate(emojis, SqlConstraints.MAX_CELL_CHARS);
        assertThat(truncatedCell.codePointCount(0, truncatedCell.length())).isEqualTo(SqlConstraints.MAX_CELL_CHARS);
        assertThat(truncatedCell).endsWith("…");
        assertThat(Character.isHighSurrogate(truncatedCell.charAt(truncatedCell.length() - 2))).isFalse();

        // Byte budget stops rows before 16KB even with 50 wide 120-char rows across 12 cols
        List<ColumnMeta> cols12 = new ArrayList<>();
        for (int i = 0; i < SqlConstraints.MAX_COLS; i++) {
            cols12.add(new ColumnMeta("col_" + i, "s"));
        }
        List<List<Object>> wideRows = new ArrayList<>();
        String wideCell = "x".repeat(SqlConstraints.MAX_CELL_CHARS);
        for (int r = 0; r < SqlConstraints.MAX_ROWS; r++) {
            List<Object> row = new ArrayList<>();
            for (int c = 0; c < SqlConstraints.MAX_COLS; c++) {
                row.add(wideCell);
            }
            wideRows.add(row);
        }
        SqlResultSet huge = new SqlResultSet(cols12, 15, wideRows, false, 18L);
        AssembledSqlSurface bounded = assembler.assemble(huge, "Wide query");
        assertThat(bounded.compactJson().getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(ChatConstraints.MAX_A2UI_PAYLOAD_BYTES);
        JsonNode tbl = bounded.compactNode().path("r").path("c").get(2);
        assertThat(tbl.path("tr").asBoolean()).isTrue();
        assertThat(tbl.path("hc").asInt()).isEqualTo(3);
        assertThat(tbl.path("rw").size()).isLessThan(SqlConstraints.MAX_ROWS);
    }

    @Test
    void rejectsS1AndS2InvalidTablePayloadsAndPrototypePollution() throws Exception {
        String mismatchedWidth = """
                {"v":1,"r":{"t":"tbl","cols":[["a","s"],["b","n"]],"rw":[["only_one"]]}}
                """;
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(mismatchedWidth)))
                .isInstanceOf(LlmException.class)
                .extracting(ex -> ((LlmException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_OUTPUT);

        String nestedObjectCell = """
                {"v":1,"r":{"t":"tbl","cols":[["a","s"]],"rw":[[{"nested":1}]]}}
                """;
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(nestedObjectCell)))
                .isInstanceOf(LlmException.class);

        String badTypeHint = """
                {"v":1,"r":{"t":"tbl","cols":[["a","z"]],"rw":[["ok"]]}}
                """;
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(badTypeHint)))
                .isInstanceOf(LlmException.class);

        String protoKey = """
                {"v":1,"r":{"t":"tbl","cols":[["a","s"]],"rw":[["ok"]],"__proto__":{"x":1}}}
                """;
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(protoKey)))
                .isInstanceOf(LlmException.class);
    }
}
