import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

// From the project root with JDK 21: java scripts/CheckReleaseJar.java server/target/<jar>
class CheckReleaseJar {
    private static final String CLASSES = "BOOT-INF/classes/";
    private static final Set<String> PUBLIC_CONFIG = Set.of(
            "application.yml", "application-prod.yml", "application-focusbuddy-dev.yml");
    private static final Pattern PRIVATE_FILE = Pattern.compile(
            "(?:\\.env.*|id_.*|(?:credentials?|secrets?)(?:[.-].*)?|.*\\.(?:key|pem|p12|pfx|jks|jceks|keystore|ppk))");
    private static final Pattern SPRING_CONFIG = Pattern.compile("(?:application|bootstrap).*\\.(?:yml|yaml|properties)");
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----|PuTTY-User-Key-File-");
    private static final Pattern SECRET_SETTING = Pattern.compile(
            "(?im)^\\h*[\\w.-]*(?:password|api-key|app-secret|client-secret|private-key)\\h*[:=]\\h*([^\\r\\n]*)");

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("Usage: java scripts/CheckReleaseJar.java <Spring Boot JAR>");
        }
        int rejected = 0;
        try (var jar = new ZipFile(Path.of(args[0]).toFile())) {
            if (jar.getEntry(CLASSES + "application.yml") == null) {
                throw new IllegalArgumentException("Expected a repackaged FocusBuddy JAR");
            }
            for (var entry : java.util.Collections.list(jar.entries())) {
                if (entry.isDirectory()) {
                    continue;
                }
                String path = entry.getName();
                String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
                boolean publicConfig = PUBLIC_CONFIG.stream().anyMatch(config -> path.equals(CLASSES + config));
                if (PRIVATE_FILE.matcher(name).matches()
                        || (SPRING_CONFIG.matcher(name).matches() && !publicConfig)) {
                    rejected++;
                    continue;
                }
                if (path.startsWith(CLASSES) && !name.endsWith(".class")) {
                    try (var input = jar.getInputStream(entry)) {
                        String content = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                        if (PRIVATE_KEY.matcher(content).find() || (publicConfig && containsLiteralSecret(content))) {
                            rejected++;
                        }
                    }
                }
            }
        }
        if (rejected > 0) {
            System.err.println("[FAIL] Sensitive resource policy rejected " + rejected + " JAR entries.");
            System.exit(1);
        }
        System.out.println("[PASS] Release JAR sensitive resource check.");
    }

    private static boolean containsLiteralSecret(String content) {
        var settings = SECRET_SETTING.matcher(content);
        while (settings.find()) {
            String value = settings.group(1).strip();
            if (!value.isEmpty() && !value.startsWith("#")
                    && !value.matches("\\$\\{[A-Z][A-Z0-9_]*(?::(?:not-configured)?)?}\\s*(?:#.*)?")) {
                return true;
            }
        }
        return false;
    }
}
