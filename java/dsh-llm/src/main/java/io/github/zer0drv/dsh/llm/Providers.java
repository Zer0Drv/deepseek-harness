package io.github.zer0drv.dsh.llm;

import io.github.zer0drv.dsh.core.Model;

import java.util.Locale;

/** Resolve the selected route before looking up that route's model, endpoint or credential. */
public final class Providers {
    private Providers() {}

    public static String name(String provider) {
        String name = option(provider, "DSH_PROVIDER", "deepseek").strip().toLowerCase(Locale.ROOT);
        return switch (name) {
            case "deepseek", "openai" -> name;
            default -> throw new IllegalArgumentException("Unknown provider: choose deepseek or openai");
        };
    }

    public static String model(String provider, String model) {
        return name(provider).equals("openai")
                ? option(model, "OPENAI_MODEL", OpenAI.DEFAULT_MODEL)
                : option(model, "DEEPSEEK_MODEL", DeepSeek.DEFAULT_MODEL);
    }

    public static Model select(String provider, String model, String effort) {
        String route = name(provider);
        String id = model(route, model);
        return route.equals("openai")
                ? new OpenAI(System.getenv("OPENAI_BASE_URL"), System.getenv("OPENAI_API_KEY"), id)
                : new DeepSeek(System.getenv("DEEPSEEK_BASE_URL"), System.getenv("DEEPSEEK_API_KEY"), id, effort);
    }

    private static String option(String explicit, String variable, String fallback) {
        if (explicit != null && !explicit.isBlank()) return explicit;
        String value = System.getenv(variable);
        return value == null || value.isBlank() ? fallback : value;
    }
}
