package dev.desktop.supervisor;

import java.util.Objects;

/** The equipment PC this agent is linked to. */
final class Assignment {
    final String equipmentId;
    final String equipmentModel;
    final String pcRole;

    Assignment(String equipmentId, String equipmentModel, String pcRole) {
        this.equipmentId = equipmentId;
        this.equipmentModel = equipmentModel;
        this.pcRole = pcRole;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof Assignment)) return false;
        Assignment that = (Assignment) other;
        return equipmentId.equals(that.equipmentId) && equipmentModel.equals(that.equipmentModel)
                && pcRole.equals(that.pcRole);
    }

    @Override
    public int hashCode() {
        return Objects.hash(equipmentId, equipmentModel, pcRole);
    }
}
