package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.service.A2uiDatasetExportMain.ExportSummary;
import com.a2ui.springboot.service.A2uiTrainingDatasetGenerator.DatasetBundle;
import com.a2ui.springboot.service.A2uiTrainingDatasetGenerator.ExportFormat;
import com.a2ui.springboot.service.A2uiTrainingDatasetGenerator.TrainingExample;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class A2uiTrainingDatasetGeneratorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final A2uiCatalog catalog = new A2uiCatalog(List.of());
    private final A2uiPromptBuilder promptBuilder = new A2uiPromptBuilder(catalog);
    private final A2uiValidator validator = new A2uiValidator(catalog, mapper);
    private final A2uiTrainingDatasetGenerator generator =
            new A2uiTrainingDatasetGenerator(catalog, promptBuilder, validator, mapper);

    @Test
    void generatesDeterministicValidatedZeroLeakageDatasetCoveringAll11Components() throws Exception {
        DatasetBundle b1 = generator.generate();
        DatasetBundle b2 = generator.generate();

        assertThat(b1.trainExamples().size()).isGreaterThanOrEqualTo(100);
        assertThat(b1.validationExamples().size()).isGreaterThanOrEqualTo(12);
        assertThat(b1.catalogFingerprint()).isEqualTo(b2.catalogFingerprint());
        assertThat(generator.toJsonLines(b1.trainExamples(), ExportFormat.VERTEX))
                .isEqualTo(generator.toJsonLines(b2.trainExamples(), ExportFormat.VERTEX));

        // All 11 core components appear in dataset
        assertThat(b1.componentCoverage()).hasSize(11);
        b1.componentCoverage().forEach((name, count) ->
                assertThat(count).as("Coverage for " + name).isGreaterThan(0));

        // Disjoint template groups between train and validation (zero leakage)
        Set<String> trainGroups = new HashSet<>();
        for (TrainingExample ex : b1.trainExamples()) {
            trainGroups.add(ex.templateGroup());
        }
        Set<String> valGroups = new HashSet<>();
        for (TrainingExample ex : b1.validationExamples()) {
            valGroups.add(ex.templateGroup());
        }
        assertThat(trainGroups).doesNotContainAnyElementsOf(valGroups);

        // Every example uses exact MINIMAL system instruction, NFC text, and valid idempotent v:1 JSON <= 16KB
        String expectedSys = promptBuilder.buildSystemPrompt(PromptMode.MINIMAL);
        for (List<TrainingExample> split : List.of(b1.trainExamples(), b1.validationExamples())) {
            for (TrainingExample ex : split) {
                assertThat(ex.systemInstruction()).isEqualTo(expectedSys);
                assertThat(Normalizer.isNormalized(ex.userText(), Normalizer.Form.NFC)).isTrue();
                assertThat(ex.modelOutputJson().getBytes(StandardCharsets.UTF_8).length)
                        .isLessThanOrEqualTo(ChatConstraints.MAX_A2UI_PAYLOAD_BYTES);

                JsonNode outputTree = mapper.readTree(ex.modelOutputJson());
                assertThat(outputTree.path("v").asInt()).isEqualTo(1);
                String reCompacted = validator.validateAndCompact(outputTree);
                assertThat(reCompacted).isEqualTo(ex.modelOutputJson());
            }
        }
    }

    @Test
    void exportsValidVertexAndOpenAiJsonlLinesAndManifestWithoutSecrets(@TempDir Path tempDir) throws Exception {
        ExportSummary vertexSummary = A2uiDatasetExportMain.exportToDirectory(tempDir.resolve("vertex"), ExportFormat.VERTEX);
        assertThat(vertexSummary.trainFile()).exists();
        assertThat(vertexSummary.validationFile()).exists();
        assertThat(vertexSummary.manifestFile()).exists();

        List<String> trainLines = Files.readAllLines(vertexSummary.trainFile(), StandardCharsets.UTF_8);
        assertThat(trainLines).hasSize(vertexSummary.trainCount());
        for (String line : trainLines) {
            assertThat(line).doesNotContain("sk-", "AIza", "Bearer ");
            JsonNode row = mapper.readTree(line);
            assertThat(row.path("systemInstruction").path("role").asString()).isEqualTo("system");
            assertThat(row.path("contents")).hasSize(2);
            assertThat(row.path("contents").get(0).path("role").asString()).isEqualTo("user");
            assertThat(row.path("contents").get(1).path("role").asString()).isEqualTo("model");
            String modelText = row.path("contents").get(1).path("parts").get(0).path("text").asString();
            assertThat(validator.validateAndCompact(mapper.readTree(modelText))).isEqualTo(modelText);
        }

        JsonNode manifest = mapper.readTree(Files.readString(vertexSummary.manifestFile(), StandardCharsets.UTF_8));
        assertThat(manifest.path("protocol").asString()).isEqualTo("a2ui-compact-v1");
        assertThat(manifest.path("format").asString()).isEqualTo("vertex");
        assertThat(manifest.path("trainCount").asInt()).isEqualTo(vertexSummary.trainCount());
        assertThat(manifest.path("validationCount").asInt()).isEqualTo(vertexSummary.validationCount());

        ExportSummary openAiSummary = A2uiDatasetExportMain.exportToDirectory(tempDir.resolve("openai"), ExportFormat.OPENAI);
        List<String> openAiLines = Files.readAllLines(openAiSummary.trainFile(), StandardCharsets.UTF_8);
        JsonNode firstOpenAi = mapper.readTree(openAiLines.get(0));
        assertThat(firstOpenAi.path("messages")).hasSize(3);
        assertThat(firstOpenAi.path("messages").get(2).path("role").asString()).isEqualTo("assistant");
    }

    @Test
    void cliMainRejectsInvalidArgumentsSafely() {
        assertThatThrownBy(() -> A2uiDatasetExportMain.main(new String[]{}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--out-dir");
        assertThatThrownBy(() -> A2uiDatasetExportMain.main(new String[]{"--unknown", "x"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> A2uiDatasetExportMain.main(new String[]{"--out-dir", "x", "--format", "bad"}))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
