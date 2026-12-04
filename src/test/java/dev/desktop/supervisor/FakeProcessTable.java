package dev.desktop.supervisor;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

final class FakeProcessTable implements ProcessTable {
    private final Map<Integer, String> names = new HashMap<>();

    FakeProcessTable add(int pid, String name) {
        names.put(pid, name);
        return this;
    }

    void remove(int pid) {
        names.remove(pid);
    }

    @Override
    public Set<Integer> pidsOf(String processName) {
        Set<Integer> out = new TreeSet<>();
        names.forEach((pid, name) -> {
            if (name.toLowerCase(Locale.ROOT).equals(processName.toLowerCase(Locale.ROOT))) out.add(pid);
        });
        return out;
    }
}
