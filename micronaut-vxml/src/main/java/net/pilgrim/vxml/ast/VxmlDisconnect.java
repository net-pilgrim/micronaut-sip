package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 2.0 / 2.1 (§8) {@code <disconnect namelist="..."/>} element.
 */
public final class VxmlDisconnect implements VxmlExecutable {

    private final List<String> namelist;

    public VxmlDisconnect() {
        this(List.of());
    }

    public VxmlDisconnect(List<String> namelist) {
        this.namelist = namelist != null ? new ArrayList<>(namelist) : new ArrayList<>();
    }

    public List<String> getNamelist() {
        return Collections.unmodifiableList(namelist);
    }

    @Override
    public String toString() {
        return "VxmlDisconnect{namelist=" + namelist + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlDisconnect that)) return false;
        return Objects.equals(namelist, that.namelist);
    }

    @Override
    public int hashCode() {
        return Objects.hash(namelist);
    }
}
