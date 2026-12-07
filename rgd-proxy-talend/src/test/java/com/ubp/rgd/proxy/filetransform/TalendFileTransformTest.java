package com.ubp.rgd.proxy.filetransform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ubp.rgd.proxy.filetransform.config.FileTransformConfig;
import com.ubp.rgd.proxy.talend.TalendImpTransformer;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.model.MappedValue;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TalendFileTransformTest {

    private static final UUID SECRETS_MANAGER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final String HEADER = "CMD INSERT person\r\nSET SEPARATOR ;\r\nATT id name note\r\n";
    private final ObjectMapper json = new ObjectMapper();
    private final EndPointTransformer transformer = mock(EndPointTransformer.class);
    private final TalendImpTransformer talend = new TalendImpTransformer(transformer, () -> SECRETS_MANAGER, "RPS");

    @TempDir
    Path directory;

    private ObjectNode config;

    @BeforeEach
    void prepareConfig() throws Exception {
        var mapping = directory.resolve("talendmap.properties");
        Files.writeString(mapping, "person|name=Person|ShortString\n");
        config = json.createObjectNode();
        config.put("name", "talend");
        config.put("format", "TALEND_IMP");
        config.put("talend-map-file", mapping.toString());
        config.put("file-pattern", ".*\\.imp$");
        config.put("scan-interval-seconds", 0);
        config.put("source-directory", directory.resolve("in").toString());
        config.put("target-directory", directory.resolve("out").toString());
        config.put("error-directory", directory.resolve("error").toString());
        config.put("success-directory", directory.resolve("archive").toString());
        config.put("work-in-progress-directory", directory.resolve("work").toString());
        config.putObject("right-context").put("Right", "Transform");
        config.putObject("processing-context").put("Action", "Protect");
    }

    @Test
    void deduplicatesValuesAndPreservesUnmappedDataAndLineEndings() throws Exception {
        stubTokenization();
        String input = "\ufeff" + HEADER + "DAT 1;\"Ada; Lovelace\";\"a;b\"\nDAT 2;\"Ada; Lovelace\";memo\r\n"
                + "DAT 3;;\r\nCMD INSERT other\r\nATT id name\r\nDAT 4;untouched";

        String result = talend.transform(input, json.treeToValue(config, FileTransformConfig.class));

        assertEquals("\ufeff" + HEADER + "DAT 1;TOKEN;\"a;b\"\nDAT 2;TOKEN;memo\r\nDAT 3;;\r\n"
                + "CMD INSERT other\r\nATT id name\r\nDAT 4;untouched", result);
        verify(transformer).transformData(any(MappedValue[].class), any(), any(), eq(SECRETS_MANAGER));
    }

    @Test
    void rejectsMalformedMappedRowsBeforeCallingRegData() throws Exception {
        for (String row : new String[]{"DAT 1;missing-column", "DAT 1;\"unterminated;memo"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> talend.transform(HEADER + row, json.treeToValue(config, FileTransformConfig.class)));
        }
        verifyNoInteractions(transformer);
    }

    @Test
    void loadsTalendJobsFromTheirOwnConfigAndArchivesTheOriginal() throws Exception {
        stubTokenization();
        FileTransformService service = startService();
        assertEquals(List.of("json", "talend"), service.getConfigurationNames());
        String original = HEADER + "DAT 1;Ada;memo\r\n";
        Files.writeString(directory.resolve("in/people.imp"), original);

        var result = service.processConfigurationByName("talend");

        assertEquals(1, result.filesSucceeded());
        assertEquals(HEADER + "DAT 1;TOKEN;memo\r\n", Files.readString(directory.resolve("out/people.imp")));
        assertEquals(original, Files.readString(directory.resolve("archive/people.imp")));
        assertFalse(Files.exists(directory.resolve("in/people.imp")));
        try (var staged = Files.list(directory.resolve("work"))) {
            assertEquals(0, staged.count());
        }
    }

    @Test
    void incompleteEngineResponseMovesOriginalToErrorWithoutPublishing() throws Exception {
        FileTransformService service = startService();
        String original = HEADER + "DAT 1;Ada;memo\r\n";
        Files.writeString(directory.resolve("in/people.imp"), original);

        var result = service.processConfigurationByName("talend");

        assertEquals(1, result.filesFailed());
        assertFalse(Files.exists(directory.resolve("out/people.imp")));
        assertEquals(original, Files.readString(directory.resolve("error/people.imp")));
    }

    private void stubTokenization() throws Exception {
        doAnswer(invocation -> {
            MappedValue[] values = invocation.getArgument(0);
            assertEquals(1, values.length);
            assertEquals("ShortString", values[0].getMapping().getPropertyName());
            values[0].setTransformed("TOKEN");
            return null;
        }).when(transformer).transformData(any(MappedValue[].class), any(), any(), eq(SECRETS_MANAGER));
    }

    @SuppressWarnings("unchecked")
    private FileTransformService startService() throws Exception {
        Path jsonConfigFile = directory.resolve("json-files.json");
        ObjectNode jsonConfig = json.createObjectNode();
        jsonConfig.put("name", "json");
        jsonConfig.put("source-directory", directory.resolve("json-in").toString());
        jsonConfig.put("target-directory", directory.resolve("json-out").toString());
        jsonConfig.put("error-directory", directory.resolve("json-error").toString());
        jsonConfig.put("file-pattern", ".*\\.json$");
        jsonConfig.put("scan-interval-seconds", 0);
        json.writeValue(jsonConfigFile.toFile(), json.createArrayNode().add(jsonConfig));
        Path talendConfigFile = directory.resolve("talend-files.json");
        json.writeValue(talendConfigFile.toFile(), json.createArrayNode().add(config));

        FileTransformService service = new FileTransformService();
        service.fileTransformEnabled = true;
        service.fileTransformConfigFile = jsonConfigFile.toString();
        service.talendConfigFile = java.util.Optional.of(talendConfigFile.toString());
        service.formatTransformers = mock(Instance.class);
        when(service.formatTransformers.stream()).thenAnswer(invocation -> Stream.of(talend));
        service.init();
        return service;
    }
}