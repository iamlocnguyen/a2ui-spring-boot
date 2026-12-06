package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ExtendedPrimitivesTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final A2uiCatalog catalog = new A2uiCatalog(List.of(
            new SqlComponentProvider(),
            new ExtendedPrimitivesProvider()
    ));
    private final A2uiValidator validator = new A2uiValidator(catalog, mapper);
    private final A2uiPromptBuilder promptBuilder = new A2uiPromptBuilder(catalog);

    @Test
    void validatesAndRoundTripsAllSixExtendedPrimitivesAndFitsMinimalBudget() throws Exception {
        String compact = """
                {"v":1,"r":{"t":"col","id":"dash","c":[
                  {"t":"kpi","l":"Revenue","val":"$8,192","d":"+12%","tn":"s"},
                  {"t":"prg","l":"Target","val":75,"mx":100,"tn":"s"},
                  {"t":"bar","l":"By Category","it":[["Electronics",2537.5],["Workspace",3930.5]],"tn":"n"},
                  {"t":"alrt","l":"Notice","x":"All orders synced","tn":"w"},
                  {"t":"tab","id":"view_tab","opt":["Overview","Details"],"val":"Overview","k":"view"},
                  {"t":"rtg","id":"score","l":"Satisfaction","val":4,"mx":5,"k":"rating"}
                ]}}
                """;
        String out = validator.validateAndCompact(mapper.readTree(compact));
        assertThat(out).contains("\"t\":\"kpi\"", "\"t\":\"prg\"", "\"t\":\"bar\"", "\"t\":\"alrt\"", "\"t\":\"tab\"", "\"t\":\"rtg\"");

        // MINIMAL prompt custom block must stay well within 2000 chars and exclude serverOnly Table
        String minimal = promptBuilder.buildSystemPrompt(PromptMode.MINIMAL);
        assertThat(minimal.length()).isLessThanOrEqualTo(A2uiPromptBuilder.MINIMAL_INSTRUCTION.length() + 20 + A2uiPromptBuilder.MAX_MINIMAL_CUSTOM_BLOCK_CHARS);
        assertThat(minimal).doesNotContain("\"tbl\"");
    }

    @Test
    void rejectsInvalidBoundsTypesAndCrossPropViolations() throws Exception {
        // S2: Progress max=0 (division by zero) and negative val
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"prg\",\"val\":10,\"mx\":0}}")))
                .isInstanceOf(LlmException.class);
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"prg\",\"val\":-1,\"mx\":100}}")))
                .isInstanceOf(LlmException.class);

        // S1/S2: BarChart empty, negative, string number
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"bar\",\"it\":[]}}")))
                .isInstanceOf(LlmException.class);
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"bar\",\"it\":[[\"A\",-5]]}}")))
                .isInstanceOf(LlmException.class);
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"bar\",\"it\":[[\"A\",\"5\"]]}}")))
                .isInstanceOf(LlmException.class);

        // S2/S6: Rating val > mx, ro=true with stateKey
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"rtg\",\"id\":\"r1\",\"val\":6,\"mx\":5}}")))
                .isInstanceOf(LlmException.class);
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"rtg\",\"id\":\"r2\",\"val\":4,\"ro\":true,\"k\":\"r\"}}")))
                .isInstanceOf(LlmException.class);

        // S6: Tabs duplicates, <2 options, value not in options
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"tab\",\"id\":\"t1\",\"opt\":[\"A\",\"A\"]}}")))
                .isInstanceOf(LlmException.class);
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"tab\",\"id\":\"t2\",\"opt\":[\"A\",\"B\"],\"val\":\"C\"}}")))
                .isInstanceOf(LlmException.class);

        // S1/S6: Metric missing both val and bind
        assertThatThrownBy(() -> validator.validateAndCompact(mapper.readTree(
                "{\"v\":1,\"r\":{\"t\":\"kpi\",\"l\":\"Empty\"}}")))
                .isInstanceOf(LlmException.class);
    }
}
