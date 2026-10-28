package com.neotys.extensions.action;

/**
 * Stub for NeoLoad ActionParameter.
 */
public class ActionParameter {
    public enum Type { TEXT, PASSWORD, BOOLEAN }

    private String name;
    private String value;
    private Type type;

    public ActionParameter(String name, String value, Type type) {
        this.name = name;
        this.value = value;
        this.type = type;
    }

    public String getName() { return name; }
    public String getValue() { return value; }
    public Type getType() { return type; }
}
