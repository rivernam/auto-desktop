package dev.desktop.supervisor;

import java.util.Set;

/** Running processes by executable name. */
interface ProcessTable {
    /** PIDs whose executable name equals the given name (case-insensitive) and whose start time can be read. */
    Set<Integer> pidsOf(String processName);
}
