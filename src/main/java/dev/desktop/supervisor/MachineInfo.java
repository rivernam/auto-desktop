package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** What the PC reports about itself. For display and clone detection; it proves nothing. */
final class MachineInfo {
    final String machineGuid;
    final List<String> macAddresses;
    final List<String> ipAddresses;
    final String hostname;
    final String os;

    MachineInfo(String machineGuid, List<String> macAddresses, List<String> ipAddresses, String hostname, String os) {
        this.machineGuid = machineGuid;
        this.macAddresses = capped(macAddresses, 16);
        this.ipAddresses = capped(ipAddresses, 32);
        this.hostname = hostname;
        this.os = os;
    }

    private static List<String> capped(List<String> values, int max) {
        return Collections.unmodifiableList(new ArrayList<>(values.subList(0, Math.min(max, values.size()))));
    }

    static String formatMac(byte[] address) {
        StringBuilder text = new StringBuilder();
        for (byte part : address) {
            if (text.length() > 0) text.append('-');
            text.append(String.format("%02X", part & 0xff));
        }
        return text.toString();
    }

    ObjectNode pollNode() {
        ObjectNode node = Json.MAPPER.createObjectNode().put("machineGuid", machineGuid);
        ArrayNode macs = node.putArray("macAddresses");
        macAddresses.forEach(macs::add);
        ArrayNode ips = node.putArray("ipAddresses");
        ipAddresses.forEach(ips::add);
        return node.put("hostname", hostname);
    }

    ObjectNode registerNode() {
        return pollNode().put("os", os);
    }
}
