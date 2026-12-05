package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class MachineInfoTest {
    @Test
    void macFormatIsUpperHexWithDashes() {
        assertEquals("00-1B-44-11-3A-B7",
                MachineInfo.formatMac(new byte[] {0, 0x1b, 0x44, 0x11, 0x3a, (byte) 0xb7}));
    }

    @Test
    void systemSourceProducesSchemaValidNodes() throws Exception {
        MachineInfo info = MachineInfoSource.system().read();
        Assumptions.assumeFalse(info.macAddresses.isEmpty() || info.ipAddresses.isEmpty());
        ObjectNode register = Json.MAPPER.createObjectNode().put("enrollmentKey", "0123456789abcdef");
        register.set("machine", info.registerNode());
        register.put("agentVersion", "0.1.0");
        assertTrue(ContractSchemas.valid("register.request", register),
                ContractSchemas.schemaFor("register.request").validate(register).toString());
        assertFalse(info.pollNode().has("os"));
        assertEquals(4, info.pollNode().size());
    }

    @Test
    void listsAreCapped() {
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) many.add("10.0.0." + i);
        MachineInfo info = new MachineInfo("guid", many, many, "host", "os");
        assertEquals(16, info.macAddresses.size());
        assertEquals(32, info.ipAddresses.size());
    }
}
