package dev.desktop.mockserver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The mock server from the command line, as the counterpart of an agent started by hand:
 * {@code java -cp desktop-agent.jar:mock-server.jar dev.desktop.mockserver.MockServerCli --port 8443 --dir certs}.
 * Commands are read from standard input, one per line; "help" lists them.
 */
public final class MockServerCli {
    private static final String HELP = String.join("\n",
            "agents                                         list registered agents",
            "assign <agentId> <equipmentId> <model> <role>  set the agent's equipment",
            "unassign <agentId>",
            "scenario <file>                                register a scenario file",
            "run <agentId> <scenarioId> <version> [name=value ...]",
            "stop <agentId> <runId>",
            "cancel <agentId> <runId>",
            "sync <agentId>                                 send syncScenarios",
            "events <agentId>                               print the reports received",
            "poll <agentId>                                 print the last poll request",
            "violations                                     print contract violations seen",
            "fault delay <ms> | drop on|off | skip-acks on|off | revoke <agentId> | mismatch <agentId> on|off",
            "quit");

    private MockServerCli() { }

    public static void main(String[] args) throws Exception {
        int port = 8443;
        Path dir = Paths.get("mock-server-cert");
        String key = "enroll-0123456789abcdef";
        for (int i = 0; i + 1 < args.length; i += 2) {
            if (args[i].equals("--port")) port = Integer.parseInt(args[i + 1]);
            else if (args[i].equals("--dir")) dir = Paths.get(args[i + 1]);
            else if (args[i].equals("--enrollment-key")) key = args[i + 1];
            else throw new IllegalArgumentException("Unknown option: " + args[i]);
        }
        TestCertificate certificate = TestCertificate.create(dir);
        Path keyFile = dir.resolve("enroll.key");
        Files.write(keyFile, key.getBytes(StandardCharsets.UTF_8));
        try (MockServer server = MockServer.start(certificate, port)) {
            server.enrollmentKey(key);
            System.out.println("serverUrl=" + server.url());
            System.out.println("serverCertFile=" + certificate.pem().toAbsolutePath());
            System.out.println("enrollmentKeyFile=" + keyFile.toAbsolutePath());
            System.out.println("ready (type help)");
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            int runs = 0;
            String line;
            while ((line = in.readLine()) != null) {
                String[] words = line.trim().split("\\s+");
                if (words[0].isEmpty()) continue;
                try {
                    if (words[0].equals("quit")) break;
                    if (words[0].equals("run")) {
                        Map<String, String> params = new LinkedHashMap<>();
                        for (int i = 4; i < words.length; i++) {
                            int equals = words[i].indexOf('=');
                            params.put(words[i].substring(0, equals), words[i].substring(equals + 1));
                        }
                        String runId = "run-" + System.currentTimeMillis() + "-" + ++runs;
                        server.runScenario(words[1], runId, words[2], Integer.parseInt(words[3]), params);
                        System.out.println(runId);
                    } else {
                        System.out.println(command(server, words));
                    }
                } catch (RuntimeException e) {
                    System.out.println("error: " + e);
                }
            }
        }
    }

    private static String command(MockServer server, String[] words) throws java.io.IOException {
        ObjectMapper json = new ObjectMapper();
        switch (words[0]) {
            case "help":
                return HELP;
            case "agents":
                return server.agentIds().toString();
            case "assign":
                server.assign(words[1], words[2], words[3], words[4]);
                return "ok";
            case "unassign":
                server.unassign(words[1]);
                return "ok";
            case "scenario":
                return server.addScenario(Files.readAllBytes(Paths.get(words[1])));
            case "stop":
                return "seq " + server.stopRun(words[1], words[2]);
            case "cancel":
                return "seq " + server.cancelRun(words[1], words[2]);
            case "sync":
                return "seq " + server.syncScenarios(words[1]);
            case "events": {
                StringBuilder out = new StringBuilder();
                for (JsonNode event : server.events(words[1])) out.append(json.writeValueAsString(event)).append('\n');
                return out.append(server.events(words[1]).size()).append(" report(s)").toString();
            }
            case "poll":
                return String.valueOf(server.lastPoll(words[1]));
            case "violations":
                return server.contractViolations().toString();
            case "fault":
                switch (words[1]) {
                    case "delay":
                        server.delayResponses(Long.parseLong(words[2]));
                        return "ok";
                    case "drop":
                        server.dropConnections(words[2].equals("on"));
                        return "ok";
                    case "skip-acks":
                        server.skipAcks(words[2].equals("on"));
                        return "ok";
                    case "revoke":
                        server.revoke(words[2]);
                        return "ok";
                    case "mismatch":
                        server.mismatch(words[2], words[3].equals("on"));
                        return "ok";
                    default:
                        return "unknown fault (type help)";
                }
            default:
                return "unknown command (type help)";
        }
    }
}
