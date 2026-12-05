package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.service.A2uiResponseClassifier.Classification;
import com.a2ui.springboot.service.A2uiResponseClassifier.Kind;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import com.a2ui.springboot.service.SqlExecutionService.ColumnMeta;
import com.a2ui.springboot.service.SqlExecutionService.SqlResultSet;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class A2uiResponseClassifierAndSlotHydratorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final A2uiCatalog catalog = new A2uiCatalog(List.of(new SqlComponentProvider()));
    private final A2uiValidator validator = new A2uiValidator(catalog, mapper);
    private final SqlViewAssembler assembler = new SqlViewAssembler(validator, mapper);
    private final A2uiResponseClassifier classifier = new A2uiResponseClassifier();

    @Test
    void classifiesUiDataRequestLegacySqlAndRejectsMixedOrInvalidResponses() throws Exception {
        assertThat(classifier.classify(mapper.readTree("{\"v\":1,\"r\":{\"t\":\"hr\"}}")).kind())
                .isEqualTo(Kind.UI);

        Classification legacySql = classifier.classify(mapper.readTree("{\"sql\":\"SELECT 1\"}"));
        assertThat(legacySql.kind()).isEqualTo(Kind.DATA_REQUEST);
        assertThat(legacySql.queries()).hasSize(1);
        assertThat(legacySql.queries().get(0).id()).isEqualTo("q1");

        // Mixed UI + queries -> INVALID
        Classification mixed = classifier.classify(mapper.readTree("{\"v\":1,\"r\":{\"t\":\"hr\"},\"queries\":[{\"id\":\"q1\",\"sql\":\"SELECT 1\"}]}"));
        assertThat(mixed.kind()).isEqualTo(Kind.INVALID);

        // S1: >3 queries, duplicate id, bad id, blank sql -> INVALID
        Classification tooMany = classifier.classify(mapper.readTree(
                "{\"queries\":[{\"id\":\"q1\",\"sql\":\"SELECT 1\"},{\"id\":\"q2\",\"sql\":\"SELECT 2\"},{\"id\":\"q3\",\"sql\":\"SELECT 3\"},{\"id\":\"q4\",\"sql\":\"SELECT 4\"}]}"
        ));
        assertThat(tooMany.kind()).isEqualTo(Kind.INVALID);
        assertThat(tooMany.errorHint()).contains("TOO_MANY_QUERIES");

        Classification dupId = classifier.classify(mapper.readTree(
                "{\"queries\":[{\"id\":\"q1\",\"sql\":\"SELECT 1\"},{\"id\":\"q1\",\"sql\":\"SELECT 2\"}]}"
        ));
        assertThat(dupId.kind()).isEqualTo(Kind.INVALID);

        Classification badId = classifier.classify(mapper.readTree(
                "{\"queries\":[{\"id\":\"bad\",\"sql\":\"SELECT 1\"}]}"
        ));
        assertThat(badId.kind()).isEqualTo(Kind.INVALID);
    }

    @Test
    void hydratesNestedTblAndValSlotsWithin16KbAndRejectsFakeLiteralTablesOrUnknownKeys() throws Exception {
        SqlResultSet q1 = new SqlResultSet(
                List.of(new ColumnMeta("status", "s"), new ColumnMeta("total", "n")),
                2,
                List.of(List.of("OPEN", 42), List.of("CLOSED", 8)),
                false,
                5L
        );

        String skeleton = """
                {
                  "v": 1,
                  "r": {
                    "t": "card",
                    "id": "dash_card",
                    "c": [
                      {
                        "t": "col",
                        "id": "inner_col",
                        "c": [
                          {"t": "row", "id": "kpi_row", "c": [{"t": "val", "q": "q1", "col": "total", "row": 0, "vr": "t"}]},
                          {"t": "tbl", "q": "q1"},
                          {"t": "btn", "id": "ref_btn", "l": "Làm mới", "act": "sql_refresh_q1"}
                        ]
                      }
                    ]
                  }
                }
                """;

        String hydrated = SlotHydrator.validateSkeletonAndHydrate(
                mapper.readTree(skeleton), Map.of("q1", q1), mapper, assembler, validator
        );
        assertThat(hydrated.getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(ChatConstraints.MAX_A2UI_PAYLOAD_BYTES);

        var tree = mapper.readTree(hydrated);
        assertThat(tree.path("r").path("c").get(0).path("c").get(0).path("c").get(0).path("x").asString())
                .isEqualTo("42");
        assertThat(tree.path("r").path("c").get(0).path("c").get(1).path("t").asString())
                .isEqualTo("tbl");
        assertThat(tree.path("r").path("c").get(0).path("c").get(1).path("id").asString())
                .isEqualTo("sql_tbl_q1");

        // Multi-table dashboard splits byte budget cleanly inside 16KB
        List<List<Object>> wideRows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            wideRows.add(List.of("row_" + i + "_" + "x".repeat(80), i));
        }
        SqlResultSet bigQ1 = new SqlResultSet(List.of(new ColumnMeta("a", "s"), new ColumnMeta("b", "n")), 2, wideRows, false, 9L);
        SqlResultSet bigQ2 = new SqlResultSet(List.of(new ColumnMeta("c", "s"), new ColumnMeta("d", "n")), 2, wideRows, false, 9L);
        String twoTables = "{\"v\":1,\"r\":{\"t\":\"col\",\"id\":\"root_c\",\"c\":[{\"t\":\"tbl\",\"q\":\"q1\"},{\"t\":\"tbl\",\"q\":\"q2\"}]}}";
        String hydratedTwo = SlotHydrator.validateSkeletonAndHydrate(
                mapper.readTree(twoTables), Map.of("q1", bigQ1, "q2", bigQ2), mapper, assembler, validator
        );
        assertThat(hydratedTwo.getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(ChatConstraints.MAX_A2UI_PAYLOAD_BYTES);

        // S6: Literal Table with rows/cols from LLM is rejected
        String fakeTable = "{\"v\":1,\"r\":{\"t\":\"tbl\",\"cols\":[[\"a\",\"s\"]],\"rw\":[[\"fake\"]]}}";
        assertThatThrownBy(() -> SlotHydrator.validateSkeletonAndHydrate(
                mapper.readTree(fakeTable), Map.of("q1", q1), mapper, assembler, validator
        ))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("LITERAL_TABLE_FORBIDDEN");

        // S5: Unknown queryKey q9 is rejected
        String unknownQ = "{\"v\":1,\"r\":{\"t\":\"tbl\",\"q\":\"q9\"}}";
        assertThatThrownBy(() -> SlotHydrator.validateSkeletonAndHydrate(
                mapper.readTree(unknownQ), Map.of("q1", q1), mapper, assembler, validator
        ))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("UNKNOWN_QUERY_KEY")
                .extracting(e -> ((LlmException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_OUTPUT);
    }
}
