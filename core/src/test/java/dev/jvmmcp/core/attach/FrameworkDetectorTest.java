package dev.jvmmcp.core.attach;

import static org.assertj.core.api.Assertions.assertThat;

import dev.jvmmcp.core.model.Framework;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.TempDirFactory;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FrameworkDetectorTest {

    @TempDir(factory = WorkingDirectoryTempDirFactory.class)
    Path localTempDir;

    @ParameterizedTest(name = "Detect {1} for displayName=''{0}''")
    @CsvSource({
        "org.springframework.boot.loader.JarLauncher, SPRING_BOOT",
        "io.quarkus.runner.GeneratedMain, QUARKUS",
        "io.micronaut.runtime.Micronaut, MICRONAUT",
        "com.example.plain.MainApp, PLAIN_JAVA"
    })
    @DisplayName("Should detect expected framework based on process display name")
    void shouldDetectExpectedFramework(String displayName, Framework expected) {
        Framework result = FrameworkDetector.detect(displayName, "");
        assertThat(result).isEqualTo(expected);
    }

    @Test
    @DisplayName("Should detect a Spring Boot jar only when -jar is the launch directive")
    void shouldOnlyDetectJarLaunchDirective(@TempDir Path tempDir) throws IOException {
        Path app = tempDir.resolve("spring boot app.jar");
        writeJar(app, manifest());

        assertThat(FrameworkDetector.detect("java -Xmx512m -jar \"" + app + "\"", "app.jar"))
                .isEqualTo(Framework.SPRING_BOOT);
        assertThat(
                        FrameworkDetector.detect(
                                "com.example.Runner --run -jar \"" + app + "\"",
                                "com.example.Runner"))
                .isEqualTo(Framework.PLAIN_JAVA);
        assertThat(FrameworkDetector.detect("-jar \"" + app + "\"", "app.jar"))
                .isEqualTo(Framework.SPRING_BOOT);
    }

    @ParameterizedTest
    @CsvSource({
        "--add-opens, java.base/java.lang=ALL-UNNAMED",
        "--add-exports, java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-reads, my.module=ALL-UNNAMED",
        "--patch-module, java.base=patches/java.base",
        "--module-path, modules",
        "--upgrade-module-path, upgrade-modules",
        "--add-modules, java.sql",
        "--limit-modules, java.base,java.sql",
        "--class-path, libraries",
        "-classpath, libraries",
        "-cp, libraries",
        "-p, modules"
    })
    @DisplayName("Should skip JVM options that consume a separate argument before -jar")
    void shouldSkipSeparateJvmOptionArguments(String option, String value) throws IOException {
        Path app = localTempDir.resolve("app.jar");
        writeJar(app, manifest());

        assertThat(
                        FrameworkDetector.detect(
                                "java " + option + " " + value + " -jar \"" + app + "\"",
                                "app.jar"))
                .isEqualTo(Framework.SPRING_BOOT);
    }

    @ParameterizedTest
    @CsvSource({
        "my.app/org.springframework.boot.loader.launch.JarLauncher, SPRING_BOOT",
        "my.app/io.quarkus.runner.GeneratedMain, QUARKUS",
        "my.app/io.micronaut.runtime.Micronaut, MICRONAUT",
        "com.example/com.example.Main, PLAIN_JAVA"
    })
    @DisplayName("Should detect frameworks from modular main class descriptors")
    void shouldDetectModularMainClass(String mainClass, Framework expected) {
        assertThat(FrameworkDetector.detect("java -m " + mainClass, mainClass)).isEqualTo(expected);
    }

    @Test
    @ResourceLock("java.util.Locale")
    void shouldDetectMicronautInTurkishLocale() {
        Locale original = Locale.getDefault();

        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));

            Framework result = FrameworkDetector.detect("IO.MICRONAUT.runtime.Micronaut", "");
            assertThat(result).isEqualTo(Framework.MICRONAUT);

        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    @DisplayName("Should return UNKNOWN for null or empty metadata")
    void shouldReturnUnknownForBlankMetadata() {
        assertThat(FrameworkDetector.detect(null, null)).isEqualTo(Framework.UNKNOWN);
        assertThat(FrameworkDetector.detect("", "")).isEqualTo(Framework.UNKNOWN);
    }

    @Test
    @DisplayName("Should not classify framework names found only in application metadata")
    void shouldIgnoreFrameworkSubstringsOutsideMainClass() {
        assertThat(
                        FrameworkDetector.detect(
                                "com.example.QuarkusMigrationTool -Dspring-boot.enabled=true",
                                "com.example.QuarkusMigrationTool"))
                .isEqualTo(Framework.PLAIN_JAVA);
    }

    @Test
    @DisplayName("Should resolve a relative Spring Boot jar against the target working directory")
    void shouldResolveRelativeJarAgainstTargetWorkingDirectory(@TempDir Path tempDir)
            throws IOException {
        Path app = tempDir.resolve("app.jar");
        try (JarOutputStream ignored =
                new JarOutputStream(Files.newOutputStream(app), manifest())) {
            // The manifest is sufficient for framework detection.
        }

        assertThat(FrameworkDetector.detect("java -jar app.jar", "app.jar", tempDir))
                .isEqualTo(Framework.SPRING_BOOT);
        assertThat(FrameworkDetector.detect("java -jar app.jar", "app.jar", null))
                .isEqualTo(Framework.PLAIN_JAVA);
    }

    @ParameterizedTest
    @CsvSource({
        "app.jar --server.port=8080",
        "\"app.jar\" --spring.profiles.active=prod",
        "-jar app.jar --server.port=8080"
    })
    @DisplayName("Should resolve a relative Spring Boot jar when the launch command has arguments")
    void shouldResolveRelativeJarWithLaunchArguments(String displayName, @TempDir Path tempDir)
            throws IOException {
        Path app = tempDir.resolve("app.jar");
        try (JarOutputStream ignored =
                new JarOutputStream(Files.newOutputStream(app), manifest())) {
            // The manifest is sufficient for framework detection.
        }

        assertThat(FrameworkDetector.detect(displayName, "", tempDir))
                .isEqualTo(Framework.SPRING_BOOT);
    }

    @Test
    @DisplayName("Should detect an absolute framework jar without a working directory")
    void shouldDetectAbsoluteJar() throws IOException {
        Path tempDir = Files.createTempDirectory("framework-detector-");
        try {
            Path app = tempDir.resolve("app.jar");
            try (JarOutputStream ignored =
                    new JarOutputStream(Files.newOutputStream(app), manifest())) {
                // The manifest is sufficient for framework detection.
            }

            assertThat(FrameworkDetector.detect(app.toString(), "app.jar", null))
                    .isEqualTo(Framework.SPRING_BOOT);
        } finally {
            Files.deleteIfExists(tempDir.resolve("app.jar"));
            Files.deleteIfExists(tempDir);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "Spring-Boot-Version, 3.4.0, SPRING_BOOT, bare",
        "Start-Class, com.example.Application, SPRING_BOOT, quoted",
        "Quarkus-Version, 3.17.0, QUARKUS, jar",
        "Main-Class, io.quarkus.bootstrap.runner.QuarkusEntryPoint, QUARKUS, java",
        "Micronaut-Version, 4.7.0, MICRONAUT, java"
    })
    @DisplayName("Should inspect relative framework jars without a target working directory")
    void shouldResolveRelativeJarAgainstCurrentWorkingDirectory(
            String attribute, String value, Framework expected, String launch) throws IOException {
        Path app = localTempDir.resolve("nested directory/app with spaces.jar");
        writeJar(app, manifest(attribute, value));
        String relativeJar = relativePath(app).toString();
        String quotedJar = "\"" + relativeJar + "\"";
        String displayName =
                switch (launch) {
                    case "bare" -> quotedJar;
                    case "quoted" -> quotedJar + " --server.port=8080";
                    case "jar" -> "-jar " + quotedJar + " --server.port=8080";
                    default -> "java -jar " + quotedJar + " --server.port=8080";
                };

        assertThat(FrameworkDetector.detect(displayName, "app.jar", null)).isEqualTo(expected);
        assertThat(FrameworkDetector.detect(displayName, "app.jar")).isEqualTo(expected);
    }

    @Test
    @DisplayName("Should resolve an unquoted relative jar without a target working directory")
    void shouldResolveUnquotedRelativeJar() throws IOException {
        Path app = localTempDir.resolve("app.jar");
        writeJar(app, manifest());

        assertThat(FrameworkDetector.detect("java -jar " + relativePath(app), "app.jar"))
                .isEqualTo(Framework.SPRING_BOOT);
    }

    @Test
    @DisplayName("Should prefer a known target directory even when its jar is plain or missing")
    void shouldKeepTargetWorkingDirectoryAuthoritative(@TempDir Path targetDirectory)
            throws IOException {
        Path localApp = localTempDir.resolve("app.jar");
        writeJar(localApp, manifest());
        Path relativeJar = relativePath(localApp);
        Path targetApp = targetDirectory.resolve(relativeJar);
        writeJar(targetApp, manifest("Main-Class", "com.example.Application"));
        String displayName = "java -jar " + relativeJar;

        assertThat(FrameworkDetector.detect(displayName, "app.jar", null))
                .isEqualTo(Framework.SPRING_BOOT);
        assertThat(FrameworkDetector.detect(displayName, "app.jar", targetDirectory))
                .isEqualTo(Framework.PLAIN_JAVA);
        Files.delete(targetApp);
        assertThat(FrameworkDetector.detect(displayName, "app.jar", targetDirectory))
                .isEqualTo(Framework.PLAIN_JAVA);
    }

    @ParameterizedTest
    @CsvSource({"missing", "corrupt", "no-manifest", "plain", "directory", "invalid"})
    @DisplayName("Should tolerate unusable or non-framework relative jars")
    void shouldTolerateRelativeJarFailures(String kind) throws IOException {
        Path app = localTempDir.resolve("spring-boot-quarkus-micronaut.jar");
        switch (kind) {
            case "corrupt" -> Files.writeString(app, "not a jar");
            case "no-manifest" -> {
                try (JarOutputStream ignored = new JarOutputStream(Files.newOutputStream(app))) {
                    // A valid archive without a manifest provides no framework evidence.
                }
            }
            case "plain" -> writeJar(app, manifest("Main-Class", "com.example.Application"));
            case "directory" -> Files.createDirectory(app);
            default -> {}
        }
        String jarPath = kind.equals("invalid") ? "invalid\0.jar" : relativePath(app).toString();

        assertThat(FrameworkDetector.detect("java -jar " + jarPath, "com.example.Application"))
                .isEqualTo(Framework.PLAIN_JAVA);
    }

    @ParameterizedTest
    @CsvSource({
        "org.springframework.boot.loader.JarLauncher, SPRING_BOOT",
        "io.quarkus.runner.GeneratedMain, QUARKUS",
        "io.micronaut.runtime.Micronaut, MICRONAUT"
    })
    @DisplayName("Should retain class-name detection when a relative jar is unavailable")
    void shouldRetainClassNameDetection(String mainClass, Framework expected) {
        String missingJar = relativePath(localTempDir.resolve("missing.jar")).toString();
        assertThat(FrameworkDetector.detect("java -jar " + missingJar, mainClass))
                .isEqualTo(expected);
    }

    private static Path relativePath(Path path) {
        return Path.of("").toAbsolutePath().relativize(path.toAbsolutePath());
    }

    private static void writeJar(Path app, Manifest manifest) throws IOException {
        Files.createDirectories(app.getParent());
        try (JarOutputStream ignored = new JarOutputStream(Files.newOutputStream(app), manifest)) {
            // The manifest is sufficient for framework detection.
        }
    }

    static class WorkingDirectoryTempDirFactory implements TempDirFactory {
        @Override
        public Path createTempDirectory(
                AnnotatedElementContext elementContext, ExtensionContext extensionContext)
                throws IOException {
            return Files.createTempDirectory(
                            Files.createDirectories(Path.of("target")), "framework-detector-")
                    .toAbsolutePath();
        }
    }

    private static Manifest manifest() {
        return manifest("Spring-Boot-Version", "3.4.0");
    }

    private static Manifest manifest(String attribute, String value) {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue(attribute, value);
        return manifest;
    }
}
