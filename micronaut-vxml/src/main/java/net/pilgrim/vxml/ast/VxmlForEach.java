package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 2.1 (§6) and VoiceXML 3.0 (§6.8 Foreach Module) {@code <foreach array="..." item="...">} element.
 * <p>
 * Valid both inside executable content blocks and inside {@code <prompt>} elements.
 */
public final class VxmlForEach implements VxmlExecutable, VxmlPromptContent {

    private final String arrayExpr;
    private final String itemName;
    private final List<VxmlExecutable> executables;
    private final List<VxmlPromptContent> promptContents;

    public VxmlForEach(String arrayExpr,
                       String itemName,
                       List<VxmlExecutable> executables,
                       List<VxmlPromptContent> promptContents) {
        this.arrayExpr = arrayExpr != null ? arrayExpr.trim() : "";
        this.itemName = itemName != null ? itemName.trim() : "";
        this.executables = executables != null ? new ArrayList<>(executables) : new ArrayList<>();
        this.promptContents = promptContents != null ? new ArrayList<>(promptContents) : new ArrayList<>();
    }

    public String getArrayExpr() {
        return arrayExpr;
    }

    public String getItemName() {
        return itemName;
    }

    public List<VxmlExecutable> getExecutables() {
        return Collections.unmodifiableList(executables);
    }

    public List<VxmlPromptContent> getPromptContents() {
        return Collections.unmodifiableList(promptContents);
    }

    @Override
    public String toString() {
        return "VxmlForEach{arrayExpr='" + arrayExpr + "', itemName='" + itemName + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlForEach that)) return false;
        return Objects.equals(arrayExpr, that.arrayExpr)
                && Objects.equals(itemName, that.itemName)
                && Objects.equals(executables, that.executables)
                && Objects.equals(promptContents, that.promptContents);
    }

    @Override
    public int hashCode() {
        return Objects.hash(arrayExpr, itemName, executables, promptContents);
    }
}
