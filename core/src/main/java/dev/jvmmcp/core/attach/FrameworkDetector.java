package dev.jvmmcp.core.attach;

import dev.jvmmcp.core.model.Framework;
import java.lang.System.Logger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Heuristic detector for identifying common JVM frameworks from process metadata. */
public final class FrameworkDetector {

    private static final Logger LOGGER = System.getLogger(FrameworkDetector.class.getName());
    // A quoted segment can also occur inside an option, e.g. -Dname="My App".
    private static final Pattern COMMAND_TOKEN = Pattern.compile("(?:[^\\s\"]++|\"[^\"]*\")++");

    private FrameworkDetector() {}

    public static Framework detect(String displayName, String mainClass) {
        return detect(displayName, mainClass, null);
    }

    public static Framework detect(
            String displayName, String mainClass, Path targetWorkingDirectory) {
        LaunchTarget target = launchTarget(displayName);
        String className = mainClass == null ? "" : mainClass.trim();
        if (className.isEmpty()) {
            className = target.value();
        }

        String normalizedClassName = className.toLowerCase(Locale.ROOT);
        int moduleSeparator = normalizedClassName.indexOf('/');
        if (moduleSeparator >= 0) {
            normalizedClassName = normalizedClassName.substring(moduleSeparator + 1);
        }

        if (normalizedClassName.startsWith("org.springframework.boot.")) {
            return Framework.SPRING_BOOT;
        }
        if (normalizedClassName.startsWith("io.quarkus.runner.")
                || normalizedClassName.equals("io.quarkus.bootstrap.runner.quarkusentrypoint")) {
            return Framework.QUARKUS;
        }
        if (normalizedClassName.startsWith("io.micronaut.")) {
            return Framework.MICRONAUT;
        }

        // Try manifest detection if it's a jar execution
        if (target.jar()) {
            String jarPath = target.value();
            try {
                Path p = Path.of(jarPath);
                if (!p.isAbsolute()) {
                    // The inspector's directory is a best-effort fallback when the target's
                    // working directory cannot be discovered (for example, on Windows/macOS).
                    Path baseDirectory =
                            targetWorkingDirectory != null
                                    ? targetWorkingDirectory
                                    : Path.of("").toAbsolutePath();
                    p = baseDirectory.resolve(p).normalize();
                }
                if (Files.isRegularFile(p)) {
                    try (JarFile jar = new JarFile(p.toFile())) {
                        Manifest manifest = jar.getManifest();
                        if (manifest != null) {
                            Attributes attrs = manifest.getMainAttributes();
                            if (attrs.getValue("Spring-Boot-Version") != null
                                    || attrs.getValue("Start-Class") != null) {
                                return Framework.SPRING_BOOT;
                            }
                            if (attrs.getValue("Quarkus-Version") != null
                                    || "io.quarkus.bootstrap.runner.QuarkusEntryPoint"
                                            .equals(attrs.getValue("Main-Class"))) {
                                return Framework.QUARKUS;
                            }
                            if (attrs.getValue("Micronaut-Version") != null) {
                                return Framework.MICRONAUT;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                // Ignore exceptions during heuristic detection (e.g. InvalidPathException or
                // IOException)
                LOGGER.log(
                        Logger.Level.DEBUG,
                        "Failed to inspect JAR manifest for framework detection: " + jarPath,
                        e);
            }
        }

        if (displayName != null && !displayName.isBlank()) {
            return Framework.PLAIN_JAVA;
        }
        return Framework.UNKNOWN;
    }

    record LaunchTarget(String value, boolean jar) {}

    static LaunchTarget launchTarget(String displayName) {
        Matcher tokens = COMMAND_TOKEN.matcher(displayName == null ? "" : displayName);
        String token = nextToken(tokens);
        if (isJavaLauncher(token)) {
            token = nextToken(tokens);
        }
        while (token.startsWith("-")) {
            if (token.equalsIgnoreCase("-jar")) {
                return new LaunchTarget(nextToken(tokens), true);
            }
            if (token.equals("-m") || token.equals("--module")) {
                return new LaunchTarget(nextToken(tokens), false);
            }
            if (token.startsWith("--module=")) {
                return new LaunchTarget(token.substring("--module=".length()), false);
            }
            if (takesJvmOptionValue(token)) {
                tokens.find();
            }
            token = nextToken(tokens);
        }

        // Preserve support for process metadata that contains only a jar path.
        return new LaunchTarget(token, token.toLowerCase(Locale.ROOT).endsWith(".jar"));
    }

    private static String nextToken(Matcher tokens) {
        return tokens.find() ? tokens.group().replace("\"", "") : "";
    }

    private static boolean isJavaLauncher(String token) {
        String name =
                token.substring(Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\')) + 1);
        return name.equalsIgnoreCase("java") || name.equalsIgnoreCase("java.exe");
    }

    private static boolean takesJvmOptionValue(String token) {
        return token.equals("-cp")
                || token.equals("-classpath")
                || token.equals("--class-path")
                || token.equals("-p")
                || token.equals("--module-path")
                || token.equals("--upgrade-module-path")
                || token.equals("--add-modules")
                || token.equals("--limit-modules")
                || token.equals("--add-exports")
                || token.equals("--add-opens")
                || token.equals("--add-reads")
                || token.equals("--patch-module");
    }
}
