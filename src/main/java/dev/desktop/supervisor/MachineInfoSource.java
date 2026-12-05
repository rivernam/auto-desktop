package dev.desktop.supervisor;

import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.ArrayList;

/** Reads the PC's identifiers from the operating system. */
interface MachineInfoSource {
    MachineInfo read() throws IOException;

    static MachineInfoSource system() {
        return () -> {
            TreeSet<String> macs = new TreeSet<>();
            TreeSet<String> ips = new TreeSet<>();
            for (NetworkInterface device : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!device.isUp() || device.isLoopback()) continue;
                byte[] mac = device.getHardwareAddress();
                if (mac != null && mac.length == 6) macs.add(MachineInfo.formatMac(mac));
                for (InetAddress address : Collections.list(device.getInetAddresses())) {
                    String text = address.getHostAddress();
                    int zone = text.indexOf('%');
                    ips.add(zone < 0 ? text : text.substring(0, zone));
                }
            }
            List<String> macList = new ArrayList<>(macs);
            List<String> ipList = new ArrayList<>(ips);
            return new MachineInfo(machineGuid(), macList, ipList, hostname(),
                    limit(System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
                            + System.getProperty("os.arch"), 128));
        };
    }

    private static String machineGuid() throws IOException {
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            try {
                return Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE,
                        "SOFTWARE\\Microsoft\\Cryptography", "MachineGuid").trim();
            } catch (RuntimeException e) {
                throw new IOException("MachineGuid cannot be read from the registry.", e);
            }
        }
        List<String> lines = Files.readAllLines(Paths.get("/etc/machine-id"), StandardCharsets.UTF_8);
        if (lines.isEmpty() || lines.get(0).trim().isEmpty()) throw new IOException("/etc/machine-id is empty.");
        return lines.get(0).trim();
    }

    private static String hostname() {
        String name = null;
        try {
            name = InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            // Falls back to the environment below.
        }
        if (name == null || name.isEmpty()) name = System.getenv("COMPUTERNAME");
        if (name == null || name.isEmpty()) name = System.getenv("HOSTNAME");
        return limit(name == null || name.isEmpty() ? "unknown" : name, 255);
    }

    private static String limit(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
