package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

/** identity.json: replaced whole, readable by the current user only. */
final class IdentityStore {
    private final Path file;
    private final Path temporary;

    IdentityStore(Path stateDir) {
        this.file = stateDir.resolve("identity.json");
        this.temporary = stateDir.resolve("identity.json.tmp");
    }

    /** Empty when the file is missing or is not a whole identity. */
    Optional<Identity> read() {
        try {
            JsonNode node = Json.MAPPER.readTree(Files.readAllBytes(file));
            if (node == null || !node.path("agentId").isTextual() || !node.path("token").isTextual()
                    || !node.path("machineGuid").isTextual()) return Optional.empty();
            return Optional.of(new Identity(node.get("agentId").asText(), node.get("token").asText(),
                    node.get("machineGuid").asText()));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    void write(Identity identity) throws IOException {
        Files.createDirectories(file.getParent());
        ObjectNode node = Json.MAPPER.createObjectNode().put("agentId", identity.agentId)
                .put("token", identity.token).put("machineGuid", identity.machineGuid);
        Files.deleteIfExists(temporary);
        // The file is narrowed before the token is written into it.
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(temporary, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(temporary);
            AclFileAttributeView acl = Files.getFileAttributeView(temporary, AclFileAttributeView.class);
            if (acl != null) acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW)
                    .setPrincipal(Files.getOwner(temporary))
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
        }
        Files.write(temporary, Json.MAPPER.writeValueAsBytes(node));
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    void delete() throws IOException {
        Files.deleteIfExists(file);
    }
}
