package com.chainline.audit;

public final class AuditContext {
    private static final ThreadLocal<String> ACTOR = new ThreadLocal<>();

    private AuditContext() {}

    public static void set(String actor) {
        ACTOR.set(actor);
    }

    public static String actor() {
        String actor = ACTOR.get();
        return actor == null || actor.isBlank() ? "system" : actor;
    }

    public static void clear() {
        ACTOR.remove();
    }
}
