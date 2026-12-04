package com.a2ui.springboot.service;

import com.a2ui.springboot.service.A2uiTrainingDatasetGenerator.DatasetBundle;
import com.a2ui.springboot.service.A2uiTrainingDatasetGenerator.ExportFormat;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import tools.jackson.databind.ObjectMapper;

/**
 * Offline CLI entrypoint to export validated A2UI fine-tuning JSONL datasets without starting Spring or DB.
 */
public class A2uiDatasetExportMain {

    public static void main(String[] args) throws IOException {
        Path outDir = null;
        ExportFormat format = ExportFormat.VERTEX;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--out-dir".equals(arg) && i + 1 < args.length) {
                outDir = Path.of(args[++i]);
            } else if ("--format".equals(arg) && i + 1 < args.length) {
                String rawFmt = args[++i].trim().toUpperCase(Locale.ROOT);
                format = ExportFormat.valueOf(rawFmt);
            } else {
                throw new IllegalArgumentException("Unsupported argument: " + arg);
            }
        }

        if (outDir == null) {
            throw new IllegalArgumentException("Missing required --out-dir <path>");
        }

        ExportSummary summary = exportToDirectory(outDir, format);
        System.out.printf(
                "Exported A2UI fine-tuning dataset (%s): train=%d, validation=%d, dir=%s%n",
                format.name().toLowerCase(Locale.ROOT),
                summary.trainCount(),
                summary.validationCount(),
                outDir.toAbsolutePath().normalize()
        );
    }

    public record ExportSummary(
            int trainCount,
            int validationCount,
            Path trainFile,
            Path validationFile,
            Path manifestFile
    ) {
    }

    public static ExportSummary exportToDirectory(Path outDir, ExportFormat format) throws IOException {
        if (outDir == null) {
            throw new IllegalArgumentException("outDir must not be null");
        }
        Path normalized = outDir.toAbsolutePath().normalize();
        Files.createDirectories(normalized);

        ObjectMapper mapper = new ObjectMapper();
        A2uiCatalog catalog = new A2uiCatalog(List.of());
        A2uiPromptBuilder promptBuilder = new A2uiPromptBuilder(catalog);
        A2uiValidator validator = new A2uiValidator(catalog, mapper);
        A2uiTrainingDatasetGenerator generator =
                new A2uiTrainingDatasetGenerator(catalog, promptBuilder, validator, mapper);

        DatasetBundle bundle = generator.generate();
        String trainJsonl = generator.toJsonLines(bundle.trainExamples(), format);
        String valJsonl = generator.toJsonLines(bundle.validationExamples(), format);
        String trainSha = A2uiTrainingDatasetGenerator.sha256Hex(trainJsonl);
        String valSha = A2uiTrainingDatasetGenerator.sha256Hex(valJsonl);
        String manifest = generator.buildManifestJson(bundle, format, trainSha, valSha);

        Path trainPath = normalized.resolve("a2ui-train.jsonl");
        Path valPath = normalized.resolve("a2ui-validation.jsonl");
        Path manifestPath = normalized.resolve("a2ui-manifest.json");

        Files.writeString(trainPath, trainJsonl, StandardCharsets.UTF_8);
        Files.writeString(valPath, valJsonl, StandardCharsets.UTF_8);
        Files.writeString(manifestPath, manifest, StandardCharsets.UTF_8);

        return new ExportSummary(
                bundle.trainExamples().size(),
                bundle.validationExamples().size(),
                trainPath,
                valPath,
                manifestPath
        );
    }
}
