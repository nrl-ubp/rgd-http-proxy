package com.ubp.rgd.proxy.talend;

import com.opencsv.CSVWriter;
import com.opencsv.RFC4180Parser;
import com.opencsv.RFC4180ParserBuilder;
import com.ubp.rgd.proxy.filetransform.FileFormatTransformer;
import com.ubp.rgd.proxy.filetransform.config.FileTransformConfig;
import com.ubp.rgd.proxy.transform.DefaultSecretsManagerProvider;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.model.Evidence;
import com.ubp.rgd.proxy.transform.model.MappedValue;
import com.ubp.rgd.proxy.transform.model.ProcessingContext;
import com.ubp.rgd.proxy.transform.model.RightContext;
import com.ubp.rgd.proxy.transform.model.ValueMapping;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;

@ApplicationScoped
public class TalendImpTransformer implements FileFormatTransformer {

    private static final Pattern LINE = Pattern.compile("([^\\r\\n]*)(\\r\\n|\\r|\\n|$)");
    private static final int BATCH_SIZE = 500;

    private record Column(int index, ValueMapping mapping) { }
    private record ValueKey(ValueMapping mapping, String original) { }
    private record Row(String original, String ending, char separator, String[] fields,
                       Map<Integer, MappedValue> replacements) { }

    private final EndPointTransformer transformer;
    private final DefaultSecretsManagerProvider secretsManagers;
    private final String implementation;

    @Inject
    public TalendImpTransformer(EndPointTransformer transformer, DefaultSecretsManagerProvider secretsManagers,
                                @ConfigProperty(name = "proxy.transform.impl", defaultValue = "RPS")
                                String implementation) {
        this.transformer = transformer;
        this.secretsManagers = secretsManagers;
        this.implementation = implementation;
    }

    @Override
    public String format() {
        return "TALEND_IMP";
    }

    @Override
    public void validate(FileTransformConfig config) throws IOException {
        action(config);
        loadMappings(config);
    }

    @Override
    public String transform(String content, FileTransformConfig config) throws Exception {
        String action = action(config);
        var mappings = loadMappings(config);
        var values = new LinkedHashMap<ValueKey, MappedValue>();
        var rows = new ArrayList<Row>();
        boolean bom = content.startsWith("\ufeff");
        var lines = LINE.matcher(bom ? content.substring(1) : content);
        String table = null;
        List<Column> columns = List.of();
        int width = 0;
        int lineNumber = 0;
        char separator = ';';
        RFC4180Parser parser = parser(separator);
        while (lines.find() && lines.start() != lines.end()) {
            lineNumber++;
            String line = lines.group(1);
            String ending = lines.group(2);
            String[] fields = null;
            Map<Integer, MappedValue> replacements = new LinkedHashMap<>();
            if (line.startsWith("CMD ")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 3) {
                    throw invalidLine(lineNumber, "invalid CMD");
                }
                table = parts[parts.length - 1];
                columns = List.of();
                width = 0;
            } else if (line.startsWith("SET SEPARATOR ")) {
                String configured = line.substring("SET SEPARATOR ".length());
                if (configured.length() != 1 || configured.charAt(0) == '"' || configured.charAt(0) == '\0') {
                    throw invalidLine(lineNumber, "invalid CSV separator");
                }
                separator = configured.charAt(0);
                parser = parser(separator);
            } else if (line.startsWith("ATT ")) {
                if (table == null || line.substring(4).isBlank()) {
                    throw invalidLine(lineNumber, "ATT requires a table and columns");
                }
                String[] headers = line.substring(4).trim().split("\\s+");
                width = headers.length;
                columns = new ArrayList<>();
                for (int index = 0; index < width; index++) {
                    ValueMapping mapping = mappings.get(table + "|" + headers[index]);
                    if (mapping != null) {
                        columns.add(new Column(index, mapping));
                    }
                }
            } else if (line.startsWith("DAT ")) {
                if (width == 0) {
                    throw invalidLine(lineNumber, "DAT requires an ATT header");
                }
                if (!columns.isEmpty()) {
                    try {
                        fields = parser.parseLineMulti(line.substring(4));
                    } catch (IOException e) {
                        throw invalidLine(lineNumber, "invalid CSV record");
                    }
                    if (parser.isPending() || fields.length != width) {
                        throw invalidLine(lineNumber, "incomplete CSV record or column count differs from ATT");
                    }
                    for (Column column : columns) {
                        String original = fields[column.index()];
                        if (!original.isEmpty()) {
                            var key = new ValueKey(column.mapping(), original);
                            replacements.put(column.index(), values.computeIfAbsent(key,
                                    unused -> new MappedValue(column.mapping(), original)));
                        }
                    }
                }
            }
            rows.add(new Row(line, ending, separator, fields, replacements));
        }

