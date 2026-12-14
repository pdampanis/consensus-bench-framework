package gr.thesis.bench.campaign;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Adds the campaign's own fields to a manifest.json that CsvResultsWriter
 * has already written (plan tags, options, hardware fingerprints). It
 * inserts {@code "key": value} lines before the closing brace, so the
 * writer's own lines, and the {@code "status": "complete"} substring the
 * resume check reads, stay exactly as written. Values are JSON literals
 * the caller has formed (numbers, null, quoted vocabulary).
 */
final class ManifestFields {

    private ManifestFields() { }

    static void add(Path manifest, Map<String, String> fields) throws IOException {
        String text = Files.readString(manifest);
        int close = text.lastIndexOf('}');
        if (close < 0) {
            throw new IllegalStateException(manifest + " is not a JSON object");
        }
        StringBuilder extra = new StringBuilder();
        fields.forEach((k, v) -> extra.append(",\n  \"").append(k).append("\": ").append(v));
        String body = text.substring(0, close).stripTrailing();
        Files.writeString(manifest, body + extra + "\n" + text.substring(close));
    }
}
