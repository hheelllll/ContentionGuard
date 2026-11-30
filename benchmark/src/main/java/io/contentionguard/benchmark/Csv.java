package io.contentionguard.benchmark;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.StringJoiner;
import java.util.zip.GZIPOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;

final class Csv implements AutoCloseable {
    private final BufferedWriter writer;

    Csv(Path dir, String filename, String header) throws IOException {
        var target = dir.resolve(filename);
        writer = filename.endsWith(".gz")
                ? new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(target)), UTF_8))
                : Files.newBufferedWriter(target);
        writer.write(header);
        writer.newLine();
    }

    void row(Object... fields) throws IOException {
        var line = new StringJoiner(",");
        for (var value : fields) {
            String field = value == null ? "" : value.toString();
            if (field.indexOf(',') >= 0 || field.indexOf('"') >= 0 || field.indexOf('\n') >= 0 || field.indexOf('\r') >= 0) {
                field = '"' + field.replace("\"", "\"\"") + '"';
            }
            line.add(field);
        }
        writer.write(line.toString());
        writer.newLine();
    }

    void flush() throws IOException { writer.flush(); }

    @Override
    public void close() throws IOException {
        writer.close();
    }
}
