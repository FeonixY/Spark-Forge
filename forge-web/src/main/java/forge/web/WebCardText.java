package forge.web;

import forge.localinstance.properties.ForgeConstants;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Browser translations, independent of the desktop's global selected language. */
final class WebCardText {
    record Text(String name, String type, String rules) {}
    private static final class Loaded {
        static final Map<String, Text> TEXT = read();
        private static Map<String, Text> read() {
            Map<String, Text> result = new HashMap<>();
            Path file = Path.of(ForgeConstants.LANG_DIR, "cardnames-zh-CN.txt");
            try (var lines = Files.lines(file, StandardCharsets.UTF_8)) {
                lines.forEach(line -> {
                    String[] fields = line.split("\\|", -1);
                    if (fields.length < 4) return;
                    String rules = fields[3].replace("//Level_2//\\n", "").replace("//Level_3//\\n", "")
                            .replace("\\n", "\n").replace("VERT", "|");
                    result.put(fields[0], new Text(fields[1], fields[2], rules));
                });
            } catch (IOException ignored) { /* A minimal deployment may carry English only. */ }
            return Collections.unmodifiableMap(result);
        }
    }
    static Text lookup(String name) { return name == null ? null : Loaded.TEXT.get(name); }
    private WebCardText() {}
}
