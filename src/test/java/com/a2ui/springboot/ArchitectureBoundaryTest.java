package com.a2ui.springboot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ArchitectureBoundaryTest {

    private static final String BASE_PACKAGE = A2uiSpringBootApplication.class.getPackageName();
    private static final String BASE_REL_PATH = BASE_PACKAGE.replace('.', '/');

    private static final Set<String> EXPECTED_SUBPACKAGES = Set.of(
            "config", "controller", "service", "repository", "entity", "dto"
    );

    private Path resolveSpringBootRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.isDirectory(cwd.resolve("src/main/java").resolve(BASE_REL_PATH))) {
            return cwd;
        }
        throw new IllegalStateException("Cannot locate monolith spring-boot root from " + cwd);
    }

    private List<String> readPackageImports(Path packageDir) throws IOException {
        if (!Files.isDirectory(packageDir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(packageDir)) {
            return files
                    .filter(p -> p.toString().endsWith(".java"))
                    .flatMap(p -> {
                        try {
                            return Files.readAllLines(p).stream()
                                    .map(String::trim)
                                    .filter(line -> line.startsWith("import "))
                                    .map(line -> p.getFileName() + ": " + line);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    })
                    .toList();
        }
    }

    @Test
    void enforcesCompactSixPackageMonolithAndStrictLayerBoundaries() throws IOException {
        Path root = resolveSpringBootRoot();
        assertThat(Files.isDirectory(root.resolve("src/main/java"))).isTrue();
        assertThat(Files.isDirectory(root.resolve("src/test/java"))).isTrue();
        assertThat(Files.exists(root.resolve("src/main/java/com/a2ui/backend"))).isFalse();
        assertThat(Files.exists(root.resolve("src/test/java/com/a2ui/backend"))).isFalse();

        for (String legacyModule : List.of("common", "repository", "service", "controller")) {
            assertThat(Files.exists(root.resolve(legacyModule))).isFalse();
        }

        Path basePkg = root.resolve("src/main/java").resolve(BASE_REL_PATH);
        Path testBasePkg = root.resolve("src/test/java").resolve(BASE_REL_PATH);

        try (Stream<Path> dirs = Files.list(basePkg)) {
            Set<String> actualPackages = dirs
                    .filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .collect(Collectors.toSet());
            assertThat(actualPackages).isEqualTo(EXPECTED_SUBPACKAGES);
        }

        for (String removedPkg : List.of("constant", "model", "exception", "websocket")) {
            assertThat(Files.exists(testBasePkg.resolve(removedPkg))).isFalse();
        }

        List<String> entityImports = readPackageImports(basePkg.resolve("entity"));
        assertThat(entityImports).noneMatch(line ->
                line.contains("com.a2ui.springboot.repository")
                        || line.contains("com.a2ui.springboot.service")
                        || line.contains("com.a2ui.springboot.controller")
                        || line.contains("com.a2ui.springboot.dto")
                        || line.contains("com.a2ui.springboot.config")
                        || line.contains("org.springframework.web"));

        List<String> repositoryImports = readPackageImports(basePkg.resolve("repository"));
        assertThat(repositoryImports).noneMatch(line ->
                line.contains("com.a2ui.springboot.service")
                        || line.contains("com.a2ui.springboot.controller")
                        || line.contains("com.a2ui.springboot.dto")
                        || line.contains("com.a2ui.springboot.config")
                        || line.contains("org.springframework.web"));

        List<String> dtoImports = readPackageImports(basePkg.resolve("dto"));
        assertThat(dtoImports).noneMatch(line ->
                line.matches(".*\\bcom\\.a2ui\\.springboot\\.entity\\.(ChatSession|ChatMessage)\\b.*")
                        || line.contains("com.a2ui.springboot.repository")
                        || line.contains("com.a2ui.springboot.service")
                        || line.contains("com.a2ui.springboot.controller")
                        || line.contains("com.a2ui.springboot.config")
                        || line.contains("jakarta.persistence")
                        || line.contains("org.springframework"));

        List<String> serviceImports = readPackageImports(basePkg.resolve("service"));
        assertThat(serviceImports).noneMatch(line ->
                line.contains("com.a2ui.springboot.controller")
                        || line.contains("com.a2ui.springboot.config")
                        || line.contains("org.springframework.web"));

        List<String> controllerImports = readPackageImports(basePkg.resolve("controller"));
        assertThat(controllerImports).noneMatch(line ->
                line.contains("com.a2ui.springboot.repository")
                        || line.contains("org.springframework.web.socket")
                        || line.contains("org.springframework.web.bind.annotation.RestControllerAdvice")
                        || line.contains("org.springframework.web.bind.annotation.ControllerAdvice")
                        || line.matches(".*\\bcom\\.a2ui\\.springboot\\.entity\\.(ChatSession|ChatMessage)\\b.*"));

        assertThat(Files.exists(basePkg.resolve("controller/GlobalExceptionHandler.java"))).isFalse();
        assertThat(Files.exists(basePkg.resolve("controller/ChatWebSocketHandler.java"))).isFalse();
        assertThat(Files.exists(basePkg.resolve("controller/HealthController.java"))).isFalse();
        assertThat(Files.exists(basePkg.resolve("config/ChatWebSocketConfig.java"))).isFalse();
        assertThat(Files.exists(basePkg.resolve("service/DatabaseHealthService.java"))).isFalse();
        assertThat(Files.exists(basePkg.resolve("service/AppMetadataInitializer.java"))).isFalse();
        assertThat(Files.exists(basePkg.resolve("repository/AppMetadataRepository.java"))).isFalse();
        assertThat(Files.exists(basePkg.resolve("entity/AppMetadata.java"))).isFalse();
        assertThat(Files.exists(basePkg.resolve("dto/ApiErrorResponse.java"))).isFalse();
        assertThat(Files.exists(basePkg.resolve("dto/HealthResponse.java"))).isFalse();

        assertThatThrownBy(() -> Class.forName("org.springframework.boot.actuate.health.HealthEndpoint"))
                .isInstanceOf(ClassNotFoundException.class);
    }
}
