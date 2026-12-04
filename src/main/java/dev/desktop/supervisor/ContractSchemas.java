package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;

/** The contract's JSON Schemas, read from the JAR. Server, authoring tool and agent share these files. */
public final class ContractSchemas {
    private static final String ID_PREFIX = "https://auto-desktop.invalid/contract/";
    private static JsonSchemaFactory factory;

    private ContractSchemas() { }

    /** Target is a schema name ("scenario") or a definition inside one ("poll.response"). */
    public static synchronized JsonSchema schemaFor(String target) {
        if (factory == null)
            factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012, builder -> builder
                    .schemaMappers(mappers -> mappers.mapPrefix(ID_PREFIX, "classpath:contract/schemas/")));
        int dot = target.indexOf('.');
        String location = dot < 0 ? ID_PREFIX + target + ".schema.json"
                : ID_PREFIX + target.substring(0, dot) + ".schema.json#/$defs/" + target.substring(dot + 1);
        return factory.getSchema(SchemaLocation.of(location));
    }

    static boolean valid(String target, JsonNode node) {
        return schemaFor(target).validate(node).isEmpty();
    }
}
