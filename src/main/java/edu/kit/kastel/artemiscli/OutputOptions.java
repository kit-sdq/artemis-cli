package edu.kit.kastel.artemiscli;

import picocli.CommandLine;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.csv.CsvMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

/**
 * The options that control how a command outputs its rows.
 */
final class OutputOptions {
    @CommandLine.Option(names = {"--format"}, description = "The output format: ${COMPLETION-CANDIDATES}. Default: ${DEFAULT-VALUE}.")
    private Format format = Format.TABLE;

    @CommandLine.Option(names = {"--output"}, description = "Writes the output to this file instead of stdout.")
    private Path outputFile;

    private enum Format {
        TABLE, JSON, CSV
    }

    <T> void write(List<T> rows, Class<T> rowType, Function<? super List<T>, String> toTable) throws IOException {
        String output = switch (this.format) {
            case TABLE -> toTable.apply(rows);
            case JSON -> JsonMapper.builder()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .build()
                .writeValueAsString(rows) + System.lineSeparator();
            case CSV -> {
                var mapper = new CsvMapper();
                yield mapper.writer(mapper.schemaFor(rowType).withHeader()).writeValueAsString(rows);
            }
        };

        if (this.outputFile != null) {
            Files.writeString(this.outputFile, output, StandardCharsets.UTF_8);
        } else if (this.format == Format.TABLE) {
            System.out.print(output);
        } else {
            // JSON and CSV have to be UTF-8, independent of the console encoding
            System.out.writeBytes(output.getBytes(StandardCharsets.UTF_8));
            System.out.flush();
        }
    }
}
