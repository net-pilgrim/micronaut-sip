package net.pilgrim.sigtransim;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Deserializes YAML scenario files directly into {@link SigtranScenario} records with strict validation.
 */
public final class ScenarioLoader {

    private static final YAMLMapper MAPPER = YAMLMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .build();

    private ScenarioLoader() {}

    public static SigtranScenario load(Path path) throws IOException {
        return parse(Files.readString(path));
    }

    public static SigtranScenario parse(String yamlText) {
        if (yamlText == null || yamlText.isBlank()) {
            throw new IllegalArgumentException("Scenario YAML is empty");
        }
        try {
            SigtranScenario scenario = MAPPER.readValue(yamlText, SigtranScenario.class);
            if (scenario == null) {
                throw new IllegalArgumentException("Scenario YAML is empty");
            }
            return scenario;
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid scenario YAML: " + e.getMessage(), e);
        }
    }
}