        if (values.isEmpty()) {
            return content;
        }
        transformValues(new ArrayList<>(values.values()), config, action);
        var output = new StringBuilder(content.length());
        if (bom) {
            output.append('\ufeff');
        }
        for (Row row : rows) {
            if (row.replacements().isEmpty()) {
                output.append(row.original());
            } else {
                row.replacements().forEach((index, value) -> row.fields()[index] = value.getTransformed());
                var csv = new StringWriter();
                try (var writer = new CSVWriter(csv, row.separator(), '"', '"', "")) {
                    writer.writeNext(row.fields(), false);
                }
                output.append("DAT ").append(csv);
            }
            output.append(row.ending());
        }
        return output.toString();
    }

    private String action(FileTransformConfig config) {
        if (!"RPS".equalsIgnoreCase(implementation)) {
            throw new IllegalArgumentException("TALEND_IMP requires proxy.transform.impl=RPS");
        }
        String action = config.getProcessingContextEvidences().get("Action");
        if (!"Protect".equalsIgnoreCase(action) && !"Unprotect".equalsIgnoreCase(action)) {
            throw new IllegalArgumentException("TALEND_IMP requires processing-context.Action=Protect or Unprotect");
        }
        return action;
    }

    private static Map<String, ValueMapping> loadMappings(FileTransformConfig config) throws IOException {
        if (config.getTalendMapFile() == null || config.getTalendMapFile().isBlank()) {
            throw new IllegalArgumentException("talend-map-file is required for TALEND_IMP");
        }
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(Path.of(config.getTalendMapFile()))) {
            properties.load(reader);
        }
        if (properties.isEmpty()) {
            throw new IllegalArgumentException("The Talend mapping file is empty");
        }
        var mappings = new LinkedHashMap<String, ValueMapping>();
        for (String key : properties.stringPropertyNames()) {
            String[] source = key.split("\\|", -1);
            String[] target = properties.getProperty(key).split("\\|", -1);
            if (source.length != 2 || target.length != 2 || source[0].isBlank() || source[1].isBlank()
                    || target[0].isBlank() || target[1].isBlank()) {
                throw new IllegalArgumentException("Talend mappings must use table|column=Class|Property");
            }
            mappings.put(key, new ValueMapping(target[0].trim(), target[1].trim()));
        }
        return mappings;
    }

    private void transformValues(List<MappedValue> values, FileTransformConfig config, String action) throws Exception {
        var right = new RightContext(evidences(config.getRightContextEvidences()));
        var processing = new ProcessingContext(evidences(config.getProcessingContextEvidences()));
        UUID secretsManager = "Unprotect".equalsIgnoreCase(action) ? null : secretsManagers.defaultSecretsManager();
        for (int start = 0; start < values.size(); start += BATCH_SIZE) {
            var batch = values.subList(start, Math.min(start + BATCH_SIZE, values.size())).toArray(MappedValue[]::new);
            transformer.transformData(batch, right, processing, secretsManager);
            for (MappedValue value : batch) {
                String transformed = value.getTransformed();
                if (value.getError() != null || transformed == null || transformed.isEmpty()
                        || transformed.indexOf('\r') >= 0 || transformed.indexOf('\n') >= 0) {
                    throw new IllegalStateException("RegData returned an invalid Talend transformation result");
                }
            }
        }
    }

    private static List<Evidence> evidences(Map<String, String> values) {
        return values.entrySet().stream().map(entry -> new Evidence(entry.getKey(), entry.getValue())).toList();
    }

    private static RFC4180Parser parser(char separator) {
        return new RFC4180ParserBuilder().withSeparator(separator).build();
    }

    private static IllegalArgumentException invalidLine(int number, String reason) {
        return new IllegalArgumentException("Invalid Talend IMP line " + number + ": " + reason);
    }
}